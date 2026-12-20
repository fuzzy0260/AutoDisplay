package dev.autodisplay.car

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import android.util.Log
import dev.autodisplay.core.DisplaySession
import dev.autodisplay.core.Prefs

/**
 * 아무것도 실행 중이 아닐 때 AA 에 처음 보이는 화면: 가상 디스플레이에 띄울 앱을 고른다.
 * 순서: 실행 중/최근 앱 → 내비·지도로 보이는 앱 → 나머지 이름순. 목록 길이는 호스트 제한을 따른다.
 * 폰에서 실행을 시작하면 실행 화면으로 넘어간다.
 */
class AppPickerScreen(carContext: CarContext) : Screen(carContext) {
    private val prefs = Prefs(carContext)

    private val runningListener: (Boolean) -> Unit = { running ->
        val sm = carContext.getCarService(ScreenManager::class.java)
        if (running && sm.top === this) sm.push(DisplayScreen(carContext, launch = false))
    }

    init {
        DisplaySession.addRunningListener(runningListener)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            // 목록으로 돌아올 때마다 다시 만든다: 방금 쓴 앱이 맨 위로 오게
            override fun onStart(owner: LifecycleOwner) = reload()
            override fun onDestroy(owner: LifecycleOwner) {
                DisplaySession.removeRunningListener(runningListener)
            }
        })
    }

    private class App(val component: String, val label: String, var icon: CarIcon? = null)

    /** 목록은 메인 스레드를 막지 않게 백그라운드에서 한 번 만든다 (아이콘 변환이 무겁다) */
    @Volatile private var apps: List<App>? = null

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var generation = 0

    private fun reload() {
        val gen = ++generation
        Thread({
            val loaded = runCatching { loadApps() }.getOrElse { emptyList() }
            main.post {
                if (gen != generation) return@post
                apps = loaded
                invalidate()
            }
        }, "app-picker").start()
    }

    override fun onGetTemplate(): Template {
        val builder = ListTemplate.Builder()
            .setTitle("실행할 앱")
            .setHeaderAction(Action.APP_ICON)
        val loaded = apps ?: return builder.setLoading(true).build()

        val limit = runCatching {
            carContext.getCarService(ConstraintManager::class.java)
                .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        }.getOrDefault(6).coerceAtMost(MAX_ITEMS)

        val list = ItemList.Builder().setNoItemsMessage("실행할 수 있는 앱이 없습니다")
        for (app in loaded.take(limit)) {
            val row = Row.Builder().setTitle(app.label).setOnClickListener { pick(app.component) }
            app.icon?.let { row.setImage(it) }
            list.addItem(row.build())
        }
        return builder.setSingleList(list.build()).build()
    }

    private fun pick(component: String) {
        prefs.component = component
        val sm = carContext.getCarService(ScreenManager::class.java)
        sm.push(DisplayScreen(carContext, launch = true))
    }

    private fun loadApps(): List<App> {
        val pm = carContext.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val all = pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != carContext.packageName }
            .map { ri: ResolveInfo ->
                ri to App(
                    ComponentName(ri.activityInfo.packageName, ri.activityInfo.name).flattenToString(),
                    ri.loadLabel(pm).toString(),
                )
            }
        val info = all.associate { it.second.component to it.first }
        val apps = all.map { it.second }
        val byComponent = apps.associateBy { it.component }
        // 현재 실행 중인 앱, 최근 앱 순으로 앞에
        val front = (listOfNotNull(DisplaySession.component) + prefs.recent)
            .distinct()
            .mapNotNull { byComponent[it] }
        val rest = apps.filter { it !in front }.sortedBy { it.label.lowercase() }
        val (nav, other) = rest.partition { looksLikeNavigation(it) }
        val ordered = (front + nav + other).take(MAX_ITEMS)
        for (app in ordered) {
            app.icon = runCatching {
                val bmp = info.getValue(app.component).loadIcon(pm).toBitmap(ICON_PX)
                CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
            }.getOrNull()
        }
        Log.d("AutoDisplay.Car", "picker: ${apps.size} apps, showing ${ordered.size}")
        return ordered
    }

    private fun looksLikeNavigation(app: App): Boolean {
        val text = (app.component.substringBefore('/') + " " + app.label).lowercase()
        return NAV_HINTS.any { it in text }
    }

    private companion object {
        const val MAX_ITEMS = 40
        const val ICON_PX = 64
        val NAV_HINTS = listOf(
            "navi", "map", "atlan", "tmap", "waze", "kakaonavi", "inavi", "osmand", "sygic",
            "내비", "네비", "지도", "아틀란", "티맵",
        )
    }

    private fun Drawable.toBitmap(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        setBounds(0, 0, size, size)
        draw(c)
        return bmp
    }
}
