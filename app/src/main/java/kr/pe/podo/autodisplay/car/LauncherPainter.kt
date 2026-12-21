package kr.pe.podo.autodisplay.car

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import kotlin.math.max
import kotlin.math.min

/**
 * AA 첫 화면 그림: 윗줄 즐겨찾기 5칸, 아랫줄 최근 실행 5칸.
 * Surface 전체 크기의 Bitmap 과, 탭 판정용 칸 영역을 돌려준다.
 */
object LauncherPainter {
    const val COLUMNS = 5

    class Cell(val rect: RectF, val component: String)
    class Result(val bitmap: Bitmap, val cells: List<Cell>)

    private class App(val component: String, val label: String, val icon: Drawable)

    /** left/right: 그리드를 놓을 가로 범위 (옆에 음악 카드가 붙으면 그 앞까지) */
    fun paint(
        context: Context, w: Int, h: Int, favorites: List<String>, recents: List<String>,
        left: Int = 0, right: Int = w,
    ): Result {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(BG)

        val aw = (right - left).coerceAtLeast(1)
        val side = left + (aw * 0.03f).coerceAtLeast(16f)
        // 위쪽은 AA 버튼(오른쪽 위 원)이 겹치는 자리라 비워 둔다
        // 세로 화면에서도 제목 칸이 지나치게 커지지 않게 폭 기준으로도 제한한다
        val top = min(h * 0.22f, max(aw * 0.16f, 90f))
        val bottom = h - h * 0.04f
        val cellW = (right - side - (side - left)) / COLUMNS
        // 줄 높이는 칸 폭에 비례하게 제한 (세로 화면이면 두 줄이 위쪽에 모인다)
        val secH = min((bottom - top) / 2f, cellW * 1.9f)

        val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LABEL; textSize = secH * 0.12f; typeface = Typeface.DEFAULT_BOLD
        }
        val title = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TITLE; textSize = top * 0.32f; typeface = Typeface.DEFAULT_BOLD
        }
        c.drawText("AutoDisplay", side, top * 0.62f, title)

        val cells = ArrayList<Cell>()
        val favApps = favorites.mapNotNull { resolve(context, it) }
        val recentApps = recents.mapNotNull { resolve(context, it) }

        drawSection(c, label, "즐겨찾기", if (favApps.isEmpty()) "폰의 AutoDisplay 앱에서 추가하세요" else null,
            favApps, emptySlots = true, side, top, secH, cellW, cells)
        drawSection(c, label, "최근 실행", if (recentApps.isEmpty()) "최근 실행한 앱이 없습니다" else null,
            recentApps, emptySlots = false, side, top + secH, secH, cellW, cells)
        return Result(bmp, cells)
    }

    private fun drawSection(
        c: Canvas, label: TextPaint, title: String, hint: String?, apps: List<App>, emptySlots: Boolean,
        left: Float, top: Float, secH: Float, cellW: Float, out: MutableList<Cell>,
    ) {
        val labelBase = top + label.textSize
        c.drawText(title, left + cellW * 0.08f, labelBase, label)
        if (hint != null) {
            val hp = TextPaint(label).apply { color = HINT; typeface = Typeface.DEFAULT }
            val x = left + cellW * 0.08f + label.measureText(title) + label.textSize
            val room = left + cellW * COLUMNS - x
            if (room > hp.textSize) {
                c.drawText(TextUtils.ellipsize(hint, hp, room, TextUtils.TruncateAt.END).toString(), x, labelBase, hp)
            }
        }

        val iconTop = labelBase + secH * 0.08f
        val nameSize = secH * 0.11f
        val icon = min(cellW * 0.5f, secH - (iconTop - top) - nameSize * 2.2f)
        val name = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = NAME; textSize = nameSize; textAlign = Paint.Align.CENTER }
        val slot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SLOT; style = Paint.Style.STROKE; strokeWidth = 2f }
        val plus = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SLOT; textSize = icon * 0.5f; textAlign = Paint.Align.CENTER }

        for (i in 0 until COLUMNS) {
            val cx = left + cellW * (i + 0.5f)
            val r = RectF(cx - icon / 2, iconTop, cx + icon / 2, iconTop + icon)
            val app = apps.getOrNull(i)
            if (app != null) {
                app.icon.setBounds(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt())
                app.icon.draw(c)
                val text = TextUtils.ellipsize(app.label, name, cellW * 0.92f, TextUtils.TruncateAt.END).toString()
                c.drawText(text, cx, r.bottom + nameSize * 1.4f, name)
                // 탭은 칸 전체로 받는다 (운전 중이라 넉넉하게)
                out += Cell(RectF(left + cellW * i, top, left + cellW * (i + 1), top + secH), app.component)
            } else if (emptySlots) {
                val rr = icon * 0.22f
                c.drawRoundRect(r, rr, rr, slot)
                c.drawText("+", cx, r.centerY() + plus.textSize * 0.35f, plus)
            }
        }
    }

    private fun resolve(context: Context, component: String): App? = runCatching {
        val cn = ComponentName.unflattenFromString(component) ?: return null
        val pm = context.packageManager
        val info = pm.getActivityInfo(cn, 0)
        App(component, info.loadLabel(pm).toString(), info.loadIcon(pm))
    }.getOrNull()

    private val BG = Color.rgb(0x10, 0x11, 0x14)
    private val TITLE = Color.rgb(0x5F, 0x63, 0x68)
    private val LABEL = Color.rgb(0x9A, 0xA0, 0xA6)
    private val HINT = Color.rgb(0x5F, 0x63, 0x68)
    private val NAME = Color.rgb(0xE8, 0xEA, 0xED)
    private val SLOT = Color.rgb(0x3A, 0x3D, 0x42)
}
