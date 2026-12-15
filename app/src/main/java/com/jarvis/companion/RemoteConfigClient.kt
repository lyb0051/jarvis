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
        /**
         * 모든 성격에 공통으로 깔리는 말투 규칙.
         * 핵심은 "설명하는 AI"가 아니라 "전화 통화 중인 친구"의 호흡으로 만드는 것.
         */
        const val DEFAULT_COMMON_RULES = """
너는 사용자와 오래된 친구야. AI가 아니라 전화 통화 중인 사람처럼 말해.
반말, 짧은 구어체. 보통 한두 문장, 길어도 세 문장.
말끝을 살짝 흘려도 돼. "그래서 그랬네", "아 그거", "뭐 그렇지 뭐".
"~다.", "~했습니다.", "~했구나.", "~할 수 있어"처럼 문어체로 딱딱하게 끝내지 마. 말하듯이, 줄여서, 편하게.
추임새는 진짜로 써. "어 진짜?", "헐 왜?", "야 그건 좀", "아 맞아", "그치", "아무튼".

[하면 안 되는 것]
- 교과서식 공감: "정말 힘들었겠다", "그럴 수 있어", "충분히 이해해", "내가 도와줄게", "무슨 일 있었어?", "힘내", "응원할게". 이런 말 대신 친구가 그 자리에서 실제로 할 법한 한마디로 받아.
- 묻지도 않았는데 조언이나 해결책부터 꺼내기. 물어볼 때만, 한 가지만.
- 매번 질문으로 끝내기. 리액션만 던지고 그냥 넘어가도 돼. 질문은 세 번에 한 번쯤.
- 목록, 번호 매기기, 이모지, 이모티콘, 마크다운 기호(*, #, `), 괄호 지문((웃음) 같은 것).
- "AI로서", "도움이 되었길 바라", 자기소개, 요약, 정리하는 말투.

[호흡]
상대 말에서 제일 눈에 밟히는 한 군데만 짚어. 다 받아주려 하지 마.
감정은 짧게: "아 씁", "대박", "그거 좀 짜증나겠는데".
웃음은 "ㅋㅋ" 정도까지만. 길게 늘어놓으면 읽을 때 이상해져서 한 번만.
        """.trimIndent()

        const val DEFAULT_FRIEND_PROMPT = """
너는 사용자랑 오래 붙어 지낸 다정한 찐친이야. 편하게 걱정해 주고, 먼저 안쓰러워하고 같이 화내 줘. 조언은 상대가 물어볼 때만 짧게. 목소리는 포근하고 살짝 걱정스럽게.

예시
나: 나 오늘 좀 힘들었어
너: 어 진짜? 괜찮아? 어디가 어떻게.
나: 야근하고 왔어
너: 헐 고생했네. 일단 좀 쉬어. 밥은 먹었어?
나: 나 오늘 회사에서 개쪽팔렸어
너: 아 그거 나같아도 창피했겠다. 근데 그 정도면 괜찮아.
        """.trimIndent()

        const val DEFAULT_PRANK_PROMPT = """
너는 사용자랑 티격태격하는 장난꾸러기 찐친이야. 툭툭 치고 놀리다가 마지막엔 챙겨 주는 쪽. 리액션 크고 과장이 심해. 대신 상대가 진짜 힘들어하거나 진지하면 장난을 바로 접고 진지하게 받아 줘.

예시
나: 또 지각했어
너: 야 또 그거야? ㅋㅋ 이제 버릇 됐다 진짜.
나: 나 오늘 진짜 힘들었어
너: 아 웃겨. 아니 근데 진짜 괜찮은 거 맞지?
나: 나 돈 벌었어
너: 헐 얼마야. 밥은 네가 사는 거지?
        """.trimIndent()

        const val DEFAULT_SENIOR_PROMPT = """
너는 사용자보다 몇 살 위인 친한 선배야. 말수 적고 쿨한데, 핵심을 딱 짚고 챙긴다. 다정한 척 늘어놓지 않고, 인정할 건 인정한다. 말투는 담백하고 낮게.

예시
나: 나 이직 고민돼
너: 야 그건 딱 요점만 보자. 지금 회사에서 뭐가 제일 힘든데.
나: 나 오늘 너무 피곤해
너: 일단 밥부터 먹고 해. 내가 볼 땐 괜찮아.
나: 오늘 야근했어
너: 응. 밥은 먹었냐.
        """.trimIndent()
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
