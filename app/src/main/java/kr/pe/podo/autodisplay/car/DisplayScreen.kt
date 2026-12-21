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

        val mapActions = ActionStrip.Builder().addAction(Action.PAN).build()
        return NavigationTemplate.Builder()
            .setActionStrip(ActionStrip.Builder().addAction(audio).addAction(back).build())
            .setMapActionStrip(mapActions)
            .build()
    }

    // ---------------------------------------------------------------- surface

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        val s = container.surface ?: return
        surface = s
        surfaceWidth = container.width
        surfaceHeight = container.height
        Log.i(TAG, "surface ${container.width}x${container.height} dpi=${container.dpi}")
        applyMode()
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        Log.d(TAG, "stable area $stableArea")
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        Log.d(TAG, "visible area $visibleArea")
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
            DisplaySession.attachOutput(this, DisplaySession.PRIORITY_CAR, s, surfaceWidth, surfaceHeight, null)
            if (prefs.autoFit && DisplaySession.isRunning) DisplaySession.requestResize(surfaceWidth, surfaceHeight)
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
        val gen = ++paintGen
        painter.execute {
            val r = runCatching { LauncherPainter.paint(carContext, w, h, favorites, recents) }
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

    private fun launch(component: String) {
        Log.i(TAG, "launch from grid: $component")
        prefs.component = component
        starting = true
        applyMode() // 런처를 떼고 중계기 출력으로 붙여 둔다
        val cfg = if (prefs.autoFit && surfaceWidth > 0 && surfaceHeight > 0) {
            prefs.config(surfaceWidth, surfaceHeight)
        } else {
            prefs.config()
        }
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
    }
}
