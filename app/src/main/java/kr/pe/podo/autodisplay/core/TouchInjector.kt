package kr.pe.podo.autodisplay.core

import android.graphics.PointF
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.min

/**
 * 터치 전달.
 *
 *  - [forwardRaw]: 폰 미리보기처럼 raw MotionEvent 를 받을 수 있을 때 그대로 전달
 *  - [click]/[scroll]/[fling]/[scale]: Car App Library 는 제스처만 주므로 MotionEvent 를 합성
 *
 * 좌표는 모두 디스플레이 좌표(px). 출력->디스플레이 변환은 호출하는 쪽에서 한다.
 */
class TouchInjector(private val session: DisplaySession) {
    private val thread = HandlerThread("touch-inject").apply { start() }
    private val h = Handler(thread.looper)

    private val client: DisplayServiceClient? get() = Privileged.client
    private val w: Float get() = session.width.toFloat()
    private val hgt: Float get() = session.height.toFloat()

    // ---------------------------------------------------------------- raw

    /** MotionEvent 는 콜백 후 재활용되므로 데이터는 호출 스레드에서 바로 뽑는다 */
    fun forwardRaw(ev: MotionEvent, map: (Float, Float) -> PointF?) {
        val n = ev.pointerCount
        val ids = IntArray(n)
        val coords = FloatArray(n * 2)
        for (i in 0 until n) {
            val p = map(ev.getX(i), ev.getY(i)) ?: return
            ids[i] = ev.getPointerId(i)
            coords[i * 2] = p.x
            coords[i * 2 + 1] = p.y
        }
        val action = ev.action
        val down = ev.downTime
        val time = ev.eventTime
        h.post { client?.injectMotion(action, down, time, ids, coords) }
    }

    fun key(keyCode: Int) {
        h.post { client?.injectKey(keyCode) }
    }

    // ---------------------------------------------------------------- tap

    fun click(x: Float, y: Float) = h.post {
        endDrag(); endScale()
        val down = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, down, x, y)
        h.postDelayed({ send(MotionEvent.ACTION_UP, down, x, y) }, TAP_MS)
    }

    // ---------------------------------------------------------------- drag (scroll / fling)

    private var dragDown = 0L
    private var dragX = 0f
    private var dragY = 0f
    private val dragTimeout = Runnable { endDrag() }

    /**
     * Car App Library onScroll 의 distance 는 GestureDetector 와 같은 의미 (이전 위치 - 현재 위치).
     * 시작 좌표는 안 주므로 화면 가운데에서 손가락을 내린 것으로 친다.
     */
    fun scroll(distanceX: Float, distanceY: Float) = h.post {
        endScale()
        if (dragDown == 0L) beginDrag()
        var nx = dragX - distanceX
        var ny = dragY - distanceY
        if (nx !in EDGE..(w - EDGE) || ny !in EDGE..(hgt - EDGE)) {
            // 가장자리에 닿으면 손을 떼고 가운데에서 다시 시작 (지도 연속 패닝용)
            send(MotionEvent.ACTION_MOVE, dragDown, nx.coerceIn(0f, w - 1), ny.coerceIn(0f, hgt - 1))
            send(MotionEvent.ACTION_UP, dragDown, nx.coerceIn(0f, w - 1), ny.coerceIn(0f, hgt - 1))
            beginDrag()
            nx = dragX - distanceX
            ny = dragY - distanceY
        }
        dragX = nx; dragY = ny
        send(MotionEvent.ACTION_MOVE, dragDown, dragX, dragY)
        h.removeCallbacks(dragTimeout)
        h.postDelayed(dragTimeout, DRAG_IDLE_MS)
    }

    fun fling(velocityX: Float, velocityY: Float) = h.post {
        endScale()
        if (dragDown == 0L) {
            // 스크롤 없이 플링만 온 경우: 가운데에서 짧은 스와이프 합성
            beginDrag()
        }
        // 마지막 MOVE 를 속도 방향으로 한 번 더 밀어서 앱이 계산하는 속도를 맞춘다
        val dt = 0.016f
        repeat(3) {
            dragX = (dragX + velocityX * dt).coerceIn(0f, w - 1)
            dragY = (dragY + velocityY * dt).coerceIn(0f, hgt - 1)
            send(MotionEvent.ACTION_MOVE, dragDown, dragX, dragY)
        }
        endDrag()
    }

    private fun beginDrag() {
        dragDown = SystemClock.uptimeMillis()
        dragX = w / 2f
        dragY = hgt / 2f
        send(MotionEvent.ACTION_DOWN, dragDown, dragX, dragY)
    }

    private fun endDrag() {
        h.removeCallbacks(dragTimeout)
        if (dragDown == 0L) return
        send(MotionEvent.ACTION_UP, dragDown, dragX, dragY)
        dragDown = 0L
    }

    // ---------------------------------------------------------------- pinch (scale)

    private var scaleDown = 0L
    private var focusX = 0f
    private var focusY = 0f
    private var span = 0f
    private val scaleTimeout = Runnable { endScale() }

    /** onScale 의 scaleFactor 는 이벤트마다의 증분 배율 */
    fun scale(fx: Float, fy: Float, factor: Float) = h.post {
        endDrag()
        val maxSpan = min(w, hgt) * 0.9f
        if (scaleDown == 0L) {
            focusX = fx; focusY = fy
            span = min(w, hgt) / 4f
            scaleDown = SystemClock.uptimeMillis()
            val p = pinchPoints()
            send(MotionEvent.ACTION_DOWN, scaleDown, p[0], p[1])
            send(pointerAction(MotionEvent.ACTION_POINTER_DOWN, 1), scaleDown, *p)
        }
        if (abs(factor - 1f) > 1e-4f) span = (span * factor).coerceIn(MIN_SPAN, maxSpan)
        send(MotionEvent.ACTION_MOVE, scaleDown, *pinchPoints())
        h.removeCallbacks(scaleTimeout)
        h.postDelayed(scaleTimeout, SCALE_IDLE_MS)
    }

    private fun pinchPoints(): FloatArray {
        val half = span / 2f
        return floatArrayOf(
            (focusX - half).coerceIn(0f, w - 1), focusY.coerceIn(0f, hgt - 1),
            (focusX + half).coerceIn(0f, w - 1), focusY.coerceIn(0f, hgt - 1),
        )
    }

    private fun endScale() {
        h.removeCallbacks(scaleTimeout)
        if (scaleDown == 0L) return
        val p = pinchPoints()
        send(pointerAction(MotionEvent.ACTION_POINTER_UP, 1), scaleDown, *p)
        send(MotionEvent.ACTION_UP, scaleDown, p[0], p[1])
        scaleDown = 0L
    }

    // ---------------------------------------------------------------- send

    private fun pointerAction(action: Int, index: Int) =
        action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    /** coords = x0, y0, x1, y1 ... 포인터 id 는 0, 1, ... */
    private fun send(action: Int, downTime: Long, vararg coords: Float) {
        val c = client ?: return
        val n = coords.size / 2
        c.injectMotion(action, downTime, SystemClock.uptimeMillis(), IntArray(n) { it }, coords.copyOf())
    }

    private companion object {
        const val TAP_MS = 15L
        const val DRAG_IDLE_MS = 150L
        const val SCALE_IDLE_MS = 200L
        const val EDGE = 2f
        const val MIN_SPAN = 20f
    }
}
