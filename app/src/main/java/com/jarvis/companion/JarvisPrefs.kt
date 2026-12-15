package com.jarvis.companion

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object JarvisPrefs {
    private const val PREF_NAME = "jarvis_prefs"
    private const val KEY_API_KEY = "gemini_api_key"
    private const val KEY_MODEL = "gemini_model"
    private const val KEY_PERSONALITY = "personality"
    private const val KEY_CONFIG_URL = "remote_config_url"
    private const val KEY_COMMON_RULES = "common_rules"
    private const val KEY_FRIEND_PROMPT = "friend_prompt"
    private const val KEY_PRANK_PROMPT = "prank_prompt"
    private const val KEY_SENIOR_PROMPT = "senior_prompt"

    private const val KEY_PROACTIVE_ENABLED = "proactive_enabled"
    private const val KEY_PROACTIVE_MINUTES = "proactive_idle_minutes"
    private const val KEY_PROACTIVE_DAY = "proactive_day"
    private const val KEY_PROACTIVE_COUNT = "proactive_count"
    private const val KEY_LAST_PROACTIVE_AT = "last_proactive_at"
    private const val KEY_LAST_INTERACTION_AT = "last_interaction_at"

    /** 먼저 말 걸기: 하루에 먼저 말 거는 횟수 상한(보수적 기본값). */
    const val PROACTIVE_DAILY_LIMIT = 3
    const val DEFAULT_PROACTIVE_MINUTES = 20
    val PROACTIVE_MINUTE_CHOICES = listOf(5, 20, 60)

    fun getApiKey(context: Context): String =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_API_KEY, "")
            .orEmpty()
            .trim()

    fun setApiKey(context: Context, key: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_API_KEY, key.trim())
            .apply()
    }

    fun getModel(context: Context): String =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MODEL, "gemini-2.5-flash-lite")
            .orEmpty()
            .trim()
            .ifEmpty { "gemini-2.5-flash-lite" }

    fun setModel(context: Context, model: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODEL, model.trim().ifEmpty { "gemini-2.5-flash-lite" })
            .apply()
    }

    fun getPersonality(context: Context): JarvisPersonality {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PERSONALITY, JarvisPersonality.FRIEND.name)
        return JarvisPersonality.entries.find { it.name == raw } ?: JarvisPersonality.FRIEND
    }

    fun setPersonality(context: Context, mode: JarvisPersonality) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PERSONALITY, mode.name)
            .apply()
    }

    fun getConfigUrl(context: Context): String =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CONFIG_URL, "")
            .orEmpty()
            .trim()

    fun saveRemoteConfig(context: Context, url: String, cfg: RemoteBrainConfig) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONFIG_URL, url.trim())
            .putString(KEY_COMMON_RULES, cfg.commonRules)
            .putString(KEY_FRIEND_PROMPT, cfg.friendPrompt)
            .putString(KEY_PRANK_PROMPT, cfg.prankPrompt)
            .putString(KEY_SENIOR_PROMPT, cfg.seniorPrompt)
            .apply()
    }

    fun getRemoteConfig(context: Context): RemoteBrainConfig {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return RemoteBrainConfig(
            commonRules = sp.getString(KEY_COMMON_RULES, RemoteBrainConfig.DEFAULT_COMMON_RULES)
                .orEmpty().ifBlank { RemoteBrainConfig.DEFAULT_COMMON_RULES },
            friendPrompt = sp.getString(KEY_FRIEND_PROMPT, RemoteBrainConfig.DEFAULT_FRIEND_PROMPT)
                .orEmpty().ifBlank { RemoteBrainConfig.DEFAULT_FRIEND_PROMPT },
            prankPrompt = sp.getString(KEY_PRANK_PROMPT, RemoteBrainConfig.DEFAULT_PRANK_PROMPT)
                .orEmpty().ifBlank { RemoteBrainConfig.DEFAULT_PRANK_PROMPT },
            seniorPrompt = sp.getString(KEY_SENIOR_PROMPT, RemoteBrainConfig.DEFAULT_SENIOR_PROMPT)
                .orEmpty().ifBlank { RemoteBrainConfig.DEFAULT_SENIOR_PROMPT }
        )
    }

    // ---------- 먼저 말 걸기 ----------

    fun isProactiveEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PROACTIVE_ENABLED, true)

    /** 조용한 시간이 몇 분 이어지면 먼저 말을 걸지. 0 이면 꺼짐. */
    fun getProactiveIdleMinutes(context: Context): Int {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (!sp.getBoolean(KEY_PROACTIVE_ENABLED, true)) return 0
        val saved = sp.getInt(KEY_PROACTIVE_MINUTES, DEFAULT_PROACTIVE_MINUTES)
        return if (saved in PROACTIVE_MINUTE_CHOICES) saved else DEFAULT_PROACTIVE_MINUTES
    }

    fun setProactiveIdleMinutes(context: Context, minutes: Int) {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
        if (minutes <= 0) {
            sp.putBoolean(KEY_PROACTIVE_ENABLED, false)
        } else {
            sp.putBoolean(KEY_PROACTIVE_ENABLED, true)
            sp.putInt(KEY_PROACTIVE_MINUTES, if (minutes in PROACTIVE_MINUTE_CHOICES) minutes else DEFAULT_PROACTIVE_MINUTES)
        }
        sp.apply()
    }

    fun getLastInteractionAt(context: Context): Long =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_INTERACTION_AT, 0L)

    fun setLastInteractionAt(context: Context, at: Long) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_INTERACTION_AT, at)
            .apply()
    }

    fun getLastProactiveAt(context: Context): Long =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_PROACTIVE_AT, 0L)

    /** 오늘 먼저 말 건 횟수. 날짜가 바뀌면 0으로 본다. */
    fun getProactiveCountToday(context: Context): Int {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val today = todayKey()
        return if (sp.getString(KEY_PROACTIVE_DAY, "") == today) {
            sp.getInt(KEY_PROACTIVE_COUNT, 0)
        } else {
            0
        }
    }

    /** 먼저 말 걸기 1회 기록(오늘 횟수 + 마지막 시각). */
    fun markProactiveSpoken(context: Context) {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val today = todayKey()
        val count = if (sp.getString(KEY_PROACTIVE_DAY, "") == today) {
            sp.getInt(KEY_PROACTIVE_COUNT, 0)
        } else {
            0
        }
        sp.edit()
            .putString(KEY_PROACTIVE_DAY, today)
            .putInt(KEY_PROACTIVE_COUNT, count + 1)
            .putLong(KEY_LAST_PROACTIVE_AT, System.currentTimeMillis())
            .apply()
    }

    private fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.KOREA).format(Date())
}
