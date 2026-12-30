package com.jarvis.companion

import android.content.Context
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

/**
 * 0.6.1 통화 녹음 '성격 카피' — Gemini 분석 클라이언트.
 *
 * 1) [diarize]  오디오에서 화자 A/B를 나누고 각 화자의 3~5초 대표 구간 + 짧은 대사 힌트를 받는다.
 * 2) [analyze]  고른 화자(또는 직접 지정한 구간)의 말투·성격 지시문 + 어울리는 TTS 프리셋 목소리를 받는다.
 *
 * 앱의 기존 모델(gemini-3.5-flash-lite)·API 키를 그대로 쓰고, 404면 FALLBACK_MODEL로 한 번 더 시도한다.
 * 오류는 사람이 읽을 수 있는 한국어 메시지를 담은 PersonaCopyException 으로 던진다.
 */
object PersonaCopyAnalyzer {

    data class Speaker(
        val id: String,
        val firstSpokeMs: Long,
        val previewStartMs: Long,
        val previewEndMs: Long,
        val previewText: String,
        val description: String
    )

    data class Diarization(val speakers: List<Speaker>)

    data class Draft(
        val name: String,
        val summary: String,
        val personaPrompt: String,
        val voice: String,
        val voiceStyle: String
    )

    class PersonaCopyException(val userMessage: String, val httpCode: Int = 0, cause: Throwable? = null) :
        Exception(userMessage, cause)

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 120_000

    /** 오류를 진단 로그 한 줄에 남길 짧은 사유(녹음 원문·응답 본문은 넣지 않는다). */
    fun logReason(error: Throwable): String = when (error) {
        is PersonaCopyException -> if (error.httpCode > 0) "HTTP ${error.httpCode} · ${error.userMessage}" else error.userMessage
        else -> "${error.javaClass.simpleName} · ${error.message?.take(80).orEmpty()}"
    }

    /** 사용자에게 보여 줄 한국어 안내. */
    fun userMessage(error: Throwable): String = when (error) {
        is PersonaCopyException -> error.userMessage
        else -> "분석에 실패했어요. 잠시 뒤 다시 시도해 주세요. (${error.javaClass.simpleName})"
    }

