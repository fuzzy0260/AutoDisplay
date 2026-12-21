package kr.pe.podo.autodisplay.core

import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * VirtualDisplay 출력을 받아서 (SurfaceTexture) 지금 붙어 있는 출력 Surface 에 그려 주는 GL 중계기.
 *
 * VirtualDisplay 는 항상 [inputSurface] 에 그리므로, AA Surface 가 사라져도
 * 디스플레이는 꺼지지 않고 그 위의 앱도 resumed 상태를 유지한다.
 * 출력이 없을 때도 프레임은 계속 소비(updateTexImage)해서 생산자가 막히지 않게 한다.
 */
class SurfaceRelay {
    private val thread = HandlerThread("surface-relay").apply { start() }
    private val handler = Handler(thread.looper)

    private var egl: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowSurface: Surface? = null
    /** 붙이려다 실패한 출력. 이전 생산자(죽은 프로세스, 호스트)가 아직 연결돼 있으면 잠시 뒤 다시 시도 */
    private var pendingSurface: Surface? = null
    private var retries = 0
    private val retry = Runnable { retryWindow() }

    /** 붙이려는 출력 Surface 에 아직 그리지 못하고 있음 */
    @Volatile var outputPending = false; private set

    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uTexMatrix = 0
    private var texId = 0
    private val texMatrix = FloatArray(16)
    private lateinit var quad: FloatBuffer

    private var st: SurfaceTexture? = null
    private var hasFrame = false

    var inputSurface: Surface? = null
        private set

    @Volatile var sourceWidth = 0; private set
    @Volatile var sourceHeight = 0; private set

    private var outWidth = 0
    private var outHeight = 0
    private var content: Rect? = null
    /** true 면 비율을 무시하고 영역을 꽉 채운다 (AA), false 면 비율 유지 레터박스 (폰 미리보기) */
    private var stretch = false

    /** 출력 좌표계(왼쪽 위 원점)에서 디스플레이 영상이 그려지는 영역 */
    @Volatile var fitRect = RectF(); private set

    fun start(width: Int, height: Int): Surface = sync {
        initEgl()
        initGl()
        val tex = SurfaceTexture(texId).apply {
            setDefaultBufferSize(width, height)
            setOnFrameAvailableListener({ onFrame() }, handler)
        }
        st = tex
        sourceWidth = width
        sourceHeight = height
        Surface(tex).also { inputSurface = it }
    }

    /** 출력 Surface 변경. null 이면 출력만 끊고 디스플레이는 유지 */
    fun setOutput(surface: Surface?, width: Int, height: Int, contentRect: Rect?, fill: Boolean = false) = sync {
        if (surface !== windowSurface || window == EGL14.EGL_NO_SURFACE) {
            destroyWindow()
            handler.removeCallbacks(retry)
            pendingSurface = null
            retries = 0
            if (surface != null && surface.isValid && !createWindow(surface)) {
                pendingSurface = surface
                outputPending = true
                handler.postDelayed(retry, RETRY_MS)
            } else {
                outputPending = false
            }
        }
        outWidth = width
        outHeight = height
        content = contentRect?.let { Rect(it) }
        stretch = fill
        computeFit()
        if (window != EGL14.EGL_NO_SURFACE) draw()
    }

    fun setSourceSize(width: Int, height: Int) = sync {
        st?.setDefaultBufferSize(width, height)
        sourceWidth = width
        sourceHeight = height
        computeFit()
        if (window != EGL14.EGL_NO_SURFACE) draw()
    }

    /** 출력 좌표 -> 디스플레이 좌표 */
    fun mapToSource(x: Float, y: Float): PointF? {
        val f = fitRect
        if (f.isEmpty || sourceWidth == 0) return null
        // 레터박스 검은 여백을 누른 건 앱에 넘기지 않는다 (가장자리 몇 픽셀은 허용)
        val slop = 8f
        if (x < f.left - slop || x > f.right + slop || y < f.top - slop || y > f.bottom + slop) return null
        val sx = ((x - f.left) / f.width() * sourceWidth).coerceIn(0f, sourceWidth - 1f)
        val sy = ((y - f.top) / f.height() * sourceHeight).coerceIn(0f, sourceHeight - 1f)
        return PointF(sx, sy)
    }

    /** 출력 픽셀 1 = 디스플레이 픽셀 몇 개 */
    fun outputToSourceScale(): Float {
        val f = fitRect
        return if (f.isEmpty) 1f else sourceWidth / f.width()
    }

