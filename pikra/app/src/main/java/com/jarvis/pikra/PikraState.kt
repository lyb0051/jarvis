package com.jarvis.pikra

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 피크라 듣기 서비스와 접근성 서비스가 같은 프로세스에서 나눠 쓰는 상태.
 *
 * 호출어로 pickle://call 을 쏜 뒤 [AUTO_CLICK_WINDOW_MS] 동안만 접근성 서비스가
 * 피클 앱 화면에서 '통화 시작' 버튼을 찾아 한 번만 누른다.
 */
object PikraState {
    const val AUTO_CLICK_WINDOW_MS = 20_000L
    const val OWN_PACKAGE = "com.jarvis.pikra"

    /** 상태 문구 최소 유지 시간 — 인식 세션이 0.3초마다 끊겼다 이어져도 글자가 깜빡이지 않게. */
    const val ENGINE_STATUS_HOLD_MS = 1_000L

    @Volatile
    var isListening: Boolean = false

    /** 절전 대기 중인지 — 폰 마이크는 꺼지고 서비스·안경 BLE 연결만 살아 있다. */
    @Volatile
    var isPowerSaveStandby: Boolean = false

    // ---- v0.1.1 실시간 진단 상태 (MainActivity '진단' 섹션이 0.5초마다 읽는다) ----

    // 지금 서비스가 무엇을 하고 있는지 한 줄 상태(예: "듣는 중 (구글 음성인식)").
    // 잦은 문구 전환으로 화면이 깜빡이지 않도록 [setEngineStatus]로만 바꾸고,
    // 화면·로그에는 [displayEngineStatus]를 쓴다.
    @Volatile
    private var engineStatusValue: String = "아직 시작하지 않았어요"

    private var engineStatusAt: Long = 0L
    private var pendingEngineStatus: String? = null
    private val statusLock = Any()

    val engineStatus: String
        get() = engineStatusValue

    /**
     * 상태 문구를 바꾼다. 문구가 바뀐 지 [ENGINE_STATUS_HOLD_MS]가 지나지 않았으면 바로 바꾸지 않고
     * 보류했다가 [applyPendingEngineStatus]에서 반영한다(깜빡임 방지).
     * force=true면 보류 없이 즉시 바꾼다(서비스 종료·치명 오류 등).
     */
    fun setEngineStatus(text: String, force: Boolean = false) {
        synchronized(statusLock) {
            if (text == engineStatusValue) {
                pendingEngineStatus = null
                return
            }
            val now = System.currentTimeMillis()
            if (force || now - engineStatusAt >= ENGINE_STATUS_HOLD_MS) {
                engineStatusValue = text
                engineStatusAt = now
                pendingEngineStatus = null
            } else {
                pendingEngineStatus = text
            }
        }
    }

    /** 보류된 상태 문구를 최소 유지 시간이 지났으면 반영한다. */
    fun applyPendingEngineStatus() {
        synchronized(statusLock) {
            val pending = pendingEngineStatus ?: return
            if (pending == engineStatusValue) {
                pendingEngineStatus = null
                return
            }
            val now = System.currentTimeMillis()
            if (now - engineStatusAt >= ENGINE_STATUS_HOLD_MS) {
                engineStatusValue = pending
                engineStatusAt = now
                pendingEngineStatus = null
            }
        }
    }

    /** 화면·진단 로그에 보여 줄 안정화된 상태 문구. */
    fun displayEngineStatus(): String {
        applyPendingEngineStatus()
        return engineStatusValue
    }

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

    /**
     * 최근 웨이크 시점의 잠금(키가드) 상태와 자동 해제 결과. PikraWakeActivity가 기록하고
     * MainActivity 진단 로그 [기록]에 한 줄로 보인다.
     * 예: "12월 24일 08:50:11 · keyguardLocked=true deviceLocked=false keyguardSecure=true autoDismiss=성공"
     */
    @Volatile
    var lastKeyguardStatus: String = ""

    /**
     * 최근 화면 꺼짐 호출 시 화면 켜짐 시도 한 줄. PikraWakeActivity.launch()가 시작 상태를,
     * PikraWakeActivity가 결과(화면 켜짐/꺼짐 유지)를 남긴다. MainActivity 진단 로그 [기록]에 보인다.
     * 예: "12월 25일 14:08:26 · 화면 켜짐 호출: 화면꺼짐·잠금(keyguardLocked=true deviceLocked=false, 전체화면알림=허용, 다른앱위=허용) → 화면 켜짐(140ms, 웨이크록=사용)"
     */
    @Volatile
    var lastWakeStatus: String = ""

    /**
     * 최근 통화 열기 직전 마이크 반납 기록. PikraService.releaseAudioForCall이 남긴다.
     * 예: "12월 24일 09:21:03 · 통화 전 마이크 반납: stopCapture + recognizer destroy (증폭 경로=사용)"
     */
    @Volatile
    var lastCallReleaseNote: String = ""

