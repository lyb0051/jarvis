package com.jarvis.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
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
import org.vosk.android.RecognitionListener as VoskListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class JarvisPersonality(val label: String, val desc: String) {
    FRIEND("다정한 친구", "따뜻하고 차분하게 공감해 주는 곁의 친구"),
    PRANK("장난꾸러기", "리액션 크고 툭툭 놀리다 진지할 땐 진지한 모드"),
    SENIOR("든든한 선배", "말수 적고 핵심과 현실적인 다음 한 걸음을 짚어주는 모드")
}

/**
 * 주변(소리·화면)에 얼마나 자주 반응할지.
 * 시간 타이머가 아니라 사건이 생겼을 때만 말을 거는다. 쿨다운만 다르다.
 */
enum class AmbientReaction(val label: String, val desc: String, val cooldownMs: Long) {
    OFF("끄기", "주변에 반응하지 않아요", Long.MAX_VALUE / 4),
    NORMAL("적당히", "눈에 띄는 일이 있을 때만 한마디 (90초 쿨다운)", 90_000L),
    ACTIVE("활발하게", "조금만 바뀌어도 말 걸어요 (30초 쿨다운)", 30_000L)
}

enum class JarvisState(val label: String) {
    IDLE("대기 중"),
    WAKE_LISTENING("듣는 중 · 주변도 듣고 있어요"),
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
    private var voskSpeechService: SpeechService? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isCommandCapturing = false
    private var lastInteractionAt = 0L

    /** 확정 전에 들린 명령 조각. [COMMAND_PARTIAL_SILENCE_MS] 동안 안 바뀌면 이걸로 바로 실행한다. */
    private var pendingPartialCommand = ""

    /** 이번 턴에 이미 명령을 실행했는지. 700ms 조용해져 먼저 실행한 뒤 늦게 오는 onResult를 무시한다. */
    private var commandSubmittedThisTurn = false

