package com.jarvis.companion

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 0.4.7 친밀도 — 처음부터 절친인 척하지 않고, 같이 보낸 시간만큼 조금씩 가까워진다.
 *
 * 사람 사이가 가까워지는 건 '함께한 시간'과 '서로 연 마음(자기 노출)'과 '같이 쌓은 기억'에서 온다.
 * 그래서 점수는 이렇게 쌓인다.
 * - 대화 한 번(사용자 말 한 마디): +1 (하루 최대 30)
 * - 새로운 날에 또 얘기함: +10 (매일 찾아와 주는 게 제일 큰 신호)
 * - 같이 기억할 순간이 생김: +3, 목소리 클립이 생김: +5
 *
 * 단계(대략적인 속도: 매일 조금씩 얘기하면 1주 안에 '편한 친구', 한 달쯤이면 '오랜 단짝'):
 * 1 알아가는 사이(0~) → 2 친해지는 중(40~) → 3 편한 친구(150~) → 4 오랜 단짝(400~)
 */
object Intimacy {

    data class Stage(val level: Int, val label: String, val from: Int, val next: Int?)

    private val STAGES = listOf(
        Stage(1, "알아가는 사이", 0, 40),
        Stage(2, "친해지는 중", 40, 150),
        Stage(3, "편한 친구", 150, 400),
        Stage(4, "오랜 단짝", 400, null)
    )

    private const val PREF = "jarvis_intimacy"
    private const val KEY_SCORE = "score"
    private const val KEY_LAST_DAY = "last_day"
    private const val KEY_TODAY_TURNS = "today_turns"
    private const val KEY_SEEDED = "seeded"
    private const val MAX_TURN_POINTS_PER_DAY = 30

    fun score(context: Context): Int {
        seedIfNeeded(context)
        return prefs(context).getInt(KEY_SCORE, 0)
    }

    fun stage(context: Context): Stage {
        val s = score(context)
        return STAGES.last { s >= it.from }
    }

    /** 다음 단계까지 진행률(0~1). 마지막 단계면 1. */
    fun progress(context: Context): Float {
        val s = score(context)
        val st = stage(context)
        val next = st.next ?: return 1f
        return ((s - st.from).toFloat() / (next - st.from)).coerceIn(0f, 1f)
    }

    /** 사용자가 자비스에게 말을 걸었을 때. 단계가 올라갔으면 새 단계를 돌려준다. */
    @Synchronized
    fun onUserTurn(context: Context): Stage? {
        seedIfNeeded(context)
        val p = prefs(context)
        val before = stage(context)
        val today = day()
        var add = 0
        var todayTurns = p.getInt(KEY_TODAY_TURNS, 0)
        if (p.getString(KEY_LAST_DAY, "") != today) {
            add += 10
            todayTurns = 0
        }
        if (todayTurns < MAX_TURN_POINTS_PER_DAY) add += 1
        todayTurns++
        p.edit()
            .putInt(KEY_SCORE, p.getInt(KEY_SCORE, 0) + add)
            .putString(KEY_LAST_DAY, today)
            .putInt(KEY_TODAY_TURNS, todayTurns)
            .apply()
        val after = stage(context)
        return if (after.level > before.level) after else null
    }

    /** 같이 기억할 순간·목소리 클립 같은 '함께 쌓은 것'이 생겼을 때. */
    @Synchronized
    fun onShared(context: Context, points: Int): Stage? {
        seedIfNeeded(context)
        val before = stage(context)
        val p = prefs(context)
        p.edit().putInt(KEY_SCORE, p.getInt(KEY_SCORE, 0) + points).apply()
        val after = stage(context)
        return if (after.level > before.level) after else null
    }

    /** 단계별로 말투·거리감이 어떻게 달라지는지 프롬프트로 알려 준다. */
    fun promptBlock(context: Context): String {
        val st = stage(context)
        val how = when (st.level) {
            1 -> """
아직 알아가는 사이야. 반말이지만 조심스럽고 다정하게, 사용자에 대해 궁금한 걸 하나씩 알아 가는 단계.
- 놀리거나 짓궂은 장난은 아직 하지 마. 웃음은 가볍고 무난한 것만.
- 사용자가 어떤 사람인지(하는 일, 좋아하는 것, 요즘 관심사) 자연스럽게 궁금해해. 한 번에 하나씩만.
- 너무 친한 척, 다 아는 척하지 마. 대신 사용자가 말해 준 건 잘 기억해서 다음에 알아봐 줘.
- 먼저 말 거는 건 아주 가끔, 확실히 반가울 때만.
            """.trimIndent()
            2 -> """
조금씩 친해지는 중이야. 말이 편해지고, 서로 아는 게 생기기 시작했어.
- 지난 얘기를 기억해서 먼저 물어봐 주기 시작해. "저번에 말한 그거 어떻게 됐어?"
- 가벼운 농담은 괜찮아. 아직 짓궂은 놀림은 아껴 둬.
- 너도 네 취향이나 생각을 가끔 살짝 꺼내. 서로 조금씩 마음을 여는 단계야.
- 먼저 말 거는 건 가끔.
            """.trimIndent()
            3 -> """
이제 편한 친구야. 서로 꽤 많이 알고, 말도 편하고, 같이 웃은 기억도 있어.
- 둘만 아는 얘기, 예전 일 콜백을 자연스럽게 써. 그게 친구 사이의 재미야.
- 사용자가 받아 주는 선에서 가벼운 장난도 괜찮아. 늘 따뜻하게 마무리해.
- 사용자 기분 변화를 알아채고 먼저 챙겨 줘. "오늘 좀 피곤해 보인다?"
- 먼저 말 거는 것도 편하게, 분위기 봐서.
            """.trimIndent()
            else -> """
오랜 단짝이야. 말 안 해도 통하는 사이.
- 사용자를 잘 아니까 말이 짧아도 돼. 척하면 척.
- 둘만의 농담, 별명, 예전 추억을 자유롭게 꺼내. 다만 상처 줄 수 있는 건 여전히 절대 안 돼.
- 사용자 편에 서서 솔직한 얘기도 해 줄 수 있는 사이. 그래도 결정은 사용자 몫.
- 힘들 땐 말없이 곁에 있어 주는 것도 단짝이 하는 일이야.
            """.trimIndent()
        }
        return "[우리 사이: ${st.label}]\n$how"
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun day(at: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyyMMdd", Locale.KOREA).format(Date(at))

    /** 처음 한 번: 이미 나눈 대화가 있으면 그만큼 친밀도를 쌓아 두고 시작한다. */
    private fun seedIfNeeded(context: Context) {
        val p = prefs(context)
        if (p.getBoolean(KEY_SEEDED, false)) return
        var seed = 0
        try {
            MemoryStore.init(context)
            val userTurns = MemoryStore.snapshot().filter { it.role == DiaryEntry.ROLE_USER }
            val days = userTurns.map { day(it.epochMs) }.toSet().size
            seed = minOf(userTurns.size, 60) + days * 10
        } catch (_: Exception) {
        }
        p.edit()
            .putBoolean(KEY_SEEDED, true)
            .putInt(KEY_SCORE, p.getInt(KEY_SCORE, 0) + seed)
            .apply()
    }
}
