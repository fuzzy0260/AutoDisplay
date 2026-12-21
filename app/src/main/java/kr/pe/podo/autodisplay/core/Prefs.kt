package kr.pe.podo.autodisplay.core

import android.content.Context
import android.content.SharedPreferences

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

    /** 띄운 앱 소리를 AA 내비 안내 채널로 보낼지 */
    /** 세로 AA 화면에서 앱을 세로로 꽉 채울지(true), 가로 캔버스로 띄울지(false) */
    var portraitFull: Boolean
        get() = p.getBoolean("portraitFull", true)
        set(v) = p.edit().putBoolean("portraitFull", v).apply()

    var audioGuidance: Boolean
        get() = p.getBoolean("audioGuidance", true)
        set(v) = p.edit().putBoolean("audioGuidance", v).apply()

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

    /** AA 첫 화면 윗줄에 보여 줄 즐겨찾기 (최대 [MAX_FAVORITES]개, 넣은 순서) */
    var favorites: List<String>
        get() = p.getString("favorites", "").orEmpty().split('\n').filter { it.isNotEmpty() }
        set(v) = p.edit().putString("favorites", v.take(MAX_FAVORITES).joinToString("\n")).apply()

    /** 즐겨찾기 넣기/빼기. 결과 상태를 돌려주고, 꽉 차서 못 넣으면 null */
    fun toggleFavorite(component: String): Boolean? {
        val list = favorites
        return when {
            component in list -> { favorites = list - component; false }
            list.size >= MAX_FAVORITES -> null
            else -> { favorites = list + component; true }
        }
    }

    /** 태블릿 모드로 띄울 앱 패키지들. 화면을 태블릿 크기(폭 600dp 이상)로 만들어 세로 고정 앱도 가로 전체를 쓰게 한다 */
    private val tabletApps: Set<String>
        get() = p.getStringSet("tabletApps", emptySet()).orEmpty()

    fun isTablet(component: String): Boolean = component.substringBefore('/') in tabletApps

    fun setTablet(component: String, on: Boolean) {
        val pkg = component.substringBefore('/')
        if (pkg.isEmpty()) return
        p.edit().putStringSet("tabletApps", if (on) tabletApps + pkg else tabletApps - pkg).apply()
    }

    fun addListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        p.registerOnSharedPreferenceChangeListener(l)

    fun removeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) =
        p.unregisterOnSharedPreferenceChangeListener(l)

    fun config(w: Int = width, h: Int = height, resizable: Boolean = true, component: String = this.component) =
        DisplaySession.Config(component, w, h, dpi, forceStop, resizable, isTablet(component))

    companion object {
        const val MAX_FAVORITES = 5
        /** Android 16 이 앱의 방향 고정을 무시하는 최소 화면 폭 */
        private const val TABLET_SW_DP = 600

        /** 태블릿 모드 밀도: 짧은 변이 [TABLET_SW_DP] 이상이 되도록 낮춘다 (원래 밀도보다 높이지는 않는다) */
        fun tabletDpi(w: Int, h: Int, dpi: Int): Int =
            minOf(dpi, minOf(w, h) * 160 / TABLET_SW_DP).coerceAtLeast(60)
    }
}
