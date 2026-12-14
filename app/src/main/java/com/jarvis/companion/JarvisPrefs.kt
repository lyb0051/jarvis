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
}