    /** 마이크 인터락 상태 한 줄(진단·홈 화면 표시). 예: "통화 중 — 마이크 사용 안 함" / "마이크 사용 가능". */
    @Volatile
    var micInterlockText: String = ""

    // ---- 통화 판정·마이크 재개 진단 (2026-12-26) ----
    // 고착 시 다음 진단 로그에서 1초 만에 원인을 알 수 있게 isInCallInner의 매 판정 근거를 한 줄로 남긴다.
    /** 예: "mode=NORMAL · 통화모드=아니오 · IN_COMM=아니오 · Telecom=아니오 · 다른앱마이크=예(VOICE_COMMUNICATION 1개) · 클릭유예=아니오 · 래치=예 · 확정=예 · 종료후보=0.0/3.0초 · …" */
    @Volatile
    var callStateDiag: String = ""

    /** 마지막으로 통화 래치가 풀린 순간의 요약(종료음 여부·당시 상태). 진단 [기록]에 한 줄로 보인다. */
    @Volatile
    var lastCallEndNote: String = ""

    /** resumeCapture()가 건너뛰어진 까닭 한 줄(blockedBy=…). 같은 사유가 이어지면 5초에 한 번만 갱신한다. */
    @Volatile
    var lastResumeSkipNote: String = ""

    /** 마이크 재개 워치독이 고착을 감지해 복구한 기록. */
    @Volatile
    var lastWatchdogNote: String = ""

    // ---- 호출어 마이크 실제 입력 장치·라우팅 진단 (2026-12-26) ----
    // "통화 끝난 뒤 위응 위응" 소리가 날 때 어느 마이크(폰 내장/안경 블루투스)로 들어갔는지 확인하기 위한 기록.
    /** 최근 AudioRecord가 실제로 들어간 입력 장치(record.routedDevice). 예: "내장 마이크 (bottom)" / "블루투스 통화 마이크(SCO) (W630_3224)" / "미확인". */
    @Volatile
    var micRoutedDeviceText: String = ""

    /** '호출어 마이크=폰 내장 고정'일 때 setPreferredDevice 결과. 예: "성공(내장 마이크 bottom)" / "자동 (설정 안 함)". */
    @Volatile
    var micPreferredNote: String = ""

    /** 마지막 마이크 시작·정지 시각과 사유(진단 로그용). */
    @Volatile
    var lastMicStartAt: Long = 0L
    @Volatile
    var lastMicStopAt: Long = 0L
    @Volatile
    var lastMicStopReason: String = ""
    @Volatile
    var lastMicEngineLabel: String = ""
    @Volatile
    var lastMicNote: String = ""

    /** 최근 1분 안에 AudioRecord를 시작한 횟수(1초 재시작 루프 감지용). */
    @Volatile
    var micStartsLastMinute: Int = 0

    /**
     * 화면 꺼짐 호출어 소리 증폭(Android 13+ EXTRA_AUDIO_SOURCE 파이프) 진단 상태.
     * MainActivity 진단 카드·로그에 한 줄로 보인다.
     * amplifyMode 예: "증폭 경로 사용(화면 꺼짐)" / "기본 마이크 경로(화면 켜짐)"
     */
    @Volatile
    var amplifyMode: String = ""

    /** 최근 증폭 세션에서 적용한 평균 게인(배). */
    @Volatile
    var amplifyGain: Double = 0.0

    /** 최근 증폭 세션의 입력 RMS(증폭 전, 16bit 선형). */
    @Volatile
    var amplifyInputRms: Double = 0.0

    /** 최근 증폭 세션의 출력 RMS(증폭·리미팅 후, 16bit 선형). */
    @Volatile
    var amplifyOutputRms: Double = 0.0

    /** 증폭 경로 실패·폴백 사유(짧은 한 줄). */
    @Volatile
    var amplifyNote: String = ""

    /** 화면 꺼짐·잠금 시 Vosk 오프라인 증폭 호출어 경로가 지금 돌고 있는지. */
    @Volatile
    var screenOffVoskActive: Boolean = false

    /** 화면 꺼짐 Vosk 증폭 경로의 최근 입력 RMS(증폭 전)와 평균 게인(배). */
    @Volatile
    var screenOffVoskInputRms: Double = 0.0

    @Volatile
    var screenOffVoskGain: Double = 0.0

    /** 최근 Vosk 문법 상태 — "문법 적용 성공(...)" 또는 "문법 실패 → 자유 인식 폴백(...)". */
    @Volatile
    var voskGrammarState: String = ""

    /** Vosk가 최근에 받아 적은 비-[unk] 후보(문법 결과/부분 결과). */
    @Volatile
    var voskLastCandidate: String = ""

    @Volatile
    var voskLastCandidateAt: Long = 0L

    /** 이번 Vosk 세션에서 [unk]/<UNK> 토큰을 받은 횟수. */
    @Volatile
    var voskUnkCount: Int = 0

