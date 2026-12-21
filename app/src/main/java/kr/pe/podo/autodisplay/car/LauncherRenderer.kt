package kr.pe.podo.autodisplay.car

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch

/**
 * 가상 디스플레이가 없을 때 AA Surface 에 런처 그림(Bitmap)을 그린다.
 *
 * Canvas(lockCanvas) 로 그리면 Surface 연결이 남아서 나중에 중계기(EGL)가 붙지 못하므로,
 * 같은 EGL 방식으로 그리고 [detach] 에서 EGLSurface 를 없애 연결을 확실히 끊는다.
 */
class LauncherRenderer {
    private val thread = HandlerThread("launcher-render").apply { start() }
    private val handler = Handler(thread.looper)

    private var egl: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var texId = 0
    private lateinit var quad: FloatBuffer

    private var surface: Surface? = null
    private var outW = 0
    private var outH = 0
    private var bitmap: Bitmap? = null
    private var uploaded = false
    private var retries = 0
    private val retry = Runnable { tryCreateWindow() }

    /** Surface 에 붙는다. 이미 붙어 있으면 다시 그리기만 한다 */
    fun attach(s: Surface, w: Int, h: Int) = handler.post {
        outW = w; outH = h
        if (s === surface && window != EGL14.EGL_NO_SURFACE) { draw(); return@post }
        destroyWindow()
        surface = s
        retries = 0
        tryCreateWindow()
    }

    fun show(b: Bitmap) = handler.post {
        bitmap = b
        uploaded = false
        draw()
    }

    /** 동기: 리턴하면 Surface 를 다른 생산자(중계기)가 쓸 수 있다 */
    fun detach() = sync {
        handler.removeCallbacks(retry)
        destroyWindow()
        surface = null
    }

    fun release() {
        runCatching {
            sync {
                handler.removeCallbacks(retry)
                destroyWindow()
                surface = null
                if (ctx != EGL14.EGL_NO_CONTEXT) {
                    if (program != 0) GLES20.glDeleteProgram(program)
                    if (texId != 0) GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
                    EGL14.eglMakeCurrent(egl, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    EGL14.eglDestroySurface(egl, pbuffer)
                    EGL14.eglDestroyContext(egl, ctx)
                    ctx = EGL14.EGL_NO_CONTEXT
                    EGL14.eglReleaseThread()
                }
            }
        }
        thread.quitSafely()
    }

    // ---------------------------------------------------------------- render thread

    private fun tryCreateWindow() {
        val s = surface ?: return
        if (!s.isValid) return
        if (ctx == EGL14.EGL_NO_CONTEXT) initEgl()
        val w = EGL14.eglCreateWindowSurface(egl, config, s, intArrayOf(EGL14.EGL_NONE), 0)
        if (w == null || w == EGL14.EGL_NO_SURFACE) {
            val err = Integer.toHexString(EGL14.eglGetError())
            if (++retries <= MAX_RETRIES) {
                if (retries == 1 || retries % 10 == 0) Log.w(TAG, "eglCreateWindowSurface failed: 0x$err (try $retries)")
                handler.postDelayed(retry, RETRY_MS)
            } else {
                Log.e(TAG, "giving up on launcher surface (0x$err)")
            }
            return
        }
        window = w
        draw()
    }

    private fun draw() {
        if (window == EGL14.EGL_NO_SURFACE) return
        if (!EGL14.eglMakeCurrent(egl, window, window, ctx)) {
            Log.w(TAG, "eglMakeCurrent failed")
            destroyWindow()
            return
        }
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glClearColor(BG_R, BG_G, BG_B, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val b = bitmap
        if (b != null && !b.isRecycled) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            if (!uploaded) {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
                uploaded = true
            }
            GLES20.glUseProgram(program)
            quad.position(0)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aPos)
            quad.position(2)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        EGL14.eglSwapBuffers(egl, window)
    }

    private fun destroyWindow() {
        if (window != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(egl, pbuffer, pbuffer, ctx)
            EGL14.eglDestroySurface(egl, window)
            window = EGL14.EGL_NO_SURFACE
        }
        uploaded = false // 텍스처는 남지만 다시 붙을 때 새 그림일 수 있다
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
        ctx = EGL14.eglCreateContext(egl, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        pbuffer = EGL14.eglCreatePbufferSurface(egl, config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(egl, pbuffer, pbuffer, ctx)) { "eglMakeCurrent failed" }

        program = link(VS, FS)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texId = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        // x, y, s, t  (비트맵 첫 줄 = 화면 위)
        val v = floatArrayOf(
            -1f, -1f, 0f, 1f,
            1f, -1f, 1f, 1f,
            -1f, 1f, 0f, 0f,
            1f, 1f, 1f, 0f,
        )
        quad = ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(v); position(0)
        }
    }

    private fun link(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        return p
    }

    private fun <T> sync(block: () -> T): T {
        if (Looper.myLooper() == thread.looper) return block()
        val latch = CountDownLatch(1)
        var result: Result<T>? = null
        check(handler.post { result = runCatching(block); latch.countDown() }) { "launcher thread is gone" }
        latch.await()
        return result!!.getOrThrow()
    }

    private companion object {
        const val TAG = "AutoDisplay.Launcher"
        const val RETRY_MS = 500L
        const val MAX_RETRIES = 40
        const val BG_R = 0x10 / 255f
        const val BG_G = 0x11 / 255f
        const val BG_B = 0x14 / 255f

        const val VS = """
            attribute vec4 aPos;
            attribute vec2 aTex;
            varying vec2 vTex;
            void main() { gl_Position = aPos; vTex = aTex; }
        """
        const val FS = """
            precision mediump float;
            varying vec2 vTex;
            uniform sampler2D sTex;
            void main() { gl_FragColor = texture2D(sTex, vTex); }
        """
    }
}
