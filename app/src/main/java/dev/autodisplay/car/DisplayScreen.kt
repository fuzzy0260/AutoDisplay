package dev.autodisplay.car

import android.graphics.PointF
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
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
import dev.autodisplay.R
import dev.autodisplay.core.DisplaySession
import dev.autodisplay.core.Prefs

/**
 * AA 화면. Surface 를 [DisplaySession] 에 출력으로 붙이고, 제스처를 터치로 바꿔 넘긴다.
 *
 * - 가상 디스플레이는 stable area 가 아니라 Surface 전체 크기로 만든다.
 * - 조작 버튼은 두지 않는다 (중지·앱 변경은 폰 앱에서). NavigationTemplate 이 액션을 최소 1개
 *   요구하므로 투명한 자리채움 액션 하나만 넣는다.
 * - 이 Screen 이 사라져도(다른 AA 앱으로 전환 등) 출력만 떨어지고 디스플레이는 유지된다.
 * - 폰에서 중지하면 앱 선택 화면으로 돌아간다.
 *
 * @param launch true 면 Surface 가 생기는 대로 [Prefs.component] 앱을 (다시) 실행한다.
 */
class DisplayScreen(carContext: CarContext, private val launch: Boolean) : Screen(carContext), SurfaceCallback {
    private val prefs = Prefs(carContext)
    private val main = Handler(Looper.getMainLooper())
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var launched = false
    private val autoStart = Runnable { ensureStarted() }
    private val stuckCheck = Runnable { checkStuckSurface() }

    private val runningListener: (Boolean) -> Unit = { running ->
        if (!running) backToPicker()
    }

    init {
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
        DisplaySession.addRunningListener(runningListener)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                main.removeCallbacks(autoStart)
                main.removeCallbacks(stuckCheck)
                DisplaySession.removeRunningListener(runningListener)
                DisplaySession.detachOutput(this@DisplayScreen)
            }
        })
    }

    override fun onGetTemplate(): Template {
        val blank = Action.Builder()
            .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_blank)).build())
            .setOnClickListener { }
            .build()
        // 맵 제스처(onScroll/onScale)를 받으려면 PAN 액션이 있어야 한다
        val mapActions = ActionStrip.Builder().addAction(Action.PAN).build()
        return NavigationTemplate.Builder()
            .setActionStrip(ActionStrip.Builder().addAction(blank).build())
            .setMapActionStrip(mapActions)
            .setPanModeListener { Log.d(TAG, "pan mode = $it") }
            .build()
    }

    // ---------------------------------------------------------------- surface

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        val surface = container.surface ?: return
        surfaceWidth = container.width
        surfaceHeight = container.height
        Log.i(TAG, "surface ${container.width}x${container.height} dpi=${container.dpi}")
        // content = null: Surface 전체에 그린다
        DisplaySession.attachOutput(this, DisplaySession.PRIORITY_CAR, surface, surfaceWidth, surfaceHeight, null)
        if (prefs.autoFit && DisplaySession.isRunning) {
            DisplaySession.requestResize(surfaceWidth, surfaceHeight)
        }
        main.removeCallbacks(autoStart)
        main.post(autoStart)
        main.removeCallbacks(stuckCheck)
        main.postDelayed(stuckCheck, STUCK_CHECK_MS)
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
        DisplaySession.detachOutput(this)
    }

    // ---------------------------------------------------------------- gestures

    override fun onClick(x: Float, y: Float) {
        Log.d(TAG, "click $x,$y")
        DisplaySession.map(this, x, y)?.let { DisplaySession.touch.click(it.x, it.y) }
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        val s = DisplaySession.outputToDisplayScale()
        DisplaySession.touch.scroll(distanceX * s, distanceY * s)
    }

    override fun onFling(velocityX: Float, velocityY: Float) {
        val s = DisplaySession.outputToDisplayScale()
        DisplaySession.touch.fling(velocityX * s, velocityY * s)
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        // 키/로터리 입력이면 focus 가 -1 로 온다
        val p = if (focusX < 0 || focusY < 0) {
            PointF(DisplaySession.width / 2f, DisplaySession.height / 2f)
        } else {
            DisplaySession.map(this, focusX, focusY) ?: return
        }
        DisplaySession.touch.scale(p.x, p.y, scaleFactor)
    }

    // ---------------------------------------------------------------- start / stop

    private fun ensureStarted() {
        val force = launch && !launched
        if (DisplaySession.isRunning && !force) return
        if (prefs.component.isEmpty()) {
            backToPicker()
            return
        }
        launched = true
        val cfg = if (prefs.autoFit && surfaceWidth > 0 && surfaceHeight > 0) {
            prefs.config(surfaceWidth, surfaceHeight)
        } else {
            prefs.config()
        }
        DisplaySession.start(carContext, cfg) { err ->
            if (err != null) toast("실행 실패: ${err.message}")
        }
    }

    private fun backToPicker() {
        val sm = carContext.getCarService(ScreenManager::class.java)
        if (sm.top !== this) return
        if (sm.stackSize > 1) sm.pop() else sm.push(AppPickerScreen(carContext))
    }

    /**
     * 앱 프로세스가 재시작되면 호스트가 넘겨 준 Surface 에 이전 연결이 남아 그릴 수 없는 경우가 있다.
     * 호스트가 같은 Surface 를 계속 주므로 여기서는 고칠 수 없고, 다른 AA 앱에 갔다 오면 새로 받는다.
     */
    private fun checkStuckSurface() {
        if (!DisplaySession.isRunning) {
            main.postDelayed(stuckCheck, STUCK_CHECK_MS)
            return
        }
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
