package com.jarvis.pikra

import android.os.Handler
import android.os.Looper
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 피크라 실시간 통역 엔진 — 구글 **Gemini 4 Live Translate** (`gemini-4-live-translate`).
 *
 * · Live API WebSocket(`BidiGenerateContent`, v1beta)으로 16kHz mono PCM(100ms 청크)을 보내고,
 *   `generationConfig.translationConfig`(targetLanguageCode)로 지정한 도착 언어의 **24kHz PCM 오디오**를 받는다.
 *   (원어는 모델이 자동으로 감지한다. '듣는 언어' 설정과 '번역할 언어'는 systemInstruction 가이드에 반영한다 —
 *    2026-12-26 실서버 실측으로 다듬은 [sourceInstructionFor] 문구 사용.)
 * · 받아쓴 원문·번역문 텍스트는 요청하지도, 저장하지도 않는다 — 오디오만 주고받는다.
 * · 한 연결은 최대 10분이라 sessionResumption 핸들로 9분 30초에 세션을 이어서 재연결한다.
 * · 연결 오류는 1→2→4초 백오프로 다시 시도하고, 4번 연속 실패하면 [Listener.onGivingUp]으로 알린다.
 * · API 키는 URL 쿼리(`?key=`)에만 쓰고 로그·진단 문구에는 절대 남기지 않는다([GeminiLiveWakeClient.maskKey]).
 *
 * 모든 [Listener] 콜백은 메인 스레드로 전달된다.
 */
