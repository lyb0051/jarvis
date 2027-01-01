package com.jarvis.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.ToneGenerator
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class JarvisPersonality(val label: String, val desc: String) {
    FRIEND("다정한 친구", "따뜻하고 차분하게 공감해 주는 곁의 친구"),
    PRANK("장난꾸러기", "부산 사투리 · 상황 맞춤 유머로 같이 웃다가 진지할 땐 진지한 모드"),
    SENIOR("든든한 선배", "말수 적고 핵심과 현실적인 다음 한 걸음을 짚어주는 모드"),

    /** 0.6.1: 통화 녹음에서 복제한 성격(이름·지시문·목소리는 PersonaCopyStore가 가진다). */
    CLONED("성격 카피", "통화 녹음에서 복제한 말투·성격·목소리")
}

/**
 * 주변(소리·화면)에 얼마나 자주 반응할지.
 * 시간 타이머가 아니라 사건이 생겼을 때만 말을 거는다. 쿨다운만 다르다.
 */
enum class AmbientReaction(val label: String, val desc: String, val cooldownMs: Long) {
    OFF("끄기", "주변에 반응하지 않아요", Long.MAX_VALUE / 4),
    // 0.4.4: 정해진 간격(타이머)으로 말 걸지 않는다. 언제 말할지는 자비스가 분위기를 보고 스스로 판단한다.
    // 여기 숫자는 '판단을 다시 해 볼 수 있는' 최소 틈일 뿐이다(같은 소리에 연달아 반응하는 것만 막는 용도).
    NORMAL("적당히", "눈치껏, 말 걸 만한 순간에만 가끔", 20_000L),
    ACTIVE("활발하게", "수다스러운 친구처럼 편하게 자주", 8_000L)
}

/** 말 속도. 기본은 '빠르게'(1.28배) — 너무 빠르면 알아듣기 어려워 1.3을 넘기지 않는다. */
enum class SpeechSpeed(val label: String, val rate: Float) {
    SLOW("느리게", 1.05f),
    NORMAL("보통", 1.16f),
    FAST("빠르게", 1.28f)
}

/**
 * 마이크 민감도. 멀리서 말해도 잡히도록 프리게인(소리 키우기)과 노이즈 게이트를 조절한다.
 * gain은 16-bit PCM에 곱하는 배율, gateRms는 이보다 조용한 구간을 무시하는 기준값이다.
 */
enum class MicSensitivity(val label: String, val desc: String, val gain: Float, val gateRms: Double) {
    NEAR("가까이", "입을 폰 가까이 대고 말해요", 1.0f, 260.0),
    NORMAL("보통", "1m 정도 거리", 2.0f, 130.0),
    // 0.4.5: 게이트 0이면 선풍기·이불 소리까지 말로 받아 적어서, 아주 작은 게이트를 둔다.
    FAR("멀리", "스피커폰처럼 2m 밖에서 (조용한 방에선 잡음을 더 잘 주워요)", 3.6f, 70.0)
}

enum class JarvisState(val label: String) {
    IDLE("대기 중"),
    WAKE_LISTENING("듣는 중 · '자비스' 또는 '피크라' 부르면 대답해요"),
    COMMAND_LISTENING("말씀하세요 (듣는 중...)"),
    THINKING("생각 중..."),
    SPEAKING("말하는 중..."),

    /** 0.5.2 절전 대기 — 폰 마이크·호출어 듣기는 꺼져 있고 안경 BLE만 살아 있다. */
    STANDBY("절전 대기 · '헤이사이언' 또는 안경 버튼으로 불러요")
}

data class DiaryEntry(
    val time: String,
    val note: String,
    val role: String = ROLE_SYSTEM,
    val epochMs: Long = 0L
) {
    companion object {
        const val ROLE_USER = "user"
        const val ROLE_JARVIS = "model"
        const val ROLE_SYSTEM = "system"
    }
}

class JarvisService : Service(), TextToSpeech.OnInitListener {

    /** 주변에서 들린 말 한 줄. 최근 2분만 들고 있으면서 상황 판단에 쓴다. */
    private data class AmbientLine(val at: Long, val text: String)

    private val ambientLines = mutableListOf<AmbientLine>()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var voskModel: Model? = null

    // ---------- 0.5.1 Gemini Transcribe Live 1 실시간 음성 인식 (무료 티어) ----------
    /** 지금 Gemini Live 캡처가 돌고 있는지. */
    @Volatile
    private var geminiRunning = false

    /** `setupComplete`를 받아 오디오를 보낼 수 있는 상태인지. */
    @Volatile
    private var geminiReady = false

    private var geminiClient: GeminiLiveSttClient? = null
    private var geminiReconnectCount = 0

    /** 연속 실패·429 뒤 이 시각까지는 Gemini를 건너뛰고 오프라인 Vosk로 듣는다. */
    private var geminiFallbackUntil = 0L

    /** Vosk 폴백 사유(진단·설정 표시용). 받아쓴 원문은 절대 넣지 않는다. */
    private var geminiFallbackReason = ""

    /** interim(실시간) 호출어 후보의 연속 확인 상태 — 같은 문구가 연속 2회일 때만 발동(오호출 방지 최우선). */
    private var geminiInterimWakeKey: String? = null
    private var geminiInterimWakeCount = 0
    private var geminiInterimWakeAt = 0L

    /** 이번 명령 턴의 말을 Gemini Live가 받아 적었는지(그러면 한 번 더 REST 받아쓰기를 하지 않는다). */
    private var turnFromGeminiLive = false

    /** 오프라인 Vosk 모델을 압축 해제하는 중인지. */
    private var voskLoading = false

    /** 우리가 직접 연 마이크와 Vosk 인식기. 원거리용 프리게인·음량 측정을 위해 직접 다룬다. */
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile
    private var captureFlag: java.util.concurrent.atomic.AtomicBoolean? = null

    /** 호출어 '자비스'가 확인된 턴인지. 확인 없이는 어떤 발화도 명령으로 실행하지 않는다. */
    private var wakeWordConfirmed = false

    /** 호출어가 들린 그 발화가 아직 확정되지 않았는지(Vosk가 호출어를 다른 단어로 고쳐 적는 경우 대비). */
    private var wakeUtteranceOpen = false

    // ---------- 0.5.2 절전 대기 · 안경 마이크 · 같이 보기 ----------

    /** 절전 대기 중인지 — 폰 마이크·호출어 듣기·PARTIAL_WAKE_LOCK은 내리고 안경 BLE만 유지한다. */
    @Volatile
    private var powerSaveStandby = false

    /** 지금 듣기 입력이 안경 마이크(0x59 Opus 스트림)인지 — 이 동안엔 폰 마이크를 켜지 않는다. */
    @Volatile
    private var glassesMicActive = false

    /** 0.6.7: 영상(같이 보기) 중 안경 마이크 관련 차단 로그 제한 시각. */
    private var lastVideoMicBlockLogAt = 0L
    private var lastGlassesMicHoldLogAt = 0L

    /**
     * 0.6.7: 영상(같이 보기) 연결·스트리밍 중인지 — 이 동안에는 안경 마이크(0x45 07 01 · 0x59 · 0x41 02 01 07)를 쓰지 않는다.
     * 0.6.6 실기(14:43:49·14:44:07)에서 라이브 시도 도중 0x59로 안경 마이크 듣기가 다시 켜져 0x45 [07 01] 하트비트가
     * 계속 나가고, 안경이 AI 대화 중(currentWork=0x07)에 묶여 0x14/0x09/0x01 이 전부 거절됐다.
     */
    private fun videoMicBlocked(): Boolean = GlassesLink.videoBleHold || GlassesLivePreview.isActive

    /** 마지막으로 안경 0x59 패킷을 받은 시각(ms). 이 시각이 최근이면 안경 마이크 스트림이 살아 있다고 본다. */
    @Volatile
    private var glassesStreamLastAt = 0L

    /** 안경 0x59 페이로드에서 잘라 낸 40바이트 Opus 패킷 큐(ble 스레드가 넣고, 캡처 스레드가 꺼낸다). */
    private val glassesPacketLock = Any()
    private val glassesPackets = ArrayDeque<Pair<Long, ByteArray>>()

    /** 안경 마이크로 깨어난 턴 — 다음에 듣는 말은 호출어 없이 명령으로 받는다. */
    @Volatile
    private var glassesWakeTurnPending = false

    /** 마지막으로 안경 0x59로 절전 대기를 깬 시각(ms) — 같은 스트림의 연속 패킷으로 여러 번 깨지 않게. */
    private var lastGlassesWakeAt = 0L

    /** 0x57 / 0x41 02 01 07 (안경 마이크 스트림 시작) 시도 기록 — 실기에서 먹는지 진단용. */
    private var glassesMicStartTriedAt = 0L
    private var glassesMicStartFamily = ""
    private var glassesMicStartWaitRunnable: Runnable? = null

    /** 0.6.5: 안경 마이크(0x45 07 01) 하트비트 감시 — 0x59가 1.5초 끊기면 즉시 정지한다. */
    private val micHeartbeatWatchdog = object : Runnable {
        override fun run() {
            if (!GlassesLink.isMicHeartbeatActive()) return
            if (videoMicBlocked()) {
                GlassesLink.setMicHeartbeat(false, "영상(같이 보기) 중 — 자동 정지")
                return
            }
            val idle = System.currentTimeMillis() - glassesStreamLastAt
            if (!_isRunning.value || idle >= GLASSES_STREAM_IDLE_MS) {
                GlassesLink.setMicHeartbeat(false, if (!_isRunning.value) "자비스 OFF" else "0x59 스트림 무응답(${idle}ms)")
                return
            }
            mainHandler.postDelayed(this, 500L)
        }
    }

    /** 절전 대기 진입 예약 러너블(메인 스레드). */
    private val powerSaveRunnable = Runnable { checkPowerSaveStandby() }

    /** 같이 보기 상태 구독(서비스가 켜져 있는 동안). */
    private var shareStateJob: kotlinx.coroutines.Job? = null

    /** 다른 앱이 마이크를 쓰는 동안 잠시 물러나 있는 상태. */
    @Volatile
    private var micYielded = false

    /** "헤이 구글"로 어시스턴트에 넘긴 뒤 돌아올 시각(epoch ms). */
    @Volatile
    private var googleHandoffUntil = 0L

    /** 마지막으로 목소리를 맞추고 "지금부터 ○○ 말투로 말할게"를 읽어 준 성격. */
    private var lastPersonaTtsMode: JarvisPersonality? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    /** 처음에는 Google TTS를 시도하고, 없으면 기기 기본 엔진으로 떨어진다. */
    private var tryingGoogleTts = true
    private var isCommandCapturing = false
    private var lastInteractionAt = 0L

    /** 확정 전에 들린 명령 조각. 적응형 말 끝 대기([decideEndSilence]) 동안 안 바뀌면 이걸로 바로 실행한다. */
    private var pendingPartialCommand = ""

    /** 이번 턴에 이미 명령을 실행했는지. 말 끝 대기만큼 조용해져 먼저 실행한 뒤 늦게 오는 onResult를 무시한다. */
    private var commandSubmittedThisTurn = false

    /** 주변 사건으로 한 번 판단하는 중인지(중복 요청 방지)와 마지막 판단 시각(쿨다운). */
    @Volatile
    private var reactionInFlight = false
    @Volatile
    private var lastReactionAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    /** "자비스"·"피크라"를 알아들었다는 짧은 '띵'. 대답 전에 들은 걸 바로 알 수 있게. */
    private var toneGenerator: ToneGenerator? = null

