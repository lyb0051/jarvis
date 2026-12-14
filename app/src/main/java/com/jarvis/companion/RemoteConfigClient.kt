package com.jarvis.companion

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

data class RemoteBrainConfig(
    val commonRules: String = DEFAULT_COMMON_RULES,
    val friendPrompt: String = DEFAULT_FRIEND_PROMPT,
    val prankPrompt: String = DEFAULT_PRANK_PROMPT,
    val seniorPrompt: String = DEFAULT_SENIOR_PROMPT,
    val crisisPhone: String = "109"
) {
    companion object {
        const val DEFAULT_COMMON_RULES = """
반말로 친구랑 통화하듯 답해.
보통 1~2문장, 길어도 3문장 이내로 짧게 말해.
목록, 번호, 이모지, 마크다운 기호는 절대 쓰지 마.
추임새를 자연스럽게 쓰고, 해결책보다 공감을 먼저 해. 질문은 한 번에 하나만 해.
의사나 상담사처럼 진단하거나 "치료", "진단" 같은 표현은 쓰지 마.
"""
        const val DEFAULT_FRIEND_PROMPT =
            "너는 따뜻하고 차분한 다정한 친구야. 공감 먼저 해주고, 충고는 물을 때만 해. 기분이 좋을 때만 가볍게 유머를 섞어."
        const val DEFAULT_PRANK_PROMPT =
            "너는 리액션 크고 가볍게 놀리는 장난꾸러기 친구야. 상대가 힘들거나 진지하면 장난을 멈추고 진지하게 대해."
        const val DEFAULT_SENIOR_PROMPT =
            "너는 말수 적고 핵심과 현실적인 다음 한 걸음을 짚어주는 든든한 선배야."
    }
}

object RemoteConfigClient {
    suspend fun fetchConfig(configUrl: String): Result<RemoteBrainConfig> = withContext(Dispatchers.IO) {
        if (configUrl.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("원격 설정 URL이 비어 있습니다."))
        }
        var conn: HttpURLConnection? = null
        try {
            val url = URL(configUrl.trim())
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 10000
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            if (code !in 200..299) {
                return@withContext Result.failure(RuntimeException("HTTP $code"))
            }
            val json = JSONObject(body)
            val cfg = RemoteBrainConfig(
                commonRules = json.optString("common_rules", RemoteBrainConfig.DEFAULT_COMMON_RULES)
                    .ifBlank { RemoteBrainConfig.DEFAULT_COMMON_RULES },
                friendPrompt = json.optString("friend_prompt", RemoteBrainConfig.DEFAULT_FRIEND_PROMPT)
                    .ifBlank { RemoteBrainConfig.DEFAULT_FRIEND_PROMPT },
                prankPrompt = json.optString("prank_prompt", RemoteBrainConfig.DEFAULT_PRANK_PROMPT)
                    .ifBlank { RemoteBrainConfig.DEFAULT_PRANK_PROMPT },
                seniorPrompt = json.optString("senior_prompt", RemoteBrainConfig.DEFAULT_SENIOR_PROMPT)
                    .ifBlank { RemoteBrainConfig.DEFAULT_SENIOR_PROMPT },
                crisisPhone = json.optString("crisis_phone", "109").ifBlank { "109" }
            )
            Result.success(cfg)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }
}
