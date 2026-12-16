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

            val payload = buildPayload(systemInstruction, history, userText, imageJpeg)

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
            val text = extractText(root).trim()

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
     * 같은 요청을 SSE 스트리밍(streamGenerateContent?alt=sse)으로 보낸다.
     *
     * Gemini가 문장을 조금씩 흘려 줄 때마다 그 조각(delta)을 [onChunk]로 바로 넘겨서,
     * 호출한 쪽(JarvisService)이 첫 문장부터 곧바로 말할 수 있게 한다.
     * 끝나면 이번 답의 전체 텍스트를 Result.success로 돌려주고,
     * HTTP 오류·네트워크 예외가 나면 지금까지 받은 것과 상관없이 Result.failure를 돌려준다
     * (호출한 쪽이 이미 말한 문장을 살릴지 판단한다).
     *
     * [onChunk]는 IO 스레드에서 불린다 — UI/서비스 상태를 만지는 쪽은 알아서 메인으로 넘겨야 한다.
     */
    suspend fun askStream(
        apiKey: String,
        model: String,
        systemInstruction: String,
        userText: String,
        history: List<ChatTurn> = emptyList(),
        imageJpeg: ByteArray? = null,
        onChunk: (String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Gemini API 키가 비어 있습니다."))
        }
        var conn: HttpURLConnection? = null
        try {
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model" +
                ":streamGenerateContent?alt=sse&key=$apiKey"
            val url = URL(endpoint)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 20000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "text/event-stream")
            }

            val payload = buildPayload(systemInstruction, history, userText, imageJpeg)

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val body = try {
                    conn.errorStream?.let { stream ->
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
                    }.orEmpty()
                } catch (_: Exception) {
                    ""
                }
                return@withContext Result.failure(RuntimeException("HTTP $code: $body"))
            }

            val full = StringBuilder()
            val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    val chunk = runCatching { JSONObject(data) }.getOrNull() ?: continue
                    val delta = extractText(chunk)
                    if (delta.isEmpty()) continue
                    full.append(delta)
                    onChunk(delta)
                }
            } finally {
                try {
                    reader.close()
                } catch (_: Exception) {
                }
            }

            val text = full.toString().trim()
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

    /** 두 방식(일반·스트리밍)이 똑같은 본문을 보내도록 요청 JSON을 한 곳에서 만든다. */
    private fun buildPayload(
        systemInstruction: String,
        history: List<ChatTurn>,
        userText: String,
        imageJpeg: ByteArray?
    ): JSONObject {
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

        return JSONObject().apply {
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
                    // 0.3.7: 앞선 대화 맥락·분위기를 읽고 답할 여유를 준다(140 → 300).
                    // (말 길이는 토큰 한도가 아니라 프롬프트의 말투 규칙이 잡는다)
                    // (gemini-3.5-flash-lite는 기본 thinking이 minimal이라 생각 설정은 보내지 않는다)
                    .put("maxOutputTokens", 300)
            )
        }
    }

    /** candidates[0].content.parts[].text 를 모두 이어 붙인다(스트리밍 조각은 보통 parts 하나). */
    private fun extractText(root: JSONObject): String {
        val parts = root
            .optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: return ""
        if (parts.length() == 0) return ""
        val builder = StringBuilder()
        for (i in 0 until parts.length()) {
            val piece = parts.optJSONObject(i)?.optString("text").orEmpty()
            if (piece.isNotEmpty()) builder.append(piece)
        }
        return builder.toString()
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
