package com.jarvis.companion

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 0.4.3 순간 기억 — "알아서 잘 딱 깔끔하고 센스 있게".
 *
 * 사용자가 "기억해"라고 말하지 않아도, 방금 한 말과 지금 보이는 장면을 보고
 * "이건 나중에 친구로서 꺼내 주면 좋겠다" 싶은 순간이면 자비스가 알아서 저장한다.
 * (주차 위치, 물건 둔 곳, 누구를 만난 일, 맛집, 약속, 처음 해 본 일, 크게 기뻤던 순간 등)
 *
 * 저장하는 것: 한 줄 설명 + 그 순간 카메라 사진(있으면) + 시간 + 대략적인 장소(권한이 있으면).
 * 대답을 늦추지 않도록 판단은 대답과 따로, 뒤에서 조용히 한다.
 *
 * 파일: filesDir/jarvis_moments.json, 사진은 filesDir/moments/<id>.jpg
 */
object MomentMemory {

    data class Moment(
        val id: String,
        val at: Long,
        val note: String,
        val photoPath: String?,
        val place: String?,
        val auto: Boolean
    )

    private const val FILE_NAME = "jarvis_moments.json"
    private const val PHOTO_DIR = "moments"
    const val MAX_MOMENTS = 500

    /** 판단 호출 사이 최소 간격(무료 한도 아끼기). */
    private const val MIN_JUDGE_INTERVAL_MS = 15_000L

    private val lock = Any()
    private var appContext: Context? = null
    private var moments: List<Moment> = emptyList()
    private var loaded = false

    @Volatile
    private var lastJudgeAt = 0L

