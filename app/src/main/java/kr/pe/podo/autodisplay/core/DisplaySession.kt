package kr.pe.podo.autodisplay.core

import android.content.Context
import android.content.Intent
import android.graphics.PointF
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import kr.pe.podo.autodisplay.DisplayHostService
import java.util.concurrent.Executors

/**
 * 가상 디스플레이 한 개의 수명을 관리하는 프로세스 싱글턴.
 *
 * AA Screen/Session 이나 Activity 가 아니라 여기(포그라운드 서비스가 붙들고 있는 프로세스)에
 * 상태를 둬서, AA 에서 다른 앱으로 갔다 와도 디스플레이와 그 위의 앱이 그대로 살아 있게 한다.
 *
 * 출력(폰 미리보기, AA Surface)은 여러 개 붙을 수 있고, priority 가 가장 높은(같으면 나중에 붙은) 것 하나에만 그린다.
 */
object DisplaySession {
    private const val TAG = "AutoDisplay.Session"

    const val PRIORITY_PREVIEW = 0
    const val PRIORITY_CAR = 10

    data class Config(
        val component: String,
        val width: Int,
        val height: Int,
        val dpi: Int,
        val forceStop: Boolean,
        /** 방향/비율 고정을 무시하게 하는 호환 설정을 켜고 실행 (세로 화면에 가로 고정 앱을 꽉 채울 때) */
        val resizable: Boolean = false,
        /** 태블릿 모드: 밀도를 낮춰 폭 600dp 이상 화면으로 만든다 (세로 고정 앱도 가로 전체 사용) */
        val tablet: Boolean = false,
    ) {
        /** 실제로 디스플레이에 쓸 밀도 */
        fun displayDpi(w: Int = width, h: Int = height): Int = if (tablet) Prefs.tabletDpi(w, h, dpi) else dpi
    }