    // ---- Gemini Transcribe Live 1 (gemini-transcribe-live-1) 호출어 엔진 진단 상태 ----

    /** 지금 호출어를 듣는 엔진 한 줄 라벨. 예: "Gemini Live 1 (연결됨)" / "Vosk 폴백 (API 키 없음)" / "Vosk 폴백 (오프라인)" / "Vosk 폴백 (오류: …)". */
    @Volatile
    var wakeEngineLabel: String = ""

    /** Gemini Live WebSocket이 setupComplete를 받아 연결된 상태인지. */
    @Volatile
    var geminiConnected: Boolean = false

    /** 마지막 Gemini 상태 이벤트 한 줄. 예: "12월 26일 03:40:12 · setupComplete · 재연결 0회". 키 값은 절대 넣지 않는다. */
    @Volatile
    var geminiLastStatus: String = ""

    // Gemini가 받아 전한 말의 원문은 메모리 매칭에만 쓰고 바로 버리며, 여기에는 요약만 남깁니다.
    // (옆 사람 대화까지 전사될 수 있어 일반 대화·명령 원문은 저장하지 않습니다. 호출어 매칭·유사어 후보로 판정된 원문만
    //  PikraService 의 진단용 [호출어 원문 로그] 링 버퍼(진단 내보내기 전용)에 남깁니다.)
    /** 최근 Gemini 인식 결과 요약. 예: "호출어 감지 — 피크라" / "명령 아님 (7자)" / "안경 명령 감지 — 사진 찍어". */
    @Volatile
    var geminiLastResultSummary: String = ""

    @Volatile
    var geminiLastResultAt: Long = 0L

    /** 마지막으로 무시한 Vosk 확정 후보와 사유(예: "\"네\" — 호출어 아님", "\"피크 라\" — conf 0.42 < 0.60 → 미발동"). */
    @Volatile
    var voskLastIgnored: String = ""

    @Volatile
    var voskLastIgnoredAt: Long = 0L

    @Volatile
    private var pendingTarget: String? = null

    @Volatile
    private var pendingSince: Long = 0L

    @Volatile
    private var pendingUntil: Long = 0L

    @Volatile
    private var pendingClicked: Boolean = false

    /** 같은 호출(launch_at)에 대해 통화 화면 열기를 이미 시작했는지(풀스크린 알림과 직접 시작이 겹쳐도 한 번만). */
    @Volatile
    private var launchHandledAt: Long = 0L

    @Synchronized
    fun claimLaunchHandling(launchAt: Long): Boolean {
        if (launchAt <= 0L) return false
        if (launchHandledAt == launchAt) return false
        launchHandledAt = launchAt
        return true
    }

    // ---- 안경 버튼 재누름으로 통화 끊기 ----
    // 통화 중 안경 뒤쪽 버튼(0x59)을 다시 누르면 접근성 서비스가 피클 통화 화면에서 '통화 종료' 버튼을 찾아 누른다.
    // 요청 한 번당 [END_CALL_WINDOW_MS] 안에서만 150ms 간격으로 찾아 보고, 성공/실패/못 찾음을 진단 로그에 남긴다.
    const val END_CALL_WINDOW_MS = 5_000L

    @Volatile
    private var endCallRequestedAt: Long = 0L

    @Volatile
    private var endCallUntil: Long = 0L

    @Volatile
    private var endCallTarget: String? = null

    @Volatile
    private var endCallOpen: Boolean = false

    /** 마지막으로 통화 종료 버튼 클릭이 성공한 시각 — 같은 버튼 스트림의 후속 패킷이 또 끊기를 시도하지 않게 잠깐 무시한다. */
    @Volatile
    private var endCallSuccessAt: Long = 0L

    /** 마지막으로 통화 종료 버튼 클릭이 성공한 시각(0이면 없음). 버튼 끊기 종료음과 통화 종료 감지 종료음이 겹치는지 판단할 때 쓴다. */
    val lastEndCallSuccessAtMs: Long
        get() = endCallSuccessAt

    /** 진단 로그 [기록]에 한 줄로 보이는 마지막 통화 종료음. 예: "12월 24일 23:10:05 — 종료음 재생 — 통화 종료 감지" */
    @Volatile
    var lastEndToneNote: String = ""

    /**
     * 통화 종료음 재생 요청 훅 — PikraService가 듣기 시작 때 등록하고 멈출 때 해제한다.
     * 접근성 서비스(같은 프로세스)가 안경 버튼으로 '통화 종료' 클릭에 성공하면 이 훅으로 종료음을 바로 울린다.
     */
    @Volatile
    var endToneSink: ((String) -> Unit)? = null

    /** 통화 종료음을 울려 달라고 PikraService에 알린다. 서비스가 안 떠 있으면 아무 일도 없다. */
    fun requestEndTone(source: String) {
        endToneSink?.invoke(source)
    }

