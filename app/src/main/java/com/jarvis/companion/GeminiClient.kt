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

    /** 대화용 기본값. 0.9는 말이 너무 튀어서(가끔 까칠하게) 0.8로 낮췄다. */
    const val DEFAULT_TEMPERATURE = 0.7
    const val DEFAULT_MAX_TOKENS = 300

    /**
     * 0.4.8 목소리 받아쓰기: WAV 음성을 보내 한국어 글자로 받는다.
     * 잡음뿐이면 빈 문자열. 호출어 '자비스'·'피크라'는 빼고 돌려준다.
     */
    suspend fun transcribe(apiKey: String, model: String, wav: ByteArray): Result<String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.failure(IllegalStateException("API 키가 비어 있습니다"))
        var conn: HttpURLConnection? = null
        try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            val audioPart = JSONObject().put(
                "inline_data",
                JSONObject().put("mime_type", "audio/wav").put("data", Base64.encodeToString(wav, Base64.NO_WRAP))
            )
            val instruction = JSONObject().put(
                "text",
                "이 음성은 차 안이나 시끄러운 곳에서 녹음된 한국어일 수 있어. 사람이 한 말만 그대로 받아 적어. " +
                    "맨 앞의 호출어 '자비스' 또는 '피크라'(자비스야·피클아·피클라 등)는 빼. 고치거나 요약하지 말고 들린 그대로. " +
                    "사람 말소리가 없거나 잡음뿐이면 [없음]만 출력해. 받아 적은 문장 말고 다른 말은 쓰지 마."
            )
            val body = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(audioPart).put(instruction))))
                .put("generationConfig", JSONObject().put("temperature", 0.0).put("maxOutputTokens", 200))
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                if (code == 404 && model != FALLBACK_MODEL) {
                    conn.disconnect()
                    return@withContext transcribe(apiKey, FALLBACK_MODEL, wav)
                }
                return@withContext Result.failure(RuntimeException("HTTP $code"))
            }
            val resp = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val parts = JSONObject(resp).optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts")
            val sb = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    sb.append(parts.optJSONObject(i)?.optString("text").orEmpty())
                }
            }
            val text = sb.toString().trim().trim('"', '“', '”')
            Result.success(if (text.contains("[없음]") || text == "없음") "" else text)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    /** 저장된 모델이 404를 내면 대신 쓰는 별칭 모델(구글이 늘 최신 flash-lite로 연결해 준다). */
    const val FALLBACK_MODEL = "gemini-flash-lite-latest"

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
        imageJpeg: ByteArray? = null,
        temperature: Double = DEFAULT_TEMPERATURE,
        maxOutputTokens: Int = DEFAULT_MAX_TOKENS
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

            val payload = buildPayload(systemInstruction, history, userText, imageJpeg, temperature, maxOutputTokens)

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }

            if (code !in 200..299) {
                if (code == 404 && model != FALLBACK_MODEL) {
                    // 모델 이름이 바뀌었거나 닫힌 경우: 항상 살아 있는 별칭 모델로 한 번 더 시도한다.
                    conn.disconnect()
                    return@withContext ask(
                        apiKey, FALLBACK_MODEL, systemInstruction, userText, history, imageJpeg,
                        temperature, maxOutputTokens
                    )
                }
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
        temperature: Double = DEFAULT_TEMPERATURE,
        maxOutputTokens: Int = DEFAULT_MAX_TOKENS,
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

            val payload = buildPayload(systemInstruction, history, userText, imageJpeg, temperature, maxOutputTokens)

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
                if (code == 404 && model != FALLBACK_MODEL) {
                    conn.disconnect()
                    return@withContext askStream(
                        apiKey, FALLBACK_MODEL, systemInstruction, userText, history, imageJpeg,
                        temperature, maxOutputTokens, onChunk
                    )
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
        imageJpeg: ByteArray?,
        temperature: Double,
        maxOutputTokens: Int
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
                    .put("temperature", temperature)
                    // 말 길이는 토큰 한도가 아니라 프롬프트의 말투 규칙이 잡는다.
                    // (flash-lite 계열은 기본 thinking이 최소라 생각 설정은 보내지 않는다)
                    .put("maxOutputTokens", maxOutputTokens)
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
