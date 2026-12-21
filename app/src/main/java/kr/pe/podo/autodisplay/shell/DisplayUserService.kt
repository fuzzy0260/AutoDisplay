package kr.pe.podo.autodisplay.shell

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku UserService 로 실행되는 특권 프로세스 (adb 로 켠 Shizuku 면 uid 2000 = shell).
 *
 * 하는 일
 *  1. public + trusted VirtualDisplay 생성 (일반 앱 권한으로는 다른 앱을 띄울 수 없음)
 *  2. `am start --display N` 으로 지정한 앱을 그 디스플레이에 실행
 *  3. displayId 를 지정한 MotionEvent / KeyEvent 주입
 *
 * 이 클래스는 앱 프로세스가 아니라 Shizuku 가 띄운 app_process 안에서 돈다.
 * Application.onCreate 도 실행되지 않으니 앱 쪽 싱글턴을 쓰면 안 된다.
 */
class DisplayUserService(context: Context?) : Binder(Proto.DESCRIPTOR) {

    /** Shizuku API 13 미만 호환용 */
    constructor() : this(null)

    private val baseContext: Context
    private val shellContext: Context
    private val deviceDisplay: DeviceDisplay
    private val audio: AudioRedirector

    private var display: VirtualDisplay? = null
    private var dpi = 160

    init {
        HiddenApiBypass.addHiddenApiExemptions("L")
        baseContext = context ?: systemContext()
        shellContext = ShellContext(baseContext)
        Log.i(TAG, "started uid=${Process.myUid()} pkg=${shellContext.packageName}")
        audio = AudioRedirector(shellContext, newAudioManager())
        deviceDisplay = DeviceDisplay(shellContext) { exec(*it) }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == Proto.SHIZUKU_DESTROY) {
            releaseDisplay()
            exitProcess(0)
        }
        if (code < Proto.FIRST || code > Proto.LAST) {
            return super.onTransact(code, data, reply, flags)
        }
        data.enforceInterface(Proto.DESCRIPTOR)
        try {
            when (code) {
                Proto.CREATE -> {
                    val surface = readSurface(data)
                    val id = createDisplay(surface, data.readInt(), data.readInt(), data.readInt())
                    watchClient(data.readStrongBinder())
                    reply?.writeNoException()
                    reply?.writeInt(id)
                }
                Proto.RESIZE -> {
                    val w = data.readInt(); val h = data.readInt(); val d = data.readInt()
                    val vd = display ?: error("디스플레이가 없습니다")
                    dpi = d
                    vd.resize(w, h, d)
                    reply?.writeNoException()
                }
                Proto.SET_SURFACE -> {
                    display?.surface = readSurface(data)
                    reply?.writeNoException()
                }
                Proto.RELEASE -> {
                    releaseDisplay()
                    reply?.writeNoException()
                }
                Proto.LAUNCH -> {
                    val out = launch(data.readString().orEmpty(), data.readInt() != 0, data.readInt() != 0)
                    reply?.writeNoException()
                    reply?.writeString(out)
                }
                Proto.INJECT_MOTION -> injectMotion(
                    action = data.readInt(),
                    downTime = data.readLong(),
                    eventTime = data.readLong(),
                    ids = data.createIntArray() ?: IntArray(0),
                    coords = data.createFloatArray() ?: FloatArray(0),
                )
                Proto.INJECT_KEY -> injectKey(data.readInt())
                Proto.DISPLAY_ID -> {
                    reply?.writeNoException()
                    reply?.writeInt(displayId())
                }
                Proto.TASK_COUNT -> {
                    val n = taskCount()
                    reply?.writeNoException()
                    reply?.writeInt(n)
                }
                Proto.AUDIO_REDIRECT -> {
                    val pkg = data.readString().orEmpty()
                    // AudioPolicy 는 checkCallingOrSelfPermission 으로 권한을 본다. 바인더 호출 중이면
                    // 호출자(앱) uid 로 검사되므로 shell 자신의 신원으로 돌려 놓고 부른다.
                    val ident = Binder.clearCallingIdentity()
                    val err = try {
                        if (pkg.isEmpty()) { audio.stop(); "" } else { audio.start(pkg); audio.lastError.orEmpty() }
                    } finally { Binder.restoreCallingIdentity(ident) }
                    reply?.writeNoException()
                    reply?.writeString(err)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "transaction $code failed", t)
            reply?.writeException(t as? SecurityException ?: IllegalStateException(t.message ?: t.toString()))
        }
        return true
    }

