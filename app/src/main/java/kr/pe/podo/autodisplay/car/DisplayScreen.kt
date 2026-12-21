package kr.pe.podo.autodisplay.car

import android.content.SharedPreferences
import android.graphics.PointF
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.Surface
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kr.pe.podo.autodisplay.R
import kr.pe.podo.autodisplay.core.DisplaySession
import kr.pe.podo.autodisplay.core.Prefs
import java.util.concurrent.Executors

/**
 * AA 화면 하나로 두 가지를 보여 준다.
 *
 * - 실행 중이 아닐 때: 즐겨찾기 5칸 + 최근 실행 5칸 그리드를 직접 그린다. 칸을 탭하면 그 앱을 실행.
 * - 실행 중일 때: Surface 를 [DisplaySession] 출력으로 붙이고, 제스처를 터치로 바꿔 넘긴다.
 *   가상 디스플레이는 Surface 전체 크기로 만든다.
 *
 * NavigationTemplate 은 버튼이 최소 1개 있어야 해서 '뒤로' 하나만 둔다. 뒤로로 앱이 끝나
 * 디스플레이가 비면 [DisplaySession] 이 알아서 중지하고, 여기서 다시 그리드로 돌아온다.
 * 중지·설정 등 나머지 조작은 폰 앱에서 한다.
 */
class DisplayScreen(carContext: CarContext) : Screen(carContext), SurfaceCallback {
    private val prefs = Prefs(carContext)
    private val main = Handler(Looper.getMainLooper())
    private val launcher = LauncherRenderer()
    private val painter = Executors.newSingleThreadExecutor { Thread(it, "launcher-paint") }

    private var surface: Surface? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    /** AA 가 알려 준, 카드/버튼에 가리지 않는 영역 (surface 좌표) */
    private var visibleArea: Rect? = null
    private var cells: List<LauncherPainter.Cell> = emptyList()
    private var paintGen = 0
    /** 그리드에서 앱을 눌러 시작하는 중 (아직 isRunning 이 아님) */
    private var starting = false
    private val stuckCheck = Runnable { checkStuckSurface() }