    fun release() {
        runCatching {
            sync {
                handler.removeCallbacks(retry)
                pendingSurface = null
                destroyWindow()
                st?.setOnFrameAvailableListener(null)
                st?.release(); st = null
                inputSurface?.release(); inputSurface = null
                if (program != 0) GLES20.glDeleteProgram(program)
                if (texId != 0) GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
                EGL14.eglMakeCurrent(egl, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(egl, pbuffer)
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(egl, ctx)
                // eglTerminate 는 하지 않는다: 같은 프로세스의 HWUI 와 EGLDisplay 를 공유
                EGL14.eglReleaseThread()
            }
        }
        thread.quitSafely()
    }

    // ---------------------------------------------------------------- internal (relay thread)

    private fun onFrame() {
        val tex = st ?: return
        try {
            tex.updateTexImage()
            tex.getTransformMatrix(texMatrix)
            hasFrame = true
        } catch (t: Throwable) {
            Log.w(TAG, "updateTexImage failed", t)
            return
        }
        if (window != EGL14.EGL_NO_SURFACE) draw()
    }

    private fun draw() {
        if (!EGL14.eglMakeCurrent(egl, window, window, ctx)) {
            Log.w(TAG, "eglMakeCurrent(window) failed, dropping output")
            destroyWindow()
            return
        }
        GLES20.glViewport(0, 0, outWidth, outHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val f = fitRect
        if (hasFrame && !f.isEmpty) {
            GLES20.glViewport(
                f.left.roundToInt(), (outHeight - f.bottom).roundToInt(),
                f.width().roundToInt(), f.height().roundToInt(),
            )
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            quad.position(0)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aPos)
            quad.position(2)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        EGL14.eglSwapBuffers(egl, window)
    }

    private fun computeFit() {
        if (sourceWidth == 0 || outWidth == 0 || outHeight == 0) {
            fitRect = RectF(); return
        }
        val area = content?.takeIf { !it.isEmpty } ?: Rect(0, 0, outWidth, outHeight)
        if (stretch) {
            fitRect = RectF(area); return
        }
        val s = min(area.width().toFloat() / sourceWidth, area.height().toFloat() / sourceHeight)
        val w = sourceWidth * s
        val h = sourceHeight * s
        val l = area.left + (area.width() - w) / 2f
        val t = area.top + (area.height() - h) / 2f
        fitRect = RectF(l, t, l + w, t + h)
    }

    private fun createWindow(surface: Surface): Boolean {
        val s = EGL14.eglCreateWindowSurface(egl, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (s == null || s == EGL14.EGL_NO_SURFACE) {
            Log.w(TAG, "eglCreateWindowSurface failed: 0x${Integer.toHexString(EGL14.eglGetError())} (try ${retries + 1})")
            return false
        }
        window = s
        windowSurface = surface
        return true
    }

    private fun retryWindow() {
        val surface = pendingSurface ?: return
        if (!surface.isValid) { pendingSurface = null; return }
        if (createWindow(surface)) {
            Log.i(TAG, "output attached after ${retries + 1} retries")
            pendingSurface = null
            outputPending = false
            draw()
        } else if (++retries < MAX_RETRIES) {
            handler.postDelayed(retry, RETRY_MS)
        } else {
            Log.e(TAG, "giving up on output surface")
            pendingSurface = null
            outputPending = false
        }
    }

    private fun destroyWindow() {
        if (window != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(egl, pbuffer, pbuffer, ctx)
            EGL14.eglDestroySurface(egl, window)
            window = EGL14.EGL_NO_SURFACE
        }
        windowSurface = null
    }

    private fun initEgl() {
        egl = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(egl, ver, 0, ver, 1)) { "eglInitialize failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(egl, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) { "eglChooseConfig failed" }
        config = configs[0]
        ctx = EGL14.eglCreateContext(
            egl, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        check(ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        pbuffer = EGL14.eglCreatePbufferSurface(
            egl, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
        )
        check(EGL14.eglMakeCurrent(egl, pbuffer, pbuffer, ctx)) { "eglMakeCurrent failed" }
    }

    private fun initGl() {
        program = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texId = t[0]
        val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES20.glBindTexture(target, texId)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // x, y, s, t
        val v = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )
        quad = ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(v); position(0)
        }
    }

    private fun linkProgram(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader compile: ${GLES20.glGetShaderInfoLog(s)}" }
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "program link: ${GLES20.glGetProgramInfoLog(p)}" }
        return p
    }

    /** relay 스레드에서 실행하고 결과를 기다린다 */
    private fun <T> sync(block: () -> T): T {
        if (Looper.myLooper() == thread.looper) return block()
        val latch = CountDownLatch(1)
        var result: Result<T>? = null
        val posted = handler.post {
            result = runCatching(block)
            latch.countDown()
        }
        check(posted) { "relay thread is gone" }
        latch.await()
        return result!!.getOrThrow()
    }

    companion object {
        private const val TAG = "AutoDisplay.Relay"
        private const val RETRY_MS = 500L
        private const val MAX_RETRIES = 40

        private const val VERTEX_SHADER = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uTexMatrix;
            varying vec2 vTex;
            void main() {
                gl_Position = aPos;
                vTex = (uTexMatrix * aTex).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            void main() {
                gl_FragColor = texture2D(sTex, vTex);
            }
        """
    }
}
