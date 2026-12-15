package com.jarvis.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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

enum class JarvisState(val label: String) {
    IDLE("대기 중"),
    WAKE_LISTENING("호출어 '자비스' 대기 중"),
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

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var voskModel: Model? = null
    private var voskSpeechService: SpeechService? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isCommandCapturing = false
    private var lastInteractionAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _personality.value = JarvisPrefs.getPersonality(this)
        loadPersistedMemory(this)
        createNotificationChannel()
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale.KOREAN)
            ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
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
                scheduleProactiveCheck()
                return START_STICKY
            }
            ACTION_PROACTIVE_NOW -> {
                if (_isRunning.value) speakProactively()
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
        scheduleProactiveCheck()
    }

    private fun stopJarvis() {
        _isRunning.value = false
        _phase.value = JarvisState.IDLE
        isCommandCapturing = false
        mainHandler.removeCallbacks(proactiveRunnable)
        stopWakeWordService()
        destroyCommandRecognizer()
        tts?.stop()
        appendDiary("자비스 OFF")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun initVoskAndListen() {
        if (voskModel != null) {
            startWakeWordGrammar()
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
                    appendDiary("호출어 '자비스' 준비 완료")
                    startWakeWordGrammar()
                }
            },
            { exception ->
                appendDiary("Vosk 모델 로드 실패: ${exception.message}")
            }
        )
    }

    private fun startWakeWordGrammar() {
        val model = voskModel ?: return
        if (!_isRunning.value || isCommandCapturing) return

        stopWakeWordService()
        try {
            val grammarJson = """["자비스", "[unk]"]"""
            val recognizer = Recognizer(model, 16000.0f, grammarJson)
            val service = SpeechService(recognizer, 16000.0f)
            voskSpeechService = service
            _phase.value = JarvisState.WAKE_LISTENING
            service.startListening(wakeWordListener)
        } catch (e: Exception) {
            appendDiary("호출어 리스너 오류: ${e.message}")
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
        if (_isRunning.value) {
            startWakeWordGrammar()
        }
    }

    private val wakeWordListener = object : VoskListener {
        override fun onPartialResult(hypothesis: String?) {
            checkWakeWord(hypothesis, isFinal = false)
        }

        override fun onResult(hypothesis: String?) {
            checkWakeWord(hypothesis, isFinal = true)
        }

        override fun onFinalResult(hypothesis: String?) {
            checkWakeWord(hypothesis, isFinal = true)
        }

        override fun onError(exception: Exception?) {
            if (_isRunning.value && !isCommandCapturing) {
                mainHandler.postDelayed({ startWakeWordGrammar() }, 1000L)
            }
        }

        override fun onTimeout() {
            if (_isRunning.value && !isCommandCapturing) {
                startWakeWordGrammar()
            }
        }
    }

    private fun checkWakeWord(jsonStr: String?, isFinal: Boolean) {
        if (jsonStr.isNullOrBlank() || !_isRunning.value || isCommandCapturing) return
        try {
            val obj = JSONObject(jsonStr)
            val text = obj.optString(if (isFinal) "text" else "partial", "").trim()
            if (text.contains("자비스")) {
                isCommandCapturing = true
                stopWakeWordService()
                mainHandler.post {
                    appendDiary("호출어 '자비스' 감지")
                    startCommandRecognition()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun startCommandRecognition() {
        if (!_isRunning.value) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            appendDiary("폰 음성인식 엔진 사용 불가 — 호출어 대기로 복귀")
            resumeWakeWordListening()
            return
        }

        destroyCommandRecognizer()
        _phase.value = JarvisState.COMMAND_LISTENING

        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer = recognizer

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                _phase.value = JarvisState.THINKING
            }

            override fun onError(error: Int) {
                appendDiary("음성 인식 종료(코드 $error) — 호출어 대기로 복귀")
                destroyCommandRecognizer()
                resumeWakeWordListening()
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val spoken = matches?.firstOrNull()?.trim().orEmpty()
                destroyCommandRecognizer()
                if (spoken.isEmpty()) {
                    resumeWakeWordListening()
                } else {
                    handleUserUtterance(spoken)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        recognizer.startListening(intent)
    }

    private fun destroyCommandRecognizer() {
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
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
            val safeMsg = "지금 많이 힘들구나. 혼자 버티려 하지 말고 자살예방상담전화 109에 꼭 연락해 줘."
            appendDiary("자비스: $safeMsg", DiaryEntry.ROLE_JARVIS)
            speakReply(safeMsg)
            return
        }

        val apiKey = JarvisPrefs.getApiKey(this)
        val model = JarvisPrefs.getModel(this)
        val sysPrompt = buildSystemPrompt(this, _personality.value, hasMemory = memory.isNotEmpty())

        serviceScope.launch {
            val result = GeminiClient.ask(
                apiKey = apiKey,
                model = model,
                systemInstruction = sysPrompt,
                userText = userText,
                history = memory
            )
            result.onSuccess { reply ->
                val cleanReply = cleanReplyText(reply)
                appendDiary("자비스: $cleanReply", DiaryEntry.ROLE_JARVIS)
                speakReply(cleanReply)
            }.onFailure { err ->
                val msg = "응답 오류: ${err.message}"
                appendDiary(msg)
                speakReply("지금 연결이 조금 불안해. 잠깐 뒤에 다시 불러줘.")
            }
        }
    }

    private fun cleanReplyText(reply: String): String = reply
        .replace("*", "")
        .replace("#", "")
        .replace("-", " ")
        .trim()

    /** 기억에서 Gemini에 넘길 지난 대화를 만든다. */
    private fun recentTurns(limit: Int): List<ChatTurn> =
        MemoryStore.recentConversation(limit).mapNotNull { entry ->
            val text = entry.note
                .removePrefix("나: ")
                .removePrefix("자비스: ")
                .trim()
            if (text.isEmpty()) return@mapNotNull null
            val role = if (entry.role == DiaryEntry.ROLE_JARVIS) "model" else "user"
            ChatTurn(role, text.take(MAX_TURN_CHARS))
        }

    // ---------- 먼저 말 걸기 ----------

    private val proactiveRunnable = Runnable { maybeSpeakFirst() }

    private fun lastInteractionMs(): Long =
        maxOf(lastInteractionAt, JarvisPrefs.getLastInteractionAt(this))

    /** 대화가 오가거나 자비스가 말을 마쳤을 때 호출. 조용한 시간 카운트를 다시 시작한다. */
    private fun noteInteraction() {
        lastInteractionAt = System.currentTimeMillis()
        JarvisPrefs.setLastInteractionAt(this, lastInteractionAt)
        scheduleProactiveCheck()
    }

    /** 마지막 대화 + 설정된 조용한 시간이 지나는 시점에 확인 한 번 예약. */
    private fun scheduleProactiveCheck() {
        mainHandler.removeCallbacks(proactiveRunnable)
        if (!_isRunning.value) return
        if (!JarvisPrefs.isProactiveEnabled(this)) return
        val idleMs = JarvisPrefs.getProactiveIdleMinutes(this) * 60_000L
        val base = lastInteractionMs().takeIf { it > 0L } ?: System.currentTimeMillis()
        val delay = (base + idleMs - System.currentTimeMillis()).coerceAtLeast(10_000L)
        mainHandler.postDelayed(proactiveRunnable, delay)
    }

    /** 보수적 규칙 검사: 대화 중이거나, 밤이거나, 하루 횟수를 넘었으면 말 걸지 않는다. */
    private fun maybeSpeakFirst() {
        if (!_isRunning.value || !JarvisPrefs.isProactiveEnabled(this)) return

        val busy = isCommandCapturing ||
            _phase.value == JarvisState.COMMAND_LISTENING ||
            _phase.value == JarvisState.THINKING ||
            _phase.value == JarvisState.SPEAKING
        if (busy) {
            mainHandler.postDelayed(proactiveRunnable, 30_000L)
            return
        }

        val now = System.currentTimeMillis()
        val idleMs = JarvisPrefs.getProactiveIdleMinutes(this) * 60_000L
        val last = lastInteractionMs()
        if (last > 0L && now - last < idleMs) {
            scheduleProactiveCheck()
            return
        }

        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (hour >= NIGHT_START_HOUR || hour < NIGHT_END_HOUR) {
            mainHandler.postDelayed(proactiveRunnable, 30 * 60_000L)
            return
        }

        if (JarvisPrefs.getProactiveCountToday(this) >= JarvisPrefs.PROACTIVE_DAILY_LIMIT) {
            mainHandler.postDelayed(proactiveRunnable, 60 * 60_000L)
            return
        }

        val lastProactive = JarvisPrefs.getLastProactiveAt(this)
        val sinceLast = now - lastProactive
        if (lastProactive > 0L && sinceLast < MIN_PROACTIVE_GAP_MS) {
            mainHandler.postDelayed(proactiveRunnable, MIN_PROACTIVE_GAP_MS - sinceLast)
            return
        }

        speakProactively()
    }

    /** 최근 기억을 참고한 한 문장으로 먼저 말을 건다. */
    private fun speakProactively() {
        if (!_isRunning.value) return
        _phase.value = JarvisState.THINKING
        val memory = recentTurns(MEMORY_TURNS_FOR_PROMPT)
        val apiKey = JarvisPrefs.getApiKey(this)
        if (apiKey.isBlank()) {
            deliverProactiveMessage(fallbackProactiveLine())
            return
        }
        val model = JarvisPrefs.getModel(this)
        val prompt = buildProactivePrompt(this, _personality.value)
        serviceScope.launch {
            val outcome = GeminiClient.ask(
                apiKey = apiKey,
                model = model,
                systemInstruction = prompt,
                userText = PROACTIVE_USER_TURN,
                history = memory
            )
            val text = outcome.getOrNull()
                ?.let { cleanReplyText(it) }
                ?.takeIf { it.isNotBlank() }
                ?: fallbackProactiveLine()
            deliverProactiveMessage(text)
        }
    }

    private fun fallbackProactiveLine(): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return when {
            hour < 11 -> "좋은 아침이야, 오늘은 좀 어때?"
            hour < 18 -> "심심해서 그런데, 뭐 하고 있어?"
            else -> "오늘 하루는 어땠어?"
        }
    }

    private fun deliverProactiveMessage(text: String) {
        if (!_isRunning.value) return
        JarvisPrefs.markProactiveSpoken(this)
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
        mainHandler.removeCallbacksAndMessages(null)
        stopWakeWordService()
        destroyCommandRecognizer()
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

        /** Gemini에 넘길 지난 대화 수와 한 발화 최대 길이(토큰 한도 고려). */
        const val MEMORY_TURNS_FOR_PROMPT = 15
        const val MAX_TURN_CHARS = 300

        /** 밤 시간대(23시~07시)에는 먼저 말을 걸지 않는다. */
        const val NIGHT_START_HOUR = 23
        const val NIGHT_END_HOUR = 7

        /** 먼저 말 걸기 사이 최소 간격. */
        const val MIN_PROACTIVE_GAP_MS = 45 * 60 * 1000L

        const val PROACTIVE_USER_TURN =
            "(지금은 조용한 시간이다. 지난 대화를 떠올리며 네가 먼저 한 문장으로 말을 걸어라.)"

        fun buildSystemPrompt(
            context: Context,
            mode: JarvisPersonality,
            hasMemory: Boolean = false
        ): String {
            val cfg = JarvisPrefs.getRemoteConfig(context)
            val personaGuide = when (mode) {
                JarvisPersonality.FRIEND -> cfg.friendPrompt
                JarvisPersonality.PRANK -> cfg.prankPrompt
                JarvisPersonality.SENIOR -> cfg.seniorPrompt
            }
            val base = """
                $personaGuide

                [공통 말투 및 안전 규칙]
                ${cfg.commonRules}
            """.trimIndent()
            if (!hasMemory) return base
            val memoryGuide = """
                [기억]
                너는 사용자와 삶을 함께 살아가는 친구다. 이어지는 contents는 너희가 실제로 나눈 지난 대화다.
                사용자가 그때 한 말과 네가 한 말을 기억하고 있다는 듯이 자연스럽게 이어서 답해.
                기억을 목록처럼 읽거나 "기억하고 있어"라고 굳이 말하지는 마.
            """.trimIndent()
            return base + "\n\n" + memoryGuide
        }

        /** 먼저 말을 걸 때 쓰는 프롬프트: 짧은 한 문장, 지난 기억 참고. */
        fun buildProactivePrompt(context: Context, mode: JarvisPersonality): String {
            val cfg = JarvisPrefs.getRemoteConfig(context)
            val personaGuide = when (mode) {
                JarvisPersonality.FRIEND -> cfg.friendPrompt
                JarvisPersonality.PRANK -> cfg.prankPrompt
                JarvisPersonality.SENIOR -> cfg.seniorPrompt
            }
            return """
                $personaGuide

                [공통 말투 및 안전 규칙]
                ${cfg.commonRules}

                [지금 상황]
                사용자와 조용한 시간이 꽤 이어졌다. 지금은 네가 먼저 말을 걸 차례다.
                지난 대화 기억을 참고해서 사용자가 부담 없이 답할 수 있는 한 문장(길어도 두 문장)으로 말을 걸어라.
                안부를 묻거나 지난 대화에서 나온 일을 자연스럽게 꺼내라. 질문은 하나만.
                목록, 번호, 이모지, 마크다운은 쓰지 마. "기억하고 있어"처럼 기억을 설명하지 말고 그냥 아는 사람처럼 말해.
            """.trimIndent()
        }

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _phase = MutableStateFlow(JarvisState.IDLE)
        val phase: StateFlow<JarvisState> = _phase.asStateFlow()

        private val _personality = MutableStateFlow(JarvisPersonality.FRIEND)
        val personality: StateFlow<JarvisPersonality> = _personality.asStateFlow()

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
