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
 * 0.6.2 — '가끔 갑자기 폰 기본 목소리로 바뀌는' 문제 수정(영빈님 확정):
 *  · 폰 기본 TTS로 넘어가는 폴백은 쓰지 않는다(그 기계 목소리를 쓰고 싶지 않다).
 *  · 무료 등급 Gemini TTS 한도가 매우 작아서(서드파티 정리 기준 3 RPM · 하루 10회 수준),
 *    문장마다 1회 호출하면 대답 한두 번에 한도가 찬다.
 *    → JarvisService가 한 대답을 1~2회 요청으로 묶어 보내고,
 *    → 맞장구를 시작할 때 미리 합성하던 것(prefetchFillers)도 뺐다(처음 쓸 때 한 번만 합성해 캐시).
 *  · 429/실패 시: 다른 모델 변형을 차례로 시도(모델마다 한도 따로) → 429면 1초·2초 두 번만 짧게 재시도 →
 *    그래도 안 되면 그 문장(이번 답)은 건너뛴다(무음·폰 목소리 모두 내지 않음).
 *    같은 답의 나머지 문장도 바로 건너뛰어 무음이 길어지지 않게 하고, 다음 말(턴)에서는 다시 시도한다.
 *    예전처럼 10분 동안 아예 꺼 버리지 않는다.
 *  · 실패 원인(HTTP 코드·429·타임아웃/네트워크·파싱 실패·어느 변형이 실패했는지)을
 *    시스템 기록에 "[자연 목소리] ..."로 남긴다(진단 로그 복사에 포함).
 *
 * 0.6.2 구조: 실제 합성은 [NaturalTtsEngine] 경계 뒤에 있다(지금은 [GeminiTtsEngine] 하나).
 * 다른 무료 자연 목소리 엔진(일레븐랩스·타입캐스트 등)은 결정이 나면 이 인터페이스만 구현해 바꿔 끼운다.
 */
class NaturalVoice(private val listener: Listener) {

    interface Listener {
        /** 이 발화가 재생되기 시작했다(재생 스레드에서 불림). */
        fun onStart(utteranceId: String)

        /** 이 발화 재생이 끝났다(정상 종료·중단 모두). */
        fun onDone(utteranceId: String)

        /** 이 발화를 자연 음성으로 못 만들었다. 호출한 쪽은 그 문장을 건너뛴다(폰 목소리로 대신하지 않는다). */
        fun onFailed(utteranceId: String, text: String)
    }

    /** 성격별 목소리: Gemini 프리셋 보이스 이름 + 말투 지시. */
    data class VoiceStyle(val voice: String, val style: String)

    /** 합성 엔진 하나의 시도 결과. */
    data class Outcome(
        val pcm: ByteArray?,
        /** 로그·진단용 짧은 사유 (성공이면 엔진/변형 이름) */
        val detail: String,
        /** 시도한 변형별 결과 trail */
        val trail: List<String> = emptyList(),
        /** 한도(429) 때문인지 */
        val quota: Boolean = false,
        /** 429 뒤 재시도로 성공했는지(횟수) */
        val retries: Int = 0
    )

    /** 목소리 합성 엔진 경계 — 엔진만 갈아 끼우면 된다. */
    interface NaturalTtsEngine {
        val name: String
        /** 글 하나를 24kHz 16bit 모노 PCM으로 합성한다. 실패하면 pcm=null인 Outcome. */
        fun synthesize(apiKey: String, text: String, style: VoiceStyle, quick: Boolean): Outcome
    }

    private data class Job(
        val id: String,
        val text: String,
        val future: Future<ByteArray?>,
        val generation: Int,
        val onPcm: ((ByteArray) -> Unit)? = null
    )

    private val synthExecutor = Executors.newSingleThreadExecutor()
    private val queue = LinkedBlockingQueue<Job>()
    private val generation = AtomicInteger(0)

    @Volatile
    private var running = true

    @Volatile
    private var currentTrack: AudioTrack? = null

    /** 0.6.2: 지금 꽂혀 있는 합성 엔진. 다른 자연 목소리 엔진이 정해지면 여기만 바꾸면 된다. */
    @Volatile
    var engine: NaturalTtsEngine = GeminiTtsEngine()

    /** 최근에 실패해서 이번 답을 건너뛴 상태인지(정상 복귀 로그용). */
    @Volatile
    private var degraded = false

    private val logLock = Any()
    private var lastFailLogAt = 0L
    private var lastFailLogReason = ""
    private var suppressedFailCount = 0

    private val playerThread = Thread({ playLoop() }, "jarvis-voice").apply {
        isDaemon = true
        start()
    }

