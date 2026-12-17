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
import kotlinx.coroutines.launch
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
    SENIOR("든든한 선배", "말수 적고 핵심과 현실적인 다음 한 걸음을 짚어주는 모드")
}

/**
 * 주변(소리·화면)에 얼마나 자주 반응할지.
 * 시간 타이머가 아니라 사건이 생겼을 때만 말을 거는다. 쿨다운만 다르다.
 */
enum class AmbientReaction(val label: String, val desc: String, val cooldownMs: Long) {
    OFF("끄기", "주변에 반응하지 않아요", Long.MAX_VALUE / 4),
    NORMAL("적당히", "혼잣말이나 눈에 띄는 일이 있을 때만 가끔 한마디 (최소 3분 간격)", 180_000L),
    ACTIVE("활발하게", "말 걸 거리가 보이면 자주 말 걸어요 (최소 1분 간격)", 60_000L)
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
    FAR("멀리", "스피커폰처럼 2m 밖에서", 3.6f, 0.0)
}

enum class JarvisState(val label: String) {
    IDLE("대기 중"),
    WAKE_LISTENING("듣는 중 · '자비스' 부르면 대답해요"),
    COMMAND_LISTENING("말씀하세요 (듣는 중...)"),
    THINKING("생각 중..."),
    SPEAKING("말하는 중...")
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

    /** 우리가 직접 연 마이크와 Vosk 인식기. 원거리용 프리게인·음량 측정을 위해 직접 다룬다. */
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile
    private var captureFlag: java.util.concurrent.atomic.AtomicBoolean? = null

    /** 호출어 '자비스'가 확인된 턴인지. 확인 없이는 어떤 발화도 명령으로 실행하지 않는다. */
    private var wakeWordConfirmed = false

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

    /** "자비스"를 알아들었다는 짧은 '띵'. 대답 전에 들은 걸 바로 알 수 있게. */
    private var toneGenerator: ToneGenerator? = null

