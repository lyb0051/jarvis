package com.jarvis.pikra

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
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
 */
class PikraService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var voskModel: Model? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var captureFlag: AtomicBoolean? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var toneGenerator: ToneGenerator? = null

    @Volatile
    private var running = false

    @Volatile
    private var cooldownUntil = 0L

    /** 호출 후 피클 통화가 뜰 시간 동안 마이크를 잠시 비켜준다(통화 앱과 마이크 경합 방지). */
    @Volatile
    private var pausedUntil = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        PikraNotify.ensureChannels(this)
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        prewarmWakeTone()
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
        PikraState.isListening = true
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
            PikraNotify.postAlert(this, "피크라를 다시 켜지 못했어요 — 앱을 열어 '듣기 시작'을 눌러 주세요")
            stopSelf()
            return
        }
        acquireWakeLock()
        if (!hasMicPermission()) {
            PikraNotify.postAlert(this, "마이크 권한이 없어 듣지 못해요. 앱에서 마이크 권한을 허용해 주세요.")
            return
        }
        initVoskAndListen()
    }

    private fun stopListening() {
        running = false
        PikraState.isListening = false
        mainHandler.removeCallbacksAndMessages(null)
        stopCapture()
        releaseWakeLock()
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
        } catch (_: Exception) {
        }
    }

    private fun initVoskAndListen() {
        if (voskModel != null) {
            startCapture()
            return
        }
        StorageService.unpack(
            this,
            "model-ko",
            "model-dir",
            { unpackedModel ->
                voskModel = unpackedModel
                if (running) startCapture()
            },
            { exception ->
                PikraNotify.postAlert(this, "음성 모델을 불러오지 못했어요: ${exception.message}")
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
        if (!running) return
        val model = voskModel ?: return
        if (!hasMicPermission()) return
        val now = System.currentTimeMillis()
        if (now < pausedUntil || isInCall()) {
            mainHandler.postDelayed({ if (running) startCapture() }, 1_000L)
            return
        }
        stopCapture()
        val record = createAudioRecord()
        if (record == null) {
            mainHandler.postDelayed({ if (running) startCapture() }, 2_000L)
            return
        }
        val recognition = try {
            Recognizer(model, SAMPLE_RATE.toFloat())
        } catch (e: Exception) {
            try {
                record.release()
            } catch (_: Exception) {
            }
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
        try {
            while (flag.get() && running) {
                val read = record.read(samples, 0, samples.size)
                if (read <= 0) {
                    if (read < 0) break
                    continue
                }
                var sumSquares = 0.0
                for (i in 0 until read) {
                    val v = (samples[i] * MIC_GAIN).toInt().coerceIn(-32768, 32767)
                    samples[i] = v.toShort()
                    sumSquares += (v * v).toDouble()
                }
                val rms = Math.sqrt(sumSquares / read)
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
                    mainHandler.post {
                        if (flag.get() && running) handleHeard(text)
                    }
                }
            }
        } catch (_: Exception) {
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
        cooldownUntil = now + WAKE_COOLDOWN_MS
        triggerPickleCall()
    }

    /**
     * 호출어를 들은 즉시: (1) '띵' 소리, (2) pickle://call 인텐트 — 그 사이 다른 준비 단계 없음.
     * 피클 앱이 없으면 알림으로 알린다.
     */
    private fun triggerPickleCall() {
        playWakeTone()
        val now = System.currentTimeMillis()
        pausedUntil = now + PAUSE_AFTER_LAUNCH_MS
        stopCapture()
        mainHandler.postDelayed({ if (running) startCapture() }, PAUSE_AFTER_LAUNCH_MS + 500L)

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PICKLE_CALL_URI)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val targetPackage = resolvePicklePackage(intent)
        if (targetPackage == null) {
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
        mainHandler.removeCallbacksAndMessages(null)
        stopCapture()
        releaseWakeLock()
        try {
            voskModel?.close()
        } catch (_: Exception) {
        }
        voskModel = null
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
        const val SAMPLE_RATE = 16000
        const val SAMPLES = 1600

        /** 자비스 앱과 같은 호출 확인음 설정(블루투스 안경에서도 들리게 볼륨 100, 350ms). */
        const val WAKE_TONE_VOLUME = 100
        const val WAKE_TONE_MS = 350

        /** 연달아 같은 호출어를 다시 잡지 않도록 하는 최소 간격. */
        const val WAKE_COOLDOWN_MS = 8_000L

        /** 호출 직후 피클 통화가 뜰 시간 동안 마이크를 비켜주는 시간. */
        const val PAUSE_AFTER_LAUNCH_MS = 20_000L

        /** 자비스 0.5.0의 기본(보통) 민감도와 같은 프리게인·게이트. */
        const val MIC_GAIN = 2.0f
        const val MIC_GATE_RMS = 130.0

        /**
         * '피크라' 호출어 변형(자비스 0.5.0의 피크라 갈래와 동일).
         * Vosk 한국어 소형 모델이 "피 클라", "피그라", "삐크라"처럼 받아 적는 것도 잡는다.
         */
        private val WAKE_REGEX = Regex(
            "(?:피|비|삐|히|티)\\s*(?:크|클|그|큐|커|쿠|트|키)\\s*(?:라|아|러|나|야)"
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