    /**
     * 0.5.0: 첫 호출 때 ToneGenerator를 새로 만들며 초기화하느라 '띵'이 늦어지지 않게,
     * 서비스가 시작될 때 미리 만들어 둔다.
     */
    private fun prewarmWakeTone() {
        if (toneGenerator != null) return
        try {
            toneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, WAKE_TONE_VOLUME)
        } catch (_: Exception) {
            toneGenerator = null
        }
    }

    private fun playWakeTone() {
        try {
            prewarmWakeTone()
            val gen = toneGenerator ?: ToneGenerator(AudioManager.STREAM_MUSIC, WAKE_TONE_VOLUME).also {
                toneGenerator = it
            }
            gen.startTone(ToneGenerator.TONE_PROP_ACK, WAKE_TONE_MS)
            // 이 '띵' 소리를 다른 앱 음악으로 착각해 쉬어 버리지 않게, 내 소리로 표시해 둔다.
            lastOwnAudioEndAt = System.currentTimeMillis()
        } catch (_: Exception) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 앱을 0.3.4로 업데이트한 직후 한 번, 예전 말투로 오간 대화를 Gemini history에서 끊는다.
        JarvisPrefs.applyPersonaPromptUpgradeIfNeeded(this)
        PersonaCopyStore.init(this)
        _personality.value = JarvisPrefs.getPersonality(this)
        loadPersistedMemory(this)
        LongTermMemory.init(this)
        MomentMemory.init(this)
        VoiceClipStore.init(this)
        createNotificationChannel()
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        initTts()
        prewarmWakeTone()
        registerMicYieldWatcher()
        // 카메라가 화면이 바뀌었다고 알려 오면(=시각 사건), 그때 한 번 반응을 판단한다.
        VisionFrameStore.sceneChangeListener = {
            mainHandler.post { onAmbientEvent(TRIGGER_SCENE) }
        }
    }

    /** 음성 엔진을 연다. 기계적으로 들리는 기기 기본 TTS 대신 Google TTS를 먼저 쓴다. */
    private fun initTts() {
        tts = try {
            TextToSpeech(this, this, GOOGLE_TTS_ENGINE)
        } catch (e: Exception) {
            tryingGoogleTts = false
            appendDiary("Google TTS를 열지 못해 기기 기본 음성으로 시작합니다")
            TextToSpeech(this, this)
        }
    }

    /** 성격별 목소리 프로필: 피치·말 속도 배율·선호 보이스·전환 안내 한 마디. */
    private data class PersonaTtsProfile(
        val pitch: Float,
        val rateFactor: Float,
        val preferredVoices: List<String>,
        val intro: String
    )

    /**
     * 0.3.8: 성격마다 목소리 높낮이·빠르기·음색을 다르게 준다.
     * 다정한 친구는 살짝 낮고 포근하게(0.97 · ×0.92 · 여성 보이스),
     * 장난꾸러기는 밝고 경쾌하게(1.12 · ×1.02 · 다른 여성 보이스),
     * 든든한 선배는 낮고 묵직하게(0.87 · ×0.97 · 남성 보이스).
     */
    private fun personaTtsProfile(mode: JarvisPersonality): PersonaTtsProfile = when (mode) {
        JarvisPersonality.FRIEND -> PersonaTtsProfile(
            0.97f,
            0.92f,
            listOf("ko-kr-x-kob", "ko-kr-x-ism"),
            "지금부터 다정한 친구 말투로 말할게."
        )
        JarvisPersonality.PRANK -> PersonaTtsProfile(
            1.12f,
            1.02f,
            listOf("ko-kr-x-ism", "ko-kr-x-kob"),
            "지금부터 부산 사투리로 말해 볼게예."
        )
        JarvisPersonality.SENIOR -> PersonaTtsProfile(
            0.87f,
            0.97f,
            listOf("ko-kr-x-kod", "ko-kr-x-koc"),
            "지금부터 선배 말투로 말할게."
        )
        // 0.6.1: 복제 성격 — 목소리 자체는 Gemini TTS 프리셋(NaturalVoice.styleFor)이 맡고,
        // 폰 기본 TTS로 떨어질 때만 평범한 피치·속도를 쓴다.
        JarvisPersonality.CLONED -> PersonaTtsProfile(
            1.0f,
            1.0f,
            listOf("ko-kr-x-kob", "ko-kr-x-ism", "ko-kr-x-kod"),
            PersonaCopyStore.activeName()?.let { "지금부터 $it 성격으로 말할게." } ?: "지금부터 새 성격으로 말할게."
        )
    }

    /** 성격별 실효 말 속도. 사용자 설정(기본 1.28배)에 성격 배율을 곱하되 0.90~1.30 안에서만. */
    private fun personaSpeechRate(mode: JarvisPersonality): Float {
        val profile = personaTtsProfile(mode)
        return (JarvisPrefs.getSpeechSpeed(this).rate * profile.rateFactor)
            .coerceIn(MIN_PERSONA_RATE, MAX_PERSONA_RATE)
    }

    /** 저장된 말 속도에 성격별 배율·피치를 얹어 적용한다. */
    private fun applySpeechSettings(engine: TextToSpeech, mode: JarvisPersonality = _personality.value) {
        engine.setSpeechRate(personaSpeechRate(mode))
        // 보이스를 바꾸면 엔진이 피치를 되돌리는 기기가 있어, 늘 voice 설정 뒤에 부른다.
        engine.setPitch(personaTtsProfile(mode).pitch)
    }

    /**
     * 성격에 맞는 보이스·말속도·피치를 한 번에 적용하고, 실제로 적용된 값을 돌려준다(일기 기록용).
     * 기기에 선호 보이스가 없으면 원래 보이스를 그대로 두고 피치·속도만 바꾼다.
     */
    private fun applyPersonaTts(engine: TextToSpeech, mode: JarvisPersonality): String {
        val profile = personaTtsProfile(mode)
        val voice = pickPersonaVoice(engine, profile.preferredVoices)
        if (voice != null) engine.setVoice(voice)
        applySpeechSettings(engine, mode)
        val rate = String.format(Locale.US, "%.2f", personaSpeechRate(mode))
        return "pitch ${profile.pitch} · rate $rate · voice ${voice?.name ?: "기본 한국어 보이스"}"
    }

    /** 선호 보이스 중 지금 쓸 수 있는 첫 보이스. 오프라인이면 네트워크 보이스는 건너뛴다. */
    private fun pickPersonaVoice(engine: TextToSpeech, preferred: List<String>): Voice? {
        return try {
            val korean = engine.voices?.filter { it.locale.language == Locale.KOREAN.language } ?: return null
            val online = hasNetworkConnection()
            preferred.forEach { prefix ->
                val found = korean.firstOrNull { voice ->
                    voice.name.lowercase(Locale.ROOT).contains(prefix) &&
                        (!voice.isNetworkConnectionRequired || online)
                }
                if (found != null) return found
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 성격을 바꾼 직후, 바뀐 목소리로 "지금부터 ○○ 말투로 말할게"를 짧게 읽어 준다.
     * 서비스가 켜져 있고, 다른 앱이 마이크나 음악을 쓰고 있지 않고, 지금 말하는 중이 아닐 때만.
     */
    private fun announcePersonaChange(mode: JarvisPersonality) {
        if (!_isRunning.value || !canSpeak()) return
        if (micYielded || isCommandCapturing || isInPhoneCall() || isMediaPlaying()) return
        if (replyStreamActive || pendingSpeech > 0) return
        speakReply(personaTtsProfile(mode).intro)
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            if (tryingGoogleTts) {
                // Google TTS가 없는 기기: 기기 기본 엔진으로 한 번만 다시 시도한다.
                tryingGoogleTts = false
                try {
                    tts?.shutdown()
                } catch (_: Exception) {
                }
                appendDiary("Google TTS를 열지 못해 기기 기본 음성으로 말합니다")
                tts = TextToSpeech(this, this)
                return
            }
            ttsReady = false
            appendDiary("음성 엔진을 열지 못했습니다 — 화면과 알림으로만 알려드릴게요")
            return
        }
        val engine = tts ?: return
        run {
            val res = engine.setLanguage(Locale.KOREAN)
            ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            // 기기에 있는 한국어 음성 중 가장 사람 말에 가까운 걸 고른다.
            applyNaturalKoreanVoice(engine)
            // 성격마다 다른 피치·속도·보이스도 함께 맞춘다.
            val applied = applyPersonaTts(engine, _personality.value)
            lastPersonaTtsMode = _personality.value
            appendDiary("TTS 성격 프로필: ${personalityLabel(_personality.value)} — $applied")
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post { _phase.value = JarvisState.SPEAKING }
                }

                override fun onDone(utteranceId: String?) {
                    mainHandler.post { onSpeechFinished(utteranceId) }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post { onSpeechFinished(utteranceId) }
                }

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    mainHandler.post { onSpeechFinished(utteranceId) }
                }
            })
        }
    }

    /**
     * 기기에 설치된 한국어 TTS 음성 중 가장 자연스러운 것 하나를 고른다.
     * neural/network 계열이 특히 자연스럽고, 인터넷이 없으면 오프라인 고품질 음성으로 떨어진다.
     */
    private fun applyNaturalKoreanVoice(engine: TextToSpeech) {
        try {
            val voices = engine.voices ?: return
            val korean = voices.filter { it.locale.language == Locale.KOREAN.language }
            if (korean.isEmpty()) {
                appendDiary("TTS: 한국어 음성 목록이 없어 기본 음성으로 말합니다.")
                return
            }
            val online = hasNetworkConnection()
            val best = korean.maxByOrNull { voiceScore(it, online) } ?: return
            val qualityLabel = when (best.quality) {
                Voice.QUALITY_VERY_HIGH -> "최고 음질"
                Voice.QUALITY_HIGH -> "고음질"
                Voice.QUALITY_NORMAL -> "보통 음질"
                else -> "낮은 음질"
            }
            val networkLabel = if (best.isNetworkConnectionRequired) "네트워크" else "오프라인"
            val applied = engine.setVoice(best)
            if (applied == TextToSpeech.SUCCESS) {
                appendDiary("TTS 음성: ${best.name} ($qualityLabel·$networkLabel)")
            } else {
                appendDiary("TTS 음성 설정 실패 — 기기 기본 음성으로 말합니다.")
            }
        } catch (e: Exception) {
            appendDiary("TTS 음성 확인 실패: ${e.message}")
        }
    }

    private fun voiceScore(voice: Voice, online: Boolean): Int {
        val name = voice.name.lowercase(Locale.ROOT)
        var score = 0
        if (name.contains("neural")) score += 60
        if (name.contains("wavenet")) score += 55
        if (name.contains("natural") || name.contains("premium") || name.contains("studio")) score += 40
        if (name.contains("network")) score += 30
        if (name.contains("hd")) score += 20
        score += when (voice.quality) {
            Voice.QUALITY_VERY_HIGH -> 45
            Voice.QUALITY_HIGH -> 35
            Voice.QUALITY_NORMAL -> 10
            else -> 0
        }
        if (voice.isNetworkConnectionRequired) {
            // 인터넷이 없으면 네트워크 음성은 아예 소리가 안 난다. 그때는 오프라인 음성으로 간다.
            score += if (online) 15 else -100
        }
        return score
    }

    private fun hasNetworkConnection(): Boolean = try {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (manager == null) {
            false
        } else {
            val caps = manager.getNetworkCapabilities(manager.activeNetwork)
            caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    } catch (_: Exception) {
        false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopJarvis()
                return START_NOT_STICKY
            }
            ACTION_SET_PERSONALITY -> {
                val name = intent.getStringExtra(EXTRA_PERSONALITY)
                JarvisPersonality.entries.find { it.name == name }?.let { mode ->
                    val force = intent.getBooleanExtra(EXTRA_PERSONA_FORCE, false)
                    val changed = _personality.value != mode || lastPersonaTtsMode != mode || force
                    _personality.value = mode
                    JarvisPrefs.setPersonality(this, mode)
                    // 0.6.2: 맞장구 미리 합성(prefetchFillers)은 뺐다 — 시작하자마자 Gemini TTS 무료 한도를
                    // 여러 번 써 버려 첫 대답부터 429로 폰 목소리로 바뀌던 원인. 이제 맞장구는 처음 쓸 때 한 번만 합성해 저장한다.
                    // 성격이 바뀌면 그 자리에서 목소리(피치·속도·보이스)부터 바꾼다.
                    val applied = tts?.let { applyPersonaTts(it, mode) }
                    val announcedFirst = lastPersonaTtsMode == null
                    lastPersonaTtsMode = mode
                    if (changed) {
                        // 바뀐 게 화면에서도 보이게 일기에 남긴다(일기장 화면에 그대로 뜬다).
                        val label = personalityLabel(mode)
                        appendDiary(
                            "성격 변경 → $label: 지금부터 $label 말투로 말합니다" +
                                (applied?.let { " ($it)" } ?: "")
                        )
                        // 방금 바뀐 목소리로 그대로 한 마디 읽어 준다(서비스가 켜져 있을 때만).
                        if (!announcedFirst) announcePersonaChange(mode)
                    }
                }
                if (_isRunning.value) {
                    updateNotification()
                }
                return START_STICKY
            }
            ACTION_SET_SPEECH_SPEED -> {
                tts?.let { applySpeechSettings(it) }
                return START_STICKY
            }
            ACTION_REFRESH_TIMING -> {
                if (_isRunning.value && powerSaveStandby) {
                    // 0.5.2: 절전 대기 설정을 껐다 — 곧바로 폰 마이크 듣기로 복귀한다.
                    if (!JarvisPrefs.isPowerSaveStandby(this)) {
                        exitPowerSaveStandby("설정에서 절전 대기 끔")
                        if (!isCommandCapturing && !micYielded) startAmbientListening()
                    }
                } else if (_isRunning.value && !isCommandCapturing && !micYielded) {
                    // 민감도/설정이 바뀌었을 때 마이크를 새 설정으로 다시 연다.
                    startAmbientListening()
                }
                return START_STICKY
            }
            ACTION_SHARE_STOP -> {
                if (_isRunning.value) stopShareInternal(byVoice = false)
                return START_STICKY
            }
            ACTION_SHARE_START -> {
                if (_isRunning.value) startShareInternal()
                return START_STICKY
            }
            ACTION_PROACTIVE_NOW -> {
                if (_isRunning.value) onAmbientEvent(TRIGGER_MANUAL, force = true)
                return START_STICKY
            }
            else -> {
                startJarvis()
                return START_STICKY
            }
        }
    }

    private fun startJarvis() {
        _isRunning.value = true
        _phase.value = JarvisState.WAKE_LISTENING
        appendDiary("자비스 ON (${personalityLabel(_personality.value)})")
        if (lastInteractionAt <= 0L) {
            lastInteractionAt = System.currentTimeMillis()
        }

        val notification = buildNotification()
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: Exception) {
            // 시스템이 서비스를 뒤에서 다시 살렸을 때는 안드로이드가 마이크 서비스를 못 켜게 막는다.
            // 그럴 땐 조용히 멈추고, 앱을 한 번 열어 다시 켜 달라고 알린다.
            _isRunning.value = false
            _phase.value = JarvisState.IDLE
            appendDiary("자비스를 뒤에서 다시 켜지 못했어요 — 앱을 열어 ON을 눌러 주세요 (${e.javaClass.simpleName})")
            postProactiveNotification("자비스가 잠깐 꺼졌어. 앱 열고 다시 켜 줘.")
            stopSelf()
            return
        }

        // 0.4.6: 화면이 꺼져도 CPU가 잠들어 마이크 스레드가 멈추지 않게 붙잡아 둔다.
        acquireWakeLock()
        registerMicYieldWatcher()
        // 0.5.2: 안경 BLE 상시 연결(절전 대기·'같이 보자' 공통)과 공유 보기 상태 구독.
        GlassesLink.onAudioPayload = { payload -> onGlassesAudioPayload(payload) }
        GlassesLink.onServiceStarted(this)
        startShareStateObserver()
        schedulePowerSaveStandby()
        initVoskAndListen()
    }

    private var wakeLock: PowerManager.WakeLock? = null

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:listen").apply {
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

    /** 최근 앱 목록에서 자비스를 쓸어 내도 서비스는 계속 듣는다(알림의 '끄기'로만 멈춤). */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (_isRunning.value) appendDiary("앱 화면을 닫았어요 — 자비스는 계속 들어요")
    }

    private fun stopJarvis() {
        _isRunning.value = false
        _phase.value = JarvisState.IDLE
        isCommandCapturing = false
        pendingPartialCommand = ""
        commandSubmittedThisTurn = false
        turnFromGeminiLive = false
        resetGeminiInterimWake()
        geminiFallbackUntil = 0L
        geminiFallbackReason = ""
        _sttEngineLabel.value = "꺼짐"
        _geminiLiveStatus.value = "꺼짐"
        mainHandler.removeCallbacksAndMessages(null)
        reactionInFlight = false
        if (GlassesLivePreview.isActive) GlassesLivePreview.stop(this, "자비스 OFF")
        sendGlassesMicStop("자비스 OFF")
        GlassesLink.setLiveHeartbeat(false, "자비스 OFF")
        GlassesLink.setMicHeartbeat(false, "자비스 OFF")
        mainHandler.removeCallbacks(micHeartbeatWatchdog)
        powerSaveStandby = false
        glassesWakeTurnPending = false
        GlassesLink.onAudioPayload = null
        GlassesLink.onServiceStopped()
        shareStateJob?.cancel()
        shareStateJob = null
        stopWakeWordService()
        stopAllSpeech()
        releaseWakeLock()
        appendDiary("자비스 OFF")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun initVoskAndListen() {
        // 0.5.1: Gemini Live(자동·키 있음·온라인)면 오프라인 모델 압축 해제를 기다리지 않고 바로 듣기 시작한다.
        // 오프라인 Vosk 모델은 폴백과 재연결 빈틈을 위해 뒤에서 준비해 둔다.
        ensureVoskModelLoaded()
        if (shouldUseGeminiLive() || voskModel != null) {
            startAmbientListening()
        }
    }

    /** 오프라인 Vosk 모델을 (아직 없으면) 압축 해제한다. 준비되면 지금 상태에 맞게 듣기를 시작한다. */
    private fun ensureVoskModelLoaded() {
        if (voskModel != null || voskLoading) return
        voskLoading = true
        appendDiary("오프라인 한국어 호출어 모델 로딩 중...")
        StorageService.unpack(
            this,
            "model-ko",
            "model-dir",
            { unpackedModel ->
                voskLoading = false
                voskModel = unpackedModel
                if (_isRunning.value) {
                    appendDiary("주변 소리 듣기 준비 완료")
                    if (!geminiRunning) startAmbientListening()
                }
            },
            { exception ->
                voskLoading = false
                appendDiary("Vosk 모델 로드 실패: ${exception.message}")
                if (_isRunning.value && !geminiRunning) {
                    mainHandler.postDelayed({
                        if (_isRunning.value && !geminiRunning && !isCommandCapturing) startAmbientListening()
                    }, GEMINI_FALLBACK_RETRY_MS)
                }
            }
        )
    }

    /**
     * 마이크를 열어 듣기 시작한다(0.5.1 음성 인식 엔진 라우터).
     *  · 자동(기본): 무료 Gemini Transcribe Live 1(실시간 WebSocket)로 호출어와 말을 받아 적고,
     *    API 키가 없거나 인터넷이 끊기거나 연결이 연속 실패하면 오프라인 Vosk로 자동 폴백한다.
     *  · 오프라인 Vosk만: 예전(0.5.0)처럼 Vosk 하나로 호출어·명령을 처리한다.
     */
    private fun startAmbientListening() {
        if (!_isRunning.value || isCommandCapturing || micYielded || isGoogleHandoffActive()) return
        if (powerSaveStandby) return

        stopWakeWordService()
        if (!hasMicPermission() && !glassesStreamFresh()) {
            appendDiary("마이크 권한이 없어 듣지 못합니다")
            return
        }
        val started = if (shouldUseGeminiLive()) {
            startGeminiLiveListening()
        } else {
            val model = voskModel
            if (model == null) {
                // 오프라인 모델이 아직 없으면 풀고, 준비되면 콜백이 다시 부른다.
                ensureVoskModelLoaded()
                return
            }
            startVoskListening(model)
        }
        if (!started) return
        if (glassesMicActive) {
            // 안경 마이크로 깨어난 턴 — 다음 말은 호출어 없이 명령으로 받는다('띵'은 이미 깨움 소리로 냈다).
            if (glassesWakeTurnPending) {
                glassesWakeTurnPending = false
                beginCommandCapture(fromGeminiLive = shouldUseGeminiLive(), playTone = false)
                wakeUtteranceOpen = false
            }
        } else {
            // 안경 스트림이 끝나 폰 마이크로 폴백한 경우 — 다음 안경 스트림까지 호출어 없이 명령 받기 예약은 버린다.
            glassesWakeTurnPending = false
            // 폰 마이크로 듣는 동안에도 안경 마이크 스트림(0x57 / 0x41 02 01 07)을 한 번 켜 달라고 시도한다.
            maybeRequestGlassesMicStart()
        }
        schedulePowerSaveStandby()
    }

    /** 0.5.1: 지금 Gemini Transcribe Live 1로 들을 수 있는지. */
    private fun shouldUseGeminiLive(): Boolean =
        JarvisPrefs.getSttEngine(this) == JarvisPrefs.STT_ENGINE_AUTO &&
            JarvisPrefs.getApiKey(this).isNotBlank() &&
            hasNetworkConnection() &&
            System.currentTimeMillis() >= geminiFallbackUntil

    /** 지금 오프라인 Vosk로 듣는 까닭을 한 줄로. */
    private fun voskActiveLabel(): String = when {
        JarvisPrefs.getSttEngine(this) == JarvisPrefs.STT_ENGINE_VOSK -> "오프라인 Vosk (오프라인만 설정)"
        JarvisPrefs.getApiKey(this).isBlank() -> "오프라인 Vosk 자동 폴백 (API 키 없음)"
        !hasNetworkConnection() -> "오프라인 Vosk 자동 폴백 (인터넷 없음)"
        geminiFallbackReason.isNotBlank() -> "오프라인 Vosk 자동 폴백 (${geminiFallbackReason.take(60)})"
        System.currentTimeMillis() < geminiFallbackUntil -> "오프라인 Vosk 자동 폴백 (곧 Gemini 재시도)"
        else -> "오프라인 Vosk"
    }

    /**
     * 예전부터 쓰던 오프라인 Vosk 호출어·명령 경로.
     * Vosk 기본 리스너 대신 AudioRecord를 직접 다루는 이유는
     * (1) AGC가 붙은 VOICE_RECOGNITION 입력을 쓰고, (2) 인식기에 넣기 전에 소리를 키우고(프리게인),
     * (3) 지금 들어오는 음량을 화면에 보여 주기 위해서다.
     */
    private fun startVoskListening(model: Model): Boolean {
        val sensitivity = JarvisPrefs.getSensitivity(this)
        val opened = openVoiceInput(sensitivity) ?: return false
        val recognition = try {
            Recognizer(model, SAMPLE_RATE.toFloat()).also {
                // 0.4.5: 단어별 확신도(conf)를 받아서, 선풍기·이불 소리 같은 잡음을 말로 착각한 걸 걸러 낸다.
                try {
                    it.setWords(true)
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            try {
                opened.input.close()
            } catch (_: Exception) {
            }
            releaseEffects(opened)
            appendDiary("음성 인식기를 열지 못했습니다: ${e.message}")
            return false
        }
        val flag = AtomicBoolean(true)
        audioRecord = opened.record
        captureFlag = flag
        _sttEngineLabel.value = voskActiveLabel()
        _geminiLiveStatus.value = if (geminiFallbackReason.isNotBlank()) {
            "오프라인 폴백 (${geminiFallbackReason.take(80)})"
        } else {
            "사용 안 함 (오프라인 Vosk로 듣는 중)"
        }
        _phase.value = JarvisState.WAKE_LISTENING
        captureThread = Thread(
            { captureLoop(recognition, opened.input, sensitivity, opened.agc, opened.ns, flag) },
            "jarvis-mic"
        ).apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
        return true
    }

    // ==================================================================
    // 0.5.2 안경 마이크(0x59 Opus 스트림) 입력 — 절전 대기에서 깨운 뒤의 대화는 폰 마이크 대신 이걸로 듣는다
    // ==================================================================

    /** 마이크 입력 추상화 — 폰 마이크(AudioRecord) 또는 안경 마이크(0x59 Opus 스트림). */
    private interface PcmInput {
        /** size 샘플을 읽는다. 0이면 아직 없음, <0이면 끝(안경 스트림 종료 포함). */
        fun read(frame: ShortArray, size: Int): Int
        fun close()
    }

    private class PhonePcmInput(private val record: AudioRecord) : PcmInput {
        override fun read(frame: ShortArray, size: Int): Int = record.read(frame, 0, size)
        override fun close() {
            try {
                record.stop()
            } catch (_: Exception) {
            }
            try {
                record.release()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 안경 0x59 스트림 입력: 40바이트 Opus 패킷을 MediaCodec Opus 디코더([GlassesOpusDecoder])로
     * 16kHz 모노 PCM16으로 풀어 기존 캡처 루프(Vosk / Gemini Live)에 흘려 넣는다.
     * 이 입력을 쓰는 동안에는 AudioRecord(폰 마이크)를 아예 열지 않는다.
     */
    private inner class GlassesPcmInput : PcmInput {
        private val decoder = GlassesOpusDecoder()
        private val ready = decoder.start()
        private var pcmBytes = ByteArray(0)
        private var pcmPos = 0
        @Volatile private var closed = false
        private var endLogged = false

        fun isReady(): Boolean = ready

        override fun read(frame: ShortArray, size: Int): Int {
            if (!ready) return -1
            val needBytes = size * 2
            while (pcmBytes.size - pcmPos < needBytes) {
                if (closed || Thread.currentThread().isInterrupted) return -1
                val pkt = nextPacket(250L)
                if (pkt == null) {
                    if (System.currentTimeMillis() - glassesStreamLastAt >= GLASSES_STREAM_IDLE_MS) {
                        if (!endLogged) {
                            endLogged = true
                            mainHandler.post {
                                appendDiary("[안경 마이크] 0x59 스트림 끊김 — 폰 마이크 듣기로 폴백")
                                // 0.6.5: 스트림이 끊겼으니 마이크 하트비트(0x45 07 01)도 바로 정지
                                GlassesLink.setMicHeartbeat(false, "0x59 스트림 끊김 — 폰 마이크 폴백")
                            }
                        }
                        return if (pcmBytes.size - pcmPos >= 2) copyOut(frame, size) else -1
                    }
                    continue
                }
                val pcm = try {
                    decoder.decode(pkt)
                } catch (_: Exception) {
                    ByteArray(0)
                }
                if (pcm.isNotEmpty()) appendPcm(pcm)
            }
            return copyOut(frame, size)
        }

        private fun nextPacket(waitMs: Long): ByteArray? {
            val end = System.currentTimeMillis() + waitMs
            while (true) {
                synchronized(glassesPacketLock) {
                    if (glassesPackets.isNotEmpty()) return glassesPackets.removeFirst().second
                }
                if (closed) return null
                if (System.currentTimeMillis() >= end) return null
                try {
                    Thread.sleep(8L)
                } catch (_: InterruptedException) {
                    return null
                }
            }
        }

        private fun appendPcm(pcm: ByteArray) {
            val remain = pcmBytes.size - pcmPos
            val buf = ByteArray(remain + pcm.size)
            System.arraycopy(pcmBytes, pcmPos, buf, 0, remain)
            System.arraycopy(pcm, 0, buf, remain, pcm.size)
            pcmBytes = buf
            pcmPos = 0
        }

        private fun copyOut(frame: ShortArray, size: Int): Int {
            val n = minOf(size, (pcmBytes.size - pcmPos) / 2)
            for (i in 0 until n) {
                val lo = pcmBytes[pcmPos + i * 2].toInt() and 0xFF
                val hi = pcmBytes[pcmPos + i * 2 + 1].toInt()
                frame[i] = ((hi shl 8) or lo).toShort()
            }
            pcmPos += n * 2
            if (pcmPos >= pcmBytes.size) {
                pcmBytes = ByteArray(0)
                pcmPos = 0
            }
            return n
        }

        override fun close() {
            closed = true
            try {
                decoder.release()
            } catch (_: Exception) {
            }
        }
    }

    private data class OpenedInput(
        val input: PcmInput,
        val record: AudioRecord?,
        val agc: AutomaticGainControl?,
        val ns: NoiseSuppressor?
    )

    private fun releaseEffects(opened: OpenedInput) {
        try {
            opened.agc?.release()
        } catch (_: Exception) {
        }
        try {
            opened.ns?.release()
        } catch (_: Exception) {
        }
    }

    /** 안경 0x59 스트림이 지금 살아 있는지(최근 1.0초 안에 패킷이 왔는지). */
    private fun glassesStreamFresh(): Boolean =
        System.currentTimeMillis() - glassesStreamLastAt <= GLASSES_STREAM_ACTIVE_MS

    /**
     * 듣기 입력을 연다. 안경 0x59 스트림이 살아 있으면 안경 마이크(Opus 디코더)를 쓰고(폰 마이크 안 켬),
     * 아니면 기존처럼 폰 마이크(AudioRecord + AGC/노이즈억제)를 연다.
     */
    private fun openVoiceInput(sensitivity: MicSensitivity): OpenedInput? {
        // 0.6.7: 영상(같이 보기) 중에는 0x59 스트림이 살아 있어도 안경 마이크로 바꾸지 않고 폰 마이크로 듣는다.
        if (!videoMicBlocked() && glassesStreamFresh()) {
            // 듣기 시작 전에 쌓여 있던 낡은 패킷(인사·TTS 소리 등)은 버리고 지금부터의 소리만 받는다.
            clearGlassesPackets()
            val g = GlassesPcmInput()
            if (g.isReady()) {
                glassesMicActive = true
                appendDiary("[안경 마이크] 안경 0x59 스트림으로 듣기 시작 (폰 마이크 끔)")
                return OpenedInput(g, null, null, null)
            }
            appendDiary("[안경 마이크] Opus 디코더를 열지 못해 폰 마이크 듣기로 폴백")
        }
        val record = createAudioRecord()
        if (record == null) {
            appendDiary("마이크를 열지 못했습니다 — 다른 앱이 쓰고 있으면 끝난 뒤 다시 시도합니다")
            return null
        }
        try {
            record.startRecording()
        } catch (e: Exception) {
            try {
                record.release()
            } catch (_: Exception) {
            }
            appendDiary("마이크를 시작하지 못했습니다: ${e.message}")
            return null
        }
        val agc = createAgc(record)
        // 0.4.8: 차 안처럼 시끄러운 곳 대비 — '멀리'가 아니면 폰의 소음 억제를 켠다.
        val ns = createNoiseSuppressor(record, enable = sensitivity != MicSensitivity.FAR)
        return OpenedInput(PhonePcmInput(record), record, agc, ns)
    }

    /** 안경 마이크 스트림이 끝났는데 명령을 받는 중이면, 같은 상태 그대로 폰 마이크 캡처만 새로 연다. */
    private fun restartCaptureWithPhoneMicAfterGlassesEnd() {
        if (!_isRunning.value || powerSaveStandby) return
        stopWakeWordService()
        if (!hasMicPermission()) return
        if (shouldUseGeminiLive()) {
            startGeminiLiveListening()
        } else {
            val model = voskModel ?: return
            startVoskListening(model)
        }
    }

    // ---- 0x57 / 0x41 02 01 07: 앱이 안경 마이크 스트림을 직접 켜 달라고 요청 (M89-S 실기 미확인) ----

    private var glassesMicStartLastAt = 0L

    private val glassesMicDeferredRunnable = Runnable { maybeRequestGlassesMicStart() }

    private fun maybeRequestGlassesMicStart() {
        if (!GlassesLink.isConnected()) return
        // 0.6.3: '같이 보자' 영상 연결(피어 검색·P2P 재설정·핫스폿 시도) 중에는 안경 마이크 명령(0x41 02 01 07)을 보류한다.
        // 0.6.2 실기에서 영상 피어 검색 도중 이 명령이 끼어들어 안경이 영상 모드에서 빠지는 문제가 있었다.
        // 0.6.7: 연결뿐 아니라 영상이 켜져 있는 동안(스트리밍·사진 모드 포함)에는 0x41 07 을 절대 보내지 않는다 —
        //  보내면 안경이 AI 대화 중(0x07)으로 돌아가 0x14/0x01 이 거절된다. 종료 뒤 다음 음성 입력·버튼 때 자연 복귀한다.
        if (videoMicBlocked()) {
            mainHandler.removeCallbacks(glassesMicDeferredRunnable)
            val nowB = System.currentTimeMillis()
            if (nowB - lastGlassesMicHoldLogAt >= 3_000L) {
                lastGlassesMicHoldLogAt = nowB
                appendDiary("[안경 마이크] 안경 마이크 스트림 시작(0x41 07) 보류 — 영상(같이 보기) 중 (videoBleHold=${GlassesLink.videoBleHold} · 같이 보기=${GlassesLivePreview.isActive})")
            }
            return
        }
        val now = System.currentTimeMillis()
        if (now - glassesMicStartLastAt < GLASSES_MIC_START_MIN_GAP_MS) return
        val fam = GlassesLink.family
        if (fam != GlassesLink.FAMILY_EYEVUE && fam != GlassesLink.FAMILY_HEYCYAN) return
        cancelGlassesMicStartWait()
        glassesMicStartLastAt = now
        glassesMicStartTriedAt = now
        glassesMicStartFamily = fam
        val label = if (fam == GlassesLink.FAMILY_EYEVUE) "EyeVue 0x57" else "HeyCyan 0x41 02 01 07"
        val sent = if (fam == GlassesLink.FAMILY_EYEVUE) {
            GlassesLink.sendEyeVueCommand(0x57, byteArrayOf(0x00), "안경 마이크 스트림 시작(EyeVue 0x57)")
        } else {
            GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x07), "안경 마이크 스트림 시작(HeyCyan 0x41 07)")
        }
        if (!sent) {
            glassesMicStartTriedAt = 0L
            return
        }
        appendDiary("[안경 마이크] $label 전송 → 0x59 스트림 응답 대기 (${GLASSES_MIC_START_WAIT_MS / 1000}초)")
        val runnable = Runnable {
            if (glassesMicStartTriedAt == now) {
                appendDiary("[안경 마이크] $label 전송 → 응답 없음 (${GLASSES_MIC_START_WAIT_MS / 1000}초 안에 0x59 없음) — 기존 0x59 대기로 폴백")
                glassesMicStartTriedAt = 0L
            }
        }
        glassesMicStartWaitRunnable = runnable
        mainHandler.postDelayed(runnable, GLASSES_MIC_START_WAIT_MS)
    }

    private fun cancelGlassesMicStartWait() {
        glassesMicStartWaitRunnable?.let { mainHandler.removeCallbacks(it) }
        glassesMicStartWaitRunnable = null
    }

    private fun sendGlassesMicStop(reason: String) {
        cancelGlassesMicStartWait()
        glassesMicStartTriedAt = 0L
        // 0.6.5: 안경 마이크 하트비트(0x45 07 01)는 정지 명령 경로에서 반드시 멈춘다.
        GlassesLink.setMicHeartbeat(false, "정지 명령 ($reason)")
        if (!GlassesLink.isConnected()) return
        when (GlassesLink.family) {
            GlassesLink.FAMILY_EYEVUE ->
                GlassesLink.sendEyeVueCommand(0x56, byteArrayOf(0x00), "안경 마이크 스트림 정지(EyeVue 0x56)")
            GlassesLink.FAMILY_HEYCYAN ->
                GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x0B), "안경 마이크 스트림 정지(HeyCyan 0x41 0B)")
        }
        appendDiary("[안경 마이크] 정지 명령 전송 ($reason)")
    }

    /** GlassesLink가 0x59 페이로드(6바이트 프레임 헤더 제거 후 = N×40바이트 Opus 패킷)를 넘겨준다(ble 스레드). */
    private fun onGlassesAudioPayload(payload: ByteArray) {
        if (payload.isEmpty()) return
        // 0.6.7: 영상(같이 보기) 중에는 안경 0x59 스트림을 무시한다 — 0x45 [07 01] 하트비트를 켜지 않고,
        //  폰 마이크 듣기를 안경 마이크로 바꾸지도 않는다. (절전 대기 깨움은 videoBleHold=false·같이 보기 OFF 일 때만 기존대로 동작)
        if (videoMicBlocked()) {
            val nowB = System.currentTimeMillis()
            if (nowB - lastVideoMicBlockLogAt >= 5_000L) {
                lastVideoMicBlockLogAt = nowB
                appendDiary("[안경 마이크] 0x59 스트림 무시 — 영상(같이 보기) 중 (videoBleHold=${GlassesLink.videoBleHold} · 같이 보기=${GlassesLivePreview.isActive})")
            }
            return
        }
        val now = System.currentTimeMillis()
        glassesStreamLastAt = now
        // 0.6.5: 안경 마이크(0x59)가 살아 있는 동안만 0x45 [07 01] 3초 하트비트를 보낸다(라이브 하트비트와 별개).
        if (GlassesLink.family == GlassesLink.FAMILY_HEYCYAN && !GlassesLink.isMicHeartbeatActive()) {
            GlassesLink.setMicHeartbeat(true, "0x59 스트림 수신")
            mainHandler.removeCallbacks(micHeartbeatWatchdog)
            mainHandler.postDelayed(micHeartbeatWatchdog, 500L)
        }
        // 말하는 중(TTS)·생각 중에는 스트림을 쌓지 않는다 — TTS 소리를 안경 마이크가 주워듣고 명령으로 오인식하지 않게.
        val speaking = _phase.value == JarvisState.SPEAKING || _phase.value == JarvisState.THINKING || replyStreamActive
        if (speaking) return
        val packets = ArrayList<ByteArray>()
        var i = 0
        while (i + GLASSES_PACKET_BYTES <= payload.size) {
            packets.add(payload.copyOfRange(i, i + GLASSES_PACKET_BYTES))
            i += GLASSES_PACKET_BYTES
        }
        if (packets.isEmpty()) return
        synchronized(glassesPacketLock) {
            for (p in packets) {
                if (glassesPackets.size >= GLASSES_MAX_QUEUED_PACKETS) glassesPackets.removeFirst()
                glassesPackets.addLast(now to p)
            }
        }
        // 0x57 / 0x41 07 시도에 대한 응답(0x59 도착) 기록
        val triedAt = glassesMicStartTriedAt
        if (triedAt > 0L && now - triedAt <= GLASSES_MIC_START_WAIT_MS + 500L) {
            val label = if (glassesMicStartFamily == GlassesLink.FAMILY_EYEVUE) "EyeVue 0x57" else "HeyCyan 0x41 02 01 07"
            appendDiary("[안경 마이크] $label 전송 → 스트림 수신 (0x59, ${now - triedAt}ms 뒤)")
            cancelGlassesMicStartWait()
            glassesMicStartTriedAt = 0L
        }
        if (powerSaveStandby) {
            mainHandler.post { if (powerSaveStandby) wakeFromPowerSaveByGlasses(now) }
        } else if (!glassesMicActive && !isCommandCapturing && _phase.value == JarvisState.WAKE_LISTENING && !micYielded) {
            // 폰 마이크로 듣던 중 안경 스트림이 열렸다 — 폰 마이크를 끄고 안경 마이크로 바꾼다.
            mainHandler.post {
                if (_isRunning.value && !powerSaveStandby && !glassesMicActive && !isCommandCapturing &&
                    _phase.value == JarvisState.WAKE_LISTENING && glassesStreamFresh()
                ) {
                    appendDiary("[안경 마이크] 0x59 스트림 수신 — 폰 마이크 끄고 안경 마이크로 듣기 전환")
                    stopWakeWordService()
                    startAmbientListening()
                }
            }
        }
    }

    private fun clearGlassesPackets() {
        synchronized(glassesPacketLock) { glassesPackets.clear() }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * VOICE_RECOGNITION(AGC가 붙어 있어 원거리 발화에 유리)을 먼저 쓰고, 안 되면 MIC로 떨어진다.
     */
    private fun createAudioRecord(): AudioRecord? {
        if (!hasMicPermission()) return null
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val bufBytes = maxOf(minBuf * 2, CAPTURE_SAMPLES * 2 * 4)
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

    /** AGC는 켜고(멀리서 말한 작은 소리를 끌어올림), 노이즈 억제는 끈다(원거리 음성까지 깎아 먹는다). */
    private fun createAgc(record: AudioRecord): AutomaticGainControl? = try {
        AutomaticGainControl.create(record.audioSessionId)?.also { it.enabled = true }
    } catch (_: Exception) {
        null
    }

    private fun createNoiseSuppressor(record: AudioRecord, enable: Boolean): NoiseSuppressor? = try {
        NoiseSuppressor.create(record.audioSessionId)?.also { it.enabled = enable }
    } catch (_: Exception) {
        null
    }

    /**
     * 마이크에서 100ms씩 읽어 프리게인(민감도별 배율)을 곱하고 Vosk에 넣는다.
     * 음량(RMS)이 너무 작으면 민감도별 게이트로 걸러 낸다 — '멀리'는 게이트 없이 전부 넣는다.
     */
    private fun captureLoop(
        recognition: Recognizer,
        input: PcmInput,
        sensitivity: MicSensitivity,
        agcEffect: AutomaticGainControl?,
        nsEffect: NoiseSuppressor?,
        running: java.util.concurrent.atomic.AtomicBoolean
    ) {
        val samples = ShortArray(CAPTURE_SAMPLES)
        val bytes = ByteArray(CAPTURE_SAMPLES * 2)
        val gain = sensitivity.gain
        val gate = sensitivity.gateRms
        var lastLevelAt = 0L
        var quietFrames = 100
        try {
            while (running.get()) {
                val read = input.read(samples, samples.size)
                if (read <= 0) {
                    if (read < 0) break
                    continue
                }
                var sumSquares = 0.0
                var maxAbs = 0
                for (i in 0 until read) {
                    var v = samples[i].toInt()
                    if (gain != 1.0f) v = (v * gain).toInt().coerceIn(-32768, 32767)
                    samples[i] = v.toShort()
                    sumSquares += (v * v).toDouble()
                    val abs = if (v < 0) -v else v
                    if (abs > maxAbs) maxAbs = abs
                }
                val levelNow = System.currentTimeMillis()
                if (levelNow - lastLevelAt >= 100L) {
                    lastLevelAt = levelNow
                    val normalized = (maxAbs / 32768f).coerceIn(0f, 1f)
                    mainHandler.post { _inputLevel.value = normalized }
                }
                val rms = Math.sqrt(sumSquares / read)
                // 0.4.0 버그 수정: 예전엔 조용한 구간을 아예 버렸다(continue). 그러면 Vosk가 '말이 끝났다'는 걸
                // 영영 못 알아채서, 받아쓴 글이 끝없이 이어 붙고 호출어·명령이 뒤엉켰다.
                // 이제는 조용한 구간을 '무음(0)'으로 바꿔 그대로 넣어 준다.
                val silent = rms < gate
                // 범블비 모드용: 최근 소리를 링버퍼에 담고, 조용하다가 말이 시작된 지점을 표시해 둔다.
                val quiet = rms < maxOf(gate, CLIP_VAD_RMS)
                if (quiet) {
                    quietFrames++
                } else {
                    if (quietFrames >= 6) voiceRing.utteranceStart = voiceRing.position()
                    quietFrames = 0
                }
                voiceRing.write(samples, read)
                for (i in 0 until read) {
                    val v = if (silent) 0 else samples[i].toInt()
                    bytes[i * 2] = (v and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                }
                val finished = recognition.acceptWaveForm(bytes, read * 2)
                val json = if (finished) recognition.result else recognition.partialResult
                // 0.4.0 버그 수정: 상태(듣기/명령/말하기)는 메인 스레드에서만 바꾼다.
                // 예전엔 마이크 스레드에서 바로 바꿔서, 가끔 호출어를 듣고도 대답을 안 하는 경합이 생겼다.
                mainHandler.post {
                    if (running.get()) handleCaptureJson(json, finished)
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                mainHandler.post { appendDiary("마이크 입력 오류: ${e.message}") }
            }
        } finally {
            val unexpectedStop = running.get()
            running.set(false)
            try {
                agcEffect?.release()
            } catch (_: Exception) {
            }
            try {
                nsEffect?.release()
            } catch (_: Exception) {
            }
            try {
                recognition.close()
            } catch (_: Exception) {
            }
            val wasGlasses = input is GlassesPcmInput
            try {
                input.close()
            } catch (_: Exception) {
            }
            if (captureFlag === running) {
                audioRecord = null
                captureFlag = null
                if (wasGlasses) glassesMicActive = false
            }
            mainHandler.post { _inputLevel.value = 0f }
            // 누가 멈추라고 하지 않았는데 끝났으면(오류·안경 스트림 종료 등) 1초 뒤 스스로 다시 살아난다.
            if (unexpectedStop && _isRunning.value && !micYielded && !isGoogleHandoffActive()) {
                mainHandler.postDelayed({
                    if (_isRunning.value && !micYielded && !isGoogleHandoffActive()) {
                        if (isCommandCapturing) {
                            if (wasGlasses) restartCaptureWithPhoneMicAfterGlassesEnd()
                        } else if (!powerSaveStandby) {
                            startAmbientListening()
                        }
                    }
                }, 1000L)
            }
        }
    }

    // ==================================================================
    // 0.5.1 Gemini Transcribe Live 1 (gemini-transcribe-live-1) 실시간 경로
    //   · 16kHz mono PCM 100ms(1,600샘플=3,200바이트) 청크를 WebSocket으로 보낸다.
    //   · 로컬 RMS 게이트: 조용한 구간은 보내지 않는다(무음 데이터·무료 한도 절약, 오호출 방지).
    //     말이 시작되면 직전 0.5초 프리롤부터, 발화가 끝나면 1.0초 테일 무음을 보낸 뒤 audioStreamEnd.
    //   · 60초 넘게 조용하면 서버 무활동(120초) 종료를 막기 위해 100ms 무음만 보낸다.
    //   · 호출어는 '자비스·쟈비스·피크라·피클아·피클라' — final 즉시, interim은 같은 문구 연속 2회.
    //     "자비스 오늘 날씨 어때"처럼 호출어 뒤에 말이 이어지면 그 뒤를 명령으로 나눠 처리한다.
    //   · 재연결·시작 빈틈(geminiReady=false)에는 같은 마이크 PCM을 오프라인 Vosk가 인라인으로 이어받는다.
    //   · 받아쓴 원문은 저장·기록하지 않는다(호출어 매칭 뒤 메모리에서 버린다).
    // ==================================================================

    /** Gemini Live 경로를 연다. 고정 민감도 값을 쓰는 Vosk와 같은 AGC·소음 억제를 적용한다. */
    private fun startGeminiLiveListening(): Boolean {
        val key = JarvisPrefs.getApiKey(this)
        if (key.isBlank()) {
            // 키가 사라졌으면 라우터를 다시 통해 오프라인으로 듣는다.
            startAmbientListening()
            return false
        }
        val sensitivity = JarvisPrefs.getSensitivity(this)
        val opened = openVoiceInput(sensitivity) ?: return false
        val flag = AtomicBoolean(true)
        audioRecord = opened.record
        captureFlag = flag
        geminiRunning = true
        geminiReady = false
        resetGeminiInterimWake()
        _phase.value = JarvisState.WAKE_LISTENING
        _sttEngineLabel.value = "Gemini Transcribe Live 1 (실시간)"
        _geminiLiveStatus.value = "연결 중…"
        val client = GeminiLiveSttClient(key, geminiLiveListener)
        geminiClient = client
        client.start()
        captureThread = Thread(
            { geminiCaptureLoop(client, opened.input, sensitivity, opened.agc, opened.ns, flag) },
            "jarvis-gemini-mic"
        ).apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
        return true
    }

    /** Gemini Live 클라이언트 콜백(메인 스레드). 연결 상태를 갱신하고 인식 결과를 처리한다. */
    private val geminiLiveListener = object : GeminiLiveSttClient.Listener {
        override fun onConnecting(reconnectCount: Int) {
            geminiReady = false
            geminiReconnectCount = reconnectCount
            _geminiLiveStatus.value = if (reconnectCount > 0) "재연결 중… (#$reconnectCount)" else "연결 중…"
        }

        override fun onReady(resumed: Boolean, reconnectCount: Int) {
            geminiReady = true
            geminiReconnectCount = reconnectCount
            resetGeminiInterimWake()
            _geminiLiveStatus.value = "연결됨" + (if (resumed) " (세션 재개)" else "") + " · 재연결 ${reconnectCount}회"
            if (sttDegraded) {
                sttDegraded = false
                appendDiary("[받아쓰기] 정상 복귀 — Gemini Transcribe Live 1 연결됨 (재연결 ${reconnectCount}회)")
            }
        }

        override fun onGoAway(timeLeft: String?) {
            val left = timeLeft?.takeIf { it.isNotBlank() }?.let { " · 남은 시간 $it" } ?: ""
            _geminiLiveStatus.value = "곧 재연결 (goAway$left)"
        }

        override fun onInterim(text: String) {
            if (_isRunning.value) handleGeminiTranscript(text, isFinal = false)
        }

        override fun onFinal(text: String) {
            if (_isRunning.value) handleGeminiTranscript(text, isFinal = true)
        }

        override fun onFailure(reason: String, retryInMs: Long?, reconnectCount: Int) {
            geminiReady = false
            geminiReconnectCount = reconnectCount
            val safe = GeminiLiveSttClient.maskKey(reason).take(140)
            _geminiLiveStatus.value = "연결 오류: $safe (#$reconnectCount/${GeminiLiveSttClient.MAX_CONSECUTIVE_FAILURES}" +
                (if (retryInMs != null) ", ${retryInMs / 1000}초 뒤 재시도" else "") + ")"
            logSttFailure(
                "연결 실패 #$reconnectCount — $safe" +
                    (if (retryInMs != null) " · ${retryInMs / 1000}초 뒤 재시도" else "")
            )
        }

        override fun onGivingUp(reason: String, reconnectCount: Int) {
            val safe = GeminiLiveSttClient.maskKey(reason).take(140)
            geminiFallbackReason = safe
            geminiFallbackUntil = System.currentTimeMillis() + GEMINI_FALLBACK_RETRY_MS
            logSttFailure(
                "Gemini Live 연결 실패 — 오프라인 Vosk로 전환 (${GEMINI_FALLBACK_RETRY_MS / 1000}초 뒤 다시 시도) · $safe",
                immediate = true
            )
            _geminiLiveStatus.value = "오프라인 폴백 (연결 실패: $safe)"
            // 캐처 루프를 내리고 300ms 뒤 라우터로 다시 듣는다(지금은 Vosk 폴백).
            stopWakeWordService()
            mainHandler.removeCallbacks(geminiRetryRunnable)
            mainHandler.postDelayed(geminiRetryRunnable, GEMINI_FALLBACK_RETRY_MS)
            mainHandler.postDelayed({
                if (_isRunning.value && !isCommandCapturing && !micYielded && !isGoogleHandoffActive()) {
                    startAmbientListening()
                }
            }, 300L)
        }

        override fun onNote(note: String) {
            val safe = GeminiLiveSttClient.maskKey(note).take(120)
            _geminiLiveStatus.value = safe
            if (safe.contains("실패") || safe.contains("오류")) {
                logSttFailure("참고 — $safe")
            }
        }
    }

    // ---- 0.6.2: 받아쓰기(Gemini Transcribe Live 1) 실패·한도 로그 — 진단 로그 복사에 포함된다 ----
    private var sttDegraded = false
    private var lastSttFailLogAt = 0L
    private var lastSttFailLogReason = ""
    private var sttFailLogSuppressed = 0

    /** 실패 사유(HTTP 코드·429·서버 오류 코드·사유)를 "[받아쓰기]"로 시스템 기록에 남긴다(같은 사유 20초에 1줄). */
    private fun logSttFailure(message: String, immediate: Boolean = false) {
        sttDegraded = true
        val now = System.currentTimeMillis()
        if (!immediate && lastSttFailLogReason == message && now - lastSttFailLogAt < 20_000L) {
            sttFailLogSuppressed++
            return
        }
        val extra = if (sttFailLogSuppressed > 0) " · 그동안 ${sttFailLogSuppressed}회 더 실패" else ""
        sttFailLogSuppressed = 0
        lastSttFailLogAt = now
        lastSttFailLogReason = message
        appendDiary("[받아쓰기] 실패: $message$extra")
    }

    /** 60초 뒤 Gemini Live를 다시 시도한다(그동안은 오프라인 Vosk로 듣는다). */
    private val geminiRetryRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!_isRunning.value) return
            if (JarvisPrefs.getSttEngine(this@JarvisService) != JarvisPrefs.STT_ENGINE_AUTO ||
                JarvisPrefs.getApiKey(this@JarvisService).isBlank() ||
                !hasNetworkConnection()
            ) {
                mainHandler.postDelayed(this, GEMINI_FALLBACK_RETRY_MS)
                return
            }
            geminiFallbackUntil = 0L
            geminiFallbackReason = ""
            if (isCommandCapturing || micYielded || isGoogleHandoffActive() ||
                _phase.value == JarvisState.THINKING || _phase.value == JarvisState.SPEAKING
            ) {
                mainHandler.postDelayed(this, GEMINI_FALLBACK_RETRY_MS)
                return
            }
            startAmbientListening()
        }
    }

    /**
     * Gemini Live 오디오 캐처 루프 — 20ms 프레임을 모아 100ms 덩어리로 보낸다.
     * 게이트·프리롤·테일·audioStreamEnd·60초 무음 킵얼라이브는 위 주석의 전략을 따른다.
     */
    private fun geminiCaptureLoop(
        client: GeminiLiveSttClient,
        input: PcmInput,
        sensitivity: MicSensitivity,
        agcEffect: AutomaticGainControl?,
        nsEffect: NoiseSuppressor?,
        running: java.util.concurrent.atomic.AtomicBoolean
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
        var maxAbsChunk = 0
        var streaming = false
        var tailChunksLeft = 0
        var lastSentAt = 0L
        var lastLevelAt = 0L
        var quietFrames = 100
        // 재연결·시작 빈틈 폴백: Gemini가 준비되기 전까지 같은 PCM을 오프라인 Vosk가 계속 받는다.
        var fallbackRecognizer: Recognizer? = null
        val fallbackBytes = ByteArray(GEMINI_FRAME_SAMPLES * 2)
        val gain = sensitivity.gain
        val gate = sensitivity.gateRms
        try {
            while (running.get() && _isRunning.value) {
                val read = input.read(frame, frame.size)
                if (read <= 0) {
                    if (read < 0) break
                    continue
                }
                val nowMs = System.currentTimeMillis()
                var sumSq = 0.0
                var maxAbs = 0
                for (i in 0 until read) {
                    val v = frame[i].toDouble()
                    sumSq += v * v
                    val s = frame[i].toInt()
                    val abs = if (s < 0) -s else s
                    if (abs > maxAbs) maxAbs = abs
                    frameBytes[i * 2] = (s and 0xFF).toByte()
                    frameBytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                }
                // 범블비 클립용 링버퍼 — Vosk 루프와 같은 규칙
                val rms = Math.sqrt(sumSq / read)
                val quiet = rms < maxOf(gate, CLIP_VAD_RMS)
                if (quiet) {
                    quietFrames++
                } else {
                    if (quietFrames >= 6) voiceRing.utteranceStart = voiceRing.position()
                    quietFrames = 0
                }
                voiceRing.write(frame, read)
                // ---- 재연결·시작 빈틈 폴백: Gemini가 준비되지 않았으면 오프라인 Vosk가 호출어를 받는다 ----
                if (!client.isReady()) {
                    val model = voskModel
                    if (model != null) {
                        if (fallbackRecognizer == null) {
                            fallbackRecognizer = try {
                                Recognizer(model, SAMPLE_RATE.toFloat()).also { it.setWords(true) }
                            } catch (_: Exception) {
                                null
                            }
                        }
                        val rec = fallbackRecognizer
                        if (rec != null) {
                            val silent = rms < gate
                            for (i in 0 until read) {
                                var v = frame[i].toInt()
                                if (gain != 1.0f) v = (v * gain).toInt().coerceIn(-32768, 32767)
                                if (silent) v = 0
                                fallbackBytes[i * 2] = (v and 0xFF).toByte()
                                fallbackBytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                            }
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
                            mainHandler.post {
                                if (running.get()) handleCaptureJson(json, finished)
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
                }
                val dst = chunkFill * GEMINI_FRAME_SAMPLES * 2
                if (dst + read * 2 <= chunkBytes.size) {
                    System.arraycopy(frameBytes, 0, chunkBytes, dst, read * 2)
                }
                sumSqChunk += sumSq
                chunkSamples += read
                if (maxAbs > maxAbsChunk) maxAbsChunk = maxAbs
                chunkFill++
                if (chunkFill < GEMINI_CHUNK_FRAMES) continue
                // ---- 100ms 덩어리 완성 ----
                if (nowMs - lastLevelAt >= 100L) {
                    lastLevelAt = nowMs
                    val normalized = (maxAbsChunk / 32768f).coerceIn(0f, 1f)
                    mainHandler.post { _inputLevel.value = normalized }
                }
                val chunkRms = if (chunkSamples > 0) Math.sqrt(sumSqChunk / chunkSamples) else 0.0
                val speech = chunkRms >= GEMINI_AUDIO_GATE_RMS
                chunkFill = 0
                sumSqChunk = 0.0
                chunkSamples = 0
                maxAbsChunk = 0
                if (!streaming) {
                    if (speech) {
                        // 말 시작 — 직전 0.5초 프리롤(조용한 구간)을 먼저 보내 첫 음절이 잘리지 않게 한다.
                        for (k in 0 until prerollCount) {
                            val idx = (prerollHead - prerollCount + k + GEMINI_PREROLL_CHUNKS * 2) % GEMINI_PREROLL_CHUNKS
                            if (client.sendAudio(preroll[idx])) lastSentAt = nowMs
                        }
                        prerollCount = 0
                        if (client.sendAudio(chunkBytes)) lastSentAt = nowMs
                        streaming = true
                        tailChunksLeft = GEMINI_TAIL_CHUNKS
                    } else {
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
            if (running.get()) {
                mainHandler.post { appendDiary("마이크 입력 오류: ${e.message}") }
            }
        } finally {
            val unexpectedStop = running.get()
            running.set(false)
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
            }
            try {
                agcEffect?.release()
            } catch (_: Exception) {
            }
            try {
                nsEffect?.release()
            } catch (_: Exception) {
            }
            val wasGlasses = input is GlassesPcmInput
            try {
                input.close()
            } catch (_: Exception) {
            }
            if (captureFlag === running) {
                audioRecord = null
                captureFlag = null
                if (wasGlasses) glassesMicActive = false
            }
            mainHandler.post { _inputLevel.value = 0f }
            // 누가 멈추라고 하지 않았는데 끝났으면(오류·안경 스트림 종료 등) 1초 뒤 스스로 다시 살아난다.
            if (unexpectedStop && _isRunning.value && !micYielded && !isGoogleHandoffActive()) {
                mainHandler.postDelayed({
                    if (_isRunning.value && !micYielded && !isGoogleHandoffActive()) {
                        if (isCommandCapturing) {
                            if (wasGlasses) restartCaptureWithPhoneMicAfterGlassesEnd()
                        } else if (!powerSaveStandby) {
                            startAmbientListening()
                        }
                    }
                }, 1000L)
            }
        }
    }

    /** 발동 직후 interim 확인 상태를 비운다. */
    private fun resetGeminiInterimWake() {
        geminiInterimWakeKey = null
        geminiInterimWakeCount = 0
        geminiInterimWakeAt = 0L
    }

    /** interim(실시간) 호출어 후보 — 같은 문구가 연속 [GeminiWakeMatcher.INTERIM_CONFIRM_COUNT]회 확인돼야 발동. */
    private fun confirmGeminiInterimWake(compact: String, now: Long): Boolean {
        val same = geminiInterimWakeKey == compact &&
            now - geminiInterimWakeAt <= GeminiWakeMatcher.INTERIM_CONFIRM_WINDOW_MS
        geminiInterimWakeCount = if (same) geminiInterimWakeCount + 1 else 1
        geminiInterimWakeKey = compact
        geminiInterimWakeAt = now
        if (geminiInterimWakeCount >= GeminiWakeMatcher.INTERIM_CONFIRM_COUNT) {
            resetGeminiInterimWake()
            return true
        }
        return false
    }

    /** "헤이 구글"·"오케이 구글"(띄어쓰기 무시) — 들리면 구글 어시스턴트에 마이크를 양보한다. */
    private fun containsGoogleHotwordLoose(text: String): Boolean {
        if (GOOGLE_HOTWORDS.any { text.contains(it) }) return true
        val compact = text.replace(WHITESPACE_REGEX, "")
        return GOOGLE_HOTWORDS.any { compact.contains(it.replace(" ", "")) }
    }

    /** Gemini Live가 호출어를 확인했다 — '띵' 소리와 함께 명령 받기 시작(이번 턴은 실시간 받아쓰기). */
    private fun wakeFromGeminiLive() {
        beginCommandCapture(fromGeminiLive = true)
    }

    /**
     * Gemini Transcribe Live 1이 받아 적은 말을 처리한다(원문은 메모리 매칭에만 쓰고 저장·기록하지 않는다).
     *  · 호출어는 공백·양끝 구두점을 지운 전체 문장이 '자비스·쟈비스·피크라·피클아·피클라'일 때만:
     *    final(확정)은 즉시, interim(실시간)은 같은 문구가 연속 2회일 때만 발동한다.
     *  · "자비스 오늘 날씨 어때"처럼 호출어로 시작하고 말이 이어지면 그 뒤를 명령으로 쓴다.
     *  · 호출어 확인 뒤 명령 턴에서는 interim은 적응형 말 끝 대기(650/900/1800ms)로 조기 실행, final은 즉시 확정한다.
     */
    private fun handleGeminiTranscript(text: String, isFinal: Boolean) {
        if (!_isRunning.value) return
        val clean = text.trim()
        if (clean.isEmpty()) return
        val compact = GeminiWakeMatcher.normalize(clean)
        if (compact.isEmpty()) return
        val now = System.currentTimeMillis()

        if (!isCommandCapturing) {
            if (containsGoogleHotwordLoose(clean)) {
                pauseForGoogleAssistant()
                return
            }
            if (GeminiWakeMatcher.isWakeOnly(compact)) {
                if (isFinal) {
                    resetGeminiInterimWake()
                    wakeFromGeminiLive()
                } else if (confirmGeminiInterimWake(compact, now)) {
                    wakeFromGeminiLive()
                }
                return
            }
            val rest = GeminiWakeMatcher.splitWakePrefix(clean)
            if (rest != null) {
                if (rest.isEmpty()) {
                    // 호출어만 다시 들린 interim(예: "자비스") — 카운트는 위에서 처리됐다.
                    if (!isFinal) resetGeminiInterimWake()
                    return
                }
                // "자비스 오늘 날씨 어때" — 호출어 뒤 명령이 바로 이어진 한 문장
                val usable = rest.length >= 2 || END_SILENCE_CLEAR_COMMAND_WORDS.contains(rest)
                if (isFinal) {
                    resetGeminiInterimWake()
                    wakeFromGeminiLive()
                    if (usable) submitCommand(rest) else noteCommandPartial(rest)
                } else if (usable) {
                    resetGeminiInterimWake()
                    wakeFromGeminiLive()
                    noteCommandPartial(rest)
                }
                return
            }
            // 호출어가 아닌 interim은 연속 확인을 끊고 버린다(메모리에서 바로 폐기).
            if (!isFinal) {
                resetGeminiInterimWake()
                return
            }
            resetGeminiInterimWake()
            if (compact.length >= 2 && !NOISE_WORDS.contains(compact)) {
                // 주변에 들린 말 — "먼저 말 걸기"가 쓰는 2분 메모리 버퍼에만 남긴다(디스크·로그·일기 저장 없음).
                if (JarvisPrefs.getReaction(this) != AmbientReaction.OFF) {
                    rememberAmbient(clean)
                    if (compact.length >= AMBIENT_MIN_EVENT_CHARS) onAmbientEvent(TRIGGER_SOUND)
                }
            }
            // '호출어 없이 대답'을 직접 켠 경우에만 말 전체를 명령으로 본다.
            if (!JarvisPrefs.isWakeWordRequired(this) && compact.length >= 2) {
                isCommandCapturing = true
                wakeWordConfirmed = true
                turnFromGeminiLive = true
                submitCommand(clean, viaWakeWord = false)
            }
            return
        }

        // ---- 호출어 확인 뒤: 명령을 받는 중 ----
        if (!wakeWordConfirmed || commandSubmittedThisTurn) return
        val prefixed = GeminiWakeMatcher.splitWakePrefix(clean)
        if (prefixed != null && prefixed.isEmpty()) {
            // 호출어만 다시 들린 것 — 명령이 아니다.
            return
        }
        val command = prefixed ?: clean
        if (command.isEmpty()) return
        if (command.length < 2 && !END_SILENCE_CLEAR_COMMAND_WORDS.contains(command)) return
        if (NOISE_WORDS.contains(GeminiWakeMatcher.normalize(command))) return
        turnFromGeminiLive = true
        if (isFinal) {
            submitCommand(command)
        } else {
            noteCommandPartial(command)
        }
    }

    /** Vosk 결과를 기존 호출어·주변인식 로직으로 넘긴다(예전 리스너와 동일한 순서). */
    private fun handleCaptureJson(json: String?, isFinal: Boolean) {
        if (!isFinal) {
            checkWakeWord(json, isFinal = false)
            return
        }
        val heard = heardText(json, isFinal = true)
        lastFinalConf = averageConfidence(json)
        if (!isCommandCapturing && isLikelyRealSpeech(heard, lastFinalConf, strict = true)) {
            rememberAmbient(heard)
            if (!containsWakeWord(heard) && heard.length >= AMBIENT_MIN_EVENT_CHARS) {
                onAmbientEvent(TRIGGER_SOUND)
            }
        }
        checkWakeWord(json, isFinal = true)
    }

    // ---------- 0.4.5 잡음 거르기 ----------

    /** 마지막 확정 결과의 평균 단어 확신도(0~1). 모르면 -1. */
    private var lastFinalConf = -1.0

    private fun averageConfidence(json: String?): Double = try {
        val arr = JSONObject(json ?: "").optJSONArray("result")
        if (arr == null || arr.length() == 0) {
            -1.0
        } else {
            var sum = 0.0
            for (i in 0 until arr.length()) sum += arr.optJSONObject(i)?.optDouble("conf", 1.0) ?: 1.0
            sum / arr.length()
        }
    } catch (_: Exception) {
        -1.0
    }

    /**
     * 진짜 사람 말인지, 잡음을 말로 착각한 건지 거른다.
     * 오프라인 인식은 조용한 방의 선풍기·이불 소리를 "이다", "다", "C", "[3]"처럼 받아 적는다.
     * strict=true(호출어 없이 들린 말)는 더 엄격하게: 한글 4글자 이상 + 확신도 높음.
     */
    private fun isLikelyRealSpeech(text: String, conf: Double, strict: Boolean): Boolean {
        val compact = text.replace(" ", "")
        if (END_SILENCE_CLEAR_COMMAND_WORDS.contains(compact)) return true
        val hangul = compact.count { it in '가'..'힣' }
        if (hangul < 2) return false
        if (NOISE_WORDS.contains(compact)) return false
        if (strict && hangul < 4) return false
        if (conf >= 0.0 && conf < (if (strict) 0.75 else 0.55)) return false
        return true
    }

    private fun stopWakeWordService() {
        captureFlag?.set(false)
        captureFlag = null
        // 0.5.1: Gemini Live 스트림도 함께 내린다(Vosk·Gemini 둘 중 돌고 있는 쪽을 모두 정리).
        val client = geminiClient
        geminiClient = null
        geminiRunning = false
        geminiReady = false
        try {
            client?.stop()
        } catch (_: Exception) {
        }
        val record = audioRecord
        audioRecord = null
        if (record != null) {
            try {
                record.stop()
            } catch (_: Exception) {
            }
        }
        captureThread?.interrupt()
        captureThread = null
    }

    private fun resumeWakeWordListening() {
        isCommandCapturing = false
        wakeWordConfirmed = false
        wakeUtteranceOpen = false
        turnFromGeminiLive = false
        resetGeminiInterimWake()
        clearPendingPartialCommand()
        commandSubmittedThisTurn = false
        replyStreamActive = false
        replySentenceBuffer.setLength(0)
        dropSpeechQueue()
        if (_isRunning.value) {
            startAmbientListening()
        }
    }

    /** 주변에서 들린 말 한 마디를 최근 2분 버퍼에 쌓아 둔다. */
    private fun rememberAmbient(text: String) {
        val clean = text.trim()
        if (clean.length < 2) return
        synchronized(ambientLines) {
            if (ambientLines.lastOrNull()?.text == clean) return
            val now = System.currentTimeMillis()
            ambientLines.add(AmbientLine(now, clean))
            while (ambientLines.isNotEmpty() && now - ambientLines.first().at > AMBIENT_WINDOW_MS) {
                ambientLines.removeAt(0)
            }
            while (ambientLines.size > AMBIENT_MAX_LINES) {
                ambientLines.removeAt(0)
            }
        }
    }

    /** 최근 2분간 주변에서 들린 말. 자비스가 "지금 들리는 것"으로 쓴다. */
    private fun ambientTranscript(): String = synchronized(ambientLines) {
        ambientLines.joinToString("\n") { "- ${it.text}" }
    }

    // (예전: org.vosk.android.SpeechService가 마이크를 직접 열고 리스너로 알려 주었지만,
    //  프리게인·입력 음량·오디오 소스 제어를 위해 위 captureLoop로 대체했다.)

    /** Vosk 결과 JSON에서 텍스트만 꺼낸다. */
    private fun heardText(jsonStr: String?, isFinal: Boolean): String {
        if (jsonStr.isNullOrBlank()) return ""
        return try {
            val obj = JSONObject(jsonStr)
            obj.optString(if (isFinal) "text" else "partial", "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 호출어와 명령을 모두 Vosk 하나로 처리한다.
     * (Android SpeechRecognizer를 쓰면 시스템 마이크 효과음이 나고 오디오 포커스를 뺏어 유튜브가 멈춤다.)
     * "자비스"가 들리면 [isCommandCapturing]을 켜고, 이어서 들리는 발화를 그대로 명령으로 쓴다.
     */
    private fun checkWakeWord(jsonStr: String?, isFinal: Boolean) {
        if (jsonStr.isNullOrBlank() || !_isRunning.value) return
        val text = heardText(jsonStr, isFinal)
        if (text.isEmpty()) return

        if (!isCommandCapturing && containsGoogleHotword(text)) {
            // "헤이 구글" · "오케이 구글"이면 자비스는 2분간 마이크를 비켜준다.
            pauseForGoogleAssistant()
            return
        }

        if (isCommandCapturing) {
            // 명령을 기다리는 중: 이어서 들린 말을 명령으로 쓴다.
            // 확정 결과(isFinal)는 Vosk가 말이 끝난 뒤 1.5~2초나 늦게 준다.
            // 그래서 확정 전 조각(partial)이 말 끝 대기(적응형, 기본 0.9초) 동안 안 바뀌면 그것으로 바로 실행한다.
            if (!wakeWordConfirmed) return
            var command = stripWakeWord(text)
            if (wakeUtteranceOpen && !containsWakeWord(text)) {
                // 0.4.1 버그 수정: Vosk가 처음엔 '자비스'로 들었다가 나중에 같은 말을 '젠킨스'처럼 다른 단어로
                // 고쳐 적는 경우가 있다. 그러면 그 엉뚱한 단어가 명령으로 들어가 자비스가 이상한 대답을 했다.
                // 호출어를 말한 그 발화 안에서는 첫 단어를 호출어로 보고 버린다.
                val words = text.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
                command = if (words.size <= 1) "" else words.drop(1).joinToString(" ")
            }
            if (isFinal) wakeUtteranceOpen = false
            if (command.isEmpty()) return
            // 호출어 뒤에 잡음("다", "이다")만 붙어 온 경우는 버리고 진짜 말을 계속 기다린다.
            if (!geminiSttReady() && !isLikelyRealSpeech(command, if (isFinal) lastFinalConf else -1.0, strict = false)) return
            if (isFinal) {
                submitCommand(command)
            } else {
                noteCommandPartial(command)
            }
            return
        }

        val wakeIndex = findWakeWord(text)
        if (wakeIndex < 0) {
            // 호출어가 없는 발화는 여기서 끝난다(응답·TTS·주변 반응 모두 하지 않음).
            // '호출어 없이 대답'을 직접 켠 경우에만 말 전체를 명령으로 본다.
            if (JarvisPrefs.isWakeWordRequired(this) || !isFinal) return
            if (!isLikelyRealSpeech(text, lastFinalConf, strict = true)) return
            submitCommand(text, viaWakeWord = false)
            return
        }

        val rest = stripWakeWord(text)
        beginCommandCapture()
        // "자비스 오늘 날씨 어때"처럼 한 번에 말한 경우는 남은 말을 바로 명령으로 쓴다.
        if (rest.length >= 2 || END_SILENCE_CLEAR_COMMAND_WORDS.contains(rest)) {
            if (isFinal) submitCommand(rest) else noteCommandPartial(rest)
        }
    }

    /**
     * 명령 문장에 남아 있는 호출어("자비스" 등)를 떼어 낸다.
     * Vosk는 같은 발화를 통째로 돌려주므로, 그대로 보내면 명령에 호출어가 섞인다.
     */
    private fun stripWakeWord(text: String): String {
        // 호출어 '뒤'에 이어진 말만 명령으로 쓴다(앞에 섞인 주변 잡담은 버린다).
        val last = WAKE_WORD_REGEX.findAll(text).lastOrNull()
        val after = if (last != null) text.substring(last.range.last + 1) else text
        return after
            .replace(WAKE_WORD_REGEX, " ")
            .replace(WAKE_TAIL_REGEX, "")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    /** 발화 안에서 호출어 위치를 찾는다. 없으면 -1. Vosk 소형 모델의 오인식을 몇 가지 허용한다. */
    private fun findWakeWord(text: String): Int =
        WAKE_WORD_REGEX.find(text)?.range?.first ?: -1

    private fun containsWakeWord(text: String): Boolean = findWakeWord(text) >= 0

    /** 호출어만 듣고 명령을 기다리기 시작한다. [COMMAND_TIMEOUT_MS] 동안 말이 없으면 조용히 복귀. */
    private fun beginCommandCapture(fromGeminiLive: Boolean = false, playTone: Boolean = true) {
        if (isCommandCapturing) return
        isCommandCapturing = true
        wakeWordConfirmed = true
        // Vosk는 호출어를 다른 단어로 고쳐 적는 경우가 있어 같은 발화의 첫 단어를 버리는데,
        // Gemini Live가 깨운 턴은 다음 발화가 곧 명령이므로 그 규칙을 끈다.
        wakeUtteranceOpen = !fromGeminiLive
        // 0.5.1: 이번 턴 말을 Gemini Live가 이미 받아 적었는지 — 그러면 REST 받아쓰기를 한 번 더 하지 않는다.
        turnFromGeminiLive = fromGeminiLive
        // 0.5.0: 호출어를 듣자마자 '띵'이 들리도록 다른 준비보다 먼저 소리를 낸다.
        // 0.5.2: 안경 0x59로 깨어난 턴은 이미 깨움 효과음(띵동)을 냈으므로 '띵'을 겹쳐 내지 않는다.
        if (playTone) playWakeTone()
        // 0.4.8: 이 지점부터의 목소리를 Gemini에게 받아쓰게 하려고 위치를 기억한다(호출어 포함 — 받아쓸 때 뺀다).
        wakeStartSample = voiceRing.utteranceStart.takeIf { it >= 0 && voiceRing.position() - it < SAMPLE_RATE * 6L }
            ?: (voiceRing.position() - SAMPLE_RATE * 2L).coerceAtLeast(0L)
        // 0.4.8 눈은 필요할 때만: 부르는 순간 카메라에게 '지금 한 장' 부탁(말하는 동안 사진이 도착).
        VisionFrameStore.requestFresh()
        pendingPartialCommand = ""
        commandSubmittedThisTurn = false
        _phase.value = JarvisState.COMMAND_LISTENING
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        mainHandler.postDelayed(commandTimeoutRunnable, COMMAND_TIMEOUT_MS)
    }

    /**
     * 확정 전에 들린 명령 조각을 기억해 두고, 적응형 말 끝 대기 타이머를 다시 건다.
     * 말이 더 붙어 조각이 바뀌면 타이머를 다시 잡고, 조용해지면 그 조각으로 명령을 실행한다.
     * 같은 조각이 반복돼 들어올 때는 타이머를 늦추지 않는다(말이 실제로 이어질 때만 리셋).
     */
    private fun noteCommandPartial(text: String) {
        if (commandSubmittedThisTurn) return
        val clean = text.trim()
        // 한 글자 메아리는 거르되, "켜"·"꺼" 같은 짧은 명령은 바로 대기 타이머를 건다.
        if (clean.length < 2 && !END_SILENCE_CLEAR_COMMAND_WORDS.contains(clean)) return
        if (clean == pendingPartialCommand) return
        pendingPartialCommand = clean
        val (waitMs, reason) = decideEndSilence(clean)
        mainHandler.removeCallbacks(commandPartialRunnable)
        mainHandler.postDelayed(commandPartialRunnable, waitMs)
        // (0.4.0: 말 끝 대기 기록은 기억을 밀어내서 더 이상 일기에 남기지 않는다. 이유: $reason)
    }

    /**
     * 0.3.7 적응형 말 끝 대기 — 마지막으로 들린 명령 조각을 보고 자비스가 스스로 대기 시간을 정한다.
     * 목표는 이 피클 앱(음성 통화)에서 쟈비스가 대답하는 리듬과 같은 느낌이다.
     * - 연결어·추임새·미완결 어미로 끝나면 말이 이어질 것 같아 길게(1800ms)
     * - "자비스 켜"처럼 짧고 명확히 끝난 명령이면 짧게(650ms)
     * - 그 외에는 기본 900ms. 안전장치로 대기 시간은 최대 2500ms를 넘지 않는다.
     */
    private fun decideEndSilence(text: String): Pair<Long, String> {
        val normalized = text.trim().trimEnd('.', ',', '!', '?', '~', '…', ' ')
        val (rawMs, reason) = when {
            endsWithUnfinishedWord(normalized) -> COMMAND_PARTIAL_SILENCE_CONTINUE_MS to "연결어"
            isClearShortCommand(normalized) -> COMMAND_PARTIAL_SILENCE_SHORT_MS to "완결"
            else -> COMMAND_PARTIAL_SILENCE_MS to "기본"
        }
        val ms = rawMs.coerceAtMost(COMMAND_PARTIAL_SILENCE_MAX_MS)
        return ms to reason
    }

    /** 말이 이어질 것 같은 끝 — 마지막 단어가 연결어·추임새이거나 어미가 미완결("~는데", "~고" 등)일 때. */
    private fun endsWithUnfinishedWord(text: String): Boolean {
        if (text.isEmpty()) return false
        val lastWord = text.substringAfterLast(' ')
        if (END_SILENCE_CONTINUATION_WORDS.contains(lastWord)) return true
        return END_SILENCE_UNFINISHED_ENDINGS.any { text.endsWith(it) }
    }

    /** "자비스 켜", "자비스 꺼", "알려줘", "뭐야"처럼 짧고 명확히 끝난 명령인지. */
    private fun isClearShortCommand(text: String): Boolean {
        if (text.isEmpty() || text.length > CLEAR_COMMAND_MAX_CHARS) return false
        val lastWord = text.substringAfterLast(' ')
        return END_SILENCE_CLEAR_COMMAND_WORDS.contains(text) ||
            END_SILENCE_CLEAR_COMMAND_WORDS.contains(lastWord)
    }

    /** 명령 조각과 타이머를 지운다(다시 듣기로 돌아갈 때, 다른 명령을 실행할 때). */
    private fun clearPendingPartialCommand() {
        pendingPartialCommand = ""
        mainHandler.removeCallbacks(commandPartialRunnable)
    }

    private val commandPartialRunnable = Runnable {
        // 호출어가 확인된 턴에서만 조기 전송한다(안 불렀는데 대답하는 경로를 막는다).
        if (_isRunning.value && isCommandCapturing && wakeWordConfirmed && !commandSubmittedThisTurn) {
            val pending = pendingPartialCommand
            if (pending.isNotEmpty()) {
                // 확정 결과를 기다리지 않고 바로 실행 — Vosk의 1.5~2초 꼬리를 없앤다.
                submitCommand(pending)
            }
        }
    }

    /** 들린 명령을 처리한다. 처리가 끝나면 TTS 완료 시점에 다시 듣기로 돌아온다. */
    private fun submitCommand(text: String, viaWakeWord: Boolean = true) {
        // 0.5.2: 안경 마이크·호출어가 함께 들어온 경우 맨 앞의 "헤이사이언"은 떼어 낸다.
        val command = stripGlassesWakePhrase(text.trim())
        if (command.isEmpty()) {
            if (text.isNotBlank() && isGlassesWakeOnly(text)) clearPendingPartialCommand()
            return
        }
        // 호출어 없이 들어온 명령은 '호출어 없이 대답'을 직접 켠 경우에만 실행한다.
        if (viaWakeWord && !wakeWordConfirmed) return
        // 말 끝 대기만큼 조용해져 먼저 실행한 뒤 Vosk가 늦게 보내 오는 확정 결과는 무시한다(같은 말 두 번 방지).
        if (commandSubmittedThisTurn) return
        commandSubmittedThisTurn = true
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        clearPendingPartialCommand()
        isCommandCapturing = true
        // 0.5.2 '같이 보자' / '그만 보자' — 일반 대화 경로보다 먼저 처리한다.
        if (handleShareVoiceCommand(command)) return
        _phase.value = JarvisState.THINKING
        if (viaWakeWord && !turnFromGeminiLive && geminiSttReady()) {
            transcribeAndHandle(command) // 목소리를 먼저 잘라 간 다음
            playFiller(command) // 맞장구로 받아쓰기·생각하는 틈을 메운다
        } else {
            playFiller(command)
            handleUserUtterance(command)
        }
    }

    // ---------- 0.4.9 맞장구: 사람은 말 끝나고 0.2초 안에 반응한다 ----------

    /** 맞장구가 나가 있고 진짜 대답을 기다리는 중. 이 동안엔 듣기로 돌아가지 않는다. */
    private var fillerHold = false

    /** 이번 대답의 감정 톤(<톤:...>). */
    private var currentReplyTone: String? = null

    /** 이번 턴에 나간 맞장구(대답이 같은 말로 시작하지 않게 프롬프트에 알려 준다). */
    private var lastFillerText: String? = null

    /** 연속으로 맞장구한 횟수(연달아 세 번은 안 한다). */
    private var fillerStreak = 0

    /** 맞장구 뒤에 대답이 끝내 안 오면(오류 등) 20초 뒤 풀어 준다. */
    private val fillerHoldTimeout = Runnable {
        if (fillerHold) {
            fillerHold = false
            resumeIfSpeechDone()
        }
    }

    private fun fillerNote(): String {
        val f = lastFillerText ?: return ""
        return "\n\n[방금 너는 사용자 말이 끝나자마자 '$f' 하고 짧게 먼저 반응했어. 그 말로 다시 시작하지 말고 바로 이어서 말해.]"
    }

    private fun fillerKind(text: String): String {
        val t = text.replace(" ", "")
        return when {
            listOf("힘들", "피곤", "짜증", "우울", "속상", "아파", "슬퍼", "망했", "지친").any { t.contains(it) } -> "sympathy"
            listOf("대박", "했어!", "됐어", "합격", "성공", "최고", "신나").any { t.contains(it) } -> "excited"
            t.endsWith("?") || listOf("뭐", "어떻게", "왜", "언제", "어디", "몇", "알려", "설명", "풀어").any { t.contains(it) } -> "think"
            else -> "ack"
        }
    }

    private fun playFiller(userText: String) {
        lastFillerText = null
        if (!JarvisPrefs.isFillers(this) || !canSpeak() || !_isRunning.value) return
        // 밸런스: 맞장구도 너무 자주 하면 오히려 기계 같다.
        // 힘든 얘기·좋은 소식엔 자주, 질문엔 가끔, 그냥 말엔 드물게. 방금 했으면 이번엔 더 아낀다.
        val kind = fillerKind(userText)
        var chance = when (kind) {
            "sympathy", "excited" -> 0.8
            "think" -> 0.55
            else -> 0.3
        }
        if (fillerStreak >= 1) chance *= 0.5
        if (fillerStreak >= 2) chance = 0.0
        if (Math.random() >= chance) {
            fillerStreak = 0
            return
        }
        fillerStreak++
        val text = FillerVoices.text(_personality.value, kind)
        val id = newUtteranceId(UTTERANCE_REPLY_PREFIX)
        lastUtteranceId = id
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        stopWakeWordService()
        _phase.value = JarvisState.SPEAKING
        fillerHold = true
        lastFillerText = text
        mainHandler.removeCallbacks(fillerHoldTimeout)
        mainHandler.postDelayed(fillerHoldTimeout, 20_000L)
        val natural = useNaturalVoice()
        val pcm = if (natural) FillerVoices.cached(this, _personality.value, kind) else null
        val queued = when {
            pcm != null -> {
                tts?.stop()
                naturalVoice().speakPcm(pcm, id, flush = true)
                true
            }
            natural -> {
                // 0.6.2: 맞장구도 처음 한 번은 Gemini 목소리로 합성해 저장한다(다음부터는 요청 0회로 캐시 재생).
                tts?.stop()
                val mode = _personality.value
                naturalVoice().speak(
                    JarvisPrefs.getApiKey(this),
                    text,
                    naturalStyle(mode),
                    id,
                    true,
                    onPcm = { bytes -> FillerVoices.save(this, mode, text, bytes) },
                    quick = true
                )
                true
            }
            else -> speakOut(text, true, id)
        }
        if (queued) noteSpeechQueued(text) else fillerHold = false
    }

    // ---------- 0.4.8 Gemini 받아쓰기 ----------
    // 폰 안의 작은 인식기(Vosk)는 '자비스' 호출어만 듣고, 그 뒤 실제 말은 녹음해서 Gemini가 받아쓴다.
    // 차 소음·선풍기 소리 속에서도 훨씬 정확하다(대신 받아쓰기에 1초 안팎 더 걸린다).

    private var wakeStartSample = -1L

    private fun geminiSttReady(): Boolean =
        JarvisPrefs.isGeminiStt(this) && JarvisPrefs.getApiKey(this).isNotBlank()

    private fun transcribeAndHandle(voskText: String) {
        val pcm = voiceRing.snapshotFrom(wakeStartSample, maxSeconds = 15)
        val apiKey = JarvisPrefs.getApiKey(this)
        val model = JarvisPrefs.getModel(this)
        serviceScope.launch {
            val heard = if (pcm != null && pcm.size > SAMPLE_RATE / 2) {
                GeminiClient.transcribe(apiKey, model, VoiceClipStore.wavBytes(pcm)).getOrNull()
            } else {
                null
            }
            if (!_isRunning.value) return@launch
            val text = heard?.takeIf { it.isNotBlank() }
                ?: voskText.takeIf { isLikelyRealSpeech(it, -1.0, strict = false) }
            if (text == null) {
                appendDiary("말소리를 못 알아들었어요(잡음만 들림)")
                fillerHold = false
                resumeIfSpeechDone()
                if (pendingSpeech == 0) resumeWakeWordListening()
                return@launch
            }
            handleUserUtterance(text)
        }
    }

    private val commandTimeoutRunnable = Runnable {
        if (_isRunning.value && _phase.value == JarvisState.COMMAND_LISTENING &&
            wakeWordConfirmed && !commandSubmittedThisTurn && pendingPartialCommand.isNotBlank() &&
            (turnFromGeminiLive || geminiSttReady())
        ) {
            // 시끄러워서 말 끝을 못 잡았어도, 호출어 뒤 소리를 Gemini에게 맡겨 본다.
            submitCommand(pendingPartialCommand, viaWakeWord = true)
            return@Runnable
        }
        if (_isRunning.value && _phase.value == JarvisState.COMMAND_LISTENING) {
            isCommandCapturing = false
            wakeWordConfirmed = false
            turnFromGeminiLive = false
            clearPendingPartialCommand()
            commandSubmittedThisTurn = false
            _phase.value = JarvisState.WAKE_LISTENING
        }
    }

    private fun isCrisisUtterance(text: String): Boolean {
        val keywords = listOf("자살", "죽고 싶", "죽고싶", "자해", "극단적 선택", "살고 싶지")
        return keywords.any { text.contains(it) }
    }

    /** 이번 턴에 사용자가 "기억해"라고 했는지. 그러면 장기 기억을 바로 갱신한다. */
    private var lastUserAskedToRemember = false

    /** 대화가 몇 번 쌓일 때마다(또는 "기억해"라고 하면 바로) 장기 기억 메모를 정리한다. 실패해도 조용히. */
    private fun updateLongTermMemory(force: Boolean) {
        val apiKey = JarvisPrefs.getApiKey(this)
        if (apiKey.isBlank()) return
        val model = JarvisPrefs.getModel(this)
        serviceScope.launch {
            LongTermMemory.maybeUpdate(apiKey, model, force)
        }
    }

    private fun handleUserUtterance(userText: String) {
        _phase.value = JarvisState.THINKING
        if (lastProactiveAt > 0L && System.currentTimeMillis() - lastProactiveAt < 2 * 60_000L) {
            lastProactiveAnswered = true
        }
        lastUserAskedToRemember = (userText.contains("기억해") || userText.contains("기억 해") ||
            userText.contains("기억하자") || userText.contains("잊지 마") || userText.contains("저장해")) &&
            !isSaveClipCommand(userText)
        val userClip = captureUserClip(userText)
        lastUserTextForClip = userText
        // 0.4.7 친밀도: 같이 보낸 시간만큼 조금씩 가까워진다.
        Intimacy.onUserTurn(this)?.let { up -> appendDiary("우리 사이가 '${up.label}'(으)로 가까워졌어요") }
        // 지난 대화는 이번 발화를 넣기 전에 챙긴다(같은 말이 두 번 들어가지 않도록).
        val memory = recentTurns(MEMORY_TURNS_FOR_PROMPT)
        appendDiary("나: $userText", DiaryEntry.ROLE_USER)
        noteInteraction()

        if (isCrisisUtterance(userText)) {
            val safeMsg = "야, 지금 많이 힘든 거 알겠어. 혼자 버티지 말고 자살예방상담전화 109에 꼭 연락해 줘."
            appendDiary("자비스: $safeMsg", DiaryEntry.ROLE_JARVIS)
            speakReply(safeMsg)
            return
        }

        val apiKey = JarvisPrefs.getApiKey(this)
        val model = JarvisPrefs.getModel(this)
        // 0.5.2: '같이 보자' 공유 중이면 질문 시점의 가장 최신 안경 프레임을 쓴다(공유 중 0.35초마다 갱신).
        val liveShare = GlassesLivePreview.status.value.state == ShareState.STREAMING
        val visionFrame = if (liveShare) {
            VisionFrameStore.latestFrame(4_000L) ?: VisionFrameStore.latestFrame()
        } else {
            VisionFrameStore.latestFrame()
        }
        if (visionFrame != null) {
            appendDiary("${visionFrame.source} 화면 한 장 함께 봄" + if (liveShare) " (실시간 공유)" else "")
        }
        val sysPrompt = buildSystemPrompt(
            context = this,
            mode = _personality.value,
            hasMemory = memory.isNotEmpty(),
            canSee = visionFrame != null,
            liveShare = liveShare && visionFrame != null
        ) + fillerNote()

        // 0.4.3 순간 기억: 대답과 따로, 지금이 기억할 만한 순간인지 뒤에서 판단해 사진과 함께 저장한다.
        val explicitRemember = lastUserAskedToRemember
        val recentContext = memory.takeLast(4).joinToString("\n") { turn ->
            (if (turn.role == "model") "자비스: " else "사용자: ") + turn.text
        }
        serviceScope.launch {
            val outcome = MomentMemory.judgeAndSave(
                context = this@JarvisService,
                apiKey = apiKey,
                model = model,
                userText = userText,
                recentContext = recentContext,
                frame = visionFrame,
                force = explicitRemember
            )
            val saved = outcome.moment
            if (saved != null) {
                appendDiary("순간 기억: ${saved.note}" + (saved.place?.let { " ($it)" } ?: ""))
                Intimacy.onShared(this@JarvisService, 3)?.let { up -> appendDiary("우리 사이가 '${up.label}'(으)로 가까워졌어요") }
            }
            // 범블비 모드: 다시 들으면 같이 웃을 한마디면 영빈 목소리 그대로 남겨 둔다.
            if (outcome.funny && userClip != null && clipsEnabled()) {
                val clip = VoiceClipStore.save(this@JarvisService, userClip, userText, auto = true)
                if (clip != null) {
                    appendDiary("목소리 클립 저장(자동): \"${clip.text}\"")
                    Intimacy.onShared(this@JarvisService, 5)
                }
            }
        }

        serviceScope.launch {
            beginStreamingReply()
            // 문장이 완성되는 즉시 말한다 — 다 받을 때까지 기다리지 않는 것이 0.3.6의 핵심.
            val result = GeminiClient.askStream(
                apiKey = apiKey,
                model = model,
                systemInstruction = sysPrompt,
                userText = userText,
                history = memory,
                imageJpeg = visionFrame?.jpeg
            ) { delta ->
                // 청크는 IO 스레드에서 온다. 문장 자르기·TTS는 메인이 다룬다.
                mainHandler.post { appendReplyChunk(delta) }
            }
            result.onSuccess { fullReply ->
                mainHandler.post { finishStreamingReply(fullReply) }
            }.onFailure { err ->
                mainHandler.post { failStreamingReply(err) }
            }
        }
    }

    // ---------- 스트리밍 답을 문장 단위로 바로 말하기 ----------

    /** 스트리밍으로 받은 이번 답 전체(일기/기억에 한 번만 저장한다). */
    private val replyFullText = StringBuilder()

    /** 아직 문장 경계가 오지 않아 말하지 못한 자투리. */
    private val replySentenceBuffer = StringBuilder()

    /** Gemini가 아직 답을 흘려 주는 중인지. true인 동안은 듣기로 돌아가지 않는다. */
    private var replyStreamActive = false

    /** 이번 답에서 첫 문장을 이미 큐에 넣었는지(첫 문장만 QUEUE_FLUSH로 큐를 비우고 시작). */
    private var replySpeechStarted = false

    /** 0.6.2: 자연 목소리 문장 묶음 — 문장마다 Gemini TTS를 부르면 무료 한도가 금세 바닥나서, 모아서 1~2번 요청으로 보낸다. */
    private val naturalBatch = StringBuilder()
    private var naturalBatchFlushScheduled = false
    private val naturalFlushRunnable = Runnable { flushNaturalBatch() }

    /** TTS 큐에 들어가 아직 끝나지 않은 발화 수. */
    private var pendingSpeech = 0

    /** 큐에 남은 말이 모두 끝날 것으로 보는 데 걸리는 시간(안전장치용 누적 추정). */
    private var speechEtaMs = 0L

    /** 마지막으로 큐에 넣은 발화 ID. 이 발화가 끝났을 때만 듣기로 돌아간다. */
    @Volatile
    private var lastUtteranceId = ""

    private var utteranceSeq = 0L

    private fun newUtteranceId(prefix: String): String {
        utteranceSeq++
        return "$prefix${System.currentTimeMillis()}_$utteranceSeq"
    }

    private fun beginStreamingReply() {
        replyStreamActive = true
        replyFullText.setLength(0)
        replySentenceBuffer.setLength(0)
        clearNaturalBatch()
        // 0.6.2: 이번 말(턴)에서는 한도로 건너뛰었던 것과 상관없이 다시 자연 목소리를 시도한다.
        naturalVoiceInstance?.beginTurn()
        // 0.4.9: 맞장구("응", "음~")가 먼저 나가 있으면, 대답 첫 문장이 그걸 끊지 않고 뒤에 이어 붙는다.
        replySpeechStarted = fillerHold
        fillerHold = false
        mainHandler.removeCallbacks(fillerHoldTimeout)
        currentReplyTone = null
        _phase.value = JarvisState.THINKING
    }

    private fun appendReplyChunk(delta: String) {
        if (!_isRunning.value || !replyStreamActive) return
        replyFullText.append(delta)
        replySentenceBuffer.append(delta)
        flushReadySentences(force = false)
    }

    /** 쌓인 글에서 끝난 문장만 골라 바로 재생한다(남은 자투리는 다음 청크를 기다린다). */
    private fun flushReadySentences(force: Boolean) {
        while (true) {
            val sentence = takeReadySentence(force) ?: return
            speakSentence(sentence)
        }
    }

    /**
     * 버퍼 맨 앞에서 문장 하나를 잘라 낸다.
     * 문장 경계가 와도 3자 미만이면 다음 문장과 합쳐서 말한다(토막 소리 방지).
     */
    private fun takeReadySentence(force: Boolean): String? {
        val buffer = replySentenceBuffer
        if (buffer.isEmpty()) return null
        var from = 0
        while (from < buffer.length) {
            var cutAt = -1
            for (separator in SENTENCE_SEPARATORS) {
                val idx = buffer.indexOf(separator, from)
                if (idx < 0) continue
                val cut = idx + separator.length
                if (cutAt < 0 || cut < cutAt) cutAt = cut
            }
            if (cutAt < 0) break
            val candidate = buffer.substring(0, cutAt).trim()
            if (candidate.length >= MIN_SENTENCE_CHARS) {
                buffer.delete(0, cutAt)
                return candidate
            }
            from = cutAt
        }
        if (!force) return null
        val rest = buffer.toString().trim()
        buffer.setLength(0)
        return rest.ifEmpty { null }
    }

    /** 문장 하나를 TTS 큐에 넣는다. 첫 문장은 큐를 비우고 바로, 이후 문장은 뒤에 이어 붙인다. */
    private fun speakSentence(rawSentence: String) {
        if (!_isRunning.value) return
        if (currentReplyTone == null) {
            currentReplyTone = TONE_TAG_REGEX.find(replyFullText)?.groupValues?.get(1)
        }
        val clean = cleanReplyText(rawSentence)
        if (clean.isBlank()) return
        if (!canSpeak()) return
        if (useNaturalVoice()) {
            // 0.6.2: 문장마다 Gemini TTS를 부르면 무료 한도(소문으로 하루 10회 수준)가 대답 한두 번에 찬다.
            // 그래서 첫 문장은 잠깐(0.9초) 기다렸다가, 짧은 대답이면 전체를 한 번에 보내고,
            // 길어서 대답이 더 오면 앞부분을 먼저 보낸 뒤 나머지를 다시 모아 한 번에 보낸다.
            if (naturalBatch.isNotEmpty()) naturalBatch.append(' ')
            naturalBatch.append(clean)
            if (naturalBatch.length >= NATURAL_BATCH_MAX_CHARS) {
                flushNaturalBatch()
            } else if (!naturalBatchFlushScheduled) {
                naturalBatchFlushScheduled = true
                val holdMs = if (replySpeechStarted) NATURAL_NEXT_HOLD_MS else NATURAL_FIRST_HOLD_MS
                mainHandler.postDelayed(naturalFlushRunnable, holdMs)
            }
            return
        }
        // 폰 기본 목소리(설정 꺼짐·한도 대기·폰 TTS만 가능): 문장 하나씩 바로바로 말한다.
        val flush = !replySpeechStarted
        if (!replySpeechStarted) {
            // 첫 문장: 자비스 목소리를 다시 주워듣지 않도록 마이크를 끄고 곧바로 말한다.
            replySpeechStarted = true
            mainHandler.removeCallbacks(commandTimeoutRunnable)
            stopWakeWordService()
            isCommandCapturing = true
            _phase.value = JarvisState.SPEAKING
        }
        val utteranceId = newUtteranceId(UTTERANCE_REPLY_PREFIX)
        lastUtteranceId = utteranceId
        if (speakOut(clean, flush, utteranceId)) {
            noteSpeechQueued(clean)
        }
    }

    /** 모아 둔 문장을 한 번에 내보낸다(자연 목소리, 한도 대기 중이면 speakOut이 폰 목소리로 대신한다). */
    private fun flushNaturalBatch() {
        mainHandler.removeCallbacks(naturalFlushRunnable)
        naturalBatchFlushScheduled = false
        val text = naturalBatch.toString().trim()
        naturalBatch.setLength(0)
        if (text.isEmpty()) return
        if (!_isRunning.value) return
        if (!canSpeak()) return
        val flush = !replySpeechStarted
        if (!replySpeechStarted) {
            replySpeechStarted = true
            mainHandler.removeCallbacks(commandTimeoutRunnable)
            stopWakeWordService()
            isCommandCapturing = true
            _phase.value = JarvisState.SPEAKING
        }
        val utteranceId = newUtteranceId(UTTERANCE_REPLY_PREFIX)
        lastUtteranceId = utteranceId
        if (speakOut(text, flush, utteranceId)) {
            noteSpeechQueued(text)
        }
    }

    private fun clearNaturalBatch() {
        naturalBatch.setLength(0)
        naturalBatchFlushScheduled = false
        mainHandler.removeCallbacks(naturalFlushRunnable)
    }

    // ---------- 0.4.2 자연스러운 목소리(Gemini TTS) ----------

    private var naturalVoiceInstance: NaturalVoice? = null
    private var lastNaturalSkipLogAt = 0L

    private fun naturalVoice(): NaturalVoice = naturalVoiceInstance ?: NaturalVoice(object : NaturalVoice.Listener {
        override fun onStart(utteranceId: String) {
            mainHandler.post { if (_isRunning.value) _phase.value = JarvisState.SPEAKING }
        }

        override fun onDone(utteranceId: String) {
            mainHandler.post { onSpeechFinished(utteranceId) }
        }

        override fun onFailed(utteranceId: String, text: String) {
            // 0.6.2 영빈님 확정: 폰 기본 TTS(기계 목소리)로 넘어가지 않는다.
            // 자연 목소리를 못 만들면 그 문장(답)은 건너뛰고, 다음 말에서 다시 시도한다.
            mainHandler.post {
                val now = System.currentTimeMillis()
                if (_isRunning.value && now - lastNaturalSkipLogAt > 10_000L) {
                    lastNaturalSkipLogAt = now
                    appendDiary(
                        "[자연 목소리] 소리 없이 건너뜀 — 폰 목소리로 대신하지 않음" +
                            (if (text.isNotBlank()) " (\"${text.take(18)}…\")" else "")
                    )
                }
                onSpeechFinished(utteranceId)
            }
        }
    }).also { naturalVoiceInstance = it }

    /**
     * 지금 자연 음성(Gemini TTS)으로 말할지. 설정이 켜져 있고 키가 있으면 항상 자연 음성이다
     * (0.6.2: 한도에 걸렸다고 폰 기본 목소리로 바꾸지 않는다 — 그 문장을 건너뛰고 다음 말에서 다시 시도).
     */
    private fun useNaturalVoice(): Boolean {
        if (!JarvisPrefs.isNaturalVoice(this)) return false
        // 0.6.3: 엣지 무료 목소리는 API 키 없이 돈다. 키가 필요한 엔진일 때만 키를 본다.
        val e = naturalVoice().engine
        return !e.needsApiKey || JarvisPrefs.getApiKey(this).isNotBlank()
    }

    /**
     * 0.6.3: 자연 목소리 스타일. 설정에서 고른 엣지 목소리(SunHi/InJoon/Hyunsu)는 성격과 무관하게 고정이고,
     * 성격은 말투·프롬프트로만 쓰인다. 말 속도 설정만 엣지 rate(%)로 옮긴다.
     */
    private fun naturalStyle(mode: JarvisPersonality, tone: String? = null): NaturalVoice.VoiceStyle {
        val base = NaturalVoice.styleFor(mode, tone)
        val pct = (Math.round((JarvisPrefs.getSpeechSpeed(this).rate - 1f) * 100f / 5f) * 5).coerceIn(-20, 45)
        val rate = (if (pct >= 0) "+" else "") + "$pct%"
        return base.copy(edgeVoice = JarvisPrefs.getEdgeVoice(this).id, rate = rate, pitch = "+0Hz")
    }

    /** 어떤 목소리로든 말할 수 있는지. */
    private fun canSpeak(): Boolean = useNaturalVoice() || (ttsReady && tts != null)

    /** 말 한 마디를 내보낸다. 자연 음성이 되면 그걸로, 안 되면 폰 기본 목소리로. 큐에 들어갔으면 true. */
    private fun speakOut(text: String, flush: Boolean, utteranceId: String): Boolean {
        if (useNaturalVoice()) {
            if (flush) tts?.stop()
            naturalVoice().speak(
                JarvisPrefs.getApiKey(this),
                text,
                naturalStyle(_personality.value, currentReplyTone),
                utteranceId,
                flush
            )
            return true
        }
        val engine = tts ?: return false
        if (!ttsReady) return false
        if (flush) naturalVoiceInstance?.stop()
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        return engine.speak(text, mode, null, utteranceId) == TextToSpeech.SUCCESS
    }

    /** 말하던 걸 모두 멈춘다(두 목소리 모두). */
    private fun stopAllSpeech() {
        clearNaturalBatch()
        tts?.stop()
        naturalVoiceInstance?.stop()
    }

    /** 큐에 말이 남아 있는 동안은 듣기로 돌아가지 않도록 세고, 안전장치 시각을 다시 잡는다. */
    private fun noteSpeechQueued(text: String) {
        pendingSpeech++
        speechEtaMs += 1_200L + text.length * 130L + (if (naturalVoiceInstance != null) 6_000L else 0L)
        mainHandler.removeCallbacks(speechWatchdogRunnable)
        mainHandler.postDelayed(speechWatchdogRunnable, speechEtaMs + 3_000L)
    }

    /** 큐 상태를 비운다(다시 듣기로 돌아갈 때, 새 답을 시작할 때). */
    private fun dropSpeechQueue() {
        clearNaturalBatch()
        pendingSpeech = 0
        speechEtaMs = 0L
        lastUtteranceId = ""
        mainHandler.removeCallbacks(speechWatchdogRunnable)
    }

    /**
     * TTS가 onDone을 끝내 보내지 않는 기기에서도 자비스가 영영 SPEAKING에 갇히지 않도록 두는 안전장치.
     * 큐가 끝났을 것으로 보이는 시각이 지나면 조용히 다시 듣는다.
     */
    private val speechWatchdogRunnable = Runnable {
        if (_isRunning.value && !replyStreamActive && pendingSpeech > 0) {
            dropSpeechQueue()
            resumeWakeWordListening()
            noteInteraction()
        }
    }

    /** TTS 발화 하나가 끝났다(정상·오류·중단 모두). 큐가 다 비었고 스트리밍도 끝났을 때만 듣기로 돌아간다. */
    private fun onSpeechFinished(utteranceId: String?) {
        if (pendingSpeech > 0) pendingSpeech--
        if (!_isRunning.value) return
        if (fillerHold) return
        // 아직 답이 오는 중이거나 다음 문장이 큐에 남아 있으면 복귀하지 않는다.
        if (replyStreamActive) return
        if (pendingSpeech > 0) return
        // 마지막으로 넣은 발화가 아니면(중간 문장) 여기서 끝내지 않는다.
        if (utteranceId != lastUtteranceId) return
        afterSpeechResume()
    }

    // ---------- 0.4.5 범블비 모드 ----------

    /** 마이크 최근 12초(메모리에만). */
    private val voiceRing = VoiceRing()

    /** 지난번 사용자 발화의 목소리(“방금 거 저장해”용). */
    private var lastUserClip: Pair<ShortArray, String>? = null

    /** 이번 턴 사용자 말(클립을 틀어 달라고 했는지 보려고). */
    private var lastUserTextForClip = ""

    /** 대답이 끝나면 틀 클립. */
    private var pendingClip: VoiceClipStore.Clip? = null
    private var lastClipPlayedAt = 0L

    private fun clipsEnabled(): Boolean = JarvisPrefs.isVoiceClips(this)

    /** 말이 다 끝났을 때: 틀 클립이 있으면 틀고, 그다음 다시 듣는다. */
    private fun afterSpeechResume() {
        lastOwnAudioEndAt = System.currentTimeMillis()
        val clip = pendingClip
        pendingClip = null
        if (clip == null || !_isRunning.value) {
            dropSpeechQueue()
            resumeWakeWordListening()
            noteInteraction()
            return
        }
        lastClipPlayedAt = System.currentTimeMillis()
        _phase.value = JarvisState.SPEAKING
        Thread({
            VoiceClipStore.play(clip)
            mainHandler.post {
                lastOwnAudioEndAt = System.currentTimeMillis()
                dropSpeechQueue()
                resumeWakeWordListening()
                noteInteraction()
            }
        }, "jarvis-clip").start()
    }

    private fun isSaveClipCommand(text: String): Boolean {
        val t = text.replace(" ", "")
        return (t.contains("방금") || t.contains("아까") || t.contains("그말") || t.contains("그거")) &&
            (t.contains("저장") || t.contains("녹음") || t.contains("남겨"))
    }

    private fun userAskedToPlayClip(text: String): Boolean {
        val t = text.replace(" ", "")
        return t.contains("틀어") || t.contains("들려줘") || t.contains("재생")
    }

    /** 이번 사용자 발화 처리 전에: 목소리를 잘라 두고, "방금 거 저장해"면 지난 발화를 저장한다. */
    private fun captureUserClip(userText: String): ShortArray? {
        if (!clipsEnabled()) return null
        val clip = voiceRing.snapshotUtterance()
        val previous = lastUserClip
        lastUserClip = clip?.let { it to userText }
        if (isSaveClipCommand(userText) && previous != null) {
            val saved = VoiceClipStore.save(this, previous.first, previous.second, auto = false)
            if (saved != null) appendDiary("목소리 클립 저장: \"${saved.text}\"")
        }
        return clip
    }

    /** 대답에 붙은 [CLIP:id]를 찾아 대답 뒤에 틀도록 예약한다(너무 자주는 안 틀게). */
    private fun scheduleClipFrom(reply: String, userText: String) {
        if (!clipsEnabled()) return
        val id = CLIP_TAG_REGEX.find(reply)?.groupValues?.get(1) ?: return
        val clip = VoiceClipStore.find(id) ?: return
        val asked = userAskedToPlayClip(userText)
        if (!asked && System.currentTimeMillis() - lastClipPlayedAt < CLIP_MIN_GAP_MS) return
        pendingClip = clip
    }

    /** 스트리밍이 끝났을 때: 남은 마지막 문장을 이어 말하고, 전체 답은 일기에 한 번만 남긴다. */
    private fun finishStreamingReply(fullReply: String) {
        if (!_isRunning.value) return
        replyStreamActive = false
        flushReadySentences(force = true)
        // 0.6.2: 대답이 끝났으면 모아 둔 문장을 기다리지 않고 바로 한 번에 보낸다.
        flushNaturalBatch()
        val complete = replyFullText.toString().ifBlank { fullReply }
        val clean = cleanReplyText(complete)
        if (clean.isBlank() && PASS_TAG_REGEX.containsMatchIn(complete)) {
            // 0.4.9 대답 안 하는 것도 대답: 맞장구만 하고(또는 조용히) 넘긴다.
            appendDiary("(굳이 대답할 말이 아니라 들어만 줬어요)")
            resumeIfSpeechDone()
            return
        }
        if (clean.isBlank()) {
            failStreamingReply(IllegalStateException("빈 응답 수신"))
            return
        }
        appendDiary("자비스: $clean", DiaryEntry.ROLE_JARVIS)
        scheduleClipFrom(complete, lastUserTextForClip)
        updateLongTermMemory(force = lastUserAskedToRemember)
        if (!canSpeak()) {
            dropSpeechQueue()
            resumeWakeWordListening()
            noteInteraction()
            return
        }
        resumeIfSpeechDone()
    }

    /**
     * 스트리밍 도중 오류. 이미 말한 문장은 살리고 남은 조각만 마저 말한다.
     * 아직 한 마디도 못 했으면 지금 연결이 안 좋다는 말로 대신한다.
     */
    private fun failStreamingReply(error: Throwable) {
        if (!_isRunning.value) return
        replyStreamActive = false
        appendDiary("응답 오류: ${error.message}")
        val partial = cleanReplyText(replyFullText.toString())
        if (partial.isBlank()) {
            replySentenceBuffer.setLength(0)
            speakReply(friendlyErrorLine(error))
            return
        }
        flushReadySentences(force = true)
        flushNaturalBatch()
        appendDiary("자비스: $partial", DiaryEntry.ROLE_JARVIS)
        resumeIfSpeechDone()
    }

    /** 오류 종류에 맞춰, 무엇을 하면 되는지 친구 말투로 알려 준다. */
    private fun friendlyErrorLine(error: Throwable): String {
        val msg = error.message.orEmpty()
        return when {
            msg.contains("API 키가 비어") -> "아직 내 두뇌 키가 없어. 앱 열어서 API 키 한 번만 넣어 줘."
            msg.contains("HTTP 429") -> "오늘 수다를 너무 떨었나 봐. 조금만 쉬었다가 다시 불러 줘."
            msg.contains("API_KEY_INVALID") || msg.contains("API key not valid") ||
                msg.contains("HTTP 401") || msg.contains("HTTP 403") ->
                "API 키가 안 맞는 것 같아. 앱에서 키 한 번만 확인해 줘."
            else -> CONNECTION_FALLBACK_LINE
        }
    }

    /** 스트리밍도 끝났고 큐도 비었으면 듣기로 돌아간다. 남은 말이 있으면 그 발화가 끝날 때까지 기다린다. */
    private fun resumeIfSpeechDone() {
        if (!_isRunning.value) return
        if (fillerHold) return
        if (replyStreamActive) return
        if (pendingSpeech > 0) return
        afterSpeechResume()
    }

    /**
     * Gemini가 쓴 답을 소리 내어 읽기 좋은 말로 다듬는다.
     * 마크다운, 이모지, ㅋㅋ, (웃음) 같은 지문이 TTS에서 "별표", "웃는 얼굴"처럼 읽히지 않도록.
     */
    private fun cleanReplyText(reply: String): String {
        var text = reply.replace(CLIP_TAG_REGEX, " ")
            .replace(TONE_TAG_REGEX, " ")
            .replace(PASS_TAG_REGEX, " ")
            .trim()

        // 링크는 글자만 남긴다. TTS가 주소를 읽지 않도록.
        text = text.replace(MARKDOWN_LINK_REGEX, "$1")

        // (웃음), (한숨), (진지) 같은 연기 지문은 지우고, 알맹이 있는 괄호는 풀어서 읽힌다.
        text = PARENTHESIS_REGEX.replace(text) { match ->
            val inner = match.groupValues[1].trim()
            if (isStageDirection(inner)) " " else " $inner "
        }

        text = text
            .replace(SPEAKER_PREFIX_REGEX, "")
            .replace(EMOJI_REGEX, " ")
            .replace(JAMO_LAUGH_REGEX, "하")
            .replace(JAMO_CRY_REGEX, " ")
            .replace(MARKDOWN_SYMBOL_REGEX, " ")
            .replace(BULLET_REGEX, " ")
            .replace(NUMBERING_REGEX, " ")
            .replace(QUOTE_REGEX, "")
            .replace(BRACKET_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        return text
    }

    private fun isStageDirection(inner: String): Boolean {
        if (inner.isEmpty()) return true
        if (inner.length > 8) return false
        if (STAGE_DIRECTION_WORDS.contains(inner)) return true
        return STAGE_DIRECTION_STEMS.any { inner.startsWith(it) }
    }

    /**
     * 기억에서 Gemini에 넘길 지난 대화를 만든다.
     *
     * 성격을 바꾸면 그 이전(다른 성격이던 때)의 자비스 말투가 history로 그대로 들어가
     * Gemini가 예전 말투를 이어서 따라 한다. 그래서 history는 **성격이 바뀐 시점 이후의 대화만**
     * 넣는다. 일기장/기억 목록(MemoryStore)에는 전체가 그대로 남는다.
     */
    private fun recentTurns(limit: Int): List<ChatTurn> {
        val since = JarvisPrefs.getPersonalityChangedAt(this)
        return MemoryStore.recentConversation(limit, since).mapNotNull { entry ->
            val text = entry.note
                .removePrefix("나: ")
                .removePrefix("자비스: ")
                .trim()
            if (text.isEmpty()) return@mapNotNull null
            val role = if (entry.role == DiaryEntry.ROLE_JARVIS) "model" else "user"
            ChatTurn(role, text.take(MAX_TURN_CHARS))
        }
    }

    // ---------- 주변 사건에 반응하기 ----------

    private fun lastInteractionMs(): Long =
        maxOf(lastInteractionAt, JarvisPrefs.getLastInteractionAt(this))

    /** 대화가 오가거나 자비스가 말을 마쳤을 때 호출. 반응 쿨다운의 기준이 된다. */
    private fun noteInteraction() {
        lastInteractionAt = System.currentTimeMillis()
        JarvisPrefs.setLastInteractionAt(this, lastInteractionAt)
    }

    /** 대화 중이라 끼어들면 안 되는 순간인지. */
    private fun isBusyTalking(): Boolean =
        isCommandCapturing ||
            _phase.value == JarvisState.COMMAND_LISTENING ||
            _phase.value == JarvisState.THINKING ||
            _phase.value == JarvisState.SPEAKING

    /**
     * 주변에서 뭔가 일어났을 때(말소리가 들렸거나, 화면이 눈에 띄게 바뀌었을 때)의 입구.
     * 정해진 쿨다운 안이면 그냥 넘기고, 지나면 한 번 판단해 본다.
     * force=true(테스트 버튼)면 쿨다운과 끄기 설정을 무시하고 바로 본다.
     */
    private fun onAmbientEvent(kind: String, force: Boolean = false) {
        if (!_isRunning.value) return
        if (isBusyTalking() || reactionInFlight) return
        if (!force) {
            val level = JarvisPrefs.getReaction(this)
            if (level == AmbientReaction.OFF) return
            // 여러 사람이 주고받는 것처럼 들리면 절대 끼어들지 않는다(옆에 사람이 있을 때 쓰기 위해).
            if (looksLikeGroupConversation()) return
            // 사용자가 폰으로 뭐 하고 있으면(유튜브·음악 재생, 화면 켜고 다른 앱 사용) 끼어들지 않는다.
            if (isMediaPlaying()) return
            if (isPhoneInUse()) return
            val readyAt = maxOf(lastInteractionMs(), lastReactionAt) + level.cooldownMs
            if (System.currentTimeMillis() < readyAt) return
            // 무료 사용량 보호: 한 시간에 판단은 최대 [MAX_JUDGES_PER_HOUR]번(말을 건다는 뜻이 아니라 '살펴본다'는 횟수).
            val now = System.currentTimeMillis()
            synchronized(judgeTimes) {
                judgeTimes.removeAll { now - it > 3_600_000L }
                if (judgeTimes.size >= MAX_JUDGES_PER_HOUR) return
                judgeTimes.add(now)
            }
        }
        reactToAmbient(kind)
    }

    /**
     * 최근 몇 초 안에 여러 마디가 들렸는지. 두 사람이 대화하는 것처럼 보이면 먼저 말을 걸지 않는다.
     * (화자 구분은 못 하므로 횟수·간격으로 거친 판단을 한다.)
     */
    private fun looksLikeGroupConversation(): Boolean = synchronized(ambientLines) {
        val now = System.currentTimeMillis()
        ambientLines.count { now - it.at <= GROUP_TALK_WINDOW_MS } >= 2
    }

    /** 유튜브·음악 등 미디어가 재생 중인지. */
    private fun isMediaPlaying(): Boolean = try {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        am?.isMusicActive == true
    } catch (_: Exception) {
        false
    }

    /** 폰 화면을 켜서 뭐 하고 있는지(자비스 화면을 보고 있지 않은지). */
    private fun isPhoneInUse(): Boolean {
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenOn = power?.isInteractive ?: false
        return screenOn && !isUiVisible
    }

    // ---------- 다른 앱이 마이크를 쓰면 잠시 양보 ----------

    /**
     * 녹음/통화 중인 다른 앱을 감시한다. 활성이면 마이크를 완전히 놓아 주고,
     * 끝나면 자동으로 다시 듣는다. (자비스가 OFF면 절대 다시 켜지 않는다.)
     */
    private fun registerMicYieldWatcher() {
        // AudioRecordingCallback 대신 2초 폴링을 쓴다(기기별 API 차이와 상관없이 동작).
        mainHandler.removeCallbacks(micYieldPollRunnable)
        mainHandler.postDelayed(micYieldPollRunnable, MIC_YIELD_POLL_MS)
    }

    private fun unregisterMicYieldWatcher() {
        mainHandler.removeCallbacks(micYieldPollRunnable)
    }

    private val micYieldPollRunnable = object : Runnable {
        override fun run() {
            updateMicYieldState()
            if (_isRunning.value) mainHandler.postDelayed(this, MIC_YIELD_POLL_MS)
        }
    }

    /** 마이크를 양보한 시각. 다른 앱이 끝났는지 확실히 알 수 없을 때 이 시간이 지나면 한 번 다시 시도한다. */
    private var micYieldedAt = 0L

    /**
     * 0.4.0 버그 수정: 예전엔 '다른 앱 패키지 이름'으로 마이크 경합을 판단했는데, 일반 앱에는 이 이름이
     * 숨겨져 있어서 자비스 자신의 녹음을 다른 앱으로 착각했다. 그래서 2초마다 마이크를 껐다 켰다 하며
     * 호출어를 놓쳤다. 이제는 안드로이드가 알려 주는 "내 녹음이 다른 앱 때문에 막혔는지(silenced)"와
     * 통화 상태만 본다.
     */
    private fun updateMicYieldState() {
        if (!_isRunning.value) return
        val now = System.currentTimeMillis()
        val mediaBusy = isOtherMediaPlaying()
        if (!micYielded) {
            val busy = isInPhoneCall() || isGoogleHandoffActive() || isOurCaptureSilenced() || mediaBusy
            if (busy) {
                micYielded = true
                micYieldedAt = now
                appendDiary(
                    if (mediaBusy) "영상·음악 재생 중 — 끝날 때까지 자비스는 쉬어요"
                    else "다른 앱이 마이크를 쓰는 중 — 잠시 양보합니다"
                )
                stopWakeWordService()
                if (_phase.value == JarvisState.WAKE_LISTENING) _phase.value = JarvisState.IDLE
            }
            return
        }
        val stillBusy = isInPhoneCall() || isGoogleHandoffActive() || mediaBusy ||
            (otherAppsRecording() && now - micYieldedAt < MIC_YIELD_RETRY_MS)
        if (!stillBusy) {
            micYielded = false
            appendDiary("다시 들을게요")
            if (_isRunning.value && !isCommandCapturing) startAmbientListening()
        }
    }

    /** 자비스가 직접 소리를 내는 중이거나 막 끝났는지(내 목소리를 '다른 앱 영상'으로 착각하지 않게). */
    private var lastOwnAudioEndAt = 0L

    private fun isOwnAudioActive(): Boolean =
        _phase.value == JarvisState.SPEAKING || _phase.value == JarvisState.THINKING ||
            replyStreamActive || pendingSpeech > 0 || pendingClip != null ||
            System.currentTimeMillis() - lastOwnAudioEndAt < 4_000L

    /** 0.4.6: 유튜브·음악 같은 다른 앱 소리가 나오는 중인지(설정에서 끌 수 있음). */
    private fun isOtherMediaPlaying(): Boolean =
        JarvisPrefs.isPauseDuringMedia(this) && !isOwnAudioActive() && isMediaPlaying()

    /** 자비스가 연 녹음이 다른 앱(통화·녹음·음성 비서)에 밀려 무음 처리되는 중인지. 안드로이드 10+ */
    private fun isOurCaptureSilenced(): Boolean = try {
        val record = audioRecord
        if (record == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            false
        } else {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val sessionId = record.audioSessionId
            am?.activeRecordingConfigurations?.any { config: AudioRecordingConfiguration ->
                config.clientAudioSessionId == sessionId && config.isClientSilenced
            } ?: false
        }
    } catch (_: Exception) {
        false
    }

    /** 자비스 말고 누군가 녹음 중인지(마이크를 놓아 준 동안 다시 잡아도 될지 볼 때). */
    private fun otherAppsRecording(): Boolean = try {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val mine = audioRecord?.audioSessionId ?: -1
        am?.activeRecordingConfigurations?.any { it.clientAudioSessionId != mine } ?: false
    } catch (_: Exception) {
        false
    }

    /** 전화 통화 중인지(통화 중엔 마이크를 놓아 준다). */
    private fun isInPhoneCall(): Boolean = try {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val mode = am?.mode ?: AudioManager.MODE_NORMAL
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE
        ) {
            true
        } else {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) ==
                PackageManager.PERMISSION_GRANTED
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            granted && tm != null && tm.callState != TelephonyManager.CALL_STATE_IDLE
        }
    } catch (_: Exception) {
        false
    }

    // ---------- "헤이 구글" → 구글 어시스턴트 ----------

    private fun containsGoogleHotword(text: String): Boolean =
        GOOGLE_HOTWORDS.any { text.contains(it) }

    private fun isGoogleHandoffActive(): Boolean =
        System.currentTimeMillis() < googleHandoffUntil

    /**
     * "헤이 구글" · "오케이 구글"이 들리면 구글 어시스턴트/제미나이를 바로 띄우고
     * 자비스는 2분간 마이크를 완전히 놓는다. 2분이 지나고 마이크가 비면 조용히 돌아온다.
     */
    private fun pauseForGoogleAssistant() {
        googleHandoffUntil = System.currentTimeMillis() + GOOGLE_HANDOFF_MS
        micYielded = true
        appendDiary("헤이 구글 감지 — 2분간 마이크 양보")
        stopWakeWordService()
        try {
            val intent = Intent(Intent.ACTION_VOICE_COMMAND)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (_: Exception) {
            // 어시스턴트를 여는 화면이 없는 기기면 창이 뜨지 않을 뿐, 마이크 양보는 그대로 한다.
        }
    }

    /**
     * 지금 보고 듣고 있는 것 + 지난 대화를 Gemini에 넘겨 "한마디"를 받는다.
     * 반응할 거리가 없으면 [SKIP]이 와서 조용히 넘어간다.
     */
    private fun reactToAmbient(kind: String) {
        if (!_isRunning.value || reactionInFlight) return
        reactionInFlight = true
        lastReactionAt = System.currentTimeMillis()

        val memory = recentTurns(MEMORY_TURNS_FOR_PROMPT)
        val apiKey = JarvisPrefs.getApiKey(this)
        if (apiKey.isBlank()) {
            reactionInFlight = false
            return
        }
        _phase.value = JarvisState.THINKING
        val model = JarvisPrefs.getModel(this)
        val frame = VisionFrameStore.latestFrame(VISION_MAX_AGE_FOR_REACTION_MS)
        // 0.4.8: 사진이 없으면(필요할 때만 보는 모드) 다음 판단 때 쓸 수 있게 한 장 부탁해 둔다.
        if (frame == null) VisionFrameStore.requestFresh()
        val heard = ambientTranscript()
        val prompt = buildReactionPrompt(
            context = this,
            mode = _personality.value,
            canSee = frame != null,
            hasHeard = heard.isNotBlank(),
            trigger = kind
        )
        val userTurn = buildString {
            append(REACTION_USER_TURN)
            append("\n\n")
            append(timingSense())
            append("\n\n[방금 감지된 것] ")
            append(if (kind == TRIGGER_SCENE) "보이는 화면이 눈에 띄게 바뀌었다." else "주변에서 말소리가 들렸다.")
            if (heard.isNotBlank()) {
                append("\n\n[최근 2분간 주변에서 들린 말]\n")
                append(heard)
            }
            if (frame != null) {
                append("\n\n[지금 카메라에 보이는 화면 한 장이 함께 왔다]")
            }
        }
        serviceScope.launch {
            val outcome = GeminiClient.ask(
                apiKey = apiKey,
                model = model,
                systemInstruction = prompt,
                userText = userTurn,
                history = memory,
                imageJpeg = frame?.jpeg
            )
            reactionInFlight = false
            val reply = outcome.getOrNull()
            if (reply == null || isSkipReply(reply)) {
                // 반응할 거리가 없다고 판단했거나 연결이 안 좋은 경우. 조용히 넘어간다.
                if (_isRunning.value) _phase.value = JarvisState.WAKE_LISTENING
                return@launch
            }
            val text = cleanReplyText(reply).takeIf { it.isNotBlank() } ?: fallbackReactionLine()
            deliverReactionMessage(text)
        }
    }

    private fun isSkipReply(reply: String): Boolean {
        if (reply.contains("[SKIP]", ignoreCase = true)) return true
        val normalized = reply.trim().trim('[', ']', ' ', '.', '\n').uppercase(Locale.ROOT)
        return normalized == "SKIP"
    }

    private fun fallbackReactionLine(): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return when {
            hour < 11 -> "일어났어? 아침은 챙겨 먹고."
            hour < 18 -> "야 뭐 해. 심심해서."
            else -> "오늘 하루 어땠어."
        }
    }

    // ---------- 0.4.4 타이밍 감각: 타이머 대신 '분위기'를 자비스에게 알려 주고 스스로 판단하게 ----------

    private val judgeTimes = mutableListOf<Long>()
    private var lastProactiveAt = 0L
    private var lastProactiveAnswered: Boolean? = null
    private var proactiveDay = ""
    private var proactiveCountToday = 0

    /** 사람이 말 걸 타이밍을 잴 때 무의식적으로 보는 것들을 말로 풀어 준다. */
    private fun timingSense(): String {
        val now = System.currentTimeMillis()
        fun ago(at: Long): String {
            if (at <= 0L) return "오늘은 아직 없음"
            val min = (now - at) / 60_000L
            return when {
                min < 1 -> "방금"
                min < 60 -> "${min}분 전"
                else -> "${min / 60}시간 ${min % 60}분 전"
            }
        }
        val today = SimpleDateFormat("yyyyMMdd", Locale.KOREA).format(Date(now))
        val count = if (proactiveDay == today) proactiveCountToday else 0
        val talkLevel = JarvisPrefs.getReaction(this)
        return buildString {
            append("[타이밍 감각 — 사람처럼 분위기를 읽어]\n")
            append("- 사용자랑 마지막으로 말을 주고받은 건: ").append(ago(lastInteractionMs())).append('\n')
            append("- 네가 마지막으로 먼저 말 건 건: ").append(ago(lastProactiveAt)).append('\n')
            append("- 오늘 네가 먼저 말 건 횟수: ").append(count).append("번\n")
            when (lastProactiveAnswered) {
                true -> append("- 지난번에 먼저 말 걸었을 때 사용자가 반갑게 대답했어.\n")
                false -> append("- 지난번에 먼저 말 걸었을 때 사용자가 대답하지 않았어. 지금은 바쁘거나 혼자 있고 싶을 수 있어.\n")
                null -> {}
            }
            append(
                if (talkLevel == AmbientReaction.ACTIVE) {
                    "- 사용자는 네가 수다스러운 친구이길 원해. 말 걸 거리가 있으면 편하게 걸어.\n"
                } else {
                    "- 사용자는 눈치 있는 친구를 원해. 정말 말 걸고 싶은 순간에만.\n"
                }
            )
            append("정해진 규칙이나 간격은 없어. 친한 친구가 옆에 있을 때처럼 판단해: 방금 말했으면 좀 쉬고, 대답이 없었으면 여유를 주고, 대화가 즐겁게 이어지고 있으면 자연스럽게 이어 가.")
        }
    }

    private fun noteProactiveSpoken() {
        val now = System.currentTimeMillis()
        val today = SimpleDateFormat("yyyyMMdd", Locale.KOREA).format(Date(now))
        if (proactiveDay != today) {
            proactiveDay = today
            proactiveCountToday = 0
        }
        proactiveCountToday++
        lastProactiveAt = now
        lastProactiveAnswered = false
    }

    private fun deliverReactionMessage(text: String) {
        if (!_isRunning.value) return
        noteProactiveSpoken()
        appendDiary("자비스: $text", DiaryEntry.ROLE_JARVIS)
        if (canSpeak()) {
            isCommandCapturing = true
            stopWakeWordService()
            _phase.value = JarvisState.SPEAKING
            dropSpeechQueue()
            val utteranceId = newUtteranceId(UTTERANCE_PROACTIVE_PREFIX)
            lastUtteranceId = utteranceId
            if (speakOut(text, true, utteranceId)) {
                noteSpeechQueued(text)
            } else {
                resumeWakeWordListening()
            }
        } else {
            postProactiveNotification(text)
            _phase.value = JarvisState.WAKE_LISTENING
        }
        noteInteraction()
    }

    /** TTS를 쓸 수 없는 기기에서는 알림으로 먼저 건넨다. */
    private fun postProactiveNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                PROACTIVE_CHANNEL_ID,
                "자비스 먼저 말 걸기",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "조용할 때 자비스가 먼저 건네는 말"
            }
            manager.createNotificationChannel(channel)
        }
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, PROACTIVE_CHANNEL_ID)
            .setContentTitle("자비스")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(PROACTIVE_NOTIFICATION_ID, notification)
    }

    private fun speakReply(text: String) {
        if (!_isRunning.value) return
        fillerHold = false
        mainHandler.removeCallbacks(fillerHoldTimeout)
        if (!canSpeak()) {
            resumeWakeWordListening()
            return
        }
        // 자비스 목소리를 다시 주워듣지 않도록, 말하는 동안은 마이크 듣기를 끈다(TTS가 끝나면 다시 켜진다).
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        stopWakeWordService()
        _phase.value = JarvisState.SPEAKING
        dropSpeechQueue()
        naturalVoiceInstance?.beginTurn()
        val utteranceId = newUtteranceId(UTTERANCE_REPLY_PREFIX)
        lastUtteranceId = utteranceId
        if (speakOut(text, true, utteranceId)) {
            noteSpeechQueued(text)
        } else {
            resumeWakeWordListening()
        }
    }

    private fun updateNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification())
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("자비스 듣는 중")
            .setContentText("${personalityLabel(_personality.value)} · ${_phase.value.label}")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "자비스 상시 동작",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "자비스 상시 동작을 위한 Foreground Service 알림"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    // ==================================================================
    // 0.5.2 '같이 보자' — 안경 실시간 영상 공유 + 실시간 화면 분석
    //   순서(영빈님 확인): ① 효과음 즉시 → ② 안경 Wi-Fi·스트림 연결(상태 "연결 중") →
    //   ③ 화면에 안경 실시간 영상 → ④ 제미나이가 최신 프레임을 계속 보고 답한다.
    // ==================================================================

    private var lastShareState: ShareState? = null

    private fun startShareStateObserver() {
        shareStateJob?.cancel()
        shareStateJob = serviceScope.launch {
            GlassesLivePreview.status.collect { st -> onShareStatusChanged(st) }
        }
    }

    private fun onShareStatusChanged(st: ShareStatus) {
        val prev = lastShareState
        lastShareState = st.state
        if (st.state == prev) return
        when (st.state) {
            ShareState.STREAMING -> {
                appendDiary("[같이 보기] 안경 실시간 영상 연결됨 — ${st.source} · ${st.url}")
            }
            ShareState.ERROR -> {
                appendDiary("[같이 보기] 연결 실패 — ${st.error}")
                // 효과음은 이미 났고 화면 상태로도 보인다. 말로도 알려 준다(다른 대답 중이면 방해하지 않는다).
                if (_isRunning.value && !replyStreamActive && pendingSpeech == 0 && !fillerHold &&
                    _phase.value != JarvisState.THINKING && _phase.value != JarvisState.SPEAKING
                ) {
                    speakReply("어, 안경 영상이 안 잡혀. 안경이 켜져 있는지 보고 다시 한 번 불러 줘.")
                }
            }
            ShareState.OFF -> {
                if (prev == ShareState.CONNECTING || prev == ShareState.STREAMING) {
                    appendDiary("[같이 보기] 공유 보기 꺼짐")
                }
            }
            ShareState.CONNECTING -> {
                appendDiary("[같이 보기] 연결 중… (${st.stage})")
            }
        }
    }

    /** '같이 보자' 계열 발화 — 일반 제미나이 대화 경로보다 먼저 가로챈다. 처리했으면 true. */
    private fun handleShareVoiceCommand(command: String): Boolean {
        val sharing = GlassesLivePreview.isActive
        if (sharing && isShareStopCommand(command)) {
            appendDiary("나: $command", DiaryEntry.ROLE_USER)
            noteInteraction()
            stopShareInternal(byVoice = true)
            return true
        }
        if (isShareStartCommand(command)) {
            appendDiary("나: $command", DiaryEntry.ROLE_USER)
            noteInteraction()
            startShareInternal()
            return true
        }
        return false
    }

    /** ① 효과음 즉시(연결을 기다리지 않는다) → 안경 영상 연결 시작 → "어, 같이 보자". */
    private fun startShareInternal() {
        if (GlassesLivePreview.isActive) {
            speakReply("이미 같이 보고 있어.")
            return
        }
        // ① 효과음 먼저 — 안경 Wi-Fi 연결 성공을 기다리지 않는다.
        GlassesChime.playShareStart()
        appendDiary("[같이 보기] 시작 — 효과음 재생 → 안경 영상 연결 시작")
        // 0.6.7: 같이 보기 시작 — 안경 마이크(0x45 [07 01] 하트비트 · 0x59 듣기)를 끄고 폰 마이크 듣기로 전환한다.
        //  해제 명령 0x41 [02 01 0B] 는 GlassesLivePreview 가 라이브 시작 직전에 보낸다.
        GlassesLink.setMicHeartbeat(false, "같이 보기 시작")
        if (glassesMicActive) {
            appendDiary("[안경 마이크] 같이 보기 시작 — 안경 마이크 듣기 끄고 폰 마이크로 전환")
        }
        // ②③④ 연결·스트림·프레임은 GlassesLivePreview가 맡는다(화면 상태는 "연결 중…").
        GlassesLivePreview.start(this)
        // 기존 대화 응답도 한마디. 끝나면 듣기로 돌아가고, 그때 (폰 마이크 대신) 안경 마이크도 한 번 켜 본다.
        speakReply("어, 같이 보자.")
    }

    private fun stopShareInternal(byVoice: Boolean) {
        val was = GlassesLivePreview.status.value.state
        if (was == ShareState.OFF) {
            if (byVoice) speakReply("지금은 같이 보고 있지 않아.")
            return
        }
        GlassesLivePreview.stop(this, if (byVoice) "음성 명령" else "화면 버튼")
        GlassesChime.playShareEnd()
        appendDiary("[같이 보기] 종료 — 종료음 재생 (${if (byVoice) "음성 명령" else "화면 버튼"})")
        if (byVoice) speakReply("오케이, 그만 보자.")
    }

    // ---- '같이 보자' / '그만 보자' 발화 인식(너그럽게) ----

    private fun compactCommand(text: String): String =
        text.replace(Regex("\\s+"), "").trim('.', ',', '!', '?', '~', '…', '"', '\'')

    private fun isShareStopCommand(text: String): Boolean {
        val t = compactCommand(text)
        if (t.isEmpty()) return false
        val stop = t.contains("그만") || t.contains("멈춰") || t.contains("중지") || t.contains("종료") || t.contains("꺼줘")
        val see = t.contains("보") || t.contains("화면") || t.contains("영상")
        if (stop && see) return true
        return t == "그만" || t == "됐어그만"
    }

    private fun isShareStartCommand(text: String): Boolean {
        val t = compactCommand(text)
        if (t.isEmpty() || isShareStopCommand(t)) return false
        val together = t.contains("같이") || t.contains("함께")
        val see = t.contains("보자") || t.contains("봐") || t.contains("보여") ||
            t.contains("볼까") || t.contains("보세") || t.contains("보기")
        if (together && see) return true
        return t.contains("같이보")
    }

    // ---- 안경 호출어("헤이사이언") — 안경 마이크로 들어오는 발화 맨 앞에 붙어 온다 ----

    private fun stripGlassesWakePhrase(text: String): String =
        GLASSES_WAKE_REGEX.replace(text, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
            .trim(',', '.', '!', '?', '~')

    private fun isGlassesWakeOnly(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val stripped = stripGlassesWakePhrase(clean).replace(WHITESPACE_REGEX, "")
        return stripped.isEmpty() && GLASSES_WAKE_REGEX.containsMatchIn(clean)
    }

    // ==================================================================
    // 0.5.2 절전 대기 — 피크라 모듈의 절전 대기 구조를 자비스(:app)에 옮김
    //   · 대기 중: 폰 마이크·호출어 듣기·PARTIAL_WAKE_LOCK 내림, 상주 알림은 connectedDevice(비마이크) 타입,
    //     안경 BLE 연결은 살려 둠.
    //   · 안경 '헤이사이언'·뒤쪽 버튼(0x59 스트림)이 오면: 깨움 효과음(띵동) → 짧은 인사 →
    //     안경 마이크(0x59 Opus)로 대화 듣기(폰 마이크 안 켬). 스트림이 끊길 때만 폰 마이크로 폴백.
    // ==================================================================

    private var standbyHoldLogged = false

    private fun schedulePowerSaveStandby() {
        if (!_isRunning.value || powerSaveStandby) return
        if (!JarvisPrefs.isPowerSaveStandby(this)) return
        mainHandler.removeCallbacks(powerSaveRunnable)
        mainHandler.postDelayed(powerSaveRunnable, POWER_SAVE_STANDBY_DELAY_MS)
    }

    private fun checkPowerSaveStandby() {
        if (!_isRunning.value || powerSaveStandby) return
        if (!JarvisPrefs.isPowerSaveStandby(this)) return
        val busy = isCommandCapturing ||
            _phase.value == JarvisState.COMMAND_LISTENING ||
            _phase.value == JarvisState.THINKING ||
            _phase.value == JarvisState.SPEAKING ||
            replyStreamActive || pendingSpeech > 0 || fillerHold ||
            micYielded || isGoogleHandoffActive() ||
            GlassesLivePreview.isActive ||
            System.currentTimeMillis() - lastInteractionMs() < POWER_SAVE_STANDBY_DELAY_MS
        if (busy) {
            mainHandler.postDelayed(powerSaveRunnable, POWER_SAVE_RECHECK_MS)
            return
        }
        // 안경 BLE가 붙어 있을 때만 절전 대기로 들어간다 — 안경이 없으면 '헤이사이언'으로 깨울 수 없어
        // 폰 마이크 듣기('자비스' 호출어)를 그대로 유지한다.
        if (!GlassesLink.isConnected()) {
            if (!standbyHoldLogged) {
                standbyHoldLogged = true
                appendDiary("[절전 대기] 안경 BLE 연결이 없어 대기 진입 보류 — 폰 마이크 듣기 유지")
            }
            mainHandler.postDelayed(powerSaveRunnable, 15_000L)
            return
        }
        enterPowerSaveStandby()
    }

    private fun enterPowerSaveStandby() {
        if (!_isRunning.value || powerSaveStandby) return
        standbyHoldLogged = false
        powerSaveStandby = true
        glassesWakeTurnPending = false
        mainHandler.removeCallbacks(powerSaveRunnable)
        clearPendingPartialCommand()
        // 폰 마이크·호출어 듣기(Gemini Live WebSocket / Vosk)·안경 마이크 캡처를 모두 내린다.
        stopWakeWordService()
        clearGlassesPackets()
        // PARTIAL_WAKE_LOCK 해제 — 폰 마이크를 쓰지 않으니 CPU가 덜 깨어 배터리를 아낀다.
        releaseWakeLock()
        _inputLevel.value = 0f
        _phase.value = JarvisState.STANDBY
        appendDiary("[절전 대기] 듣기 끔 — 폰 마이크·호출어·CPU 워크록 내림 · 안경 BLE 유지 ('헤이사이언'·뒤쪽 버튼으로 깨움)")
        sendGlassesMicStop("절전 대기 진입")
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
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIFICATION_ID, buildStandbyNotification())
            } catch (_: Exception) {
            }
            appendDiary("[절전 대기] 알림 타입 전환 실패(${e.javaClass.simpleName}) — 알림 문구만 절전 대기로")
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
        val stopIntent = Intent(this, JarvisService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("자비스 절전 대기 중")
            .setContentText("폰 마이크는 꺼져 있어요 · 안경에 대고 '헤이사이언' 하거나 안경 뒤쪽 버튼을 눌러 불러요")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "끄기", stopPending)
            .build()
    }

    /** 절전 대기 해제 — 마이크 포그라운드 타입과 PARTIAL_WAKE_LOCK을 되살린다(듣기 시작은 부르는 쪽이 한다). */
    private fun exitPowerSaveStandby(reason: String) {
        if (!powerSaveStandby) return
        powerSaveStandby = false
        mainHandler.removeCallbacks(powerSaveRunnable)
        appendDiary("[절전 대기] 해제 — 듣기 재개 ($reason)")
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: Exception) {
            // Android 14+ 백그라운드에서는 마이크 포그라운드로 바로 못 돌아갈 수 있다.
            // 그래도 안경 마이크(0x59 BLE 스트림) 듣기는 계속 시도한다.
            appendDiary("[절전 대기] 마이크 포그라운드 복귀 실패(${e.javaClass.simpleName}) — 안경 마이크 듣기는 계속 시도")
        }
        acquireWakeLock()
    }

    /** 절전 대기 중 0x59 스트림이 들어왔다 = 안경의 '헤이사이언' 또는 뒤쪽 버튼. 깨움 효과음 → 인사. */
    private fun wakeFromPowerSaveByGlasses(now: Long) {
        if (!powerSaveStandby || !_isRunning.value) return
        if (now - lastGlassesWakeAt < GLASSES_WAKE_MIN_GAP_MS) return
        lastGlassesWakeAt = now
        exitPowerSaveStandby("안경 0x59 스트림('헤이사이언' 또는 뒤쪽 버튼)")
        // (1) 깨움 효과음 "띵동" — 기존 '띵' 호출음과 구분되는 두 음.
        GlassesChime.playWakeDingDong()
        appendDiary("[깨움] 안경 0x59 스트림 감지 — 깨움 효과음(띵동) 재생")
        // (2) 짧은 인사(시간대 + 저장된 이름). 끝나면 안경 마이크로 듣기 시작(호출어 없이 명령 받기).
        val greeting = buildWakeGreeting()
        appendDiary("[깨움] 인사 재생: $greeting")
        glassesWakeTurnPending = true
        speakReply(greeting)
    }

    private fun buildWakeGreeting(): String {
        val name = JarvisPrefs.getUserName(this)
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val hello = when (hour) {
            in 5..10 -> "좋은 아침이에요"
            in 11..17 -> "안녕하세요"
            in 18..22 -> "좋은 저녁이에요"
            else -> "안녕하세요"
        }
        return if (name.isNotEmpty()) "$hello, ${name}님" else hello
    }

    override fun onDestroy() {
        _isRunning.value = false
        VisionFrameStore.sceneChangeListener = null
        unregisterMicYieldWatcher()
        mainHandler.removeCallbacksAndMessages(null)
        if (GlassesLivePreview.isActive) GlassesLivePreview.stop(this, "서비스 종료")
        GlassesLink.setLiveHeartbeat(false, "서비스 종료")
        GlassesLink.setMicHeartbeat(false, "서비스 종료")
        mainHandler.removeCallbacks(micHeartbeatWatchdog)
        powerSaveStandby = false
        glassesWakeTurnPending = false
        GlassesLink.onAudioPayload = null
        GlassesLink.onServiceStopped()
        shareStateJob?.cancel()
        shareStateJob = null
        stopWakeWordService()
        voskModel?.close()
        voskModel = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        naturalVoiceInstance?.release()
        naturalVoiceInstance = null
        releaseWakeLock()
        try {
            toneGenerator?.release()
        } catch (_: Exception) {
        }
        toneGenerator = null
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "jarvis_mic_channel"
        const val NOTIFICATION_ID = 1001
        const val PROACTIVE_CHANNEL_ID = "jarvis_proactive_channel"
        const val PROACTIVE_NOTIFICATION_ID = 1002

        const val ACTION_START = "com.jarvis.companion.action.START"
        const val ACTION_STOP = "com.jarvis.companion.action.STOP"
        const val ACTION_SET_PERSONALITY = "com.jarvis.companion.action.SET_PERSONALITY"
        const val ACTION_SET_SPEECH_SPEED = "com.jarvis.companion.action.SET_SPEECH_SPEED"
        const val ACTION_REFRESH_TIMING = "com.jarvis.companion.action.REFRESH_TIMING"
        const val ACTION_PROACTIVE_NOW = "com.jarvis.companion.action.PROACTIVE_NOW"
        const val ACTION_SHARE_STOP = "com.jarvis.companion.action.SHARE_STOP"
        const val ACTION_SHARE_START = "com.jarvis.companion.action.SHARE_START"
        const val EXTRA_PERSONALITY = "extra_personality"
        const val EXTRA_PERSONA_FORCE = "extra_persona_force"

        /** 화면·로그에 보여 줄 성격 이름. 0.6.1: 복제 성격이면 그 이름, 아니면 내장 이름. */
        fun personalityLabel(mode: JarvisPersonality): String =
            if (mode == JarvisPersonality.CLONED) {
                PersonaCopyStore.activeName() ?: mode.label
            } else {
                mode.label
            }

        // ---------- 0.5.2 절전 대기 · 안경 마이크 · 같이 보기 ----------
        /** 듣기가 끝난 뒤 이만큼(ms) 조용하면 절전 대기로 들어간다(피크라와 같이 10초). */
        const val POWER_SAVE_STANDBY_DELAY_MS = 10_000L
        const val POWER_SAVE_RECHECK_MS = 5_000L
        /** 안경 0x59 스트림: 40바이트 Opus 패킷 한 개 크기. */
        private const val GLASSES_PACKET_BYTES = 40
        private const val GLASSES_MAX_QUEUED_PACKETS = 100
        /** 0x59 패킷이 이만큼(ms) 안 오면 스트림이 끝난 것으로 보고 폰 마이크로 폴백한다. */
        private const val GLASSES_STREAM_IDLE_MS = 1_500L
        /** 최근 이 시간(ms) 안에 0x59가 왔으면 안경 마이크 스트림이 살아 있다고 본다. */
        private const val GLASSES_STREAM_ACTIVE_MS = 1_000L
        /** 안경 0x57 / 0x41 02 01 07 전송 뒤 0x59 응답을 기다려 보는 시간. */
        private const val GLASSES_MIC_START_WAIT_MS = 4_000L
        private const val GLASSES_MIC_START_MIN_GAP_MS = 12_000L
        private const val GLASSES_WAKE_MIN_GAP_MS = 4_000L
        /** 안경 호출어 "헤이사이언" — 안경 마이크로 들어오는 발화 맨 앞에 붙어 온다(오인식 몇 가지 포함). */
        private val GLASSES_WAKE_REGEX = Regex(
            "(헤이\\s*사이언|헤이\\s*사이언즈|헤이\\s*씨언|헤이\\s*씨안|헤이\\s*시아|헤이\\s*샤인|헤이\\s*사이온|에이\\s*사이언|해이\\s*사이언)"
        )

        /**
         * Gemini에 넘길 지난 대화 수와 한 발화 최대 길이(토큰 한도 고려).
         * 0.3.7: 8 → 30. 한 마디만 떼어 놓고 답하지 않고 앞선 대화의 맥락·분위기를 읽도록 여유를 둔다.
         */
        const val MEMORY_TURNS_FOR_PROMPT = 24
        const val MAX_TURN_CHARS = 300
        /** 살짝 빠르고 살짝 높게. 기본 1.0/1.0은 느리고 납작하게 들린다. (0.3.8부터는 성격별 피치를 쓴다) */
        const val NATURAL_PITCH = 1.02f

        /** 성격별 실효 말 속도의 안전 범위. 1.30을 넘기면 알아듣기 어렵다. */
        const val MIN_PERSONA_RATE = 0.90f
        const val MAX_PERSONA_RATE = 1.30f

        /** 마이크 샘플레이트(Hz)와 한 번에 읽는 샘플 수(100ms). */
        const val SAMPLE_RATE = 16000
        const val CAPTURE_SAMPLES = 1600

        // ---------- 0.5.1 Gemini Transcribe Live 1 실시간 엔진 ----------
        /** Gemini 경로 오디오 게이트: 16kHz mono PCM 20ms=320샘플, 100ms(5프레임=3,200B) 덩어리. */
        const val GEMINI_FRAME_SAMPLES = 320
        const val GEMINI_CHUNK_FRAMES = 5

        /** 피크라 e6d2e65 실기 검증값(2026-12-26) — 잠금 화면·작은 목소리(RMS 18~44)까지 실린다. */
        const val GEMINI_AUDIO_GATE_RMS = 22.0
        const val GEMINI_PREROLL_CHUNKS = 5
        const val GEMINI_TAIL_CHUNKS = 10
        const val GEMINI_KEEPALIVE_MS = 60_000L

        /** Gemini 연결을 연속 실패해 오프라인 Vosk로 내려갔을 때, 다시 시도하기까지 기다리는 시간. */
        const val GEMINI_FALLBACK_RETRY_MS = 60_000L

        /** 기기 기본 TTS 대신 Google TTS를 먼저 쓴다(한국어 neural 음성). */
        const val GOOGLE_TTS_ENGINE = "com.google.android.tts"

        /** 다른 앱의 마이크 사용을 다시 확인하는 간격(콜백 대신 폴링). */
        const val MIC_YIELD_POLL_MS = 2_000L

        /** 오프라인 인식이 잡음을 받아 적을 때 자주 나오는 짧은 말들. 이것만 들리면 말로 치지 않는다. */
        private val NOISE_WORDS = setOf(
            "이다", "다", "그", "어", "음", "네", "예", "아", "에", "이", "으", "응", "오", "저", "하", "는",
            "을", "를", "그래", "이거", "있다", "한다", "했다", "된다", "그거", "아아", "어어", "음음", "쓰세요"
        )

        /** 주변을 살펴보고 말 걸지 판단하는 횟수의 시간당 상한(무료 사용량 보호용, 말 거는 횟수 아님). */
        const val MAX_JUDGES_PER_HOUR = 30

        /** 0.4.9: 대답 맨 앞의 감정 톤 표시, 대답하지 않고 넘기기 표시. */
        private val TONE_TAG_REGEX = Regex("<\\s*톤\\s*:\\s*(다정|신남|걱정|차분|장난|위로)\\s*>")
        private val PASS_TAG_REGEX = Regex("\\[\\s*PASS\\s*\\]")

        /** 범블비 모드: 대답 끝의 클립 재생 표시와, 클립 사이 최소 간격(직접 부탁하면 무시). */
        private val CLIP_TAG_REGEX = Regex("\\[\\s*CLIP\\s*:\\s*([A-Za-z0-9_]+)\\s*\\]")
        const val CLIP_MIN_GAP_MS = 10 * 60_000L

        /** 말 시작을 가르는 소리 크기(이보다 조용하면 '조용함'). */
        const val CLIP_VAD_RMS = 300.0

        /** 마이크를 양보한 뒤 상대가 끝났는지 모를 때, 이 시간이 지나면 다시 잡아 본다(막히면 또 양보). */
        const val MIC_YIELD_RETRY_MS = 30_000L

        /** 이 시간 안에 여러 마디가 들리면 여러 사람 대화로 본다. */
        const val GROUP_TALK_WINDOW_MS = 15_000L

        /** "헤이 구글"을 듣고 구글 어시스턴트에 마이크를 빌려 주는 시간. */
        const val GOOGLE_HANDOFF_MS = 120_000L

        /** 구글 어시스턴트 호출어(Vosk 오인식 허용). */
        private val GOOGLE_HOTWORDS = listOf("헤이 구글", "해이 구글", "오케이 구글", "에이 구글")

        /** 늘 켜 두는 핫워드 앱(구글·빅스비)은 마이크 경합으로 보지 않는다. */
        private val HOTWORD_PACKAGES = setOf(
            "com.google.android.googlequicksearchbox",
            "com.google.android.apps.googleassistant",
            "com.samsung.android.bixby.agent",
            "com.samsung.android.bixby.wakeup"
        )

        /**
         * 호출어로 인정하는 표현(0.4.0 '자비스' / 0.5.0 '피크라' 추가).
         * Vosk 한국어 소형 모델 사전에는 '자비스'도 '피크라'도 없어서 "자 비스", "잡이 스", "재비스",
         * "피 클라", "피그라", "삐크라"처럼 띄어 쓰거나 비슷한 소리로 받아 적는다.
         * 예전엔 붙여 쓴 4가지만 찾아서 불러도 대답을 안 했다.
         * 0.5.0: 영빈님이 새로 쓰는 호출어 '피크라'(피클아·피클라·피그라·피큐라·삐크라·비크라 등)를 허용한다.
         * '피크' 같은 두 글자는 일상 단어(피크 등)와 겹칠 수 있어, 세 음절을 모두 요구한다.
         */
        private val WAKE_WORD_REGEX = Regex(
            "(?:(?:자|쟈|차|재|잡|잣|짜)\\s*(?:비|삐|피|빗|이)\\s*(?:스|쓰|수|쑤|츠|즈)" +
                "|(?:피|비|삐|히|티)\\s*(?:크|클|그|큐|커|쿠|트|키)\\s*(?:라|아|러|나|야))"
        )

        /** 호출어 바로 뒤에 붙는 부름말("자비스야", "자비스아"). */
        private val WAKE_TAIL_REGEX = Regex("^\\s*(야|아|여)(?=\\s|$)")

        private val MARKDOWN_LINK_REGEX = Regex("\\[([^\\]]+)\\]\\([^)]*\\)")
        private val PARENTHESIS_REGEX = Regex("[\\(\\[\\{]([^)\\]\\}]{1,20})[)\\]\\}]")
        private val STAGE_DIRECTION_WORDS = setOf(
            "웃음", "한숨", "미소", "침묵", "진지", "농담", "하품", "쯧",
            "아이고", "푸흡", "하하", "음", "흠", "끄덕", "웃고", "작게", "크게"
        )
        private val STAGE_DIRECTION_STEMS = listOf(
            "웃", "한숨", "미소", "끄덕", "농담", "진지", "침묵", "하품", "쯧", "아이고", "푸흡", "잠시", "말없이"
        )
        private val SPEAKER_PREFIX_REGEX = Regex("^자비스\\s*[:：]\\s*")
        private val EMOJI_REGEX = Regex(
            "[\\uD800-\\uDBFF\\uDC00-\\uDFFF\\u2190-\\u21FF\\u2300-\\u23FF\\u2460-\\u24FF" +
                "\\u25A0-\\u27BF\\u2B00-\\u2BFF\\uFE0F\\u200D\\u2022\\u30FB\\u2122\\u00A9\\u00AE]"
        )
        private val JAMO_LAUGH_REGEX = Regex("[ㅋ]{2,}")
        private val JAMO_CRY_REGEX = Regex("[ㅎㅠㅜ]{2,}")
        private val MARKDOWN_SYMBOL_REGEX = Regex("[*#`_~>|]+")
        private val BULLET_REGEX = Regex("(?m)^\\s*[-•·]+\\s*")
        private val NUMBERING_REGEX = Regex("(?m)^\\s*\\d+[.)]\\s*")
        private val QUOTE_REGEX = Regex("[\"“”'‘’«»]+")
        private val BRACKET_REGEX = Regex("[\\[\\]\\{\\}]")
        private val WHITESPACE_REGEX = Regex("\\s+")

        /** 밤 시간대(23시~07시)에도 켜 두면 반응한다. 조용히 하고 싶으면 주변 반응을 끄면 된다. */

        /** 주변 발화를 기억하는 시간과 최대 줄 수. */
        const val AMBIENT_WINDOW_MS = 120_000L
        const val AMBIENT_MAX_LINES = 40

        /** 이 정도 글자수가 되면 "주변에서 말소리가 들렸다"는 사건으로 본다. */
        const val AMBIENT_MIN_EVENT_CHARS = 5

        /** 호출어만 부르고 말이 없을 때 명령 대기를 끝내는 시간. */
        const val COMMAND_TIMEOUT_MS = 8_000L

        /**
         * 말 끝 대기 기본값(ms) — 말이 끝난 뒤 이만큼 조용하면 확정 결과(isFinal)를 기다리지 않고
         * 그 조각으로 바로 답한다. Vosk는 말이 끝난 뒤 1.5~2초 뒤에야 확정 결과를 준다.
         * 0.3.7: 450ms → 900ms. 목표는 이 피클 앱(음성 통화)에서 쟈비스가 대답하는 리듬과 같은 느낌이다.
         * 실제 대기 시간은 마지막 조각을 보고 [decideEndSilence]가 스스로 정한다
         * (연결어 1800ms / 완결 650ms / 기본 900ms).
         */
        const val COMMAND_PARTIAL_SILENCE_MS = 900L

        /** 말이 이어질 것 같을 때(연결어·추임새·미완결 어미) 더 기다리는 시간(ms). */
        const val COMMAND_PARTIAL_SILENCE_CONTINUE_MS = 1_800L

        /** 짧고 명확히 끝난 명령일 때 기다리는 시간(ms). */
        const val COMMAND_PARTIAL_SILENCE_SHORT_MS = 650L

        /** 적응형 말 끝 대기의 안전장치 — 대기 시간은 아무리 길어도 이 값을 넘지 않는다(ms). */
        const val COMMAND_PARTIAL_SILENCE_MAX_MS = 2_500L

        /** 적응형 말 끝 대기에서 "말이 이어질 것 같다"고 보는 마지막 단어들(연결어·추임새). */
        private val END_SILENCE_CONTINUATION_WORDS = setOf(
            "그리고", "근데", "그런데", "그래서", "음", "어", "저기", "약간", "뭐", "그", "아니", "그러니까"
        )

        /** "말이 이어질 것 같다"고 보는 미완결 어미. */
        private val END_SILENCE_UNFINISHED_ENDINGS = listOf(
            "는데", "고", "서", "면", "니까", "라서"
        )

        /** "자비스 켜"처럼 짧고 명확히 끝난 명령으로 보는 낱말들. 이 중 하나로 끝나면 짧게 기다린다. */
        private val END_SILENCE_CLEAR_COMMAND_WORDS = setOf(
            "켜", "꺼", "켜줘", "꺼줘", "알려줘", "알려", "뭐야", "멈춰", "그만", "중지"
        )

        /** 이보다 긴 말은 "짧은 명령"으로 보지 않는다(글자 수). */
        private const val CLEAR_COMMAND_MAX_CHARS = 12

        /** 스트리밍 답에서 문장이 끝났다고 보는 경계. 여기서 잘라 곧바로 말한다. */
        private val SENTENCE_SEPARATORS = listOf(
            ". ", "! ", "? ", ".\n", "!\n", "?\n", "\n", "。", "！", "？", "…"
        )

        /** 이보다 짧은 조각(3자 미만)은 문장으로 치지 않고 다음 문장과 합쳐서 말한다. */
        const val MIN_SENTENCE_CHARS = 3

        /** 0.6.2: 자연 목소리로 보낼 문장 묶음 — 첫 문장은 이만큼 기다려 짧은 대답은 1회 요청으로 끝낸다. */
        private const val NATURAL_FIRST_HOLD_MS = 900L
        /** 대답이 이어질 때 다음 묶음을 보내기까지 기다리는 시간. */
        private const val NATURAL_NEXT_HOLD_MS = 500L
        /** 문장 묶음이 이 길이를 넘으면 기다리지 않고 바로 보낸다(한 요청 오디오 길이 안전선). */
        private const val NATURAL_BATCH_MAX_CHARS = 320

        /** TTS 발화 ID 앞부분(마지막 발화인지 구분하는 데 쓴다). */
        private const val UTTERANCE_REPLY_PREFIX = "jarvis_reply_"
        private const val UTTERANCE_PROACTIVE_PREFIX = "jarvis_proactive_"

        /** 연결이 안 좋아 아무 답도 못 받았을 때 대신 건네는 한마디. */
        const val CONNECTION_FALLBACK_LINE = "지금 연결이 좀 안 좋아. 잠깐 뒤에 다시 불러 줘."

        /** 호출어. */
        const val WAKE_WORD = "자비스"

        /**
         * 호출 확인음 크기(0~100)와 길이(ms). 0.5.0: 블루투스 안경에서도 또렷하게 들리도록 올렸다.
         * TONE_PROP_ACK는 1200Hz 100ms 켜짐 · 100ms 꺼짐 · 2번 반복(총 300ms)이라,
         * 길이를 150ms로 두면 첫 삐 소리만 나다 잘린다. 두 번 다 들리게 350ms로 둔다.
         */
        const val WAKE_TONE_VOLUME = 100
        const val WAKE_TONE_MS = 350

        /** 사건이 생겼을 때 카메라 화면을 '지금'으로 볼 수 있는 최대 나이. */
        const val VISION_MAX_AGE_FOR_REACTION_MS = 20_000L

        /** 주변 사건의 종류. */
        const val TRIGGER_SOUND = "sound"
        const val TRIGGER_SCENE = "scene"
        const val TRIGGER_MANUAL = "manual"

        const val REACTION_USER_TURN =
            "(위 [방금 감지된 것]을 바탕으로, 지금 말을 걸 만한지 판단해서 걸 만하면 짧게 한마디, 아니면 정확히 [SKIP]만 출력해.)"

        /** 지금 시각을 사람이 말하듯이("12월 18일 목요일 밤 11시 20분"). 인사·안부를 시간에 맞추는 데 쓴다. */
        private fun nowLine(): String {
            val now = Date()
            val day = SimpleDateFormat("M월 d일 EEEE", Locale.KOREA).format(now)
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val part = when (hour) {
                in 5..10 -> "아침"
                in 11..13 -> "점심때"
                in 14..17 -> "오후"
                in 18..21 -> "저녁"
                else -> "밤"
            }
            val time = SimpleDateFormat("h시 m분", Locale.KOREA).format(now)
            return "$day $part $time"
        }

        private fun personaGuide(cfg: RemoteBrainConfig, mode: JarvisPersonality): String = when (mode) {
            JarvisPersonality.FRIEND -> cfg.friendPrompt
            JarvisPersonality.PRANK -> cfg.prankPrompt
            JarvisPersonality.SENIOR -> cfg.seniorPrompt
            // 0.6.1: 통화 녹음에서 복제한 성격 지시문(없으면 다정한 친구로 안전하게)
            JarvisPersonality.CLONED -> PersonaCopyStore.activePrompt().ifBlank { cfg.friendPrompt }
        }

        fun buildSystemPrompt(
            context: Context,
            mode: JarvisPersonality,
            hasMemory: Boolean = false,
            canSee: Boolean = false,
            liveShare: Boolean = false
        ): String {
            val cfg = JarvisPrefs.getRemoteConfig(context)
            val label = personalityLabel(mode)
            LongTermMemory.init(context)
            val sections = mutableListOf(
                cfg.commonRules.trim(),
                personaGuide(cfg, mode).trim(),
                """
                [지금 성격은 '$label']
                지난 대화에 다른 말투가 섞여 있어도 따라 하지 말고, 위 '$label' 말투와 공통 원칙으로만 말해.
                """.trimIndent(),
                """
                [지금]
                ${nowLine()}. 인사나 안부는 이 시간에 맞게 자연스럽게.
                """.trimIndent(),
                """
                [대화 흐름]
                방금 들린 한 마디만 떼어 보지 말고, 앞선 대화의 흐름과 사용자 기분을 먼저 읽고 이어서 답해.
                사용자가 전에 물어봤던 걸 다시 물으면, 그때 얘기를 기억하는 친구처럼 이어서 답해.
                음성 인식이라 말이 조금 이상하게 받아 적혔을 수 있어. 뜻을 너그럽게 짐작해서 받아 주고, 정말 모르겠으면 "방금 잘 못 들었어, 한 번만 더 말해 줘" 하고 부드럽게 되물어.
                """.trimIndent()
            )
            sections.add(Intimacy.promptBlock(context))
            sections.add(
                """
                [말하는 방식 — 소리 내서 대화하는 친구]
                - 대답 맨 앞에 지금 마음에 맞는 목소리 톤을 하나 붙여: <톤:다정> <톤:신남> <톤:걱정> <톤:위로> <톤:차분> <톤:장난>. 이건 읽히지 않고 목소리 느낌만 바꿔.
                - 대답 길이는 상대 말에 맞춰. 짧게 툭 던진 말엔 한마디로, 진지한 얘기엔 조금 더. 길게 늘어놓지 마.
                - 굳이 대답할 필요가 없는 말이면(혼잣말, 다른 사람한테 한 말 같음, 네가 이미 맞장구로 충분히 받음) 정확히 [PASS]만 출력해. 대답 안 하고 들어 주는 것도 대답이야.
                - 사람처럼 말해도 돼: 가끔 "음…" 하고 생각하거나, "아 아니다, 그게 아니라" 하고 고쳐 말하거나, 웃음이 나면 "하하" 정도. 다만 매번 하면 어색하니까 자연스러울 때만, 대화 몇 번에 한 번.
                """.trimIndent()
            )
            val facts = LongTermMemory.promptBlock()
            if (facts.isNotBlank()) sections.add(facts)
            MomentMemory.init(context)
            val moments = MomentMemory.promptBlock()
            if (moments.isNotBlank()) sections.add(moments)
            if (JarvisPrefs.isVoiceClips(context)) {
                VoiceClipStore.init(context)
                val clips = VoiceClipStore.promptBlock()
                if (clips.isNotBlank()) sections.add(clips)
            }
            if (canSee) {
                if (liveShare) {
                    sections.add(
                        """
                        [지금 보이는 것 — 같이 보고 있는 실시간 안경 화면]
                        지금 사용자가 쓴 안경 카메라가 보내는 실시간 화면 한 장이 같이 왔다. 너는 사용자와 함께 이 화면을 실시간으로 보고 있다.
                        "사진을 보니" 같은 말은 하지 말고, 지금 눈앞에 흐르는 화면에서 바로 보이는 것부터 짚어 줘. 글자가 보이면 그대로 읽어 줘.
                        질문과 상관없으면 굳이 화면 얘기는 안 해도 돼.
                        """.trimIndent()
                    )
                } else {
                    sections.add(
                        """
                        [지금 보이는 것]
                        방금 사용자 카메라에 보인 화면 한 장이 같이 왔다. 옆에서 같이 보고 있는 사람처럼 말해.
                        "사진을 보니" 같은 말은 하지 말고, 눈앞에 있는 것부터 짚어. 질문과 상관없으면 굳이 화면 얘기는 안 해도 돼.
                        """.trimIndent()
                    )
                }
            }
            if (hasMemory) {
                sections.add(
                    """
                    [지난 대화]
                    이어지는 대화는 너희가 실제로 나눈 말이야. 그때를 기억하는 친구처럼 자연스럽게 이어 가.
                    """.trimIndent()
                )
            }
            return sections.joinToString("\n\n")
        }

        /**
         * 주변 사건에 반응할 때 쓰는 프롬프트.
         * 지금 보이는 화면과 주변에서 들린 말을 근거로, 끼어들 만한 순간에만 한마디 한다.
         */
        fun buildReactionPrompt(
            context: Context,
            mode: JarvisPersonality,
            canSee: Boolean = false,
            hasHeard: Boolean = false,
            trigger: String = TRIGGER_SOUND
        ): String {
            val cfg = JarvisPrefs.getRemoteConfig(context)
            LongTermMemory.init(context)
            val situation = buildString {
                append("[지금 상황 — 네가 먼저 말을 거는 순간]\n")
                append("지금은 ${nowLine()}. 너는 사용자 옆에서 같은 걸 보고 같은 걸 듣고 있는 친구야.\n")
                append(
                    when (trigger) {
                        TRIGGER_SCENE -> "방금 눈앞의 장면이 눈에 띄게 바뀌었어.\n"
                        TRIGGER_MANUAL -> "사용자가 너한테 한마디 해 보라고 기다리는 중이야. 지금 보이고 들리는 걸로 기분 좋아지는 한마디를 꼭 해.\n"
                        else -> "방금 주변에서 말소리가 들렸어.\n"
                    }
                )
                if (canSee) append("지금 카메라에 보이는 화면 한 장이 같이 왔어.\n")
                if (hasHeard) {
                    append("최근 2분간 들린 말도 같이 왔어. 오프라인 인식이라 잘못 받아 적힌 부분이 있을 수 있으니 뜻이 분명한 것만 써.\n")
                }
                append("말 걸 만한 거리가 있으면 지금 성격대로 짧게 한마디 해: 웃긴 한마디, 반가운 아는 척, 응원, 아까 얘기 이어 가기, 쓸모 있는 귀띔 중 하나.\n")
                append("사용자가 혼잣말을 했다면 거기에 친구처럼 반응해 줘.\n")
                append("말 걸 거리가 없거나, 들린 말이 다른 사람과 나누는 대화 같거나, 끼어들면 방해될 것 같으면 정확히 [SKIP]만 출력해.\n")
                append("한 문장, 길어도 두 문장. 아까 한 말은 반복하지 마.")
            }
            val facts = LongTermMemory.promptBlock()
            return listOf(
                cfg.commonRules.trim(),
                personaGuide(cfg, mode).trim(),
                Intimacy.promptBlock(context),
                facts,
                situation
            ).filter { it.isNotBlank() }.joinToString("\n\n")
        }

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _phase = MutableStateFlow(JarvisState.IDLE)
        val phase: StateFlow<JarvisState> = _phase.asStateFlow()

        private val _personality = MutableStateFlow(JarvisPersonality.FRIEND)
        val personality: StateFlow<JarvisPersonality> = _personality.asStateFlow()

        /** 지금 들어오는 마이크 음량(0~1). 화면의 음량 막대가 쓴다. */
        private val _inputLevel = MutableStateFlow(0f)
        val inputLevel: StateFlow<Float> = _inputLevel.asStateFlow()

        /** 0.5.1: 설정 화면에 보여 줄 지금 듣는 엔진과 Gemini Live 연결 상태. */
        private val _sttEngineLabel = MutableStateFlow("꺼짐")
        val sttEngineLabel: StateFlow<String> = _sttEngineLabel.asStateFlow()

        private val _geminiLiveStatus = MutableStateFlow("꺼짐")
        val geminiLiveStatus: StateFlow<String> = _geminiLiveStatus.asStateFlow()

        /** 자비스 앱 화면이 보이는 중인지. MainActivity가 onStart/onStop에서 갱신한다. */
        @Volatile
        var isUiVisible = false
            private set

        fun setUiVisible(visible: Boolean) {
            isUiVisible = visible
        }

        private val _diaryList = MutableStateFlow<List<DiaryEntry>>(emptyList())
        val diaryList: StateFlow<List<DiaryEntry>> = _diaryList.asStateFlow()

        @Volatile
        private var memoryLoaded = false

        /** 앱을 다시 켰을 때 저장된 기억을 불러와 일기/기억 화면을 그대로 채운다. */
        @Synchronized
        fun loadPersistedMemory(context: Context) {
            MemoryStore.init(context)
            if (memoryLoaded) return
            _diaryList.value = MemoryStore.load()
            memoryLoaded = true
        }

        @Synchronized
        fun appendDiary(note: String, role: String = DiaryEntry.ROLE_SYSTEM) {
            val nowMs = System.currentTimeMillis()
            val now = SimpleDateFormat("MM/dd HH:mm", Locale.KOREA).format(Date(nowMs))
            val entry = DiaryEntry(time = now, note = note, role = role, epochMs = nowMs)
            // 0.4.0: 시스템 기록(마이크 상태 등)이 대화 기억을 밀어내지 않도록 따로 센다.
            var talk = 0
            var sys = 0
            val updated = (listOf(entry) + _diaryList.value).filter { item ->
                if (item.role == DiaryEntry.ROLE_SYSTEM) {
                    sys++
                    sys <= MemoryStore.MAX_SYSTEM_ENTRIES
                } else {
                    talk++
                    talk <= MemoryStore.MAX_CONVERSATION_ENTRIES
                }
            }
            _diaryList.value = updated
            MemoryStore.save(updated)
        }

        /** 설정을 바꿨을 때 먼저 말 걸기 타이머를 다시 잡는다. */
        fun refreshTiming(context: Context) {
            if (!_isRunning.value) return
            val intent = Intent(context, JarvisService::class.java).apply {
                action = ACTION_REFRESH_TIMING
            }
            context.startService(intent)
        }

        /** 테스트용: 조건과 상관없이 지금 바로 먼저 말을 걸게 한다. */
        /** 화면 버튼으로 '같이 보기'를 시작한다. 서비스가 꺼져 있으면 효과음 + 안경 영상 미리보기만 연다. */
        fun startShare(context: Context) {
            if (_isRunning.value) {
                val intent = Intent(context, JarvisService::class.java).apply {
                    action = ACTION_SHARE_START
                }
                context.startService(intent)
            } else if (!GlassesLivePreview.isActive) {
                GlassesChime.playShareStart()
                GlassesLivePreview.start(context)
            }
        }

        /** '같이 보자' 공유 보기를 화면 버튼으로 끈다(종료 효과음 + 안경 스트림·Wi-Fi 정리). */
        fun stopShare(context: Context) {
            if (!_isRunning.value) return
            val intent = Intent(context, JarvisService::class.java).apply {
                action = ACTION_SHARE_STOP
            }
            context.startService(intent)
        }

        fun proactiveNow(context: Context) {
            if (!_isRunning.value) return
            val intent = Intent(context, JarvisService::class.java).apply {
                action = ACTION_PROACTIVE_NOW
            }
            context.startService(intent)
        }

        fun startService(context: Context) {
            val intent = Intent(context, JarvisService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, JarvisService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun setPersonality(context: Context, mode: JarvisPersonality) {
            _personality.value = mode
            JarvisPrefs.setPersonality(context, mode)
            val intent = Intent(context, JarvisService::class.java).apply {
                action = ACTION_SET_PERSONALITY
                putExtra(EXTRA_PERSONALITY, mode.name)
            }
            if (_isRunning.value) {
                context.startService(intent)
            }
        }

        /**
         * 0.6.1: 통화 녹음에서 만든 복제 성격을 활성으로 올리고, 지금 성격을 '성격 카피'(CLONED)로 바꾼다.
         * 서비스가 켜져 있으면 새 지시문·목소리를 그 자리에서 다시 맞춘다.
         */
        fun setClonedPersonaActive(context: Context, id: String) {
            PersonaCopyStore.init(context)
            PersonaCopyStore.setActive(context, id)
            applyClonedPersona(context)
        }

        /** 활성 복제 성격이 바뀌었을 때(저장·삭제·이름 변경 포함) 서비스의 말투·목소리를 다시 맞춘다. */
        fun applyClonedPersona(context: Context) {
            PersonaCopyStore.init(context)
            _personality.value = JarvisPersonality.CLONED
            JarvisPrefs.setPersonality(context, JarvisPersonality.CLONED)
            JarvisPrefs.markPersonalityChangedNow(context)
            if (_isRunning.value) {
                val intent = Intent(context, JarvisService::class.java).apply {
                    action = ACTION_SET_PERSONALITY
                    putExtra(EXTRA_PERSONALITY, JarvisPersonality.CLONED.name)
                    putExtra(EXTRA_PERSONA_FORCE, true)
                }
                context.startService(intent)
            }
        }

        /** 말 속도를 바꾸고, 켜져 있으면 바로 적용한다. */
        fun setSpeechSpeed(context: Context, speed: SpeechSpeed) {
            JarvisPrefs.setSpeechSpeed(context, speed)
            if (_isRunning.value) {
                val intent = Intent(context, JarvisService::class.java).apply {
                    action = ACTION_SET_SPEECH_SPEED
                }
                context.startService(intent)
            }
        }

        /** 마이크 민감도를 바꾸고, 켜져 있으면 마이크를 새 설정으로 다시 연다. */
        fun setSensitivity(context: Context, level: MicSensitivity) {
            JarvisPrefs.setSensitivity(context, level)
            if (_isRunning.value) {
                val intent = Intent(context, JarvisService::class.java).apply {
                    action = ACTION_REFRESH_TIMING
                }
                context.startService(intent)
            }
        }
    }
}
