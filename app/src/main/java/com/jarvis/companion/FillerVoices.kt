package com.jarvis.companion

import android.content.Context
import java.io.File

/**
 * 0.4.9 맞장구 목소리 모음.
 *
 * 사람은 상대 말이 끝나고 0.2초 안에 "응", "음~", "아이고" 같은 반응부터 한다.
 * AI는 받아쓰고 생각하느라 2~3초가 비는데, 그 침묵이 '기계 같다'는 느낌의 큰 원인이다.
 * 그래서 성격별 맞장구를 Gemini 목소리로 미리 한 번만 만들어 저장해 두고, 말이 끝나는 즉시 튼다.
 *
 * 종류: ack(그냥 받기) · think(질문이라 생각 중) · sympathy(힘든 얘기) · excited(좋은 소식)
 * 종류마다 두 가지씩 두고 번갈아 써서 같은 말이 반복되지 않게 한다.
 */
object FillerVoices {

    private val TEXTS: Map<JarvisPersonality, Map<String, List<String>>> = mapOf(
        JarvisPersonality.FRIEND to mapOf(
            "ack" to listOf("응응", "아 그래?"),
            "think" to listOf("음~", "어디 보자"),
            "sympathy" to listOf("아이고…", "에구"),
            "excited" to listOf("오 진짜?", "헐 대박")
        ),
        JarvisPersonality.PRANK to mapOf(
            "ack" to listOf("어어", "그래가?"),
            "think" to listOf("음~ 잠만", "어디 보자"),
            "sympathy" to listOf("아이고야…", "에헤이…"),
            "excited" to listOf("오 진짜가?", "와 대박이네")
        ),
        JarvisPersonality.SENIOR to mapOf(
            "ack" to listOf("응", "그래"),
            "think" to listOf("음.", "가만 보자"),
            "sympathy" to listOf("그랬구나…", "고생했네"),
            "excited" to listOf("오, 잘됐다", "오 그래?")
        )
    )

    private var lastText: String? = null

    /** 이번에 쓸 맞장구 글자. 바로 전과 같은 말은 피한다. */
    fun text(mode: JarvisPersonality, kind: String): String {
        // 0.6.1: 복제 성격('성격 카피')은 다정한 친구의 맞장구를 쓴다(목소리는 복제 성격의 목소리로 합성된다).
        val map = TEXTS[mode] ?: TEXTS[JarvisPersonality.FRIEND]
        val options = map?.get(kind) ?: listOf("응")
        val pick = options.filter { it != lastText }.randomOrNull() ?: options.first()
        lastText = pick
        return pick
    }

    /** 복제 성격은 복제 성격마다(활성 id) 맞장구를 따로 저장한다. */
    private fun variantKey(mode: JarvisPersonality): String =
        if (mode == JarvisPersonality.CLONED) "CLONED_${PersonaCopyStore.activeCacheKey()}" else mode.name

    private fun file(context: Context, mode: JarvisPersonality, text: String): File {
        val safe = text.hashCode().toUInt().toString(16)
        // 0.6.3: 엣지 목소리로 바꾸면서 예전(Gemini TTS) 캐시와 목소리별로 파일을 나눈다.
        val voiceKey = JarvisPrefs.getEdgeVoice(context).label
        return File(File(context.filesDir, "fillers").apply { mkdirs() }, "${variantKey(mode)}_e1_${voiceKey}_$safe.pcm")
    }

    /** [text]로 고른 맞장구의 저장된 목소리(없으면 null → 그 자리에서 합성). */
    fun cached(context: Context, mode: JarvisPersonality, @Suppress("UNUSED_PARAMETER") kind: String): ByteArray? {
        val t = lastText ?: return null
        val f = file(context, mode, t)
        return try {
            if (f.exists() && f.length() > 0) f.readBytes() else null
        } catch (_: Exception) {
            null
        }
    }

    /** 0.6.2: 처음 합성한 맞장구 PCM을 저장한다(다음부터는 요청 없이 캐시로 재생). */
    fun save(context: Context, mode: JarvisPersonality, text: String, pcm: ByteArray) {
        if (pcm.isEmpty()) return
        try {
            file(context, mode, text).writeBytes(pcm)
        } catch (_: Exception) {
        }
    }

    /** 이 성격의 맞장구 중 아직 없는 것만 만들어 저장한다(백그라운드에서). 0.6.2부터는 시작 시 자동으로 부르지 않는다 — TTS 무료 한도 보호. */
    fun prefetch(context: Context, mode: JarvisPersonality, synth: (String) -> ByteArray?) {
        val map = TEXTS[mode] ?: TEXTS[JarvisPersonality.FRIEND]
        val all = map?.values?.flatten().orEmpty()
        for (t in all) {
            val f = file(context, mode, t)
            if (f.exists() && f.length() > 0) continue
            val pcm = synth(t) ?: return // 한도 초과 등이면 다음 기회에
            try {
                f.writeBytes(pcm)
            } catch (_: Exception) {
            }
        }
    }
}
