package com.jarvis.companion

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
 * 자비스 음성 인식 엔진 — 구글 **Gemini Transcribe Live 1** (`gemini-transcribe-live-1`, 무료 티어).
 *
 * 0.5.1: 오프라인 Vosk 중심이던 호출어·받아쓰기를 이 실시간 WebSocket 엔진으로 교체한다.
 * (피크라 앱의 `GeminiLiveWakeClient`를 2026-12-26 실기 검증 그대로 가져와 자비스 호출어 어휘에 맞췄다.)
 *
 * · 전송: 16 kHz mono 16-bit LE PCM(`audio/pcm;rate=16000`) 100ms 청크를
 *   `realtimeInput.audio` 로 보낸다(WebSocket `BidiGenerateContent`, v1beta).
 * · 수신: `serverContent.interimInputTranscription`(실시간 부분 결과)과
 *   `serverContent.inputTranscription`(확정 결과)을 [Listener]로 전달한다.
 * · `setupComplete` 를 받기 전에는 오디오를 보내지 않는다([sendAudio]가 false를 돌려준다).
 * · 한 연결은 최대 10분이라 `sessionResumption` 핸들을 보관하고, `goAway` 또는 9분 30초가 지나면
 *   핸들로 이어서 재연결한다. 재개가 실패하면 핸들을 버리고 새 세션으로 다시 붙는다.
 * · 연결 오류·429 는 지수 백오프(1→2→4초)로 다시 시도하고, 4번 연속 실패하면 [Listener.onGivingUp]으로
 *   알려 서비스가 오프라인 Vosk로 자동 폴백하게 한다.
 * · 보안: API 키는 URL 쿼리(`?key=`)에만 쓰고 로그·진단 문구에는 절대 남기지 않는다([maskKey]).
 * · 받아쓴 문장은 [Listener] 밖으로 나가지 않으며 이 클래스는 아무것도 저장·기록하지 않는다.
 *
 * 모든 [Listener] 콜백은 메인 스레드로 전달된다.
 */