    /** 마지막으로 통화 끊기를 요청한 시각(0이면 없음). 시작 클릭 유예(withinClickGrace)를 무시할지 판단할 때도 쓴다. */
    val endCallRequestedAtMs: Long
        get() = endCallRequestedAt

    /** 진단 로그 [기록]에 한 줄로 보이는 마지막 통화 끊기 결과. 예: "12월 24일 15:30:12 — 통화 종료 버튼 클릭 성공 ('통화 종료')" */
    @Volatile
    var lastEndCallNote: String = ""

    /** 끊기 버튼을 못 찾았을 때 진단용으로 남기는 후보 라벨(짧은 클릭 가능 노드 글자). */
    @Volatile
    var lastEndCallCandidates: String = ""

    /** 마지막 안경 버튼(0x59)이 한 일 — "피클 통화 열기", "통화 끊기 시도", "통화 여는 중 — 무시" 등. */
    @Volatile
    var lastGlassesButtonNote: String = ""

    /** 통화 끊기 요청을 시작한다. 이미 처리 중인 요청(창 안)이 있으면 false를 돌려 중복 요청을 무시한다. */
    @Synchronized
    fun beginEndCallRequest(targetPackage: String?, now: Long = System.currentTimeMillis()): Boolean {
        if (endCallOpen && now <= endCallUntil) return false
        // 방금 성공한 뒤(4초 안) 들어오는 0x59 후속 패킷·연타로는 다시 끊기를 시도하지 않는다.
        if (endCallSuccessAt > 0L && now - endCallSuccessAt in 0..END_CALL_SUCCESS_SUPPRESS_MS) return false
        endCallRequestedAt = now
        endCallUntil = now + END_CALL_WINDOW_MS
        endCallTarget = targetPackage
        endCallOpen = true
        return true
    }

    /** 지금 통화 끊기 요청을 처리 중인지(요청 후 [END_CALL_WINDOW_MS] 안). */
    @Synchronized
    fun isEndCallPending(now: Long = System.currentTimeMillis()): Boolean =
        endCallOpen && now <= endCallUntil

    /** 아직 결과가 기록되지 않은 끊기 요청이 있는지(창이 지났으면 true → 호출 쪽에서 '못 찾음'으로 마무리). */
    @Synchronized
    fun isEndCallOpen(): Boolean = endCallOpen

