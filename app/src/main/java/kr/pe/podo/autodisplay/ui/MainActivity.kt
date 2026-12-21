package kr.pe.podo.autodisplay.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import kr.pe.podo.autodisplay.R
import kr.pe.podo.autodisplay.core.DisplaySession
import kr.pe.podo.autodisplay.core.Prefs
import kr.pe.podo.autodisplay.core.Privileged

/**
 * 설정 + 폰에서 바로 확인하는 테스트 화면.
 * 아래 SurfaceView 가 가상 디스플레이를 보여 주고, 터치는 raw 그대로 넘긴다.
 * AA 가 연결돼 있으면 AA 출력이 우선이라 미리보기는 비어 있다.
 */
class MainActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var spinner: Spinner
    private lateinit var editW: EditText
    private lateinit var editH: EditText
    private lateinit var editDpi: EditText
    private lateinit var autoFit: CheckBox
    private lateinit var forceStop: CheckBox
    private lateinit var audioBox: CheckBox
    private lateinit var tabletBox: CheckBox
    private lateinit var preview: SurfaceView
    private lateinit var favText: TextView
    private lateinit var btnFav: Button

    private var apps: List<Pair<String, String>> = emptyList() // label, component
    private var settingTablet = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        status = findViewById(R.id.status)
        spinner = findViewById(R.id.appSpinner)
        editW = findViewById(R.id.editWidth)
        editH = findViewById(R.id.editHeight)
        editDpi = findViewById(R.id.editDpi)
        autoFit = findViewById(R.id.checkAutoFit)
        forceStop = findViewById(R.id.checkForceStop)
        preview = findViewById(R.id.preview)
        favText = findViewById(R.id.favText)
        btnFav = findViewById(R.id.btnFav)

        tabletBox = findViewById(R.id.checkTablet)
        tabletBox.setOnCheckedChangeListener { _, on ->
            if (settingTablet) return@setOnCheckedChangeListener
            val sel = apps.getOrNull(spinner.selectedItemPosition) ?: return@setOnCheckedChangeListener
            prefs.setTablet(sel.second, on)
            // 지금 띄워 둔 앱이면 바로 새 설정으로 다시 띄운다
            val running = DisplaySession.component
            if (DisplaySession.isRunning && running != null && running.substringBefore('/') == sel.second.substringBefore('/')) {
                DisplaySession.start(this, prefs.config(DisplaySession.width, DisplaySession.height, component = running)) { err ->
                    if (err != null) toast(err.message ?: err.toString())
                }
            }
        }

        loadApps()
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = refreshFavorites()
            override fun onNothingSelected(parent: AdapterView<*>?) = refreshFavorites()
        }
        btnFav.setOnClickListener {
            val sel = apps.getOrNull(spinner.selectedItemPosition) ?: return@setOnClickListener
            if (prefs.toggleFavorite(sel.second) == null) toast("즐겨찾기는 ${Prefs.MAX_FAVORITES}개까지입니다. 먼저 하나를 빼 주세요")
            refreshFavorites()
        }
        editW.setText(prefs.width.toString())
        editH.setText(prefs.height.toString())
        editDpi.setText(prefs.dpi.toString())
        autoFit.isChecked = prefs.autoFit
        forceStop.isChecked = prefs.forceStop
        audioBox = findViewById(R.id.checkAudio)
        audioBox.isChecked = prefs.audioGuidance
        audioBox.setOnCheckedChangeListener { _, on ->
            if (prefs.audioGuidance != on) { prefs.audioGuidance = on; DisplaySession.refreshAudio(this) }
        }

        findViewById<Button>(R.id.btnPerm).setOnClickListener {
            if (!Privileged.shizukuRunning()) toast("Shizuku 앱을 먼저 실행(시작)하세요")
            else if (Privileged.hasPermission()) { Privileged.bind(); toast("이미 권한이 있습니다") }
            else Privileged.requestPermission()
        }
        findViewById<Button>(R.id.btnStart).setOnClickListener {
            if (!save()) return@setOnClickListener
            DisplaySession.start(this, prefs.config()) { err ->
                if (err != null) toast(err.message ?: err.toString())
            }
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener { DisplaySession.stop(this) }
        findViewById<Button>(R.id.btnBack).setOnClickListener { DisplaySession.touch.key(KeyEvent.KEYCODE_BACK) }

        preview.holder.addCallback(this)
        preview.setOnTouchListener { _, ev ->
            DisplaySession.touch.forwardRaw(ev) { x, y -> DisplaySession.map(this, x, y) }
            true
        }

        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /**
     * adb 테스트용:
     *   am start -n kr.pe.podo.autodisplay/.ui.MainActivity --es component pkg/.Activity --ez start true
     */
    private fun handleIntent(intent: Intent?) {
        val component = intent?.getStringExtra(EXTRA_COMPONENT) ?: return
        val idx = apps.indexOfFirst { it.second == component || it.second.substringBefore('/') == component }
        if (idx < 0) { toast("앱을 찾을 수 없습니다: $component"); return }
        spinner.setSelection(idx)
        if (intent.getBooleanExtra(EXTRA_START, false) && save()) {
            DisplaySession.start(this, prefs.config()) { err -> if (err != null) toast(err.message ?: err.toString()) }
        }
    }

    override fun onResume() {
        super.onResume()
        audioBox.isChecked = prefs.audioGuidance
        Privileged.listener = { refresh() }
        DisplaySession.statusListener = { refresh() }
        Privileged.bind()
        refresh()
        refreshFavorites()
    }

    override fun onPause() {
        super.onPause()
        Privileged.listener = null
        DisplaySession.statusListener = null
    }

    /** 즐겨찾기 목록 줄과 버튼 문구 (AA 첫 화면 윗줄에 이 순서로 나온다) */
    private fun refreshFavorites() {
        val favs = prefs.favorites
        val names = favs.map { c -> apps.firstOrNull { it.second == c }?.first ?: c.substringBefore('/') }
        favText.text = "즐겨찾기 ${favs.size}/${Prefs.MAX_FAVORITES}: " + names.joinToString(", ").ifEmpty { "없음" }
        val sel = apps.getOrNull(spinner.selectedItemPosition)
        btnFav.text = if (sel != null && sel.second in favs) "★ 빼기" else "☆ 추가"
        tabletBox.isEnabled = sel != null
        tabletBox.text = "태블릿 모드" + (sel?.let { " (${it.first})" } ?: "")
        settingTablet = true
        tabletBox.isChecked = sel != null && prefs.isTablet(sel.second)
        settingTablet = false
    }

    private fun refresh() {
        val shizuku = when {
            !Privileged.shizukuRunning() -> "Shizuku: 실행 안 됨"
            !Privileged.hasPermission() -> "Shizuku: 권한 없음 → [권한]"
            Privileged.client == null -> "Shizuku: 서비스 연결 중…"
            else -> "Shizuku: 연결됨"
        }
        val out = if (DisplaySession.isRunning && !DisplaySession.isActiveOutput(this)) "\n(다른 출력(AA)에 표시 중)" else ""
        status.text = "$shizuku\n${DisplaySession.lastStatus}$out"
    }

    private fun loadApps() {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        apps = pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != packageName }
            .map {
                it.loadLabel(pm).toString() to
                    ComponentName(it.activityInfo.packageName, it.activityInfo.name).flattenToString()
            }
            .sortedBy { it.first.lowercase() }
        android.util.Log.i("AutoDisplay.UI", "launcher apps: ${apps.size}")
        spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            apps.map { "${it.first}  (${it.second.substringBefore('/')})" },
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        val idx = apps.indexOfFirst { it.second == prefs.component }
        if (idx >= 0) spinner.setSelection(idx)
    }

    private fun save(): Boolean {
        val w = editW.text.toString().toIntOrNull()
        val h = editH.text.toString().toIntOrNull()
        val d = editDpi.text.toString().toIntOrNull()
        if (w == null || h == null || d == null || w < 100 || h < 100 || d < 60) {
            toast("크기/dpi 값을 확인하세요")
            return false
        }
        val sel = apps.getOrNull(spinner.selectedItemPosition)
        if (sel == null) { toast("앱을 고르세요"); return false }
        prefs.component = sel.second
        prefs.width = w
        prefs.height = h
        prefs.dpi = d
        prefs.autoFit = autoFit.isChecked
        prefs.forceStop = forceStop.isChecked
        return true
    }

    // ---------------------------------------------------------------- preview surface

    override fun surfaceCreated(holder: SurfaceHolder) {}

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        DisplaySession.attachOutput(this, DisplaySession.PRIORITY_PREVIEW, holder.surface, width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        DisplaySession.detachOutput(this)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private companion object {
        const val EXTRA_COMPONENT = "component"
        const val EXTRA_START = "start"
    }
}