class GeminiLiveSttClient(
    apiKey: String,
    private val listener: Listener
) {
    interface Listener {
        /** 연결(또는 재연결)을 시작할 때. reconnectCount 0이면 첫 연결. */
        fun onConnecting(reconnectCount: Int)

        /** `setupComplete` 수신 — 이제부터 오디오를 보낼 수 있다. */
        fun onReady(resumed: Boolean, reconnectCount: Int)

        /** 서버가 곧 끊겠다고 알림(`goAway`). 클라이언트가 곧바로 재연결을 시작한다. */
        fun onGoAway(timeLeft: String?)

        /** 실시간 부분 인식 결과(interim). */
        fun onInterim(text: String)

        /** 확정 인식 결과(final). */
        fun onFinal(text: String)

        /** 연결 실패 — retryInMs 뒤 다시 시도한다. */
        fun onFailure(reason: String, retryInMs: Long?, reconnectCount: Int)

        /** 연속 실패로 이 클라이언트를 더 시도하지 않는다 — 서비스가 Vosk로 폴백한다. */
        fun onGivingUp(reason: String, reconnectCount: Int)

        /** 진단용 참고 메모(세션 재개 실패 → 새 세션 등). */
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

    /** 연결을 시작한다. 이미 연결돼 있으면 아무 것도 하지 않는다. */
    fun start() {
        stopped = false
        connect()
    }

    /** 스트림을 닫고 예약된 재시도를 모두 취소한다. */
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

    /** 100ms(3,200바이트) PCM 청크를 보낸다. setupComplete 전이면 false를 돌려준다. */
    fun sendAudio(pcm: ByteArray): Boolean {
        if (!ready || stopped) return false
        val ws = webSocket ?: return false
        val audio = JSONObject()
            .put("data", Base64.encodeToString(pcm, Base64.NO_WRAP))
            .put("mimeType", AUDIO_MIME_TYPE)
        val msg = JSONObject().put("realtimeInput", JSONObject().put("audio", audio))
        return try {
            ws.send(msg.toString())
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 오디오 스트림을 잠시 끝냈다고 알린다(하이브리드 VAD).
     * 자동 VAD가 켜져 있을 때만 보내야 하며, 다시 [sendAudio]를 보내면 스트림이 이어진다.
     */
    fun sendAudioStreamEnd(): Boolean {
        if (!ready || stopped) return false
        val ws = webSocket ?: return false
        return try {
            ws.send(JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)).toString())
        } catch (_: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------
    // 연결·재연결
    // ------------------------------------------------------------------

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

    /** 9분 30초 경과·goAway 때 부드럽게 새 연결로 넘긴다(핸들이 있으면 세션을 이어서). */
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
            // 핸들로 세션 재개가 안 되면 핸들을 버리고 새 세션으로 붙는다.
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
                if (this@GeminiLiveSttClient.webSocket === webSocket && !stopped) {
                    connecting = false
                    sendSetup(webSocket)
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handler.post {
                if (this@GeminiLiveSttClient.webSocket === webSocket && !stopped) {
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
                if (this@GeminiLiveSttClient.webSocket === webSocket) {
                    handleSocketEnded("서버 종료($code" + (if (safeReason.isNotBlank()) " $safeReason" else "") + ")")
                }
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val detail = describeFailure(t, response, key)
            handler.post {
                if (this@GeminiLiveSttClient.webSocket === webSocket) {
                    handleSocketEnded(detail)
                }
            }
        }
    }

    private fun sendSetup(ws: WebSocket) {
        val ok = try {
            ws.send(buildSetupJson(resumeHandle))
        } catch (_: Exception) {
            false
        }
        if (!ok) {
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

    // ------------------------------------------------------------------
    // 서버 메시지 처리
    // ------------------------------------------------------------------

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
            val timeLeft = msg.optJSONObject("goAway")?.optString("timeLeft", "")?.takeIf { it.isNotBlank() }
            listener.onGoAway(timeLeft)
            renewSession("goAway")
            return
        }
        if (msg.has("serverContent")) {
            val sc = msg.optJSONObject("serverContent") ?: return
            val interim = sc.optJSONObject("interimInputTranscription")?.optString("text", "").orEmpty().trim()
            if (interim.isNotEmpty()) listener.onInterim(interim)
            val finalText = sc.optJSONObject("inputTranscription")?.optString("text", "").orEmpty().trim()
            if (finalText.isNotEmpty()) listener.onFinal(finalText)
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
        return maskKey(s)
    }

    companion object {
        const val MODEL_NAME = "gemini-transcribe-live-1"
        const val MODEL_RESOURCE = "models/$MODEL_NAME"

        /** Live API WebSocket(BidiGenerateContent, v1beta). 키는 연결 시 ?key= 로만 붙는다. */
        const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val AUDIO_MIME_TYPE = "audio/pcm;rate=16000"
        const val CLOSE_NORMAL = 1000

        /** 한 연결이 최대 10분이라 9분 30초에 미리 새 연결로 넘긴다. */
        const val SESSION_RENEW_AFTER_MS = 570_000L
        const val RECONNECT_DELAY_MS = 300L
        const val SETUP_TIMEOUT_MS = 20_000L
        const val MAX_CONSECUTIVE_FAILURES = 4
        const val BACKOFF_BASE_MS = 1_000L
        const val BACKOFF_MAX_MS = 30_000L

        /** 자비스 호출어 후보를 편향하는 사용자 어휘(최대 1,000개 중 7개). */
        val CUSTOM_VOCABULARY = listOf(
            "자비스", "쟈비스", "자비스야", "피크라", "피클아", "피클라", "헤이 구글"
        )

        private val KEY_PARAM_REGEX = Regex("([?&]key=)[^&\\s\"']+")

        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        /** URL·문자열 속 `key=...` 값을 지운다. API 키 값은 로그·진단에 절대 남기지 않는다. */
        fun maskKey(text: String?): String {
            if (text.isNullOrEmpty()) return ""
            return text.replace(KEY_PARAM_REGEX, "$1***")
        }

        /** `setup` JSON — 모델·한국어·사용자 어휘·세션 재개·자동 VAD(프리패딩 0.5초·무음 1초). */
        internal fun buildSetupJson(handle: String?): String {
            val transcription = JSONObject()
                .put("languageCodes", JSONArray().put("ko-KR"))
                .put("customVocabulary", JSONArray(CUSTOM_VOCABULARY))
            val resumption = JSONObject()
            if (!handle.isNullOrBlank()) resumption.put("handle", handle)
            val autoVad = JSONObject()
                .put("prefixPaddingMs", 500)
                .put("silenceDurationMs", 1000)
                .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
            val setup = JSONObject()
                .put("model", MODEL_RESOURCE)
                .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("TEXT")))
                .put("inputAudioTranscription", transcription)
                .put("sessionResumption", resumption)
                .put("realtimeInputConfig", JSONObject().put("automaticActivityDetection", autoVad))
            return JSONObject().put("setup", setup).toString()
        }

        private fun describeFailure(t: Throwable, response: Response?, key: String): String {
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
                    JSONObject(body).optJSONObject("error")?.optString("message", "")?.take(160)
                        ?: body.take(160)
                } catch (_: Exception) {
                    body.take(160)
                }
                if (excerpt.isNotBlank()) sb.append(": ").append(excerpt)
            }
            val tm = t.message
            if (!tm.isNullOrBlank()) sb.append(" (").append(tm.take(120)).append(")")
            var text = sb.toString()
            if (key.isNotEmpty()) text = text.replace(key, "[key]")
            return maskKey(text).take(300)
        }

        /**
         * 설정 화면 '연결 테스트' — 실제 WebSocket 핸드셰이크와 `setupComplete`를 확인한다.
         * 키를 저장하지 않는다. 결과 콜백은 메인 스레드로 온다.
         */
        fun testConnection(apiKey: String, callback: (Boolean, String) -> Unit) {
            val key = apiKey.trim()
            if (key.isEmpty()) {
                callback(false, "API 키가 비어 있어요")
                return
            }
            val handler = Handler(Looper.getMainLooper())
            val done = AtomicBoolean(false)
            val wsHolder = arrayOfNulls<WebSocket>(1)
            val finish = { ok: Boolean, message: String ->
                if (done.compareAndSet(false, true)) {
                    handler.removeCallbacksAndMessages(null)
                    try {
                        wsHolder[0]?.close(CLOSE_NORMAL, null)
                    } catch (_: Exception) {
                    }
                    var safe = message
                    if (key.isNotEmpty()) safe = safe.replace(key, "[key]")
                    callback(ok, maskKey(safe))
                }
            }
            val request = try {
                Request.Builder().url(WS_URL + "?key=" + key).build()
            } catch (e: Exception) {
                callback(false, "요청을 만들지 못했어요: ${e.javaClass.simpleName}")
                return
            }
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    try {
                        webSocket.send(buildSetupJson(null))
                    } catch (_: Exception) {
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = try {
                        JSONObject(text)
                    } catch (_: Exception) {
                        return
                    }
                    if (msg.has("setupComplete")) {
                        handler.post { finish(true, "연결 성공 — Gemini Transcribe Live 1이 응답했어요") }
                    } else if (msg.has("error")) {
                        val err = msg.optJSONObject("error")
                        val code = err?.optInt("code", 0) ?: 0
                        val m = err?.optString("message", "").orEmpty().take(120)
                        handler.post { finish(false, "서버 오류($code): $m") }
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
                    handler.post { finish(false, "연결이 닫혔어요 (code $code)") }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val detail = describeFailure(t, response, key)
                    handler.post { finish(false, "연결 실패: $detail") }
                }
            }
            val ws = try {
                sharedClient.newWebSocket(request, listener)
            } catch (e: Exception) {
                callback(false, "연결을 시작하지 못했어요: ${e.javaClass.simpleName}")
                return
            }
            wsHolder[0] = ws
            handler.postDelayed(
                { finish(false, "응답 시간 초과(15초) — 네트워크와 API 키를 확인해 주세요") },
                15_000L
            )
        }
    }
}
