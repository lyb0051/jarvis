package com.jarvis.pikra

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * 피크라 첫 화면 — 토스 앱 스타일 4탭(홈·안경·일기·설정).
 *
 * 하단 탭 바는 항상 보이고 선택된 탭만 파란색이다.
 *  · 홈: 듣기 상태·권한·실시간 진단·음성 명령 안내
 *  · 안경: BLE 연결, 배터리, 안경 사진·동영상 가져오기/내려받기/삭제(확인 창), 명령 로그
 *  · 일기: 피클 그림일기(미니앱) 열기
 *  · 설정: 방해 금지 모드·전체 화면 알림·다른 앱 위에 표시·배터리·호출음·증폭·문자 권한·진단 로그
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    lateinit var ui: TossUi
        private set

    private lateinit var contentHost: FrameLayout
    private lateinit var bottomBar: LinearLayout
    private val tabItems = ArrayList<View>()
    private val tabs = ArrayList<PikraTab>()
    private var currentTab = 0

    private val refreshRunnable = object : Runnable {
        override fun run() {
            try {
                tabs.getOrNull(currentTab)?.refresh()
                updateTabBar()
            } catch (_: Exception) {
            }
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = TossUi(this)
        applySystemBars()
        PikraNotify.ensureChannels(this)
        GlassesManager.init(this)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(refreshRunnable)
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshRunnable)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // 내려받는 중이면 Wi-Fi를 유지하고, 끝나면 GlassesWifi가 스스로 해지한다.
        if (!GlassesWifi.busy) GlassesWifi.releaseNetwork()
        super.onDestroy()
    }

    private fun applySystemBars() {
        try {
            val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            window.statusBarColor = ui.bg
            window.navigationBarColor = ui.bg
            var flags = window.decorView.systemUiVisibility
            flags = if (night) {
                flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            } else {
                flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            }
            window.decorView.systemUiVisibility = flags
        } catch (_: Exception) {
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
        }
        contentHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(contentHost)

        tabs.add(HomeTab(this))
        tabs.add(GlassesTab(this))
        tabs.add(DiaryTab(this))
        tabs.add(SettingsTab(this))
        for (t in tabs) {
            contentHost.addView(t.view)
            t.view.visibility = View.GONE
        }

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(ui.cardColor)
            setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(10))
        }
        val topLine = View(this).apply {
            setBackgroundColor(ui.line)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        }
        root.addView(topLine)
        root.addView(bottomBar)

        val specs = listOf(
            Triple("홈", R.drawable.ic_tab_home, 0),
            Triple("안경", R.drawable.ic_tab_glasses, 1),
            Triple("일기", R.drawable.ic_tab_diary, 2),
            Triple("설정", R.drawable.ic_tab_settings, 3)
        )
        for ((label, iconRes, index) in specs) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, ui.dp(6), 0, ui.dp(2))
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { switchTab(index) }
            }
            val icon = ImageView(this).apply {
                setImageResource(iconRes)
                layoutParams = LinearLayout.LayoutParams(ui.dp(24), ui.dp(24))
            }
            val text = TextView(this).apply {
                this.text = label
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding(0, ui.dp(4), 0, 0)
            }
            item.addView(icon)
            item.addView(text)
            tabItems.add(item)
            bottomBar.addView(item)
        }

        switchTab(0)
        return root
    }

    private fun switchTab(index: Int) {
        currentTab = index
        for ((i, t) in tabs.withIndex()) {
            t.view.visibility = if (i == index) View.VISIBLE else View.GONE
        }
        tabs.getOrNull(index)?.refresh()
        updateTabBar()
    }

    private fun updateTabBar() {
        for ((i, item) in tabItems.withIndex()) {
            val selected = i == currentTab
            val color = if (selected) ui.primary else ui.sub
            val icon = (item as? ViewGroup)?.getChildAt(0) as? ImageView
            icon?.setColorFilter(color)
            val label = (item as? ViewGroup)?.getChildAt(1) as? TextView
            label?.setTextColor(color)
            label?.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
    }

    // ---------------- 화면들이 함께 쓰는 동작 ----------------

    fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    fun toggleListening() {
        if (PikraState.isListening) {
            PikraService.stop(this)
            return
        }
        if (!PikraPerms.hasMic(this)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        try {
            PikraService.start(this)
            toast("듣기를 시작했어요")
        } catch (e: Exception) {
            PikraNotify.postAlert(this, "피크라를 시작하지 못했어요: ${e.javaClass.simpleName}")
        }
    }

    fun requestMicPermission() = requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)

    fun requestNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIF)
        } else {
            PikraPerms.openNotificationSettings(this)
        }
    }

    fun requestSmsPermission() = requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQUEST_SMS)

    fun requestWifiPermissions() {
        val perms = PikraPerms.requiredWifiPermissions()
        if (perms.isEmpty()) {
            toast("이 Android 버전에서는 Wi-Fi 권한이 따로 필요 없어요")
            return
        }
        requestPermissions(perms, REQUEST_WIFI)
    }

    fun requestBlePermissions(callback: () -> Unit) {
        if (GlassesManager.hasBlePermissions(this)) {
            callback()
            return
        }
        pendingAfterPermissions = callback
        requestPermissions(GlassesManager.requiredBlePermissions(), REQUEST_BLE)
    }

    private var pendingAfterPermissions: (() -> Unit)? = null

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_BLE -> {
                val cb = pendingAfterPermissions
                pendingAfterPermissions = null
                if (GlassesManager.hasBlePermissions(this)) {
                    cb?.invoke()
                } else {
                    toast("블루투스 권한이 없으면 안경을 찾을 수 없어요")
                }
            }
            REQUEST_MIC -> {
                if (!PikraPerms.hasMic(this)) toast("마이크 권한이 없으면 듣지 못해요")
            }
            REQUEST_SMS -> {
                if (!PikraPerms.hasSms(this)) {
                    toast("문자 권한이 없으면 채팅 신호로 문자를 보낼 수 없어요")
                }
            }
            REQUEST_WIFI -> {
                if (!PikraPerms.hasWifiPermissions(this)) {
                    toast("안경 Wi-Fi 연결에는 근처 Wi-Fi 기기 권한이 필요해요")
                }
            }
        }
        tabs.getOrNull(currentTab)?.refresh()
    }

    /** 피클 그림일기(미니앱)를 연다. 피클 앱이 없으면 안내. */
    fun openDiary() {
        val intent = Intent(
            Intent.ACTION_VIEW,
            android.net.Uri.parse("pickle://mini-app?id=$DIARY_MINI_APP_ID")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (_: Exception) {
            PikraNotify.postAlert(this, "피클 앱을 찾지 못했어요. 피클 앱이 설치되어 있는지 확인해 주세요.")
            toast("피클 앱이 없어 그림일기를 열 수 없어요")
        }
    }

    companion object {
        private const val REQUEST_MIC = 100
        private const val REQUEST_NOTIF = 101
        private const val REQUEST_BLE = 102
        private const val REQUEST_SMS = 103
        private const val REQUEST_WIFI = 104

        const val DIARY_MINI_APP_ID = "922323da-5a9d-4368-8c45-68f65a0806e4"
    }
}
