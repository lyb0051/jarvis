package com.jarvis.pikra

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 피크라 실시간 통역(통역 탭) — 마이크로 주변 말소리를 받아 Gemini Live Translate로 번역하고
 * 번역된 소리를 폰 스피커(또는 연결된 블루투스·안경)로 바로 읽어 준다.
 *
 * · 듣는 언어(원어)는 기본 '자동 감지'(모델이 알아서 캐치), 사용자가 고르면 그 언어로만 지시한다.
 * · 번역할 언어(도착 언어)만 고르면 된다 — 기본 한국어.
 * · 받아쓴 원문·번역문 텍스트는 저장하지 않는다(오디오만 주고받는다).
 * · 통역 중에는 피크라 호출어 듣기를 잠시 멈춘다(같은 마이크) — [PikraService.interpPause]/[interpResume].
 * · 재생 중에는 마이크 전송을 잠시 멈춰 스피커 소리가 다시 들어가는 울림(에코)을 줄인다.
 * · 피크라 소리 크기 설정을 번역 출력에도 같은 비율로 적용한다.
 * · 통역은 피클↔자비스 통화와 동시에 쓸 수 없다(마이크·오디오를 통화가 쓰므로).
 */
object PikraInterpreter {

    const val SOURCE_AUTO = "auto"
    const val TARGET_DEFAULT = "ko"

    data class InterpLang(
        val code: String,
        val label: String,
        /** 번역 API(translationConfig.targetLanguageCode)에 넣는 BCP-47 코드. */
        val bcp47: String,
        /** systemInstruction에 넣는 영어 이름. */
        val englishName: String
    )

    val languages: List<InterpLang> = listOf(
        InterpLang("ko", "한국어", "ko", "Korean"),
        InterpLang("en", "English", "en", "English"),
        InterpLang("zh", "中文", "zh-Hans", "Chinese"),
        InterpLang("ja", "日本語", "ja", "Japanese"),
        InterpLang("es", "Español", "es", "Spanish"),
        InterpLang("fr", "Français", "fr", "French"),
        InterpLang("de", "Deutsch", "de", "German")
    )

    fun language(code: String): InterpLang = languages.firstOrNull { it.code == code } ?: languages[0]

    fun sourceLabel(context: Context): String {
        val code = PikraState.getInterpSourceCode(context)
        return if (code == SOURCE_AUTO) "자동 감지" else language(code).label
    }

    fun targetLabel(context: Context): String = language(PikraState.getInterpTargetCode(context)).label

    @Volatile var running: Boolean = false

    @Volatile var ready: Boolean = false

    @Volatile var statusText: String = "꺼짐"

    @Volatile var lastError: String = ""

    @Volatile var lastNote: String = ""

    /** 진단 로그 한 줄. */
    fun diagLine(context: Context): String {
        val settings = "듣는 언어=${sourceLabel(context)} → 번역할 언어=${targetLabel(context)}"
        return if (running) {
            "듣는 중 · $settings" + (if (lastError.isNotBlank()) " · 최근 오류: ${lastError.take(120)}" else "")
        } else {
            "꺼짐 ($settings)"
        }
    }

    private const val SAMPLE_RATE = 16000
    private const val CHUNK_SAMPLES = 1600 // 100ms @16kHz
    private const val CHUNK_BYTES = CHUNK_SAMPLES * 2

    @Volatile private var appContext: Context? = null
    private var client: GeminiLiveTranslateClient? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private val captureFlag = AtomicBoolean(false)
    private val audioQueue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var lastAudioWrittenAt: Long = 0L
    @Volatile private var interrupted: Boolean = false
    private var pauseWakeRequested = false

