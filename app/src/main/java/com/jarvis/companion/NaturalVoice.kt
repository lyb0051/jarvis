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
 * 0.6.3 — Gemini TTS 호출 경로 제거(한도가 너무 작아 영빈님이 뺐다). 기본이자 유일한 엔진은
 * 무료 엣지(Edge) 목소리 [EdgeTtsEngine] 다(한도·API 키 없음). 합성은 [NaturalTtsEngine] 경계 뒤에 있다.
 * 실패 시 1~2회 재시도 후 그 문장(답)을 건너뛰고 폰 기본 목소리로는 절대 넘어가지 않는다.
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

    /**
     * 목소리 스타일.
     * 0.6.3: [edgeVoice] 는 설정에서 따로 고른 엣지 목소리(성격과 무관하게 고정), [rate]/[pitch] 는 엣지 프로소디 값.
     * [voice]/[style] 은 예전 Gemini TTS 프리셋 호환 필드로 남겨 둔다(엣지 엔진은 쓰지 않는다).
     */
    data class VoiceStyle(
        val voice: String,
        val style: String,
        val edgeVoice: String = "",
        val rate: String = "+0%",
        val pitch: String = "+0Hz"
    )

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
        /** 이 엔진이 Gemini API 키를 요구하는지(0.6.3 엣지는 무료라 키 없이 돈다). */
        val needsApiKey: Boolean get() = true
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

    /** 0.6.3: 지금 꽂혀 있는 합성 엔진 — 무료 엣지(Edge) 목소리가 기본이자 유일한 자연 목소리 엔진. */
    @Volatile
    var engine: NaturalTtsEngine = EdgeTtsEngine()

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
        if (skipRestOfTurn) return null
        val current = engine
        if (current.needsApiKey && apiKey.isBlank()) return null
        val outcome = try {
            current.synthesize(apiKey, text, style, quick)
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
            lastStatusText = "정상 · ${current.name} · ${outcome.detail}"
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

    companion object {
        const val SAMPLE_RATE = 24000

        /** 이 시간 안에 합성이 끝나지 않으면 그 문장은 건너뛴다(무음으로 오래 멈추지 않게). */
        private const val SYNTH_TIMEOUT_SEC = 12L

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
