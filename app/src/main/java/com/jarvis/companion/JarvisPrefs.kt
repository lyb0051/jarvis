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
    private const val PERSONA_PROMPT_VERSION = 5
    private const val KEY_CONFIG_URL = "remote_config_url"
    private const val KEY_COMMON_RULES = "common_rules"
    private const val KEY_FRIEND_PROMPT = "friend_prompt"
    private const val KEY_PRANK_PROMPT = "prank_prompt"
    private const val KEY_SENIOR_PROMPT = "senior_prompt"

    private const val KEY_REACTION_LEVEL = "ambient_reaction_level"
    private const val KEY_LAST_INTERACTION_AT = "last_interaction_at"

    private const val KEY_SPEECH_SPEED = "speech_speed"
    private const val KEY_MIC_SENSITIVITY = "mic_sensitivity"
    private const val KEY_WAKE_WORD_REQUIRED = "wake_word_required"
    private const val KEY_NATURAL_VOICE = "natural_voice"
    private const val KEY_VOICE_CLIPS = "voice_clips"
    private const val KEY_PAUSE_MEDIA = "pause_during_media"
    private const val KEY_GEMINI_STT = "gemini_stt"
    private const val KEY_STT_ENGINE = "stt_engine_v1"
    private const val KEY_FILLERS = "fillers"
    private const val KEY_CAMERA_MODE = "camera_mode"
    const val CAMERA_ALWAYS = "always"
    const val CAMERA_ON_DEMAND = "on_demand"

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
     * 0.6.1: 복제한 성격('성격 카피')을 새로 저장하거나 다른 복제 성격으로 바꿨을 때,
     * 예전 성격의 말투가 Gemini history에 묻어 나오지 않도록 기준 시각을 지금으로 옮긴다.
     */
    fun markPersonalityChangedNow(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_PERSONALITY_CHANGED_AT, System.currentTimeMillis())
            .apply()
    }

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
            // 0.3.8: 저장돼 있던 옛 성격 프롬프트를 지운다. 그래야 새 내장 프롬프트(부산 사투리 포함)가 바로 적용된다.
            .remove(KEY_COMMON_RULES)
            .remove(KEY_FRIEND_PROMPT)
            .remove(KEY_PRANK_PROMPT)
            .remove(KEY_SENIOR_PROMPT)
            .apply()
    }

    fun getConfigUrl(context: Context): String =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CONFIG_URL, "")
            .orEmpty()
            .trim()

    /** 저장소에 있는 기본 두뇌 파일 주소. 이 파일만 고치면 앱 재설치 없이 성격이 바뀐다. */
    const val DEFAULT_CONFIG_URL =
        "https://raw.githubusercontent.com/lyb0051/jarvis/main/remote-brain-config.sample.json"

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

    /** 주변(소리·화면)에 얼마나 민감하게 반응할지. 0.4.0부터 기본은 '적당히'. */
    fun getReaction(context: Context): AmbientReaction {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_REACTION_LEVEL, null)
        // 0.4.0: 한 번도 고른 적이 없으면 '적당히' — 상황(사건)이 생겼을 때만 가끔 먼저 말을 건다.
        return AmbientReaction.entries.find { it.name == raw } ?: AmbientReaction.NORMAL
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

    /** 0.4.2: Gemini 자연 음성으로 말할지. 기본 켜짐. 끄면 폰 기본 목소리. */
    fun isNaturalVoice(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_NATURAL_VOICE, true)

    fun setNaturalVoice(context: Context, on: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_NATURAL_VOICE, on)
            .apply()
    }

    private const val KEY_EDGE_VOICE = "edge_voice"

    /** 0.6.3: 자연 목소리(엣지 무료) 목소리 선택 — 성격과 완전히 별개. 기본 SunHi. */
    fun getEdgeVoice(context: Context): EdgeVoice =
        EdgeVoice.fromId(
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_EDGE_VOICE, null)
        )

    fun setEdgeVoice(context: Context, voice: EdgeVoice) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_EDGE_VOICE, voice.id)
            .apply()
    }

    /** 0.4.5 범블비 모드: 영빈의 재밌는 한마디를 목소리 그대로 저장했다가 다시 틀어 주기. 기본 켜짐. */
    fun isVoiceClips(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_VOICE_CLIPS, true)

    fun setVoiceClips(context: Context, on: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_VOICE_CLIPS, on)
            .apply()
    }

    /** 0.4.6: 영상·음악 재생 중엔 자비스가 아예 쉬기(호출어도 안 들음). 기본 켜짐. */
    fun isPauseDuringMedia(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PAUSE_MEDIA, true)

    fun setPauseDuringMedia(context: Context, on: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PAUSE_MEDIA, on)
            .apply()
    }

    /** 0.4.9: 말 끝나자마자 짧은 맞장구("응", "음~"). 기본 켜짐. */
    fun isFillers(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getBoolean(KEY_FILLERS, true)

    fun setFillers(context: Context, on: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_FILLERS, on).apply()
    }

    /** 0.4.8: 호출어 뒤 말을 Gemini가 받아쓰기(소음에 강함). 기본 켜짐. */
    fun isGeminiStt(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getBoolean(KEY_GEMINI_STT, true)

    fun setGeminiStt(context: Context, on: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_GEMINI_STT, on).apply()
    }

    // ---------- 0.5.1 음성 인식 엔진 ----------

    /** 자동(기본): 무료 Gemini Transcribe Live 1(실시간) → 안 되면 오프라인 Vosk 폴백. */
    const val STT_ENGINE_AUTO = "auto"

    /** 오프라인 Vosk만(예전 0.5.0 방식). */
    const val STT_ENGINE_VOSK = "vosk"

    fun getSttEngine(context: Context): String {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_STT_ENGINE, null)
        return if (raw == STT_ENGINE_VOSK) STT_ENGINE_VOSK else STT_ENGINE_AUTO
    }

    fun setSttEngine(context: Context, engine: String) {
        val value = if (engine == STT_ENGINE_VOSK) STT_ENGINE_VOSK else STT_ENGINE_AUTO
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STT_ENGINE, value)
            .apply()
    }

    /** 0.4.8: 카메라 보는 방식. 기본은 '필요할 때만'(부를 때·일이 생길 때 한 장, 그 뒤 3분만 계속). */
    fun getCameraMode(context: Context): String =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).getString(KEY_CAMERA_MODE, CAMERA_ON_DEMAND)
            ?: CAMERA_ON_DEMAND

    fun setCameraMode(context: Context, mode: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().putString(KEY_CAMERA_MODE, mode).apply()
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

    // ---------- 0.5.2 절전 대기 · 안경 ----------

    private const val KEY_POWER_SAVE_STANDBY = "power_save_standby"
    private const val KEY_USER_NAME = "user_name"

    /**
     * 0.5.2 절전 대기(피크라와 같은 구조): 대기 중에는 폰 마이크·호출어 듣기·PARTIAL_WAKE_LOCK을 내리고
     * 안경 BLE 연결만 유지한다. 안경의 '헤이사이언'·뒤쪽 버튼(0x59 스트림)으로 깨운다. 기본 켜짐.
     */
    fun isPowerSaveStandby(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_POWER_SAVE_STANDBY, true)

    fun setPowerSaveStandby(context: Context, on: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_POWER_SAVE_STANDBY, on)
            .apply()
    }

    /** 절전 대기에서 깨어날 때 인사에 쓰는 이름. 없으면 빈 문자열(이름 없이 인사). */
    fun getUserName(context: Context): String =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_USER_NAME, "영빈")
            .orEmpty()
            .trim()

    fun setUserName(context: Context, name: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_USER_NAME, name.trim())
            .apply()
    }
}