    fun init(context: Context) {
        synchronized(lock) {
            appContext = context.applicationContext
            if (loaded) return
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            if (file.exists()) {
                try {
                    val arr = JSONObject(file.readText()).optJSONArray("moments") ?: JSONArray()
                    val list = mutableListOf<Moment>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val note = o.optString("note").trim()
                        if (note.isEmpty()) continue
                        list.add(
                            Moment(
                                id = o.optString("id"),
                                at = o.optLong("at"),
                                note = note,
                                photoPath = o.optString("photo").ifBlank { null },
                                place = o.optString("place").ifBlank { null },
                                auto = o.optBoolean("auto", true)
                            )
                        )
                    }
                    moments = list.sortedByDescending { it.at }
                } catch (_: Exception) {
                    moments = emptyList()
                }
            }
            loaded = true
        }
    }

    /** 최신순. */
    fun list(): List<Moment> = synchronized(lock) { moments }

    fun delete(id: String) {
        synchronized(lock) {
            val target = moments.firstOrNull { it.id == id } ?: return
            target.photoPath?.let { path ->
                try {
                    File(path).delete()
                } catch (_: Exception) {
                }
            }
            moments = moments.filter { it.id != id }
            persistLocked()
        }
    }

    /** 시스템 프롬프트에 넣을 최근 순간 목록. "나 어디 주차했지?" 같은 질문에 답하는 근거. */
    fun promptBlock(limit: Int = 15): String {
        val recent = list().take(limit)
        if (recent.isEmpty()) return ""
        val fmt = SimpleDateFormat("M월 d일 a h시 m분", Locale.KOREA)
        return buildString {
            append("[최근에 기억해 둔 순간들 — 사용자가 물어보거나 이어지는 얘기가 나오면 자연스럽게 꺼내]\n")
            recent.forEach { m ->
                append("- ").append(fmt.format(Date(m.at)))
                if (!m.place.isNullOrBlank()) append(" (").append(m.place).append(")")
                append(": ").append(m.note).append('\n')
            }
        }.trimEnd()
    }

    /** 판단 결과: 저장한 순간(없으면 null)과, 다시 들으면 같이 웃을 한마디였는지(범블비 모드). */
    data class Outcome(val moment: Moment?, val funny: Boolean)

    /**
     * 방금 사용자가 한 말(+ 지금 보이는 장면)을 보고 기억할 순간인지 판단해서 저장한다.
     * force=true("기억해"라고 직접 말함)면 판단과 상관없이 저장하고, 판단은 설명을 다듬는 데만 쓴다.
     * 저장했으면 그 순간을, 아니면 null을 돌려준다.
     */
    suspend fun judgeAndSave(
        context: Context,
        apiKey: String,
        model: String,
        userText: String,
        recentContext: String,
        frame: VisionFrameStore.Frame?,
        force: Boolean
    ): Outcome {
        init(context)
        if (apiKey.isBlank()) {
            return Outcome(if (force) save(context, userText.trim(), frame, auto = false) else null, false)
        }
        val compact = userText.replace(" ", "")
        val now = System.currentTimeMillis()
        if (!force) {
            if (compact.length < 4) return Outcome(null, false)
            if (now - lastJudgeAt < MIN_JUDGE_INTERVAL_MS) return Outcome(null, false)
        }
        lastJudgeAt = now

        val instruction = """
너는 친구 AI "자비스"의 '순간 기억' 담당이야.
사용자가 방금 한 말과(있으면) 지금 사용자 눈앞의 장면을 보고, 나중에 친한 친구로서 꺼내 주면 좋을 순간인지 판단해.

기억할 만한 순간:
- 위치·보관 정보: 주차한 곳, 물건 둔 곳, 들른 가게나 장소
- 사람: 누구를 만났거나, 누군가와 특별한 일이 있었을 때
- 일정·약속·할 일·마감
- 처음 해 본 일, 여행, 맛집, 선물, 기념일
- 아주 기쁘거나 감동받거나 뿌듯했던 순간
- 사용자가 보여 주는 물건이나 장면("이거 봐", "이거 뭐야" 중 나중에 다시 찾을 만한 것)
- 나중에 다시 찾아볼 정보: 제품 이름, 가게 이름, 책이나 영화 제목

기억하지 않을 것: 인사, 잡담, 단순한 질문, 혼잣말 투정, 음성 인식이 잘못된 것 같은 이상한 문장, 비밀번호·계좌번호 같은 민감 정보, 건강 진단.

그리고 따로 하나 더: 사용자의 이 말이 나중에 사용자 목소리 그대로 다시 들으면 둘이 같이 웃을 만한 재밌고 귀여운 한마디인지(funny)도 판단해.
사용자가 민망해할 실수, 짜증, 약한 모습, 진지한 고민은 funny가 아니야. 웃자고 한 말, 기발한 표현, 신나서 한 말만.

JSON으로만 답해: {"remember": true 또는 false, "importance": 1~5, "note": "나중에 읽었을 때 바로 이해되는 한 줄. 무엇을·어디서·누구와를 담아서. 장면이 있으면 보이는 것도 짧게", "funny": true 또는 false}
        """.trimIndent()
        val userTurn = buildString {
            if (recentContext.isNotBlank()) {
                append("[바로 앞 대화]\n").append(recentContext).append("\n\n")
            }
            append("[방금 사용자가 한 말]\n").append(userText.trim())
            if (frame != null) append("\n\n[지금 사용자 눈앞의 장면 사진이 같이 왔어]")
            if (force) append("\n\n(사용자가 직접 기억해 달라고 했어. remember는 true로 하고 note를 잘 써 줘.)")
        }
        val result = GeminiClient.ask(
            apiKey = apiKey,
            model = model,
            systemInstruction = instruction,
            userText = userTurn,
            history = emptyList(),
            imageJpeg = frame?.jpeg,
            temperature = 0.2,
            maxOutputTokens = 250
        )
        val text = result.getOrNull()
        val parsed = text?.let { parseJudge(it) }
        val funny = parsed?.funny == true
        val remember = force || (parsed != null && parsed.remember && parsed.importance >= 3)
        if (!remember) return Outcome(null, funny)
        val note = parsed?.note?.takeIf { it.isNotBlank() } ?: userText.trim()
        return Outcome(save(context, note, frame, auto = !force), funny)
    }

    private data class Judge(val remember: Boolean, val importance: Int, val note: String, val funny: Boolean)

    private fun parseJudge(raw: String): Judge? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val o = JSONObject(raw.substring(start, end + 1))
            Judge(
                o.optBoolean("remember", false),
                o.optInt("importance", 0),
                o.optString("note").trim(),
                o.optBoolean("funny", false)
            )
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun save(context: Context, note: String, frame: VisionFrameStore.Frame?, auto: Boolean): Moment? =
        withContext(Dispatchers.IO) {
            if (note.isBlank()) return@withContext null
            val id = "m" + System.currentTimeMillis()
            val photoPath = frame?.let {
                try {
                    val dir = File(context.filesDir, PHOTO_DIR).apply { mkdirs() }
                    val f = File(dir, "$id.jpg")
                    f.writeBytes(it.jpeg)
                    f.absolutePath
                } catch (_: Exception) {
                    null
                }
            }
            val place = currentPlace(context)
            val moment = Moment(id, System.currentTimeMillis(), note.take(200), photoPath, place, auto)
            synchronized(lock) {
                val all = listOf(moment) + moments
                val kept = all.take(MAX_MOMENTS)
                all.drop(MAX_MOMENTS).forEach { old ->
                    old.photoPath?.let { p ->
                        try {
                            File(p).delete()
                        } catch (_: Exception) {
                        }
                    }
                }
                moments = kept
                persistLocked()
            }
            moment
        }

    /** 위치 권한이 있으면 마지막으로 알려진 위치를 주소(동네 수준)로. 없으면 null. */
    @Suppress("DEPRECATION")
    private fun currentPlace(context: Context): String? {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
            var best: Location? = null
            for (provider in lm.getProviders(true)) {
                val loc = try {
                    lm.getLastKnownLocation(provider)
                } catch (_: SecurityException) {
                    null
                } ?: continue
                if (best == null || loc.time > best.time) best = loc
            }
            val loc = best ?: return null
            // 30분보다 오래된 위치는 '지금 여기'가 아닐 수 있어 쓰지 않는다.
            if (System.currentTimeMillis() - loc.time > 30 * 60_000L) return null
            val address = try {
                if (Geocoder.isPresent()) {
                    Geocoder(context, Locale.KOREA).getFromLocation(loc.latitude, loc.longitude, 1)
                        ?.firstOrNull()?.getAddressLine(0)
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
            address?.removePrefix("대한민국")?.trim()
                ?: String.format(Locale.US, "%.5f, %.5f", loc.latitude, loc.longitude)
        } catch (_: Exception) {
            null
        }
    }

    private fun persistLocked() {
        val ctx = appContext ?: return
        try {
            val arr = JSONArray()
            moments.forEach { m ->
                arr.put(
                    JSONObject()
                        .put("id", m.id)
                        .put("at", m.at)
                        .put("note", m.note)
                        .put("photo", m.photoPath ?: "")
                        .put("place", m.place ?: "")
                        .put("auto", m.auto)
                )
            }
            File(ctx.filesDir, FILE_NAME).writeText(JSONObject().put("moments", arr).toString())
        } catch (_: Exception) {
        }
    }
}
