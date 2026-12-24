package com.jarvis.pikra

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 피클 채팅 신호로 오는 문자 발송 요청(`pikra:sms:<번호>|<내용>`) 처리.
 *
 * 통화 중에는 피크라가 마이크를 쓸 수 없으므로, 피클이 채팅 알림 한 줄로 넘겨 준 번호·내용을
 * 접근성 서비스가 받아 SmsManager로 바로 보낸다(핸즈프리). 보낸 결과는 진단 로그와 알림으로 남긴다.
 *
 * 실기 미검증: 통화 화면이 앞에 있을 때 피클 알림이 실제로 발생해 접근성 이벤트가 오는지,
 * SEND_SMS 런타임 권한 승인 흐름은 아직 확인 전이다.
 */
object PikraSms {

    const val PREFIX = "pikra:sms:"

    data class Parsed(val number: String, val body: String)

    fun hasSendPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * 알림 텍스트들에서 문자 신호를 찾는다.
     * 형식: pikra:sms:<번호>|<내용>  (번호는 숫자·하이픈·+ 허용, 내용은 | 뒤 한 줄 전체)
     */
    fun parse(texts: List<String>): Parsed? {
        for (text in texts) {
            val lower = text.lowercase()
            val idx = lower.indexOf(PREFIX)
            if (idx < 0) continue
            var rest = text.substring(idx + PREFIX.length)
            // 알림 본문이 여러 줄로 붙어 와도 첫 줄만 내용으로 쓴다.
            rest = rest.lineSequence().firstOrNull() ?: ""
            val sep = rest.indexOf('|')
            if (sep < 0) continue
            val rawNumber = rest.substring(0, sep).trim()
            val body = rest.substring(sep + 1).trim()
            val number = normalizeNumber(rawNumber)
            if (number == null || body.isEmpty()) continue
            return Parsed(number, body)
        }
        return null
    }

    /** 숫자·하이픈·공백·+ 만 남겨 번호를 정리한다. 너무 짧거나 길면 null. */
    fun normalizeNumber(raw: String): String? {
        val cleaned = raw.trim().filter { it.isDigit() || it == '+' || it == '-' || it == ' ' }
        val digits = cleaned.count { it.isDigit() }
        if (digits < 5 || digits > 15) return null
        val plus = cleaned.startsWith("+")
        val onlyDigits = cleaned.filter { it.isDigit() }
        return if (plus) "+$onlyDigits" else onlyDigits
    }

    /** 번호·내용을 그대로 SMS로 보낸다. 성공하면 true. */
    fun send(context: Context, parsed: Parsed, source: String): Boolean {
        val now = System.currentTimeMillis()
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(now))
        if (!hasSendPermission(context)) {
            val msg = "문자 권한이 필요해요 (설정 탭에서 허용)"
            GlassesManager.appendLog("$stamp 문자 신호 수신: ${parsed.number} — 실패: $msg")
            PikraNotify.postAlert(context, msg)
            return false
        }
        return try {
            val sms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            } ?: throw IllegalStateException("SmsManager 없음")
            val parts = sms.divideMessage(parsed.body)
            if (parts.size <= 1) {
                sms.sendTextMessage(parsed.number, null, parsed.body, null, null)
            } else {
                sms.sendMultipartTextMessage(parsed.number, null, parts, null, null)
            }
            GlassesManager.appendLog(
                "$stamp 문자 신호 수신: ${parsed.number} (${source}) → 발송 요청 완료 · 내용 ${parsed.body.length}자"
            )
            GlassesManager.lastActionText = "문자를 보냈어요 (${parsed.number})"
            GlassesManager.lastActionAt = now
            PikraNotify.postAlert(context, "문자를 보냈어요 → ${parsed.number}")
            true
        } catch (e: Exception) {
            val msg = "문자를 보내지 못했어요: ${e.javaClass.simpleName}"
            GlassesManager.appendLog("$stamp 문자 신호 수신: ${parsed.number} — 실패: $msg ${e.message ?: ""}")
            PikraNotify.postAlert(context, msg)
            false
        }
    }
}
