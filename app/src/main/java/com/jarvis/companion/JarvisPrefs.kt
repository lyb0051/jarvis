package com.jarvis.companion

import android.content.Context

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

    private const val KEY_REACTION_LEVEL = "ambient_reaction_level"
    private const val KEY_LAST_INTERACTION_AT = "last_interaction_at"

    /** 자비스가 쓰는 기본 Gemini 모델. (gemini-2.5-flash-lite는 신규 사용자에게 닫혀 404가 난다) */
    const val DEFAULT_MODEL = "gemini-3.5-flash-lite"

    /** 0.3.1 이하에서 기본으로 저장되던 모델명. 저장돼 있으면 새 이름으로 자동 이관한다. */
    private const val LEGACY_MODEL = "gemini-2.5-flash-lite"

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

    /**
     * 저장된 모델명을 돌려준다.
     * 0.3.1에서 덮어쓰기 업데이트한 폰에는 "gemini-2.5-flash-lite"가 저장돼 있어
     * 그대로 쓰면 HTTP 404가 나므로, 그 값이면 [DEFAULT_MODEL]로 바꿔 저장하고 돌려준다.
     */
    fun getModel(context: Context): String {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val stored = sp.getString(KEY_MODEL, "").orEmpty().trim()
        if (stored.isEmpty()) return DEFAULT_MODEL
        if (stored == LEGACY_MODEL) {
            sp.edit().putString(KEY_MODEL, DEFAULT_MODEL).apply()
            return DEFAULT_MODEL
        }
        return stored
    }

    fun setModel(context: Context, model: String) {
        val value = model.trim()
        val normalized = if (value.isEmpty() || value == LEGACY_MODEL) DEFAULT_MODEL else value
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODEL, normalized)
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
        // 원격 JSON을 한 번도 불러온 적이 없으면(config_url이 비어 있으면),
        // SharedPreferences에 남아 있을 수 있는 옛 기본 프롬프트를 무시하고 코드의 최신 기본 프롬프트를 쓴다.
        // 그래야 앱을 업데이트했을 때 바뀐 말투가 바로 적용된다.
        if (getConfigUrl(context).isBlank()) {
            return RemoteBrainConfig()
        }
        fun stored(key: String, fallback: String): String =
            sp.getString(key, null)?.takeIf { it.isNotBlank() } ?: fallback
        return RemoteBrainConfig(
            commonRules = stored(KEY_COMMON_RULES, RemoteBrainConfig.DEFAULT_COMMON_RULES),
            friendPrompt = stored(KEY_FRIEND_PROMPT, RemoteBrainConfig.DEFAULT_FRIEND_PROMPT),
            prankPrompt = stored(KEY_PRANK_PROMPT, RemoteBrainConfig.DEFAULT_PRANK_PROMPT),
            seniorPrompt = stored(KEY_SENIOR_PROMPT, RemoteBrainConfig.DEFAULT_SENIOR_PROMPT)
        )
    }

    // ---------- 주변 반응 ----------

    /** 주변(소리·화면)에 얼마나 민감하게 반응할지. 기본은 '적당히'. */
    fun getReaction(context: Context): AmbientReaction {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_REACTION_LEVEL, null)
        return AmbientReaction.entries.find { it.name == raw } ?: AmbientReaction.NORMAL
    }

    fun setReaction(context: Context, level: AmbientReaction) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_REACTION_LEVEL, level.name)
            .apply()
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
}
