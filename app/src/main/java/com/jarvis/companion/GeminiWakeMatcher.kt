package com.jarvis.companion

/**
 * 0.5.1: Gemini Transcribe Live 1이 받아 적은 문장에서 호출어를 찾아내는 순수 함수 모음.
 * (Android 의존성이 없어 로컬 JVM 테스트로 이 파일 그대로를 검증한다.)
 *
 * 호출어는 기존과 같이 **'자비스'('쟈비스')와 '피크라'('피클아'·'피클라') 둘 다**다.
 * 오호출(오탐) 방지가 인식률보다 최우선이라, Vosk처럼 문장 속 아무 곳이나 퍼지 매칭하지 않는다.
 *
 *  · 공백·양끝 구두점을 지운 **전체 문장**이 호출어 하나(또는 같은 호출어 두 번)와 정확히 같을 때만 '호출어만'이다.
 *    "자비", "피크", "크라", "피클", "자비스럽게", "피크닉 가자", "비켜라" 같은 부분 단어·일상어는 통과하지 않는다.
 *  · "자비스 오늘 날씨 어때"처럼 호출어로 **문장이 시작**하고 뒤에 말이 이어지면, 그 뒤를 명령으로 돌려준다.
 *    호출어 바로 뒤는 문장 끝·공백·구두점이어야 한다 — "자비스가 뭐야"의 조사 '가'처럼 붙은 글자는 거절한다.
 *  · 호출어 글자 사이 공백("피크 라", "피클 아")은 Gemini가 띄어 적어도 같은 말로 본다.
 */
object GeminiWakeMatcher {

    /** 호출어로 인정하는 표현. 긴 것부터 검사해야 "자비스야"가 "자비스" + "야"로 잘리지 않는다. */
    val WAKE_WORDS = listOf("자비스야", "쟈비스야", "자비스", "쟈비스", "피크라", "피클아", "피클라")

    /** 실시간(interim) 호출어는 같은 문구가 연속 이만큼 확인돼야 발동한다(피크라 e6d2e65 실기 기준). */
    const val INTERIM_CONFIRM_COUNT = 2
    const val INTERIM_CONFIRM_WINDOW_MS = 3_000L

    private val WHITESPACE = Regex("\\s+")
    private const val EDGE_PUNCT = ".,!?~…\"'“”‘’·-"

    /** 공백을 지우고 양끝 구두점을 정리한다. "피크 라." → "피크라" */
    fun normalize(text: String): String =
        text.replace(WHITESPACE, "").trim(*EDGE_PUNCT.toCharArray())

    /** 문장 전체가 호출어(또는 같은 호출어 두 번)인지. */
    fun isWakeOnly(compact: String): Boolean {
        if (compact.isEmpty()) return false
        for (w in WAKE_WORDS) {
            if (compact == w || compact == w + w) return true
        }
        return false
    }

    /**
     * 문장이 호출어로 시작하면 호출어 **뒤에 이어진 말**을 돌려준다(호출어만 있으면 빈 문자열).
     * 호출어로 시작하지 않으면 null. 호출어 글자 사이 공백("피크 라")은 건너뛰며 맞춘다.
     */
    fun splitWakePrefix(text: String): String? {
        val trimmed = text.trim().trimStart(*EDGE_PUNCT.toCharArray(), ' ')
        if (trimmed.isEmpty()) return null
        for (w in WAKE_WORDS) {
            var i = 0
            var matched = 0
            while (i < trimmed.length && matched < w.length) {
                val c = trimmed[i]
                if (c.isWhitespace()) {
                    i++
                    continue
                }
                if (c == w[matched]) {
                    matched++
                    i++
                } else {
                    break
                }
            }
            if (matched < w.length) continue
            // 호출어 바로 뒤는 문장 끝·공백·구두점이어야 한다(다른 단어 안의 일부가 아님).
            if (i < trimmed.length) {
                val next = trimmed[i]
                if (!next.isWhitespace() && EDGE_PUNCT.indexOf(next) < 0) continue
            }
            return trimmed.substring(i).trimStart(*EDGE_PUNCT.toCharArray(), ' ').trimEnd()
        }
        return null
    }

    /** 진단·표시용 분류 — 호출어처럼 보이는 조각이 들어 있는지만 본다(원문은 저장하지 않는다). */
    fun looksWakeLike(compact: String): Boolean =
        compact.contains("자비스") || compact.contains("쟈비스") ||
            compact.contains("피크") || compact.contains("피클") ||
            compact.contains("크라") || compact.contains("켜라")
}
