package dev.autodisplay.core

import android.content.Context

class Prefs(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("autodisplay", Context.MODE_PRIVATE)

    /** "패키지/액티비티" (ComponentName.flattenToString) */
    var component: String
        get() = p.getString("component", "").orEmpty()
        set(v) = p.edit().putString("component", v).apply()

    var width: Int
        get() = p.getInt("width", 800)
        set(v) = p.edit().putInt("width", v).apply()

    var height: Int
        get() = p.getInt("height", 400)
        set(v) = p.edit().putInt("height", v).apply()

    var dpi: Int
        get() = p.getInt("dpi", 160)
        set(v) = p.edit().putInt("dpi", v).apply()

    /** AA stable area 크기에 맞춰 디스플레이 크기를 자동으로 바꿀지 */
    var autoFit: Boolean
        get() = p.getBoolean("autoFit", true)
        set(v) = p.edit().putBoolean("autoFit", v).apply()

    var forceStop: Boolean
        get() = p.getBoolean("forceStop", false)
        set(v) = p.edit().putBoolean("forceStop", v).apply()

    /** 최근에 실행한 앱 (앞이 최신). AA 앱 선택 목록 맨 위에 보여 준다 */
    val recent: List<String>
        get() = p.getString("recent", "").orEmpty().split('\n').filter { it.isNotEmpty() }

    fun addRecent(component: String) {
        val list = (listOf(component) + recent.filter { it != component }).take(10)
        p.edit().putString("recent", list.joinToString("\n")).apply()
    }

    fun config(w: Int = width, h: Int = height) =
        DisplaySession.Config(component, w, h, dpi, forceStop)
}