    /** 새 말(턴)을 시작한다 — 이전 턴에 한도로 건너뛰었어도 이번 말에서는 다시 자연 목소리를 시도한다. */
    fun beginTurn() {
        skipRestOfTurn = false
    }

    /** 지금 자연 음성을 쓸 수 있는지(이번 턴에 이미 한도로 건너뛰었는지). */
    fun isAvailable(): Boolean = !skipRestOfTurn

    /**
     * 문장(또는 0.6.2에서 묶은 여러 문장)을 큐에 넣는다. flush=true면 지금 말하던 것과 대기 중인 것을 모두 버리고 새로 시작한다.
     * [onPcm]을 주면 합성에 성공했을 때 그 PCM을 넘겨준다(맞장구 캐시 저장용).
     * [quick]=true(맞장구)면 429 재시도를 하지 않고, 실패해도 이번 턴의 나머지를 막지 않는다.
     */
    fun speak(
        apiKey: String,
        text: String,
        style: VoiceStyle,
        utteranceId: String,
        flush: Boolean,
        onPcm: ((ByteArray) -> Unit)? = null,
        quick: Boolean = false
    ) {
        if (flush) stop()
        val gen = generation.get()
        val future = synthExecutor.submit<ByteArray?> {
            if (gen != generation.get()) null else synthesize(apiKey, text, style, quick)
        }
        queue.offer(Job(utteranceId, text, future, gen, onPcm))
    }

    /** 0.4.9: 미리 만들어 둔 음성(맞장구 등)을 큐에 바로 넣는다. 합성 시간이 0이라 즉시 나온다. */
    fun speakPcm(pcm: ByteArray, utteranceId: String, flush: Boolean) {
        if (flush) stop()
        val gen = generation.get()
        queue.offer(Job(utteranceId, "", java.util.concurrent.CompletableFuture.completedFuture(pcm), gen))
    }

