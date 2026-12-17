package com.jarvis.companion

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 자비스의 장기 기억 (0.4.0).
 *
 * 최근 대화(history)는 길이에 한계가 있어서, 며칠 전에 한 말은 금방 밀려난다.
 * 그래서 대화가 몇 번 오갈 때마다 Gemini에게 "이 사람에 대해 오래 기억할 만한 사실"만 뽑아
 * 짧은 메모 목록으로 정리해 두고, 매번 시스템 프롬프트에 같이 넣는다.
 * PLC로 치면 휘발성 버퍼(최근 대화)와 별도로 둔 래치 메모리(사실 목록)다.
 *
 * 파일: filesDir/jarvis_facts.json  { "facts": [...], "processedUntil": epochMs, "updatedAt": epochMs }
 */
object LongTermMemory {

    private const val FILE_NAME = "jarvis_facts.json"

    /** 메모는 이 개수까지만. 넘치면 Gemini가 합치고 덜 중요한 걸 버린다. */
    const val MAX_FACTS = 60

    /** 새로 쌓인 사용자 발화가 이만큼 되면 메모를 갱신한다. */
    private const val USER_TURNS_PER_UPDATE = 4

    private val lock = Any()
    private var appContext: Context? = null
    private var facts: List<String> = emptyList()
    private var processedUntil = 0L
    private var loaded = false

    @Volatile
    private var updating = false

    fun init(context: Context) {
        synchronized(lock) {
            appContext = context.applicationContext
            if (loaded) return
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            if (file.exists()) {
                try {
                    val root = JSONObject(file.readText())
                    val arr = root.optJSONArray("facts") ?: JSONArray()
                    val list = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val f = arr.optString(i).trim()
                        if (f.isNotEmpty()) list.add(f)
                    }
                    facts = list
                    processedUntil = root.optLong("processedUntil", 0L)
                } catch (_: Exception) {
                    facts = emptyList()
                    processedUntil = 0L
                }
            }
            loaded = true
        }
    }

    fun facts(): List<String> = synchronized(lock) { facts }

    /** 시스템 프롬프트에 넣을 메모 블록. 아무것도 없으면 빈 문자열. */
    fun promptBlock(): String {
        val list = facts()
        if (list.isEmpty()) return ""
        return buildString {
            append("[사용자에 대해 네가 기억하는 것 — 오래 사귄 친구처럼 자연스럽게 활용해]\n")
            list.forEach { append("- ").append(it).append('\n') }
            append("이 기억은 필요할 때만 자연스럽게 꺼내. 목록을 읽듯이 늘어놓거나 \"기억하고 있어\"라고 자랑하지 마.")
        }
    }

    fun clear() {
        synchronized(lock) {
            facts = emptyList()
            processedUntil = System.currentTimeMillis()
            persistLocked()
        }
    }

    /**
     * 새 대화가 충분히 쌓였으면(또는 force) 메모를 갱신한다.
     * 실패해도 조용히 넘어간다 — 다음 기회에 다시 시도한다.
     */
    suspend fun maybeUpdate(apiKey: String, model: String, force: Boolean = false) {
        if (apiKey.isBlank() || updating) return
        val since = synchronized(lock) { processedUntil }
        val fresh = MemoryStore.recentConversation(80, since + 1)
        val userTurns = fresh.count { it.role == DiaryEntry.ROLE_USER }
        if (userTurns == 0) return
        if (!force && userTurns < USER_TURNS_PER_UPDATE) return
        updating = true
        try {
            val newest = fresh.maxOf { it.epochMs }
            val transcript = fresh.joinToString("\n") { entry ->
                val who = if (entry.role == DiaryEntry.ROLE_USER) "사용자" else "자비스"
                val text = entry.note.removePrefix("나: ").removePrefix("자비스: ").trim()
                "$who: ${text.take(300)}"
            }
            val current = facts()
            val instruction = """
너는 친구 AI "자비스"의 기억 정리 담당이야.
아래 [기존 메모]와 [새 대화]를 보고, 사용자에 대해 오래 기억해 두면 좋은 사실만 정리한 메모 목록을 새로 만들어.

기억할 것: 사용자의 이름이나 부르는 호칭, 하는 일과 회사 일, 진행 중인 프로젝트, 가까운 사람들(이름과 관계), 좋아하는 것과 싫어하는 것, 습관, 일정이나 약속, 고민, 목표, 최근에 있었던 중요한 일, 사용자가 "기억해"라고 한 것, 사용자가 전에 물어본 것과 그 답의 핵심.
기억하지 말 것: 인사나 잡담, 자비스가 한 말투나 농담, 확실하지 않은 추측, 음성 인식이 잘못 받아 적은 것 같은 이상한 문장, 건강 진단이나 민감한 개인정보(주민번호, 계좌번호 같은 것).

규칙:
- 사용자가 직접 말한 것만. 추측해서 덧붙이지 마.
- 한 줄에 사실 하나, 짧은 한국어 문장으로. 날짜가 중요하면 붙여.
- 기존 메모와 겹치면 합치고, 바뀐 사실은 새 내용으로 고쳐.
- 최대 ${MAX_FACTS}개. 넘치면 덜 중요한 것부터 버려.
- JSON 문자열 배열로만 답해. 다른 말은 쓰지 마. 예: ["이름은 영빈", "PLC 프로그래밍 일을 함"]
            """.trimIndent()
            val userText = buildString {
                append("[기존 메모]\n")
                if (current.isEmpty()) append("(없음)\n") else current.forEach { append("- ").append(it).append('\n') }
                append("\n[새 대화]\n")
                append(transcript)
            }
            val result = GeminiClient.ask(
                apiKey = apiKey,
                model = model,
                systemInstruction = instruction,
                userText = userText,
                history = emptyList(),
                imageJpeg = null,
                temperature = 0.2,
                maxOutputTokens = 1200
            )
            val text = result.getOrNull() ?: return
            val parsed = parseFacts(text) ?: return
            synchronized(lock) {
                facts = parsed.take(MAX_FACTS)
                processedUntil = newest
                persistLocked()
            }
        } catch (_: Exception) {
        } finally {
            updating = false
        }
    }

    private fun parseFacts(raw: String): List<String>? {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return try {
            val arr = JSONArray(raw.substring(start, end + 1))
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val f = arr.optString(i).trim()
                if (f.isNotEmpty() && f.length <= 200) out.add(f)
            }
            out
        } catch (_: Exception) {
            null
        }
    }

    private fun persistLocked() {
        val ctx = appContext ?: return
        try {
            val root = JSONObject()
                .put("facts", JSONArray(facts))
                .put("processedUntil", processedUntil)
                .put("updatedAt", System.currentTimeMillis())
            File(ctx.filesDir, FILE_NAME).writeText(root.toString())
        } catch (_: Exception) {
        }
    }

    /** 기억 화면에서 보여 줄 때 쓰는 비동기 읽기(파일 IO). */
    suspend fun load(context: Context): List<String> = withContext(Dispatchers.IO) {
        init(context)
        facts()
    }
}