    private class Output(
        val token: Any,
        val priority: Int,
        var surface: Surface,
        var width: Int,
        var height: Int,
        var content: Rect?,
        val fill: Boolean,
    )

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "display-session") }
    private val main = Handler(Looper.getMainLooper())
    private val outputs = ArrayList<Output>()

    @Volatile private var relay: SurfaceRelay? = null

    @Volatile var displayId = -1; private set
    @Volatile var width = 0; private set
    @Volatile var height = 0; private set
    @Volatile var dpi = 160; private set
    @Volatile private var config: Config? = null
    @Volatile var component: String? = null; private set

    val isRunning: Boolean get() = displayId >= 0

    /** AA 화면에 한 번 맞췄으면 true. 그 뒤로는 크기를 바꾸지 않고 축소해 그린다. stop 하면 풀린다 */
    @Volatile var sizeLocked = false

    val touch = TouchInjector(this)

    /** 상태 문구 (메인 스레드에서 호출) */
    var statusListener: ((String) -> Unit)? = null
    @Volatile var lastStatus: String = "대기 중"; private set

    /** 실행/중지 상태가 바뀔 때 (메인 스레드에서 호출) */
    private val runningListeners = LinkedHashSet<(Boolean) -> Unit>()
    fun addRunningListener(l: (Boolean) -> Unit) { runningListeners += l }
    fun removeRunningListener(l: (Boolean) -> Unit) { runningListeners -= l }
    private fun notifyRunning() {
        val running = isRunning
        main.post { runningListeners.toList().forEach { it(running) } }
    }

    // ---------------------------------------------------------------- lifecycle

    /** 디스플레이가 없으면 만들고, 지정한 앱을 실행한다. 이미 있으면 앱만 (다시) 실행. */
    fun start(context: Context, cfg: Config, done: ((Throwable?) -> Unit)? = null) {
        val app = context.applicationContext
        worker.execute {
            val err = runCatching {
                require(cfg.component.isNotEmpty()) { "실행할 앱이 선택되지 않았습니다" }
                val client = Privileged.awaitClient(8000)
                    ?: error("Shizuku 서비스에 연결하지 못했습니다 (Shizuku 실행/권한 확인)")

                if (!isRunning) {
                    status("디스플레이 생성 중 ${cfg.width}x${cfg.height}@${cfg.displayDpi()}${if (cfg.tablet) " (태블릿)" else ""}")
                    val r = SurfaceRelay()
                    try {
                        val input = r.start(cfg.width, cfg.height)
                        displayId = client.createDisplay(input, cfg.width, cfg.height, cfg.displayDpi())
                    } catch (t: Throwable) {
                        r.release()
                        throw t
                    }
                    relay = r
                    width = cfg.width; height = cfg.height; dpi = cfg.displayDpi(); config = cfg
                    applyActive()
                    startHostService(app)
                }

                // 디스플레이가 이미 있으면 이 앱의 태블릿 모드에 맞게 밀도만 바꾸고, 바뀌었으면 앱을 새로 띄운다
                var restart = cfg.forceStop
                if (config !== cfg) {
                    val d = cfg.displayDpi(width, height)
                    if (d != dpi) {
                        client.resizeDisplay(width, height, d)
                        dpi = d
                        restart = true
                    }
                    config = cfg
                }

                status("앱 실행 중: ${cfg.component}")
                client.launchApp(cfg.component, restart, cfg.resizable)
                component = cfg.component
                applyAudio(app, client)
                Prefs(app).addRecent(cfg.component)
                watchTasks(app)
                notifyRunning()
                status("실행 중 · 디스플레이 #$displayId ${width}x$height · ${cfg.component.substringBefore('/')}")
            }.exceptionOrNull()

            if (err != null) {
                Log.e(TAG, "start failed", err)
                status("오류: ${err.message}")
            }
            main.post { done?.invoke(err) }
        }
    }

    fun stop(context: Context) {
        val app = context.applicationContext
        worker.execute {
            watchGen++
            sizeLocked = false
            runCatching { Privileged.client?.releaseDisplay() }
            relay?.release()
            relay = null
            displayId = -1
            component = null
            notifyRunning()
            status("중지됨")
            app.stopService(Intent(app, DisplayHostService::class.java))
        }
    }

    // ---------------------------------------------------------------- audio

    /** 설정에 따라 띄운 앱 소리를 AA 내비 안내 채널로 돌린다. worker 스레드 */
    private fun applyAudio(app: Context, given: DisplayServiceClient? = null) {
        val client = given ?: Privileged.client ?: return
        val pkg = component?.substringBefore('/')?.takeIf { Prefs(app).audioGuidance && isRunning }
        val err = runCatching { client.redirectAudio(pkg) }.getOrElse { it.message }
        if (err != null) {
            Log.w(TAG, "audio redirect: $err")
            status("소리 안내 채널 전환 실패: $err")
        }
    }

    /** 폰에서 설정을 바꿨을 때 */
    fun refreshAudio(context: Context) {
        val app = context.applicationContext
        worker.execute { applyAudio(app) }
    }

    // ---------------------------------------------------------------- app exit watch

    // worker 스레드에서만 만진다
    private var watchGen = 0
    private var seenTask = false
    private var emptyPolls = 0

    /** 띄운 앱이 뒤로 등으로 끝나 디스플레이가 비면 자동으로 중지한다 */
    private fun watchTasks(app: Context) {
        val gen = ++watchGen
        seenTask = false
        emptyPolls = 0
        scheduleWatch(app, gen)
    }

    private fun scheduleWatch(app: Context, gen: Int) {
        main.postDelayed({ worker.execute { pollTasks(app, gen) } }, WATCH_MS)
    }

    private fun pollTasks(app: Context, gen: Int) {
        if (gen != watchGen || !isRunning) return
        val n = runCatching { Privileged.client?.taskCount() ?: -1 }.getOrDefault(-1)
        if (n < 0) {
            scheduleWatch(app, gen) // 서비스 재연결 중일 수 있다
            return
        }
        if (n > 0) {
            seenTask = true
            emptyPolls = 0
        } else {
            emptyPolls++
            // 한 번 떴다가 사라지면 금방, 아예 안 뜨면(실행 실패, 메인 화면에 떠 버림) 넉넉히 기다린다
            val limit = if (seenTask) EXIT_POLLS else NEVER_SHOWN_POLLS
            if (emptyPolls >= limit) {
                Log.i(TAG, "display is empty (seen=$seenTask), stopping")
                stop(app)
                return
            }
        }
        scheduleWatch(app, gen)
    }

    private const val WATCH_MS = 700L
    private const val EXIT_POLLS = 2
    private const val NEVER_SHOWN_POLLS = 20

    // ---------------------------------------------------------------- resize

    private var pendingW = 0
    private var pendingH = 0
    private val resizeTask = Runnable {
        val w = pendingW
        val h = pendingH
        worker.execute { doResize(w, h) }
    }

    /** 잦은 리사이즈는 앱 재생성을 부르므로 디바운스 */
    fun requestResize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        main.post {
            pendingW = w; pendingH = h
            main.removeCallbacks(resizeTask)
            main.postDelayed(resizeTask, 400)
        }
    }

    private fun doResize(w: Int, h: Int) {
        if (!isRunning || (w == width && h == height)) return
        runCatching {
            relay?.setSourceSize(w, h)
            val d = config?.displayDpi(w, h) ?: dpi
            Privileged.client?.resizeDisplay(w, h, d)
            width = w; height = h; dpi = d
            status("리사이즈 ${w}x$h · 디스플레이 #$displayId")
        }.onFailure { Log.e(TAG, "resize failed", it) }
    }

    // ---------------------------------------------------------------- outputs

    /** fill: 비율을 무시하고 영역을 꽉 채워 그린다 (터치도 같은 비율로 되돌린다) */
    fun attachOutput(token: Any, priority: Int, surface: Surface, w: Int, h: Int, content: Rect? = null, fill: Boolean = false) {
        synchronized(outputs) {
            outputs.removeAll { it.token === token }
            outputs.add(Output(token, priority, surface, w, h, content?.let { Rect(it) }, fill))
        }
        applyActive()
    }

    fun setContentRect(token: Any, content: Rect?) {
        synchronized(outputs) {
            outputs.firstOrNull { it.token === token }?.content = content?.let { Rect(it) }
        }
        applyActive()
    }

    /** onSurfaceDestroyed 안에서 동기로 호출해야 한다 (리턴 후엔 Surface 가 무효) */
    fun detachOutput(token: Any) {
        synchronized(outputs) { outputs.removeAll { it.token === token } }
        applyActive()
    }

    fun isActiveOutput(token: Any): Boolean = activeOutput()?.token === token

    /** 출력 좌표 -> 디스플레이 좌표. token 이 현재 그려지는 출력이 아니면 null */
    fun map(token: Any, x: Float, y: Float): PointF? =
        if (isActiveOutput(token)) relay?.mapToSource(x, y) else null

    /** token 의 Surface 를 붙이려 했지만 아직 그리지 못하는 중 (이전 생산자가 연결을 놓지 않음) */
    fun isOutputStuck(token: Any): Boolean = isActiveOutput(token) && relay?.outputPending == true

    fun outputToDisplayScale(): Float = relay?.outputToSourceScale() ?: 1f

    private fun activeOutput(): Output? = synchronized(outputs) {
        var best: Output? = null
        for (o in outputs) if (best == null || o.priority >= best.priority) best = o
        best
    }

    private fun applyActive() {
        val r = relay ?: return
        val o = activeOutput()
        runCatching {
            if (o == null) r.setOutput(null, 0, 0, null)
            else r.setOutput(o.surface, o.width, o.height, o.content, o.fill)
        }.onFailure { Log.w(TAG, "setOutput failed", it) }
    }

    // ---------------------------------------------------------------- misc

    private fun startHostService(app: Context) {
        // AA 에서만 켜진 경우 백그라운드 FGS 시작 제한에 걸릴 수 있음. 실패해도 동작은 계속.
        runCatching { app.startForegroundService(Intent(app, DisplayHostService::class.java)) }
            .onFailure { Log.w(TAG, "foreground service start failed", it) }
    }

    private fun status(s: String) {
        Log.i(TAG, s)
        lastStatus = s
        main.post { statusListener?.invoke(s) }
    }
}
