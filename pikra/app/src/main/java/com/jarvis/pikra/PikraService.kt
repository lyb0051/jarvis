package com.jarvis.pikra

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.speech.RecognitionListener
import android.telecom.TelecomManager
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * '피크라' 호출어를 항상 듣는 포그라운드 서비스.
 * 호출어가 들리면 바로 '띵' 소리를 내고 pickle://call 인텐트를 쏜다(중간 단계 없음).
 * 피클 앱의 확인 창에서 '통화 시작' 버튼은 [PikraAccessibilityService]가 대신 누른다.
 *
 * v0.1.1(구글 음성인식 빌드): 기본 청취 엔진을 안드로이드 내장 [SpeechRecognizer](구글 음성인식, 클라우드 품질)로 바꿨다.
 * SpeechRecognizer는 한 번에 한 문장만 인식하므로, 결과·오류 뒤 짧게 쉬었다가 계속 다시 시작해 상시 청취를 유지한다.
 * 인식 서비스가 없는 기기에서는 예전 Vosk(AudioRecord + 오프라인 소형 모델) 경로로 내려간다.
 */
class PikraService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 이번 서비스 실행에서 구글 SpeechRecognizer를 쓸지(시작 시 isRecognitionAvailable로 결정). */
    @Volatile
    private var useGoogleEngine = false

    /** SpeechRecognizer 세션이 살아 있는지. 취소·정지 뒤 늦게 오는 콜백을 무시하는 가드. */
    @Volatile
    private var speechSessionActive = false

    /** 이번 인식 세션이 시작된 시각 — 세션이 너무 짧게 반복되는지 판단하는 데 쓴다. */
    private var speechSessionStartedAt: Long = 0L

    private var speechRecognizer: SpeechRecognizer? = null

    private var lastSpeechRmsPostedAt = 0L

    /** 마지막으로 SpeechRecognizer 콜백을 하나라도 받은 시각(감시 타이머용). */
    @Volatile
    private var lastSpeechCallbackAt = 0L

    /** 오류로 강제 중단할 때 onDestroy가 상태 문구를 덮어쓰지 않게 한다. */
    @Volatile
    private var keepStatusOnDestroy = false

    /** 직전 인식 시도가 오류 문구를 띄운 상태인지 — 재시도할 때마다 '듣는 중'과 오류 문구가 번갈아 나오지 않게. */
    @Volatile
    private var speechErrorStatusShown = false

    /** 같은 종류의 인식 오류가 연달아 난 횟수 — 한두 번은 상태를 바꾸지 않고, 반복될 때만 문구로 알린다. */
    private var consecutiveSpeechErrors = 0

    /**
     * '띠룽' 효과음 억제용 — 우리가 직접 음소거한 STREAM_SYSTEM 만 기억해 원복한다.
     * 설정('시스템 효과음 억제')을 켰을 때만 듣는 동안 STREAM_SYSTEM 과 STREAM_NOTIFICATION 두 스트림을 음소거해 유지한다.
     * (삼성 기기에서는 구글 음성인식 재시작 '띠룽'이 알림 스트림으로 나온다 — 실기 확인)
     * STREAM_MUSIC(블루투스 안경·음악·내비)은 절대 건드리지 않는다.
     */
    @Volatile
    private var mutedSystemByUs = false

    /** 우리가 직접 음소거한 STREAM_NOTIFICATION 만 기억해 원복한다(시스템과 따로). */
    @Volatile
    private var mutedNotificationByUs = false

    /** 통화 종료·호출 후 대기·오류 재시도에 공용으로 쓰는 '다시 듣기' 러너블(메인 스레드에서만 post/remove). */
    private val resumeRunnable = Runnable { if (running) resumeCapture() }

    /**
     * 마이크 재개 워치독(1초마다) — 2026-12-26 추가.
     *  · 통화 판정(isInCall)을 1초마다 갱신해, resumeCapture 재시도 체인이 끊겼어도 통화 래치가 풀리게 한다.
     *  · 마이크가 꺼져 있고 막는 사유(micBlockReason)도 없는데 [RESUME_WATCHDOG_STUCK_MS] 넘게 이어지면
     *    지난 대기 시각을 정리하고 resumeCapture()를 직접 깨운다(실기 21:16:54→ 29초 멈춤 재발 방지).
     *  · 실제 통화(MODE_IN_CALL/RINGTONE·Telecom·다른 앱 마이크 캡처) 중에는 micBlockReason이 null이 아니므로
     *    절대 마이크를 열지 않는다.
     */
    private val resumeWatchdog = object : Runnable {
        override fun run() {
            if (!running) return
            mainHandler.postDelayed(this, RESUME_WATCHDOG_TICK_MS)
            if (interpPaused || powerSaveStandby) {
                noMicSince = 0L
                return
            }
            val now = System.currentTimeMillis()
            val block = micBlockReason()
            if (block == null && !isMicEngineActive()) {
                if (noMicSince == 0L) {
                    noMicSince = now
                } else if (now - noMicSince >= RESUME_WATCHDOG_STUCK_MS) {
                    val stuckMs = now - noMicSince
                    noMicSince = 0L
                    if (pausedUntil <= now) pausedUntil = 0L
                    if (postCallCooldownUntil <= now) postCallCooldownUntil = 0L
                    inCallSinceLaunch = false
                    PikraState.lastWatchdogNote = "${PikraDiag.formatTime(now)} · 마이크 재개 워치독 — " +
                        "${stuckMs / 1000}초 멈춤 감지(상태=${PikraState.engineStatus}) → resumeCapture 재시도"
                    resumeCapture()
                }
            } else {
                noMicSince = 0L
            }
        }
    }

    /** 지금 우리 마이크 엔진(구글 인식기·증폭 파이프·Vosk·Gemini 캡처)이 돌고 있는지. */
    private fun isMicEngineActive(): Boolean =
        speechSessionActive || speechRecognizer != null || ampSource != null ||
            captureFlag?.get() == true || geminiRunning

    /** SpeechRecognizer가 콜백을 하나도 주지 않고 멈춰 버리는 경우를 깨우는 감시 타이머. */
    private val speechWatchdog: Runnable = Runnable {
        if (!running || !useGoogleEngine || !speechSessionActive) return@Runnable
        if (micBlockReason() != null) {
            // 통화 중·호출 대기 중에는 인식기를 다시 만들지 않는다(마이크를 통화 앱에 넘긴 상태 유지).
            destroySpeechRecognizer()
            scheduleResume(1_000L)
            return@Runnable
        }
        val idle = System.currentTimeMillis() - lastSpeechCallbackAt
        if (idle >= SPEECH_SESSION_TIMEOUT_MS) {
            if (System.currentTimeMillis() < pausedUntil) return@Runnable
            // 상태 문구는 바꾸지 않는다(깜빡임 방지) — 조용히 인식기만 다시 만든다.
            destroySpeechRecognizer()
            scheduleResume(SPEECH_RESTART_DELAY_MS)
        } else {
            mainHandler.removeCallbacks(speechWatchdog)
            mainHandler.postDelayed(speechWatchdog, SPEECH_SESSION_TIMEOUT_MS - idle)
        }
    }

    @Volatile
    private var voskModel: Model? = null
    private var audioRecord: AudioRecord? = null
    private val micStartTimestamps = ArrayDeque<Long>()
    private var captureThread: Thread? = null
    private var captureFlag: AtomicBoolean? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // ---- 화면 꺼짐 호출어 소리 증폭(Android 13+ EXTRA_AUDIO_SOURCE 파이프) ----
    /** 지금 진행 중인 증폭 파이프 세션. 세션이 끝나면 반드시 [stopAmplifiedSource]로 정리한다. */
    private var ampSource: AmplifiedSource? = null
    private var ampThread: Thread? = null
    /** 증폭 경로가 실패한 뒤 이 시각까지는 기존 기본 마이크 경로로만 돈다. */
    @Volatile
    private var ampDisabledUntil = 0L
    /** 이번 듣기 세션 동안은 증폭을 다시 시도하지 않는다(ERROR_CLIENT 확인 후). 새 듣기를 시작할 때 초기화한다. */
    @Volatile
    private var ampDisabledForSession = false
    /** 연속 실패 횟수 — 반복될수록 기본 경로 유지 시간을 늘린다. */
    private var ampFailureCount = 0
    /** 이번 음성인식 세션이 증폭 파이프로 시작됐는지 / 증폭 세션에서 말소리를 실제로 받았는지. */
    private var speechUsedAmplified = false
    private var speechSessionHeardSpeech = false
    /** 최근 증폭 세션의 평균 게인·입출력 RMS(진단 표시용). */
    @Volatile
    private var ampSessionAvgGain = 0.0
    @Volatile
    private var ampSessionInputRms = 0.0
    @Volatile
    private var ampSessionOutputRms = 0.0

    /** 화면 꺼짐·잠금 시 Vosk 오프라인 증폭 호출어 경로가 지금 돌고 있는지. */
    @Volatile
    private var screenOffVoskRunning = false

    /** 화면 꺼짐 Vosk 모델을 압축 해제 중인지. */
    @Volatile
    private var voskLoading = false

    /** 화면 꺼짐 Vosk 모델 로드가 실패한 시각 — 잠시(60초)는 구글 경로로만 듣는다(반복 재시도 방지). */
    @Volatile
    private var screenOffVoskModelFailedAt = 0L

    // ---- Gemini Transcribe Live 1 (gemini-transcribe-live-1) 호출어 엔진 ----
    /** 지금 Gemini Live 호출어 경로가 돌고 있는지. */
    @Volatile
    private var geminiRunning = false

    /** Gemini Live 스트림이 연결되어 setupComplete를 받았는지. */
    @Volatile
    private var geminiReady = false

    private var geminiClient: GeminiLiveWakeClient? = null

    /** 연속 실패·429 뒤 이 시각까지는 Gemini를 건너뛰고 오프라인 Vosk로 듣는다. */
    @Volatile
    private var geminiFallbackUntil = 0L

    /** Vosk 폴백 사유(진단 표시용). 예: "API 키 없음" / "오프라인" / "오류: …". */
    @Volatile
    private var geminiFallbackReason = ""

    private var geminiReconnectCount = 0

    /** interim(실시간) 호출어 후보의 연속 확인 상태 — 같은 문구가 연속 2회 이상일 때만 발동(오발동 방지 최우선). */
    private var geminiInterimWakeKey: String? = null
    private var geminiInterimWakeCount = 0
    private var geminiInterimWakeAt = 0L

    /** 폴백 중 60초마다 Gemini를 다시 시도하는 예약 작업. */
    private val geminiRetryRunnable: Runnable = Runnable {
        if (!running) return@Runnable
        if (PikraState.getWakeEngineMode(this) != PikraState.WAKE_ENGINE_AUTO) return@Runnable
        if (!PikraState.hasGeminiApiKey(this)) return@Runnable
        geminiFallbackUntil = 0L
        if (!isNetworkAvailable()) {
            // 아직 오프라인 — Vosk로 계속 듣고 60초 뒤 다시 본다.
            mainHandler.postDelayed(geminiRetryRunnable, GEMINI_FALLBACK_RETRY_MS)
            return@Runnable
        }
        applyScreenStatePath()
    }

    /** 네트워크가 돌아오면 Vosk 폴백에서 Gemini Live로 곧바로 복귀한다. */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post {
                if (!running) return@post
                if (PikraState.getWakeEngineMode(this@PikraService) != PikraState.WAKE_ENGINE_AUTO) return@post
                if (!PikraState.hasGeminiApiKey(this@PikraService)) return@post
                if (geminiRunning && geminiReady) return@post
                geminiFallbackUntil = 0L
                applyScreenStatePath()
            }
        }
    }
    private var networkCallbackRegistered = false

    /** 화면 켜짐/꺼짐·잠금 해제 변화를 받아 듣기 경로를 바로 바꾼다. */
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF,
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT -> mainHandler.post { if (running) applyScreenStatePath() }
            }
        }
    }

    /** v0.1.1: 직접 합성한 두 음 차임(C6→E6)을 담은 정적 AudioTrack. 재생 지연이 없다. */
    private var wakeTrack: AudioTrack? = null
    private var wakeTrackVolume: Float = -1f

    /** 통화 종료 차임 재생 중 표시 — 재생이 끝날 때까지 새 재생 요청을 막는 가드. */
    @Volatile
    private var endToneBusy = false

    /** 서비스가 멈출 때 진행 중인 종료음 대기를 빨리 끝내기 위한 표시. */
    @Volatile
    private var endToneStop = false

    /** AudioTrack을 못 쓸 때만 쓰는 예전 '띵' 소리(백업). */
    private var toneGenerator: ToneGenerator? = null

    /** 종료음 AudioTrack을 못 쓸 때만 쓰는 백업 소리. */
    private var endToneGenerator: ToneGenerator? = null

    /** 직전 종료음 재생 시각 — 2~3초 안의 중복 재생(종료 감지와 버튼 끊기가 겹칠 때)을 막는다. */
    @Volatile
    private var lastEndToneAt = 0L

    @Volatile
    private var running = false

    @Volatile
    private var cooldownUntil = 0L

    // ---- 절전 대기 (2026-12-30) ----
    /** 절전 대기 중인지 — 폰 마이크·인식기·워크록은 내리고 안경 BLE 연결만 유지한다. */
    @Volatile
    private var powerSaveStandby = false

    /** 절전 대기 중 안경 0x59 스트림(마이크 Opus)에서 '사진 찍어'를 확인하는 세션이 돌고 있는지. */
    @Volatile
    private var standbyStreamActive = false

    /** 스트림 세션 세대 번호 — 끝난 세션 스레드의 늦은 결과를 무시한다. */
    @Volatile
    private var standbyStreamGen = 0

    private val standbyStreamLock = Any()

    /** 안경 0x59 프레임에서 잘라 낸 40바이트 Opus 패킷 큐(bleHandler 스레드가 넣고 세션 스레드가 꺼낸다). */
    private val standbyStreamPackets = ArrayDeque<ByteArray>()

    /** 마지막 0x59 패킷을 받은 시각(ms) — 이 뒤 [STANDBY_STREAM_END_SILENCE_MS] 조용하면 스트림이 끝난 것으로 본다. */
    @Volatile
    private var standbyStreamLastPacketAt = 0L

    /** 명령 처리 직후 같은 스트림의 남은 0x59 패킷을 다시 세지 않는 시각(ms). */
    @Volatile
    private var standbyStreamSuppressUntil = 0L

    /** 안경 스트림 확인 세션 스레드(서비스 종료 때 잠시 기다리기 위함). */
    @Volatile
    private var standbyStreamThread: Thread? = null

    /** 종료 차임 뒤 절전 대기 진입을 예약하는 러너블(메인 스레드). */
    private val powerSaveRunnable = Runnable { checkPowerSaveStandby() }

    /** 안경 음성 명령("사진 찍어"·"동영상 찍어"·"그만") 연타 방지용 쿨다운. */
    @Volatile
    private var voiceCommandCooldownUntil = 0L

    /** 호출 후 피클 통화가 뜰 시간 동안 마이크를 잠시 비켜준다(통화 앱과 마이크 경합 방지). */
    @Volatile
    private var pausedUntil = 0L

    /** 통화 종료 후 유예(POST_CALL_COOLDOWN_MS)가 끝나는 시각 — 종료음·버튼 딸깍 소리로 재호출되지 않게. */
    @Volatile
    private var postCallCooldownUntil = 0L

    /** 통화 상태 래치 — 통화 중에는 어떤 경로로도 인식기·마이크를 다시 잡지 않는다. */
    @Volatile
    private var callLatched = false

    @Volatile
    private var callLatchedAt = 0L

    /**
     * 이번 래치에서 실제 통화 신호(통화 모드·Telecom·다른 앱 마이크 캡처)를 봤는지.
     * 이 값이 true일 때만 래치가 풀릴 때 종료음과 통화 후 유예(POST_CALL_COOLDOWN_MS)를 준다.
     * ('통화 시작' 클릭 유예만으로 걸린 래치는 확정이 아니므로 조용히 푼다 — 2026-12-26 거짓 종료음 수정)
     */
    @Volatile
    private var callConfirmed = false

    /** 통화 신호가 모두 사라진 첫 시각 — 이 시각부터 [CALL_END_CONFIRM_MS] 이어지면 통화 종료로 보고 래치를 푼다. */
    private var callQuietSince = 0L

    /** 다른 앱 마이크 캡처가 이어지기 시작한 시각 — [OTHER_MIC_CONFIRM_MS] 이상 이어져야 실제 통화로 확정한다. */
    private var otherMicSince = 0L

    /** 마이크를 열지 않고 오디오 모드(IN_COMMUNICATION) 정리를 기다리기 시작한 시각(최대 [AUDIO_MODE_WAIT_MAX_MS]). */
    private var audioModeWaitSince = 0L

    /** 마이크 재개 워치독: 막는 사유도 없이 마이크가 꺼져 있던 첫 시각. */
    private var noMicSince = 0L

    /** 진단 [기록]의 'resumeCapture 건너뜀' 줄 스로틀용. */
    private var lastResumeSkipReason = ""
    private var lastResumeSkipAt = 0L

    /** 호출 뒤 실제로 통화 상태(isInCall)가 된 것을 봤는지. 보면 통화가 끝나는 즉시 다시 듣는다. */
    @Volatile
    private var inCallSinceLaunch = false

    /** 실시간 통역(통역 탭)이 마이크를 쓰는 동안 호출어 듣기를 잠시 멈추는 표시. */
    @Volatile
    private var interpPaused = false

    /** 절전 대기 중에 시작한 통역인지 — 통역이 끝나면 다시 절전 대기로 돌아간다. */
    @Volatile
    private var interpStartedFromStandby = false

    /** 매일 자동 가져오기 트리거: 날짜 변경(자정)·시간대·시간 변경·Wi-Fi 라디오 켜짐. */
    private val autoSyncTriggerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED ->
                    mainHandler.post { PikraAutoSync.onDateOrTimeChanged(this@PikraService, intent?.action ?: "") }
                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1)
                    if (state == WifiManager.WIFI_STATE_ENABLED) {
                        mainHandler.post { PikraAutoSync.maybeRun(this@PikraService, "Wi-Fi 켜짐") }
                    }
                }
            }
        }
    }

    /** 서비스가 듣는 동안 1분마다 날짜 변경·재시도 조건을 점검한다(콜백 없이도 자정을 넘기게). */
    private val autoSyncTickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            if (!interpPaused) PikraAutoSync.maybeRun(this@PikraService, "주기")
            mainHandler.postDelayed(this, AUTO_SYNC_TICK_MS)
        }
    }

    private var autoSyncReceiverRegistered = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        PikraNotify.ensureChannels(this)
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        prewarmWakeTone()
        GlassesManager.init(this)
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(this, screenStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (_: Exception) {
        }
        registerAutoSyncReceiver()
    }

    private fun registerAutoSyncReceiver() {
        if (autoSyncReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            }
            ContextCompat.registerReceiver(this, autoSyncTriggerReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            autoSyncReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterAutoSyncReceiver() {
        if (!autoSyncReceiverRegistered) return
        autoSyncReceiverRegistered = false
        try {
            unregisterReceiver(autoSyncTriggerReceiver)
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopListening()
                return START_NOT_STICKY
            }
            ACTION_TEST_LAUNCH -> {
                if (!running) startListening()
                triggerPickleCall()
                return START_STICKY
            }
            ACTION_REAPPLY_PATH -> {
                // 설정(상시 오프라인 대기·화면 꺼짐 호출어 증폭·호출어 마이크)을 바꾼 직후 듣기 경로를 바로 맞춘다.
                val restartMic = intent.getBooleanExtra(EXTRA_RESTART_MIC, false)
                if (running) mainHandler.post {
                    if (!running) return@post
                    if (powerSaveStandby) {
                        // 절전 대기 중 설정 변경 — 절전 대기 설정을 끄면 곧바로 듣기를 다시 켠다.
                        if (!PikraState.isPowerSaveStandbyEnabled(this@PikraService)) {
                            startListening()
                        }
                        return@post
                    }
                    if (restartMic) {
                        // 호출어 마이크 설정 변경 — 지금 잡고 있는 마이크를 내리고 새 설정으로 다시 연다.
                        stopCapture()
                        destroySpeechRecognizer()
                        resumeCapture()
                    } else {
                        applyScreenStatePath()
                    }
                }
                return START_STICKY
            }
            ACTION_INTERP_PAUSE -> {
                // 실시간 통역 시작 — 같은 마이크를 쓰므로 통역이 도는 동안 호출어 듣기를 잠시 멈춘다.
                // 2026-12-26: 통역 쪽이 AudioRecord를 열기 전에 호출어 마이크가 **완전히 닫힐 때까지** 기다릴 수 있게
                // 닫힘이 끝난 시각([PikraState.interpWakeReleasedAt])을 남긴다(이전엔 비동기 요청 직후 바로 마이크를 열어
                // 안드로이드 16에서 통역 마이크가 무음(0)으로 들어가는 경쟁 상태가 있었다).
                interpPaused = true
                PikraState.interpPausedByService = true
                val wasStandbyForInterp = powerSaveStandby
                if (wasStandbyForInterp) interpStartedFromStandby = true
                if (running) mainHandler.post {
                    if (!running) {
                        PikraState.interpWakeReleasedAt = System.currentTimeMillis()
                        return@post
                    }
                    if (wasStandbyForInterp) {
                        // 절전 대기 중 통역 시작 — 통역이 화면 꺼짐에서도 마이크를 쓸 수 있게 마이크 포그라운드로 복귀한다
                        // (interpPaused=true라 호출어 엔진은 켜지지 않는다).
                        startListening(fromStandby = true)
                    }
                    stopCapture()
                    destroySpeechRecognizer()
                    mainHandler.removeCallbacks(resumeRunnable)
                    PikraState.setEngineStatus("통역 중 — 호출어 듣기 잠시 멈춤")
                    PikraState.micInterlockText = "통역 중 — 마이크를 통역이 쓰고 있어요"
                    // stopCapture()·destroySpeechRecognizer()까지 끝난 뒤에 알린다.
                    PikraState.interpWakeReleasedAt = System.currentTimeMillis()
                } else {
                    PikraState.interpWakeReleasedAt = System.currentTimeMillis()
                }
                return START_STICKY
            }
            ACTION_INTERP_RESUME -> {
                interpPaused = false
                PikraState.interpPausedByService = false
                if (interpStartedFromStandby) {
                    interpStartedFromStandby = false
                    if (running) mainHandler.post {
                        // 절전 대기 중 시작한 통역이 끝났다 — 다시 절전 대기로 돌아간다.
                        if (running && !powerSaveStandby) enterPowerSaveStandby()
                    }
                } else if (running) mainHandler.post {
                    if (running) resumeCapture()
                }
                // 통역 중에는 미뤄 둔 매일 자동 가져오기가 있으면 이제 실행한다(마이크 정리 뒤 잠시 후).
                mainHandler.postDelayed({ PikraAutoSync.maybeRun(this, "통역 종료") }, 1_500L)
                return START_STICKY
            }
            else -> {
                startListening()
                return START_STICKY
            }
        }
    }

    private fun startListening(fromStandby: Boolean = false) {
        val wasStandby = powerSaveStandby
        if (wasStandby) {
            // 절전 대기 해제 — 폰 마이크·호출어 듣기를 다시 살린다.
            powerSaveStandby = false
            PikraState.isPowerSaveStandby = false
            mainHandler.removeCallbacks(powerSaveRunnable)
            cancelStandbyStreamSession(clearSuppress = true)
            val now = System.currentTimeMillis()
            PikraState.lastPowerSaveNote = "${PikraDiag.formatTime(now)} · [절전 대기] 해제 — 듣기 재개"
            GlassesManager.appendLog("${PikraDiag.formatTime(now).substringAfter(' ')} [절전 대기] 해제 — 듣기 재개")
        }
        running = true
        keepStatusOnDestroy = false
        PikraState.isListening = true
        // 지난번 프로세스가 원복 전에 끝났더라도, 우리가 음소거해 둔 표시가 남아 있으면 먼저 되돌린다.
        unmuteRecognizerBeeps()
        // 통화 판정·마이크 재개 워치독을 1초마다 돌린다(상태 고착 방지).
        noMicSince = 0L
        audioModeWaitSince = 0L
        mainHandler.removeCallbacks(resumeWatchdog)
        mainHandler.postDelayed(resumeWatchdog, RESUME_WATCHDOG_TICK_MS)
        // 새 듣기 세션 — 증폭 파이프 실패 기록을 초기화한다.
        ampDisabledForSession = false
        ampDisabledUntil = 0L
        ampFailureCount = 0
        PikraState.setEngineStatus("서비스 시작 중…")
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } catch (e: Exception) {
            if (wasStandby || fromStandby) {
                // 절전 대기에서 마이크 포그라운드로 돌아가지 못했어도 서비스(안경 BLE 연결)는 살린다.
                running = true
                powerSaveStandby = true
                PikraState.isPowerSaveStandby = true
                PikraState.isListening = false
                PikraState.setEngineStatus(STATUS_POWER_SAVE, force = true)
                val now = System.currentTimeMillis()
                PikraState.lastPowerSaveNote =
                    "${PikraDiag.formatTime(now)} · [절전 대기] 마이크 포그라운드 복귀 실패(${e.javaClass.simpleName}) — 절전 대기 유지"
                GlassesManager.appendLog(
                    "${PikraDiag.formatTime(now).substringAfter(' ')} [절전 대기] 마이크 포그라운드 복귀 실패(${e.javaClass.simpleName}) — 절전 대기 유지"
                )
                return
            }
            running = false
            PikraState.isListening = false
            PikraState.setEngineStatus("서비스 시작 실패: ${e.javaClass.simpleName}", force = true)
            PikraNotify.postAlert(this, "피크라를 다시 켜지 못했어요 — 앱을 열어 '듣기 시작'을 눌러 주세요")
            stopSelf()
            return
        }
        acquireWakeLock()
        // 안경(HeyCyan) BLE 연결을 서비스 수명 동안 유지한다(Activity를 닫아도 끊기지 않게).
        GlassesManager.onServiceStarted(this)
        registerAutoSyncReceiver()
        // 매일 자동 가져오기 — 듣기 시작 시 오늘 날짜와 마지막 동기화 날짜를 비교하고, 1분마다 점검한다.
        mainHandler.removeCallbacks(autoSyncTickRunnable)
        mainHandler.postDelayed(autoSyncTickRunnable, AUTO_SYNC_TICK_MS)
        if (!fromStandby) PikraAutoSync.maybeRun(this, "듣기 시작")
        // 안경 뒤쪽 터치 키(0x59 프레임) → 호출어 없이 바로 피클 통화.
        GlassesManager.onGlassesButton = { mainHandler.post { handleGlassesButtonPressed() } }
        // 절전 대기 중 안경 마이크 스트림(0x59) 명령 인식용 원본 Opus 패킷.
        GlassesManager.onGlassesAudioFrame = { payload -> onGlassesAudioPayload(payload) }
        // 통화 종료음 재생 요청 훅 — 접근성 서비스가 안경 버튼으로 '통화 종료' 클릭에 성공하면 부른다.
        PikraState.endToneSink = { source -> mainHandler.post { if (running) playEndTone(source) } }
        if (!hasMicPermission()) {
            PikraState.setEngineStatus("마이크 권한 없음")
            PikraNotify.postAlert(this, "마이크 권한이 없어 듣지 못해요. 앱에서 마이크 권한을 허용해 주세요.")
            return
        }
        useGoogleEngine = isSpeechRecognizerAvailable()
        screenOffVoskModelFailedAt = 0L
        registerNetworkCallback()
        if (interpPaused) {
            // 통역 중에 듣기 서비스가 시작됐다 — 통역이 끝날 때까지 호출어 듣기를 멈춘다.
            PikraState.setEngineStatus("통역 중 — 호출어 듣기 잠시 멈춤")
            PikraState.micInterlockText = "통역 중 — 마이크를 통역이 쓰고 있어요"
            return
        }
        if (shouldUseGeminiWake()) {
            // 자동 설정 + Gemini API 키 + 온라인: Gemini Transcribe Live 1로 호출어·명령을 듣는다.
            PikraState.wakeEngineLabel = "Gemini Live 1 (연결 중…)"
            PikraState.engineName = ENGINE_NAME_GEMINI
            PikraState.rmsIsDb = false
            PikraState.setEngineStatus("Gemini Live 호출어 연결 중…")
            startGeminiWakePath()
        } else if (shouldUseScreenOffVosk()) {
            // 화면 꺼짐·잠금 + 설정 켜짐(또는 자동 설정의 Vosk 폴백): 구글 인식기 대신 Vosk 오프라인 증폭 호출어 경로로 시작한다.
            PikraState.engineName = if (PikraState.getWakeEngineMode(this) == PikraState.WAKE_ENGINE_AUTO || PikraState.isAlwaysOfflineWakeEnabled(this)) ENGINE_NAME_VOSK_ALWAYS else ENGINE_NAME_VOSK_SCREEN_OFF
            PikraState.wakeEngineLabel = voskFallbackLabel()
            PikraState.rmsIsDb = false
            PikraState.setEngineStatus("오프라인 호출어 준비 중…")
            startScreenOffVoskPath()
        } else if (useGoogleEngine) {
            PikraState.engineName = ENGINE_NAME_GOOGLE
            PikraState.wakeEngineLabel = ENGINE_NAME_GOOGLE
            PikraState.rmsIsDb = true
            PikraState.audioSourceName = SPEECH_RECOGNIZER_SOURCE
            PikraState.setEngineStatus("구글 음성인식 시작 중…")
            startSpeechRecognition()
        } else {
            PikraState.engineName = ENGINE_NAME_VOSK
            PikraState.wakeEngineLabel = ENGINE_NAME_VOSK
            PikraState.rmsIsDb = false
            initVoskAndListen()
        }
    }

    private fun isSpeechRecognizerAvailable(): Boolean = try {
        SpeechRecognizer.isRecognitionAvailable(this)
    } catch (_: Exception) {
        false
    }

    private fun stopListening() {
        running = false
        PikraState.isListening = false
        mainHandler.removeCallbacks(powerSaveRunnable)
        cancelStandbyStreamSession(clearSuppress = true)
        powerSaveStandby = false
        PikraState.isPowerSaveStandby = false
        resetCallLatch()
        PikraState.micInterlockText = "듣기 꺼짐"
        GlassesManager.onGlassesButton = null
        GlassesManager.onGlassesAudioFrame = null
        PikraState.endToneSink = null
        unregisterNetworkCallback()
        PikraState.setEngineStatus("듣기 꺼짐", force = true)
        mainHandler.removeCallbacksAndMessages(null)
        unregisterAutoSyncReceiver()
        GlassesManager.onGlassesButton = null
        stopCapture()
        destroySpeechRecognizer()
        unmuteRecognizerBeeps()
        GlassesManager.onServiceStopped()
        releaseWakeLock()
        try {
            wakeTrack?.release()
        } catch (_: Exception) {
        }
        wakeTrack = null
        endToneStop = true
        try {
            toneGenerator?.release()
        } catch (_: Exception) {
        }
        toneGenerator = null
        try {
            endToneGenerator?.release()
        } catch (_: Exception) {
        }
        endToneGenerator = null
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    /** 치명적 오류: 상태를 남기고 듣기를 완전히 멈춘다(자동 재시도 안 함). */
    private fun stopWithError(message: String) {
        PikraState.recordUnavailable(this, message)
        PikraNotify.postAlert(this, "피크라 듣기가 멈췄어요 — $message")
        keepStatusOnDestroy = true
        stopListening()
        PikraState.setEngineStatus(message, force = true)
    }

    // ------------------------------------------------------------------
    // 구글 음성인식(SpeechRecognizer) 청취 경로 (메인 스레드에서만 생성·호출)
    // ------------------------------------------------------------------

    private fun resumeCapture() {
        if (!running) return
        if (powerSaveStandby) {
            // 절전 대기 중에는 어떤 경로로도 마이크를 다시 열지 않는다(해제는 안경 신호·사용자 시작만).
            stopCapture()
            destroySpeechRecognizer()
            return
        }
        if (interpPaused) {
            // 통역 중에는 같은 마이크를 통역이 쓴다 — 호출어 듣기는 잠시 멈춘다.
            stopCapture()
            destroySpeechRecognizer()
            PikraState.setEngineStatus("통역 중 — 호출어 듣기 잠시 멈춤")
            PikraState.micInterlockText = "통역 중 — 마이크를 통역이 쓰고 있어요"
            return
        }
        val block = micBlockReason()
        if (block != null) {
            val now = System.currentTimeMillis()
            if (block == BLOCK_IN_CALL) {
                // 2026-12-26: 래치가 '확정된 통화'일 때만 "통화 중"으로 보여 준다.
                // '통화 시작' 클릭 유예만으로 걸린 래치는 아직 통화가 아니므로 "통화 여는 중…"으로 보여 준다.
                if (callConfirmed) {
                    PikraState.setEngineStatus(STATUS_IN_CALL)
                    PikraState.micInterlockText = "통화 중 — 마이크 사용 안 함"
                } else {
                    PikraState.setEngineStatus(STATUS_OPENING_CALL)
                    PikraState.micInterlockText = "통화 여는 중 — 마이크 잠금"
                }
                destroySpeechRecognizer()
                stopCapture()
                unmuteRecognizerBeeps()
            } else if (now < postCallCooldownUntil) {
                PikraState.setEngineStatus(STATUS_AFTER_CALL)
                PikraState.micInterlockText = "통화 종료 유예 — ${POST_CALL_COOLDOWN_MS / 1000}초 뒤 다시 듣기"
            } else {
                PikraState.setEngineStatus(STATUS_OPENING_CALL)
                PikraState.micInterlockText = "통화 여는 중 — 마이크 잠금"
            }
            noteResumeSkip(block, now)
            scheduleResume(1_000L)
            return
        }
        if (shouldUseGeminiWake()) {
            // 자동 설정 + Gemini API 키 + 온라인: 구글 인식기·Vosk 캡처를 내리고 Gemini Live로 듣는다.
            if (speechSessionActive || speechRecognizer != null) destroySpeechRecognizer()
            startGeminiWakePath()
            return
        }
        if (shouldUseScreenOffVosk()) {
            // 화면 꺼짐·잠금 + 설정 켜짐(또는 자동 설정의 Vosk 폴백): 구글 인식기를 내리고 Vosk 오프라인 증폭 호출어 경로로 듣는다.
            if (speechSessionActive || speechRecognizer != null) destroySpeechRecognizer()
            if (geminiRunning) stopCapture()
            startScreenOffVoskPath()
            return
        }
        if (screenOffVoskRunning || geminiRunning) stopCapture()
        if (useGoogleEngine) startSpeechRecognition() else startCapture()
    }

    // ------------------------------------------------------------------
    // 화면 꺼짐·잠금 시 Vosk 오프라인 증폭 호출어 경로
    // ------------------------------------------------------------------

    /** 화면이 꺼져 있거나 잠금 화면인지(잠금 화면은 화면이 켜져 있어도 포함). */
    private fun isScreenOffOrLocked(): Boolean = try {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val interactive = pm.isInteractive
        (!interactive) || km.isKeyguardLocked
    } catch (_: Exception) {
        false
    }

    /**
     * Gemini Live 호출어 경로를 쓸지 정한다.
     *  · 호출어 인식 엔진 설정이 '자동(Gemini Live → 오프라인)'이고 API 키가 있으며 온라인이고
     *    연속 실패 폴백 대기 중이 아닐 때만 true.
     */
    private fun shouldUseGeminiWake(): Boolean {
        if (!running) return false
        if (PikraState.getWakeEngineMode(this) != PikraState.WAKE_ENGINE_AUTO) return false
        if (!PikraState.hasGeminiApiKey(this)) return false
        if (System.currentTimeMillis() < geminiFallbackUntil) return false
        return isNetworkAvailable()
    }

    private fun isNetworkAvailable(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (_: Exception) {
        false
    }

    /** 오프라인 Vosk로 듣는 지금의 까닭을 진단 한 줄로 — "Vosk 폴백 (API 키 없음)" 등. */
    private fun voskFallbackLabel(): String {
        if (PikraState.getWakeEngineMode(this) == PikraState.WAKE_ENGINE_VOSK) {
            return "Vosk 오프라인 (오프라인만 설정)"
        }
        return when {
            !PikraState.hasGeminiApiKey(this) -> "Vosk 폴백 (API 키 없음)"
            !isNetworkAvailable() -> "Vosk 폴백 (오프라인)"
            geminiFallbackReason.isNotBlank() -> "Vosk 폴백 (${geminiFallbackReason.take(60)})"
            else -> "Vosk 폴백"
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        networkCallbackRegistered = false
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
    }

    /**
     * 오프라인 Vosk 호출어 경로를 쓸지 정한다.
     *  · 호출어 인식 엔진 설정이 '자동'(기본)이면 Gemini를 못 쓸 때(키 없음·오프라인·오류 폴백) 항상 Vosk로 듣는다.
     *  · '오프라인(Vosk)만'이면 기존처럼 상시 오프라인 대기(기본 켜짐) 또는 화면 꺼짐·잠금 + 증폭 설정일 때 Vosk 경로.
     */
    private fun shouldUseScreenOffVosk(): Boolean {
        if (System.currentTimeMillis() - screenOffVoskModelFailedAt < SCREEN_OFF_VOSK_FAIL_BACKOFF_MS) return false
        if (shouldUseGeminiWake()) return false
        if (PikraState.getWakeEngineMode(this) == PikraState.WAKE_ENGINE_AUTO) return true
        if (PikraState.isAlwaysOfflineWakeEnabled(this)) return true
        if (!PikraState.isWakeAmplifyEnabled(this)) return false
        return isScreenOffOrLocked()
    }

    /**
     * 화면 꺼짐 Vosk 경로를 시작한다. 모델이 아직 안 풀렸으면 압축을 풀고 이어서 시작한다.
     * 모델 로드가 실패하면 60초 동안은 기존 경로(구글/Vosk 기본)로만 듣는다.
     */
    private fun startScreenOffVoskPath() {
        if (!running) return
        if (powerSaveStandby) return
        if (interpPaused) return
        if (shouldUseGeminiWake()) {
            // 그 사이 Gemini로 듣게 됐으면 Vosk 대신 Gemini 경로로
            startGeminiWakePath()
            return
        }
        PikraState.wakeEngineLabel = voskFallbackLabel()
        if (voskModel != null) {
            startCapture(screenOffVosk = true)
            return
        }
        if (voskLoading) return // 압축 해제가 끝나면 아래 완료 콜백에서 시작한다.
        voskLoading = true
        PikraState.setEngineStatus("오프라인 호출어 모델 준비 중…")
        StorageService.unpack(
            this,
            "model-ko",
            "model-dir",
            { unpackedModel ->
                mainHandler.post {
                    voskLoading = false
                    voskModel = unpackedModel
                    if (!running) return@post
                    onVoskModelReady()
                }
            },
            { exception ->
                val reason = exception?.message?.takeIf { it.isNotBlank() }
                    ?: exception?.javaClass?.simpleName ?: "알 수 없는 오류"
                mainHandler.post {
                    voskLoading = false
                    screenOffVoskModelFailedAt = System.currentTimeMillis()
                    PikraState.amplifyNote = "오프라인 Vosk 모델 로드 실패($reason) — 기존 경로로 듣기"
                    if (!running) return@post
                    if (shouldUseGeminiWake()) {
                        // Gemini 경로는 Vosk 모델 없이도 돌아간다(재연결 빈틈 폴백만 건너뜀).
                    } else if (useGoogleEngine) {
                        startSpeechRecognition()
                    } else {
                        startCapture()
                    }
                }
            }
        )
    }

    /** Vosk 모델 압축 해제가 끝났을 때 지금 상태에 맞는 경로를 시작한다. */
    private fun onVoskModelReady() {
        if (!running || powerSaveStandby) return
        when {
            shouldUseGeminiWake() -> if (!geminiRunning) startGeminiWakePath()
            shouldUseScreenOffVosk() -> startCapture(screenOffVosk = true)
            useGoogleEngine -> startSpeechRecognition()
            else -> startCapture()
        }
    }

    /**
     * Gemini 경로가 돌기도 전에 오프라인 Vosk 모델을 미리 풀어 둔다.
     * Gemini가 아직 연결되지 않았거나 goAway·구분 재연결 중인 1~2초 빈틈에 같은 마이크 PCM을
     * 오프라인 Vosk로 계속 받아 호출어를 놓치지 않게 하려는 것.
     */
    private fun ensureVoskModelLoaded() {
        if (voskModel != null || voskLoading) return
        if (System.currentTimeMillis() - screenOffVoskModelFailedAt < SCREEN_OFF_VOSK_FAIL_BACKOFF_MS) return
        voskLoading = true
        StorageService.unpack(
            this,
            "model-ko",
            "model-dir",
            { unpackedModel ->
                mainHandler.post {
                    voskLoading = false
                    voskModel = unpackedModel
                }
            },
            { exception ->
                val reason = exception?.message?.takeIf { it.isNotBlank() }
                    ?: exception?.javaClass?.simpleName ?: "알 수 없는 오류"
                mainHandler.post {
                    voskLoading = false
                    screenOffVoskModelFailedAt = System.currentTimeMillis()
                    PikraState.amplifyNote = "오프라인 Vosk 모델 로드 실패($reason) — 재연결 빈틈 폴백 없이 Gemini만 사용"
                }
            }
        )
    }

    /** 화면 켜짐/꺼짐·잠금 상태가 바뀌었을 때(또는 설정 변경 직후) 듣기 경로를 바로 맞춘다. */
    private fun applyScreenStatePath() {
        if (!running) return
        if (powerSaveStandby) return
        if (interpPaused) return
        val block = micBlockReason()
        if (block != null) {
            // 통화 중·호출 대기 중에는 화면이 켜져도 화면 꺼짐 캡처가 마이크를 잡고 있지 않게 내린다.
            // 2026-12-26: 예전에는 BLOCK_IN_CALL일 때 stopCapture()만 하고 return해, stopCapture가 지운
            // resumeRunnable(재시도 체인)을 다시 걸지 않아 상태가 '통화 중/여는 중'에 영구 고착됐다(실기 21:16~21:19).
            // 이제 어떤 경우에도 재시도(resumeRunnable 1초)를 다시 건다.
            if (block == BLOCK_IN_CALL) {
                if (callConfirmed) {
                    PikraState.setEngineStatus(STATUS_IN_CALL)
                    PikraState.micInterlockText = "통화 중 — 마이크 사용 안 함"
                } else {
                    PikraState.setEngineStatus(STATUS_OPENING_CALL)
                    PikraState.micInterlockText = "통화 여는 중 — 마이크 잠금"
                }
                destroySpeechRecognizer()
                stopCapture()
            }
            noteResumeSkip(block, System.currentTimeMillis())
            scheduleResume(1_000L)
            return
        }
        if (shouldUseGeminiWake()) {
            // 이미 Gemini 경로가 돌고 있으면(연결 중·재연결 중 포함) 그대로 두고, 아니면 연다.
            if (geminiRunning && geminiClient != null && captureFlag?.get() == true) return
            if (speechSessionActive || speechRecognizer != null) destroySpeechRecognizer()
            mainHandler.removeCallbacks(resumeRunnable)
            startGeminiWakePath()
            return
        }
        if (shouldUseScreenOffVosk()) {
            if (speechSessionActive || speechRecognizer != null) destroySpeechRecognizer()
            if (geminiRunning) stopCapture()
            if (screenOffVoskRunning && captureFlag?.get() == true) return
            mainHandler.removeCallbacks(resumeRunnable)
            startScreenOffVoskPath()
        } else {
            if (geminiRunning) {
                stopCapture()
                scheduleResume(200L)
            } else if (screenOffVoskRunning) {
                stopCapture()
                scheduleResume(200L)
            } else if (useGoogleEngine && !speechSessionActive) {
                scheduleResume(200L)
            }
        }
    }

    /**
     * 마이크를 잡으면 안 되는 순간인지 판단한다.
     *  - [BLOCK_IN_CALL]: 이미 통화 중(오디오 모드·Telecom·다른 앱 마이크 캡처)·통화 시작 버튼 누른 직후 유예 시간
     *  - [BLOCK_OPENING]: 호출 직후 대기 중이거나 '통화 시작' 자동 클릭 창이 살아 있음
     *  - null: 마이크를 써도 되는 상태
     */
    private fun micBlockReason(): String? {
        if (isInCall()) return BLOCK_IN_CALL
        if (System.currentTimeMillis() < pausedUntil) return BLOCK_OPENING
        if (PikraState.isPendingActive()) return BLOCK_OPENING
        return null
    }

    private fun scheduleResume(delayMs: Long) {
        mainHandler.removeCallbacks(resumeRunnable)
        mainHandler.postDelayed(resumeRunnable, delayMs)
    }

    /**
     * resumeCapture()가 건너뛰어진 까닭을 진단([기록])에 한 줄로 남긴다.
     * 같은 사유가 이어지면 5초에 한 번만 갱신해 로그를 더럽히지 않는다.
     */
    private fun noteResumeSkip(block: String, now: Long) {
        val reason = when (block) {
            BLOCK_IN_CALL -> if (callConfirmed) "in_call(통화 확정)" else "in_call(시작 유예)"
            BLOCK_OPENING -> if (now < pausedUntil) {
                "opening(paused ${(pausedUntil - now + 999) / 1000}초 남음)"
            } else {
                "opening(pending 자동 클릭 창 ${(PikraState.pendingRemainingMs(now) + 999) / 1000}초 남음)"
            }
            else -> block
        }
        if (reason == lastResumeSkipReason && now - lastResumeSkipAt < 5_000L) return
        lastResumeSkipReason = reason
        lastResumeSkipAt = now
        PikraState.lastResumeSkipNote = "${PikraDiag.formatTime(now)} · resumeCapture 건너뜀 blockedBy=$reason · " +
            "inCallSinceLaunch=${yn(inCallSinceLaunch)} · " +
            "postCallCooldown=${if (now < postCallCooldownUntil) "${(postCallCooldownUntil - now + 999) / 1000}초 남음" else "없음"}"
    }

    private fun yn(v: Boolean): String = if (v) "예" else "아니오"

    private fun remainingText(until: Long, now: Long): String =
        if (until <= now) "없음" else String.format(Locale.US, "%.1f초 남음", (until - now) / 1000.0)

    private fun ensureSpeechRecognizer(): SpeechRecognizer? {
        speechRecognizer?.let { return it }
        return try {
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer.setRecognitionListener(recognitionListener)
            speechRecognizer = recognizer
            recognizer
        } catch (e: Exception) {
            PikraState.setEngineStatus("음성인식기 생성 실패: ${e.javaClass.simpleName}")
            speechRecognizer = null
            null
        }
    }

    private fun destroySpeechRecognizer() {
        speechSessionActive = false
        stopAmplifiedSource()
        val recognizer = speechRecognizer
        speechRecognizer = null
        if (recognizer != null) {
            try {
                recognizer.setRecognitionListener(null)
            } catch (_: Exception) {
            }
            try {
                recognizer.cancel()
            } catch (_: Exception) {
            }
            try {
                recognizer.destroy()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildSpeechIntent(audioSource: ParcelFileDescriptor? = null): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            if (audioSource != null) {
                // Android 13+: 앱이 직접 읽어 증폭한 PCM을 파이프로 넘겨 구글 인식기가 이 소리를 쓰게 한다.
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audioSource)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, AMP_SAMPLE_RATE)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            }
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, SPEECH_LANGUAGE)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, SPEECH_LANGUAGE)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, SPEECH_MAX_RESULTS)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            // 한 번의 인식 세션이 침묵 때문에 너무 빨리(≈5초) 끝나 '띠룽' 소리·재시작이 반복되지 않게
            // 침묵·최소 길이 값을 넉넉하게 준다(값을 실제로 따르는지는 인식 서비스 구현에 따라 다르다).
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                SPEECH_MIN_LENGTH_MS
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                SPEECH_COMPLETE_SILENCE_MS
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                SPEECH_POSSIBLY_COMPLETE_SILENCE_MS
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Android 13+: '피크라'·'비크라'·'비켜라' 쪽으로 인식 결과를 편향시킨다.
                putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, BIASING_STRINGS)
            }
        }

    // ------------------------------------------------------------------
    // 화면 꺼짐 호출어 소리 증폭 (AudioRecord → 가변 게인/소프트 리미터 → EXTRA_AUDIO_SOURCE 파이프)
    // ------------------------------------------------------------------

    /** 화면이 꺼져 있을 때만(=호출어 감도가 떨어지는 조건) 증폭 파이프 경로를 쓴다. Android 13(API 33)+. */
    private fun shouldUseAmplifiedSource(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (!PikraState.isWakeAmplifyEnabled(this)) return false
        if (ampDisabledForSession) return false
        if (System.currentTimeMillis() < ampDisabledUntil) return false
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isInteractive.not()
        } catch (_: Exception) {
            false
        }
    }

    /** 증폭 경로를 쓰지 않을 때 진단용 사유 문구. */
    private fun amplifySkipReason(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return AMP_MODE_BASE_SDK
        if (!PikraState.isWakeAmplifyEnabled(this)) return AMP_MODE_BASE_OFF
        if (ampDisabledForSession) return AMP_MODE_BASE_SESSION_OFF
        if (System.currentTimeMillis() < ampDisabledUntil) return AMP_MODE_BASE_FALLBACK
        return AMP_MODE_BASE_SCREEN_ON
    }

    /**
     * 증폭 경로 실패를 기록한다.
     *  · ERROR_CLIENT: 이 기기의 구글 인식기가 증폭 파이프를 거부한 것 — 그 듣기 세션 동안은 증폭을 다시 시도하지 않는다.
     *  · 그 밖의 실패: 1분→2분→10분 순으로 기본 마이크 경로 유지 시간을 늘린다.
     */
    private fun noteAmplifyFailure(reason: String) {
        ampFailureCount++
        if (reason == "ERROR_CLIENT") {
            ampDisabledForSession = true
            ampDisabledUntil = System.currentTimeMillis() + AMP_ERROR_CLIENT_COOLDOWN_MS
            PikraState.amplifyMode = AMP_MODE_BASE_SESSION_OFF
            PikraState.amplifyNote = "증폭 실패($reason) — 이번 듣기 동안 증폭 재시도 안 함"
            return
        }
        val cooldownMs = when {
            ampFailureCount >= 3 -> 10 * 60_000L
            ampFailureCount == 2 -> 2 * 60_000L
            else -> 60_000L
        }
        ampDisabledUntil = System.currentTimeMillis() + cooldownMs
        PikraState.amplifyMode = AMP_MODE_BASE_FALLBACK
        PikraState.amplifyNote = "증폭 실패($reason) — ${cooldownMs / 1000}초 동안 기본 경로"
    }

    /** 20ms(320샘플 @16kHz) 프레임을 읽어 증폭해 파이프에 써 넣을 AudioRecord를 만든다. */
    private fun createAmplifyAudioRecord(): AudioRecord? {
        if (!hasMicPermission()) return null
        val minBuf = AudioRecord.getMinBufferSize(
            AMP_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val bufBytes = maxOf(minBuf * 2, AMP_FRAME_SAMPLES * 2 * 8)
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            try {
                val record = AudioRecord(
                    source,
                    AMP_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
                if (record.state == AudioRecord.STATE_INITIALIZED) return record
                releaseQuietly(record)
            } catch (_: Exception) {
            }
        }
        return null
    }

    /** 마이크·파이프·스레드를 준비해 증폭 파이프 세션을 시작한다. 실패하면 null. */
    private fun startAmplifiedSource(): AmplifiedSource? {
        stopAmplifiedSource() // 혹시 남아 있는 이전 세션이 있으면 먼저 정리한다.
        val record = createAmplifyAudioRecord() ?: return null
        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (_: Exception) {
            releaseQuietly(record)
            return null
        }
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        val preferredNote = applyPreferredMicIfConfigured(record)
        try {
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("recordingState=${record.recordingState}")
            }
        } catch (_: Exception) {
            closeQuietly(readEnd)
            closeQuietly(writeEnd)
            releaseQuietly(record)
            return null
        }
        noteMicStarted(record, "증폭 파이프(SpeechRecognizer)", preferredNote)
        val out = ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)
        val src = AmplifiedSource(record, readEnd, out, AtomicBoolean(true))
        ampSessionAvgGain = 0.0
        ampSessionInputRms = 0.0
        ampSessionOutputRms = 0.0
        ampSource = src
        ampThread = Thread({ amplifyCaptureLoop(src) }, "pikra-amp").apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
        return src
    }

    /**
     * 증폭 파이프 세션을 정리한다(세션 종료·오류·정지·서비스 종료 때 항상 호출).
     * 마이크 정지·파이프 닫기·스레드 종료·AudioRecord release까지 해서 마이크가 남지 않게 한다.
     */
    private fun stopAmplifiedSource() {
        val src = ampSource ?: return
        ampSource = null
        src.flag.set(false)
        try {
            src.record.stop()
        } catch (_: Exception) {
        }
        try {
            src.out.close() // AutoCloseOutputStream — writeEnd(ParcelFileDescriptor)까지 닫는다.
        } catch (_: Exception) {
        }
        closeQuietly(src.readEnd)
        val t = ampThread
        ampThread = null
        if (t != null && Thread.currentThread() !== t) {
            t.interrupt()
            try {
                t.join(300L)
            } catch (_: InterruptedException) {
            }
        }
        releaseQuietly(src.record)
        publishAmplifyStats()
    }

    private fun releaseQuietly(record: AudioRecord) {
        try {
            record.release()
        } catch (_: Exception) {
        }
    }

    private fun closeQuietly(pfd: ParcelFileDescriptor) {
        try {
            pfd.close()
        } catch (_: Exception) {
        }
    }

    private fun publishAmplifyStats() {
        PikraState.amplifyGain = ampSessionAvgGain
        PikraState.amplifyInputRms = ampSessionInputRms
        PikraState.amplifyOutputRms = ampSessionOutputRms
    }

    /**
     * 호출어 인식용 PCM을 직접 읽어(20ms 프레임) 소프트웨어로 증폭해 파이프로 흘려보낸다.
     * - 목표 RMS(AMP_TARGET_RMS)로 끌어올리는 가변 게인(1~8배). 아주 작은 소리일수록 더 키운다.
     * - 큰 소리는 소프트 리미터(tanh)로 눌러 클리핑을 막는다.
     * - 거의 무음(AMP_MIN_INPUT_RMS 미만)인 구간은 잡음만 커지지 않게 0으로 보낸다.
     */
    private fun amplifyCaptureLoop(src: AmplifiedSource) {
        val frame = ShortArray(AMP_FRAME_SAMPLES)
        val outBytes = ByteArray(AMP_FRAME_SAMPLES * 2)
        var gain = 1.0
        var totalGain = 0.0
        var totalInRms = 0.0
        var totalOutRms = 0.0
        var frames = 0L
        var lastPostedAt = 0L
        try {
            while (src.flag.get() && running) {
                val read = src.record.read(frame, 0, frame.size)
                if (read < 0) break
                if (read == 0) continue
                var sumIn = 0.0
                for (i in 0 until read) {
                    val v = frame[i].toDouble()
                    sumIn += v * v
                }
                val inRms = Math.sqrt(sumIn / read)
                val silent = inRms < AMP_MIN_INPUT_RMS
                val desired = if (silent) 1.0 else (AMP_TARGET_RMS / inRms).coerceIn(1.0, AMP_MAX_GAIN)
                gain += (desired - gain) *
                    (if (desired > gain) AMP_ATTACK_COEF else AMP_RELEASE_COEF)
                var sumOut = 0.0
                for (i in 0 until read) {
                    val y = if (silent) 0.0 else softLimit(frame[i].toDouble() * gain)
                    val v = y.toInt().coerceIn(-32768, 32767)
                    outBytes[i * 2] = (v and 0xFF).toByte()
                    outBytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                    sumOut += y * y
                }
                src.out.write(outBytes, 0, read * 2)
                val outRms = Math.sqrt(sumOut / read)
                totalGain += gain
                totalInRms += inRms
                totalOutRms += outRms
                frames++
                val now = System.currentTimeMillis()
                if (now - lastPostedAt >= RMS_UPDATE_INTERVAL_MS) {
                    lastPostedAt = now
                    ampSessionAvgGain = totalGain / frames
                    ampSessionInputRms = totalInRms / frames
                    ampSessionOutputRms = totalOutRms / frames
                    publishAmplifyStats()
                }
            }
        } catch (_: IOException) {
            // 인식기가 파이프 읽기 끝을 닫았을 때(세션 종료) 또는 정지 중에 정상적으로 날 수 있다.
        } catch (_: Exception) {
        } finally {
            val endedByItself = src.flag.get()
            src.flag.set(false)
            if (frames > 0) {
                ampSessionAvgGain = totalGain / frames
                ampSessionInputRms = totalInRms / frames
                ampSessionOutputRms = totalOutRms / frames
            }
            publishAmplifyStats()
            if (endedByItself) {
                // 파이프가 먼저 닫혔는데 콜백도 없으면 멈춘 세션으로 보고 잠시 뒤 다시 시작한다.
                val callbackAtEnd = lastSpeechCallbackAt
                mainHandler.postDelayed({
                    if (running && speechSessionActive && ampSource === src && lastSpeechCallbackAt <= callbackAtEnd) {
                        destroySpeechRecognizer()
                        scheduleResume(SPEECH_RESTART_DELAY_MS)
                    }
                }, 1_200L)
            }
        }
    }

    /** 0.78 풀스케일 아래는 그대로, 위는 tanh로 부드럽게 눌러 클리핑을 막는다. */
    private fun softLimit(v: Double): Double {
        val limit = AMP_SOFT_LIMIT
        val peak = 32767.0
        return when {
            v > limit -> limit + (peak - limit) * Math.tanh((v - limit) / (peak - limit))
            v < -limit -> -limit - (peak - limit) * Math.tanh((-v - limit) / (peak - limit))
            else -> v
        }
    }

    private fun startSpeechRecognition() {
        if (!running || powerSaveStandby || !useGoogleEngine) return
        if (interpPaused) return
        PikraState.applyPendingEngineStatus()
        if (!hasMicPermission()) {
            PikraState.setEngineStatus("마이크 권한 없음", force = true)
            return
        }
        // 마이크 인터락: 통화 중·호출 직후·통화 확인 창 동안에는 어떤 경로로도 인식기·증폭 파이프를 다시 시작하지 않는다.
        // (통화가 걸려도 양방향 소리가 먹히는 문제의 핵심 원인 — 9dd7bdd 실기 보고)
        val block = micBlockReason()
        if (block != null) {
            if (block == BLOCK_IN_CALL) {
                // 혹시 살아 있는 인식기·증폭 파이프가 있으면 즉시 내린다.
                destroySpeechRecognizer()
                PikraState.setEngineStatus(if (callConfirmed) STATUS_IN_CALL else STATUS_OPENING_CALL)
                PikraState.micInterlockText = if (callConfirmed) "통화 중 — 마이크 사용 안 함" else "통화 여는 중 — 마이크 잠금"
                unmuteRecognizerBeeps()
            } else {
                PikraState.setEngineStatus(
                    if (System.currentTimeMillis() < postCallCooldownUntil) STATUS_AFTER_CALL else STATUS_OPENING_CALL
                )
                PikraState.micInterlockText = if (System.currentTimeMillis() < postCallCooldownUntil)
                    "통화 종료 유예 — ${POST_CALL_COOLDOWN_MS / 1000}초 뒤 다시 듣기" else "통화 여는 중 — 마이크 잠금"
            }
            noteResumeSkip(block, System.currentTimeMillis())
            scheduleResume(1_000L)
            return
        }
        PikraState.micInterlockText = "마이크 사용 가능"
        if (inCallSinceLaunch) {
            // 통화가 끝났다 — 종료음·버튼 딸깍 소리로 곧 바로 다시 호출되지 않게 POST_CALL_COOLDOWN_MS(3초) 쉰 뒤 다시 듣는다.
            inCallSinceLaunch = false
            pausedUntil = System.currentTimeMillis() + POST_CALL_COOLDOWN_MS
            postCallCooldownUntil = pausedUntil
            PikraState.setEngineStatus(STATUS_AFTER_CALL)
            scheduleResume(POST_CALL_COOLDOWN_MS + 200L)
            return
        }
        if (speechSessionActive) {
            if (!speechErrorStatusShown) PikraState.setEngineStatus(STATUS_LISTENING)
            return
        }
        PikraState.engineName = ENGINE_NAME_GOOGLE
        PikraState.rmsIsDb = true
        PikraState.audioSourceName = SPEECH_RECOGNIZER_SOURCE
        val recognizer = ensureSpeechRecognizer()
        if (recognizer == null) {
            speechErrorStatusShown = true
            PikraState.setEngineStatus("음성인식기를 만들지 못했어요 — 다시 시도 중")
            scheduleResume(2_000L)
            return
        }
        speechSessionActive = true
        speechSessionStartedAt = System.currentTimeMillis()
        lastSpeechCallbackAt = speechSessionStartedAt
        speechUsedAmplified = false
        speechSessionHeardSpeech = false
        if (!speechErrorStatusShown) PikraState.setEngineStatus(STATUS_LISTENING)

        // '띠룽' 효과음 억제(설정 기본 꺼짐): 켰을 때만 듣는 동안 STREAM_SYSTEM·STREAM_NOTIFICATION 두 스트림만 음소거해 유지한다.
        // 재시작마다 켰다 껐다 하지 않고, stopListening()/onDestroy()/통화 시작 때 한 번만 원복한다.
        suppressSystemBeepForSession()

        // 화면이 꺼져 있으면(호출어 감도가 떨어지는 조건) 앱이 직접 마이크를 읽어 소프트웨어로 증폭한 PCM을
        // EXTRA_AUDIO_SOURCE 파이프로 구글 인식기에 넘긴다. 화면이 켜져 있거나 실패하면 기존 기본 마이크 경로.
        if (shouldUseAmplifiedSource()) {
            val amp = startAmplifiedSource()
            if (amp != null) {
                PikraState.audioSourceName = AMP_SOURCE_NAME
                try {
                    recognizer.startListening(buildSpeechIntent(amp.readEnd))
                    closeQuietly(amp.readEnd) // 인식 서비스가 사본을 받아 갔으니 우리 쪽 읽기 끝은 닫는다.
                    speechUsedAmplified = true
                    PikraState.amplifyMode = AMP_MODE_ACTIVE
                    mainHandler.removeCallbacks(speechWatchdog)
                    mainHandler.postDelayed(speechWatchdog, SPEECH_SESSION_TIMEOUT_MS)
                    return
                } catch (e: Exception) {
                    speechSessionActive = false
                    stopAmplifiedSource()
                    noteAmplifyFailure("시작 예외 ${e.javaClass.simpleName}")
                    PikraState.setEngineStatus("호출어 증폭 시작 실패 — 기본 경로로 다시 시도")
                    destroySpeechRecognizer()
                    scheduleResume(600L)
                    return
                }
            }
            noteAmplifyFailure("마이크 준비 실패")
            speechSessionActive = false
            PikraState.setEngineStatus("호출어 증폭 준비 실패 — 기본 경로로 다시 시도")
            destroySpeechRecognizer()
            scheduleResume(600L)
            return
        }
        PikraState.amplifyMode = amplifySkipReason()
        PikraState.audioSourceName = SPEECH_RECOGNIZER_SOURCE
        try {
            recognizer.startListening(buildSpeechIntent())
            mainHandler.removeCallbacks(speechWatchdog)
            mainHandler.postDelayed(speechWatchdog, SPEECH_SESSION_TIMEOUT_MS)
        } catch (e: Exception) {
            speechSessionActive = false
            speechErrorStatusShown = true
            PikraState.setEngineStatus("음성인식 시작 실패 — 다시 시도 중")
            destroySpeechRecognizer()
            scheduleResume(2_000L)
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (!running || !speechSessionActive) return
            lastSpeechCallbackAt = System.currentTimeMillis()
            speechErrorStatusShown = false
            consecutiveSpeechErrors = 0
            PikraState.setEngineStatus(STATUS_LISTENING)
        }

        override fun onBeginningOfSpeech() {
            if (!running || !speechSessionActive) return
            lastSpeechCallbackAt = System.currentTimeMillis()
            speechSessionHeardSpeech = true
            // 상태 문구는 바꾸지 않는다(말 듣는 중/인식 중 같은 표현이 깜빡이지 않게).
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (!running || !speechSessionActive) return
            val now = System.currentTimeMillis()
            lastSpeechCallbackAt = now
            if (now - lastSpeechRmsPostedAt >= RMS_UPDATE_INTERVAL_MS) {
                lastSpeechRmsPostedAt = now
                PikraState.lastRms = rmsdB.toDouble()
            }
        }

        override fun onBufferReceived(buffer: ByteArray?) {
        }

        override fun onEndOfSpeech() {
            if (!running || !speechSessionActive) return
            lastSpeechCallbackAt = System.currentTimeMillis()
        }

        override fun onError(error: Int) {
            if (!running || !speechSessionActive) return
            lastSpeechCallbackAt = System.currentTimeMillis()
            speechSessionActive = false
            mainHandler.removeCallbacks(speechWatchdog)
            stopAmplifiedSource()
            handleSpeechError(error)
        }

        override fun onResults(results: Bundle?) {
            if (!running || !speechSessionActive) return
            lastSpeechCallbackAt = System.currentTimeMillis()
            speechSessionActive = false
            mainHandler.removeCallbacks(speechWatchdog)
            stopAmplifiedSource()
            val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (!candidates.isNullOrEmpty()) {
                speechSessionHeardSpeech = true
                // 실제로 말을 들은 세션 — 정상 흐름이므로 오류 카운터를 초기화한다.
                consecutiveSpeechErrors = 0
                speechErrorStatusShown = false
                if (speechUsedAmplified) {
                    // 증폭 파이프 경로로 말을 받아 적었다 — 실패 카운터·안내를 초기화한다.
                    ampFailureCount = 0
                    PikraState.amplifyNote = ""
                }
            }
            handleSpeechCandidates(candidates, isFinal = true)
            if (System.currentTimeMillis() < pausedUntil) return // 호출 감지 → triggerPickleCall이 재시작을 예약하고 차임을 냄
            PikraState.setEngineStatus(STATUS_LISTENING)
            scheduleResume(SPEECH_RESTART_DELAY_MS)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (!running || !speechSessionActive) return
            lastSpeechCallbackAt = System.currentTimeMillis()
            val candidates = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (!candidates.isNullOrEmpty()) {
                speechErrorStatusShown = false
                consecutiveSpeechErrors = 0
                speechSessionHeardSpeech = true
                if (speechUsedAmplified) {
                    ampFailureCount = 0
                    PikraState.amplifyNote = ""
                }
            }
            handleSpeechCandidates(candidates, isFinal = false)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {
        }
    }

    /** 모든 후보 문자열을 기존 호출어 정규식과 비교한다. 하나라도 맞으면 호출. */
    private fun handleSpeechCandidates(candidates: List<String>?, isFinal: Boolean) {
        if (candidates.isNullOrEmpty()) return
        val cleaned = candidates.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return
        val now = System.currentTimeMillis()
        val best = cleaned.first()
        if (isFinal || best != PikraState.lastHeardText) {
            PikraState.lastHeardText = best
            PikraState.lastHeardAt = now
        }
        if (now < cooldownUntil) return
        val matched = cleaned.firstOrNull { WAKE_REGEX.containsMatchIn(it) }
        if (matched != null) {
            handleHeard(matched)
            return
        }
        // 호출어가 아니면 안경 음성 명령("사진 찍어"·"동영상 찍어"·"그만")인지 본다.
        // 통화 전 대기 상태(통화 중·호출 후 대기 중이 아닐 때)에서만 반응한다.
        if (now < pausedUntil || isInCall()) return
        if (now < voiceCommandCooldownUntil) return
        val voiceCmd = matchGlassesVoiceCommand(cleaned) ?: return
        handleGlassesVoiceCommand(voiceCmd.first, voiceCmd.second, now)
    }

    /**
     * 안경 음성 명령 매칭 — 후보 문자열을 공백 제거한 뒤 검사한다.
     *  · 사진: "사진 찍어/사진 찍어줘/사진 촬영"
     *  · 동영상 시작: "동영상 찍어/영상 찍어/녹화 시작/동영상 녹화/찍어(단독)"
     *  · 동영상 정지: "녹화 그만/영상 정지/동영상 멈춰" 등. "그만/정지" 단독은 음성으로 녹화를 시작한 뒤에만 정지로 받는다.
     */
    private fun matchGlassesVoiceCommand(candidates: List<String>): Pair<GlassesManager.GlassesCommand, String>? {
        for (raw in candidates) {
            val text = raw.trim()
            if (text.isEmpty()) continue
            val compact = text.replace(WHITESPACE_REGEX, "")
            if (PHOTO_VOICE_REGEX.containsMatchIn(compact)) {
                return GlassesManager.GlassesCommand.PHOTO to text
            }
            if (VIDEO_STOP_VOICE_REGEX.containsMatchIn(compact)) {
                return GlassesManager.GlassesCommand.VIDEO_STOP to text
            }
            if (VIDEO_START_VOICE_REGEX.containsMatchIn(compact)) {
                return GlassesManager.GlassesCommand.VIDEO_START to text
            }
            if (compact in STOP_ONLY_WORDS && GlassesManager.videoActive) {
                return GlassesManager.GlassesCommand.VIDEO_STOP to text
            }
            // "이거 뭐야?"·"방금 찍은 사진 삭제" — 짧은 전체 문장 일치만(오탐 방지).
            if (compact.length <= GEMINI_VOICE_CMD_MAX_LEN && GEMINI_EXPLAIN_CMD_REGEX.matches(compact)) {
                return GlassesManager.GlassesCommand.EXPLAIN to text
            }
            if (compact.length <= GEMINI_VOICE_CMD_MAX_LEN && GEMINI_DELETE_LAST_CMD_REGEX.matches(compact)) {
                return GlassesManager.GlassesCommand.DELETE_LAST to text
            }
        }
        return null
    }

    private fun handleGlassesVoiceCommand(kind: GlassesManager.GlassesCommand, heard: String, now: Long) {
        voiceCommandCooldownUntil = now + VOICE_COMMAND_COOLDOWN_MS
        // 새 명령은 전사 원문 대신 정해진 이름만 남긴다(원문이 로그에 남지 않게).
        val source = when (kind) {
            GlassesManager.GlassesCommand.EXPLAIN -> "음성 \"이거 뭐야\""
            GlassesManager.GlassesCommand.DELETE_LAST -> "음성 \"방금 찍은 사진 삭제\""
            else -> "음성 \"$heard\""
        }
        GlassesManager.runCommand(this, kind, source)
    }

    private fun handleSpeechError(error: Int) {
        // 증폭 파이프를 이 기기의 구글 인식기가 받아주지 못하면(말을 한 번도 못 듣고 AUDIO/CLIENT/BUSY 오류)
        // 서비스 전체를 멈추지 말고 기본 마이크 경로로 되돌린다.
        if (speechUsedAmplified && !speechSessionHeardSpeech &&
            (error == SpeechRecognizer.ERROR_AUDIO ||
                error == SpeechRecognizer.ERROR_CLIENT ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        ) {
            noteAmplifyFailure(speechErrorName(error))
            destroySpeechRecognizer()
            PikraState.setEngineStatus("호출어 증폭 경로 오류(${speechErrorName(error)}) — 기본 마이크 경로로 전환")
            scheduleResume(800L)
            return
        }
        when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                stopWithError("마이크 권한이 없어 인식할 수 없어요 (ERROR_INSUFFICIENT_PERMISSIONS)")
            }
            SpeechRecognizer.ERROR_CLIENT -> {
                stopWithError("음성인식 연결 오류 (ERROR_CLIENT) — 앱에서 '듣기 시작'을 다시 눌러 주세요")
            }
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                stopWithError("한국어 음성인식(ko-KR)을 쓸 수 없어요 (${speechErrorName(error)})")
            }
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                // 침묵이라 결과가 없었을 뿐이다 — 상태 문구는 "듣는 중" 그대로 두고 조용히 다시 시작한다.
                // 아주 짧은 빈 세션이 연달아 반복될 때만 재시작 간격을 조금씩 늘린다(백오프).
                val sessionMs = System.currentTimeMillis() - speechSessionStartedAt
                if (sessionMs >= SPEECH_HEALTHY_SESSION_MS) {
                    consecutiveSpeechErrors = 0
                } else {
                    consecutiveSpeechErrors = (consecutiveSpeechErrors + 1).coerceAtMost(MAX_SPEECH_BACKOFF_STEPS)
                }
                if (speechUsedAmplified && !speechSessionHeardSpeech &&
                    sessionMs < AMP_SHORT_SESSION_MS && consecutiveSpeechErrors >= 3
                ) {
                    // 증폭 파이프를 받아주지 않아 곧바로 빈 세션만 반복되는 경우 — 기본 마이크 경로로 되돌린다.
                    noteAmplifyFailure("빈 세션 반복")
                    destroySpeechRecognizer()
                    scheduleResume(800L)
                    return
                }
                scheduleResume(restartDelayWithBackoff())
            }
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                // 상태 문구는 그대로 둔다. 인식기만 새로 만들고 잠시 뒤 다시 시작.
                destroySpeechRecognizer()
                scheduleResume(SPEECH_BUSY_DELAY_MS)
            }
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> {
                consecutiveSpeechErrors = (consecutiveSpeechErrors + 1).coerceAtMost(MAX_SPEECH_BACKOFF_STEPS)
                if (consecutiveSpeechErrors >= 2) {
                    // 같은 오류가 되풀이될 때만 문구를 바꾼다(한 번은 조용히 다시 시도).
                    speechErrorStatusShown = true
                    PikraState.setEngineStatus("네트워크 오류 — 인터넷 연결 확인 중 (재시도)")
                }
                scheduleResume(SPEECH_NETWORK_RETRY_MS)
            }
            SpeechRecognizer.ERROR_AUDIO -> {
                consecutiveSpeechErrors = (consecutiveSpeechErrors + 1).coerceAtMost(MAX_SPEECH_BACKOFF_STEPS)
                if (consecutiveSpeechErrors >= 2) {
                    speechErrorStatusShown = true
                    PikraState.setEngineStatus("마이크 오류 — 다시 시도 중")
                }
                destroySpeechRecognizer()
                scheduleResume(1_500L)
            }
            else -> {
                consecutiveSpeechErrors = (consecutiveSpeechErrors + 1).coerceAtMost(MAX_SPEECH_BACKOFF_STEPS)
                if (consecutiveSpeechErrors >= 3) {
                    speechErrorStatusShown = true
                    PikraState.setEngineStatus("음성인식 오류 — 다시 시도 중")
                }
                scheduleResume(1_500L)
            }
        }
    }

    /** 짧은 빈 세션이 연달아 끝났을 때만 재시작 간격을 늘린다(0.3 → 0.6 → 1.2 → 2.0초). */
    private fun restartDelayWithBackoff(): Long {
        var delay = SPEECH_RESTART_DELAY_MS
        repeat(consecutiveSpeechErrors.coerceIn(0, MAX_SPEECH_BACKOFF_STEPS)) {
            delay *= 2
        }
        return delay.coerceAtMost(SPEECH_RESTART_MAX_DELAY_MS)
    }

    // ------------------------------------------------------------------
    // '띠룽' 효과음 억제 — 기본 꺼짐, 켰을 때만 STREAM_SYSTEM·STREAM_NOTIFICATION
    // ------------------------------------------------------------------

    /**
     * 설정('시스템 효과음 억제')이 켜져 있을 때만, 듣는 동안 STREAM_SYSTEM 과 STREAM_NOTIFICATION 두 스트림만 음소거해 유지한다.
     *  · 기본 설정(꺼짐)에서는 어떤 스트림도 adjustStreamVolume 하지 않는다.
     *  · STREAM_MUSIC(블루투스 안경·음악·내비)은 절대 건드리지 않는다.
     *  · 사용자가 직접 음소거해 둔 경우(isStreamMute=true)는 건드리지 않는다.
     *  · 스트림별로 따로 기억하고, 원복은 [unmuteRecognizerBeeps]가 stopListening()/onDestroy()/통화 시작 때 한 번만 한다.
     */
    private fun suppressSystemBeepForSession() {
        if (!PikraState.isMuteRecognizerBeepEnabled(this)) {
            // 설정을 껐으면, 우리가 음소거해 둔 게 있을 때만 바로 되돌린다(없으면 아무 것도 하지 않는다).
            unmuteRecognizerBeeps()
            return
        }
        mutedSystemByUs = suppressBeepStreamForSession(
            AudioManager.STREAM_SYSTEM,
            mutedSystemByUs,
            PikraState.isSystemMutedByUs(this)
        ) { PikraState.setSystemMutedByUs(this, it) }
        mutedNotificationByUs = suppressBeepStreamForSession(
            AudioManager.STREAM_NOTIFICATION,
            mutedNotificationByUs,
            PikraState.isNotificationMutedByUs(this)
        ) { PikraState.setNotificationMutedByUs(this, it) }
    }

    /**
     * 한 스트림을 필요할 때만 음소거하고, 이제 우리가 음소거한 상태인지 돌려준다.
     *  · 이미 우리가 음소거해 둔 상태면 그대로 유지(3초마다 켰다 껐다 하지 않는다).
     *  · 사용자가 직접 풀었으면 다시 음소거하지 않고 표시만 지운다.
     *  · 원래 음소거 상태(사용자 설정)면 건드리지 않는다.
     */
    private fun suppressBeepStreamForSession(
        stream: Int,
        mutedByUs: Boolean,
        persistedByUs: Boolean,
        savePersisted: (Boolean) -> Unit
    ): Boolean {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            @Suppress("DEPRECATION")
            val mutedNow = am.isStreamMute(stream)
            if (mutedByUs || persistedByUs) {
                if (mutedNow) return true
                // 우리가 음소거했는데 사용자가 직접 풀었다 — 다시 음소거하지 않고 표시만 지운다.
                savePersisted(false)
                return false
            }
            if (mutedNow) return false // 원래 음소거 상태(사용자 설정) → 건드리지 않는다
            am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
            @Suppress("DEPRECATION")
            if (am.isStreamMute(stream)) {
                savePersisted(true)
                return true
            }
            return false
        } catch (_: Exception) {
            return false
        }
    }

    /**
     * 우리가 음소거한 STREAM_SYSTEM·STREAM_NOTIFICATION 만 각각 원래대로 되돌린다. 원래 음소거였던 스트림은 그대로 둔다.
     * 프로세스가 원복 전에 죽어도 저장해 둔 표시([PikraState.isSystemMutedByUs]·[PikraState.isNotificationMutedByUs])로 다음 시작 때 되돌린다.
     * 우리가 음소거한 적이 없으면(표시가 없으면) 해당 스트림의 adjustStreamVolume 을 호출하지 않는다.
     */
    private fun unmuteRecognizerBeeps() {
        val systemPersisted = PikraState.isSystemMutedByUs(this)
        val notificationPersisted = PikraState.isNotificationMutedByUs(this)
        val systemByUs = mutedSystemByUs || systemPersisted
        val notificationByUs = mutedNotificationByUs || notificationPersisted
        mutedSystemByUs = false
        mutedNotificationByUs = false
        if (systemPersisted) PikraState.setSystemMutedByUs(this, false)
        if (notificationPersisted) PikraState.setNotificationMutedByUs(this, false)
        if (!systemByUs && !notificationByUs) return
        val am = try {
            getSystemService(Context.AUDIO_SERVICE) as AudioManager
        } catch (_: Exception) {
            return
        }
        if (systemByUs) try {
            am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)
        } catch (_: Exception) {
        }
        if (notificationByUs) try {
            am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
        } catch (_: Exception) {
        }
    }

    private fun speechErrorName(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "ERROR_AUDIO"
        SpeechRecognizer.ERROR_CLIENT -> "ERROR_CLIENT"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "ERROR_INSUFFICIENT_PERMISSIONS"
        SpeechRecognizer.ERROR_NETWORK -> "ERROR_NETWORK"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "ERROR_NETWORK_TIMEOUT"
        SpeechRecognizer.ERROR_NO_MATCH -> "ERROR_NO_MATCH"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "ERROR_RECOGNIZER_BUSY"
        SpeechRecognizer.ERROR_SERVER -> "ERROR_SERVER"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "ERROR_SPEECH_TIMEOUT"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "ERROR_TOO_MANY_REQUESTS"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "ERROR_SERVER_DISCONNECTED"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "ERROR_LANGUAGE_NOT_SUPPORTED"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "ERROR_LANGUAGE_UNAVAILABLE"
        else -> "code=$error"
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pikra:listen").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun prewarmWakeTone() {
        if (wakeTrack == null) {
            try {
                wakeTrack = createWakeTrack()
            } catch (_: Exception) {
                wakeTrack = null
            }
        }
        if (wakeTrack == null && toneGenerator == null) {
            try {
                toneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, WAKE_TONE_VOLUME)
            } catch (_: Exception) {
                toneGenerator = null
            }
        }
        // 통화 종료 차임은 이제 재생할 때마다 새 MODE_STREAM AudioTrack으로 1회 쓰고 해제한다(미리 만들지 않음).
    }

    /**
     * 호출어 시작 차임 PCM — C6(1046.5Hz) → E6(1318.5Hz) 상행 두 음, 430ms.
     */
    private fun buildWakeChime(): ShortArray = buildChime(
        notes = arrayOf(
            Triple(0, 240, 1046.5),
            Triple(120, 310, 1318.5)
        ),
        totalMs = CHIME_TOTAL_MS
    )

    /**
     * 통화 종료 차임 PCM — 세 음 "딩, 딩, 딩동": E6(1318.5Hz) 짧게 → E6 짧게 → C6(1046.5Hz) 길게, 700ms.
     * 2026-12-29 영빈님: "신호음 같은 거 딩. 딩, 딩동 이러면서. 전화가 꺼지는 소리." — 두 음 차임을 세 음으로.
     * 시작 차임과 같은 합성 방식·같은 피크·같은 페이드아웃이라 귀로 구분된다.
     */
    private fun buildEndChime(): ShortArray = buildChime(
        notes = arrayOf(
            Triple(0, 130, 1318.5),
            Triple(170, 130, 1318.5),
            Triple(340, 360, 1046.5)
        ),
        totalMs = END_CHIME_TOTAL_MS
    )

    /**
     * 부드럽고 귀여운 '띵' 차임 PCM(16bit mono, 44.1kHz)을 만든다.
     * [notes]는 (시작 ms, 길이 ms, 주파수 Hz) 목록 — 두 번째 음이 첫 음의 꼬리 위에 부드럽게 얹힌다.
     * 빠른 attack(약 7ms)과 지수 감쇠, 배음 2개를 약하게 섞고 끝 12ms 페이드아웃으로 딱 끊기는 소리를 막는다.
     * 피크는 풀스케일의 70% 정도로 낮춰 크거나 거슬리지 않게.
     */
    private fun buildChime(notes: Array<Triple<Int, Int, Double>>, totalMs: Int): ShortArray {
        val totalSamples = CHIME_SAMPLE_RATE * totalMs / 1000
        val mix = DoubleArray(totalSamples)
        for ((startMs, durMs, freq) in notes) {
            val start = CHIME_SAMPLE_RATE * startMs / 1000
            val len = minOf(CHIME_SAMPLE_RATE * durMs / 1000, totalSamples - start)
            val omega = 2.0 * Math.PI * freq
            for (i in 0 until len) {
                val t = i.toDouble() / CHIME_SAMPLE_RATE
                val attack = 1.0 - Math.exp(-t / CHIME_ATTACK_TAU_S)
                val decay = Math.exp(-t / CHIME_DECAY_TAU_S)
                val phase = omega * t
                val tone = Math.sin(phase) +
                    0.16 * Math.sin(2.0 * phase) +
                    0.05 * Math.sin(3.0 * phase)
                mix[start + i] += attack * decay * tone * CHIME_NOTE_GAIN
            }
        }
        // 끝부분 12ms 페이드아웃 — 딱 끊기는 소리(클릭) 방지
        val fade = CHIME_SAMPLE_RATE * 12 / 1000
        for (i in 0 until fade) {
            val idx = totalSamples - fade + i
            if (idx >= 0) mix[idx] *= 1.0 - i.toDouble() / fade
        }
        val peak = mix.maxOfOrNull { Math.abs(it) } ?: 1.0
        val scale = if (peak > 0.0) CHIME_PEAK * 32767.0 / peak else 0.0
        return ShortArray(totalSamples) { i ->
            (mix[i] * scale).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** 설정된 '피크라 소리 크기'(0~1)를 차임 PCM에 그대로 곱한다 — 시스템 최소 볼륨보다 더 작게도 가능. */
    private fun scaledChime(base: ShortArray, volume: Float): ShortArray {
        val v = volume.coerceIn(0f, 1f)
        if (v >= 0.999f) return base
        return ShortArray(base.size) { i ->
            (base[i] * v).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** 미리 만든 차임 PCM을 넣은 MODE_STATIC AudioTrack을 만든다(재생 시 write·로딩 지연 없음). */
    private fun createWakeTrack(): AudioTrack? {
        val base = CHIME_PCM ?: buildWakeChime().also { CHIME_PCM = it }
        val vol = PikraState.getPikraSoundVolume(this)
        wakeTrackVolume = vol
        return createChimeTrack(scaledChime(base, vol))
    }

    private fun createChimeTrack(pcm: ShortArray): AudioTrack? {
        val attrs = AudioAttributes.Builder()
            // USAGE_MEDIA + CONTENT_TYPE_SONIFICATION = STREAM_MUSIC 계열이라 블루투스 안경 스피커로도 나가고 미디어 볼륨을 탄다.
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(CHIME_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(pcm.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            try {
                track.release()
            } catch (_: Exception) {
            }
            return null
        }
        track.write(pcm, 0, pcm.size)
        return track
    }

    private fun playWakeTone() {
        if (!PikraState.isWakeToneEnabled(this)) return
        // 1순위: 합성 차임(C6→E6). 미리 만들어 둔 트랙이라 호출 즉시 소리가 난다.
        try {
            val vol = PikraState.getPikraSoundVolume(this)
            if (wakeTrack != null && wakeTrackVolume != vol) {
                // '피크라 소리 크기'가 바뀌었으면 새 게인으로 다시 만든다.
                try {
                    wakeTrack?.release()
                } catch (_: Exception) {
                }
                wakeTrack = null
            }
            val track = wakeTrack ?: createWakeTrack()?.also { wakeTrack = it }
            if (track != null) {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
                track.reloadStaticData()
                track.play()
                return
            }
        } catch (_: Exception) {
            try {
                wakeTrack?.release()
            } catch (_: Exception) {
            }
            wakeTrack = null
        }
        // 2순위(fallback): 기존 ToneGenerator '띵'
        try {
            prewarmWakeTone()
            val gen = toneGenerator ?: ToneGenerator(AudioManager.STREAM_MUSIC, WAKE_TONE_VOLUME).also {
                toneGenerator = it
            }
            gen.startTone(ToneGenerator.TONE_PROP_ACK, WAKE_TONE_MS)
        } catch (_: Exception) {
        }
    }

    /**
     * 통화 종료 차임("딩, 딩, 딩동" E6→E6→C6 세 음)을 울린다.
     *  · **당상 켜짐 — ON/OFF 스위치 없음** (2026-12-26 영빈님: "종료효과음은 필수야 on off 필요없어").
     *  · 시작 차임과 같은 STREAM_MUSIC(USAGE_MEDIA + CONTENT_TYPE_SONIFICATION)이라 블루투스 안경 스피커로도 나간다.
     *  · 직전 종료음 재생 시각에서 [END_TONE_DEDUPE_MS] 안이거나 이미 재생 중이면 건너뛴다(중복 호출 기드).
     *  · 재생은 작업 스래드에서 한다(메인 스래드 무정지).
     */
    @Synchronized
    private fun playEndTone(source: String) {
        val now = System.currentTimeMillis()
        if (now - lastEndToneAt in 0 until END_TONE_DEDUPE_MS) return
        if (endToneBusy) return
        lastEndToneAt = now
        endToneStop = false
        endToneBusy = true
        val vol = PikraState.getPikraSoundVolume(this)
        Thread({
            try {
                playEndToneOnce(source, now, vol)
            } catch (e: Exception) {
                PikraState.lastEndToneDiag = "${PikraDiag.formatTime(now)} — 종료음 예외 ${e.javaClass.simpleName}"
            } finally {
                endToneBusy = false
                // 종료 차임이 끝난 뒤 일정 시간(기본 10초) 뒤 절전 대기로 들어간다 — 통화 중·여는 중·쿨다운이면 미룬다.
                mainHandler.post { if (running) schedulePowerSaveStandby() }
            }
        }, "pikra-endtone").start()
    }

    /**
     * 2026-12-26 
     * `MODE_STATIC` 재사용 트랙을 버리고, 매 재생마다 **새 `AudioTrack`을 `MODE_STREAM`으로 만들어 1회 쓰고 끝나면 stop()+release()** 한다.
     *  · 상시 로그(15:10:06 종료음 → 15:10:10 안경 모드 03)에서 통화가 끝나며 안경 오디오 모드가 01→03으로 넘어가는 동앙
     *    미리 만들어 둔 MODE_STATIC 트랙을 `play()`/`reloadStaticData()` 하던 방식이 6번 반복 재생의 1순위 용의자였다.
     *  · 통화 오디오 모드가 아직 NORMAL이 아니면 최대 [END_TONE_MODE_WAIT_MS]까지 짧게 기다렸다가(모드 전환 중 꼬임 방지),
     *    그래도 안 바뀌면 그대로 재생한다 — 소리가 아예 안 들리거나 지나지게 늦어지지 않게.
     *  · 재생 순간의 AudioManager.mode·SCO·출력 장치(routedDevice)·write() 반환값·재생 길이·STREAM_MUSIC 볼륨과
     *    안경이 마지막으로 알려 준 0x73 0x12의 모드·음악 볼륨(GlassesManager)을
     *    [PikraState.lastEndToneDiag]와 [GlassesManager] 로그([통화·종료음])에 남긴다.
     *  · 2026-12-29: 차임이 `출력=블루투스(A2DP)(W630_3224)`로 나갔는데도 안경에서 아무 소리가 안 들려,
     *    통화 직후 안경이 통화 모드(0x73 0x12 모드=02)에 머물었는지 보려고 안경 모드·음악 볼륨을 같이 찍는다.
     */
    private fun playEndToneOnce(source: String, requestedAt: Long, vol: Float) {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val modeAtStart = am?.mode ?: -1
        var waitedMs = 0L
        var modeBeforePlay = modeAtStart
        if (am != null && modeAtStart != AudioManager.MODE_NORMAL) {
            val deadline = System.currentTimeMillis() + END_TONE_MODE_WAIT_MS
            while (System.currentTimeMillis() < deadline && !endToneStop) {
                modeBeforePlay = am.mode
                if (modeBeforePlay == AudioManager.MODE_NORMAL) break
                try {
                    Thread.sleep(25L)
                } catch (_: InterruptedException) {
                    break
                }
                waitedMs = System.currentTimeMillis() - requestedAt
            }
            modeBeforePlay = am.mode
        }
        val scoBeforePlay = try {
            am?.isBluetoothScoOn == true
        } catch (_: Exception) {
            false
        }
        // 2026-12-29: 차임이 A2DP(안경)로 나갔는데도 안경에서 안 들리는 원인 확인용 —
        // 재생 순간에 안경이 마지막으로 알려 준 0x73 0x12의 모드·음악 볼륨을 같이 남긴다(통화 모드 02에 머물렀는지).
        val glassesModeText = GlassesManager.volumeModeShortText(System.currentTimeMillis())

        val base = END_CHIME_PCM ?: buildEndChime().also { END_CHIME_PCM = it }
        val pcm = scaledChime(base, vol)
        val durationMs = base.size * 1000L / CHIME_SAMPLE_RATE
        val modeText = audioModeLabel(modeAtStart) +
            (if (waitedMs > 0 || modeBeforePlay != modeAtStart) "→${audioModeLabel(modeBeforePlay)}(대기 ${waitedMs}ms)" else "")

        // 1순위: 매번 새 MODE_STREAM AudioTrack으로 1회 쓰고 해제.
        var track: AudioTrack? = null
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(CHIME_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val minBuf = AudioTrack.getMinBufferSize(
                CHIME_SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferBytes = maxOf(pcm.size * 2 * 2, if (minBuf > 0) minBuf * 2 else 0)
            track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            val initState = track.state
            if (initState == AudioTrack.STATE_INITIALIZED) {
                val playOk = try {
                    track.play()
                    true
                } catch (_: Exception) {
                    false
                }
                // MODE_STREAM write()는 버퍼에 다 찼을 때까지 진행하며, 반환값은 쓴 샘플 수다.
                val written = try {
                    track.write(pcm, 0, pcm.size)
                } catch (_: Exception) {
                    -1
                }
                val routed = try {
                    track.routedDevice
                } catch (_: Exception) {
                    null
                }
                val outs = if (routed != null) {
                    PikraState.audioDeviceTypeLabel(routed.type) +
                        "(" + (routed.productName?.toString()?.trim().orEmpty().ifBlank { "-" }) + ")"
                } else "미확인"
                val playState = try {
                    track.playState
                } catch (_: Exception) {
                    -1
                }
                // 버퍼에 들어간 차임이 다 나갈 때까지만 기다린다(애니메이션·완주 확인).
                val endAt = System.currentTimeMillis() + durationMs + 90L
                while (System.currentTimeMillis() < endAt && !endToneStop && running) {
                    try {
                        Thread.sleep(20L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                try {
                    track.stop()
                } catch (_: Exception) {
                }
                try {
                    track.release()
                } catch (_: Exception) {
                }
                track = null
                val diag = "${PikraDiag.formatTime(requestedAt)} — 종료음 재생($source) · mode=$modeText" +
                    " · SCO=${if (scoBeforePlay) "켜짐" else "꺼짐"} · 출력=$outs · 볼륨=${(vol * 100).toInt()}%" +
                    " · 길이=${durationMs}ms · write=$written/${pcm.size}샘플 · play=$playOk state=$playState" +
                    " · STREAM_MUSIC=${streamMusicVolumeText(am)}" +
                    " · 안경(0x73 0x12)=$glassesModeText"
                PikraState.lastEndToneDiag = diag
                GlassesManager.appendLog("${PikraDiag.formatTime(requestedAt).substringAfter(' ')} [통화·종료음] $source · mode=$modeText · SCO=${if (scoBeforePlay) "켜짐" else "꺼짐"} · 출력=$outs · write=$written/${pcm.size} · vol=${(vol * 100).toInt()}% · 안경(0x73 0x12)=$glassesModeText")
                PikraState.lastEndToneNote = "${PikraDiag.formatTime(requestedAt)} — 종료음 재생 — $source"
                return
            }
            PikraState.lastEndToneDiag = "${PikraDiag.formatTime(requestedAt)} — AudioTrack state=$initState(미초기화) · mode=$modeText · 안경(0x73 0x12)=$glassesModeText → 백업 음으로 전환"
        } catch (e: Exception) {
            PikraState.lastEndToneDiag = "${PikraDiag.formatTime(requestedAt)} — AudioTrack 실패 ${e.javaClass.simpleName} · mode=$modeText · 안경(0x73 0x12)=$glassesModeText → 백업 음으로 전환"
        } finally {
            try {
                track?.stop()
            } catch (_: Exception) {
            }
            try {
                track?.release()
            } catch (_: Exception) {
            }
        }
        // 2순위(fallback): ToneGenerator '띵' (STREAM_MUSIC)
        try {
            val gen = endToneGenerator ?: ToneGenerator(AudioManager.STREAM_MUSIC, WAKE_TONE_VOLUME).also {
                endToneGenerator = it
            }
            gen.startTone(ToneGenerator.TONE_PROP_NACK, END_TONE_MS)
            GlassesManager.appendLog("${PikraDiag.formatTime(requestedAt).substringAfter(' ')} [통화·종료음] $source · 백업 ToneGenerator(${END_TONE_MS}ms) · mode=$modeText · 안경(0x73 0x12)=$glassesModeText")
        } catch (_: Exception) {
        }
        PikraState.lastEndToneNote = "${PikraDiag.formatTime(requestedAt)} — 종료음 재생 — $source"
    }

    private fun audioModeLabel(mode: Int): String = when (mode) {
        AudioManager.MODE_NORMAL -> "NORMAL(0)"
        AudioManager.MODE_RINGTONE -> "RINGTONE(1)"
        AudioManager.MODE_IN_CALL -> "IN_CALL(2)"
        AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION(3)"
        else -> "mode=$mode"
    }

    private fun streamMusicVolumeText(am: AudioManager?): String {
        if (am == null) return "-"
        return try {
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            @Suppress("DEPRECATION")
            val muted = am.isStreamMute(AudioManager.STREAM_MUSIC)
            "$cur/$max" + (if (muted) "(음소거)" else "")
        } catch (_: Exception) {
            "-"
        }
    }

    /**
     * 통화 래치가 풀릴 때(통화가 끝났다고 감지될 때) 종료음을 울린다.
     *  · 안경 버튼으로 끊어 이미 종료음이 울린 직후([END_TONE_BUTTON_COVER_MS] 안)라면 두 번 울리지 않도록 건너뛴다.
     *    (버튼 클릭 성공 → 오디오 모드 이탈 → 3틱(약 2~3초) 뒤 통화 종료 감지 순서라 시간만으로는 겹침이 막히지 않는다.)
     */
    private fun playEndToneOnCallEnd(now: Long) {
        val buttonEndAt = PikraState.lastEndCallSuccessAtMs
        if (buttonEndAt > 0L && now - buttonEndAt in 0..END_TONE_BUTTON_COVER_MS) return
        playEndTone("통화 종료 감지")
    }

    private fun initVoskAndListen() {
        if (voskModel != null) {
            startCapture(screenOffVosk = shouldUseScreenOffVosk())
            return
        }
        PikraState.setEngineStatus("모델 압축 푸는 중…")
        StorageService.unpack(
            this,
            "model-ko",
            "model-dir",
            { unpackedModel ->
                voskModel = unpackedModel
                if (running) {
                    PikraState.setEngineStatus("모델 준비됨 — 마이크 준비 중…")
                    startCapture(screenOffVosk = shouldUseScreenOffVosk())
                }
            },
            { exception ->
                val reason = exception?.message?.takeIf { it.isNotBlank() }
                    ?: exception?.javaClass?.simpleName ?: "알 수 없는 오류"
                PikraState.setEngineStatus("모델 로드 실패: $reason", force = true)
                PikraState.recordUnavailable(this, "음성 모델 로드 실패: $reason")
                PikraNotify.postAlert(this, "음성 모델을 불러오지 못했어요: $reason")
            }
        )
    }

    /**
     * 통화 중인지 판단한다 (2026-12-26 재작성).
     *
     * 실기 로그(21:16:58·21:17:23)에서 확인한 사실:
     *  · '피클 통화'(pickle://call)는 AudioManager.mode 를 바꾸지 않는다(통화 중에도 mode=NORMAL · SCO=꺼짐).
     *    대신 피클 앱이 마이크(AudioRecord)를 잡는다 — 상태바 마이크 표시가 그 증거다.
     *  · 예전 코드는 '통화 시작' 클릭 뒤 [IN_CALL_SETUP_GRACE_MS] 유예만으로 래치를 걸고, 래치 안에서는
     *    "모드가 NORMAL이면 3틱 뒤 종료"로 판단해 통화가 막 시작된 3~4초 만에 거짓 종료음을 울렸다(21:16:12 · 21:16:58).
     *    거짓 종료 뒤에는 반대로 통화 중인데 마이크를 다시 열어 피클 통화 소리가 먹히게 했다.
     *
     * 새 규칙 — 신호를 두 등급으로 나눈다.
     *  · 하드(마이크 절대 안 엶): MODE_IN_CALL / MODE_RINGTONE, TelecomManager.isInCall
     *  · 통화 신호(확정): 다른 앱이 마이크를 잡고 있음(우리 세션·구글 인식기·통역 제외)이 [OTHER_MIC_CONFIRM_MS] 이상 이어짐
     *  · 시작 대기(확정 아님): '통화 시작' 자동 클릭 뒤 [IN_CALL_SETUP_GRACE_MS] 유예 — 마이크만 막고 종료음·후처리 유예는 주지 않는다
     *
     * 모든 신호가 사라진 채 [CALL_END_CONFIRM_MS](3초) 이어지면 래치를 풀고, **확정된 통화였을 때만** 종료음을 띄 1번 울린다.
     * (시작 유예만으로 래치가 생겼다가 풀린 경우는 조용히 푼다 — 거짓 종료음 금지.)
     * 판정 근거는 매번 [PikraState.callStateDiag] 한 줄로 남겨 다음 로그에서 1초 만에 원인을 알 수 있게 한다.
     */
    private fun isInCall(): Boolean {
        return try {
            isInCallInner()
        } catch (_: Exception) {
            false
        }
    }

    private fun isInCallInner(): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mode = am.mode
        val now = System.currentTimeMillis()
        val callishMode = mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
        val commMode = mode == AudioManager.MODE_IN_COMMUNICATION
        val telecom = telecomInCall()
        val grace = withinClickGrace()
        val otherMic = otherAppIsCapturingMic(am)
        val otherMicSrc = otherAppMicSourceText(am)
        val hard = callishMode || telecom

        var result: Boolean
        if (callLatched) {
            // 다른 앱 마이크 캡처가 이어지면 실제 통화(VoIP)로 확정한다(잠깐 스치는 캡처는 무시).
            if (otherMic) {
                if (otherMicSince == 0L) otherMicSince = now
                if (!callConfirmed && now - otherMicSince >= OTHER_MIC_CONFIRM_MS) {
                    callConfirmed = true
                    inCallSinceLaunch = true
                }
            } else {
                otherMicSince = 0L
            }
            if (hard || otherMic || grace) {
                callQuietSince = 0L
                result = true
            } else {
                // 통화 신호가 모두 사라졌다 — [CALL_END_CONFIRM_MS] 이어지면 통화 종료.
                if (callQuietSince == 0L) callQuietSince = now
                if (now - callQuietSince >= CALL_END_CONFIRM_MS) {
                    val wasConfirmed = callConfirmed
                    val heldMs = now - callLatchedAt
                    callLatched = false
                    callConfirmed = false
                    callQuietSince = 0L
                    otherMicSince = 0L
                    PikraState.inCall = false
                    if (wasConfirmed) {
                        PikraState.micInterlockText = "통화 종료 감지 — 마이크 다시 사용"
                        PikraState.lastCallEndNote = "${PikraDiag.formatTime(now)} · 통화 종료 감지(확정) — " +
                            "mode=${audioModeLabel(mode)} · held=${heldMs / 1000}초 · inCallSinceLaunch=${yn(inCallSinceLaunch)} · " +
                            "pausedUntil=${remainingText(pausedUntil, now)} · pending=${yn(PikraState.isPendingActive(now))}"
                        playEndToneOnCallEnd(now)
                        // 통화 중에는 미뤄 둔 매일 자동 가져오기가 있으면 이제 실행한다.
                        PikraAutoSync.maybeRun(this, "통화 종료")
                    } else {
                        // 시작 유예(클릭 직후)만으로 걸렸던 래치 — 실제 통화가 아니었으므로 종료음을 울리지 않는다.
                        PikraState.micInterlockText = "통화 연결 없음 — 마이크 다시 사용(종료음 없음)"
                        PikraState.lastCallEndNote = "${PikraDiag.formatTime(now)} · 통화 시작 신호 없음 — 래치 해제(종료음 없음) — " +
                            "mode=${audioModeLabel(mode)} · held=${heldMs / 1000}초 · inCallSinceLaunch=${yn(inCallSinceLaunch)}"
                    }
                    // 래치가 풀렸으니 재개를 바로 깨운다(재시도 체인이 끊겼어도 이어지게).
                    mainHandler.post { if (running && !interpPaused) resumeCapture() }
                    result = false
                } else {
                    result = true
                }
            }
        } else {
            val detectedReal = hard || otherMic
            val detected = detectedReal || grace
            if (detected) {
                callLatched = true
                callLatchedAt = now
                callQuietSince = 0L
                callConfirmed = hard
                otherMicSince = if (otherMic) now else 0L
                if (callConfirmed) inCallSinceLaunch = true
                PikraState.inCall = true
                // 통화 중에는 '띠룽' 억제로 음소거해 둔 STREAM_SYSTEM·STREAM_NOTIFICATION 을 원복한다.
                unmuteRecognizerBeeps()
            } else {
                PikraState.inCall = false
            }
            result = detected
        }
        PikraState.callStateDiag =
            buildCallStateDiag(mode, callishMode, commMode, telecom, grace, otherMic, otherMicSrc, now)
        return result
    }

    /** 통화 판정 근거 한 줄(진단 로그용) — 각 조건의 실제 true/false 값. */
    private fun buildCallStateDiag(
        mode: Int, callishMode: Boolean, commMode: Boolean, telecom: Boolean,
        grace: Boolean, otherMic: Boolean, otherMicSrc: String, now: Long
    ): String {
        val graceRemain = if (grace) {
            val clickAt = PikraState.lastClickAt(this)
            val left = (IN_CALL_SETUP_GRACE_MS - (now - clickAt)).coerceAtLeast(0L)
            String.format(Locale.US, "예(%.1f초 남음)", left / 1000.0)
        } else "아니오"
        val quiet = if (callLatched && callQuietSince > 0L) {
            String.format(Locale.US, "%.1f/%.1f초", (now - callQuietSince) / 1000.0, CALL_END_CONFIRM_MS / 1000.0)
        } else "0.0/${CALL_END_CONFIRM_MS / 1000}초"
        return "mode=${audioModeLabel(mode)} · 통화모드=${yn(callishMode)} · IN_COMM=${yn(commMode)} · Telecom=${yn(telecom)} · " +
            "다른앱마이크=${if (otherMic) "예($otherMicSrc)" else "아니오"} · 클릭유예=$graceRemain · " +
            "래치=${yn(callLatched)} · 확정=${yn(callConfirmed)} · 종료후보=$quiet · " +
            "paused=${remainingText(pausedUntil, now)} · 통화후유예=${remainingText(postCallCooldownUntil, now)} · " +
            "pending=${yn(PikraState.isPendingActive(now))} · inCallSinceLaunch=${yn(inCallSinceLaunch)}"
    }

    /** 통화 래치·판정 상태를 모두 비운다(듣기 중지·서비스 종료 때). */
    private fun resetCallLatch() {
        callLatched = false
        callLatchedAt = 0L
        callConfirmed = false
        callQuietSince = 0L
        otherMicSince = 0L
        noMicSince = 0L
        audioModeWaitSince = 0L
        PikraState.inCall = false
    }

    private fun telecomInCall(): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val tm = getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            tm?.isInCall == true
        } else {
            false
        }
    } catch (_: Exception) {
        false
    }

    /** '통화 시작' 버튼을 누른 직후의 짧은 유예 시간인지. */
    private fun withinClickGrace(): Boolean {
        val clickAt = PikraState.lastClickAt(this)
        val now = System.currentTimeMillis()
        if (clickAt <= 0L || now - clickAt >= IN_CALL_SETUP_GRACE_MS) return false
        // 안경 버튼으로 통화 끊기를 요청한 뒤에는 시작 클릭 유예를 무시해 통화 종료를 바로 감지한다.
        // (짧은 통화를 버튼으로 끊었을 때 20초 유예가 남아 통화 중으로 계속 잡히는 것을 막는다.)
        if (PikraState.endCallRequestedAtMs > clickAt) return false
        return true
    }

    /** 최근에 우리가 연 AudioRecord 세션 id(최대 4개) — 방금 닫힌 레코드가 '다른 앱'으로 잘못 잡히지 않게 잠시 기억한다. */
    private val recentOwnSessions = ArrayDeque<Int>()

    @Synchronized
    private fun rememberOwnSession(sessionId: Int) {
        if (sessionId <= 0) return
        recentOwnSessions.remove(sessionId)
        recentOwnSessions.addLast(sessionId)
        while (recentOwnSessions.size > 4) recentOwnSessions.removeFirst()
    }

    /** 우리 앱이 잡고 있는 AudioRecord 들의 세션 id(다른 앱 마이크 캡처에서 제외할 것). */
    @Synchronized
    private fun ownAudioSessionIds(): Set<Int> {
        val own = HashSet<Int>()
        try {
            ampSource?.record?.audioSessionId?.let { if (it > 0) own.add(it) }
        } catch (_: Exception) {
        }
        try {
            audioRecord?.audioSessionId?.let { if (it > 0) own.add(it) }
        } catch (_: Exception) {
        }
        own.addAll(recentOwnSessions)
        return own
    }

    /**
     * 다른 앱이 지금 마이크를 잡고 있는지(우리 증폭 파이프·AudioRecord 세션 제외).
     *  · 우리 구글 SpeechRecognizer(다른 프로세스의 인식기)나 통역이 마이크를 쓰는 중이면 '다른 앱'으로 세지 않는다.
     *  · 2026-12-26 실기: 피클 통화는 mode=NORMAL인 채 피클 앱이 마이크를 잡는다 — 이 신호가 통화 감지의 핵심이다.
     */
    private fun otherAppIsCapturingMic(am: AudioManager): Boolean {
        return try {
            if (speechSessionActive || speechRecognizer != null) return false
            if (interpPaused || PikraInterpreter.running) return false
            val ownSessions = ownAudioSessionIds()
            am.activeRecordingConfigurations.any { cfg ->
                if (cfg.isClientSilenced) false
                else if (ownSessions.contains(cfg.clientAudioSessionId)) false
                else true
            }
        } catch (_: Exception) {
            false
        }
    }

    /** 다른 앱 마이크 캡처의 오디오 소스 라벨(진단용). 예: "VOICE_COMMUNICATION 1개" / "-". */
    private fun otherAppMicSourceText(am: AudioManager): String {
        return try {
            if (speechSessionActive || speechRecognizer != null) return "-"
            if (interpPaused || PikraInterpreter.running) return "-"
            val ownSessions = ownAudioSessionIds()
            val sources = am.activeRecordingConfigurations
                .filter { !it.isClientSilenced && !ownSessions.contains(it.clientAudioSessionId) }
                .map { audioSourceName(it.clientAudioSource) }
            if (sources.isEmpty()) "-"
            else sources.groupingBy { it }.eachCount().entries.joinToString(", ") { "${it.key} ${it.value}개" }
        } catch (_: Exception) {
            "-"
        }
    }

    /** MediaRecorder.AudioSource → 진단용 이름. */
    private fun audioSourceName(source: Int): String = when (source) {
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.VOICE_CALL -> "VOICE_CALL"
        MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
        MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
        else -> "source=$source"
    }

    /**
     * Vosk 오프라인 캡처를 시작한다.
     *  · [screenOffVosk] = false: 구글 엔진이 없는 기기의 대체 경로(기본 게인).
     *  · [screenOffVosk] = true: 화면 꺼짐·잠금 시 앱이 직접 읽어 가변 게인으로 증폭한 PCM을 문법 제한 Vosk로 호출어만 판정.
     */
    private fun startCapture(screenOffVosk: Boolean = false) {
        if (!running) return
        if (powerSaveStandby) return
        if (interpPaused) return
        if (shouldUseGeminiWake()) {
            // 그 사이 Gemini로 듣게 됐으면 Vosk 캡처 대신 Gemini 경로로
            mainHandler.post { if (running) resumeCapture() }
            return
        }
        if (screenOffVosk && !shouldUseScreenOffVosk()) {
            // 예약된 재시도 중에 화면이 다시 켜졌거나 설정이 꺼졌으면 기존 경로로 돌아간다.
            scheduleResume(0L)
            return
        }
        if (useGoogleEngine && !screenOffVosk) return
        val model = voskModel ?: return
        if (!hasMicPermission()) {
            PikraState.setEngineStatus("마이크 권한 없음", force = true)
            return
        }
        if (isInCall()) {
            PikraState.setEngineStatus(if (callConfirmed) STATUS_IN_CALL else STATUS_OPENING_CALL)
            PikraState.micInterlockText = if (callConfirmed) "통화 중 — 마이크 사용 안 함" else "통화 여는 중 — 마이크 잠금"
            mainHandler.postDelayed({ if (running) startCapture(screenOffVosk) }, 1_000L)
            return
        }
        if (inCallSinceLaunch) {
            // 통화가 끝났다 — 종료음·버튼 딸깍 소리로 곧 바로 다시 호출되지 않게 POST_CALL_COOLDOWN_MS(3초) 쉰 뒤 다시 듣는다.
            inCallSinceLaunch = false
            pausedUntil = System.currentTimeMillis() + POST_CALL_COOLDOWN_MS
            postCallCooldownUntil = pausedUntil
            PikraState.setEngineStatus(STATUS_AFTER_CALL)
            mainHandler.postDelayed({ if (running) startCapture(screenOffVosk) }, POST_CALL_COOLDOWN_MS + 200L)
            return
        }
        val now = System.currentTimeMillis()
        if (now < pausedUntil || PikraState.isPendingActive()) {
            val postCall = now < postCallCooldownUntil
            PikraState.setEngineStatus(if (postCall) STATUS_AFTER_CALL else STATUS_OPENING_CALL)
            PikraState.micInterlockText = if (postCall) "통화 종료 유예 — ${POST_CALL_COOLDOWN_MS / 1000}초 뒤 다시 듣기" else "통화 여는 중 — 마이크 잠금"
            mainHandler.postDelayed({ if (running) startCapture(screenOffVosk) }, 1_000L)
            return
        }
        if (!audioModeAllowsMic()) {
            // 통화 오디오 모드(HFP/SCO)가 아직 NORMAL로 안 돌아왔다 — 전환 중에 마이크를 열지 않고 잠시 뒤 다시 본다.
            PikraState.setEngineStatus("통화 오디오 정리 중…")
            PikraState.micInterlockText = "통화 오디오 모드 정리 대기 — 잠시 뒤 다시 듣기"
            mainHandler.postDelayed({ if (running) startCapture(screenOffVosk) }, 1_000L)
            return
        }
        if (captureFlag?.get() == true && captureThread?.isAlive == true) {
            // 이미 듣고 있으면 중복으로 새 스레드를 만들지 않는다(모드가 다르면 바꿔 시작한다).
            if (screenOffVoskRunning == screenOffVosk) {
                PikraState.setEngineStatus(if (screenOffVosk) STATUS_LISTENING_VOSK_OFF else STATUS_LISTENING_VOSK)
                return
            }
            stopCapture()
        } else {
            stopCapture()
        }
        if (screenOffVosk) PikraState.setEngineStatus("오프라인 호출어 마이크 준비 중…")
        val record = createAudioRecord()
        if (record == null) {
            PikraState.setEngineStatus("마이크 시작 실패 — 다시 시도 중")
            mainHandler.postDelayed({ if (running) startCapture(screenOffVosk) }, 2_000L)
            return
        }
        PikraState.audioSourceName = if (screenOffVosk) VOSK_AMP_SOURCE_NAME else audioSourceLabel(record.audioSource)
        val recognition = try {
            if (screenOffVosk) {
                try {
                    Recognizer(model, SAMPLE_RATE.toFloat(), VOSK_WAKE_GRAMMAR).also {
                        it.setWords(true)
                        PikraState.amplifyNote = ""
                        PikraState.voskGrammarState =
                            "문법 적용 성공(호출어 구 ${VOSK_WAKE_PHRASES.size}개 + 음성 명령 구 ${VOSK_CMD_PHRASES.size}개 + 흡수 단어 ${VOSK_WAKE_DISTRACTORS.size}개 + [unk]/<UNK>)"
                    }
                } catch (e: Exception) {
                    // 모델이 문법 제한을 받지 않으면 자유 인식으로 내려간다
                    // (대신 확정 결과 + 신뢰도 VOSK_WAKE_MIN_CONF 이상인 허용 호출어만 열어 보수적으로 확인).
                    PikraState.amplifyNote = "Vosk 문법 제한을 못 씀 — 자유 인식 + 보수적 호출어 확인"
                    PikraState.voskGrammarState =
                        "문법 실패 → 자유 인식 폴백(${e.message ?: e.javaClass.simpleName})"
                    Recognizer(model, SAMPLE_RATE.toFloat()).also { it.setWords(true) }
                }
            } else {
                Recognizer(model, SAMPLE_RATE.toFloat())
            }
        } catch (e: Exception) {
            try {
                record.release()
            } catch (_: Exception) {
            }
            PikraState.setEngineStatus("마이크 시작 실패 — 다시 시도 중")
            mainHandler.postDelayed({ if (running) startCapture(screenOffVosk) }, 2_000L)
            return
        }
        val preferredNote = applyPreferredMicIfConfigured(record)
        try {
            record.startRecording()
        } catch (e: Exception) {
            try {
                record.release()
            } catch (_: Exception) {
            }
            try {
                recognition.close()
            } catch (_: Exception) {
            }
            PikraState.setEngineStatus("마이크 시작 실패 — 다시 시도 중")
            mainHandler.postDelayed({ if (running) startCapture(screenOffVosk) }, 2_000L)
            return
        }
        noteMicStarted(record, if (screenOffVosk) "Vosk 오프라인 호출어" else "Vosk 기본 캡처", preferredNote)
        val flag = AtomicBoolean(true)
        audioRecord = record
        captureFlag = flag
        screenOffVoskRunning = screenOffVosk
        PikraState.screenOffVoskActive = screenOffVosk
        if (screenOffVosk) {
            PikraState.engineName = if (PikraState.getWakeEngineMode(this) == PikraState.WAKE_ENGINE_AUTO || PikraState.isAlwaysOfflineWakeEnabled(this)) ENGINE_NAME_VOSK_ALWAYS else ENGINE_NAME_VOSK_SCREEN_OFF
            PikraState.wakeEngineLabel = voskFallbackLabel()
            PikraState.rmsIsDb = false
            PikraState.amplifyMode = AMP_MODE_VOSK_ACTIVE
            PikraState.screenOffVoskInputRms = 0.0
            PikraState.screenOffVoskGain = 0.0
            PikraState.voskUnkCount = 0
            PikraState.voskLastCandidate = ""
            PikraState.voskLastCandidateAt = 0L
            PikraState.voskLastIgnored = ""
            PikraState.voskLastIgnoredAt = 0L
        }
        captureThread = Thread(
            { captureLoop(recognition, record, flag, screenOffVosk) },
            "pikra-mic"
        ).apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
        PikraState.setEngineStatus(if (screenOffVosk) STATUS_LISTENING_VOSK_OFF else STATUS_LISTENING_VOSK)
    }

    private fun audioSourceLabel(source: Int): String = when (source) {
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
        else -> "source=$source"
    }

    // ------------------------------------------------------------------
    // 호출어 마이크 선택·라우팅 진단 (2026-12-26)
    //   · 기본은 '자동' — setPreferredDevice를 부르지 않고 안드로이드가 고르게 둔다.
    //     (폰이 5m 떨어져 있어도 안경 마이크로 호출어를 들을 수 있어야 함 — 영빈님 지시)
    //   · 설정에서 '폰 내장 고정'을 고른 경우에만 TYPE_BUILTIN_MIC(가능하면 address=bottom)을
    //     선호 장치로 지정한다(통화 뒤 안경 블루투스와 부딪히는 '위응 위응' 소리 대응).
    //   · 실제로 어느 장치로 들어갔는지(record.routedDevice)와 AudioManager 상태를 진단에 남긴다.
    // ------------------------------------------------------------------

    /** 폰 내장 마이크 장치 — address가 'bottom'인 것을 우선하고, 없으면 첫 TYPE_BUILTIN_MIC. */
    private fun findBuiltinMicDevice(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val builtins = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            builtins.firstOrNull {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && it.address.equals("bottom", ignoreCase = true)
            } ?: builtins.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    /** AudioDeviceInfo를 진단용 한 줄로 — 종류(productName, address). */
    private fun inputDeviceLabel(device: AudioDeviceInfo?): String {
        if (device == null) return "미확인"
        val type = PikraState.audioDeviceTypeLabel(device.type)
        val name = try {
            device.productName?.toString()?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
        val addr = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) device.address.orEmpty().trim() else ""
        } catch (_: Exception) {
            ""
        }
        val extras = listOf(name, addr)
            .filter { it.isNotBlank() && !it.equals(type, ignoreCase = true) }
            .distinct()
            .joinToString(", ")
        return if (extras.isEmpty()) type else "$type ($extras)"
    }

    private fun audioManagerModeLabel(mode: Int): String = when (mode) {
        AudioManager.MODE_NORMAL -> "NORMAL"
        AudioManager.MODE_RINGTONE -> "RINGTONE"
        AudioManager.MODE_IN_CALL -> "IN_CALL"
        AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
        else -> "mode=$mode"
    }

    /**
     * 지금 오디오 모드에서 마이크를 열어도 되는지.
     *  · NORMAL: 허용.
     *  · IN_CALL / RINGTONE: 통화 모드 — 절대 허용하지 않는다(하드 통화 신호라 isInCall에서 이미 막힌다).
     *  · IN_COMMUNICATION: 통화가 막 끝나 HFP→A2DP 전환 중일 수 있어 잠깐 기다리되,
     *    최대 [AUDIO_MODE_WAIT_MAX_MS]까지만 기다린다. 그 뒤에도 남아 있으면 실제 통화 신호
     *    (Telecom·MODE_IN_CALL·다른 앱 마이크)가 없는 것이므로 듣기를 시작한다.
     *    (예전에는 이 상태에서 영원히 '통화 오디오 정리 중…'에 멈출 수 있었다 — 2026-12-26)
     */
    private fun audioModeAllowsMic(): Boolean {
        val mode = try {
            (getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode
        } catch (_: Exception) {
            return true
        }
        if (mode == AudioManager.MODE_NORMAL) {
            audioModeWaitSince = 0L
            return true
        }
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) return false
        // MODE_IN_COMMUNICATION 또는 그 밖의 모드 — 잠깐(최대 3초) 기다려 본다.
        val now = System.currentTimeMillis()
        if (audioModeWaitSince == 0L) audioModeWaitSince = now
        return now - audioModeWaitSince >= AUDIO_MODE_WAIT_MAX_MS
    }

    /** 새 AudioRecord에 '폰 내장 고정' 설정을 적용한다(자동이면 아무것도 하지 않는다). 결과 문구를 돌려준다. */
    private fun applyPreferredMicIfConfigured(record: AudioRecord): String {
        if (!PikraState.isBuiltinMicForced(this)) return "자동 (설정 안 함)"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return "미지원(API<23)"
        val mic = findBuiltinMicDevice() ?: return "내장 마이크 없음 — 자동으로 둠"
        return try {
            val ok = record.setPreferredDevice(mic)
            val label = inputDeviceLabel(mic)
            if (ok) "성공($label)" else "거부됨($label) — 자동으로 둠"
        } catch (e: Exception) {
            "오류(${e.javaClass.simpleName})"
        }
    }

    /** 마이크(AudioRecord)를 실제로 시작한 직후: 실제 라우팅 장치·AudioManager 상태·최근 1분 시작 횟수를 진단에 남긴다. */
    private fun noteMicStarted(record: AudioRecord, engine: String, preferredNote: String) {
        val now = System.currentTimeMillis()
        // 방금 연 우리 AudioRecord 세션을 기억해 둔다(닫히는 순간 바로 '다른 앱'으로 잘못 잡히지 않게).
        try {
            rememberOwnSession(record.audioSessionId)
        } catch (_: Exception) {
        }
        val routed = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) record.routedDevice else null
        } catch (_: Exception) {
            null
        }
        val routedText = inputDeviceLabel(routed)
        PikraState.micRoutedDeviceText = routedText
        PikraState.micPreferredNote = preferredNote
        PikraState.lastMicStartAt = now
        PikraState.lastMicEngineLabel = engine
        micStartTimestamps.addLast(now)
        while (micStartTimestamps.isNotEmpty() && now - micStartTimestamps.first() > 60_000L) {
            micStartTimestamps.removeFirst()
        }
        PikraState.micStartsLastMinute = micStartTimestamps.size
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val modeText = if (am != null) audioManagerModeLabel(am.mode) else "?"
        val scoText = if (am != null && am.isBluetoothScoOn) "켜짐" else "꺼짐"
        PikraState.lastMicNote = SimpleDateFormat("M월 d일 HH:mm:ss", Locale.KOREA).format(Date(now)) +
            " · 마이크 시작($engine) → 입력 장치: $routedText · 선호=$preferredNote · 모드=$modeText · SCO=$scoText" +
            " · 최근 1분 시작 ${micStartTimestamps.size}회"
    }

    private fun noteMicStopped(reason: String) {
        PikraState.lastMicStopAt = System.currentTimeMillis()
        PikraState.lastMicStopReason = reason
    }

    private fun createAudioRecord(): AudioRecord? {
        if (!hasMicPermission()) return null
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val bufBytes = maxOf(minBuf * 2, SAMPLES * 2 * 4)
        val sources = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (source in sources) {
            try {
                val record = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
                if (record.state == AudioRecord.STATE_INITIALIZED) return record
                try {
                    record.release()
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun captureLoop(
        recognition: Recognizer,
        record: AudioRecord,
        flag: AtomicBoolean,
        screenOffVosk: Boolean
    ) {
        val samples = ShortArray(SAMPLES)
        val bytes = ByteArray(SAMPLES * 2)
        var lastRmsPostedAt = 0L
        var lastCallCheckAt = 0L
        // 오프라인 Vosk 증폭 경로용 상태: 가변 게인, 최근 말소리 시각, [unk]/<UNK> 받은 횟수
        var gain = 1.0
        var lastSpeechLikeAt = 0L
        var unkCount = 0
        try {
            while (flag.get() && running) {
                val read = record.read(samples, 0, samples.size)
                if (read <= 0) {
                    if (read < 0) {
                        PikraState.setEngineStatus("마이크 읽기 오류 — 다시 시도 중")
                        break
                    }
                    continue
                }
                val nowMs = System.currentTimeMillis()
                // 약 1초마다 통화 진입 여부를 확인해 마이크를 통화 앱에 내려준다.
                if (nowMs - lastCallCheckAt >= 1_000L) {
                    lastCallCheckAt = nowMs
                    if (isInCall()) {
                        PikraState.setEngineStatus(if (callConfirmed) STATUS_IN_CALL else STATUS_OPENING_CALL)
                        PikraState.micInterlockText = if (callConfirmed) "통화 중 — 마이크 사용 안 함" else "통화 여는 중 — 마이크 잠금"
                        break
                    }
                }
                var sumInSq = 0.0
                for (i in 0 until read) {
                    val v = samples[i].toDouble()
                    sumInSq += v * v
                }
                val inRms = Math.sqrt(sumInSq / read)
                var outRms = inRms
                if (screenOffVosk) {
                    // 조용한 입력일수록 더 키우는 가변 게인(최대 VOSK_AMP_MAX_GAIN=30배) + 소프트 리미터로 클리핑 방지.
                    // 2026-12-25 실기 로그: 화면 꺼짐 작은 목소리의 입력 RMS가 18~44였는데, 게이트 25가 25 미만 구간을
                    // 전부 0으로 잘라 말이 토막나고("셋 둘 둘"·"셋 셋" 오인식) 증폭 10배로는 출력이 180~440에 그쳤다.
                    // → 묵음 게이트를 VOSK_AMP_MIN_INPUT_RMS(4)로 낮춰 거의 무음만 0으로 보내고, 최대 게인을 30배로 올린다.
                    val silent = inRms < PikraState.wakeVoskAmpMinRms(this@PikraService)
                    val desired = if (silent) 1.0 else (AMP_TARGET_RMS / inRms).coerceIn(1.0, VOSK_AMP_MAX_GAIN)
                    gain += (desired - gain) *
                        (if (desired > gain) AMP_ATTACK_COEF else AMP_RELEASE_COEF)
                    var sumOutSq = 0.0
                    for (i in 0 until read) {
                        val y = if (silent) 0.0 else softLimit(samples[i].toDouble() * gain)
                        val v = y.toInt().coerceIn(-32768, 32767)
                        bytes[i * 2] = (v and 0xFF).toByte()
                        bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                        sumOutSq += y * y
                    }
                    outRms = Math.sqrt(sumOutSq / read)
                    if (inRms >= PikraState.wakeVoskSpeechRms(this@PikraService)) lastSpeechLikeAt = nowMs
                } else {
                    var sumSquares = 0.0
                    for (i in 0 until read) {
                        val v = (samples[i] * MIC_GAIN).toInt().coerceIn(-32768, 32767)
                        samples[i] = v.toShort()
                        sumSquares += (v * v).toDouble()
                    }
                    val rms = Math.sqrt(sumSquares / read)
                    outRms = rms
                    val silent = rms < PikraState.wakeMicGateRms(this@PikraService)
                    for (i in 0 until read) {
                        val v = if (silent) 0 else samples[i].toInt()
                        bytes[i * 2] = (v and 0xFF).toByte()
                        bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                    }
                }
                if (nowMs - lastRmsPostedAt >= RMS_UPDATE_INTERVAL_MS) {
                    lastRmsPostedAt = nowMs
                    PikraState.lastRms = if (screenOffVosk) inRms else outRms
                    if (screenOffVosk) {
                        PikraState.screenOffVoskInputRms = inRms
                        PikraState.screenOffVoskGain = gain
                        PikraState.amplifyGain = gain
                        PikraState.amplifyInputRms = inRms
                        PikraState.amplifyOutputRms = outRms
                    }
                }
                val finished = recognition.acceptWaveForm(bytes, read * 2)
                val json = if (finished) recognition.result else recognition.partialResult
                val text = heardText(json, finished)
                if (screenOffVosk) {
                    // 오프라인 Vosk는 호출어와 안경 음성 명령(사진·동영상)만 판정한다. 2026-12-24 실기 오탐('피크리'로 주변 소음이 무한 강제 디코딩)
                    // 재발을 막기 위해 아래 조건을 모두 만족하는 최종 확정 결과만 인정한다:
                    //  · 최종 확정 결과(finished)만 인정 — 부분 결과(partial)로는 절대 열지 않는다.
                    //  · [unk]/<UNK> 토큰이 섞이면 호출어도 명령도 아니다.
                    //  · 공백 제거 문구가 허용 호출어(피크라·피클아·피클라·비켜라) 1~2회 반복일 때만(VOSK_WAKE_REGEX),
                    //    또는 공백을 뺀 전체 문장이 허용 음성 명령 구와 정확히 일치할 때만(VOSK_*_CMD_REGEX — 부분 일치 금지).
                    //    '피크리'·'피클'·'비크리' 같은 사전 단어나 흡수 단어는 절대 handleHeard로 보내지 않는다.
                    //    명령은 handleHeard → matchGlassesVoiceCommand가 기존 쿨다운·대기·통화 중 가드를 거쳐 처리한다.
                    //  · 단어 평균 신뢰도(conf)가 VOSK_WAKE_MIN_CONF(0.60) 이상이어야 하고, conf 정보가 없으면 열지 않는다.
                    //  · 최근(VOSK_WAKE_SPEECH_WINDOW_MS)에 말소리 크기(VOSK_WAKE_MIN_SPEECH_RMS=15) 이상의 입력이 있었어야 한다.
                    if (text.isNotEmpty()) {
                        PikraState.lastHeardText = text
                        PikraState.lastHeardAt = nowMs
                        if (!finished && !isVoskUnknownText(text) &&
                            VOSK_WAKE_REGEX.matches(text.replace(WHITESPACE_REGEX, ""))
                        ) {
                            // 부분 결과가 호출어처럼 보여도 발동하지 않는다(오탐 예방). 진단에만 남긴다.
                            PikraState.voskLastIgnored =
                                "\"$text\" — 부분 결과(최종 확정 아님) → 미발동"
                            PikraState.voskLastIgnoredAt = nowMs
                        }
                        if (isVoskUnknownText(text)) {
                            unkCount++
                            PikraState.voskUnkCount = unkCount
                            if (finished) {
                                PikraState.voskLastIgnored = "\"$text\" — [unk]/<UNK> 포함"
                                PikraState.voskLastIgnoredAt = nowMs
                            }
                        } else {
                            PikraState.voskLastCandidate = text
                            PikraState.voskLastCandidateAt = nowMs
                            if (finished) {
                                val compact = text.replace(WHITESPACE_REGEX, "")
                                val isWake = VOSK_WAKE_REGEX.matches(compact)
                                val isVoiceCmd = !isWake && isVoskVoiceCommand(compact)
                                if (!isWake && !isVoiceCmd) {
                                    // 흡수용 일상 단어·기타 — 호출어도 명령도 아니다. handleHeard로 보내지 않는다.
                                    PikraState.voskLastIgnored = "\"$text\" — 호출어 아님"
                                    PikraState.voskLastIgnoredAt = nowMs
                                } else {
                                    val conf = voskResultConfidence(json)
                                    val speechRecent = nowMs - lastSpeechLikeAt <= VOSK_WAKE_SPEECH_WINDOW_MS
                                    val kindLabel = if (isWake) "호출어" else "음성 명령"
                                    when {
                                        conf < 0.0 -> {
                                            PikraState.voskLastIgnored =
                                                "\"$text\" — $kindLabel 후보, 신뢰도(conf) 없음(모델이 conf를 안 보냄) → 미발동"
                                            PikraState.voskLastIgnoredAt = nowMs
                                        }
                                        conf < VOSK_WAKE_MIN_CONF -> {
                                            PikraState.voskLastIgnored = String.format(
                                                Locale.US,
                                                "\"%s\" — $kindLabel 후보, conf %.2f < %.2f → 미발동",
                                                text, conf, VOSK_WAKE_MIN_CONF
                                            )
                                            PikraState.voskLastIgnoredAt = nowMs
                                        }
                                        !speechRecent -> {
                                            PikraState.voskLastIgnored =
                                                "\"$text\" — $kindLabel 후보, 최근 말소리 크기 부족(입력 RMS < ${PikraState.wakeVoskSpeechRms(this@PikraService).toInt()}) → 미발동"
                                            PikraState.voskLastIgnoredAt = nowMs
                                        }
                                        else -> {
                                            mainHandler.post {
                                                if (flag.get() && running) handleHeard(text)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (text.isNotEmpty()) {
                    PikraState.lastHeardText = text
                    PikraState.lastHeardAt = nowMs
                    mainHandler.post {
                        if (flag.get() && running) handleHeard(text)
                    }
                }
            }
        } catch (e: Exception) {
            PikraState.setEngineStatus("마이크 읽기 오류 — 다시 시도 중")
        } finally {
            val unexpected = flag.get()
            flag.set(false)
            try {
                recognition.close()
            } catch (_: Exception) {
            }
            try {
                record.stop()
            } catch (_: Exception) {
            }
            try {
                record.release()
            } catch (_: Exception) {
            }
            if (audioRecord === record) {
                audioRecord = null
                captureFlag = null
            }
            if (screenOffVosk && screenOffVoskRunning) {
                screenOffVoskRunning = false
                PikraState.screenOffVoskActive = false
            }
            noteMicStopped(if (unexpected && running) "통화 감지·읽기 오류 — 자동 재시작 예정" else "정지")
            if (unexpected && running) {
                mainHandler.postDelayed({
                    if (running) {
                        if (screenOffVosk) {
                            if (shouldUseScreenOffVosk()) startCapture(screenOffVosk = true) else resumeCapture()
                        } else {
                            startCapture()
                        }
                    }
                }, 1_000L)
            }
        }
    }

    /** Vosk 최종 결과 JSON의 단어 신뢰도 평균(0~1). 단어 정보가 없으면 -1. */
    private fun voskResultConfidence(jsonStr: String?): Double {
        if (jsonStr.isNullOrBlank()) return -1.0
        return try {
            val arr = JSONObject(jsonStr).optJSONArray("result") ?: return -1.0
            if (arr.length() == 0) return -1.0
            var sum = 0.0
            var n = 0
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.has("conf")) {
                    sum += o.optDouble("conf", 0.0)
                    n++
                }
            }
            if (n == 0) -1.0 else sum / n
        } catch (_: Exception) {
            -1.0
        }
    }

    /** Vosk 결과에 [unk]/<UNK> 같은 미확인 토큰이 들어 있는지. 하나라도 있으면 호출어로 보지 않는다. */
    private fun isVoskUnknownText(text: String): Boolean {
        val tokens = text.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return true
        return tokens.any { tok ->
            val t = tok.trim('.', ',', '!', '?')
            t.equals("[unk]", ignoreCase = true) || t.equals("<unk>", ignoreCase = true) ||
                t.contains("unk", ignoreCase = true)
        }
    }

    private fun stopCapture() {
        val hadMic = audioRecord != null || ampSource != null
        mainHandler.removeCallbacks(resumeRunnable)
        stopAmplifiedSource()
        stopGeminiClient()
        // 구글 SpeechRecognizer 세션 정지 — cancel()뒤 늦게 오는 onError는 speechSessionActive 가드로 무시된다.
        mainHandler.removeCallbacks(speechWatchdog)
        speechSessionActive = false
        val recognizer = speechRecognizer
        if (recognizer != null) {
            try {
                recognizer.cancel()
            } catch (_: Exception) {
            }
        }
        val flag = captureFlag
        flag?.set(false)
        captureFlag = null
        val record = audioRecord
        audioRecord = null
        if (record != null) {
            try {
                record.stop()
            } catch (_: Exception) {
            }
        }
        val thread = captureThread
        captureThread = null
        if (thread != null) {
            thread.interrupt()
            if (Thread.currentThread() !== thread) {
                try {
                    // 인식기 닫기·레코드 해제(finally)가 끝나는 것을 잠깐 기다린다(최대 300ms).
                    thread.join(300L)
                } catch (_: InterruptedException) {
                }
            }
        }
        screenOffVoskRunning = false
        geminiRunning = false
        geminiReady = false
        PikraState.screenOffVoskActive = false
        PikraState.geminiConnected = false
        PikraState.lastRms = 0.0
        if (hadMic) noteMicStopped("정지 요청")
    }

    private fun heardText(jsonStr: String?, isFinal: Boolean): String {
        if (jsonStr.isNullOrBlank()) return ""
        return try {
            val obj = JSONObject(jsonStr)
            obj.optString(if (isFinal) "text" else "partial", "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    // ------------------------------------------------------------------
    // Gemini Transcribe Live 1 (gemini-transcribe-live-1) 호출어 경로
    //   · 16kHz mono PCM 100ms(1,600샘플=3,200바이트) 청크를 WebSocket으로 보낸다.
    //   · 로컬 RMS 게이트: 완전 무음 구간은 보내지 않는다. 말이 시작되면 직전 0.5초 프리롤부터,
    //     발화가 끝나면 1.0초 테일 무음을 더 보낸 뒤 audioStreamEnd로 스트림을 닫는다.
    //   · 게이트가 60초 넘게 닫혀 있으면 서버 무활동(120초) 종료를 막기 위해 100ms 무음만 보낸다.
    //   · 호출어는 final(확정)에서 즉시, interim(실시간)은 같은 문구가 연속 2회 확인될 때만 발동한다.
    //   · 안경 음성 명령(사진·동영상·녹화)은 final의 짧은 앵커드 명령에서만 매칭한다(오발동 방지 최우선).
    // ------------------------------------------------------------------

    /** Gemini Live 호출어 경로를 시작한다(이미 돌고 있으면 아무 것도 하지 않는다). */
    private fun startGeminiWakePath() {
        if (!running) return
        if (powerSaveStandby) return
        if (interpPaused) return
        if (geminiRunning && geminiClient != null && captureFlag?.get() == true) return
        if (!hasMicPermission()) {
            PikraState.setEngineStatus("마이크 권한 없음", force = true)
            return
        }
        if (isInCall()) {
            PikraState.setEngineStatus(if (callConfirmed) STATUS_IN_CALL else STATUS_OPENING_CALL)
            PikraState.micInterlockText = if (callConfirmed) "통화 중 — 마이크 사용 안 함" else "통화 여는 중 — 마이크 잠금"
            scheduleResume(1_000L)
            return
        }
        if (inCallSinceLaunch) {
            inCallSinceLaunch = false
            pausedUntil = System.currentTimeMillis() + POST_CALL_COOLDOWN_MS
            postCallCooldownUntil = pausedUntil
            PikraState.setEngineStatus(STATUS_AFTER_CALL)
            scheduleResume(POST_CALL_COOLDOWN_MS + 200L)
            return
        }
        val now = System.currentTimeMillis()
        if (now < pausedUntil || PikraState.isPendingActive()) {
            val postCall = now < postCallCooldownUntil
            PikraState.setEngineStatus(if (postCall) STATUS_AFTER_CALL else STATUS_OPENING_CALL)
            PikraState.micInterlockText = if (postCall) "통화 종료 유예 — ${POST_CALL_COOLDOWN_MS / 1000}초 뒤 다시 듣기" else "통화 여는 중 — 마이크 잠금"
            scheduleResume(1_000L)
            return
        }
        if (!audioModeAllowsMic()) {
            // 통화 오디오 모드(HFP/SCO)가 아직 NORMAL로 안 돌아왔다 — 전환 중에 마이크를 열지 않고 잠시 뒤 다시 본다.
            PikraState.setEngineStatus("통화 오디오 정리 중…")
            PikraState.micInterlockText = "통화 오디오 모드 정리 대기 — 잠시 뒤 다시 듣기"
            scheduleResume(1_000L)
            return
        }
        val key = PikraState.getGeminiApiKey(this)
        if (key.isEmpty()) {
            geminiFallbackReason = "API 키 없음"
            resumeCapture()
            return
        }
        ensureVoskModelLoaded()
        stopCapture()
        val record = createAudioRecord()
        if (record == null) {
            PikraState.setEngineStatus("마이크 시작 실패 — 다시 시도 중")
            scheduleResume(2_000L)
            return
        }
        val preferredNote = applyPreferredMicIfConfigured(record)
        try {
            record.startRecording()
        } catch (e: Exception) {
            try {
                record.release()
            } catch (_: Exception) {
            }
            PikraState.setEngineStatus("마이크 시작 실패 — 다시 시도 중")
            scheduleResume(2_000L)
            return
        }
        noteMicStarted(record, "Gemini Live 호출어", preferredNote)
        geminiFallbackReason = ""
        geminiReady = false
        geminiInterimWakeKey = null
        geminiInterimWakeCount = 0
        geminiInterimWakeAt = 0L
        PikraState.geminiConnected = false
        PikraState.audioSourceName = GEMINI_SOURCE_NAME
        PikraState.engineName = ENGINE_NAME_GEMINI
        PikraState.rmsIsDb = false
        PikraState.amplifyMode = "Gemini Live 호출어 사용 중"
        PikraState.wakeEngineLabel = "Gemini Live 1 (연결 중…)"
        val flag = AtomicBoolean(true)
        audioRecord = record
        captureFlag = flag
        screenOffVoskRunning = false
        PikraState.screenOffVoskActive = false
        geminiRunning = true
        val client = GeminiLiveWakeClient(key, geminiListener)
        geminiClient = client
        client.start()
        captureThread = Thread(
            { geminiCaptureLoop(client, record, flag) },
            "pikra-gemini-mic"
        ).apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
        PikraState.setEngineStatus(STATUS_LISTENING_GEMINI_CONNECTING)
    }

    private fun stopGeminiClient() {
        val client = geminiClient
        geminiClient = null
        try {
            client?.stop()
        } catch (_: Exception) {
        }
    }

    /** Gemini Live 클라이언트 콜백(메인 스레드). 연결 상태·진단 문구를 갱신하고 인식 결과를 처리한다. */
    private val geminiListener = object : GeminiLiveWakeClient.Listener {
        private fun recordStatus(text: String) {
            PikraState.geminiLastStatus = SimpleDateFormat("M월 d일 HH:mm:ss", Locale.KOREA).format(Date()) +
                " · " + GeminiLiveWakeClient.maskKey(text)
        }

        override fun onConnecting(reconnectCount: Int) {
            if (!running) return
            geminiReconnectCount = reconnectCount
            geminiReady = false
            PikraState.geminiConnected = false
            PikraState.wakeEngineLabel =
                if (reconnectCount > 0) "Gemini Live 1 (재연결 중…)" else "Gemini Live 1 (연결 중…)"
            PikraState.setEngineStatus(STATUS_LISTENING_GEMINI_CONNECTING)
        }

        override fun onReady(resumed: Boolean, reconnectCount: Int) {
            if (!running) return
            geminiReady = true
            geminiReconnectCount = reconnectCount
            PikraState.geminiConnected = true
            PikraState.wakeEngineLabel = "Gemini Live 1 (연결됨)"
            PikraState.setEngineStatus(STATUS_LISTENING_GEMINI)
            recordStatus("setupComplete" + (if (resumed) " (세션 재개)" else "") + " · 재연결 ${reconnectCount}회")
        }

        override fun onGoAway(timeLeft: String?) {
            if (!running) return
            recordStatus("goAway" + (if (!timeLeft.isNullOrBlank()) " (남은 시간 $timeLeft)" else ""))
        }

        override fun onInterim(text: String) {
            if (!running) return
            handleGeminiTranscript(text, isFinal = false)
        }

        override fun onFinal(text: String) {
            if (!running) return
            handleGeminiTranscript(text, isFinal = true)
        }

        override fun onFailure(reason: String, retryInMs: Long?, reconnectCount: Int) {
            if (!running) return
            geminiReady = false
            geminiReconnectCount = reconnectCount
            PikraState.geminiConnected = false
            recordStatus(
                "오류: ${GeminiLiveWakeClient.maskKey(reason)} (#$reconnectCount/${GeminiLiveWakeClient.MAX_CONSECUTIVE_FAILURES}" +
                    (if (retryInMs != null) ", ${retryInMs / 1000}초 뒤 재시도)" else ")")
            )
        }

        override fun onGivingUp(reason: String, reconnectCount: Int) {
            if (!running) return
            recordStatus("연결 실패 ${reconnectCount}회 — Vosk 폴백 (${GeminiLiveWakeClient.maskKey(reason)})")
            fallbackToVoskFromGemini(reason)
        }

        override fun onNote(note: String) {
            if (!running) return
            recordStatus(note)
        }
    }

    /** 연속 실패·429로 Gemini를 포기하고 오프라인 Vosk로 내려간다. 60초 뒤 다시 Gemini를 시도한다. */
    private fun fallbackToVoskFromGemini(reason: String) {
        if (!running) return
        geminiFallbackReason = "오류: ${GeminiLiveWakeClient.maskKey(reason).take(60)}"
        geminiFallbackUntil = System.currentTimeMillis() + GEMINI_FALLBACK_RETRY_MS
        stopCapture()
        PikraState.engineName = ENGINE_NAME_VOSK_ALWAYS
        PikraState.wakeEngineLabel = voskFallbackLabel()
        PikraState.setEngineStatus("Gemini 연결 실패 — 오프라인 호출어로 전환")
        mainHandler.removeCallbacks(geminiRetryRunnable)
        mainHandler.postDelayed(geminiRetryRunnable, GEMINI_FALLBACK_RETRY_MS)
        mainHandler.postDelayed({ if (running) resumeCapture() }, 300L)
    }

    /**
     * Gemini Live 오디오 캡처 루프 — 20ms 프레임을 모아 100ms 덩어리로 보낸다.
     * 게이트·프리롤·테일·audioStreamEnd·60초 무음 킵얼라이브는 위 주석의 전략을 따른다.
     */
    private fun geminiCaptureLoop(
        client: GeminiLiveWakeClient,
        record: AudioRecord,
        flag: AtomicBoolean
    ) {
        val frame = ShortArray(GEMINI_FRAME_SAMPLES)
        val frameBytes = ByteArray(GEMINI_FRAME_SAMPLES * 2)
        val chunkBytes = ByteArray(GEMINI_CHUNK_FRAMES * GEMINI_FRAME_SAMPLES * 2)
        val preroll = Array(GEMINI_PREROLL_CHUNKS) { ByteArray(chunkBytes.size) }
        var prerollHead = 0
        var prerollCount = 0
        var chunkFill = 0
        var chunkSamples = 0
        var sumSqChunk = 0.0
        var streaming = false
        var tailChunksLeft = 0
        var lastSentAt = 0L
        var lastRmsPostedAt = 0L
        var lastCallCheckAt = 0L
        // 재연결 빈틈 폴백 — Gemini가 연결되지 않은 동안 같은 마이크 PCM을 오프라인 Vosk로 계속 받는다.
        var fallbackRecognizer: Recognizer? = null
        var fallbackGain = 1.0
        var lastFallbackSpeechAt = 0L
        val fallbackBytes = ByteArray(GEMINI_FRAME_SAMPLES * 2)
        try {
            while (flag.get() && running) {
                val read = record.read(frame, 0, frame.size)
                if (read <= 0) {
                    if (read < 0) {
                        PikraState.setEngineStatus("마이크 읽기 오류 — 다시 시도 중")
                        break
                    }
                    continue
                }
                val nowMs = System.currentTimeMillis()
                // 약 1초마다 통화 진입 여부를 확인 — 통화 중에는 스트림을 내려 마이크를 통화 앱에 양보한다.
                if (nowMs - lastCallCheckAt >= 1_000L) {
                    lastCallCheckAt = nowMs
                    if (isInCall()) {
                        PikraState.setEngineStatus(if (callConfirmed) STATUS_IN_CALL else STATUS_OPENING_CALL)
                        PikraState.micInterlockText = if (callConfirmed) "통화 중 — 마이크 사용 안 함" else "통화 여는 중 — 마이크 잠금"
                        break
                    }
                }
                var sumSq = 0.0
                for (i in 0 until read) {
                    val v = frame[i].toDouble()
                    sumSq += v * v
                    val s = frame[i].toInt()
                    frameBytes[i * 2] = (s and 0xFF).toByte()
                    frameBytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                }
                val rms = Math.sqrt(sumSq / read)
                if (nowMs - lastRmsPostedAt >= RMS_UPDATE_INTERVAL_MS) {
                    lastRmsPostedAt = nowMs
                    PikraState.lastRms = rms
                    PikraState.amplifyInputRms = rms
                    PikraState.amplifyOutputRms = rms
                }
                // ---- 재연결·시작 빈틈 폴백: Gemini가 아직 connected=false면 오프라인 Vosk가 계속 호출어를 받는다 ----
                // (goAway/9분 30초 재연결/일시 끊김에 마이크 루프를 끊지 않으므로 호출어를 놓치지 않는다.
                //  연결이 복구되면 아래에서 Vosk를 내리고 Gemini만 쓴다. 중복 발동은 15초/8초 쿨다운이 막는다.)
                if (!client.isReady()) {
                    val model = voskModel
                    if (model != null) {
                        if (fallbackRecognizer == null) {
                            fallbackRecognizer = try {
                                Recognizer(model, SAMPLE_RATE.toFloat(), VOSK_WAKE_GRAMMAR).also { it.setWords(true) }
                            } catch (e: Exception) {
                                try {
                                    Recognizer(model, SAMPLE_RATE.toFloat()).also { it.setWords(true) }
                                } catch (_: Exception) {
                                    null
                                }
                            }
                            fallbackGain = 1.0
                        }
                        val rec = fallbackRecognizer
                        if (rec != null) {
                            val silent = rms < PikraState.wakeVoskAmpMinRms(this@PikraService)
                            val desired = if (silent) 1.0 else (AMP_TARGET_RMS / rms).coerceIn(1.0, VOSK_AMP_MAX_GAIN)
                            fallbackGain += (desired - fallbackGain) *
                                (if (desired > fallbackGain) AMP_ATTACK_COEF else AMP_RELEASE_COEF)
                            for (i in 0 until read) {
                                val y = if (silent) 0.0 else softLimit(frame[i].toDouble() * fallbackGain)
                                val s = y.toInt().coerceIn(-32768, 32767)
                                fallbackBytes[i * 2] = (s and 0xFF).toByte()
                                fallbackBytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                            }
                            if (rms >= PikraState.wakeVoskSpeechRms(this@PikraService)) lastFallbackSpeechAt = nowMs
                            val finished = try {
                                rec.acceptWaveForm(fallbackBytes, read * 2)
                            } catch (_: Exception) {
                                false
                            }
                            val json = if (finished) {
                                try {
                                    rec.result
                                } catch (_: Exception) {
                                    ""
                                }
                            } else {
                                try {
                                    rec.partialResult
                                } catch (_: Exception) {
                                    ""
                                }
                            }
                            val text = heardText(json, finished)
                            if (finished && text.isNotEmpty() && !isVoskUnknownText(text)) {
                                val compact = text.replace(WHITESPACE_REGEX, "")
                                val isWake = VOSK_WAKE_REGEX.matches(compact)
                                val isVoiceCmd = !isWake && isVoskVoiceCommand(compact)
                                if (isWake || isVoiceCmd) {
                                    val conf = voskResultConfidence(json)
                                    val speechRecent = nowMs - lastFallbackSpeechAt <= VOSK_WAKE_SPEECH_WINDOW_MS
                                    if (conf >= VOSK_WAKE_MIN_CONF && speechRecent) {
                                        PikraState.voskLastCandidate = text
                                        PikraState.voskLastCandidateAt = nowMs
                                        mainHandler.post {
                                            if (flag.get() && running) handleHeard(text)
                                        }
                                    } else {
                                        PikraState.voskLastIgnored = String.format(
                                            Locale.US,
                                            "\"%s\" — 재연결 빈틈 Vosk 후보, conf %.2f → 미발동",
                                            text, conf
                                        )
                                        PikraState.voskLastIgnoredAt = nowMs
                                    }
                                }
                            }
                        }
                    }
                } else if (fallbackRecognizer != null) {
                    // Gemini가 다시 연결됐다 — 빈틈 폴백 Vosk는 내린다.
                    try {
                        fallbackRecognizer?.close()
                    } catch (_: Exception) {
                    }
                    fallbackRecognizer = null
                    fallbackGain = 1.0
                }
                val dst = chunkFill * GEMINI_FRAME_SAMPLES * 2
                if (dst + read * 2 <= chunkBytes.size) {
                    System.arraycopy(frameBytes, 0, chunkBytes, dst, read * 2)
                }
                sumSqChunk += sumSq
                chunkSamples += read
                chunkFill++
                if (chunkFill < GEMINI_CHUNK_FRAMES) continue
                // ---- 100ms 덩어리 완성 ----
                val chunkRms = if (chunkSamples > 0) Math.sqrt(sumSqChunk / chunkSamples) else 0.0
                val speech = chunkRms >= PikraState.wakeGeminiGateRms(this@PikraService)
                chunkFill = 0
                sumSqChunk = 0.0
                chunkSamples = 0
                if (!streaming) {
                    if (speech) {
                        // 말 시작 — 직전 0.5초 프리롤(무음)을 먼저 보내 첫 음절이 잘리지 않게 한다.
                        for (k in 0 until prerollCount) {
                            val idx = (prerollHead - prerollCount + k + GEMINI_PREROLL_CHUNKS * 2) % GEMINI_PREROLL_CHUNKS
                            if (client.sendAudio(preroll[idx])) lastSentAt = nowMs
                        }
                        prerollCount = 0
                        if (client.sendAudio(chunkBytes)) lastSentAt = nowMs
                        streaming = true
                        tailChunksLeft = GEMINI_TAIL_CHUNKS
                    } else {
                        // 무음 — 프리롤 링에만 쌓아 두고 보내지 않는다.
                        System.arraycopy(chunkBytes, 0, preroll[prerollHead], 0, chunkBytes.size)
                        prerollHead = (prerollHead + 1) % GEMINI_PREROLL_CHUNKS
                        if (prerollCount < GEMINI_PREROLL_CHUNKS) prerollCount++
                        // 서버 무활동(120초) 종료 방지: 60초 넘게 아무것도 안 보냈으면 100ms 무음만 보낸다.
                        if (client.isReady() && nowMs - lastSentAt >= GEMINI_KEEPALIVE_MS) {
                            if (client.sendAudio(ByteArray(chunkBytes.size))) {
                                client.sendAudioStreamEnd()
                                lastSentAt = nowMs
                            }
                        }
                    }
                } else {
                    if (client.sendAudio(chunkBytes)) lastSentAt = nowMs
                    if (speech) {
                        tailChunksLeft = GEMINI_TAIL_CHUNKS
                    } else {
                        // 발화 끝 — 1.0초 테일 무음을 더 보낸 뒤 스트림을 닫아 서버가 문장을 확정하게 한다.
                        tailChunksLeft--
                        if (tailChunksLeft <= 0) {
                            client.sendAudioStreamEnd()
                            streaming = false
                        }
                    }
                }
            }
        } catch (e: Exception) {
            PikraState.setEngineStatus("마이크 읽기 오류 — 다시 시도 중")
        } finally {
            val unexpected = flag.get()
            flag.set(false)
            try {
                fallbackRecognizer?.close()
            } catch (_: Exception) {
            }
            try {
                client.stop()
            } catch (_: Exception) {
            }
            if (geminiClient === client) {
                geminiClient = null
                geminiRunning = false
                geminiReady = false
                PikraState.geminiConnected = false
            }
            try {
                record.stop()
            } catch (_: Exception) {
            }
            try {
                record.release()
            } catch (_: Exception) {
            }
            if (audioRecord === record) {
                audioRecord = null
                captureFlag = null
            }
            noteMicStopped(if (unexpected && running) "통화 감지·읽기 오류 — 자동 재시작 예정" else "정지")
            if (unexpected && running) {
                scheduleResume(1_000L)
            }
        }
    }

    /** Gemini 인식 결과 요약만 남긴다 — 일반 대화·명령의 받아쓴 원문은 저장·기록하지 않는다.
     *  (호출어 매칭·유사어 판정으로 분류된 원문만 [recordWakeOrigin]이 진단용 링 버퍼에 남긴다.) */
    private fun setGeminiResultSummary(summary: String) {
        PikraState.geminiLastResultSummary = summary
        PikraState.geminiLastResultAt = System.currentTimeMillis()
    }

    /** Gemini 문장 정규화 — 공백과 양끝 구두점을 지운다(원문은 이 함수 밖으로 나가지 않는다). */
    private fun normalizeGeminiPhrase(text: String): String =
        text.replace(WHITESPACE_REGEX, "")
            .trim('.', ',', '!', '?', '~', '…', '"', '\'', '“', '”', '‘', '’', '·', '-')

    /** 호출어처럼 보이는 조각(피크·피클·크라·켜라)이 들어 있는지 — 진단 요약 분류용. */
    private fun looksWakeLike(compact: String): Boolean =
        compact.contains("피크") || compact.contains("피클") ||
            compact.contains("크라") || compact.contains("켜라")

    /**
     * 호출어 판정에 쓰인 Gemini 받아쓴 원문을 진단 로그 링 버퍼([wakeOriginLogs])에 남긴다.
     *  · 호출어 매칭(발동·쿨다운 중 감지)과 유사어(호출어 아님) 판정에만 쓴다.
     *  · 일반 대화·안경 명령·통역·사진 설명 원문은 여기로 넘기지 않는다.
     *  · 한 줄로 펴고 [WAKE_ORIGIN_TEXT_MAX]자로 잘라 최근 [WAKE_ORIGIN_LOG_MAX]건만 보관한다.
     */
    private fun recordWakeOrigin(kind: String, original: String, at: Long, len: Int) {
        val oneLine = original.replace(WHITESPACE_REGEX, " ").trim()
        val clipped = if (oneLine.length > WAKE_ORIGIN_TEXT_MAX) oneLine.take(WAKE_ORIGIN_TEXT_MAX) + "…" else oneLine
        val escaped = clipped.replace("\"", "\\\"")
        appendWakeOriginLog("${PikraDiag.formatTime(at)} · $kind · 원문=\"$escaped\" (${len}자)")
    }

    /** 발동 직후 interim 확인 상태를 비운다. */
    private fun resetGeminiInterimWake() {
        geminiInterimWakeKey = null
        geminiInterimWakeCount = 0
        geminiInterimWakeAt = 0L
    }

    /**
     * Gemini가 받아 적은 말을 처리한다(원문은 메모리에서 매칭에만 쓰고 즉시 버린다).
     *  · 오발동(오호출) 방지가 인식률보다 최우선:
     *      - 호출어는 공백·양끝 구두점을 지운 **전체 문장**이 '피크라·피클아·피클라'(또는 같은 말 2회)와
     *        정확히 같을 때만 인정한다(부분 문자열·'피크'·'피클'·'크라' 단독·'비켜라' 같은 일상어는 절대 불가).
     *      - final(확정) 텍스트에서는 즉시, interim(실시간)에서는 같은 문구가 **연속 2회 이상** 확인될 때만 발동한다.
     *  · 안경 음성 명령(사진·동영상·녹화)은 오발동을 막기 위해 final의 짧은 앵커드 명령에서만 본다.
     */
    private fun handleGeminiTranscript(text: String, isFinal: Boolean) {
        if (!running) return
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        val len = cleaned.length
        val compact = normalizeGeminiPhrase(cleaned)
        val now = System.currentTimeMillis()
        val wake = GEMINI_WAKE_REGEX.matches(compact)
        if (wake) {
            if (now < cooldownUntil) {
                if (isFinal) {
                    recordWakeOrigin("호출어 매칭(쿨다운 중 · final)", cleaned, now, len)
                    setGeminiResultSummary("호출어 감지 (${len}자) · 쿨다운 중")
                }
                return
            }
            if (isFinal) {
                resetGeminiInterimWake()
                PikraState.lastMatchedText = "호출어 (Gemini final)"
                PikraState.lastMatchedAt = now
                setGeminiResultSummary("호출어 감지 — 피크라 (final)")
                recordWakeOrigin("호출어 매칭(발동 · final)", cleaned, now, len)
                cooldownUntil = now + WAKE_COOLDOWN_MS
                triggerPickleCall()
                return
            }
            // interim: 같은 문구가 연속 2회 이상일 때만 발동
            val sameAsBefore = geminiInterimWakeKey == compact &&
                now - geminiInterimWakeAt <= GEMINI_INTERIM_CONFIRM_WINDOW_MS
            geminiInterimWakeCount = if (sameAsBefore) geminiInterimWakeCount + 1 else 1
            geminiInterimWakeKey = compact
            geminiInterimWakeAt = now
            if (geminiInterimWakeCount >= GEMINI_INTERIM_CONFIRM_COUNT) {
                resetGeminiInterimWake()
                PikraState.lastMatchedText = "호출어 (Gemini interim)"
                PikraState.lastMatchedAt = now
                setGeminiResultSummary("호출어 감지 — 피크라 (interim ${GEMINI_INTERIM_CONFIRM_COUNT}회 연속)")
                recordWakeOrigin("호출어 매칭(발동 · interim ${GEMINI_INTERIM_CONFIRM_COUNT}회 연속)", cleaned, now, len)
                cooldownUntil = now + WAKE_COOLDOWN_MS
                triggerPickleCall()
            } else {
                setGeminiResultSummary("호출어 후보 (interim 1회) — 확인 중")
            }
            return
        }
        // 호출어가 아닌 interim은 연속 확인을 끊는다.
        if (!isFinal) {
            resetGeminiInterimWake()
            return
        }
        resetGeminiInterimWake()
        if (now < cooldownUntil) {
            val wakeLike = looksWakeLike(compact)
            if (wakeLike) recordWakeOrigin("유사어(호출어 아님)", cleaned, now, len)
            setGeminiResultSummary(if (wakeLike) "호출어 아님 (유사어, ${len}자) · 쿨다운 중" else "명령 아님 (잡음/일반말, ${len}자) · 쿨다운 중")
            return
        }
        if (now < pausedUntil || isInCall() || now < voiceCommandCooldownUntil) {
            val wakeLike = looksWakeLike(compact)
            if (wakeLike) recordWakeOrigin("유사어(호출어 아님)", cleaned, now, len)
            setGeminiResultSummary(if (wakeLike) "호출어 아님 (유사어, ${len}자)" else "명령 아님 (잡음/일반말, ${len}자)")
            return
        }
        val cmd = matchGeminiVoiceCommand(compact)
        if (cmd == null) {
            val wakeLike = looksWakeLike(compact)
            if (wakeLike) recordWakeOrigin("유사어(호출어 아님)", cleaned, now, len)
            setGeminiResultSummary(
                if (wakeLike) "호출어 아님 (유사어, ${len}자)"
                else "명령 아님 (잡음/일반말, ${len}자)"
            )
            return
        }
        val label = when (cmd) {
            GlassesManager.GlassesCommand.PHOTO -> "사진 찍어"
            GlassesManager.GlassesCommand.VIDEO_START -> "동영상 찍어"
            GlassesManager.GlassesCommand.VIDEO_STOP -> "녹화 그만"
            GlassesManager.GlassesCommand.EXPLAIN -> "이거 뭐야"
            GlassesManager.GlassesCommand.DELETE_LAST -> "방금 찍은 사진 삭제"
            else -> "음성 명령"
        }
        setGeminiResultSummary("안경 명령 감지 — ${label}")
        // 원문 대신 정해진 명령 이름만 넘긴다(안경 로그·진단에 전사 원문이 남지 않게).
        handleGlassesVoiceCommand(cmd, label, now)
    }

    /**
     * Gemini final 문장이 짧은 안경 음성 명령인지 본다.
     *  · 공백·구두점을 지운 전체 문장이 명령 구와 정확히 일치해야 한다(앵커드 — 부분 일치 금지).
     *    예: "오늘 사진 찍어줘 그리고 밥 먹자" 같은 문장 속 '사진 찍어'는 명령으로 보지 않는다.
     *  · 공백 제외 GEMINI_VOICE_CMD_MAX_LEN(16자) 이내만 허용.
     */
    private fun matchGeminiVoiceCommand(compact: String): GlassesManager.GlassesCommand? {
        if (compact.isEmpty() || compact.length > GEMINI_VOICE_CMD_MAX_LEN) return null
        if (GEMINI_DELETE_LAST_CMD_REGEX.matches(compact)) return GlassesManager.GlassesCommand.DELETE_LAST
        if (GEMINI_EXPLAIN_CMD_REGEX.matches(compact)) return GlassesManager.GlassesCommand.EXPLAIN
        if (GEMINI_PHOTO_CMD_REGEX.matches(compact)) return GlassesManager.GlassesCommand.PHOTO
        if (GEMINI_VIDEO_STOP_CMD_REGEX.matches(compact)) return GlassesManager.GlassesCommand.VIDEO_STOP
        if (GEMINI_VIDEO_START_CMD_REGEX.matches(compact)) return GlassesManager.GlassesCommand.VIDEO_START
        if (compact in STOP_ONLY_WORDS && GlassesManager.videoActive) return GlassesManager.GlassesCommand.VIDEO_STOP
        return null
    }

    /**
     * 안경 뒤쪽 터치 키가 눌렸을 때(0x59 프레임) 호출어 인식 없이 피클 통화를 연다.
     *  · 통화 중에 다시 누르면: 접근성 서비스에 통화 종료 버튼 찾아 누르기를 요청한다(앱 코드에선 특정 라벨을 알 수 없으므로).
     *  · 통화 여는 중(pending, 아직 통화 아님)·호출 직후 대기 중·쿨다운 중이면 지금처럼 무시한다.
     *  · 0x59 스트림이 여러 패킷이어도 GlassesManager의 BUTTON_DEBOUNCE_MS(1.5초)로 한 번만 발동한다.
     */
    private fun handleGlassesButtonPressed() {
        if (!running) return
        val now = System.currentTimeMillis()
        if (isInCall()) {
            // 통화 중 재누름 — 이미 끊기 요청을 처리 중이면 중복 무시.
            if (PikraState.isEndCallPending(now)) {
                PikraState.lastGlassesButtonNote = "통화 끊기 처리 중 — 중복 무시"
                return
            }
            val targetPkg = try {
                resolvePicklePackage(Intent(Intent.ACTION_VIEW, Uri.parse(PICKLE_CALL_URI)))
            } catch (_: Exception) {
                null
            } ?: PikraState.lastLaunchPkg(this).takeIf { it.isNotBlank() }
            if (PikraState.beginEndCallRequest(targetPkg, now)) {
                PikraState.lastGlassesButtonNote = "통화 끊기 시도"
                if (!PikraAccessibilityService.kickEndCall()) {
                    PikraState.finishEndCall("실패 — 접근성 서비스 연결 안 됨", null, null)
                }
            } else {
                PikraState.lastGlassesButtonNote = "통화 끊기 직후 — 무시"
            }
            return
        }
        // 절전 대기 중: 0x59는 안경 마이크 스트림(뒤쪽 버튼 톡 또는 '헤이사이언' 녹음)이다.
        // 설정('안경 버튼으로 통화 열기')과 상관없이, 스트림의 오디오에서 '사진 찍어'를 먼저 확인한다.
        //  · '사진 찍어'면 사진만 찍고 통화를 열지 않는다.
        //  · 그 밖이거나 인식이 안 되면 스트림이 끝나고 잠시 뒤 피클 통화를 연다.
        if (powerSaveStandby) {
            if (standbyStreamActive) {
                PikraState.lastGlassesButtonNote = "절전 대기 · 안경 스트림 확인 중 — 중복 무시"
                return
            }
            if (now < standbyStreamSuppressUntil) {
                PikraState.lastGlassesButtonNote = "절전 대기 · 방금 처리한 안경 스트림 — 잠시 무시"
                return
            }
            if (PikraState.isPendingActive(now)) {
                PikraState.lastGlassesButtonNote = "통화 여는 중 — 무시"
                return
            }
            if (now < cooldownUntil || now < pausedUntil) return
            beginStandbyStreamSession()
            return
        }
        // 안경 버튼으로 통화 열기 설정이 꺼져 있으면(기본값) 0x59로는 통화를 열지 않는다.
        // 0x59는 뒤쪽 버튼 톡 외에 안경 내장 음성 녹음(0x73 03 01)이 켜질 때도 올라와서,
        // 시끄러운 곳에서 안경이 스스로 보낸 스트림에 통화가 혼자 열리는 것을 막는다.
        // (통화 중 재누름으로 끊기는 것은 위에서 이미 처리했고 이 설정과 상관없이 그대로 동작한다.)
        if (!PikraState.isGlassesButtonCallEnabled(this)) {
            PikraState.lastGlassesButtonNote = "안경 버튼 꺼짐 — 통화 열지 않음 (설정)"
            return
        }
        // 통화 여는 중(자동 클릭 창 살아 있음, 아직 통화 아님)에 눌린 것이면 지금처럼 무시한다.
        if (PikraState.isPendingActive(now)) {
            PikraState.lastGlassesButtonNote = "통화 여는 중 — 무시"
            return
        }
        if (now < cooldownUntil) return
        if (now < pausedUntil) return
        PikraState.lastMatchedText = "안경 버튼"
        PikraState.lastMatchedAt = now
        PikraState.lastGlassesButtonNote = "피클 통화 열기"
        cooldownUntil = now + WAKE_COOLDOWN_MS
        triggerPickleCall()
    }

    private fun handleHeard(text: String) {
        val now = System.currentTimeMillis()
        if (now < cooldownUntil) return
        if (WAKE_REGEX.containsMatchIn(text)) {
            PikraState.lastMatchedText = text
            PikraState.lastMatchedAt = now
            cooldownUntil = now + WAKE_COOLDOWN_MS
            triggerPickleCall()
            return
        }
        // Vosk 경로(대체 엔진)에서도 안경 음성 명령을 받는다.
        if (now < pausedUntil || isInCall() || now < voiceCommandCooldownUntil) return
        val voiceCmd = matchGlassesVoiceCommand(listOf(text)) ?: return
        handleGlassesVoiceCommand(voiceCmd.first, voiceCmd.second, now)
    }

    /**
     * 피클 통화를 열기 직전에 마이크를 완전히 반납한다.
     *  · 증폭 AudioRecord·파이프 중지(stopCapture)
     *  · SpeechRecognizer.cancel()+destroy()로 구글 인식기 프로세스의 마이크도 반납
     * 이 정리를 하지 않으면 통화가 걸려도 양방향 소리가 먹히는 문제가 생긴다(9dd7bdd 실기 보고).
     */
    private fun releaseAudioForCall() {
        val usedAmp = speechUsedAmplified || screenOffVoskRunning || geminiRunning ||
            PikraState.audioSourceName == AMP_SOURCE_NAME ||
            PikraState.audioSourceName == VOSK_AMP_SOURCE_NAME ||
            PikraState.audioSourceName == GEMINI_SOURCE_NAME
        unmuteRecognizerBeeps()
        stopCapture()
        destroySpeechRecognizer()
        PikraState.lastRms = 0.0
        PikraState.lastCallReleaseNote = SimpleDateFormat("M월 d일 HH:mm:ss", Locale.KOREA).format(Date()) +
            " · 통화 전 마이크 반납: stopCapture + recognizer destroy (증폭 경로=${if (usedAmp) "사용" else "미사용"})"
    }

    /**
     * 호출어를 들은 즉시: (1) '띵' 소리, (2) pickle://call 인텐트 — 그 사이 다른 준비 단계 없음.
     * 피클 앱이 없으면 알림으로 알린다.
     */
    private fun triggerPickleCall() {
        PikraState.setEngineStatus(STATUS_OPENING_CALL)
        // 통화를 여는 순간 '띠룽' 억제로 음소거해 둔 STREAM_SYSTEM·STREAM_NOTIFICATION 이 있으면 먼저 원복한다.
        unmuteRecognizerBeeps()
        playWakeTone()
        val now = System.currentTimeMillis()
        pausedUntil = now + PAUSE_AFTER_LAUNCH_MS
        postCallCooldownUntil = 0L
        inCallSinceLaunch = false
        otherMicSince = 0L
        callQuietSince = 0L
        audioModeWaitSince = 0L
        noMicSince = 0L

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PICKLE_CALL_URI)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val targetPackage = resolvePicklePackage(intent)
        if (targetPackage == null) {
            PikraState.setEngineStatus("피클 앱을 찾지 못했어요", force = true)
            PikraState.recordUnavailable(this, "피클 앱을 찾지 못했어요")
            PikraNotify.postAlert(this, "피클 앱을 찾지 못했어요. 피클 앱이 설치되어 있는지 확인해 주세요.")
            pausedUntil = 0L
            scheduleResume(SPEECH_RESTART_DELAY_MS)
            return
        }
        // 통화를 열기 전에 마이크(증폭 AudioRecord·구글 인식기)를 완전히 반납하고 잠깐(250ms) 기다린 뒤 연다.
        // 통화가 끝날 때까지는 startSpeechRecognition의 대기 게이트(pausedUntil·isPendingActive·isInCall)가 듣기를 막는다.
        releaseAudioForCall()
        scheduleResume(1_000L)
        PikraState.beginPending(this, targetPackage, now)
        mainHandler.postDelayed({
            if (!running) return@postDelayed
            // 화면이 꺼져 있거나 잠겨 있으면 화면을 켜고 잠금 화면 위로 뜨는 PikraWakeActivity를 거쳐
            // pickle://call을 연다(백그라운드 activity 시작 제한·잠금 화면 대응).
            PikraWakeActivity.launch(this, targetPackage)
        }, CALL_LAUNCH_DELAY_MS)
    }

    private fun resolvePicklePackage(intent: Intent): String? = try {
        val matches = packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        (matches.firstOrNull() ?: packageManager.queryIntentActivities(intent, 0).firstOrNull())
            ?.activityInfo?.packageName
    } catch (_: Exception) {
        null
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PikraService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, PikraNotify.MIC_CHANNEL_ID)
            .setContentTitle("피크라 듣는 중")
            .setContentText("'피크라'라고 부르면 피클 통화를 시작해요")
            .setSmallIcon(R.drawable.ic_stat_pikra)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "끄기", stopPendingIntent)
            .build()
    }

    // ------------------------------------------------------------------
    // 절전 대기 (2026-12-30) — 통화 종료 차임 뒤 일정 시간 뒤 폰 마이크를 끄고 안경 BLE만 유지
    // ------------------------------------------------------------------

    /** 통화 종료 차임이 끝난 뒤 절전 대기 진입을 예약한다. 설정 꺼짐·이미 대기 중이면 아무 것도 안 한다. */
    private fun schedulePowerSaveStandby() {
        if (!running || powerSaveStandby) return
        if (!PikraState.isPowerSaveStandbyEnabled(this)) return
        mainHandler.removeCallbacks(powerSaveRunnable)
        mainHandler.postDelayed(powerSaveRunnable, POWER_SAVE_STANDBY_DELAY_MS)
    }

    /**
     * 절전 대기로 들어가도 되는지 확인한다.
     *  · 통역 중·통화 중·통화 여는 중·호출 쿨다운이면 들어가지 않고 잠시 뒤 다시 본다.
     */
    private fun checkPowerSaveStandby() {
        if (!running || powerSaveStandby) return
        if (!PikraState.isPowerSaveStandbyEnabled(this)) return
        val now = System.currentTimeMillis()
        if (interpPaused || PikraInterpreter.running) {
            mainHandler.postDelayed(powerSaveRunnable, POWER_SAVE_STANDBY_RECHECK_MS)
            return
        }
        if (isInCall() || PikraState.isPendingActive(now) ||
            now < pausedUntil || now < postCallCooldownUntil || now < cooldownUntil
        ) {
            mainHandler.postDelayed(powerSaveRunnable, POWER_SAVE_STANDBY_RECHECK_MS)
            return
        }
        enterPowerSaveStandby()
    }

    /**
     * 절전 대기로 들어간다 — 폰 AudioRecord·SpeechRecognizer·Vosk/Gemini 인식·PARTIAL_WAKE_LOCK("pikra:listen")을
     * 모두 내리고, 포그라운드 알림을 마이크 타입이 아닌 connectedDevice 타입("피크라 절전 대기 중")으로 바꾼다.
     * GlassesManager.onServiceStopped()는 부르지 않으므로 안경 BLE 연결·하트비트·재연결 감시는 그대로 살아 있다.
     */
    private fun enterPowerSaveStandby() {
        if (!running || powerSaveStandby) return
        val now = System.currentTimeMillis()
        powerSaveStandby = true
        PikraState.isPowerSaveStandby = true
        PikraState.isListening = false
        mainHandler.removeCallbacks(powerSaveRunnable)
        mainHandler.removeCallbacks(resumeRunnable)
        mainHandler.removeCallbacks(speechWatchdog)
        noMicSince = 0L
        audioModeWaitSince = 0L
        cancelStandbyStreamSession(clearSuppress = false)
        // 폰 마이크·인식기·증폭 파이프·Gemini Live 연결을 내린다 → 상태바 마이크 표시가 사라진다.
        stopCapture()
        destroySpeechRecognizer()
        unmuteRecognizerBeeps()
        // PARTIAL_WAKE_LOCK("pikra:listen") 해제.
        releaseWakeLock()
        PikraState.lastRms = 0.0
        PikraState.screenOffVoskActive = false
        PikraState.geminiConnected = false
        PikraState.engineName = ""
        PikraState.wakeEngineLabel = ""
        PikraState.micInterlockText = "절전 대기 — 폰 마이크 꺼짐 (안경 버튼·'헤이사이언'으로 부르기)"
        PikraState.setEngineStatus(STATUS_POWER_SAVE, force = true)
        PikraState.lastPowerSaveNote =
            "${PikraDiag.formatTime(now)} · [절전 대기] 듣기 끔 — 안경 BLE 유지 · 종료음 뒤 ${POWER_SAVE_STANDBY_DELAY_MS / 1000}초"
        GlassesManager.appendLog(
            "${PikraDiag.formatTime(now).substringAfter(' ')} [절전 대기] 듣기 끔 — 안경 BLE 유지 · 종료음 뒤 ${POWER_SAVE_STANDBY_DELAY_MS / 1000}초"
        )
        // 안경 0x59 스트림 명령 인식을 위해 오프라인 Vosk 모델을 미리 준비해 둔다(이미 있으면 다시 안 함).
        ensureVoskModelLoaded()
        // 안경 BLE 연결·하트비트·재연결 감시는 GlassesManager.onServiceStarted 때 그대로 살아 있다.
        // 포그라운드 유지 — 마이크 타입이 아닌 connectedDevice 타입으로 내린다.
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildStandbyNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } catch (e: Exception) {
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                nm.notify(NOTIFICATION_ID, buildStandbyNotification())
            } catch (_: Exception) {
            }
            GlassesManager.appendLog(
                "${PikraDiag.formatTime(now).substringAfter(' ')} [절전 대기] 알림 타입 전환 실패(${e.javaClass.simpleName}) — 알림 문구만 절전 대기로"
            )
        }
    }

    private fun buildStandbyNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PikraService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, PikraNotify.STANDBY_CHANNEL_ID)
            .setContentTitle("피크라 절전 대기 중")
            .setContentText("폰 마이크는 꺼져 있어요 · 안경 버튼·'헤이사이언'으로 불러요")
            .setSmallIcon(R.drawable.ic_stat_pikra)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "끄기", stopPendingIntent)
            .build()
    }

    /** 0x59(GPT_UPLOAD) 페이로드 — bleHandler 스레드에서 들어온다. 절전 대기 중일 때만 모은다. */
    private fun onGlassesAudioPayload(payload: ByteArray) {
        if (!powerSaveStandby || payload.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now < standbyStreamSuppressUntil) return
        synchronized(standbyStreamLock) {
            // 6바이트 프레임 헤더는 GlassesManager가 이미 떼었다 — 40바이트 Opus 패킷 단위로 큐에 넣는다.
            var i = 0
            while (i + STANDBY_STREAM_PACKET_BYTES <= payload.size) {
                if (standbyStreamPackets.size < STANDBY_STREAM_MAX_PACKETS) {
                    standbyStreamPackets.addLast(payload.copyOfRange(i, i + STANDBY_STREAM_PACKET_BYTES))
                }
                i += STANDBY_STREAM_PACKET_BYTES
            }
            standbyStreamLastPacketAt = now
        }
        if (!standbyStreamActive) {
            mainHandler.post {
                if (powerSaveStandby && !standbyStreamActive && System.currentTimeMillis() >= standbyStreamSuppressUntil) {
                    beginStandbyStreamSession()
                }
            }
        }
    }

    /** 절전 대기 중 안경 스트림 확인 세션을 시작한다 — 디코딩·인식은 별도 스레드(runStandbyStreamSession). */
    private fun beginStandbyStreamSession() {
        if (!powerSaveStandby || standbyStreamActive) return
        val now = System.currentTimeMillis()
        if (now < standbyStreamSuppressUntil) return
        if (PikraState.isPendingActive(now) || now < cooldownUntil || now < pausedUntil || isInCall()) return
        standbyStreamActive = true
        standbyStreamGen++
        val gen = standbyStreamGen
        PikraState.lastGlassesButtonNote = "절전 대기 · 안경 스트림 확인 중…"
        PikraState.lastPowerSaveNote =
            "${PikraDiag.formatTime(now)} · [절전 대기] 안경 스트림 수신 — '사진 찍어' 확인 중…"
        GlassesManager.appendLog(
            "${PikraDiag.formatTime(now).substringAfter(' ')} [절전 대기] 안경 스트림 수신 — '사진 찍어' 확인 중…"
        )
        Thread({ runStandbyStreamSession(gen) }, "pikra-standby-stream").also {
            standbyStreamThread = it
            it.start()
        }
    }

    /** 세션을 취소한다(듣기 재개·서비스 종료·절전 대기 진입 정리). */
    private fun cancelStandbyStreamSession(clearSuppress: Boolean) {
        standbyStreamGen++
        standbyStreamActive = false
        synchronized(standbyStreamLock) { standbyStreamPackets.clear() }
        if (clearSuppress) standbyStreamSuppressUntil = 0L
    }

    /**
     * 안경 0x59 스트림(40바이트 Opus 패킷)을 MediaCodec Opus 디코더로 PCM16 16kHz로 풀고,
     * 오프라인 Vosk로 짧은 문장에서 '사진 찍어'만 찾는다. 일반 대화 원문은 저장하지 않는다.
     * 스트림이 끝나고(마지막 패킷 뒤 2초) '사진 찍어'가 없었으면 통화 열기로 넘긴다.
     */
    private fun runStandbyStreamSession(gen: Int) {
        val startedAt = System.currentTimeMillis()
        val decoder = GlassesOpusDecoder()
        var recognizer: Recognizer? = null
        var photoHeard: String? = null
        var packetCount = 0
        var hadSpeech = false
        try {
            val decOk = decoder.start()
            val model = voskModel
            if (decOk && model != null) {
                recognizer = try {
                    // 화면 꺼짐 Vosk 경로와 같은 문법(호출어+명령+흡수 단어+[unk])으로 받아쓴다 — 강제 디코딩 오탐을 줄인다.
                    Recognizer(model, SAMPLE_RATE.toFloat(), VOSK_WAKE_GRAMMAR).also { it.setWords(true) }
                } catch (_: Exception) {
                    try {
                        Recognizer(model, SAMPLE_RATE.toFloat()).also { it.setWords(true) }
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            val rec = recognizer
            if (rec != null) {
                while (gen == standbyStreamGen && standbyStreamActive) {
                    val packet = synchronized(standbyStreamLock) {
                        if (standbyStreamPackets.isEmpty()) null else standbyStreamPackets.removeFirst()
                    }
                    if (packet == null) {
                        val now = System.currentTimeMillis()
                        val lastAt = standbyStreamLastPacketAt
                        if (packetCount > 0 && now - lastAt >= STANDBY_STREAM_END_SILENCE_MS) break
                        if (packetCount == 0 && now - startedAt >= STANDBY_STREAM_END_SILENCE_MS) break
                        if (now - startedAt >= STANDBY_STREAM_MAX_MS) break
                        try {
                            Thread.sleep(15L)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }
                    packetCount++
                    val pcm = try {
                        decoder.decode(packet)
                    } catch (_: Exception) {
                        ByteArray(0)
                    }
                    if (pcm.isEmpty()) continue
                    if (pcmRms(pcm) >= STANDBY_STREAM_SPEECH_RMS) hadSpeech = true
                    val finishedUtter = try {
                        rec.acceptWaveForm(pcm, pcm.size)
                    } catch (_: Exception) {
                        false
                    }
                    if (!finishedUtter) continue
                    val json = try {
                        rec.result
                    } catch (_: Exception) {
                        ""
                    }
                    val text = heardText(json, true)
                    if (text.isNotEmpty()) {
                        val matched = matchStandbyPhotoCommand(text, json)
                        if (matched != null) {
                            photoHeard = matched
                            break
                        }
                    }
                }
                // 스트림이 끝났으면 남은 오디오의 최종 결과도 한 번 본다.
                if (photoHeard == null && gen == standbyStreamGen) {
                    val json = try {
                        rec.finalResult
                    } catch (_: Exception) {
                        ""
                    }
                    val text = heardText(json, true)
                    if (text.isNotEmpty()) {
                        val matched = matchStandbyPhotoCommand(text, json)
                        if (matched != null) photoHeard = matched
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                recognizer?.close()
            } catch (_: Exception) {
            }
            decoder.release()
        }
        val matched = photoHeard
        mainHandler.post {
            if (gen != standbyStreamGen) return@post
            finishStandbyStreamSession(matched, packetCount, hadSpeech)
        }
    }

    /** Vosk 최종 결과가 '사진 찍어' 명령인지 — 공백 뺀 전체 문장 일치 + 신뢰도 [VOSK_WAKE_MIN_CONF] 이상만 인정한다. */
    private fun matchStandbyPhotoCommand(text: String, json: String?): String? {
        val compact = text.replace(WHITESPACE_REGEX, "")
        if (compact.isEmpty() || isVoskUnknownText(text)) return null
        if (!VOSK_PHOTO_CMD_REGEX.matches(compact)) return null
        val conf = voskResultConfidence(json)
        if (conf < VOSK_WAKE_MIN_CONF) return null
        return text
    }

    /** PCM16LE 버퍼의 RMS(진단용 말소리 유무 판단). */
    private fun pcmRms(pcm: ByteArray): Double {
        val n = pcm.size / 2
        if (n <= 0) return 0.0
        var sum = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            sum += s.toDouble() * s
            i += 2
        }
        return Math.sqrt(sum / n)
    }

    /** 절전 대기 중 안경 스트림 세션의 결과 처리 — '사진 찍어'면 사진만, 아니면 피클 통화를 연다. */
    private fun finishStandbyStreamSession(photoHeard: String?, packetCount: Int, hadSpeech: Boolean) {
        if (!standbyStreamActive) return
        standbyStreamActive = false
        synchronized(standbyStreamLock) { standbyStreamPackets.clear() }
        if (!running || !powerSaveStandby) return
        val now = System.currentTimeMillis()
        val stamp = PikraDiag.formatTime(now)
        if (photoHeard != null) {
            // 같은 스트림의 남은 0x59 패킷이 통화를 열지 않게 잠시 무시한다.
            standbyStreamSuppressUntil = now + STANDBY_STREAM_SUPPRESS_MS
            PikraState.lastGlassesButtonNote = "절전 대기 · '사진 찍어' 인식 → 사진 촬영"
            PikraState.lastPowerSaveNote =
                "$stamp · [절전 대기] 안경 스트림 → '사진 찍어' 인식 → 사진 촬영 (패킷 ${packetCount}개)"
            GlassesManager.appendLog(
                "${stamp.substringAfter(' ')} [절전 대기] 안경 스트림 → '사진 찍어' 인식 → 사진 촬영 (패킷 ${packetCount}개)"
            )
            // 기존 handleGlassesVoiceCommand(PHOTO) 경로·쿨다운·결과 알림 그대로. 통화는 열지 않는다.
            if (now >= voiceCommandCooldownUntil) {
                handleGlassesVoiceCommand(GlassesManager.GlassesCommand.PHOTO, "사진 찍어", now)
            }
            return
        }
        PikraState.lastPowerSaveNote =
            "$stamp · [절전 대기] 안경 스트림 → 명령 없음 → 통화 열기 (패킷 ${packetCount}개 · 말소리=${if (hadSpeech) "예" else "아니오"})"
        GlassesManager.appendLog(
            "${stamp.substringAfter(' ')} [절전 대기] 안경 스트림 → 명령 없음 → 통화 열기 (패킷 ${packetCount}개 · 말소리=${if (hadSpeech) "예" else "아니오"})"
        )
        wakeFromStandbyForCall(now)
    }

    /** 절전 대기에서 피클 통화를 연다 — 마이크 포그라운드(호출어 듣기)를 다시 살린 뒤 통화를 연다. */
    private fun wakeFromStandbyForCall(now: Long) {
        if (!running || !powerSaveStandby) return
        if (now < cooldownUntil || now < pausedUntil || PikraState.isPendingActive(now) || isInCall()) return
        standbyStreamSuppressUntil = 0L
        PikraState.lastMatchedText = "안경 신호(0x59)"
        PikraState.lastMatchedAt = now
        PikraState.lastGlassesButtonNote = "피클 통화 열기 (절전 대기 해제)"
        cooldownUntil = now + WAKE_COOLDOWN_MS
        GlassesManager.appendLog(
            "${PikraDiag.formatTime(now).substringAfter(' ')} [절전 대기] 안경 신호(0x59) → 통화 열기"
        )
        // 절전 대기 해제 — startListening이 FGS를 마이크 타입으로 되돌리고 워크록·호출어 듣기를 다시 살린다.
        // (마이크 포그라운드 복귀가 막혀도 startListening이 절전 대기를 유지하고 돌아오므로 통화는 아래에서 연다.)
        startListening(fromStandby = true)
        triggerPickleCall()
    }

    override fun onDestroy() {
        running = false
        PikraState.isListening = false
        mainHandler.removeCallbacks(powerSaveRunnable)
        cancelStandbyStreamSession(clearSuppress = true)
        try {
            standbyStreamThread?.join(600L)
        } catch (_: InterruptedException) {
        }
        powerSaveStandby = false
        PikraState.isPowerSaveStandby = false
        resetCallLatch()
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: Exception) {
        }
        unregisterAutoSyncReceiver()
        if (!keepStatusOnDestroy && PikraState.engineStatus != "듣기 꺼짐") {
            PikraState.setEngineStatus("서비스 종료됨", force = true)
        }
        mainHandler.removeCallbacksAndMessages(null)
        unregisterNetworkCallback()
        stopCapture()
        destroySpeechRecognizer()
        unmuteRecognizerBeeps()
        GlassesManager.onGlassesAudioFrame = null
        GlassesManager.onServiceStopped()
        releaseWakeLock()
        try {
            voskModel?.close()
        } catch (_: Exception) {
        }
        voskModel = null
        try {
            wakeTrack?.release()
        } catch (_: Exception) {
        }
        wakeTrack = null
        try {
            toneGenerator?.release()
        } catch (_: Exception) {
        }
        toneGenerator = null
        endToneStop = true
        try {
            endToneGenerator?.release()
        } catch (_: Exception) {
        }
        endToneGenerator = null
        PikraState.endToneSink = null
        super.onDestroy()
    }

    /** 화면 꺼짐용 증폭 파이프 세션 자원 묶음. 생성한 스레드가 PCM을 게인 적용해 out으로 써 넣는다. */
    private class AmplifiedSource(
        val record: AudioRecord,
        val readEnd: ParcelFileDescriptor,
        val out: OutputStream,
        val flag: AtomicBoolean
    )

    companion object {
        const val ACTION_START = "com.jarvis.pikra.action.START"
        const val ACTION_STOP = "com.jarvis.pikra.action.STOP"
        const val ACTION_TEST_LAUNCH = "com.jarvis.pikra.action.TEST_LAUNCH"
        const val ACTION_REAPPLY_PATH = "com.jarvis.pikra.action.REAPPLY_PATH"
        const val NOTIFICATION_ID = 3001
        const val EXTRA_RESTART_MIC = "restart_mic"
        const val ACTION_INTERP_PAUSE = "com.jarvis.pikra.action.INTERP_PAUSE"
        const val ACTION_INTERP_RESUME = "com.jarvis.pikra.action.INTERP_RESUME"

        const val PICKLE_CALL_URI = "pickle://call"

        /** 구글 SpeechRecognizer(기본) / Vosk 오프라인 모델(fallback) 표시 이름. */
        const val ENGINE_NAME_GOOGLE = "구글 음성인식(SpeechRecognizer)"
        const val ENGINE_NAME_VOSK = "Vosk 오프라인 모델"
        const val SPEECH_RECOGNIZER_SOURCE = "구글 음성인식(SpeechRecognizer)"

        /** 구글 음성인식 요청 옵션. */
        const val SPEECH_LANGUAGE = "ko-KR"
        const val SPEECH_MAX_RESULTS = 5

        /** SpeechRecognizer는 한 문장씩 끝나므로 결과·무매치 뒤 다시 시작하는 지연. */
        const val SPEECH_RESTART_DELAY_MS = 300L
        const val SPEECH_BUSY_DELAY_MS = 800L
        const val SPEECH_NETWORK_RETRY_MS = 3_000L

        /** 짧은 빈 세션이 반복될 때의 백오프 상한과 세션 길이 기준. */
        const val SPEECH_RESTART_MAX_DELAY_MS = 2_000L
        const val SPEECH_HEALTHY_SESSION_MS = 10_000L
        const val MAX_SPEECH_BACKOFF_STEPS = 3

        /** 침묵으로 세션이 너무 빨리 끝나지 않게 넉넉히 주는 값(인식 서비스가 따르는 한도 내에서). */
        const val SPEECH_MIN_LENGTH_MS = 15_000L
        const val SPEECH_COMPLETE_SILENCE_MS = 30_000L
        const val SPEECH_POSSIBLY_COMPLETE_SILENCE_MS = 20_000L

        /** 화면에 보여 주는 안정된 상태 문구. 잦은 전환(다시 듣기·대기 중…) 없이 이 값들을 유지한다. */
        const val STATUS_LISTENING = "듣는 중 (구글 음성인식)"
        const val STATUS_LISTENING_VOSK = "듣는 중 (마이크 준비됨)"
        const val STATUS_LISTENING_VOSK_OFF = "듣는 중 (오프라인 호출어 대기)"
        const val STATUS_IN_CALL = "통화 중이라 잠시 대기"
        const val STATUS_OPENING_CALL = "피클 통화 여는 중…"
        const val STATUS_AFTER_CALL = "통화 종료 — 잠시 뒤 다시 듣기"

        /** 절전 대기 상태 문구(홈·진단). */
        const val STATUS_POWER_SAVE = "절전 대기 중 (폰 마이크 꺼짐 · 안경 버튼·'헤이사이언'으로 부르기)"

        /**
         * 통화 종료 차임이 끝난 뒤 폰 마이크(듣기)를 끄고 절전 대기로 들어가기까지의 시간(ms).
         * 2026-12-30 영빈님 확정: 종료음이 울리고 10초 뒤. 5초가 낫다 하면 이 값만 바꾸면 된다.
         */
        const val POWER_SAVE_STANDBY_DELAY_MS = 10_000L

        /** 절전 대기 진입 판단이 통화 중·호출 대기·통역 등으로 미뤄졌을 때 다시 확인하는 간격(ms). */
        private const val POWER_SAVE_STANDBY_RECHECK_MS = 5_000L

        /** 절전 대기 중 안경 0x59 스트림: 40바이트 원시 Opus 패킷 한 개 크기(바이트). */
        private const val STANDBY_STREAM_PACKET_BYTES = 40

        /** 마지막 0x59 패킷 뒤 이만큼(ms) 조용하면 스트림이 끝난 것으로 보고 판단한다(2초). */
        private const val STANDBY_STREAM_END_SILENCE_MS = 2_000L

        /** 한 스트림 세션의 최대 길이(ms) — 넘으면 지금까지의 인식 결과로 판단한다. */
        private const val STANDBY_STREAM_MAX_MS = 20_000L

        /** 명령 처리(사진 촬영 등) 직후 같은 스트림의 남은 0x59 패킷을 다시 세지 않는 시간(ms). */
        private const val STANDBY_STREAM_SUPPRESS_MS = 8_000L

        /** 스트림 세션 큐에 쌓아 둘 최대 패킷 수(20ms x 600 = 12초). */
        private const val STANDBY_STREAM_MAX_PACKETS = 600

        /** 진단용 '말소리 있었나' 판단 RMS(PCM16 기준). */
        private const val STANDBY_STREAM_SPEECH_RMS = 120.0

        /** 오프라인 Vosk 호출어 경로 표시 이름(상시 대기 / 화면 꺼짐 전용). */
        const val ENGINE_NAME_VOSK_SCREEN_OFF = "Vosk 오프라인(화면 꺼짐 증폭) 호출어"
        const val ENGINE_NAME_VOSK_ALWAYS = "Vosk 오프라인(상시 대기) 호출어"
        const val ENGINE_NAME_GEMINI = "Gemini Transcribe Live 1 (gemini-transcribe-live-1)"
        const val GEMINI_SOURCE_NAME = "마이크(VOICE_RECOGNITION→Gemini Live)"
        const val STATUS_LISTENING_GEMINI = "듣는 중 (Gemini Live 호출어)"
        const val STATUS_LISTENING_GEMINI_CONNECTING = "듣는 중 (Gemini Live 연결 중…)"
        const val GEMINI_FALLBACK_RETRY_MS = 60_000L

        /** Gemini 경로 오디오 게이트: 16kHz mono PCM(20ms=320샘플) 100ms(5프레임=3,200B) 덩어리. */
        const val GEMINI_FRAME_SAMPLES = 320
        const val GEMINI_CHUNK_FRAMES = 5
        /** 2026-12-26: 잠금 화면 작은 목소리(RMS 18~44)가 Gemini로 잘 안 실리던 문제 → 게이트 40→22 (약 1.8배 민감).
         *  호출어 판정 정밀도(GEMINI_WAKE_REGEX·interim 2회 확인)는 그대로 둔다. */
        const val GEMINI_AUDIO_GATE_RMS = 22.0
        const val GEMINI_PREROLL_CHUNKS = 5
        const val GEMINI_TAIL_CHUNKS = 10
        const val GEMINI_KEEPALIVE_MS = 60_000L
        const val GEMINI_VOICE_CMD_MAX_LEN = 16

        /** 호출어 판정 원문 로그 — 오인식 원인 추적용. 최근 이만큼만 링 버퍼로 보관한다. */
        const val WAKE_ORIGIN_LOG_MAX = 10

        /** 호출어 원문 로그에 남기는 한 줄 최대 글자 수(넘으면 잘라서 남긴다). */
        const val WAKE_ORIGIN_TEXT_MAX = 120

        /**
         * Gemini Live 실시간 인식 결과의 호출어 — **오발동 방지 최우선**이라 아주 좁게 잡는다.
         *  · 공백·양끝 구두점을 지운 **전체 문장**이 '피크라'·'피클아'·'피클라'(또는 같은 말 2회)와
         *    정확히 일치할 때만. ("피크 라" → "피크라", "피클 아" → "피클아" 로 정규화된다)
         *  · '피크'·'피클'·'크라' 단독, 다른 단어 안에 섞인 부분 문자열, 일상어 '비켜라'·'비크라' 등은 절대 통과하지 않는다.
         */
        private val GEMINI_WAKE_REGEX = Regex("^(피크라|피클아|피클라)(?:\\1)?$")

        /** interim(실시간) 호출어는 같은 문구가 연속 이만큼 확인돼야 발동한다. */
        const val GEMINI_INTERIM_CONFIRM_COUNT = 2
        const val GEMINI_INTERIM_CONFIRM_WINDOW_MS = 3_000L

        /**
         * Gemini 확정(final) 문장에서만 쓰는 안경 음성 명령 — 앵커드(전체 문장 일치)와 '요' 끝 변형을 조금 더 받는다.
         * Vosk 문법 문구(VOSK_*_CMD_REGEX)와 같은 뼈대에 구어체 '요'만 추가했다.
         */
        private val GEMINI_PHOTO_CMD_REGEX = Regex(
            "^(?:사진|사진을|사진좀)(?:찍어|찍어줘|찍어줘요|찍어요|촬영|찍자)(?:줘|주세요|요|좀|봐|봐요)?$"
        )
        private val GEMINI_VIDEO_START_CMD_REGEX = Regex(
            "^(?:동영상|영상|영상을|비디오|녹화|촬영)(?:녹화)?(?:찍어|찍어줘|찍어줘요|찍어요|찍자|시작|시작해|시작해요|해|해줘|해요|남겨|돌려)(?:줘|주세요|요)?$"
        )
        private val GEMINI_VIDEO_STOP_CMD_REGEX = Regex(
            "^(?:(?:녹화|영상|동영상|비디오|촬영)(?:을)?(?:그만|그만해|그만해요|정지|스톱|멈춰|꺼|끝|종료)|(?:그만|그만해|정지|스톱|멈춰)(?:녹화|영상|동영상))$"
        )

        /**
         * "이거 뭐야?" — 안경 카메라로 사진을 찍어 피크라 자체 Gemini로 설명하게 한다.
         *  · 공백·구두점을 지운 **전체 문장**이 정해진 구와 정확히 일치할 때만(오탐 방지).
         *    "이거 뭐야"·"이거 뭐냐"·"뭐야 이거"·"방금 뭐야"·"이거 설명해 줘"·"설명해 줘" 등 + 앞에 '피크라'가 붙은 형태.
         *  · "오늘 뭐야"·"밥 뭐야"·"이거 뭐야 하는 거야" 같은 문장은 맡지 않는다.
         */
        private val GEMINI_EXPLAIN_CMD_REGEX = Regex(
            "^(?:(?:피크라|피클아|피클라)[,.，·]?)?" +
                "(?:(?:이거|이건|이게|저거|저건|저게|그거|그건|그게|여기|방금)(?:이|가|은|는)?(?:뭐야|뭐냐|뭐지|뭐임|뭐예요|뭐에요|무엇이야|뭔데)" +
                "|(?:뭐야|뭐냐|뭐지|뭐임)(?:이거|이건|이게|저거|그거)" +
                "|(?:이거|이건|이게|이것)(?:좀)?설명해(?:줘|줘요|주세요|줄래)" +
                "|설명해(?:줘|줘요|주세요))$"
        )

        /** "방금 찍은 사진 삭제" — 안경에서 방금 찍은 사진 1장을 지우고 안경 스피커로 결과를 말한다. */
        private val GEMINI_DELETE_LAST_CMD_REGEX = Regex(
            "^(?:(?:피크라|피클아|피클라)[,.，·]?)?" +
                "(?:(?:방금|방금전|조금전|아까|최근에?|마지막으로?)(?:찍은|찍은거|찍은것)?(?:사진|사진을|거|것|영상|동영상을?)" +
                "|(?:방금|최근|마지막)(?:찍은)?사진)" +
                "(?:삭제|삭제해|삭제해줘|삭제해줘요|삭제해주세요|지워|지워줘|지워줘요|지워주세요|지우세요|없애|없애줘)$"
        )
        const val VOSK_AMP_SOURCE_NAME = "증폭 마이크(VOICE_RECOGNITION→Vosk)"
        const val AMP_MODE_VOSK_ACTIVE = "오프라인 Vosk 증폭 감지 사용 중"

        /**
         * Vosk 호출어 문법 — model-ko/graph/Gr.fst 사전에 실제로 존재하는(exact>0) 토큰만으로 구성한다.
         *  · 2026-12-24 실기 오탐: 6d7f698 문법에서 사전에 있던 '피크리' 하나로 주변 소음이 전부 그 단어로 강제 디코딩되어
         *    가짜 통화가 반복 발사됐다. '피크리'·'비크리'·'피클'·'피크'·'비켜'·'자비스' 같은 사전 단어는 문법에 넣지 않는다.
         *  · 호출어 구: "피크 라", "피 크라", "피 크 라", "피클 아", "피클 라", "비켜 라" + 12-25 추가 "피 클라", "비 켜 라", "피 클 라"
         *    → 공백 제거 후 각각 피크라·피클아·피클라·비켜라 (VOSK_WAKE_REGEX가 이 네 문구의 1~2회 반복만 인정)
         *  · 흡수용 일상 단어(distractor/sink): 주변 소음·대화가 호출어 구로 쏠리지 않게 빠져나갈 곳. 모두 Gr.fst exact>0 확인.
         *    흡수 단어는 VOSK_WAKE_REGEX에 걸리지 않으므로 절대 handleHeard로 보내지 않는다.
         *  · [unk]: Vosk 문법 표준 표기(한국어 모델 사전에는 없어 경고 후 무시).
         *    <UNK>: 이 모델 Gr.fst에 실제로 있는 미확인(unknown) 토큰. 둘 다 결과에 나오면 호출어로 보지 않는다.
         */
        private val VOSK_WAKE_PHRASES = listOf(
            "피크 라", "피 크라", "피 크 라", "피클 아", "피클 라", "비켜 라",
            // 2026-12-25 추가(모두 Gr.fst exact>0 토큰 조합, 공백 제거하면 기존 4개 허용 문구 그대로):
            // 빠르게 붙여 말할 때 '클라/켜/클'로 들리는 변형을 문법이 직접 받게 한다.
            "피 클라", "비 켜 라", "피 클 라"
        )
        private val VOSK_WAKE_DISTRACTORS = listOf(
            // 2026-12-25: '하나·둘·셋' 숫자 세기 단어와 단음절(네·응·어·아·그·뭐)을 뺐다.
            // 실기 로그에서 약한 '피크라'가 "셋 셋"·"셋 둘 둘"로 흡수된 뒤로, 짧은 토큰이 문법에서
            // 호출어 음절을 가로채는 것으로 보여 2음절 이상 일상 단어만 흡수처로 둔다(모두 Gr.fst exact>0 확인).
            "아니", "지금", "오늘", "그래", "알았어", "잠깐", "여보세요", "안녕", "종료", "전화",
            "여기", "저기", "그거", "이거", "괜찮아", "고마워", "맞아", "진짜", "정말", "좋아요",
            "그래요", "미안해", "감사합니다"
        )
        private val VOSK_CMD_PHOTO = listOf(
            "사진 찍어", "사진 찍자", "사진 촬영", "사진을 찍어",
            "사진 찍어 줘", "사진을 찍어 줘", "사진 좀 찍어", "사진 좀 찍어 줘", "사진 찍어 주세요"
        )
        private val VOSK_CMD_VIDEO_START = listOf(
            "동영상 찍어", "동영상 찍자", "동영상 시작", "동영상 시작해", "동영상 해", "동영상 해줘",
            "동영상 찍어 줘", "동영상 녹화 시작", "동영상 녹화 시작해",
            "영상 찍어", "영상 찍자", "영상 시작", "영상 시작해", "영상 해", "영상 해줘",
            "영상 찍어 줘", "영상을 찍어",
            "비디오 찍어", "비디오 시작", "비디오 시작해",
            "녹화 시작", "녹화 시작해", "녹화 찍어", "녹화 해", "녹화 해줘",
            "촬영 시작", "촬영 시작해"
        )
        private val VOSK_CMD_VIDEO_STOP = listOf(
            "녹화 그만", "녹화 그만해", "녹화 정지", "녹화 스톱", "녹화 멈춰", "녹화 꺼", "녹화 끝", "녹화 종료",
            "영상 그만", "영상 그만해", "영상 정지", "영상 스톱", "영상 멈춰", "영상 꺼", "영상 끝", "영상 종료",
            "동영상 그만", "동영상 그만해", "동영상 정지", "동영상 스톱", "동영상 멈춰", "동영상 꺼", "동영상 끝", "동영상 종료",
            "비디오 그만", "비디오 정지", "비디오 멈춰", "비디오 꺼", "비디오 끝", "비디오 종료",
            "촬영 그만", "촬영 그만해", "촬영 정지", "촬영 멈춰", "촬영 꺼", "촬영 끝", "촬영 종료",
            "그만 녹화", "그만 영상", "그만 동영상", "정지 녹화", "정지 영상", "정지 동영상",
            "멈춰 녹화", "멈춰 영상", "멈춰 동영상", "영상을 그만", "영상을 그만해"
        )
        /** 오프라인 Vosk 문법에 넣는 안경 음성 명령 구(사진·동영상 시작·정지). 모두 Gr.fst exact>0 토큰 조합. */
        private val VOSK_CMD_PHRASES = VOSK_CMD_PHOTO + VOSK_CMD_VIDEO_START + VOSK_CMD_VIDEO_STOP
        val VOSK_WAKE_GRAMMAR: String =
            (VOSK_WAKE_PHRASES + VOSK_CMD_PHRASES + VOSK_WAKE_DISTRACTORS + listOf("[unk]", "<UNK>"))
                .joinToString(prefix = "[", postfix = "]", separator = ", ") { "\"$it\"" }

        /** 2026-12-25 실기(화면 꺼짐 작은 목소리 입력 RMS 18~44) 반영: 최대 게인 10→30배, 묵음 게이트 25→4, 말소리 기준 45→15.
         *  2026-12-26: 잠금 화면 호출 민감도 1.5~2배 상향 — 묵음 게이트 4→2, 말소리 기준 15→9 (정밀도 기준 conf 0.60 등은 유지). */
        const val VOSK_AMP_MAX_GAIN = 30.0
        const val VOSK_AMP_MIN_INPUT_RMS = 2.0
        const val VOSK_WAKE_MIN_SPEECH_RMS = 9.0
        const val VOSK_WAKE_SPEECH_WINDOW_MS = 2_000L
        const val VOSK_WAKE_MIN_CONF = 0.60
        const val SCREEN_OFF_VOSK_FAIL_BACKOFF_MS = 60_000L

        /** '띠룽' 효과음 억제는 설정(기본 꺼짐)을 켰을 때만 듣는 동안 STREAM_SYSTEM·STREAM_NOTIFICATION 두 스트림만 음소거한다. */

        /** 증폭 경로가 ERROR_CLIENT 를 내면 이 듣기 세션 동안 재시도하지 않는다(기록된 코울다운 10분). */
        const val AMP_ERROR_CLIENT_COOLDOWN_MS = 10 * 60_000L

        /** '통화 시작' 버튼을 누른 뒤 통화가 붙는 동안은 통화 중으로 봐 주는 유예 시간. */
        const val IN_CALL_SETUP_GRACE_MS = 20_000L

        /** 한 세션에서 콜백이 이보다 오래 없으면 멈춘 것으로 보고 다시 시작한다. */
        const val SPEECH_SESSION_TIMEOUT_MS = 15_000L

        /** Android 13+ EXTRA_BIASING_STRINGS에 넣는 '피크라' 쪽 힌트(실기 오인식 '비켜라' 포함). 사전 단어 '피크리'·'비크리'·'피클'은 넣지 않는다. */
        private val BIASING_STRINGS = arrayListOf(
            "피크라", "비크라", "비켜라", "피켜라", "삐크라", "삐켜라",
            "피크라야", "피크라 불러", "피크라 시작",
            // 안경 음성 명령 쪽 힌트
            "사진 찍어", "동영상 찍어", "영상 찍어", "녹화 시작", "녹화 그만", "영상 정지"
        )

        private val WHITESPACE_REGEX = Regex("\\s+")

        /** 안경 음성 명령 정규식(공백 제거한 문자열에 적용). */
        private val PHOTO_VOICE_REGEX = Regex("(사진|사진을|사진좀)(찍어|찍어줘|찍어줘요|촬영|찍자)|^사진$")
        private val VIDEO_START_VOICE_REGEX = Regex(
            "(동영상|영상|비디오|녹화|촬영)(을)?(찍어|찍어줘|찍어줘요|찍자|시작|시작해|시작해줘|해|해줘|남겨|돌려)" +
                "|^(찍어|찍어줘|찍어줘요|찍자)$"
        )
        private val VIDEO_STOP_VOICE_REGEX = Regex(
            "(녹화|영상|동영상|비디오|촬영)(을)?(그만|그만해|정지|스톱|멈춰|꺼|끝|종료)" +
                "|(그만|정지|스톱|멈춰)(녹화|영상|동영상)"
        )
        private val STOP_ONLY_WORDS = setOf("그만", "정지", "스톱", "멈춰", "그만해")

        /** 안경 음성 명령 후 같은 말이 부분 결과로 여러 번 잡히지 않게 하는 최소 간격. */
        const val VOICE_COMMAND_COOLDOWN_MS = 2_500L

        /** 통화 인텐트를 내기 전에 마이크 반납이 끝나기를 기다리는 시간. */
        const val CALL_LAUNCH_DELAY_MS = 250L

        /** 마이크 인터락 사유. */
        const val BLOCK_IN_CALL = "in_call"
        const val BLOCK_OPENING = "opening"

        /**
         * 통화 신호(통화 모드·Telecom·다른 앱 마이크 캡처·클릭 유예)가 모두 사라진 채 이만큼 이어지면
         * 통화 종료로 보고 래치를 푼다(예전 3틱 카운터를 시간 기준으로 바꿈 — 호출 빈도와 무관하게 3초).
         */
        const val CALL_END_CONFIRM_MS = 3_000L

        /** 다른 앱 마이크 캡처가 이만큼 이어져야 '실제 통화'로 확정한다(잠깐 스치는 캡처 무시). */
        const val OTHER_MIC_CONFIRM_MS = 1_500L

        /** 통화가 아닌데 오디오 모드(IN_COMMUNICATION)만 남았을 때 마이크를 열지 않고 기다려 주는 최대 시간. */
        const val AUDIO_MODE_WAIT_MAX_MS = 3_000L

        /** 마이크 재개 워치독: 주기(1초)와 고착 판정(막는 사유 없이 5초 멈춤). */
        const val RESUME_WATCHDOG_TICK_MS = 1_000L
        const val RESUME_WATCHDOG_STUCK_MS = 5_000L

        /** 화면 꺼짐 호출어 소리 증폭 파이프(16kHz mono PCM16, 20ms=320샘플 프레임). */
        const val AMP_SAMPLE_RATE = 16000
        const val AMP_FRAME_SAMPLES = 320
        const val AMP_TARGET_RMS = 2800.0
        const val AMP_MAX_GAIN = 8.0
        const val AMP_MIN_INPUT_RMS = 25.0
        const val AMP_SOFT_LIMIT = 32767.0 * 0.78
        const val AMP_ATTACK_COEF = 0.5
        const val AMP_RELEASE_COEF = 0.08
        const val AMP_SHORT_SESSION_MS = 2_500L
        const val AMP_SOURCE_NAME = "증폭 파이프(VOICE_RECOGNITION→SpeechRecognizer)"
        const val AMP_MODE_ACTIVE = "증폭 경로 사용(화면 꺼짐)"
        const val AMP_MODE_BASE_SCREEN_ON = "기본 마이크 경로(화면 켜짐)"
        const val AMP_MODE_BASE_OFF = "기본 마이크 경로(증폭 설정 꺼짐)"
        const val AMP_MODE_BASE_SDK = "기본 마이크 경로(Android 13 미만)"
        const val AMP_MODE_BASE_FALLBACK = "기본 마이크 경로(증폭 실패 후 대기)"
        const val AMP_MODE_BASE_SESSION_OFF = "기본 마이크 경로(증폭 사용 안 함 — 이번 듣기)"

        const val SAMPLE_RATE = 16000
        const val SAMPLES = 1600

        /** 자비스 앱과 같은 호출 확인음 설정(fallback ToneGenerator용). */
        const val WAKE_TONE_VOLUME = 100
        const val WAKE_TONE_MS = 350

        /** v0.1.1 합성 차임(C6→E6) 설정. */
        const val CHIME_SAMPLE_RATE = 44100
        const val CHIME_TOTAL_MS = 430
        private const val CHIME_ATTACK_TAU_S = 0.007
        private const val CHIME_DECAY_TAU_S = 0.095
        private const val CHIME_NOTE_GAIN = 0.62
        private const val CHIME_PEAK = 0.70

        @Volatile
        private var CHIME_PCM: ShortArray? = null

        /** 통화 종료 차임("딩, 딩, 딩동" E6→E6→C6 세 음) 길이(ms). */
        const val END_CHIME_TOTAL_MS = 700

        /** 종료음 AudioTrack을 못 쓸 때 쓰는 백업 소리 길이(ms). */
        const val END_TONE_MS = 380

        /** 통화가 끝나며 오디오 모드가 NORMAL로 돌아오길 종료음이 기다려 주는 최대 시간(ms) — 짧게. */
        const val END_TONE_MODE_WAIT_MS = 250L

        /** 매일 자동 가져오기 주기 점검 간격(ms). */
        const val AUTO_SYNC_TICK_MS = 60_000L

        /** 직전 종료음 재생 후 이 시간(3초) 안에는 다시 울리지 않는다 — 종료 감지와 버튼 끊기가 겹쳐도 한 번만. */
        private const val END_TONE_DEDUPE_MS = 3_000L

        /** 안경 버튼 끊기로 종료음이 울린 뒤 이 창(10초) 안에 통화 종료 감지가 뒤따라 와도 다시 울리지 않는다. */
        private const val END_TONE_BUTTON_COVER_MS = 10_000L

        @Volatile
        private var END_CHIME_PCM: ShortArray? = null

        /** 호출어 발동 뒤 재발동 방지(15초) — 연속 오발사 방지. */
        const val WAKE_COOLDOWN_MS = 15_000L

        /** 통화가 끝난 뒤 다시 듣기 전 유예(3초) — 종료음·버튼 딸깍 소리로 재호출되지 않게. (2026-12-26: 8초→3초) */
        const val POST_CALL_COOLDOWN_MS = 3_000L

        /** 호출 직후 피클 통화가 뜰 시간 동안 마이크를 비켜주는 시간. 통화 상태가 보이면 끝나는 즉시 다시 듣는다. */
        const val PAUSE_AFTER_LAUNCH_MS = 8_000L

        /** RMS 표시를 갱신하는 최소 간격(0.2~0.3초 — 화면이 너무 자주 흔들리지 않게). */
        const val RMS_UPDATE_INTERVAL_MS = 250L

        /** 프리게인과 묵음 게이트. 0.1.1: 게이트를 130→50으로 낮춰 작은 목소리·먼 거리·블루투스 마이크도 Vosk에 들어가게.
         *  2026-12-26: 50→28 (약 1.8배 민감, 잠금 화면 작은 목소리용). */
        const val MIC_GAIN = 2.0f
        const val MIC_GATE_RMS = 28.0

        /**
         * '피크라' 호출어 변형(구글 SpeechRecognizer 실기 오인식 대응).
         * 3음절 기본형: 피/비/삐/히/티/띠 + 크/클/켜/케/게/겨/그/끄/꺼/큐/커/쿠/카/트/키 + 라/아/러/나/야/람/란/랄
         *   → 피크라, 비크라, 비켜라, 피켜라, 삐켜라, 피클라, 피그라, 피카라, 티크라, 삐크라, 히크라, 피크랄 등
         * 실기(SM-S908N, Android 16)에서 "피크라"가 "비크라"·"비켜라"로 받아 적힌 사례를 반영해 '켜/케/게/겨/끄/꺼' 계열을 둔다.
         * '가'는 '피가 나'·'티가 나' 같은 일상어와 자주 겹쳐 가운데 음절에서 뺐다(일상어 오탐 줄임).
         * '이 크라'처럼 첫 음절이 '이'로 바뀐 변형도 잡는다.
         * 2026-12-24: 사전 단어 '피크리'가 Vosk 오인식으로 통화를 열어(실기 오탐) '리' 끝과 2음절 단독(피크/피클) 호출어를 뺐다.
         */
        private val WAKE_REGEX = Regex(
            "(?:피|비|삐|히|티|띠)\\s*(?:크|클|켜|케|게|겨|그|끄|꺼|큐|커|쿠|카|트|키)\\s*(?:라|아|러|나|야|람|란|랄)" +
                "|이\\s*(?:크|클|켜)\\s*(?:라|아|러|나|야|람|란)"
        )

        /**
         * 오프라인 Vosk에서 호출어로 인정하는 문구(공백 제거 후 정확히 일치해야 함).
         * '피크리'·'피클'·'비크리'·'피크' 같은 사전 단어·2음절 단독·흡수 단어는 절대 통과하지 않는다.
         * 2026-12-25: 응답이 없어 "피크라"를 두 번 이어 부르면 한 최종 결과가 "피클 라 피크 라"처럼
         * 합쳐져 나와 정확 일치가 거부되던 문제를 막기 위해 같은 허용 문구 1~2회 반복까지만 인정한다.
         */
        private val VOSK_WAKE_REGEX = Regex("^(?:(?:피크라|피클아|피클라|비켜라)){1,2}$")

        /**
         * 오프라인 Vosk 결과를 안경 음성 명령으로 볼 때는 공백을 뺀 **전체 문장**이 정확히 명령 구일 때만 인정한다.
         * (2026-12-25 시뮬레이션: 배경 말소리가 "오늘 라 녹화 정말 종료 끝 동영상 종료"처럼 여러 토큰이 섞인
         *  결과를 내면 기존 containsMatchIn은 '동영상 종료' 부분만 보고 오발동했다. 앵커드 매치로 막는다.)
         */
        private val VOSK_PHOTO_CMD_REGEX = Regex(
            "^(?:사진|사진을|사진좀)(?:찍어|찍어줘|찍어줘요|촬영|찍자)(?:줘|주세요|좀|봐|봐요)?$"
        )
        private val VOSK_VIDEO_START_CMD_REGEX = Regex(
            "^(?:동영상|영상|영상을|비디오|녹화|촬영)(?:녹화)?(?:찍어|찍어줘|찍어줘요|찍자|시작|시작해|해|해줘|남겨|돌려)(?:줘|주세요)?$"
        )
        private val VOSK_VIDEO_STOP_CMD_REGEX = Regex(
            "^(?:(?:녹화|영상|동영상|비디오|촬영)(?:을)?(?:그만|그만해|정지|스톱|멈춰|꺼|끝|종료)|(?:그만|그만해|정지|스톱|멈춰)(?:녹화|영상|동영상))$"
        )
        private fun isVoskVoiceCommand(compact: String): Boolean =
            VOSK_PHOTO_CMD_REGEX.matches(compact) ||
                VOSK_VIDEO_START_CMD_REGEX.matches(compact) ||
                VOSK_VIDEO_STOP_CMD_REGEX.matches(compact) ||
                (compact.length <= GEMINI_VOICE_CMD_MAX_LEN && GEMINI_EXPLAIN_CMD_REGEX.matches(compact)) ||
                (compact.length <= GEMINI_VOICE_CMD_MAX_LEN && GEMINI_DELETE_LAST_CMD_REGEX.matches(compact)) ||
                (compact in STOP_ONLY_WORDS && GlassesManager.videoActive)

        fun start(context: Context) {
            val intent = Intent(context, PikraService::class.java).apply { action = ACTION_START }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, PikraService::class.java).apply { action = ACTION_STOP }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun testLaunch(context: Context) {
            val intent = Intent(context, PikraService::class.java).apply { action = ACTION_TEST_LAUNCH }
            ContextCompat.startForegroundService(context, intent)
        }

        /** 설정을 바꾼 직후 실행 중인 서비스가 듣기 경로(오프라인 Vosk ↔ 구글)를 바로 다시 고르게 한다. */
        fun reapplyPath(context: Context) {
            try {
                context.startService(
                    Intent(context, PikraService::class.java).apply { action = ACTION_REAPPLY_PATH }
                )
            } catch (_: Exception) {
            }
        }
        /** 호출어 마이크 설정(자동 ↔ 폰 내장 고정)을 바꾼 직후 지금 마이크를 내리고 새 설정으로 다시 연다. */
        fun reapplyMic(context: Context) {
            try {
                context.startService(
                    Intent(context, PikraService::class.java).apply {
                        action = ACTION_REAPPLY_PATH
                        putExtra(EXTRA_RESTART_MIC, true)
                    }
                )
            } catch (_: Exception) {
            }
        }
        /** 실시간 통역 시작 — 호출어 듣기를 잠시 멈춘다(통역이 끝나면 interpResume). */
        fun interpPause(context: Context) {
            try {
                context.startService(
                    Intent(context, PikraService::class.java).apply { action = ACTION_INTERP_PAUSE }
                )
            } catch (_: Exception) {
            }
        }

        /** 실시간 통역 종료 — 멈췄던 호출어 듣기를 다시 켠다. */
        fun interpResume(context: Context) {
            try {
                context.startService(
                    Intent(context, PikraService::class.java).apply { action = ACTION_INTERP_RESUME }
                )
            } catch (_: Exception) {
            }
        }

        /** 호출어 매칭·유사어 판정의 Gemini 받아쓴 원문(최대 [WAKE_ORIGIN_LOG_MAX]건). 진단 내보내기 전용. */
        private val wakeOriginLogs = ArrayDeque<String>()

        /** [호출어 원문 로그] 섹션용 스냅샷 — 오래된 것부터 최신 순. */
        fun wakeOriginLogSnapshot(): List<String> = synchronized(wakeOriginLogs) { wakeOriginLogs.toList() }

        private fun appendWakeOriginLog(line: String) {
            synchronized(wakeOriginLogs) {
                wakeOriginLogs.addLast(line)
                while (wakeOriginLogs.size > WAKE_ORIGIN_LOG_MAX) wakeOriginLogs.removeFirst()
            }
        }
    }
}