    private fun playWakeTone() {
        try {
            val gen = toneGenerator ?: ToneGenerator(AudioManager.STREAM_MUSIC, WAKE_TONE_VOLUME).also {
                toneGenerator = it
            }
            gen.startTone(ToneGenerator.TONE_PROP_ACK, WAKE_TONE_MS)
        } catch (_: Exception) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 앱을 0.3.4로 업데이트한 직후 한 번, 예전 말투로 오간 대화를 Gemini history에서 끊는다.
        JarvisPrefs.applyPersonaPromptUpgradeIfNeeded(this)
        _personality.value = JarvisPrefs.getPersonality(this)
        loadPersistedMemory(this)
        LongTermMemory.init(this)
        createNotificationChannel()
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        initTts()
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
        if (!_isRunning.value || !ttsReady || tts == null) return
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
            appendDiary("TTS 성격 프로필: ${_personality.value.label} — $applied")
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
                    val changed = _personality.value != mode || lastPersonaTtsMode != mode
                    _personality.value = mode
                    JarvisPrefs.setPersonality(this, mode)
                    // 성격이 바뀌면 그 자리에서 목소리(피치·속도·보이스)부터 바꾼다.
                    val applied = tts?.let { applyPersonaTts(it, mode) }
                    val announcedFirst = lastPersonaTtsMode == null
                    lastPersonaTtsMode = mode
                    if (changed) {
                        // 바뀐 게 화면에서도 보이게 일기에 남긴다(일기장 화면에 그대로 뜬다).
                        appendDiary(
                            "성격 변경 → ${mode.label}: 지금부터 ${mode.label} 말투로 말합니다" +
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
                // 민감도/설정이 바뀌었을 때 마이크를 새 설정으로 다시 연다.
                if (_isRunning.value && !isCommandCapturing && !micYielded) {
                    startAmbientListening()
                }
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
        appendDiary("자비스 ON (${_personality.value.label})")
        if (lastInteractionAt <= 0L) {
            lastInteractionAt = System.currentTimeMillis()
        }

        val notification = buildNotification()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )

        initVoskAndListen()
    }

    private fun stopJarvis() {
        _isRunning.value = false
        _phase.value = JarvisState.IDLE
        isCommandCapturing = false
        pendingPartialCommand = ""
        commandSubmittedThisTurn = false
        mainHandler.removeCallbacksAndMessages(null)
        reactionInFlight = false
        stopWakeWordService()
        tts?.stop()
        appendDiary("자비스 OFF")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun initVoskAndListen() {
        if (voskModel != null) {
            startAmbientListening()
            return
        }
        appendDiary("오프라인 한국어 호출어 모델 로딩 중...")
        StorageService.unpack(
            this,
            "model-ko",
            "model-dir",
            { unpackedModel ->
                voskModel = unpackedModel
                if (_isRunning.value) {
                    appendDiary("주변 소리 듣기 준비 완료")
                    startAmbientListening()
                }
            },
            { exception ->
                appendDiary("Vosk 모델 로드 실패: ${exception.message}")
            }
        )
    }

    /**
     * 마이크를 열어 듣기 시작한다. 받아 적은 말에 "자비스"가 들어오면 그 순간 명령 모드로 넘어간다.
     * Vosk 기본 리스너 대신 AudioRecord를 직접 다루는 이유는
     * (1) AGC가 붙은 VOICE_RECOGNITION 입력을 쓰고, (2) 인식기에 넣기 전에 소리를 키우고(프리게인),
     * (3) 지금 들어오는 음량을 화면에 보여 주기 위해서다.
     */
    private fun startAmbientListening() {
        val model = voskModel ?: return
        if (!_isRunning.value || isCommandCapturing || micYielded || isGoogleHandoffActive()) return

        stopWakeWordService()
        if (!hasMicPermission()) {
            appendDiary("마이크 권한이 없어 듣지 못합니다")
            return
        }
        val sensitivity = JarvisPrefs.getSensitivity(this)
        val record = createAudioRecord()
        if (record == null) {
            appendDiary("마이크를 열지 못했습니다 — 다른 앱이 쓰고 있으면 끝난 뒤 다시 시도합니다")
            return
        }
        val recognition = try {
            Recognizer(model, SAMPLE_RATE.toFloat())
        } catch (e: Exception) {
            try {
                record.release()
            } catch (_: Exception) {
            }
            appendDiary("음성 인식기를 열지 못했습니다: ${e.message}")
            return
        }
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
            appendDiary("마이크를 시작하지 못했습니다: ${e.message}")
            return
        }
        val agcEffect = createAgc(record)
        val nsEffect = createNoiseSuppressor(record)
        val flag = java.util.concurrent.atomic.AtomicBoolean(true)
        audioRecord = record
        captureFlag = flag
        _phase.value = JarvisState.WAKE_LISTENING
        captureThread = Thread(
            { captureLoop(recognition, record, sensitivity, agcEffect, nsEffect, flag) },
            "jarvis-mic"
        ).apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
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

    private fun createNoiseSuppressor(record: AudioRecord): NoiseSuppressor? = try {
        NoiseSuppressor.create(record.audioSessionId)?.also { it.enabled = false }
    } catch (_: Exception) {
        null
    }

    /**
     * 마이크에서 100ms씩 읽어 프리게인(민감도별 배율)을 곱하고 Vosk에 넣는다.
     * 음량(RMS)이 너무 작으면 민감도별 게이트로 걸러 낸다 — '멀리'는 게이트 없이 전부 넣는다.
     */
    private fun captureLoop(
        recognition: Recognizer,
        record: AudioRecord,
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
        try {
            while (running.get()) {
                val read = record.read(samples, 0, samples.size)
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
            mainHandler.post { _inputLevel.value = 0f }
            // 누가 멈추라고 하지 않았는데 끝났으면(오류 등) 1초 뒤 스스로 다시 살아난다.
            if (unexpectedStop && _isRunning.value && !micYielded && !isGoogleHandoffActive()) {
                mainHandler.postDelayed({
                    if (_isRunning.value && !isCommandCapturing && !micYielded && !isGoogleHandoffActive()) {
                        startAmbientListening()
                    }
                }, 1000L)
            }
        }
    }

    /** Vosk 결과를 기존 호출어·주변인식 로직으로 넘긴다(예전 리스너와 동일한 순서). */
    private fun handleCaptureJson(json: String?, isFinal: Boolean) {
        if (!isFinal) {
            checkWakeWord(json, isFinal = false)
            return
        }
        val heard = heardText(json, isFinal = true)
        if (!isCommandCapturing) {
            rememberAmbient(heard)
            if (!containsWakeWord(heard) && heard.length >= AMBIENT_MIN_EVENT_CHARS) {
                onAmbientEvent(TRIGGER_SOUND)
            }
        }
        checkWakeWord(json, isFinal = true)
    }

    private fun stopWakeWordService() {
        captureFlag?.set(false)
        captureFlag = null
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
            val command = stripWakeWord(text)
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
    private fun beginCommandCapture() {
        if (isCommandCapturing) return
        isCommandCapturing = true
        wakeWordConfirmed = true
        pendingPartialCommand = ""
        commandSubmittedThisTurn = false
        _phase.value = JarvisState.COMMAND_LISTENING
        playWakeTone()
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
        val command = text.trim()
        if (command.isEmpty()) return
        // 호출어 없이 들어온 명령은 '호출어 없이 대답'을 직접 켠 경우에만 실행한다.
        if (viaWakeWord && !wakeWordConfirmed) return
        // 말 끝 대기만큼 조용해져 먼저 실행한 뒤 Vosk가 늦게 보내 오는 확정 결과는 무시한다(같은 말 두 번 방지).
        if (commandSubmittedThisTurn) return
        commandSubmittedThisTurn = true
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        clearPendingPartialCommand()
        isCommandCapturing = true
        _phase.value = JarvisState.THINKING
        handleUserUtterance(command)
    }

    private val commandTimeoutRunnable = Runnable {
        if (_isRunning.value && _phase.value == JarvisState.COMMAND_LISTENING) {
            isCommandCapturing = false
            wakeWordConfirmed = false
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
        lastUserAskedToRemember = userText.contains("기억해") || userText.contains("기억 해") ||
            userText.contains("잊지 마")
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
        // 카메라가 켜져 있으면 방금 본 화면 한 장을 같이 보낸다. 꺼져 있으면 예전처럼 말만.
        val visionFrame = VisionFrameStore.latestFrame()
        if (visionFrame != null) {
            appendDiary("${visionFrame.source} 화면 한 장 함께 봄")
        }
        val sysPrompt = buildSystemPrompt(
            context = this,
            mode = _personality.value,
            hasMemory = memory.isNotEmpty(),
            canSee = visionFrame != null
        )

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
        replySpeechStarted = false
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
        val clean = cleanReplyText(rawSentence)
        if (clean.isBlank()) return
        val engine = tts
        if (!ttsReady || engine == null) return
        val mode = if (replySpeechStarted) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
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
        val spoken = engine.speak(clean, mode, null, utteranceId)
        if (spoken == TextToSpeech.SUCCESS) {
            noteSpeechQueued(clean)
        }
    }

    /** 큐에 말이 남아 있는 동안은 듣기로 돌아가지 않도록 세고, 안전장치 시각을 다시 잡는다. */
    private fun noteSpeechQueued(text: String) {
        pendingSpeech++
        speechEtaMs += 1_200L + text.length * 130L
        mainHandler.removeCallbacks(speechWatchdogRunnable)
        mainHandler.postDelayed(speechWatchdogRunnable, speechEtaMs + 3_000L)
    }

    /** 큐 상태를 비운다(다시 듣기로 돌아갈 때, 새 답을 시작할 때). */
    private fun dropSpeechQueue() {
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
        // 아직 답이 오는 중이거나 다음 문장이 큐에 남아 있으면 복귀하지 않는다.
        if (replyStreamActive) return
        if (pendingSpeech > 0) return
        // 마지막으로 넣은 발화가 아니면(중간 문장) 여기서 끝내지 않는다.
        if (utteranceId != lastUtteranceId) return
        dropSpeechQueue()
        resumeWakeWordListening()
        noteInteraction()
    }

    /** 스트리밍이 끝났을 때: 남은 마지막 문장을 이어 말하고, 전체 답은 일기에 한 번만 남긴다. */
    private fun finishStreamingReply(fullReply: String) {
        if (!_isRunning.value) return
        replyStreamActive = false
        flushReadySentences(force = true)
        val complete = replyFullText.toString().ifBlank { fullReply }
        val clean = cleanReplyText(complete)
        if (clean.isBlank()) {
            failStreamingReply(IllegalStateException("빈 응답 수신"))
            return
        }
        appendDiary("자비스: $clean", DiaryEntry.ROLE_JARVIS)
        updateLongTermMemory(force = lastUserAskedToRemember)
        if (!ttsReady) {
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
        if (replyStreamActive) return
        if (pendingSpeech > 0) return
        dropSpeechQueue()
        resumeWakeWordListening()
        noteInteraction()
    }

    /**
     * Gemini가 쓴 답을 소리 내어 읽기 좋은 말로 다듬는다.
     * 마크다운, 이모지, ㅋㅋ, (웃음) 같은 지문이 TTS에서 "별표", "웃는 얼굴"처럼 읽히지 않도록.
     */
    private fun cleanReplyText(reply: String): String {
        var text = reply.trim()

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
        if (!micYielded) {
            val busy = isInPhoneCall() || isGoogleHandoffActive() || isOurCaptureSilenced()
            if (busy) {
                micYielded = true
                micYieldedAt = now
                appendDiary("다른 앱이 마이크를 쓰는 중 — 잠시 양보합니다")
                stopWakeWordService()
            }
            return
        }
        val stillBusy = isInPhoneCall() || isGoogleHandoffActive() ||
            (otherAppsRecording() && now - micYieldedAt < MIC_YIELD_RETRY_MS)
        if (!stillBusy) {
            micYielded = false
            appendDiary("마이크가 비어서 다시 듣습니다")
            if (_isRunning.value && !isCommandCapturing) startAmbientListening()
        }
    }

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

    private fun deliverReactionMessage(text: String) {
        if (!_isRunning.value) return
        appendDiary("자비스: $text", DiaryEntry.ROLE_JARVIS)
        if (ttsReady && tts != null) {
            isCommandCapturing = true
            stopWakeWordService()
            _phase.value = JarvisState.SPEAKING
            dropSpeechQueue()
            val utteranceId = newUtteranceId(UTTERANCE_PROACTIVE_PREFIX)
            lastUtteranceId = utteranceId
            val spoken = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (spoken == TextToSpeech.SUCCESS) {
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
        if (!ttsReady || tts == null) {
            resumeWakeWordListening()
            return
        }
        // 자비스 목소리를 다시 주워듣지 않도록, 말하는 동안은 마이크 듣기를 끈다(TTS가 끝나면 다시 켜진다).
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        stopWakeWordService()
        _phase.value = JarvisState.SPEAKING
        dropSpeechQueue()
        val utteranceId = newUtteranceId(UTTERANCE_REPLY_PREFIX)
        lastUtteranceId = utteranceId
        val spoken = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (spoken == TextToSpeech.SUCCESS) {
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
            .setContentText("${_personality.value.label} · ${_phase.value.label}")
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

    override fun onDestroy() {
        _isRunning.value = false
        VisionFrameStore.sceneChangeListener = null
        unregisterMicYieldWatcher()
        mainHandler.removeCallbacksAndMessages(null)
        stopWakeWordService()
        voskModel?.close()
        voskModel = null
        tts?.stop()
        tts?.shutdown()
        tts = null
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
        const val EXTRA_PERSONALITY = "extra_personality"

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

        /** 기기 기본 TTS 대신 Google TTS를 먼저 쓴다(한국어 neural 음성). */
        const val GOOGLE_TTS_ENGINE = "com.google.android.tts"

        /** 다른 앱의 마이크 사용을 다시 확인하는 간격(콜백 대신 폴링). */
        const val MIC_YIELD_POLL_MS = 2_000L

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
         * 호출어로 인정하는 표현(0.4.0).
         * Vosk 한국어 소형 모델 사전에는 '자비스'가 없어서 "자 비스", "잡이 스", "재비스"처럼
         * 띄어 쓰거나 비슷한 소리로 받아 적는다. 예전엔 붙여 쓴 4가지만 찾아서 불러도 대답을 안 했다.
         * 이제 글자 사이 띄어쓰기와 비슷한 소리를 모두 허용한다.
         */
        private val WAKE_WORD_REGEX = Regex("(자|쟈|차|재|잡|잣|짜)\\s*(비|삐|피|빗|이)\\s*(스|쓰|수|쑤|츠|즈)")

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

        /** TTS 발화 ID 앞부분(마지막 발화인지 구분하는 데 쓴다). */
        private const val UTTERANCE_REPLY_PREFIX = "jarvis_reply_"
        private const val UTTERANCE_PROACTIVE_PREFIX = "jarvis_proactive_"

        /** 연결이 안 좋아 아무 답도 못 받았을 때 대신 건네는 한마디. */
        const val CONNECTION_FALLBACK_LINE = "지금 연결이 좀 안 좋아. 잠깐 뒤에 다시 불러 줘."

        /** 호출어. */
        const val WAKE_WORD = "자비스"

        /** 호출 확인음 크기(0~100)와 길이(ms). */
        const val WAKE_TONE_VOLUME = 70
        const val WAKE_TONE_MS = 150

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
        }

        fun buildSystemPrompt(
            context: Context,
            mode: JarvisPersonality,
            hasMemory: Boolean = false,
            canSee: Boolean = false
        ): String {
            val cfg = JarvisPrefs.getRemoteConfig(context)
            LongTermMemory.init(context)
            val sections = mutableListOf(
                cfg.commonRules.trim(),
                personaGuide(cfg, mode).trim(),
                """
                [지금 성격은 '${mode.label}']
                지난 대화에 다른 말투가 섞여 있어도 따라 하지 말고, 위 '${mode.label}' 말투와 공통 원칙으로만 말해.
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
            val facts = LongTermMemory.promptBlock()
            if (facts.isNotBlank()) sections.add(facts)
            if (canSee) {
                sections.add(
                    """
                    [지금 보이는 것]
                    방금 사용자 카메라에 보인 화면 한 장이 같이 왔다. 옆에서 같이 보고 있는 사람처럼 말해.
                    "사진을 보니" 같은 말은 하지 말고, 눈앞에 있는 것부터 짚어. 질문과 상관없으면 굳이 화면 얘기는 안 해도 돼.
                    """.trimIndent()
                )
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
