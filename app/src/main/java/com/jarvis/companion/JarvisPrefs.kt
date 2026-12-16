package com.jarvis.companion

import android.content.Context

object JarvisPrefs {
    private const val PREF_NAME = "jarvis_prefs"
    private const val KEY_API_KEY = "gemini_api_key"
    private const val KEY_MODEL = "gemini_model"
    private const val KEY_PERSONALITY = "personality"
    private const val KEY_PERSONALITY_CHANGED_AT = "personality_changed_at"

    /** 내장 성격 프롬프트 세트의 버전. 프롬프트 기본값을 크게 고칠 때마다 1씩 올린다. */
    private const val KEY_PERSONA_PROMPT_VERSION = "persona_prompt_version"
    private const val PERSONA_PROMPT_VERSION = 2
    private const val KEY_CONFIG_URL = "remote_config_url"
    private const val KEY_COMMON_RULES = "common_rules"
    private const val KEY_FRIEND_PROMPT = "friend_prompt"
    private const val KEY_PRANK_PROMPT = "prank_prompt"
    private const val KEY_SENIOR_PROMPT = "senior_prompt"

    private const val KEY_REACTION_LEVEL = "ambient_reaction_level"
    private const val KEY_LAST_INTERACTION_AT = "last_interaction_at"

    private const val KEY_SPEECH_SPEED = "speech_speed"
    private const val KEY_END_SILENCE = "end_silence"
    private const val KEY_MIC_SENSITIVITY = "mic_sensitivity"
    private const val KEY_WAKE_WORD_REQUIRED = "wake_word_required"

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

    /**
     * 성격을 저장한다. 실제로 다른 성격으로 바뀐 순간이면 그 시각도 함께 남긴다.
     * Gemini에 보내는 지난 대화(history)를 이 시각 이후로 끊어, 예전 성격의 말투가
     * 새로 고른 성격의 대답에 묻어 나오지 않게 한다. (기억/일기 목록은 그대로 남는다.)
     */
    fun setPersonality(context: Context, mode: JarvisPersonality) {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val prev = sp.getString(KEY_PERSONALITY, JarvisPersonality.FRIEND.name)
        val editor = sp.edit().putString(KEY_PERSONALITY, mode.name)
        if (prev != mode.name) {
            editor.putLong(KEY_PERSONALITY_CHANGED_AT, System.currentTimeMillis())
        }
        editor.apply()
    }

    /** 성격이 마지막으로 바뀐 시각(epoch ms). 0이면 아직 바뀐 적이 없다. */
    fun getPersonalityChangedAt(context: Context): Long =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_PERSONALITY_CHANGED_AT, 0L)

    /**
     * 0.3.4부터: 내장 성격 프롬프트(특히 장난꾸러기 말투)를 크게 고쳤다.
     * 업데이트 직후 한 번만 성격 전환 시각을 지금으로 옮겨, 예전 말투로 오간 대화가
     * Gemini history에 섞여 새 말투까지 잡아먹지 않게 한다. (일기/기억 목록은 그대로 남는다.)
     * 여러 번 불러도 처음 한 번만 동작한다.
     */
    fun applyPersonaPromptUpgradeIfNeeded(context: Context) {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (sp.getInt(KEY_PERSONA_PROMPT_VERSION, 1) >= PERSONA_PROMPT_VERSION) return
        sp.edit()
            .putInt(KEY_PERSONA_PROMPT_VERSION, PERSONA_PROMPT_VERSION)
            .putLong(KEY_PERSONALITY_CHANGED_AT, System.currentTimeMillis())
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

    /** 주변(소리·화면)에 얼마나 민감하게 반응할지. **0.3.5부터 기본은 '끄기'** — 부를 때만 대답한다. */
    fun getReaction(context: Context): AmbientReaction {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_REACTION_LEVEL, null)
        return AmbientReaction.entries.find { it.name == raw } ?: AmbientReaction.OFF
    }

    fun setReaction(context: Context, level: AmbientReaction) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_REACTION_LEVEL, level.name)
            .apply()
    }

    /** 말 속도. 기본은 '빠르게'(1.28배). */
    fun getSpeechSpeed(context: Context): SpeechSpeed {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SPEECH_SPEED, null)
        return SpeechSpeed.entries.find { it.name == raw } ?: SpeechSpeed.FAST
    }

    fun setSpeechSpeed(context: Context, speed: SpeechSpeed) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SPEECH_SPEED, speed.name)
            .apply()
    }

    /** 말 끝 대기(무음 시간). 기본은 '보통'(800ms). */
    fun getEndSilence(context: Context): EndSilence {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_END_SILENCE, null)
        return EndSilence.entries.find { it.name == raw } ?: EndSilence.NORMAL
    }

    fun setEndSilence(context: Context, level: EndSilence) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_END_SILENCE, level.name)
            .apply()
    }

    /** 마이크 민감도. 기본은 '보통'. */
    fun getSensitivity(context: Context): MicSensitivity {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MIC_SENSITIVITY, null)
        return MicSensitivity.entries.find { it.name == raw } ?: MicSensitivity.NORMAL
    }

    fun setSensitivity(context: Context, level: MicSensitivity) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MIC_SENSITIVITY, level.name)
            .apply()
    }

    /** 호출어가 없으면 아무 것도 하지 않는 게 기본. '호출어 없이 대답'을 직접 켜야 바뀐다. */
    fun isWakeWordRequired(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_WAKE_WORD_REQUIRED, true)

    fun setWakeWordRequired(context: Context, required: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_WAKE_WORD_REQUIRED, required)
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