    @Synchronized
    fun isEndCallAllowedPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank() || pkg == OWN_PACKAGE) return false
        val target = endCallTarget
        return target.isNullOrBlank() || pkg == target
    }

    /** 통화 끊기 요청을 결과(성공/실패/못 찾음)로 마무리하고 진단 기록을 남긴다. */
    @Synchronized
    fun finishEndCall(
        result: String,
        buttonLabel: String?,
        candidates: String? = null,
        success: Boolean = false
    ): Boolean {
        if (!endCallOpen) return false
        endCallOpen = false
        if (success) endCallSuccessAt = System.currentTimeMillis()
        val time = SimpleDateFormat("M월 d일 HH:mm:ss", Locale.KOREA).format(Date())
        val labelPart = if (!buttonLabel.isNullOrBlank()) " ('$buttonLabel')" else ""
        lastEndCallNote = "$time — $result$labelPart"
        lastEndCallCandidates = candidates?.trim().orEmpty()
        return true
    }

    private const val END_CALL_SUCCESS_SUPPRESS_MS = 4_000L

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

    /** 자동 클릭 창(pending)이 몇 ms 남았는지 — 활성 상태가 아니면 0. 진단용. */
    @Synchronized
    fun pendingRemainingMs(now: Long = System.currentTimeMillis()): Long =
        if (pendingSince > 0L && now in pendingSince..pendingUntil && !pendingClicked) pendingUntil - now else 0L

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

    // ---- 호출 확인음(띵) 켜기/끄기 (기본 꺼짐) ----
    // 23:55 영빈님 결정: "그냥 일단 효과음 다 꺼주자" → 기본 OFF, 앱 화면 토글에서 켤 수 있다.
    private const val KEY_WAKE_TONE = "wake_tone_enabled"

    fun isWakeToneEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WAKE_TONE, false)

    fun setWakeToneEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WAKE_TONE, enabled).apply()
    }

    // ---- 구글 음성인식 재시작 '띠룽' 효과음 억제 (기본 꺼짐) ----
    // 2026-12-24 결정: 기본 꺼짐. 켰을 때만 듣는 동안 STREAM_SYSTEM 과 STREAM_NOTIFICATION 두 스트림만 조용히 유지하고,
    // STREAM_MUSIC(블루투스 안경·음악·내비)은 절대 건드리지 않는다.
    // (실기 확인: 삼성 기기에서 구글 음성인식 재시작 '띠룽'은 알림 스트림으로 나온다.)
    // 꺼짐(기본)에서는 어떤 스트림도 adjustStreamVolume 하지 않는다.
    private const val KEY_MUTE_RECOGNIZER_BEEP = "mute_recognizer_beep_enabled"

    fun isMuteRecognizerBeepEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MUTE_RECOGNIZER_BEEP, false)

    fun setMuteRecognizerBeepEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MUTE_RECOGNIZER_BEEP, enabled).apply()
    }

    // ---- 우리가 직접 음소거한 STREAM_SYSTEM 표시 ----
    // 프로세스가 원복 전에 죽어도 다음 시작 때 우리가 음소거한 것만 되돌릴 수 있게 저장한다.
    // (저장된 표시가 없으면 절대 건드리지 않으므로 사용자가 직접 음소거해 둔 스트림은 그대로 둔다.)
    private const val KEY_SYSTEM_MUTED_BY_US = "system_muted_by_us"

    fun isSystemMutedByUs(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SYSTEM_MUTED_BY_US, false)

    fun setSystemMutedByUs(context: Context, muted: Boolean) {
        prefs(context).edit().putBoolean(KEY_SYSTEM_MUTED_BY_US, muted).apply()
    }

    // ---- 우리가 직접 음소거한 STREAM_NOTIFICATION 표시 (시스템과 따로 기억한다) ----
    private const val KEY_NOTIFICATION_MUTED_BY_US = "notification_muted_by_us"

    fun isNotificationMutedByUs(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NOTIFICATION_MUTED_BY_US, false)

    fun setNotificationMutedByUs(context: Context, muted: Boolean) {
        prefs(context).edit().putBoolean(KEY_NOTIFICATION_MUTED_BY_US, muted).apply()
    }

    // ---- 화면 꺼짐 호출어 증폭 켜기/끄기 (기본 켜짐) ----
    // 화면이 꺼지거나 잠긴 동안에는 앱이 마이크를 직접 읽어 소프트웨어로 키운 PCM을
    // Vosk 오프라인 한국어 모델로 넘겨 호출어만 판정한다(구글 인식 대신).
    // 2026-12-24: 삼성 Android 16 구글 인식기는 EXTRA_AUDIO_SOURCE 파이프를 거부(ERROR_CLIENT)하고,
    // 화면 꺼짐에서 목소리를 아주 크게 내야 인식되는 문제가 있어 경로를 Vosk 증폭으로 바꾸고 기본값을 켜짐으로 뒀다.
    // 이전 빌드에서 저장된 값(OFF)이 이어지지 않도록 새 키(wake_amplify_v3_enabled)를 쓴다.
    private const val KEY_WAKE_AMPLIFY = "wake_amplify_v3_enabled"

    fun isWakeAmplifyEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WAKE_AMPLIFY, true)

    fun setWakeAmplifyEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WAKE_AMPLIFY, enabled).apply()
    }

    // ---- 안경 버튼(0x59)으로 통화 열기 (기본 꺼짐) ----
    // 2026-12-25 저녁 더현대 서울처럼 시끄러운 곳에서 안경 내장 음성 녹음(0x73 03 01)이 먼저 켜지며
    // 안경이 스스로 보내는 0x59(OPUS 마이크 스트림)를 뒤쪽 버튼 톡으로 읽어 통화가 혼자 연달아 열렸다.
    // 그래서 기본값을 꺼짐으로 둬서 0x59로는 통화를 열지 않는다(통화 중 재누름으로 끊기는 것은 유지).
    // 나중에 설정에서 켜면 예전처럼 0x59로도 통화가 열린다.
    private const val KEY_GLASSES_BUTTON_CALL = "glasses_button_call_enabled"

    fun isGlassesButtonCallEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_GLASSES_BUTTON_CALL, false)

    fun setGlassesButtonCallEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_GLASSES_BUTTON_CALL, enabled).apply()
    }

    // ---- 절전 대기 (안경 버튼으로만 부르기) (기본 켜짐) ----
    // 2026-12-30 영빈님: 폰 마이크가 켜져 있는 동안 배터리가 빨리 닳아서, 통화 종료음이 울리고 10초 뒤
    // 폰 마이크(듣기)를 끄고 안경 BLE 연결만 유지하는 절전 대기로 들어간다.
    // 절전 대기 중에는 이 설정과 상관없이 안경 신호(0x59: 뒤쪽 버튼·'헤이사이언')로 피클 통화를 연다.
    // 끄면 예전 동작(듣기를 끄면 안경 연결도 끊고, 통화 뒤에도 계속 듣기)으로 돌아간다.
    private const val KEY_POWER_SAVE_STANDBY = "power_save_standby_v1_enabled"

    fun isPowerSaveStandbyEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_POWER_SAVE_STANDBY, true)

    fun setPowerSaveStandbyEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_POWER_SAVE_STANDBY, enabled).apply()
    }

    // ---- 사진·동영상 가져오기: 폰 저장이 끝난 파일만 안경에서 삭제 (기본 켜짐) ----
    // 2026-12-26 영빈님 요청: "안경에서 휴대폰으로 확실하게 가져왔을 때 성공했을 때만 안경에서 지워지는 걸로."
    // 저장이 확인(기록한 바이트 수 > 0, Content-Length가 있으면 일치)된 항목만 안경에 삭제 명령(0x39)을 보낸다.
    private const val KEY_DELETE_AFTER_DOWNLOAD = "glasses_delete_after_download_v1"

    fun isDeleteAfterDownloadEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DELETE_AFTER_DOWNLOAD, true)

    fun setDeleteAfterDownloadEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DELETE_AFTER_DOWNLOAD, enabled).apply()
    }

    // ---- 상시 오프라인 호출어 대기(기본 켜짐) ----
    // 2026-12-24 영빈님 승인("해보자 그렇게"): 화면이 켜져 있든 꺼져 있든 구글 SpeechRecognizer 대신
    // Vosk 오프라인 증폭 호출어 감지로만 '피크라'를 감시한다 → 재시작 없음, 초록 마이크 깜빡임 없음, '띠룽' 없음.
    // 이 모드에서는 '동영상 찍어' 같은 대기 음성 명령은 듣지 않고 호출어만 감시한다.
    // 끄면 예전처럼 화면 켜짐은 구글 인식기, 화면 꺼짐은 '화면 꺼짐 호출어 증폭' 설정대로 동작한다.
    private const val KEY_ALWAYS_OFFLINE_WAKE = "always_offline_wake_v1_enabled"

    fun isAlwaysOfflineWakeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ALWAYS_OFFLINE_WAKE, true)

    fun setAlwaysOfflineWakeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ALWAYS_OFFLINE_WAKE, enabled).apply()
    }

    // ---- 호출어 인식 엔진 선택 (기본: 자동 = Gemini Live → 오프라인 Vosk 폴백) ----
    // "auto": Gemini API 키가 있고 온라인이면 Gemini Transcribe Live 1로, 키가 없거나 오프라인·오류면 오프라인 Vosk로 듣는다.
    // "vosk_only": 오프라인 Vosk만 쓴다(기존 동작 그대로).
    const val WAKE_ENGINE_AUTO = "auto"
    const val WAKE_ENGINE_VOSK = "vosk_only"
    private const val KEY_WAKE_ENGINE = "wake_engine_mode_v1"

    fun getWakeEngineMode(context: Context): String {
        val value = prefs(context).getString(KEY_WAKE_ENGINE, WAKE_ENGINE_AUTO) ?: WAKE_ENGINE_AUTO
        return if (value == WAKE_ENGINE_VOSK) WAKE_ENGINE_VOSK else WAKE_ENGINE_AUTO
    }

    fun setWakeEngineMode(context: Context, mode: String) {
        val normalized = if (mode == WAKE_ENGINE_VOSK) WAKE_ENGINE_VOSK else WAKE_ENGINE_AUTO
        prefs(context).edit().putString(KEY_WAKE_ENGINE, normalized).apply()
    }

    // ---- 호출어 마이크 선택 (기본: 자동 = 안드로이드가 고름 / 'builtin' = 폰 내장 마이크 고정) ----
    // 2026-12-26 영빈님: "피크라 호출을 폰 마이크로 한다고? 그건 안돼지 폰이 5미터 떨어져있을수도있는데"
    // → 기본은 자동(강제 안 함). 통화 종료 뒤 '위응 위응' 소리가 안경 블루투스 오디오와 부딪힐 때만
    //   사용자가 설정에서 '폰 내장 고정'을 골라 AudioRecord.setPreferredDevice(TYPE_BUILTIN_MIC)를 켠다.
    const val WAKE_MIC_AUTO = "auto"
    const val WAKE_MIC_BUILTIN = "builtin"
    private const val KEY_WAKE_MIC_MODE = "wake_mic_mode_v1"

    fun getWakeMicMode(context: Context): String {
        val value = prefs(context).getString(KEY_WAKE_MIC_MODE, WAKE_MIC_AUTO) ?: WAKE_MIC_AUTO
        return if (value == WAKE_MIC_BUILTIN) WAKE_MIC_BUILTIN else WAKE_MIC_AUTO
    }

    fun setWakeMicMode(context: Context, mode: String) {
        val normalized = if (mode == WAKE_MIC_BUILTIN) WAKE_MIC_BUILTIN else WAKE_MIC_AUTO
        prefs(context).edit().putString(KEY_WAKE_MIC_MODE, normalized).apply()
    }

    fun isBuiltinMicForced(context: Context): Boolean = getWakeMicMode(context) == WAKE_MIC_BUILTIN

    /** AudioDeviceInfo.type → 진단용 짧은 이름. */
    fun audioDeviceTypeLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "내장 마이크"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "내장 스피커"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "수화부(이어피스)"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "블루투스 통화 마이크(SCO)"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "블루투스(A2DP)"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "유선 헤드셋"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "유선 이어폰"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 입력"
        AudioDeviceInfo.TYPE_TELEPHONY -> "통화(Telephony)"
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> "라인 입력"
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "원격 서브믹스"
        AudioDeviceInfo.TYPE_FM_TUNER -> "FM"
        AudioDeviceInfo.TYPE_TV_TUNER -> "TV"
        AudioDeviceInfo.TYPE_IP -> "IP 오디오"
        AudioDeviceInfo.TYPE_BUS -> "버스"
        else -> "type=$type"
    }

    // ---- 실시간 통역(통역 탭) 언어 설정 — 듣는 언어(기본 자동 감지) / 번역할 언어(기본 한국어) ----
    private const val KEY_INTERP_SOURCE = "interp_source_lang_v1"
    private const val KEY_INTERP_TARGET = "interp_target_lang_v1"

    fun getInterpSourceCode(context: Context): String =
        prefs(context).getString(KEY_INTERP_SOURCE, PikraInterpreter.SOURCE_AUTO) ?: PikraInterpreter.SOURCE_AUTO

    fun setInterpSourceCode(context: Context, code: String) {
        prefs(context).edit().putString(KEY_INTERP_SOURCE, code).apply()
    }

    fun getInterpTargetCode(context: Context): String =
        prefs(context).getString(KEY_INTERP_TARGET, PikraInterpreter.TARGET_DEFAULT) ?: PikraInterpreter.TARGET_DEFAULT

    fun setInterpTargetCode(context: Context, code: String) {
        prefs(context).edit().putString(KEY_INTERP_TARGET, code).apply()
    }

    // ---- 피크라 소리 크기 (0~100%, 기본 100%) ----
    // 피크라가 직접 내는 모든 소리(통역 출력·종료 차임·호출 확인음)에 같은 소프트웨어 게인으로 적용한다.
    // (시스템 최소 볼륨 단계보다 더 작게 만들 수 있다 — 통화 오디오·시스템 블루투스 설정은 건드리지 않는다.)
    private const val KEY_PIKRA_SOUND_VOLUME = "pikra_sound_volume_percent"

    fun getPikraSoundVolumePercent(context: Context): Int =
        prefs(context).getInt(KEY_PIKRA_SOUND_VOLUME, 100).coerceIn(0, 100)

    fun setPikraSoundVolumePercent(context: Context, percent: Int) {
        prefs(context).edit().putInt(KEY_PIKRA_SOUND_VOLUME, percent.coerceIn(0, 100)).apply()
    }

    /** 0.0~1.0 게인(기본 1.0). */
    fun getPikraSoundVolume(context: Context): Float = getPikraSoundVolumePercent(context) / 100f

    // ---- Gemini API 키 (폰 로컬 비공개 SharedPreferences에만 저장 — 절대 로그·진단에 출력하지 않는다) ----
    private const val SECRET_PREFS = "pikra_secret"
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"

    private fun secretPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(SECRET_PREFS, Context.MODE_PRIVATE)

    /** 저장된 Gemini API 키. 값은 절대 밖으로 출력하지 말고 연결에만 쓴다. */
    fun getGeminiApiKey(context: Context): String =
        secretPrefs(context).getString(KEY_GEMINI_API_KEY, "")?.trim().orEmpty()

    fun hasGeminiApiKey(context: Context): Boolean = getGeminiApiKey(context).isNotEmpty()

    fun setGeminiApiKey(context: Context, key: String) {
        secretPrefs(context).edit().putString(KEY_GEMINI_API_KEY, key.trim()).apply()
    }

    fun clearGeminiApiKey(context: Context) {
        secretPrefs(context).edit().remove(KEY_GEMINI_API_KEY).apply()
    }

    // ---- 호출어 민감도 선택 (2026-12-26: 배터리 절약 ↔ 민감, 기본은 민감) ----
    //  '민감'(기본): e6d2e65에서 올린 값(게이트 22 등, 약 2배 민감 — 잠금 화면 작은 목소리용).
    //  '절약': 이전 값(게이트 40 등)으로 되돌려 조용한 소리에 서버를 덜 깨운다.
    const val WAKE_SENS_SENSITIVE = "sensitive"
    const val WAKE_SENS_SAVE = "save"
    private const val KEY_WAKE_SENSITIVITY = "wake_sensitivity_v1"

    fun getWakeSensitivity(context: Context): String {
        val v = prefs(context).getString(KEY_WAKE_SENSITIVITY, WAKE_SENS_SENSITIVE) ?: WAKE_SENS_SENSITIVE
        return if (v == WAKE_SENS_SAVE) WAKE_SENS_SAVE else WAKE_SENS_SENSITIVE
    }

    fun setWakeSensitivity(context: Context, value: String) {
        val v = if (value == WAKE_SENS_SAVE) WAKE_SENS_SAVE else WAKE_SENS_SENSITIVE
        prefs(context).edit().putString(KEY_WAKE_SENSITIVITY, v).apply()
    }

    fun isWakeSensitivitySave(context: Context): Boolean = getWakeSensitivity(context) == WAKE_SENS_SAVE

    /** Gemini Live 오디오 게이트 RMS: 민감 22 / 절약 40. */
    fun wakeGeminiGateRms(context: Context): Double = if (isWakeSensitivitySave(context)) 40.0 else 22.0

    /** 구글/Vosk 마이크 묵음 게이트 RMS: 민감 28 / 절약 50. */
    fun wakeMicGateRms(context: Context): Double = if (isWakeSensitivitySave(context)) 50.0 else 28.0

    /** Vosk 말소리 기준 RMS: 민감 9 / 절약 15. */
    fun wakeVoskSpeechRms(context: Context): Double = if (isWakeSensitivitySave(context)) 15.0 else 9.0

    /** Vosk 증폭 묵음 게이트 RMS: 민감 2 / 절약 4. */
    fun wakeVoskAmpMinRms(context: Context): Double = if (isWakeSensitivitySave(context)) 4.0 else 2.0

    fun wakeSensitivityLabel(context: Context): String =
        if (isWakeSensitivitySave(context)) "절약 (RMS 게이트 ${wakeGeminiGateRms(context).toInt()})"
        else "민감 (기본 · RMS 게이트 ${wakeGeminiGateRms(context).toInt()})"

    // ---- 매일 자동 가져오기 (날짜 변경·재연결·Wi-Fi 켜짐) ----
    // 2026-12-26 영빈님: "그날 안경에서 찍은거 전부 내폰 갤러리로 넘겨줘, 날이 바뀌고 자동으로, 와이파이 없으면 켜질때."
    private const val KEY_AUTO_SYNC_ENABLED = "glasses_auto_sync_enabled_v1"
    private const val KEY_AUTO_SYNC_LAST_DATE = "glasses_auto_sync_last_date"
    private const val KEY_AUTO_SYNC_PENDING = "glasses_auto_sync_pending"
    private const val KEY_AUTO_SYNC_RETRY_AT = "glasses_auto_sync_retry_at"

    /** 진단 로그에 한 줄로 보이는 마지막 자동 동기화 결과. */
    @Volatile
    var lastAutoSyncNote: String = ""

    fun isAutoSyncEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SYNC_ENABLED, true)

    fun setAutoSyncEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SYNC_ENABLED, enabled).apply()
    }

    fun getLastAutoSyncDate(context: Context): String =
        prefs(context).getString(KEY_AUTO_SYNC_LAST_DATE, "") ?: ""

    fun setLastAutoSyncDate(context: Context, date: String) {
        prefs(context).edit().putString(KEY_AUTO_SYNC_LAST_DATE, date).apply()
    }

    fun isAutoSyncPending(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SYNC_PENDING, false)

    fun setAutoSyncPending(context: Context, pending: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SYNC_PENDING, pending).apply()
    }

    fun getAutoSyncRetryAt(context: Context): Long = prefs(context).getLong(KEY_AUTO_SYNC_RETRY_AT, 0L)

    fun setAutoSyncRetryAt(context: Context, at: Long) {
        prefs(context).edit().putLong(KEY_AUTO_SYNC_RETRY_AT, at).apply()
    }

    fun todayDateString(now: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(Date(now))

    // ---- 통화·종료음 진단 (재생 순간의 오디오 모드·SCO·출력 장치·write 결과) ----
    @Volatile
    var lastEndToneDiag: String = ""

    // ---- 절전 대기 진단 한 줄 (최근 [절전 대기] 로그를 진단 로그 [기록]에 보여 준다) ----
    @Volatile
    var lastPowerSaveNote: String = ""

    // ---- 실시간 통역: 호출어 마이크 완전 해제 핸드셰이크 ----
    /** 통역 시작 요청 시각 — [interpWakeReleasedAt]이 이 값 이상이면 호출어 마이크가 완전히 닫힌 것. */
    @Volatile
    var interpPauseRequestedAt: Long = 0L

    /** PikraService가 통역 시작 요청을 받아 호출어 AudioRecord·인식기를 완전히 닫은 시각. */
    @Volatile
    var interpWakeReleasedAt: Long = 0L

    /** 서비스가 지금 통역을 위해 호출어 듣기를 멈춘 상태인지. */
    @Volatile
    var interpPausedByService: Boolean = false

    /** PikraService의 isInCall() 최신 결과 — 자동 동기화가 통화 중을 피할 때 쓴다. */
    @Volatile
    var inCall: Boolean = false

    // ---- 사진 설명("이거 뭐야?")·방금 찍은 사진 삭제 진단 한 줄 (사진 내용·설명 원문은 저장하지 않는다) ----
    @Volatile
    var lastVisionNote: String = ""

    @Volatile
    var lastVisionNoteAt: Long = 0L
}
