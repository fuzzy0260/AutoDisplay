package dev.autodisplay.car

import android.graphics.PointF
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.autodisplay.core.DisplaySession
import dev.autodisplay.core.Prefs

/**
 * AA 화면. Surface 를 [DisplaySession] 에 출력으로 붙이고, 제스처를 터치로 바꿔 넘긴다.
 *
 * 이 Screen 이 사라져도(다른 AA 앱으로 전환 등) 출력만 떨어지고 디스플레이는 유지된다.
 */
class DisplayScreen(carContext: CarContext) : Screen(carContext), SurfaceCallback {
    private val prefs = Prefs(carContext)
    private val main = Handler(Looper.getMainLooper())
    private var stable: Rect? = null
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private val autoStart = Runnable { ensureStarted() }

    init {
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                main.removeCallbacks(autoStart)
                DisplaySession.detachOutput(this@DisplayScreen)
            }
        })
    }

    override fun onGetTemplate(): Template {
        val actions = ActionStrip.Builder()
            .addAction(
                Action.Builder().setTitle("뒤로")
                    .setOnClickListener { DisplaySession.touch.key(KeyEvent.KEYCODE_BACK) }
                    .build()
            )
            .addAction(
                Action.Builder().setTitle("재실행")
                    .setOnClickListener { start(force = true) }
                    .build()
            )
            .build()
        // 맵 제스처(onScroll/onScale)를 받으려면 PAN 액션이 있어야 한다
        val mapActions = ActionStrip.Builder().addAction(Action.PAN).build()
        return NavigationTemplate.Builder()
            .setActionStrip(actions)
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
        DisplaySession.attachOutput(this, DisplaySession.PRIORITY_CAR, surface, surfaceWidth, surfaceHeight, stable)
        // stable area 가 곧 따라오므로 잠깐 기다렸다가 그 크기로 시작
        main.removeCallbacks(autoStart)
        main.postDelayed(autoStart, 600)
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        Log.i(TAG, "stable area $stableArea")
        stable = Rect(stableArea)
        DisplaySession.setContentRect(this, stableArea)
        if (prefs.autoFit && DisplaySession.isRunning) {
            DisplaySession.requestResize(stableArea.width(), stableArea.height())
        }
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        Log.d(TAG, "visible area $visibleArea")
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) {
        Log.i(TAG, "surface destroyed (display stays alive)")
        DisplaySession.detachOutput(this)
    }

    // ---------------------------------------------------------------- gestures

    override fun onClick(x: Float, y: Float) {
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

    // ---------------------------------------------------------------- start

    private fun ensureStarted() {
        if (!DisplaySession.isRunning) start(force = false)
    }

    private fun start(force: Boolean) {
        if (prefs.component.isEmpty()) {
            toast("폰의 AutoDisplay 앱에서 실행할 앱을 먼저 고르세요")
            return
        }
        if (DisplaySession.isRunning && !force) return
        val s = stable
        val cfg = if (prefs.autoFit && s != null && !s.isEmpty) {
            prefs.config(s.width(), s.height())
        } else {
            prefs.config()
        }
        DisplaySession.start(carContext, cfg) { err ->
            if (err != null) toast("실행 실패: ${err.message}")
        }
    }

    private fun toast(msg: String) {
        runCatching { CarToast.makeText(carContext, msg, CarToast.LENGTH_LONG).show() }
    }

    private companion object {
        const val TAG = "AutoDisplay.Car"
    }
}
