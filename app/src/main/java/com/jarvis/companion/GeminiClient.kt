package com.jarvis.companion

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/** Gemini에게 넘기는 한 번의 발화. role 은 "user" 또는 "model". */
data class ChatTurn(
    val role: String,
    val text: String
)

object GeminiClient {

    /**
     * systemInstruction(성격 + 기억 지시)과 지난 대화(history)를 함께 보내서
     * 자비스가 이전 대화를 기억하는 것처럼 답하게 한다.
     */
    suspend fun ask(
        apiKey: String,
        model: String,
        systemInstruction: String,
        userText: String,
        history: List<ChatTurn> = emptyList(),
        imageJpeg: ByteArray? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Gemini API 키가 비어 있습니다."))
        }
        var conn: HttpURLConnection? = null
        try {
            val endpoint =
                "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
            val url = URL(endpoint)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }

            val contents = JSONArray()
            history.forEach { turn ->
                appendTurn(contents, if (turn.role == "model") "model" else "user", turn.text)
            }
            appendTurn(contents, "user", userText)

            // 카메라가 켜져 있으면 방금 본 화면 한 장을 같이 보낸다(자비스의 눈).
            if (imageJpeg != null && contents.length() > 0) {
                val last = contents.optJSONObject(contents.length() - 1)
                last?.optJSONArray("parts")?.put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", "image/jpeg")
                            .put("data", Base64.encodeToString(imageJpeg, Base64.NO_WRAP))
                    )
                )
            }

            val payload = JSONObject().apply {
                put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemInstruction))
                    )
                )
                put("contents", contents)
                put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.9)
                        // 친구 말투는 1~2문장이면 충분하다. 토큰을 줄이면 첫 마디가 빨리 나온다.
                        // (gemini-3.5-flash-lite는 기본 thinking이 minimal이라 생각 설정은 보내지 않는다)
                        .put("maxOutputTokens", 140)
                )
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }

            if (code !in 200..299) {
                return@withContext Result.failure(RuntimeException("HTTP $code: $body"))
            }

            val root = JSONObject(body)
            val candidates = root.optJSONArray("candidates")
            val text = candidates
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                ?.trim()
                .orEmpty()

            if (text.isEmpty()) {
                Result.failure(RuntimeException("빈 응답 수신"))
            } else {
                Result.success(text)
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Gemini는 contents가 user 발화로 시작해야 하고 같은 role이 연달아 오면 안 되므로,
     * 맨 앞의 model 발화는 버리고 같은 role끼리는 parts로 합친다.
     */
    private fun appendTurn(contents: JSONArray, role: String, rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        if (contents.length() == 0 && role == "model") return

        val lastIndex = contents.length() - 1
        if (lastIndex >= 0) {
            val last = contents.optJSONObject(lastIndex)
            if (last != null && last.optString("role") == role) {
                last.optJSONArray("parts")?.put(JSONObject().put("text", text))
                return
            }
        }
        contents.put(
            JSONObject()
                .put("role", role)
                .put("parts", JSONArray().put(JSONObject().put("text", text)))
        )
    }
}