    private val runningListener: (Boolean) -> Unit = { applyMode() }
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "favorites" || key == "recent") repaintLauncher()
        if (key == "audioGuidance") invalidate()
    }

    init {
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
        DisplaySession.addRunningListener(runningListener)
        prefs.addListener(prefsListener)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                main.removeCallbacks(stuckCheck)
                DisplaySession.removeRunningListener(runningListener)
                prefs.removeListener(prefsListener)
                DisplaySession.detachOutput(this@DisplayScreen)
                launcher.release()
                painter.shutdown()
            }
        })
    }

    override fun onGetTemplate(): Template {
        val back = Action.Builder()
            .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_back)).build())
            .setOnClickListener { if (DisplaySession.isRunning) DisplaySession.touch.key(KeyEvent.KEYCODE_BACK) }
            .build()
        // 맵 제스처(onScroll/onScale)를 받으려면 PAN 액션이 있어야 한다
        val guidance = prefs.audioGuidance
        val audio = Action.Builder()
            .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext,
                if (guidance) R.drawable.ic_audio_nav else R.drawable.ic_audio_media)).build())
            .setOnClickListener {
                val on = !prefs.audioGuidance
                prefs.audioGuidance = on // 리스너가 invalidate
                DisplaySession.refreshAudio(carContext)
                CarToast.makeText(carContext, if (on) "앱 소리 → 내비 안내" else "앱 소리 → 원래대로(음악)", CarToast.LENGTH_SHORT).show()
            }
            .build()

        val strip = ActionStrip.Builder()
        if (portrait) {
            // 세로 화면 전용: 세로 꽉 채우기 <-> 가로 캔버스. 누르면 앱을 새로 띄운다
            val full = prefs.portraitFull
            strip.addAction(Action.Builder()
                .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext,
                    if (full) R.drawable.ic_orient_portrait else R.drawable.ic_orient_landscape)).build())
                .setOnClickListener { toggleOrientation() }
                .build())
        }
        strip.addAction(audio).addAction(back)

        val mapActions = ActionStrip.Builder().addAction(Action.PAN).build()
        return NavigationTemplate.Builder()
            .setActionStrip(strip.build())
            .setMapActionStrip(mapActions)
            .build()
    }

    // ---------------------------------------------------------------- surface

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        val s = container.surface ?: return
        surface = s
        val wasPortrait = portrait
        surfaceWidth = container.width
        surfaceHeight = container.height
        if (portrait != wasPortrait) invalidate() // 세로 화면이면 방향 토글 버튼을 넣는다
        Log.i(TAG, "surface ${container.width}x${container.height} dpi=${container.dpi}")
        applyMode()
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        Log.d(TAG, "stable area $stableArea")
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        Log.d(TAG, "visible area $visibleArea")
        this.visibleArea = Rect(visibleArea)
        if (DisplaySession.isRunning || starting) applyMode()
        else if (surface != null) repaintLauncher()
    }

    /**
     * 가상 디스플레이를 그릴 영역. 옆에 음악 카드가 붙거나 작은 창이 되어 보이는 영역이 줄면 그 안에
     * 꽉 채워 그린다 (비율은 무시, 디스플레이 크기는 그대로, 터치는 relay 가 같은 비율로 되돌린다).
     * 위쪽 버튼이 나왔다 숨었다 하며 바뀌는 윗변과 가장자리 몇 픽셀 여백은 무시한다.
     * null 이면 Surface 전체.
     */
    private fun contentRect(): Rect? {
        val v = visibleArea ?: return null
        val w = surfaceWidth
        val h = surfaceHeight
        if (w <= 0 || h <= 0 || v.isEmpty) return null
        val top = if (v.top > h * 0.3f) v.top else 0 // 버튼 줄(약 h*0.2) 보다 크게 가릴 때만
        // AA 가 주는 보이는 영역은 카드 안쪽 여백(모서리)만큼 줄어 있다. 카드는 그 바깥까지 Surface 를 보여 주므로
        // 가장자리에 가까운 변은 Surface 끝까지, 다른 카드와 맞닿은 변은 같은 여백만큼 바깥으로 늘린다.
        val snap = maxOf(48, (minOf(w, h) * 0.08f).toInt())
        val padX = v.left.takeIf { it in 0..snap } ?: (w - v.right).takeIf { it in 0..snap } ?: 0
        val left = if (v.left <= snap) 0 else (v.left - padX).coerceAtLeast(0)
        val right = if (w - v.right <= snap) w else (v.right + padX).coerceAtMost(w)
        val bottom = if (h - v.bottom <= snap) h else v.bottom
        val r = Rect(left, top, right, bottom)
        if (r.isEmpty) return null
        val full = r.width() >= w * 0.9f && r.height() >= h * 0.9f
        return if (full) null else r
    }

    /** AA 화면이 세로형인가 */
    private val portrait: Boolean get() = surfaceHeight > surfaceWidth && surfaceWidth > 0

    /** 세로 화면에서 가로 캔버스로 띄우는 중인가 (그때만 비율 유지 + 레터박스) */
    private val landscapeCanvas: Boolean get() = portrait && !prefs.portraitFull

    /** 지금 만들 디스플레이 크기. 보이는 영역(없으면 Surface 전체), 세로 화면의 가로 캔버스면 그 폭의 가로형 */
    private fun areaSize(): Pair<Int, Int> {
        val (w, h) = contentRect()?.let { it.width() to it.height() } ?: (surfaceWidth to surfaceHeight)
        return if (landscapeCanvas) w to (w * LANDSCAPE_RATIO).toInt() else w to h
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) {
        Log.i(TAG, "surface destroyed (display stays alive)")
        main.removeCallbacks(stuckCheck)
        surface = null
        launcher.detach()
        DisplaySession.detachOutput(this)
    }

    /** 실행 상태에 맞춰 Surface 를 런처 또는 가상 디스플레이 중계기에 준다 */
    private fun applyMode() {
        val s = surface ?: return
        if (DisplaySession.isRunning || starting) {
            launcher.detach()
            DisplaySession.attachOutput(this, DisplaySession.PRIORITY_CAR, s, surfaceWidth, surfaceHeight, contentRect(),
                fill = !landscapeCanvas)
            // 디스플레이 크기는 처음 AA 에 맞출 때 한 번만 바꾼다. 그 뒤로 AA 화면이 줄거나 비율이 바뀌어도
            // 앱 화면(캔버스)은 그대로 두고 그 영역에 꽉 채워 그린다 (리사이즈는 앱 재생성/재배치를 부른다).
            if (prefs.autoFit && DisplaySession.isRunning && !DisplaySession.sizeLocked) {
                val (w, h) = areaSize()
                DisplaySession.requestResize(w, h)
                DisplaySession.sizeLocked = true
            }
            main.removeCallbacks(stuckCheck)
            main.postDelayed(stuckCheck, STUCK_CHECK_MS)
        } else {
            DisplaySession.detachOutput(this)
            launcher.attach(s, surfaceWidth, surfaceHeight)
            repaintLauncher()
        }
    }

    private fun repaintLauncher() {
        val w = surfaceWidth
        val h = surfaceHeight
        if (w <= 0 || h <= 0) return
        val favorites = prefs.favorites.take(LauncherPainter.COLUMNS)
        val recents = prefs.recent.filter { it !in favorites }.take(LauncherPainter.COLUMNS)
        // 옆 카드에 가리는 쪽은 비우고 보이는 가로 범위에만 그리드를 놓는다
        val v = visibleArea
        val left = v?.left?.coerceIn(0, w) ?: 0
        val right = v?.right?.coerceIn(left + 1, w) ?: w
        val gen = ++paintGen
        painter.execute {
            val r = runCatching { LauncherPainter.paint(carContext, w, h, favorites, recents, left, right) }
                .onFailure { Log.e(TAG, "launcher paint failed", it) }.getOrNull() ?: return@execute
            main.post {
                if (gen != paintGen || DisplaySession.isRunning || starting) return@post
                cells = r.cells
                launcher.show(r.bitmap)
            }
        }
    }

    // ---------------------------------------------------------------- gestures

    override fun onClick(x: Float, y: Float) {
        Log.d(TAG, "click $x,$y")
        if (DisplaySession.isRunning) {
            DisplaySession.map(this, x, y)?.let { DisplaySession.touch.click(it.x, it.y) }
        } else if (!starting) {
            cells.firstOrNull { it.rect.contains(x, y) }?.let { launch(it.component) }
        }
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        if (!DisplaySession.isRunning) return
        val s = DisplaySession.outputToDisplayScale()
        DisplaySession.touch.scroll(distanceX * s, distanceY * s)
    }

    override fun onFling(velocityX: Float, velocityY: Float) {
        if (!DisplaySession.isRunning) return
        val s = DisplaySession.outputToDisplayScale()
        DisplaySession.touch.fling(velocityX * s, velocityY * s)
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        if (!DisplaySession.isRunning) return
        // 키/로터리 입력이면 focus 가 -1 로 온다
        val p = if (focusX < 0 || focusY < 0) {
            PointF(DisplaySession.width / 2f, DisplaySession.height / 2f)
        } else {
            DisplaySession.map(this, focusX, focusY) ?: return
        }
        DisplaySession.touch.scale(p.x, p.y, scaleFactor)
    }

    // ---------------------------------------------------------------- launch

    private fun toggleOrientation() {
        val full = !prefs.portraitFull
        prefs.portraitFull = full
        invalidate()
        CarToast.makeText(carContext, if (full) "세로로 꽉 채우기" else "가로 캔버스", CarToast.LENGTH_SHORT).show()
        val running = DisplaySession.component ?: prefs.component.takeIf { DisplaySession.isRunning }
        if (running != null && !starting) {
            DisplaySession.stop(carContext)
            launch(running)
        } else {
            applyMode()
        }
    }

    private fun launch(component: String) {
        Log.i(TAG, "launch from grid: $component")
        prefs.component = component
        starting = true
        applyMode() // 런처를 떼고 중계기 출력으로 붙여 둔다
        // 작은 창/분할 화면에서 새로 실행하면 지금 보이는 영역 비율로 만든다
        val (w, h) = areaSize()
        // 세로 화면에서 세로로 꽉 채울 때는 가로 고정 앱의 시스템 레터박스를 끈다
        val resizable = portrait && prefs.portraitFull
        val cfg = if (prefs.autoFit && w > 0 && h > 0) prefs.config(w, h, resizable) else prefs.config(resizable = resizable)
        DisplaySession.sizeLocked = prefs.autoFit && w > 0 && h > 0
        DisplaySession.start(carContext, cfg) { err ->
            starting = false
            if (err != null) {
                toast("실행 실패: ${err.message}")
                applyMode()
            }
        }
    }

    /**
     * 앱 프로세스가 재시작되면 호스트가 넘겨 준 Surface 에 이전 연결이 남아 그릴 수 없는 경우가 있다.
     * 호스트가 같은 Surface 를 계속 주므로 여기서는 고칠 수 없고, 다른 AA 앱에 갔다 오면 새로 받는다.
     */
    private fun checkStuckSurface() {
        if (DisplaySession.isOutputStuck(this)) {
            toast("AA 화면에 연결하지 못했습니다. 다른 앱에 갔다가 돌아와 주세요")
        }
    }

    private fun toast(msg: String) {
        runCatching { CarToast.makeText(carContext, msg, CarToast.LENGTH_LONG).show() }
    }

    private companion object {
        const val TAG = "AutoDisplay.Car"
        const val STUCK_CHECK_MS = 4000L
        /** 세로 화면의 가로 캔버스 높이 비율 (800x480 헤드유닛과 같은 비) */
        const val LANDSCAPE_RATIO = 0.6f
    }
}
