package com.jarvis.companion

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 0.4.2 자연스러운 목소리 — Gemini TTS.
 *
 * 폰 기본 TTS는 글자를 또박또박 읽는 '안내 방송' 느낌이라, 같은 Gemini API 키로 쓰는
 * Gemini TTS(한국어 지원, 감정·말투 지시 가능)로 말하게 한다.
 *
 * 구조(PLC로 치면 2단 파이프라인):
 * - 합성 스레드: 문장을 받는 대로 바로 Gemini에 보내 음성을 만든다(다음 문장을 미리 만들어 둠).
 * - 재생 스레드: 만들어진 순서대로 AudioTrack으로 재생한다.
 * 그래서 첫 문장이 나오는 동안 두 번째 문장이 이미 만들어지고 있다.
 *
 * 합성에 실패하면(한도 초과·네트워크·모델 없음) [Listener.onFailed]로 알려서
 * 그 문장은 폰 기본 목소리로 대신 말하게 한다. 한도 초과(429)면 10분간 쉬고 기본 목소리를 쓴다.
 */
class NaturalVoice(private val listener: Listener) {

    interface Listener {
        /** 이 발화가 재생되기 시작했다(재생 스레드에서 불림). */
        fun onStart(utteranceId: String)

        /** 이 발화 재생이 끝났다(정상 종료·중단 모두). */
        fun onDone(utteranceId: String)

        /** 이 발화를 자연 음성으로 못 만들었다. 호출한 쪽이 기본 TTS로 대신 말한다. */
        fun onFailed(utteranceId: String, text: String)
    }

    /** 성격별 목소리: Gemini 프리셋 보이스 이름 + 말투 지시. */
    data class VoiceStyle(val voice: String, val style: String)

    private data class Job(val id: String, val text: String, val future: Future<ByteArray?>, val generation: Int)

    private val synthExecutor = Executors.newSingleThreadExecutor()
    private val queue = LinkedBlockingQueue<Job>()
    private val generation = AtomicInteger(0)

    @Volatile
    private var running = true

    @Volatile
    private var currentTrack: AudioTrack? = null

    @Volatile
    private var pausedUntil = 0L

    /** 한 번 성공한 요청 방식(모델·필드 모양)을 기억해 두고 다음부터 바로 쓴다. */
    @Volatile
    private var workingVariant = -1

    private val playerThread = Thread({ playLoop() }, "jarvis-voice").apply {
        isDaemon = true
        start()
    }

    /** 지금 자연 음성을 쓸 수 있는지(한도 초과로 쉬는 중이 아닌지). */
    fun isAvailable(): Boolean = System.currentTimeMillis() >= pausedUntil

    /**
     * 문장 하나를 큐에 넣는다. flush=true면 지금 말하던 것과 대기 중인 것을 모두 버리고 새로 시작한다.
     */
    fun speak(apiKey: String, text: String, style: VoiceStyle, utteranceId: String, flush: Boolean) {
        if (flush) stop()
        val gen = generation.get()
        val future = synthExecutor.submit<ByteArray?> {
            if (gen != generation.get()) null else synthesize(apiKey, text, style)
        }
        queue.offer(Job(utteranceId, text, future, gen))
    }

    /** 0.4.9: 미리 만들어 둔 음성(맞장구 등)을 큐에 바로 넣는다. 합성 시간이 0이라 즉시 나온다. */
    fun speakPcm(pcm: ByteArray, utteranceId: String, flush: Boolean) {
        if (flush) stop()
        val gen = generation.get()
        queue.offer(Job(utteranceId, "", java.util.concurrent.CompletableFuture.completedFuture(pcm), gen))
    }

    /** 0.4.9: 지금 바로 합성해서 돌려준다(맞장구 미리 만들어 두기용, 백그라운드에서만 부를 것). */
    fun synthesizeNow(apiKey: String, text: String, style: VoiceStyle): ByteArray? = synthesize(apiKey, text, style)

    /** 말하던 것과 대기 중인 것을 모두 멈춘다. 멈춘 발화들도 onDone으로 끝났다고 알린다. */
    fun stop() {
        generation.incrementAndGet()
        val dropped = mutableListOf<Job>()
        queue.drainTo(dropped)
        dropped.forEach { job ->
            job.future.cancel(true)
            listener.onDone(job.id)
        }
        try {
            currentTrack?.pause()
            currentTrack?.flush()
        } catch (_: Exception) {
        }
    }

