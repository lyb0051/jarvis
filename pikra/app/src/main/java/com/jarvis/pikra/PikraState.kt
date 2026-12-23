package com.jarvis.pikra

import android.content.Context
import android.content.SharedPreferences

/**
 * 피크라 듣기 서비스와 접근성 서비스가 같은 프로세스에서 나눠 쓰는 상태.
 *
 * 호출어로 pickle://call 을 쏜 뒤 [AUTO_CLICK_WINDOW_MS] 동안만 접근성 서비스가
 * 피클 앱 화면에서 '통화 시작' 버튼을 찾아 한 번만 누른다.
 */
object PikraState {
    const val AUTO_CLICK_WINDOW_MS = 20_000L
    const val OWN_PACKAGE = "com.jarvis.pikra"

    @Volatile
    var isListening: Boolean = false

    // ---- v0.1.1 실시간 진단 상태 (MainActivity '진단' 섹션이 0.5초마다 읽는다) ----

    /** 지금 서비스가 무엇을 하고 있는지 한 줄 상태(예: "듣는 중 (마이크 준비됨)"). */
    @Volatile
    var engineStatus: String = "아직 시작하지 않았어요"

    /**
     * 최근 소리 크기(0.2~0.3초 간격 갱신).
     * [rmsIsDb]가 false면 AudioRecord 버퍼의 RMS(게인 적용 후), true면 SpeechRecognizer.onRmsChanged의 dB 값.
     */
    @Volatile
    var lastRms: Double = 0.0

    /** true면 [lastRms]가 구글 SpeechRecognizer onRmsChanged의 dB(대략 0~10) 값. */
    @Volatile
    var rmsIsDb: Boolean = false

    /** 지금 쓰는 인식 엔진 이름(예: "구글 음성인식(SpeechRecognizer)" / "Vosk 오프라인 모델"). */
    @Volatile
    var engineName: String = ""

    /** 인식 엔진이 가장 최근에 받아 적은 partial/final 텍스트. */
    @Volatile
    var lastHeardText: String = ""

    @Volatile
    var lastHeardAt: Long = 0L

    /** 호출어로 매칭된 문구. */
    @Volatile
    var lastMatchedText: String = ""

    @Volatile
    var lastMatchedAt: Long = 0L

    /** 마이크 입력 소스 이름(예: "구글 음성인식(SpeechRecognizer)" / "VOICE_RECOGNITION"). */
    @Volatile
    var audioSourceName: String = ""

    @Volatile
    private var pendingTarget: String? = null

    @Volatile
    private var pendingSince: Long = 0L

    @Volatile
    private var pendingUntil: Long = 0L

    @Volatile
    private var pendingClicked: Boolean = false

    private const val PREFS = "pikra_status"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun beginPending(context: Context, targetPackage: String?, now: Long = System.currentTimeMillis()) {
        pendingTarget = targetPackage
        pendingSince = now
        pendingUntil = now + AUTO_CLICK_WINDOW_MS
        pendingClicked = false
        prefs(context).edit()
            .putLong("last_launch_at", now)
            .putString("last_launch_pkg", targetPackage ?: "")
            .apply()
    }

    @Synchronized
    fun isPendingActive(now: Long = System.currentTimeMillis()): Boolean =
        pendingSince > 0L && now in pendingSince..pendingUntil && !pendingClicked

    @Synchronized
    fun isAllowedPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        if (pkg == OWN_PACKAGE) return false
        val target = pendingTarget
        return target.isNullOrBlank() || pkg == target
    }

    /** 자동 클릭은 호출 한 번에 한 번만. 누를 수 있으면 바로 소비(잠금)한다. */
    @Synchronized
    fun tryClaimForClick(): Boolean {
        if (!isPendingActive()) return false
        pendingClicked = true
        return true
    }

    fun markClicked(context: Context, ok: Boolean, buttonLabel: String?) {
        prefs(context).edit()
            .putLong("last_click_at", System.currentTimeMillis())
            .putBoolean("last_click_ok", ok)
            .putString("last_click_text", buttonLabel ?: "")
            .apply()
    }

    fun recordUnavailable(context: Context, reason: String) {
        prefs(context).edit()
            .putLong("last_unavailable_at", System.currentTimeMillis())
            .putString("last_unavailable_reason", reason)
            .apply()
    }

    fun lastLaunchAt(context: Context): Long = prefs(context).getLong("last_launch_at", 0L)
    fun lastLaunchPkg(context: Context): String = prefs(context).getString("last_launch_pkg", "") ?: ""
    fun lastClickAt(context: Context): Long = prefs(context).getLong("last_click_at", 0L)
    fun lastClickOk(context: Context): Boolean = prefs(context).getBoolean("last_click_ok", false)
    fun lastClickText(context: Context): String = prefs(context).getString("last_click_text", "") ?: ""
    fun lastUnavailableAt(context: Context): Long = prefs(context).getLong("last_unavailable_at", 0L)
    fun lastUnavailableReason(context: Context): String =
        prefs(context).getString("last_unavailable_reason", "") ?: ""
}