    suspend fun diarize(
        context: Context,
        audio: CallAudioPreparer.Prepared
    ): Result<Diarization> = withContext(Dispatchers.IO) {
        try {
            val apiKey = JarvisPrefs.getApiKey(context)
            if (apiKey.isBlank()) throw PersonaCopyException("Gemini API 키가 없어요. 설정에서 먼저 키를 넣어 주세요.")
            val model = JarvisPrefs.getModel(context)
            val json = requestJson(apiKey, model, audio, buildDiarizePrompt(audio.durationMs), maxOutputTokens = 1500)
            Result.success(parseDiarization(json, audio.durationMs))
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun analyze(
        context: Context,
        audio: CallAudioPreparer.Prepared,
        targetHint: String
    ): Result<Draft> = withContext(Dispatchers.IO) {
        try {
            val apiKey = JarvisPrefs.getApiKey(context)
            if (apiKey.isBlank()) throw PersonaCopyException("Gemini API 키가 없어요. 설정에서 먼저 키를 넣어 주세요.")
            val model = JarvisPrefs.getModel(context)
            val json = requestJson(apiKey, model, audio, buildAnalyzePrompt(targetHint), maxOutputTokens = 3000)
            Result.success(parseDraft(json))
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    private fun buildDiarizePrompt(windowMs: Long): String = buildString {
        append("이 오디오는 두 사람이 나눈 한국어 통화 녹음이야. 통화 녹음이라 음질이 조금 다를 수 있어.\n")
        append("누가 언제 말하는지 구분해서, 아래 형식의 JSON 하나만 출력해.\n\n")
        append("{\n")
        append("  \"speakers\": [\n")
        append("    {\"id\": \"A\", \"firstSpokeMs\": 0, \"previewStartMs\": 1000, \"previewEndMs\": 5000, \"previewText\": \"이 화자가 한 대표 발화 20~40자\", \"description\": \"목소리 특징 한 줄(성별 추정, 높낮이, 말속도 등)\"},\n")
        append("    {\"id\": \"B\", \"firstSpokeMs\": 8000, \"previewStartMs\": 8000, \"previewEndMs\": 12000, \"previewText\": \"...\", \"description\": \"...\"}\n")
        append("  ]\n")
        append("}\n\n")
        append("규칙:\n")
        append("- 화자는 A, B 두 명으로만 나눠. 한 사람 목소리만 들리면 speakers에 한 명만 넣어.\n")
        append("- timestamp는 모두 이 오디오의 처음(0)부터 센 밀리초(ms)야. 전체 길이는 약 ${windowMs}ms야.\n")
        append("- previewStartMs~previewEndMs는 그 화자가 혼자 3~5초 이어서 말하는 구간으로 잡아. 그 구간만 들으면 누구 목소리인지 확실히 구분될 만한 곳으로.\n")
        append("- previewEndMs - previewStartMs는 3000~5000 사이로.\n")
        append("- previewText는 들린 말 그대로 짧게(20~40자)만 옮겨. 지어내지 마.\n")
        append("- 설명이나 다른 글 없이 JSON만 출력해.")
    }

    private fun buildAnalyzePrompt(targetHint: String): String = buildString {
        append("같은 통화 녹음에서 \"카피 대상 화자\"의 성격과 말투를 분석해. 아래 형식의 JSON 하나만 출력해.\n\n")
        append("카피 대상 화자: $targetHint\n\n")
        append("{\n")
        append("  \"name\": \"이 사람을 부를 짧은 이름 (녹음에서 이름이 들리면 그 이름, 없으면 '통화 속 친구')\",\n")
        append("  \"summary\": \"한 줄 소개 (20~40자, 성격·말투 특징)\",\n")
        append("  \"personaPrompt\": \"자비스가 이 사람처럼 말하도록 하는 한국어 지시문 (10~16줄)\",\n")
        append("  \"voice\": \"프리셋 목소리 이름 하나 (아래 목록에서만)\",\n")
        append("  \"voiceStyle\": \"Gemini TTS로 읽을 때의 말투·억양 지시문 (한두 문장, 한국어)\"\n")
        append("}\n\n")
        append("personaPrompt에 반드시 담을 것:\n")
        append("1. 말투 — 존댓말/반말 여부와 문장 끝맺음 습관 (예: '~거든', '~잖아', '~네요')\n")
        append("2. 말버릇·자주 쓰는 표현·추임새 — 녹음에서 실제로 들린 것만\n")
        append("3. 감정 표현 방식과 웃음·한숨 같은 반응\n")
        append("4. 문장 길이·말하는 리듬·끊는 방식\n")
        append("5. 성격 특징 — 다정함·무뚝뚝함·능청·조급함 등 관찰된 것\n")
        append("6. 상대를 부르는 호칭과 자주 하는 반응·맞장구\n")
        append("7. 하지 말아야 할 것 — 이 사람 답지 않은 말투\n")
        append("- personaPrompt에는 통화 내용의 사적인 사실(전화번호·주소·회사·돈·건강 등)과 긴 대사를 옮기지 말고, 말투·성격 규칙만 적어.\n")
        append("- 들리지 않은 것을 지어내지 마. 확실하지 않으면 '가끔', '~할 때가 있다'처럼 조심스럽게 적어.\n\n")
        append("voice 후보 (이 중 하나만):\n")
        append("Sulafat(따뜻하고 부드러운 여성), Puck(밝고 경쾌한 남성), Algieba(차분하고 낮은 남성), Kore(또렷하고 단단한 여성), ")
        append("Zephyr(밝고 맑은 여성), Charon(낮고 묵직한 남성), Aoede(부드럽고 서정적인 여성), Fenrir(활기찬 남성), ")
        append("Leda(어리고 가벼운 여성), Orus(중후한 남성)\n")
        append("- 카피 대상의 목소리 성별·톤과 가장 어울리는 것을 골라.")
    }

    private fun parseDiarization(root: JSONObject, durationMs: Long): Diarization {
        val arr = root.optJSONArray("speakers") ?: JSONArray()
        val out = ArrayList<Speaker>()
        val maxMs = if (durationMs > 0) durationMs else Long.MAX_VALUE
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val fallbackId = if (i == 0) "A" else "B"
            val id = o.optString("id").trim().uppercase().takeIf { it == "A" || it == "B" } ?: fallbackId
            if (out.any { it.id == id }) continue
            var start = o.optLong("previewStartMs", -1L)
            var end = o.optLong("previewEndMs", -1L)
            if (start < 0L || end <= start) {
                val first = o.optLong("firstSpokeMs", 0L).coerceAtLeast(0L)
                start = first.coerceAtMost((maxMs - 5000L).coerceAtLeast(0L))
                end = start + 5000L
            }
            start = start.coerceIn(0L, (maxMs - 1500L).coerceAtLeast(0L))
            end = end.coerceAtMost(maxMs)
            if (end - start < 1500L) end = (start + 5000L).coerceAtMost(maxMs)
            if (end <= start) {
                start = 0L
                end = minOf(5000L, maxMs)
            }
            out.add(
                Speaker(
                    id = id,
                    firstSpokeMs = o.optLong("firstSpokeMs", start).coerceAtLeast(0L),
                    previewStartMs = start,
                    previewEndMs = end,
                    previewText = o.optString("previewText").trim().take(80),
                    description = o.optString("description").trim().take(120)
                )
            )
            if (out.size >= 2) break
        }
        if (out.isEmpty()) {
            throw PersonaCopyException("녹음에서 사람 목소리를 찾지 못했어요. 통화 녹음 파일이 맞는지 확인해 주세요.")
        }
        return Diarization(out)
    }

    private fun parseDraft(root: JSONObject): Draft {
        val prompt = root.optString("personaPrompt").trim()
        if (prompt.isBlank()) {
            throw PersonaCopyException("성격 지시문이 비어 있어요. 다시 시도해 주세요.")
        }
        val name = root.optString("name").trim().take(20).ifBlank { "복제한 성격" }
        val summary = root.optString("summary").trim().take(80)
        val voice = PersonaCopyStore.normalizeVoice(root.optString("voice"))
        val style = root.optString("voiceStyle").trim().take(220)
            .ifBlank { PersonaCopyStore.DEFAULT_VOICE_STYLE }
        return Draft(name, summary, prompt, voice, style)
    }

    private suspend fun requestJson(
        apiKey: String,
        model: String,
        audio: CallAudioPreparer.Prepared,
        prompt: String,
        maxOutputTokens: Int
    ): JSONObject = withContext(Dispatchers.IO) {
        try {
            requestOnce(apiKey, model, audio, prompt, maxOutputTokens)
        } catch (e: PersonaCopyException) {
            if (e.httpCode == 404 && model != GeminiClient.FALLBACK_MODEL) {
                requestOnce(apiKey, GeminiClient.FALLBACK_MODEL, audio, prompt, maxOutputTokens)
            } else {
                throw e
            }
        }
    }

    private fun requestOnce(
        apiKey: String,
        model: String,
        audio: CallAudioPreparer.Prepared,
        prompt: String,
        maxOutputTokens: Int
    ): JSONObject {
        var conn: HttpURLConnection? = null
        try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
            }
            val audioPart = JSONObject().put(
                "inline_data",
                JSONObject()
                    .put("mime_type", audio.mime)
                    .put("data", Base64.encodeToString(audio.bytes, Base64.NO_WRAP))
            )
            val textPart = JSONObject().put("text", prompt)
            val body = JSONObject()
                .put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(audioPart).put(textPart))
                    )
                )
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.2)
                        .put("maxOutputTokens", maxOutputTokens)
                        .put("responseMimeType", "application/json")
                )
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = try {
                    conn.errorStream?.let { s ->
                        BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { it.readText() }
                    }.orEmpty()
                } catch (_: Exception) {
                    ""
                }
                throw PersonaCopyException(describeHttpError(code, errBody), httpCode = code)
            }
            val resp = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val text = extractText(JSONObject(resp))
            return parseJsonLoose(text)
        } catch (e: PersonaCopyException) {
            throw e
        } catch (e: java.net.SocketTimeoutException) {
            throw PersonaCopyException("Gemini가 답을 늦게 보내고 있어요. 잠시 뒤 다시 시도해 주세요. (시간 초과)", cause = e)
        } catch (e: java.io.IOException) {
            throw PersonaCopyException("인터넷 연결을 확인해 주세요. (${e.javaClass.simpleName})", cause = e)
        } catch (e: Exception) {
            throw PersonaCopyException("응답을 처리하지 못했어요. (${e.javaClass.simpleName})", cause = e)
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun describeHttpError(code: Int, body: String): String {
        val lower = body.lowercase()
        return when {
            code == 429 -> "Gemini 무료 한도를 넘었어요. 1분쯤 뒤에 다시 시도해 주세요."
            code == 401 || code == 403 -> "Gemini API 키가 올바르지 않거나 권한이 없어요. 설정에서 키를 확인해 주세요."
            code == 404 -> "지금 설정된 Gemini 모델을 찾을 수 없어요. 설정에서 모델 ID를 확인해 주세요."
            code == 413 || lower.contains("too large") || lower.contains("exceeds") || lower.contains("size") ->
                "녹음이 너무 커서 한 번에 보내지 못했어요. 더 짧은 녹음 파일로 시도해 주세요."
            code == 400 -> "요청을 Gemini가 받아들이지 않았어요. 다른 녹음 파일로 다시 시도해 주세요."
            code in 500..599 -> "Gemini 서버가 잠시 문제를 겪고 있어요. 조금 뒤에 다시 시도해 주세요."
            else -> "Gemini 분석에 실패했어요. (HTTP $code)"
        }
    }

    private fun extractText(root: JSONObject): String {
        val parts = root.optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
            ?: throw PersonaCopyException("Gemini가 빈 응답을 보냈어요. 다시 시도해 주세요.")
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            sb.append(parts.optJSONObject(i)?.optString("text").orEmpty())
        }
        if (sb.isEmpty()) {
            throw PersonaCopyException("Gemini가 빈 응답을 보냈어요. 다시 시도해 주세요.")
        }
        return sb.toString()
    }

    private fun parseJsonLoose(text: String): JSONObject {
        val cleaned = text.trim()
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start >= 0 && end > start) {
            try {
                return JSONObject(cleaned.substring(start, end + 1))
            } catch (_: Exception) {
            }
        }
        throw PersonaCopyException("Gemini 응답을 읽지 못했어요. 다시 시도해 주세요.")
    }
}