    fun release() {
        running = false
        stop()
        synthExecutor.shutdownNow()
        playerThread.interrupt()
    }

    private fun playLoop() {
        while (running) {
            val job = try {
                queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
            } catch (_: InterruptedException) {
                break
            }
            if (job.generation != generation.get()) {
                listener.onDone(job.id)
                continue
            }
            val pcm = try {
                job.future.get(SYNTH_TIMEOUT_SEC, TimeUnit.SECONDS)
            } catch (_: Exception) {
                null
            }
            if (job.generation != generation.get()) {
                listener.onDone(job.id)
                continue
            }
            if (pcm == null || pcm.isEmpty()) {
                listener.onFailed(job.id, job.text)
                continue
            }
            listener.onStart(job.id)
            play(pcm, job.generation)
            listener.onDone(job.id)
        }
    }

    private fun play(pcm: ByteArray, gen: Int) {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 4)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: Exception) {
            return
        }
        currentTrack = track
        try {
            track.play()
            var offset = 0
            val chunk = 4096
            while (offset < pcm.size && running && gen == generation.get()) {
                val len = minOf(chunk, pcm.size - offset)
                val written = track.write(pcm, offset, len)
                if (written <= 0) break
                offset += written
            }
            if (gen == generation.get()) {
                // 버퍼에 남은 소리가 다 나올 때까지 기다린다.
                val totalFrames = pcm.size / 2
                val deadline = System.currentTimeMillis() + 3000L
                while (running && gen == generation.get() &&
                    track.playbackHeadPosition < totalFrames && System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(20)
                }
            }
        } catch (_: Exception) {
        } finally {
            currentTrack = null
            try {
                track.stop()
            } catch (_: Exception) {
            }
            track.release()
        }
    }

    /**
     * Gemini TTS로 문장 하나를 음성(16bit PCM, 24kHz, 모노)으로 만든다.
     * 모델 이름이나 요청 모양이 바뀌어도 살아남도록 몇 가지 방식을 차례로 시도한다.
     */
    private fun synthesize(apiKey: String, text: String, style: VoiceStyle): ByteArray? {
        if (apiKey.isBlank() || !isAvailable()) return null
        val order = if (workingVariant >= 0) {
            listOf(workingVariant) + VARIANTS.indices.filter { it != workingVariant }
        } else {
            VARIANTS.indices.toList()
        }
        for (index in order) {
            val variant = VARIANTS[index]
            val result = request(apiKey, text, style, variant)
            when {
                result.pcm != null -> {
                    workingVariant = index
                    return result.pcm
                }
                result.code == 429 -> {
                    pausedUntil = System.currentTimeMillis() + RATE_LIMIT_PAUSE_MS
                    return null
                }
                result.code == 401 || result.code == 403 -> return null
                // 404(모델 없음)·400(요청 모양 다름)·기타면 다음 방식으로
            }
        }
        return null
    }

    private data class Variant(val model: String, val newShape: Boolean)

    private data class Result(val pcm: ByteArray?, val code: Int)

    private fun request(apiKey: String, text: String, style: VoiceStyle, variant: Variant): Result {
        var conn: HttpURLConnection? = null
        try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/${variant.model}:generateContent")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 20000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            val part = JSONObject()
            val voiceConfig = JSONObject()
            if (variant.newShape) {
                part.put("text", text)
                part.put("speech_metadata", JSONObject().put("style", style.style))
                voiceConfig.put("voice", style.voice)
            } else {
                // 예전 방식: 말투 지시를 문장 앞에 붙이고, prebuiltVoiceConfig로 목소리를 고른다.
                part.put("text", "${style.style} 말투로 읽어 줘: $text")
                voiceConfig.put("prebuiltVoiceConfig", JSONObject().put("voiceName", style.voice))
            }
            val body = JSONObject()
                .put(
                    "contents",
                    JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(part)))
                )
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("speechConfig", JSONObject().put("voiceConfig", voiceConfig))
                )
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            if (code !in 200..299) return Result(null, code)
            val resp = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val parts = JSONObject(resp)
                .optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts") ?: return Result(null, 500)
            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                val data = inline.optString("data")
                if (data.isEmpty()) continue
                val bytes = Base64.decode(data, Base64.DEFAULT)
                return Result(stripWavHeader(bytes), code)
            }
            return Result(null, 500)
        } catch (_: Exception) {
            return Result(null, -1)
        } finally {
            conn?.disconnect()
        }
    }

    /** WAV(RIFF)로 오면 'data' 덩어리만 꺼내고, 처음부터 날 PCM이면 그대로 쓴다. */
    private fun stripWavHeader(bytes: ByteArray): ByteArray {
        if (bytes.size < 12 || bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) {
            return bytes
        }
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = (bytes[pos + 4].toInt() and 0xFF) or
                ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
                ((bytes[pos + 6].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 7].toInt() and 0xFF) shl 24)
            val start = pos + 8
            if (id == "data") {
                val end = if (size <= 0 || start + size > bytes.size) bytes.size else start + size
                return bytes.copyOfRange(start, end)
            }
            if (size < 0) break
            pos = start + size + (size and 1)
        }
        return bytes.copyOfRange(minOf(44, bytes.size), bytes.size)
    }

    companion object {
        const val SAMPLE_RATE = 24000
        private const val SYNTH_TIMEOUT_SEC = 25L
        private const val RATE_LIMIT_PAUSE_MS = 10 * 60_000L

        /** 시도 순서: 최신 TTS 모델(새 요청 모양) → 가벼운 모델 → 예전 모델(예전 요청 모양). */
        private val VARIANTS = listOf(
            Variant("gemini-3.8-flash-tts", newShape = true),
            Variant("gemini-3.8-flash-tts", newShape = false),
            Variant("gemini-3.8-flash-lite-tts", newShape = true),
            Variant("gemini-2.5-flash-preview-tts", newShape = false)
        )

        /**
         * 0.4.9: 대답마다 감정 톤(다정/신남/걱정/차분/장난/위로)을 얹는다.
         * 같은 성격이어도 기쁜 소식엔 들뜬 목소리, 힘든 얘기엔 낮고 느린 목소리로.
         */
        fun styleFor(mode: JarvisPersonality, tone: String?): VoiceStyle {
            val base = styleFor(mode)
            val extra = when (tone) {
                "신남" -> "진심으로 기뻐서 들뜬 목소리로, 살짝 빠르고 밝게"
                "걱정" -> "걱정스럽고 다정하게, 조금 낮고 느리게"
                "위로" -> "아주 부드럽고 낮게, 천천히, 곁에 있어 주듯이"
                "차분" -> "차분하고 편안하게, 여유 있게"
                "장난" -> "장난기 섞어 웃음이 묻어나게"
                "다정" -> "따뜻하게 미소 지으며"
                else -> null
            } ?: return base
            return VoiceStyle(base.voice, "${base.style}. 지금은 $extra")
        }

        /** 성격별 목소리. 다정한 친구는 '따뜻한' Sulafat, 장난꾸러기는 '경쾌한' Puck, 선배는 '부드러운' 남성 Algieba. */
        fun styleFor(mode: JarvisPersonality): VoiceStyle = when (mode) {
            JarvisPersonality.FRIEND -> VoiceStyle(
                "Sulafat",
                "오래된 친구에게 말하듯 따뜻하고 다정하게, 편안한 반말 구어체로, 미소 띤 목소리로 자연스럽게"
            )
            JarvisPersonality.PRANK -> VoiceStyle(
                "Puck",
                "부산 사투리 억양으로 밝고 장난기 있게, 친한 친구랑 수다 떨듯 경쾌하게"
            )
            JarvisPersonality.SENIOR -> VoiceStyle(
                "Algieba",
                "믿음직한 선배처럼 차분하고 낮게, 여유 있고 따뜻하게"
            )
            // 0.6.1: 통화 녹음에서 복제한 성격 — 저장된 프리셋 목소리와 말투 지시문을 쓴다.
            JarvisPersonality.CLONED -> PersonaCopyStore.activeVoiceStyle() ?: VoiceStyle(
                "Sulafat",
                "오래된 친구에게 말하듯 따뜻하고 다정하게, 편안한 반말 구어체로, 미소 띤 목소리로 자연스럽게"
            )
        }
    }
}
