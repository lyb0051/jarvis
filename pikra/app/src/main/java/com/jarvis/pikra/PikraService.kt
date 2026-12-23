package com.jarvis.pikra

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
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

    private var speechRecognizer: SpeechRecognizer? = null

    private var lastSpeechRmsPostedAt = 0L

    /** 마지막으로 SpeechRecognizer 콜백을 하나라도 받은 시각(감시 타이머용). */
    @Volatile
    private var lastSpeechCallbackAt = 0L

    /** 오류로 강제 중단할 때 onDestroy가 상태 문구를 덮어쓰지 않게 한다. */
    @Volatile
    private var keepStatusOnDestroy = false

    /** 통화 종료·호출 후 대기·오류 재시도에 공용으로 쓰는 '다시 듣기' 러너블(메인 스레드에서만 post/remove). */
    private val resumeRunnable = Runnable { if (running) resumeCapture() }

    /** SpeechRecognizer가 콜백을 하나도 주지 않고 멈춰 버리는 경우를 깨우는 감시 타이머. */
    private val speechWatchdog: Runnable = Runnable {
        if (!running || !useGoogleEngine || !speechSessionActive) return@Runnable
        val idle = System.currentTimeMillis() - lastSpeechCallbackAt
        if (idle >= SPEECH_SESSION_TIMEOUT_MS) {
            if (System.currentTimeMillis() < pausedUntil) return@Runnable
            PikraState.engineStatus = "음성인식 응답 없음 — 다시 시작"
            destroySpeechRecognizer()
            scheduleResume(SPEECH_RESTART_DELAY_MS)
        } else {
            mainHandler.removeCallbacks(speechWatchdog)
            mainHandler.postDelayed(speechWatchdog, SPEECH_SESSION_TIMEOUT_MS - idle)
        }
    }

    private var voskModel: Model? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var captureFlag: AtomicBoolean? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** v0.1.1: 직접 합성한 두 음 차임(C6→E6)을 담은 정적 AudioTrack. 재생 지연이 없다. */
    private var wakeTrack: AudioTrack? = null

    /** AudioTrack을 못 쓸 때만 쓰는 예전 '띵' 소리(백업). */
    private var toneGenerator: ToneGenerator? = null

    @Volatile
    private var running = false

    @Volatile
    private var cooldownUntil = 0L

    /** 호출 후 피클 통화가 뜰 시간 동안 마이크를 잠시 비켜준다(통화 앱과 마이크 경합 방지). */
    @Volatile
    private var pausedUntil = 0L

    /** 호출 뒤 실제로 통화 상태(isInCall)가 된 것을 봤는지. 보면 통화가 끝나는 즉시 다시 듣는다. */
    @Volatile
    private var inCallSinceLaunch = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        PikraNotify.ensureChannels(this)
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        prewarmWakeTone()
        GlassesManager.init(this)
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
            else -> {
                startListening()
                return START_STICKY
            }
        }
    }

    private fun startListening() {
        running = true
        keepStatusOnDestroy = false
        PikraState.isListening = true
        PikraState.engineStatus = "서비스 시작 중…"
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: Exception) {
            running = false
            PikraState.isListening = false
            PikraState.engineStatus = "서비스 시작 실패: ${e.javaClass.simpleName}"
            PikraNotify.postAlert(this, "피크라를 다시 켜지 못했어요 — 앱을 열어 '듣기 시작'을 눌러 주세요")
            stopSelf()
            return
        }
        acquireWakeLock()
        // 안경(HeyCyan) BLE 연결을 서비스 수명 동안 유지한다(Activity를 닫아도 끊기지 않게).
        GlassesManager.onServiceStarted(this)
        if (!hasMicPermission()) {
            PikraState.engineStatus = "마이크 권한 없음"
            PikraNotify.postAlert(this, "마이크 권한이 없어 듣지 못해요. 앱에서 마이크 권한을 허용해 주세요.")
            return
        }
        useGoogleEngine = isSpeechRecognizerAvailable()
        if (useGoogleEngine) {
            PikraState.engineName = ENGINE_NAME_GOOGLE
            PikraState.rmsIsDb = true
            PikraState.audioSourceName = SPEECH_RECOGNIZER_SOURCE
            PikraState.engineStatus = "구글 음성인식 시작 중…"
            startSpeechRecognition()
        } else {
            PikraState.engineName = ENGINE_NAME_VOSK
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
        PikraState.engineStatus = "듣기 꺼짐"
        mainHandler.removeCallbacksAndMessages(null)
        stopCapture()
        destroySpeechRecognizer()
        GlassesManager.onServiceStopped()
        releaseWakeLock()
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
        PikraState.engineStatus = message
    }

    // ------------------------------------------------------------------
    // 구글 음성인식(SpeechRecognizer) 청취 경로 (메인 스레드에서만 생성·호출)
    // ------------------------------------------------------------------

    private fun resumeCapture() {
        if (!running) return
        if (useGoogleEngine) startSpeechRecognition() else startCapture()
    }

    private fun scheduleResume(delayMs: Long) {
        mainHandler.removeCallbacks(resumeRunnable)
        mainHandler.postDelayed(resumeRunnable, delayMs)
    }

    private fun ensureSpeechRecognizer(): SpeechRecognizer? {
        speechRecognizer?.let { return it }
        return try {
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer.setRecognitionListener(recognitionListener)
            speechRecognizer = recognizer
            recognizer
        } catch (e: Exception) {
            PikraState.engineStatus = "음성인식기 생성 실패: ${e.javaClass.simpleName}"
            speechRecognizer = null
            null
        }
    }

    private fun destroySpeechRecognizer() {
        speechSessionActive = false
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

    private fun buildSpeechIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, SPEECH_LANGUAGE)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, SPEECH_LANGUAGE)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, SPEECH_MAX_RESULTS)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Android 13+: '피크라'·'피클' 쪽으로 인식 결과를 살짝 편향시킨다.
                putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, BIASING_STRINGS)
            }
        }

    private fun startSpeechRecognition() {
        if (!running || !useGoogleEngine) return
        if (!hasMicPermission()) {
            PikraState.engineStatus = "마이크 권한 없음"
            return
        }
        if (isInCall()) {
            inCallSinceLaunch = true
            PikraState.engineStatus = "통화 중이라 잠시 대기 (구글 음성인식)"
            scheduleResume(1_000L)
            return
        }
        if (inCallSinceLaunch) {
            // 통화가 끝났다 — 호출 후 대기 시간이 남아 있어도 바로 다시 듣는다.
            inCallSinceLaunch = false
            pausedUntil = 0L
        }
        val now = System.currentTimeMillis()
        if (now < pausedUntil) {
            PikraState.engineStatus = "호출 후 대기 중 (${(pausedUntil - now + 999) / 1000}초 남음)"
            scheduleResume(1_000L)
            return
        }
        if (speechSessionActive) {
            PikraState.engineStatus = "듣는 중 (구글 음성인식)"
            return
        }
        PikraState.engineName = ENGINE_NAME_GOOGLE
        PikraState.rmsIsDb = true
        PikraState.audioSourceName = SPEECH_RECOGNIZER_SOURCE
        val recognizer = ensureSpeechRecognizer()
        if (recognizer == null) {
            PikraState.engineStatus = "음성인식기를 만들지 못했어요 — 다시 시도"
            scheduleResume(2_000L)
            return
        }
        speechSessionActive = true
        lastSpeechCallbackAt = System.currentTimeMillis()
        PikraState.engineStatus = "듣는 중 (구글 음성인식)"
        try {
            recognizer.startListening(buildSpeechIntent())
            mainHandler.removeCallbacks(speechWatchdog)
            mainHandler.postDelayed(speechWatchdog, SPEECH_SESSION_TIMEOUT_MS)
        } catch (e: Exception) {
            speechSessionActive = false
            PikraState.engineStatus = "음성인식 시작 실패: ${e.javaClass.simpleName} — 다시 시도"
            destroySpeechRecognizer()
            scheduleResume(2_000L)
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (!running || !speechSessionActive) return
            lastSpeechCallbackAt = System.currentTimeMillis()
            PikraState.engineStatus = "듣는 중 (구글 음성인식)"
        }

        override fun onBeginningOfSpeech() {
            if (!running || !speechSessionActive) return
            lastSpeechCallbackAt = System.currentTimeMillis()
            PikraState.engineStatus = "듣는 중 (말 듣는 중…)"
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
            PikraState.engineStatus = "인식 중… (구글 음성인식)"
        }

        override fun onError(error: Int) {
            if (!running || !speechSessionActive) return
            lastSpeechCallbackAt = System.currentTimeMillis()
            speechSessionActive = false
            mainHandler.removeCallbacks(speechWatchdog)
            handleSpeechError(error)
        }

        override fun onResults(results: Bundle?) {
            if (!running || !speechSessionActive) return
            lastSpeechCallbackAt = System.currentTimeMillis()
            speechSessionActive = false
            mainHandler.removeCallbacks(speechWatchdog)
            val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            handleSpeechCandidates(candidates, isFinal = true)
            if (System.currentTimeMillis() < pausedUntil) return // 호출 감지 → triggerPickleCall이 재시작을 예약함
            PikraState.engineStatus = "듣는 중 (구글 음성인식)"
            scheduleResume(SPEECH_RESTART_DELAY_MS)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (!running || !speechSessionActive) return
            lastSpeechCallbackAt = System.currentTimeMillis()
            val candidates = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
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
        val matched = cleaned.firstOrNull { WAKE_REGEX.containsMatchIn(it) } ?: return
        handleHeard(matched)
    }

    private fun handleSpeechError(error: Int) {
        when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                stopWithError("마이크 권한이 없어 인식할 수 없어요 (ERROR_INSUFFICIENT_PERMISSIONS)")
            SpeechRecognizer.ERROR_CLIENT ->
                stopWithError("음성인식 연결 오류 (ERROR_CLIENT) — 앱에서 '듣기 시작'을 다시 눌러 주세요")
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                PikraState.engineStatus = "인식기가 바빠요 — 잠시 후 다시 시작"
                destroySpeechRecognizer()
                scheduleResume(SPEECH_BUSY_DELAY_MS)
            }
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                PikraState.engineStatus = "듣는 중 (구글 음성인식 · 다시 듣는 중)"
                scheduleResume(SPEECH_RESTART_DELAY_MS)
            }
            SpeechRecognizer.ERROR_AUDIO -> {
                PikraState.engineStatus = "마이크 오류 (ERROR_AUDIO) — 다시 시도"
                destroySpeechRecognizer()
                scheduleResume(1_500L)
            }
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> {
                PikraState.engineStatus =
                    "네트워크 오류 (${speechErrorName(error)}) — ${SPEECH_NETWORK_RETRY_MS / 1000}초 뒤 재시도"
                scheduleResume(SPEECH_NETWORK_RETRY_MS)
            }
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                stopWithError("한국어 음성인식(ko-KR)을 쓸 수 없어요 (${speechErrorName(error)})")
            else -> {
                PikraState.engineStatus = "음성인식 오류 ${speechErrorName(error)} — 다시 시도"
                scheduleResume(1_500L)
            }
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
    }

    /**
     * 부드럽고 귀여운 '띵' 차임 PCM(16bit mono, 44.1kHz)을 만든다.
     * C6(1046.5Hz) → E6(1318.5Hz) 두 음, 430ms. 빠른 attack(약 7ms)과 지수 감쇠, 배음 2개를 약하게 섞는다.
     * 피크는 풀스케일의 70% 정도로 낮춰 크거나 거슬리지 않게.
     */
    private fun buildWakeChime(): ShortArray {
        val totalSamples = CHIME_SAMPLE_RATE * CHIME_TOTAL_MS / 1000
        val mix = DoubleArray(totalSamples)
        // (시작 ms, 길이 ms, 주파수 Hz) — 두 번째 음이 첫 음의 꼬리 위에 부드럽게 얹힌다.
        val notes = arrayOf(
            Triple(0, 240, 1046.5),
            Triple(120, 310, 1318.5)
        )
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

    /** 미리 만든 차임 PCM을 넣은 MODE_STATIC AudioTrack을 만든다(재생 시 write·로딩 지연 없음). */
    private fun createWakeTrack(): AudioTrack? {
        val pcm = CHIME_PCM ?: buildWakeChime().also { CHIME_PCM = it }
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
        // 1순위: 합성 차임(C6→E6). 미리 만들어 둔 트랙이라 호출 즉시 소리가 난다.
        try {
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

    private fun initVoskAndListen() {
        if (voskModel != null) {
            startCapture()
            return
        }
        PikraState.engineStatus = "모델 압축 푸는 중…"
        StorageService.unpack(
            this,
            "model-ko",
            "model-dir",
            { unpackedModel ->
                voskModel = unpackedModel
                if (running) {
                    PikraState.engineStatus = "모델 준비됨 — 마이크 준비 중…"
                    startCapture()
                }
            },
            { exception ->
                val reason = exception?.message?.takeIf { it.isNotBlank() }
                    ?: exception?.javaClass?.simpleName ?: "알 수 없는 오류"
                PikraState.engineStatus = "모델 로드 실패: $reason"
                PikraState.recordUnavailable(this, "음성 모델 로드 실패: $reason")
                PikraNotify.postAlert(this, "음성 모델을 불러오지 못했어요: $reason")
            }
        )
    }

    private fun isInCall(): Boolean = try {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.mode == AudioManager.MODE_IN_CALL ||
            am.mode == AudioManager.MODE_IN_COMMUNICATION ||
            am.mode == AudioManager.MODE_RINGTONE
    } catch (_: Exception) {
        false
    }

    private fun startCapture() {
        if (!running || useGoogleEngine) return
        val model = voskModel ?: return
        if (!hasMicPermission()) {
            PikraState.engineStatus = "마이크 권한 없음"
            return
        }
        if (isInCall()) {
            inCallSinceLaunch = true
            PikraState.engineStatus = "통화 중이라 잠시 대기"
            mainHandler.postDelayed({ if (running) startCapture() }, 1_000L)
            return
        }
        if (inCallSinceLaunch) {
            // 통화가 끝났다 — 호출 후 대기 시간이 남아 있어도 바로 다시 듣는다.
            inCallSinceLaunch = false
            pausedUntil = 0L
        }
        val now = System.currentTimeMillis()
        if (now < pausedUntil) {
            PikraState.engineStatus = "호출 후 대기 중 (${(pausedUntil - now + 999) / 1000}초 남음)"
            mainHandler.postDelayed({ if (running) startCapture() }, 1_000L)
            return
        }
        if (captureFlag?.get() == true && captureThread?.isAlive == true) {
            // 이미 듣고 있으면 중복으로 새 스레드를 만들지 않는다.
            PikraState.engineStatus = "듣는 중 (마이크 준비됨)"
            return
        }
        stopCapture()
        val record = createAudioRecord()
        if (record == null) {
            PikraState.engineStatus = "마이크 시작 실패: AudioRecord 초기화 실패"
            mainHandler.postDelayed({ if (running) startCapture() }, 2_000L)
            return
        }
        PikraState.audioSourceName = audioSourceLabel(record.audioSource)
        val recognition = try {
            Recognizer(model, SAMPLE_RATE.toFloat())
        } catch (e: Exception) {
            try {
                record.release()
            } catch (_: Exception) {
            }
            PikraState.engineStatus = "마이크 시작 실패: 인식기 생성 실패 (${e.javaClass.simpleName})"
            mainHandler.postDelayed({ if (running) startCapture() }, 2_000L)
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
            PikraState.engineStatus = "마이크 시작 실패: ${e.javaClass.simpleName}"
            mainHandler.postDelayed({ if (running) startCapture() }, 2_000L)
            return
        }
        val flag = AtomicBoolean(true)
        audioRecord = record
        captureFlag = flag
        captureThread = Thread(
            { captureLoop(recognition, record, flag) },
            "pikra-mic"
        ).apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
        PikraState.engineStatus = "듣는 중 (마이크 준비됨)"
    }

    private fun audioSourceLabel(source: Int): String = when (source) {
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
        else -> "source=$source"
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
        flag: AtomicBoolean
    ) {
        val samples = ShortArray(SAMPLES)
        val bytes = ByteArray(SAMPLES * 2)
        var lastRmsPostedAt = 0L
        try {
            while (flag.get() && running) {
                val read = record.read(samples, 0, samples.size)
                if (read <= 0) {
                    if (read < 0) {
                        PikraState.engineStatus = "마이크 읽기 오류 (code=$read) — 다시 시도"
                        break
                    }
                    continue
                }
                var sumSquares = 0.0
                for (i in 0 until read) {
                    val v = (samples[i] * MIC_GAIN).toInt().coerceIn(-32768, 32767)
                    samples[i] = v.toShort()
                    sumSquares += (v * v).toDouble()
                }
                val rms = Math.sqrt(sumSquares / read)
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastRmsPostedAt >= RMS_UPDATE_INTERVAL_MS) {
                    lastRmsPostedAt = nowMs
                    PikraState.lastRms = rms
                }
                val silent = rms < MIC_GATE_RMS
                for (i in 0 until read) {
                    val v = if (silent) 0 else samples[i].toInt()
                    bytes[i * 2] = (v and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                }
                val finished = recognition.acceptWaveForm(bytes, read * 2)
                val json = if (finished) recognition.result else recognition.partialResult
                val text = heardText(json, finished)
                if (text.isNotEmpty()) {
                    PikraState.lastHeardText = text
                    PikraState.lastHeardAt = nowMs
                    mainHandler.post {
                        if (flag.get() && running) handleHeard(text)
                    }
                }
            }
        } catch (e: Exception) {
            PikraState.engineStatus = "마이크 읽기 오류: ${e.javaClass.simpleName} — 다시 시도"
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
            if (unexpected && running) {
                mainHandler.postDelayed({ if (running) startCapture() }, 1_000L)
            }
        }
    }

    private fun stopCapture() {
        mainHandler.removeCallbacks(resumeRunnable)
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
        PikraState.lastRms = 0.0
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

    private fun handleHeard(text: String) {
        val now = System.currentTimeMillis()
        if (now < cooldownUntil) return
        if (!WAKE_REGEX.containsMatchIn(text)) return
        PikraState.lastMatchedText = text
        PikraState.lastMatchedAt = now
        cooldownUntil = now + WAKE_COOLDOWN_MS
        triggerPickleCall()
    }

    /**
     * 호출어를 들은 즉시: (1) '띵' 소리, (2) pickle://call 인텐트 — 그 사이 다른 준비 단계 없음.
     * 피클 앱이 없으면 알림으로 알린다.
     */
    private fun triggerPickleCall() {
        PikraState.engineStatus = "호출 감지 — 피클 통화 여는 중…"
        playWakeTone()
        val now = System.currentTimeMillis()
        pausedUntil = now + PAUSE_AFTER_LAUNCH_MS
        inCallSinceLaunch = false
        stopCapture()
        scheduleResume(PAUSE_AFTER_LAUNCH_MS + 500L)

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PICKLE_CALL_URI)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val targetPackage = resolvePicklePackage(intent)
        if (targetPackage == null) {
            PikraState.engineStatus = "피클 앱을 찾지 못했어요"
            PikraState.recordUnavailable(this, "피클 앱을 찾지 못했어요")
            PikraNotify.postAlert(this, "피클 앱을 찾지 못했어요. 피클 앱이 설치되어 있는지 확인해 주세요.")
            return
        }
        PikraState.beginPending(this, targetPackage, now)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            PikraState.recordUnavailable(this, "피클 통화 화면을 열지 못했어요 (${e.javaClass.simpleName})")
            PikraNotify.postAlert(this, "피클 통화 화면을 열지 못했어요. 피클 앱에서 pickle://call 링크를 열 수 있는지 확인해 주세요.")
        }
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

    override fun onDestroy() {
        running = false
        PikraState.isListening = false
        if (!keepStatusOnDestroy && PikraState.engineStatus != "듣기 꺼짐") PikraState.engineStatus = "서비스 종료됨"
        mainHandler.removeCallbacksAndMessages(null)
        stopCapture()
        destroySpeechRecognizer()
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
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.jarvis.pikra.action.START"
        const val ACTION_STOP = "com.jarvis.pikra.action.STOP"
        const val ACTION_TEST_LAUNCH = "com.jarvis.pikra.action.TEST_LAUNCH"
        const val NOTIFICATION_ID = 3001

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

        /** 한 세션에서 콜백이 이보다 오래 없으면 멈춘 것으로 보고 다시 시작한다. */
        const val SPEECH_SESSION_TIMEOUT_MS = 15_000L

        /** Android 13+ EXTRA_BIASING_STRINGS에 넣는 '피크라' 쪽 힌트. */
        private val BIASING_STRINGS = arrayListOf("피크라", "피크라야", "피클", "피크라 불러", "피크라 시작")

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

        /** 연달아 같은 호출어를 다시 잡지 않도록 하는 최소 간격. */
        const val WAKE_COOLDOWN_MS = 8_000L

        /** 호출 직후 피클 통화가 뜰 시간 동안 마이크를 비켜주는 시간. 통화 상태가 보이면 끝나는 즉시 다시 듣는다. */
        const val PAUSE_AFTER_LAUNCH_MS = 8_000L

        /** RMS 표시를 갱신하는 최소 간격(0.2~0.3초 — 화면이 너무 자주 흔들리지 않게). */
        const val RMS_UPDATE_INTERVAL_MS = 250L

        /** 프리게인과 묵음 게이트. 0.1.1: 게이트를 130→50으로 낮춰 작은 목소리·먼 거리·블루투스 마이크도 Vosk에 들어가게. */
        const val MIC_GAIN = 2.0f
        const val MIC_GATE_RMS = 50.0

        /**
         * '피크라' 호출어 변형(자비스 0.5.0의 피크라 갈래 확장, Vosk 한국어 소형 모델 오인식 대응).
         * 3음절 기본형: 피/비/삐/히/티 + 크/클/그/큐/커/쿠/카/가/트/키 + 라/아/러/나/야/람/란/랄
         *   → 피크라, 피클라, 피그라, 피카라, 티크라, 비크라, 삐크라, 히크라, 피크랄 등
         * '이 크라'처럼 첫 음절이 '이'로 바뀐 변형도 잡는다.
         * '피클'/'피크'는 2음절이라 일상 단어와 겹칠 수 있어 문장 전체가 그 말일 때만 잡는다.
         */
        private val WAKE_REGEX = Regex(
            "(?:피|비|삐|히|티)\\s*(?:크|클|그|큐|커|쿠|카|가|트|키)\\s*(?:라|아|러|나|야|람|란|랄)" +
                "|이\\s*(?:크|클)\\s*(?:라|아|러|나|야|람|란)" +
                "|^\\s*(?:피|비|삐|히)\\s*(?:크|클)\\s*$"
        )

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
    }
}