    // ---------------------------------------------------------------- display

    private fun createDisplay(surface: Surface?, w: Int, h: Int, d: Int): Int {
        require(surface != null && surface.isValid) { "유효하지 않은 Surface" }
        require(w > 0 && h > 0 && d > 0) { "잘못된 크기 ${w}x$h@$d" }
        releaseDisplay()

        // DisplayManager(Context) 는 hidden 생성자. 패키지명을 shell 로 맞춘 컨텍스트로 만들어야
        // DisplayManagerService 의 패키지명/uid 검증을 통과한다.
        val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
        ctor.isAccessible = true
        val dm = ctor.newInstance(shellContext)

        val base = FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
            FLAG_ROTATES_WITH_CONTENT or FLAG_DESTROY_CONTENT_ON_REMOVAL
        var full = base or FLAG_TRUSTED or FLAG_OWN_DISPLAY_GROUP or
            FLAG_ALWAYS_UNLOCKED or FLAG_TOUCH_FEEDBACK_DISABLED
        if (Build.VERSION.SDK_INT >= 34) full = full or FLAG_OWN_FOCUS

        // 가상 기기의 디스플레이로 먼저 만든다. 그래야 폰 화면과 다른 디스플레이 그룹이 돼서
        // 폰 화면이 꺼져도 절전되지 않는다. 안 되면 일반 VirtualDisplay 로.
        if (Build.VERSION.SDK_INT >= 34) {
            val devFlags = base or FLAG_TRUSTED or FLAG_ALWAYS_UNLOCKED or FLAG_TOUCH_FEEDBACK_DISABLED or FLAG_OWN_FOCUS
            for (flags in listOf(devFlags, base or FLAG_TRUSTED, base)) {
                val vd = deviceDisplay.create("AutoDisplay", w, h, d, surface, flags) ?: continue
                display = vd
                dpi = d
                Log.i(TAG, "virtual display #${vd.display.displayId} ${w}x$h@$d flags=0x${flags.toString(16)} (virtual device)")
                return keepOrientation(vd.display.displayId)
            }
        }

        // 기기/버전에 따라 일부 플래그 권한이 없을 수 있어 단계적으로 낮춰서 시도
        val attempts = listOf(full, base or FLAG_TRUSTED or FLAG_OWN_DISPLAY_GROUP, base or FLAG_TRUSTED, base)
        var last: Throwable? = null
        for (flags in attempts) {
            try {
                val vd = dm.createVirtualDisplay("AutoDisplay", w, h, d, surface, flags)
                if (vd != null) {
                    display = vd
                    dpi = d
                    Log.i(TAG, "virtual display #${vd.display.displayId} ${w}x$h@$d flags=0x${flags.toString(16)}")
                    return keepOrientation(vd.display.displayId)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "createVirtualDisplay flags=0x${flags.toString(16)} failed: $t")
                last = t
            }
        }
        throw IllegalStateException("VirtualDisplay 생성 실패: ${last?.message}", last)
    }

    /**
     * 세로 고정 앱이 디스플레이를 세로로 돌리지 못하게 한다. 돌아가면 AA 화면에 옆으로 누워서 나온다.
     * 앱의 방향 요청을 무시하면 디스플레이는 만든 방향 그대로이고, 앱은 그 안에 맞춰 나온다.
     */
    private fun keepOrientation(id: Int): Int {
        val out = exec("/system/bin/cmd", "window", "set-ignore-orientation-request", "-d", id.toString(), "true").trim()
        if (out.isNotEmpty()) Log.w(TAG, "set-ignore-orientation-request: $out")
        return id
    }

    private var client: IBinder? = null
    private val clientDeath = IBinder.DeathRecipient {
        // 앱 프로세스가 죽었다 (재설치, 강제 종료 등). 디스플레이를 남겨 두지 않는다.
        Log.i(TAG, "client died, releasing display and exiting")
        runCatching { releaseDisplay() }
        System.exit(0)
    }

