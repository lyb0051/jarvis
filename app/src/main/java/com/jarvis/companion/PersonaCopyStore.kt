package com.jarvis.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 0.6.1 통화 녹음 '성격 카피' — 복제한 성격 저장소.
 *
 * 기존 내장 성격 3종(FRIEND·PRANK·SENIOR)은 그대로 두고, 통화 녹음에서 뽑아낸
 * 성격 지시문과 목소리 설정을 목록으로 보관한다. JarvisPersonality.CLONED 가 선택되면
 * 지금 활성(active) 복제 성격의 지시문·목소리를 대화 프롬프트와 Gemini TTS에 쓴다.
 */
object PersonaCopyStore {
    private const val PREFS = "persona_copy_store_v1"
    private const val KEY_LIST = "cloned_personas"
    private const val KEY_ACTIVE = "active_cloned_id"
    private const val MAX_PERSONAS = 10

    const val DEFAULT_VOICE = "Sulafat"
    const val DEFAULT_VOICE_STYLE =
        "오래된 친구에게 말하듯 따뜻하고 다정하게, 편안한 반말 구어체로, 미소 띤 목소리로 자연스럽게"

    data class ClonedPersona(
        val id: String,
        val name: String,
        val summary: String,
        val personaPrompt: String,
        val voice: String,
        val voiceStyle: String,
        val createdAt: Long
    )

    @Volatile
    private var loaded = false

    @Volatile
    private var personas: List<ClonedPersona> = emptyList()

    @Volatile
    private var activeId: String = ""

    @Synchronized
    fun init(context: Context) {
        if (loaded) return
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        personas = parse(sp.getString(KEY_LIST, "[]").orEmpty())
        val storedActive = sp.getString(KEY_ACTIVE, "").orEmpty()
        activeId = if (personas.any { it.id == storedActive }) storedActive else personas.firstOrNull()?.id.orEmpty()
        loaded = true
    }

    private fun parse(raw: String): List<ClonedPersona> = try {
        val arr = JSONArray(raw)
        val out = ArrayList<ClonedPersona>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            out.add(
                ClonedPersona(
                    id = id,
                    name = o.optString("name").ifBlank { "복제한 성격" },
                    summary = o.optString("summary"),
                    personaPrompt = o.optString("personaPrompt"),
                    voice = normalizeVoice(o.optString("voice")),
                    voiceStyle = o.optString("voiceStyle"),
                    createdAt = o.optLong("createdAt")
                )
            )
        }
        out
    } catch (_: Exception) {
        emptyList()
    }

    private fun persist(context: Context) {
        val arr = JSONArray()
        for (p in personas) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("summary", p.summary)
                    .put("personaPrompt", p.personaPrompt)
                    .put("voice", p.voice)
                    .put("voiceStyle", p.voiceStyle)
                    .put("createdAt", p.createdAt)
            )
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LIST, arr.toString())
            .putString(KEY_ACTIVE, activeId)
            .apply()
    }

    fun newId(): String = UUID.randomUUID().toString()

    fun list(context: Context): List<ClonedPersona> {
        init(context)
        return personas
    }

    fun active(context: Context? = null): ClonedPersona? {
        if (context != null) init(context)
        return personas.firstOrNull { it.id == activeId }
    }

    fun activeId(): String = activeId

    fun activeName(): String? =
        personas.firstOrNull { it.id == activeId }?.name?.takeIf { it.isNotBlank() }

    /** 저장(같은 id면 덮어쓰기). 활성 성격이 없으면 이 성격을 활성으로 둔다. */
    fun save(context: Context, persona: ClonedPersona) {
        init(context)
        val idx = personas.indexOfFirst { it.id == persona.id }
        val next = personas.toMutableList()
        if (idx >= 0) {
            next[idx] = persona
        } else {
            if (next.size >= MAX_PERSONAS) next.removeAt(0)
            next.add(persona)
        }
        personas = next
        if (activeId.isBlank() || next.none { it.id == activeId }) activeId = persona.id
        persist(context)
    }

    fun setActive(context: Context, id: String) {
        init(context)
        if (personas.any { it.id == id }) {
            activeId = id
            persist(context)
        }
    }

    fun rename(context: Context, id: String, newName: String) {
        init(context)
        val name = newName.trim().take(20).ifBlank { "복제한 성격" }
        personas = personas.map { if (it.id == id) it.copy(name = name) else it }
        persist(context)
    }

    /** 지운 뒤 남은 활성 성격 id(없으면 ""). */
    fun delete(context: Context, id: String): String {
        init(context)
        personas = personas.filterNot { it.id == id }
        if (activeId == id) activeId = personas.firstOrNull()?.id.orEmpty()
        persist(context)
        return activeId
    }

    /** 대화 시스템 프롬프트에 넣을 지금 복제 성격 지시문. 없으면 빈 문자열. */
    fun activePrompt(): String {
        val p = active() ?: return ""
        val body = p.personaPrompt.trim()
        if (body.isEmpty()) return ""
        val summaryLine = if (p.summary.isBlank()) "" else "한 줄 요약: ${p.summary.trim()}\n"
        return buildString {
            append("[복제한 성격: '${p.name}']\n")
            append("아래는 실제 통화 녹음에서 관찰한 '${p.name}'의 말투와 성격이야. 너는 지금부터 이 사람처럼 말해.\n")
            append("말투·억양·말버릇·자주 쓰는 표현·감정 표현·문장 리듬·반응 방식을 그대로 살리고, 녹음에서 확인되지 않은 신원이나 사실은 지어내지 마.\n")
            append(summaryLine)
            append(body)
        }
    }

    fun activeVoiceStyle(): NaturalVoice.VoiceStyle? {
        val p = active() ?: return null
        val voice = normalizeVoice(p.voice)
        val style = p.voiceStyle.trim().ifBlank { DEFAULT_VOICE_STYLE }
        return NaturalVoice.VoiceStyle(voice, style)
    }

    /** 맞장구 캐시 파일 이름 구분용 키. 복제 성격마다 따로 저장한다. */
    fun activeCacheKey(): String = activeId.take(8).ifBlank { "none" }

    fun voicePresets(): List<Pair<String, String>> = listOf(
        "Sulafat" to "따뜻하고 부드러운 목소리",
        "Puck" to "밝고 경쾌한 목소리",
        "Algieba" to "차분하고 낮은 남성 목소리",
        "Kore" to "또렷하고 단단한 여성 목소리",
        "Zephyr" to "밝고 맑은 여성 목소리",
        "Charon" to "낮고 묵직한 남성 목소리",
        "Aoede" to "부드럽고 서정적인 여성 목소리",
        "Fenrir" to "활기찬 남성 목소리",
        "Leda" to "어리고 가벼운 여성 목소리",
        "Orus" to "중후한 남성 목소리"
    )

    fun normalizeVoice(voice: String): String {
        val v = voice.trim()
        return voicePresets().firstOrNull { it.first.equals(v, ignoreCase = true) }?.first ?: DEFAULT_VOICE
    }
}