    /** 0.4.9: 지금 바로 합성해서 돌려준다(맞장구 미리 만들어 두기용, 백그라운드에서만 부를 것). */
    fun synthesizeNow(apiKey: String, text: String, style: VoiceStyle): ByteArray? =
        synthesize(apiKey, text, style, quick = true)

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
            var timedOut = false
            val pcm = try {
                job.future.get(SYNTH_TIMEOUT_SEC, TimeUnit.SECONDS)
            } catch (_: Exception) {
                timedOut = job.future.cancel(true)
                null
            }
            if (job.generation != generation.get()) {
                listener.onDone(job.id)
                continue
            }
            if (pcm == null || pcm.isEmpty()) {
                if (timedOut) {
                    log("합성 시간 초과(${SYNTH_TIMEOUT_SEC}초) — 이 문장은 건너뜀")
                }
                listener.onFailed(job.id, job.text)
                continue
            }
            try {
                job.onPcm?.invoke(pcm)
            } catch (_: Exception) {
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

    private fun synthesize(apiKey: String, text: String, style: VoiceStyle, quick: Boolean = false): ByteArray? {
        if (apiKey.isBlank()) return null
        if (skipRestOfTurn) return null
        val outcome = try {
            engine.synthesize(apiKey, text, style, quick)
        } catch (e: Exception) {
            Outcome(null, "합성 엔진 오류 ${e.javaClass.simpleName}: ${e.message ?: ""}")
        }
        if (outcome.pcm != null && outcome.pcm.isNotEmpty()) {
            val recovered = degraded
            degraded = false
            synchronized(logLock) {
                lastFailLogReason = ""
                suppressedFailCount = 0
            }
            lastStatusText = "정상 · ${engine.name} · ${outcome.detail}"
            if (recovered) log("정상 복귀 — ${outcome.detail}")
            return outcome.pcm
        }
        if (!quick) {
            // 이번 답의 나머지 문장은 바로 건너뛰고(무음 길어짐 방지), 다음 말에서 다시 시도한다.
            skipRestOfTurn = true
        }
        markDegraded(outcome, quick)
        return null
    }

    /** 실패를 시스템 기록에 남기고(같은 사유가 잦으면 20초에 한 번으로 줄임) 상태를 바꾼다. */
    private fun markDegraded(outcome: Outcome, quick: Boolean) {
        degraded = true
        val scope = when {
            quick -> "맞장구 건너뜀"
            outcome.quota -> "이번 답 건너뜀(폰 목소리 대체 안 함) · 다음 말에서 다시 시도"
            else -> "이번 답 건너뜀(폰 목소리 대체 안 함)"
        }
        val detail = "${outcome.detail} · $scope"
        lastStatusText = "실패 · ${outcome.detail}"
        val trailText = outcome.trail.takeLast(6).joinToString(", ")
        synchronized(logLock) {
            val now = System.currentTimeMillis()
            if (lastFailLogReason == detail && now - lastFailLogAt < FAIL_LOG_MIN_INTERVAL_MS) {
                suppressedFailCount++
                return
            }
            val extra = if (suppressedFailCount > 0) " · 그동안 ${suppressedFailCount}회 더 실패" else ""
            suppressedFailCount = 0
            lastFailLogAt = now
            lastFailLogReason = detail
            log("실패: $detail${if (trailText.isBlank()) "" else " · 시도[$trailText]"}$extra")
        }
    }

    private fun log(msg: String) {
        try {
            JarvisService.appendDiary("[자연 목소리] $msg")
        } catch (_: Exception) {
        }
    }

    /**
     * 지금 쓰는 엔진 — Gemini TTS(generateContent, responseModalities=AUDIO).
     * 모델 이름·요청 모양이 바뀌어도 살아남게 변형을 차례로 시도하고, 429면 1초·2초 두 번만 다시 본다.
     */
    private class GeminiTtsEngine : NaturalTtsEngine {
        override val name: String = "Gemini TTS"

        private data class Variant(val model: String, val newShape: Boolean)

        /** 한 번 성공한 요청 방식(모델·필드 모양)을 기억해 두고 다음부터 바로 쓴다. */
        @Volatile
        private var workingVariant = -1

        override fun synthesize(apiKey: String, text: String, style: VoiceStyle, quick: Boolean): Outcome {
            val trail = ArrayList<String>()
            val quotaVariants = ArrayList<Int>()
            for (model in modelOrder()) {
                for (idx in variantOrderFor(model)) {
                    if (Thread.currentThread().isInterrupted) return Outcome(null, "중단됨", trail)
                    val v = VARIANTS[idx]
                    var r = request(apiKey, text, style, v)
                    if (r.code == -1 && !quick && !Thread.currentThread().isInterrupted) {
                        try {
                            Thread.sleep(NET_RETRY_DELAY_MS)
                        } catch (_: InterruptedException) {
                            return Outcome(null, "중단됨", trail)
                        }
                        r = request(apiKey, text, style, v)
                    }
                    when {
                        r.pcm != null -> {
                            workingVariant = idx
                            return Outcome(r.pcm, "성공 ${variantLabel(v)}", trail)
                        }
                        r.code == 429 -> {
                            trail.add("${variantLabel(v)}=429")
                            quotaVariants.add(idx)
                            break // 같은 모델의 다른 요청 모양은 의미 없음 — 다음 모델(한도 따로)로 넘어간다
                        }
                        r.code == 401 || r.code == 403 -> {
                            trail.add("${variantLabel(v)}=${r.code}")
                            return Outcome(
                                null,
                                "HTTP ${r.code} — API 키/권한 문제 (${variantLabel(v)}${if (r.err.isBlank()) "" else " · ${r.err}"})",
                                trail
                            )
                        }
                        r.code == -1 -> {
                            trail.add("${variantLabel(v)}=네트워크/시간초과")
                            return Outcome(
                                null,
                                "네트워크 오류/타임아웃 (${variantLabel(v)}${if (r.err.isBlank()) "" else " · ${r.err}"})",
                                trail,
                                quota = false
                            )
                        }
                        else -> {
                            trail.add("${variantLabel(v)}=${r.code}${if (r.err.isBlank()) "" else "(${r.err})"}")
                        }
                    }
                }
            }

            if (quotaVariants.isNotEmpty()) {
                if (quick) {
                    return Outcome(null, "HTTP 429 한도 초과", trail, quota = true)
                }
                // 한도(429): 1초 → 2초, 두 번만 짧게 다시 시도한다.
                val retryIdx = if (workingVariant >= 0 && quotaVariants.contains(workingVariant)) {
                    workingVariant
                } else {
                    quotaVariants.first()
                }
                val v = VARIANTS[retryIdx]
                for ((i, delay) in QUOTA_RETRY_DELAYS_MS.withIndex()) {
                    try {
                        Thread.sleep(delay)
                    } catch (_: InterruptedException) {
                        return Outcome(null, "중단됨", trail)
                    }
                    val r = request(apiKey, text, style, v)
                    when {
                        r.pcm != null -> {
                            workingVariant = retryIdx
                            return Outcome(r.pcm, "429 재시도 ${i + 1}회 만에 성공 ${variantLabel(v)}", trail, quota = true, retries = i + 1)
                        }
                        r.code == 429 -> {
                            trail.add("재시도${i + 1}:429")
                        }
                        else -> {
                            trail.add("재시도${i + 1}:${variantLabel(v)}=${if (r.code == -1) "네트워크/시간초과" else r.code}")
                            return Outcome(null, "HTTP 429 한도 초과 · 재시도 중 ${if (r.code == -1) "네트워크 오류" else "HTTP ${r.code}"}", trail, quota = true)
                        }
                    }
                }
                return Outcome(
                    null,
                    "HTTP 429 한도 초과 · 재시도 ${QUOTA_RETRY_DELAYS_MS.size}회도 실패",
                    trail,
                    quota = true
                )
            }

            return Outcome(null, "합성 실패", trail)
        }

        private data class Result(val pcm: ByteArray?, val code: Int, val err: String = "")

        private fun variantLabel(v: Variant): String = "${v.model}(${if (v.newShape) "새형식" else "예전형식"})"

        private fun modelOrder(): List<String> {
            val models = VARIANTS.map { it.model }.distinct()
            val w = workingVariant
            return if (w >= 0 && VARIANTS[w].model in models) {
                listOf(VARIANTS[w].model) + models.filter { it != VARIANTS[w].model }
            } else {
                models
            }
        }

        private fun variantOrderFor(model: String): List<Int> {
            val list = VARIANTS.indices.filter { VARIANTS[it].model == model }
            val w = workingVariant
            return if (w >= 0 && VARIANTS[w].model == model) listOf(w) + list.filter { it != w } else list
        }

        private fun request(apiKey: String, text: String, style: VoiceStyle, variant: Variant): Result {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/${variant.model}:generateContent")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 4_500
                    readTimeout = 12_000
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
                if (code !in 200..299) {
                    val errText = try {
                        conn.errorStream?.bufferedReader()?.use { it.readText().take(600) }.orEmpty()
                    } catch (_: Exception) {
                        ""
                    }
                    return Result(null, code, extractErrorMessage(errText))
                }
                val resp = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val root = try {
                    JSONObject(resp)
                } catch (_: Exception) {
                    return Result(null, 500, "응답 파싱 실패")
                }
                val parts = root
                    .optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")
                    ?: return Result(null, 500, "응답에 오디오 없음")
                for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    val data = inline.optString("data")
                    if (data.isEmpty()) continue
                    val bytes = Base64.decode(data, Base64.DEFAULT)
                    return Result(stripWavHeader(bytes), code)
                }
                return Result(null, 500, "응답에 오디오 없음")
            } catch (e: Exception) {
                return Result(null, -1, e.javaClass.simpleName + (e.message?.let { ":${it.take(80)}" } ?: ""))
            } finally {
                conn?.disconnect()
            }
        }