    private fun watchClient(token: IBinder?) {
        if (token == null || token === client) return
        client?.unlinkToDeath(clientDeath, 0)
        runCatching { token.linkToDeath(clientDeath, 0) }
            .onSuccess { client = token }
            .onFailure { clientDeath.binderDied() }
    }

    private fun releaseDisplay() {
        audio.stop()
        display?.let {
            Log.i(TAG, "release display #${it.display.displayId}")
            it.release()
        }
        display = null
        deviceDisplay.close()
    }

    private fun displayId(): Int = display?.display?.displayId ?: -1

    // ---------------------------------------------------------------- launch

    private fun launch(component: String, forceStop: Boolean, resizable: Boolean): String {
        val id = displayId()
        check(id >= 0) { "디스플레이가 없습니다" }
        require(component.contains('/')) { "컴포넌트 형식이 아닙니다: $component" }
        val pkg = component.substringBefore('/')

        // 이미 메인 화면에서 실행 중이면 태스크가 메인 디스플레이로 끌려가므로 필요하면 먼저 종료
        if (forceStop) exec("/system/bin/am", "force-stop", pkg)
        setResizable(pkg, resizable)

        val out = exec(
            "/system/bin/am", "start",
            "--display", id.toString(),
            "--windowingMode", "1",            // FULLSCREEN
            "-a", "android.intent.action.MAIN",
            "-c", "android.intent.category.LAUNCHER",
            "-f", "0x10000000",                // FLAG_ACTIVITY_NEW_TASK
            "-n", component,
        )
        Log.i(TAG, "am start -> $out")
        if (out.contains("Error", ignoreCase = true) || out.contains("Exception")) error(out.trim())
        return out.trim()
    }

    // ---------------------------------------------------------------- tasks

    /** 앱이 뒤로 등으로 끝났는지 보려고, 디스플레이 위에 남은 루트 태스크 수를 센다 */
    private fun taskCount(): Int {
        val id = displayId()
        if (id < 0) return 0
        if (useReflection) {
            try {
                return (rootTasksOnDisplay.invoke(atm, id) as? List<*>)?.size ?: 0
            } catch (t: Throwable) {
                Log.w(TAG, "getAllRootTaskInfosOnDisplay unavailable, using cmd", t)
                useReflection = false
            }
        }
        val out = runCatching { exec("/system/bin/cmd", "activity", "stack", "list") }.getOrNull() ?: return -1
        return Regex("""^RootTask id=\d+ .*\bdisplayId=$id\b""", RegexOption.MULTILINE).findAll(out).count()
    }