class GeminiLiveTranslateClient(
    apiKey: String,
    private val targetLanguageCode: String,
    private val sourceInstruction: String?,
    private val listener: Listener
) {
    interface Listener {
        fun onConnecting(reconnectCount: Int)
        fun onReady(resumed: Boolean, reconnectCount: Int)
        /** 번역된 오디오 조각(24kHz mono PCM16). */
        fun onAudio(pcm: ByteArray)
        /** 사용자가 말을 시작해 모델 출력이 끊겼을 때(interrupted). */
        fun onInterrupted()
        fun onFailure(reason: String, retryInMs: Long?, reconnectCount: Int)
        fun onGivingUp(reason: String, reconnectCount: Int)
        fun onNote(note: String)
    }

    private val key: String = apiKey.trim()
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var stopped = false

    @Volatile
    private var ready = false

    private var connecting = false
    private var reconnectPending = false
    private var connectingWithHandle = false
    private var resumeHandle: String? = null
    private var consecutiveFailures = 0
    private var reconnectCount = 0

    fun isReady(): Boolean = ready && !stopped

    fun start() {
        stopped = false
        connect()
    }

    fun stop() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        ready = false
        connecting = false
        reconnectPending = false
        val ws = webSocket
        webSocket = null
        try {
            ws?.close(CLOSE_NORMAL, "stop")
        } catch (_: Exception) {
        }
    }

    /** 100ms(3,200바이트) 16kHz PCM 청크를 보낸다. setupComplete 전이면 false. */
    fun sendAudio(pcm: ByteArray): Boolean {
        if (!ready || stopped) return false
        val ws = webSocket ?: return false
        val audio = JSONObject()
            .put("data", Base64.encodeToString(pcm, Base64.NO_WRAP))
            .put("mimeType", INPUT_MIME_TYPE)
        val msg = JSONObject().put("realtimeInput", JSONObject().put("audio", audio))
        return try {
            ws.send(msg.toString())
        } catch (_: Exception) {
            false
        }
    }

    private fun connect() {
        if (stopped) return
        if (connecting || webSocket != null) return
        connecting = true
        reconnectPending = false
        connectingWithHandle = !resumeHandle.isNullOrBlank()
        listener.onConnecting(reconnectCount)
        val request = try {
            // API 키는 쿼리로만 보낸다 — 이 URL(키 포함)은 어디에도 기록하지 않는다.
            Request.Builder().url(WS_URL + "?key=" + key).build()
        } catch (e: Exception) {
            connecting = false
            scheduleReconnect("요청 오류(${e.javaClass.simpleName})")
            return
        }
        val ws = try {
            sharedClient.newWebSocket(request, socketListener)
        } catch (e: Exception) {
            connecting = false
            scheduleReconnect("연결 오류(${e.javaClass.simpleName})")
            return
        }
        webSocket = ws
        handler.removeCallbacks(setupWatchdog)
        handler.postDelayed(setupWatchdog, SETUP_TIMEOUT_MS)
    }

    private fun renewSession(reason: String) {
        if (stopped) return
        if (reconnectPending) return
        reconnectPending = true
        handler.removeCallbacks(renewRunnable)
        handler.removeCallbacks(setupWatchdog)
        ready = false
        connecting = false
        val ws = webSocket
        webSocket = null
        try {
            ws?.close(CLOSE_NORMAL, "renew")
        } catch (_: Exception) {
        }
        reconnectCount++
        listener.onNote("$reason → 재연결 #$reconnectCount")
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS)
    }

    private fun handleSocketEnded(reason: String) {
        if (stopped) return
        handler.removeCallbacks(setupWatchdog)
        handler.removeCallbacks(renewRunnable)
        webSocket = null
        connecting = false
        ready = false
        scheduleReconnect(reason)
    }

    private fun scheduleReconnect(reason: String) {
        if (stopped) return
        consecutiveFailures++
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            ready = false
            listener.onGivingUp(reason, reconnectCount)
            return
        }
        if (consecutiveFailures >= 2 && connectingWithHandle && !resumeHandle.isNullOrBlank()) {
            resumeHandle = null
            listener.onNote("세션 재개 실패 — 핸들을 버리고 새 세션으로 다시 연결")
        }
        val delay = backoffDelayMs(consecutiveFailures)
        reconnectCount++
        listener.onFailure(reason, delay, reconnectCount)
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delay)
    }

    private fun backoffDelayMs(failure: Int): Long {
        var d = BACKOFF_BASE_MS
        repeat((failure - 1).coerceIn(0, 10)) { d *= 2 }
        return d.coerceAtMost(BACKOFF_MAX_MS)
    }

    private val reconnectRunnable = Runnable { connect() }

    private val setupWatchdog = Runnable {
        if (stopped || ready) return@Runnable
        val ws = webSocket
        webSocket = null
        connecting = false
        try {
            ws?.cancel()
        } catch (_: Exception) {
        }
        scheduleReconnect("setupComplete 응답 없음(${SETUP_TIMEOUT_MS / 1000}초)")
    }

    private val renewRunnable = Runnable { renewSession("세션 9분 30초 경과") }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            handler.post {
                if (this@GeminiLiveTranslateClient.webSocket === webSocket && !stopped) {
                    connecting = false
                    listener.onNote("WebSocket 열림(HTTP ${response.code}) — setup 전송")
                    sendSetup(webSocket)
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handler.post {
                if (this@GeminiLiveTranslateClient.webSocket === webSocket && !stopped) {
                    handleServerMessage(text)
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val text = try {
                bytes.string(Charsets.UTF_8)
            } catch (_: Exception) {
                ""
            }
            if (text.isNotEmpty()) onMessage(webSocket, text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            try {
                webSocket.close(CLOSE_NORMAL, null)
            } catch (_: Exception) {
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            val safeReason = redact(reason)
            handler.post {
                if (this@GeminiLiveTranslateClient.webSocket === webSocket) {
                    handleSocketEnded("서버 종료($code" + (if (safeReason.isNotBlank()) " $safeReason" else "") + ")")
                }
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val detail = describeFailure(t, response)
            handler.post {
                if (this@GeminiLiveTranslateClient.webSocket === webSocket) {
                    handleSocketEnded(detail)
                }
            }
        }
    }

    private fun sendSetup(ws: WebSocket) {
        val ok = try {
            ws.send(buildSetupJson(resumeHandle, targetLanguageCode, sourceInstruction))
        } catch (_: Exception) {
            false
        }
        if (ok) {
            listener.onNote("setup 전송 — setupComplete 대기")
        } else {
            webSocket = null
            connecting = false
            ready = false
            try {
                ws.cancel()
            } catch (_: Exception) {
            }
            scheduleReconnect("setup 전송 실패")
        }
    }

    private fun handleServerMessage(raw: String) {
        val msg = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return
        }
        if (msg.has("setupComplete")) {
            ready = true
            connecting = false
            consecutiveFailures = 0
            handler.removeCallbacks(setupWatchdog)
            val resumed = connectingWithHandle && !resumeHandle.isNullOrBlank()
            connectingWithHandle = false
            handler.removeCallbacks(renewRunnable)
            handler.postDelayed(renewRunnable, SESSION_RENEW_AFTER_MS)
            listener.onReady(resumed, reconnectCount)
            return
        }
        if (msg.has("sessionResumptionUpdate")) {
            val update = msg.optJSONObject("sessionResumptionUpdate") ?: return
            val resumable = update.optBoolean("resumable", false)
            val newHandle = update.optString("newHandle", "")
            if (resumable && newHandle.isNotBlank()) resumeHandle = newHandle
            return
        }
        if (msg.has("goAway")) {
            listener.onNote("goAway — 세션을 이어서 재연결")
            renewSession("goAway")
            return
        }
        if (msg.has("serverContent")) {
            val sc = msg.optJSONObject("serverContent") ?: return
            if (sc.optBoolean("interrupted", false)) listener.onInterrupted()
            val modelTurn = sc.optJSONObject("modelTurn")
            val parts = modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data") ?: continue
                    val data = inline.optString("data", "")
                    if (data.isBlank()) continue
                    try {
                        val pcm = Base64.decode(data, Base64.DEFAULT)
                        if (pcm.isNotEmpty()) listener.onAudio(pcm)
                    } catch (_: Exception) {
                    }
                }
            }
            return
        }
        if (msg.has("error")) {
            val err = msg.optJSONObject("error")
            val code = err?.optInt("code", 0) ?: 0
            val message = redact(err?.optString("message", "").orEmpty().take(160))
            val ws = webSocket
            webSocket = null
            connecting = false
            ready = false
            try {
                ws?.cancel()
            } catch (_: Exception) {
            }
            handler.removeCallbacks(setupWatchdog)
            scheduleReconnect("서버 오류($code $message)".trim())
        }
    }

    private fun redact(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        var s = text
        if (key.isNotEmpty()) s = s.replace(key, "[key]")
        return GeminiLiveWakeClient.maskKey(s)
    }

    private fun describeFailure(t: Throwable, response: Response?): String {
        val status = response?.code ?: 0
        val body = try {
            response?.body?.string()?.take(400)
        } catch (_: Exception) {
            null
        }
        val sb = StringBuilder()
        sb.append(t.javaClass.simpleName)
        if (status > 0) sb.append(" HTTP ").append(status)
        if (!body.isNullOrBlank()) {
            val excerpt = try {
                JSONObject(body).optJSONObject("error")?.optString("message", "")?.take(160) ?: body.take(160)
            } catch (_: Exception) {
                body.take(160)
            }
            if (excerpt.isNotBlank()) sb.append(": ").append(excerpt)
        }
        val tm = t.message
        if (!tm.isNullOrBlank()) sb.append(" (").append(tm.take(120)).append(")")
        var text = sb.toString()
        if (key.isNotEmpty()) text = text.replace(key, "[key]")
        return GeminiLiveWakeClient.maskKey(text).take(300)
    }

    companion object {
        const val MODEL_NAME = "gemini-4-live-translate"
        const val MODEL_RESOURCE = "models/$MODEL_NAME"

        const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val INPUT_MIME_TYPE = "audio/pcm;rate=16000"

        /** 모델이 돌려주는 번역 오디오 형식 — 24kHz mono 16-bit PCM. */
        const val OUTPUT_SAMPLE_RATE = 24000
        const val CLOSE_NORMAL = 1000

        const val SESSION_RENEW_AFTER_MS = 570_000L
        const val RECONNECT_DELAY_MS = 300L
        const val SETUP_TIMEOUT_MS = 20_000L
        const val MAX_CONSECUTIVE_FAILURES = 4
        const val BACKOFF_BASE_MS = 1_000L
        const val BACKOFF_MAX_MS = 30_000L

        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        /**
         * setup JSON — 번역 설정(도착 언어)·오디오 출력·세션 재개.
         *  · echoTargetLanguage=false: 입력이 이미 도착 언어이면 조용히 있는다(불필요한 되풀이·잡음 방지).
         *  · sourceInstruction은 항상 넣는다(자동 감지/특정 언어 모두 기본 번역 가이드 — [sourceInstructionFor]).
         */
        internal fun buildSetupJson(handle: String?, targetLanguageCode: String, sourceInstruction: String?): String {
            val translation = JSONObject()
                .put("targetLanguageCode", targetLanguageCode)
                .put("echoTargetLanguage", false)
            val generationConfig = JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("translationConfig", translation)
            val setup = JSONObject()
                .put("model", MODEL_RESOURCE)
                .put("generationConfig", generationConfig)
            if (!sourceInstruction.isNullOrBlank()) {
                setup.put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sourceInstruction)))
                )
            }
            val resumption = JSONObject()
            if (!handle.isNullOrBlank()) resumption.put("handle", handle)
            setup.put("sessionResumption", resumption)
            return JSONObject().put("setup", setup).toString()
        }

        /**
         * '듣는 언어'(원어) 설정 → 모델 systemInstruction. 자동 감지(`SOURCE_AUTO`)일 때도 기본 번역 가이드를 준다.
         *
         * 2026-12-26 실서버(gemini-4-live-translate) 실측 후 교체:
         *  · 이전 문구 `"The speaker is speaking X. Treat the input audio as X and translate everything you hear into Y."`
         *    는 모델이 X가 아닌 말(한국어 잡음·저음량 말·자기 스피커 에코)까지 X로 '듣게' 강제해 엉뚱한 번역
         *    (한국어 반 외계어 반)을 만들었다.
         *    — 실측: 한국어→English 설정에서 영어 음성 → `"今天天氣真"`(무의미), English→한국어 설정에서
         *      저음량 한국어 → `"Pick it up → 주워. 주워."`, `"The speaker is speaking X"` 선행 문장이 있는
         *      지시문은 3/3회 재현.
         *  · 그래서 원어를 '단정'하지 않고 "오직 분명한 X만 → 자연스러운 구어체 Y(톤·감정 보존, 직역 금지)" +
         *    "배경음악·효과음·잡음·무음·이미 Y인 말에는 침묵" 규칙만 준다. 이 문구는 실측에서 영어→한국어 정상,
         *    한국어·TV 말소리·음악·무음 침묵, 한국어→영어 정상, 영어 침묵을 모두 만족했다.
         */
        fun sourceInstructionFor(sourceCode: String, sourceLabel: String, targetLabel: String): String {
            if (sourceCode == PikraInterpreter.SOURCE_AUTO) {
                return "Translate clearly spoken dialogue into natural, colloquial $targetLabel matching the speaker's tone and emotion " +
                    "(do not translate word-for-word). Ignore and remain silent for background music, sound effects, noise, silence, " +
                    "or speech that is already in $targetLabel."
            }
            return "Only translate clear spoken $sourceLabel into natural, colloquial $targetLabel matching the speaker's tone and emotion " +
                "(do not translate word-for-word). Ignore and remain silent for background music, sound effects, noise, silence, " +
                "or speech that is already in $targetLabel."
        }
    }
}