        private fun extractErrorMessage(raw: String): String {
            if (raw.isBlank()) return ""
            return try {
                val error = JSONObject(raw).optJSONObject("error")
                val msg = error?.optString("message").orEmpty().ifBlank {
                    error?.optString("status").orEmpty()
                }
                msg.replace('\n', ' ').take(100)
            } catch (_: Exception) {
                raw.replace('\n', ' ').take(100)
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
            /** 시도 순서: 최신 TTS 모델(새 요청 모양) → 예전 모양 → 가벼운 모델 → 예전 모델. */
            private val VARIANTS = listOf(
                Variant("gemini-3.8-flash-tts", newShape = true),
                Variant("gemini-3.8-flash-tts", newShape = false),
                Variant("gemini-3.8-flash-lite-tts", newShape = true),
                Variant("gemini-3.8-flash-lite-tts", newShape = false),
                Variant("gemini-2.5-flash-preview-tts", newShape = false)
            )
        }
    }

    companion object {
        const val SAMPLE_RATE = 24000

        /** 이 시간 안에 합성이 끝나지 않으면 그 문장은 건너뛴다(무음으로 오래 멈추지 않게). */
        private const val SYNTH_TIMEOUT_SEC = 8L

        /** 429 한도에 걸렸을 때 짧게 다시 시도하는 간격 — 이 횟수만 기다린다. */
        private val QUOTA_RETRY_DELAYS_MS = longArrayOf(1_000L, 2_000L)

        /** 네트워크 순간 오류 한 번 더 보기 전 대기. */
        private const val NET_RETRY_DELAY_MS = 600L

        /** 같은 실패 사유를 시스템 기록에 남기는 최소 간격. */
        private const val FAIL_LOG_MIN_INTERVAL_MS = 20_000L

        /** 이번 턴(답)에서 이미 한도로 건너뛰었는지 — 다음 말(beginTurn)에서 풀린다. */
        @Volatile
        private var skipRestOfTurn = false

        @Volatile
        private var lastStatusText = "아직 시도 없음"

        /** 진단 로그 상태 요약용 한 줄. */
        fun statusSummary(): String = lastStatusText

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
