package com.jarvis.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * 자비스의 기억 저장소.
 *
 * 대화/기억 항목을 `filesDir/jarvis_memory.json` 에 저장해서 앱을 껐다 켜도 남게 한다.
 * 별도 의존성(Room/DataStore) 없이 JSON 파일 하나만 쓰므로 빌드가 깨질 위험이 적다.
 * 최근 [MAX_ENTRIES] 개만 남기고 오래된 것은 버린다.
 */
object MemoryStore {

    /** 0.4.0: 대화와 시스템 기록을 합쳐 최대 1200개. 대화는 최대 1000개, 시스템 기록은 최대 150개만 남긴다. */
    const val MAX_ENTRIES = 1200
    const val MAX_CONVERSATION_ENTRIES = 1000
    const val MAX_SYSTEM_ENTRIES = 150

    private const val FILE_NAME = "jarvis_memory.json"
    private const val VERSION = 1

    private val lock = Any()
    private val writer = Executors.newSingleThreadExecutor()

    private var appContext: Context? = null
    @Volatile
    private var loaded = false
    private var entries: List<DiaryEntry> = emptyList()

    /** 앱/서비스가 뜰 때 한 번 호출. 이미 불러왔으면 아무 것도 하지 않는다. */
    fun init(context: Context) {
        appContext = context.applicationContext
        if (loaded) return
        load()
    }

    /** 파일에서 기억을 읽어 최신순으로 돌려준다. 파일이 없거나 깨졌으면 빈 목록. */
    fun load(): List<DiaryEntry> {
        synchronized(lock) {
            val ctx = appContext ?: return emptyList()
            val file = File(ctx.filesDir, FILE_NAME)
            val restored = mutableListOf<DiaryEntry>()
            if (file.exists()) {
                try {
                    val root = JSONObject(file.readText())
                    val arr = root.optJSONArray("entries") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val note = obj.optString("note", "").trim()
                        if (note.isEmpty()) continue
                        restored.add(
                            DiaryEntry(
                                time = obj.optString("time", ""),
                                note = note,
                                role = obj.optString("role", DiaryEntry.ROLE_SYSTEM),
                                epochMs = obj.optLong("epochMs", 0L)
                            )
                        )
                    }
                } catch (_: Exception) {
                    // 파일이 깨졌으면 빈 기억으로 시작한다.
                }
            }
            entries = restored.sortedByDescending { it.epochMs }.take(MAX_ENTRIES)
            loaded = true
            return entries
        }
    }

    fun isLoaded(): Boolean = loaded

    fun snapshot(): List<DiaryEntry> = synchronized(lock) { entries }

    /** 현재 기억을 파일에 저장한다(비동기, 임시 파일에 쓴 뒤 교체). */
    fun save(list: List<DiaryEntry>) {
        val ctx = appContext ?: return
        val snapshotList = synchronized(lock) {
            entries = list.take(MAX_ENTRIES)
            entries
        }
        writer.execute {
            try {
                val arr = JSONArray()
                snapshotList.forEach { entry ->
                    arr.put(
                        JSONObject()
                            .put("time", entry.time)
                            .put("note", entry.note)
                            .put("role", entry.role)
                            .put("epochMs", entry.epochMs)
                    )
                }
                val root = JSONObject()
                    .put("version", VERSION)
                    .put("entries", arr)

                val dir = ctx.filesDir
                val file = File(dir, FILE_NAME)
                val tmp = File(dir, "$FILE_NAME.tmp")
                tmp.writeText(root.toString())
                if (!tmp.renameTo(file)) {
                    file.delete()
                    if (!tmp.renameTo(file)) {
                        file.writeText(root.toString())
                        tmp.delete()
                    }
                }
            } catch (_: Exception) {
                // 저장 실패는 조용히 넘긴다. 다음 append 때 다시 시도된다.
            }
        }
    }

    /**
     * Gemini 프롬프트에 넣을 지난 대화만 (사용자·자비스 발화) 시간순으로 최근 것부터 limit개.
     * [sinceMs]를 주면 그 시각 이후에 오간 말만 고른다(성격을 바꿨을 때 예전 말투를 끊는 용도).
     */
    fun recentConversation(limit: Int, sinceMs: Long = 0L): List<DiaryEntry> =
        snapshot()
            .filter {
                (it.role == DiaryEntry.ROLE_USER || it.role == DiaryEntry.ROLE_JARVIS) &&
                    it.epochMs >= sinceMs
            }
            .sortedBy { it.epochMs }
            .takeLast(limit.coerceAtLeast(1))
}
