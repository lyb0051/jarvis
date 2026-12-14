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
    val note: String
)

class JarvisService : Service(), TextToSpeech.OnInitListener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var voskModel: Model? = null
    private var voskSpeechService: SpeechService? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isCommandCapturing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _personality.value = JarvisPrefs.getPersonality(this)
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
                        if (_isRunning.value) resumeWakeWordListening()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    mainHandler.post {
                        if (_isRunning.value) resumeWakeWordListening()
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
        appendDiary("나: $userText")

        if (isCrisisUtterance(userText)) {
            val safeMsg = "지금 많이 힘들구나. 혼자 버티려 하지 말고 자살예방상담전화 109에 꼭 연락해 줘."
            appendDiary("자비스: $safeMsg")
            speakReply(safeMsg)
            return
        }

        val apiKey = JarvisPrefs.getApiKey(this)
        val model = JarvisPrefs.getModel(this)
        val sysPrompt = buildSystemPrompt(this, _personality.value)

        serviceScope.launch {
            val result = GeminiClient.ask(
                apiKey = apiKey,
                model = model,
                systemInstruction = sysPrompt,
                userText = userText
            )
            result.onSuccess { reply ->
                val cleanReply = reply
                    .replace("*", "")
                    .replace("#", "")
                    .replace("-", " ")
                    .trim()
                appendDiary("자비스: $cleanReply")
                speakReply(cleanReply)
            }.onFailure { err ->
                val msg = "응답 오류: ${err.message}"
                appendDiary(msg)
                speakReply("지금 연결이 조금 불안해. 잠깐 뒤에 다시 불러줘.")
            }
        }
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

        const val ACTION_START = "com.jarvis.companion.action.START"
        const val ACTION_STOP = "com.jarvis.companion.action.STOP"
        const val ACTION_SET_PERSONALITY = "com.jarvis.companion.action.SET_PERSONALITY"
        const val EXTRA_PERSONALITY = "extra_personality"

        fun buildSystemPrompt(context: Context, mode: JarvisPersonality): String {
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

        fun appendDiary(note: String) {
            val now = SimpleDateFormat("MM/dd HH:mm", Locale.KOREA).format(Date())
            _diaryList.value = listOf(DiaryEntry(now, note)) + _diaryList.value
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