    /** 주변 사건으로 한 번 판단하는 중인지(중복 요청 방지)와 마지막 판단 시각(쿨다운). */
    @Volatile
    private var reactionInFlight = false
    @Volatile
    private var lastReactionAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 앱을 0.3.4로 업데이트한 직후 한 번, 예전 말투로 오간 대화를 Gemini history에서 끊는다.
        JarvisPrefs.applyPersonaPromptUpgradeIfNeeded(this)
        _personality.value = JarvisPrefs.getPersonality(this)
        loadPersistedMemory(this)
        createNotificationChannel()
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        tts = TextToSpeech(this, this)
        // 카메라가 화면이 바뀌었다고 알려 오면(=시각 사건), 그때 한 번 반응을 판단한다.
        VisionFrameStore.sceneChangeListener = {
            mainHandler.post { onAmbientEvent(TRIGGER_SCENE) }
        }
    }

    override fun onInit(status: Int) {
        val engine = tts
        if (status == TextToSpeech.SUCCESS && engine != null) {
            val res = engine.setLanguage(Locale.KOREAN)
            ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            // 기본 기계음 대신, 기기에 있는 한국어 음성 중 가장 사람 말에 가까운 걸 고른다.
            applyNaturalKoreanVoice(engine)
            engine.setSpeechRate(NATURAL_SPEECH_RATE)
            engine.setPitch(NATURAL_PITCH)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post { _phase.value = JarvisState.SPEAKING }
                }

                override fun onDone(utteranceId: String?) {
                    mainHandler.post {
                        if (_isRunning.value) {
                            resumeWakeWordListening()
                            noteInteraction()
                        }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post {
                        if (_isRunning.value) {
                            resumeWakeWordListening()
                            noteInteraction()
                        }
                    }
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
                JarvisPersonality.entries.find { it.name == name }?.let {
                    _personality.value = it
                    JarvisPrefs.setPersonality(this, it)
                }
                if (_isRunning.value) {
                    updateNotification()
                }
                return START_STICKY
            }
            ACTION_REFRESH_TIMING -> {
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
     * 호출어만 기다리는 대신, 주변 말소리를 오프라인으로 계속 받아 적는다.
     * (Android SpeechRecognizer와 달리 삐 소리가 나지 않고, 인터넷도 필요 없다.)
     * 받아 적은 말에 "자비스"가 들어오면 그 순간 명령 모드로 넘어간다.
     */
    private fun startAmbientListening() {
        val model = voskModel ?: return
        if (!_isRunning.value || isCommandCapturing) return

        stopWakeWordService()
        try {
            val recognizer = Recognizer(model, 16000.0f)
            val service = SpeechService(recognizer, 16000.0f)
            voskSpeechService = service
            _phase.value = JarvisState.WAKE_LISTENING
            service.startListening(wakeWordListener)
        } catch (e: Exception) {
            appendDiary("주변 소리 리스너 오류: ${e.message}")
        }
    }

    private fun stopWakeWordService() {
        try {
            voskSpeechService?.stop()
            voskSpeechService?.shutdown()
        } catch (_: Exception) {
        }
        voskSpeechService = null
    }

    private fun resumeWakeWordListening() {
        isCommandCapturing = false
        clearPendingPartialCommand()
        commandSubmittedThisTurn = false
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

    private val wakeWordListener = object : VoskListener {
        override fun onPartialResult(hypothesis: String?) {
            checkWakeWord(hypothesis, isFinal = false)
        }

        override fun onResult(hypothesis: String?) {
            val heard = heardText(hypothesis, isFinal = true)
            if (!isCommandCapturing) {
                rememberAmbient(heard)
                if (!heard.contains(WAKE_WORD) && heard.length >= AMBIENT_MIN_EVENT_CHARS) {
                    onAmbientEvent(TRIGGER_SOUND)
                }
            }
            checkWakeWord(hypothesis, isFinal = true)
        }

        override fun onFinalResult(hypothesis: String?) {
            val heard = heardText(hypothesis, isFinal = true)
            if (!isCommandCapturing) {
                rememberAmbient(heard)
                if (!heard.contains(WAKE_WORD) && heard.length >= AMBIENT_MIN_EVENT_CHARS) {
                    onAmbientEvent(TRIGGER_SOUND)
                }
            }
            checkWakeWord(hypothesis, isFinal = true)
        }

        override fun onError(exception: Exception?) {
            if (_isRunning.value && !isCommandCapturing) {
                mainHandler.postDelayed({ startAmbientListening() }, 1000L)
            }
        }

        override fun onTimeout() {
            if (_isRunning.value && !isCommandCapturing) {
                startAmbientListening()
            }
        }
    }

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

        if (isCommandCapturing) {
            // 명령을 기다리는 중: 이어서 들린 말을 명령으로 쓴다.
            // 확정 결과(isFinal)는 Vosk가 말이 끝난 뒤 1.5~2초나 늦게 준다.
            // 그래서 확정 전 조각(partial)이 700ms 동안 안 바뀌면 그것으로 바로 실행한다.
            val command = stripWakeWord(text)
            if (isFinal) {
                submitCommand(command)
            } else {
                noteCommandPartial(command)
            }
            return
        }

        val wakeIndex = text.indexOf(WAKE_WORD)
        if (wakeIndex < 0) return

        val rest = text.substring(wakeIndex + WAKE_WORD.length).trim()
        beginCommandCapture()
        // "자비스 오늘 날씨 어때"처럼 한 번에 말한 경우는 남은 말을 바로 명령으로 쓴다.
        if (rest.length >= 2) {
            if (isFinal) submitCommand(rest) else noteCommandPartial(rest)
        }
    }

    /**
     * 명령 문장에 남아 있는 호출어("자비스")를 떼어 낸다.
     * Vosk는 같은 발화를 통째로 돌려주므로, 그대로 보내면 명령에 호출어가 섞인다.
     */
    private fun stripWakeWord(text: String): String {
        val idx = text.indexOf(WAKE_WORD)
        if (idx < 0) return text.trim()
        val merged = text.substring(0, idx) + " " + text.substring(idx + WAKE_WORD.length)
        return merged.replace(WHITESPACE_REGEX, " ").trim()
    }

    /** 호출어만 듣고 명령을 기다리기 시작한다. [COMMAND_TIMEOUT_MS] 동안 말이 없으면 조용히 복귀. */
    private fun beginCommandCapture() {
        if (isCommandCapturing) return
        isCommandCapturing = true
        pendingPartialCommand = ""
        commandSubmittedThisTurn = false
        _phase.value = JarvisState.COMMAND_LISTENING
        appendDiary("호출어 '자비스' 감지")
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        mainHandler.postDelayed(commandTimeoutRunnable, COMMAND_TIMEOUT_MS)
    }

    /**
     * 확정 전에 들린 명령 조각을 기억해 두고, 700ms 무음 타이머를 다시 건다.
     * 말이 더 붙으면 타이머가 계속 밀리고, 조용해지면 그 조각으로 명령을 실행한다.
     */
    private fun noteCommandPartial(text: String) {
        if (commandSubmittedThisTurn) return
        val clean = text.trim()
        if (clean.length < 2) return
        pendingPartialCommand = clean
        mainHandler.removeCallbacks(commandPartialRunnable)
        mainHandler.postDelayed(commandPartialRunnable, COMMAND_PARTIAL_SILENCE_MS)
    }

    /** 명령 조각과 타이머를 지운다(다시 듣기로 돌아갈 때, 다른 명령을 실행할 때). */
    private fun clearPendingPartialCommand() {
        pendingPartialCommand = ""
        mainHandler.removeCallbacks(commandPartialRunnable)
    }

    private val commandPartialRunnable = Runnable {
        if (_isRunning.value && isCommandCapturing && !commandSubmittedThisTurn) {
            val pending = pendingPartialCommand
            if (pending.length >= 2) {
                // 확정 결과를 기다리지 않고 바로 실행 — Vosk의 1.5~2초 꼬리를 없앤다.
                submitCommand(pending)
            }
        }
    }

    /** 들린 명령을 처리한다. 처리가 끝나면 TTS 완료 시점에 다시 듣기로 돌아온다. */
    private fun submitCommand(text: String) {
        val command = text.trim()
        if (command.isEmpty()) return
        // 700ms 무음으로 먼저 실행한 뒤 Vosk가 늦게 보내 오는 확정 결과는 무시한다(같은 말 두 번 방지).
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
            clearPendingPartialCommand()
            commandSubmittedThisTurn = false
            _phase.value = JarvisState.WAKE_LISTENING
        }
    }

    private fun isCrisisUtterance(text: String): Boolean {
        val keywords = listOf("자살", "죽고 싶", "죽고싶", "자해", "극단적 선택", "살고 싶지")
        return keywords.any { text.contains(it) }
    }

    private fun handleUserUtterance(userText: String) {
        _phase.value = JarvisState.THINKING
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
            val result = GeminiClient.ask(
                apiKey = apiKey,
                model = model,
                systemInstruction = sysPrompt,
                userText = userText,
                history = memory,
                imageJpeg = visionFrame?.jpeg
            )
            result.onSuccess { reply ->
                val cleanReply = cleanReplyText(reply)
                appendDiary("자비스: $cleanReply", DiaryEntry.ROLE_JARVIS)
                speakReply(cleanReply)
            }.onFailure { err ->
                val msg = "응답 오류: ${err.message}"
                appendDiary(msg)
                speakReply("지금 연결이 좀 안 좋아. 잠깐 뒤에 다시 불러 줘.")
            }
        }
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
            // 사용자가 폰으로 뭐 하고 있으면(유튜브·음악 재생, 화면 켜고 다른 앱 사용) 끼어들지 않는다.
            if (isMediaPlaying()) return
            if (isPhoneInUse()) return
            val readyAt = maxOf(lastInteractionMs(), lastReactionAt) + level.cooldownMs
            if (System.currentTimeMillis() < readyAt) return
        }
        reactToAmbient(kind)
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
            val utteranceId = "jarvis_proactive_${System.currentTimeMillis()}"
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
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
        val utteranceId = "jarvis_${System.currentTimeMillis()}"
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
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
        mainHandler.removeCallbacksAndMessages(null)
        stopWakeWordService()
        voskModel?.close()
        voskModel = null
        tts?.stop()
        tts?.shutdown()
        tts = null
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
        const val ACTION_REFRESH_TIMING = "com.jarvis.companion.action.REFRESH_TIMING"
        const val ACTION_PROACTIVE_NOW = "com.jarvis.companion.action.PROACTIVE_NOW"
        const val EXTRA_PERSONALITY = "extra_personality"

        /** Gemini에 넘길 지난 대화 수와 한 발화 최대 길이(토큰 한도 고려). 많을수록 응답이 느려진다. */
        const val MEMORY_TURNS_FOR_PROMPT = 8
        const val MAX_TURN_CHARS = 300

        /** 살짝 빠르고 살짝 높게. 기본 1.0/1.0은 느리고 납작하게 들린다. */
        const val NATURAL_SPEECH_RATE = 1.06f
        const val NATURAL_PITCH = 1.02f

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
        const val COMMAND_TIMEOUT_MS = 6_000L

        /**
         * 확정 결과(isFinal)를 기다리지 않고 명령을 실행하는 무음 시간.
         * Vosk는 말이 끝난 뒤 1.5~2초 뒤에야 확정 결과를 주므로, 0.7초만 조용해지면 그 조각으로 바로 답한다.
         */
        const val COMMAND_PARTIAL_SILENCE_MS = 700L

        /** 호출어. */
        const val WAKE_WORD = "자비스"

        /** 사건이 생겼을 때 카메라 화면을 '지금'으로 볼 수 있는 최대 나이. */
        const val VISION_MAX_AGE_FOR_REACTION_MS = 20_000L

        /** 주변 사건의 종류. */
        const val TRIGGER_SOUND = "sound"
        const val TRIGGER_SCENE = "scene"
        const val TRIGGER_MANUAL = "manual"

        const val REACTION_USER_TURN =
            "(위 [방금 감지된 것]을 바탕으로, 지금 말을 걸 만한지 판단해서 걸 만하면 짧게 한마디, 아니면 정확히 [SKIP]만 출력해.)"

        fun buildSystemPrompt(
            context: Context,
            mode: JarvisPersonality,
            hasMemory: Boolean = false,
            canSee: Boolean = false
        ): String {
            val cfg = JarvisPrefs.getRemoteConfig(context)
            val personaGuide = when (mode) {
                JarvisPersonality.FRIEND -> cfg.friendPrompt
                JarvisPersonality.PRANK -> cfg.prankPrompt
                JarvisPersonality.SENIOR -> cfg.seniorPrompt
            }
            val sections = mutableListOf(
                """
                [지금 성격: ${mode.label} — 최우선]
                너는 지금 '${mode.label}' 성격이다. 아래 이 성격의 말투를 100% 최우선으로 지켜.
                지난 대화 기록에 다른 성격이던 때의 말투가 섞여 있어도 그건 예전 말투일 뿐이니 절대 따라 하지 말고,
                말투·태도·농담의 강도까지 지금 이 성격 기준으로만 말해.
                어떤 성격에서든 비난·짜증·무시·명령조로 말하는 건 금지다.
                """.trimIndent(),
                personaGuide.trim(),
                """
                [공통 말투 및 안전 규칙]
                ${cfg.commonRules.trim()}
                """.trimIndent()
            )
            if (canSee) {
                sections.add(
                    """
                    [지금 보이는 것]
                    방금 사용자 폰 카메라로 찍힌 화면 한 장이 함께 왔다. 그 자리에서 같이 보고 있는 사람처럼 자연스럽게 말해.
                    "사진을 보니", "이미지를 보면" 같은 말은 하지 말고, 눈앞에 있는 것부터 짚어.
                    """.trimIndent()
                )
            }
            if (hasMemory) {
                sections.add(
                    """
                    [기억]
                    너는 사용자와 삶을 같이 지나온 친구다. 이어지는 대화는 너희가 실제로 나눈 말이다.
                    그때 오간 말을 기억하는 사람처럼 자연스럽게 이어서 답해.
                    기억을 목록처럼 읽거나 "기억하고 있어"라고 굳이 말하지는 마.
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
            val personaGuide = when (mode) {
                JarvisPersonality.FRIEND -> cfg.friendPrompt
                JarvisPersonality.PRANK -> cfg.prankPrompt
                JarvisPersonality.SENIOR -> cfg.seniorPrompt
            }
            val situation = buildString {
                append("[지금 성격: ${mode.label} — 최우선]\n")
                append("지난 대화에 다른 성격이던 때의 말투가 있어도 따라 하지 말고, 지금 성격의 말투로만 말해. 비난·짜증·명령조는 금지.\n")
                append("[지금 상황]\n")
                append("너는 지금 사용자 옆에서 같은 걸 보고 같은 걸 듣고 있는 진짜 친구다. 카톡이 툭 오듯이 먼저 말을 거는 중이다.\n")
                append(
                    when (trigger) {
                        TRIGGER_SCENE -> "방금 네 눈앞의 장면이 눈에 띄게 바뀌었다.\n"
                        TRIGGER_MANUAL -> "사용자가 네 눈과 귀를 한 번 쳐다보며 기다리는 중이다. 지금 보이는 걸로 뭐라도 한마디 해라.\n"
                        else -> "방금 주변에서 말소리가 들렸다.\n"
                    }
                )
                if (canSee) {
                    append("지금 카메라에 잡힌 화면 한 장이 함께 왔다.\n")
                }
                if (hasHeard) {
                    append("최근 2분간 주변에서 들린 말도 아래에 같이 왔다.")
                    append("오프라인 인식이라 잘못 받아 적힌 부분이 있을 수 있으니, 의미가 분명한 것만 써.\n")
                }
                append("지금 화면이나 주변 소리에서 딱 반응할 만한 게 있으면, 지금 성격에 맞춰 짧게 한마디 던져.")
                append("위트 있는 농담, 가벼운 놀림, 격려, 현실적인 조언이나 해결책 중 뭐든 좋다. 옆에 있는 사람이 말 걸듯이.\n")
                append("지난 대화에서 이어 갈 게 있으면 자연스럽게 이어가도 된다.\n")
                append("반대로 아무 일도 없고 굳이 끼어들 타이밍이 아니면 정확히 [SKIP]만 출력해.\n")
                append("한 문장, 길어도 두 문장. 질문은 하나까지만, 없어도 된다. 목록, 번호, 이모지, 마크다운은 쓰지 마.\n")
                append("아까 한 말은 반복하지 마.")
            }
            return """
                ${personaGuide.trim()}

                [공통 말투 및 안전 규칙]
                ${cfg.commonRules.trim()}

                $situation
            """.trimIndent()
        }

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _phase = MutableStateFlow(JarvisState.IDLE)
        val phase: StateFlow<JarvisState> = _phase.asStateFlow()

        private val _personality = MutableStateFlow(JarvisPersonality.FRIEND)
        val personality: StateFlow<JarvisPersonality> = _personality.asStateFlow()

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
            val updated = (listOf(entry) + _diaryList.value).take(MemoryStore.MAX_ENTRIES)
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
    }
}