    private var useReflection = true
    private val atm: Any by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
    }
    private val rootTasksOnDisplay: Method by lazy {
        atm.javaClass.getMethod("getAllRootTaskInfosOnDisplay", Int::class.javaPrimitiveType)
    }

    /**
     * 가로 고정 앱을 세로 디스플레이에 꽉 채우려면 시스템 레터박스를 꺼야 한다.
     * UNIVERSAL_RESIZABLE_BY_DEFAULT 를 앱별로 켜면 방향/비율 고정이 무시된다.
     * 상태가 바뀔 때만 건드린다 (바꾸면 시스템이 그 앱 프로세스를 종료한다).
     */
    private fun setResizable(pkg: String, on: Boolean) {
        val dump = runCatching { exec("/system/bin/dumpsys", "platform_compat") }.getOrDefault("")
        val line = dump.lineSequence().firstOrNull { it.contains("$UNIVERSAL_RESIZABLE;") }.orEmpty()
        val now = line.contains("$pkg=true")
        if (now == on) return
        val out = exec("/system/bin/am", "compat", if (on) "enable" else "reset", UNIVERSAL_RESIZABLE.toString(), pkg)
        Log.i(TAG, "compat resizable $pkg=$on -> ${out.trim()}")
    }

    private fun exec(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroy()
        return out
    }

    // ---------------------------------------------------------------- input

    private fun injectMotion(action: Int, downTime: Long, eventTime: Long, ids: IntArray, coords: FloatArray) {
        val id = displayId()
        if (id < 0) return
        val n = ids.size
        if (n == 0 || coords.size < n * 2) return

        val props = Array(n) { i ->
            MotionEvent.PointerProperties().apply {
                this.id = ids[i]
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val pcs = Array(n) { i ->
            MotionEvent.PointerCoords().apply {
                x = coords[i * 2]
                y = coords[i * 2 + 1]
                pressure = 1f
                size = 1f
            }
        }
        val ev = MotionEvent.obtain(
            downTime, eventTime, action, n, props, pcs,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        try {
            setDisplayId.invoke(ev, id)
            inject(ev)
        } finally {
            ev.recycle()
        }
    }

    private fun injectKey(keyCode: Int) {
        val id = displayId()
        if (id < 0) return
        val now = SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val ev = KeyEvent(
                now, now, action, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD,
            )
            setDisplayId.invoke(ev, id)
            inject(ev)
        }
    }

    private val setDisplayId: Method by lazy {
        InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
    }

    /** Android 14+ : InputManagerGlobal, 13 : InputManager.getInstance() */
    private val inject: (InputEvent) -> Unit by lazy {
        val mode = 0 // INJECT_INPUT_EVENT_MODE_ASYNC
        try {
            val cls = Class.forName("android.hardware.input.InputManagerGlobal")
            val inst = cls.getMethod("getInstance").invoke(null)
            val m = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            val f: (InputEvent) -> Unit = { e -> m.invoke(inst, e, mode) }
            f
        } catch (_: ReflectiveOperationException) {
            val cls = Class.forName("android.hardware.input.InputManager")
            val inst = cls.getDeclaredMethod("getInstance").invoke(null)
            val m = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            val f: (InputEvent) -> Unit = { e -> m.invoke(inst, e, mode) }
            f
        }
    }

    // ---------------------------------------------------------------- helpers

    /** AudioManager(Context) 는 hidden 생성자. 패키지명을 shell 로 맞춘 컨텍스트로 만든다 */
    private fun newAudioManager(): AudioManager = runCatching {
        val ctor = AudioManager::class.java.getDeclaredConstructor(Context::class.java)
        ctor.isAccessible = true
        ctor.newInstance(shellContext)
    }.getOrElse {
        Log.w(TAG, "AudioManager(Context) failed, falling back", it)
        shellContext.getSystemService(AudioManager::class.java)
    }

    private fun readSurface(p: Parcel): Surface? =
        if (p.readInt() != 0) Surface.CREATOR.createFromParcel(p) else null

    private fun systemContext(): Context {
        val at = Class.forName("android.app.ActivityThread")
        val current = at.getMethod("currentActivityThread").invoke(null)
            ?: at.getMethod("systemMain").invoke(null)
        return at.getMethod("getSystemContext").invoke(current) as Context
    }

    /** 호출 uid(shell) 의 패키지명을 내세우는 컨텍스트 */
    private class ShellContext(base: Context) : ContextWrapper(base) {
        private val pkg: String = runCatching {
            base.packageManager.getPackagesForUid(Process.myUid())?.firstOrNull()
        }.getOrNull() ?: "com.android.shell"

        override fun getPackageName(): String = pkg
        override fun getOpPackageName(): String = pkg
        override fun getAttributionSource(): AttributionSource =
            AttributionSource.Builder(Process.myUid()).setPackageName(pkg).build()
        override fun getApplicationContext(): Context = this
    }

    companion object {
        private const val TAG = "AutoDisplay.Shell"
        private const val UNIVERSAL_RESIZABLE = 357141415L

        // DisplayManager.VIRTUAL_DISPLAY_FLAG_* (일부 hidden)
        private const val FLAG_PUBLIC = 1 shl 0
        private const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val FLAG_TRUSTED = 1 shl 10              // API 33, 다른 앱 실행/입력에 필요
        private const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11    // API 33, 폰 화면이 꺼져도 이 디스플레이는 켜진 채
        private const val FLAG_ALWAYS_UNLOCKED = 1 shl 12      // API 33, 잠금화면에 가려지지 않음
        private const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
        private const val FLAG_OWN_FOCUS = 1 shl 14            // API 34, 메인 화면과 포커스 분리
    }
}