    /** 통역 시작. 키·마이크 권한이 없으면 [lastError]를 남기고 false. */
    fun start(context: Context): Boolean {
        if (running) return true
        val ctx = context.applicationContext
        appContext = ctx
        val key = PikraState.getGeminiApiKey(ctx)
        if (key.isEmpty()) {
            lastError = "설정에서 Gemini API 키를 먼저 넣어 주세요"
            statusText = lastError
            return false
        }
        if (!PikraPerms.hasMic(ctx)) {
            lastError = "마이크 권한이 필요해요"
            statusText = lastError
            return false
        }
        lastError = ""
        lastNote = ""
        interrupted = false
        ready = false
        running = true
        statusText = "연결 중…"

        // 호출어 듣기 서비스가 돌고 있으면 같은 마이크를 쓰므로 잠시 멈춘다.
        if (PikraState.isListening) {
            pauseWakeRequested = true
            try {
                PikraService.interpPause(ctx)
            } catch (_: Exception) {
            }
        }

        val sourceCode = PikraState.getInterpSourceCode(ctx)
        val source = if (sourceCode == SOURCE_AUTO) null else language(sourceCode)
        val target = language(PikraState.getInterpTargetCode(ctx))
        val instruction = GeminiLiveTranslateClient.sourceInstructionFor(
            sourceCode,
            source?.englishName ?: "",
            target.englishName
        )

        // ---- 오디오 출력(AudioTrack 24kHz) ----
        val track = createPlaybackTrack()
        if (track == null) {
            lastError = "소리 출력(AudioTrack)을 열지 못했어요"
            statusText = lastError
            running = false
            resumeWakeIfNeeded(ctx)
            return false
        }
        audioTrack = track
        try {
            track.play()
        } catch (_: Exception) {
        }

        // ---- 오디오 입력(AudioRecord 16kHz) ----
        val record = createCaptureRecord(ctx)
        if (record == null) {
            lastError = "마이크를 열지 못했어요"
            statusText = lastError
            running = false
            try {
                track.stop()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
            audioTrack = null
            resumeWakeIfNeeded(ctx)
            return false
        }
        audioRecord = record
        try {
            record.startRecording()
        } catch (e: Exception) {
            lastError = "마이크를 시작하지 못했어요 (${e.javaClass.simpleName})"
            statusText = lastError
            running = false
            try {
                record.release()
            } catch (_: Exception) {
            }
            audioRecord = null
            try {
                track.stop()
                track.release()
            } catch (_: Exception) {
            }
            audioTrack = null
            resumeWakeIfNeeded(ctx)
            return false
        }

        val c = GeminiLiveTranslateClient(key, target.bcp47, instruction, listener)
        client = c
        captureFlag.set(true)
        audioQueue.clear()
        c.start()
        captureThread = Thread({ captureLoop(record) }, "pikra-interp-mic").apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
        playbackThread = Thread({ playbackLoop(track) }, "pikra-interp-out").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
        return true
    }

    /** 통역 중지 — 스트림·마이크·출력 정리 후 호출어 듣기를 다시 켠다. */
    fun stop(context: Context? = null) {
        val wasRunning = running
        running = false
        ready = false
        captureFlag.set(false)
        val c = client
        client = null
        try {
            c?.stop()
        } catch (_: Exception) {
        }
        val record = audioRecord
        audioRecord = null
        if (record != null) {
            try {
                record.stop()
            } catch (_: Exception) {
            }
            try {
                record.release()
            } catch (_: Exception) {
            }
        }
        val ct = captureThread
        captureThread = null
        if (ct != null && Thread.currentThread() !== ct) {
            try {
                ct.join(400L)
            } catch (_: InterruptedException) {
            }
        }
        audioQueue.clear()
        audioQueue.offer(ByteArray(0)) // 재생 스레드 깨우기
        val pt = playbackThread
        playbackThread = null
        if (pt != null && Thread.currentThread() !== pt) {
            try {
                pt.join(400L)
            } catch (_: InterruptedException) {
            }
        }
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            try {
                track.pause()
                track.flush()
            } catch (_: Exception) {
            }
            try {
                track.stop()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
        audioQueue.clear()
        statusText = "꺼짐"
        val ctx = context?.applicationContext ?: appContext
        if (ctx != null) resumeWakeIfNeeded(ctx)
    }

    private fun resumeWakeIfNeeded(ctx: Context) {
        pauseWakeRequested = false
        // 듣기 서비스가 돌고 있으면 멈췄던 호출어 듣기를 다시 켠다(멈춘 적이 없어도 안전한 재개 요청).
        if (PikraState.isListening) {
            try {
                PikraService.interpResume(ctx)
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Gemini Live Translate 콜백(메인 스레드)
    // ------------------------------------------------------------------

    private val listener = object : GeminiLiveTranslateClient.Listener {
        override fun onConnecting(reconnectCount: Int) {
            if (!running) return
            ready = false
            statusText = if (reconnectCount > 0) "다시 연결 중… ($reconnectCount)" else "연결 중…"
        }

        override fun onReady(resumed: Boolean, reconnectCount: Int) {
            if (!running) return
            ready = true
            lastError = ""
            statusText = "듣는 중 — 말하면 번역해서 읽어 줘요"
        }

        override fun onAudio(pcm: ByteArray) {
            if (!running) return
            audioQueue.offer(pcm)
        }

        override fun onInterrupted() {
            clearPlayback()
        }

        override fun onFailure(reason: String, retryInMs: Long?, reconnectCount: Int) {
            if (!running) return
            ready = false
            lastError = GeminiLiveWakeClient.maskKey(reason).take(160)
            statusText = "연결 오류 — 잠시 뒤 다시 시도 (${(retryInMs ?: 1000L) / 1000}초)"
        }

        override fun onGivingUp(reason: String, reconnectCount: Int) {
            if (!running) return
            lastError = GeminiLiveWakeClient.maskKey(reason).take(160)
            statusText = "연결에 실패했어요 — 네트워크와 API 키를 확인해 주세요"
            stop(appContext)
            statusText = "연결에 실패했어요 — 네트워크와 API 키를 확인해 주세요"
        }

        override fun onNote(note: String) {
            lastNote = note
        }
    }

    // ------------------------------------------------------------------
    // 마이크 캡처 · 소리 재생
    // ------------------------------------------------------------------

    private fun createCaptureRecord(ctx: Context): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null
        val bufBytes = maxOf(minBuf * 2, CHUNK_BYTES * 4)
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
                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    preferBuiltinMicIfConfigured(ctx, record)
                    return record
                }
                try {
                    record.release()
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    /** '호출어 마이크=폰 내장 고정' 설정이면 통역 마이크도 같은 원칙(폰 내장)으로 연다. 기본은 자동. */
    private fun preferBuiltinMicIfConfigured(ctx: Context, record: AudioRecord) {
        if (!PikraState.isBuiltinMicForced(ctx)) return
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val builtins = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            val mic = builtins.firstOrNull {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && it.address.equals("bottom", ignoreCase = true)
            } ?: builtins.firstOrNull() ?: return
            record.setPreferredDevice(mic)
        } catch (_: Exception) {
        }
    }

    private fun createPlaybackTrack(): AudioTrack? {
        val minBuf = AudioTrack.getMinBufferSize(
            GeminiLiveTranslateClient.OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val attrs = AudioAttributes.Builder()
            // USAGE_MEDIA + CONTENT_TYPE_SPEECH = 미디어 볼륨·라우팅(폰 스피커·블루투스·안경)을 그대로 탄다.
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(GeminiLiveTranslateClient.OUTPUT_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf * 2, 24_000))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            try {
                track.release()
            } catch (_: Exception) {
            }
            return null
        }
        return track
    }

    private fun captureLoop(record: AudioRecord) {
        val samples = ShortArray(CHUNK_SAMPLES)
        val bytes = ByteArray(CHUNK_BYTES)
        try {
            while (captureFlag.get() && running) {
                var filled = 0
                while (filled < CHUNK_SAMPLES && captureFlag.get() && running) {
                    val read = record.read(samples, filled, CHUNK_SAMPLES - filled)
                    if (read <= 0) {
                        if (read < 0) return
                        continue
                    }
                    filled += read
                }
                if (filled < CHUNK_SAMPLES || !running) continue
                // 번역 소리가 재생 중이면 그 소리가 마이크로 다시 들어가지 않게 잠시 보내지 않는다.
                if (isPlayingBack()) continue
                val c = client ?: continue
                if (!c.isReady()) continue
                for (i in 0 until CHUNK_SAMPLES) {
                    val v = samples[i].toInt()
                    bytes[i * 2] = (v and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                }
                c.sendAudio(bytes)
            }
        } catch (_: Exception) {
        }
    }

    private fun isPlayingBack(): Boolean {
        if (audioQueue.isNotEmpty()) return true
        val last = lastAudioWrittenAt
        return last > 0L && System.currentTimeMillis() - last < 400L
    }

    private fun playbackLoop(track: AudioTrack) {
        try {
            while (running) {
                val chunk = audioQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (chunk.isEmpty()) continue // 깨우기 신호
                if (!running) break
                val scaled = applyPikraSoundGain(chunk)
                var off = 0
                while (off < scaled.size && running) {
                    val written = track.write(scaled, off, scaled.size - off)
                    if (written <= 0) break
                    off += written
                    lastAudioWrittenAt = System.currentTimeMillis()
                }
                lastAudioWrittenAt = System.currentTimeMillis()
            }
        } catch (_: Exception) {
        }
    }

    /** 피크라 소리 크기 설정(0~100%)을 PCM16 바이트에 그대로 곱한다(100%면 원본 그대로). */
    private fun applyPikraSoundGain(pcm: ByteArray): ByteArray {
        val ctx = appContext ?: return pcm
        val vol = PikraState.getPikraSoundVolume(ctx)
        if (vol >= 0.999f) return pcm
        val out = ByteArray(pcm.size)
        var i = 0
        while (i + 1 < pcm.size) {
            var s = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            s = (s * vol).toInt().coerceIn(-32768, 32767)
            out[i] = (s and 0xFF).toByte()
            out[i + 1] = ((s shr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

    private fun clearPlayback() {
        audioQueue.clear()
        val track = audioTrack ?: return
        try {
            track.pause()
            track.flush()
            if (running) track.play()
        } catch (_: Exception) {
        }
    }
}
