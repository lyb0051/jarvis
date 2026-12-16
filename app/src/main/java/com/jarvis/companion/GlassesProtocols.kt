package com.jarvis.companion

import android.bluetooth.BluetoothGattCharacteristic

/** 안경 탐색기 — UUID/HEX/프레임 유틸 (후보 프로토콜 계산값) */
object GlassesProtocols {

    private const val STANDARD_SUFFIX = "-0000-1000-8000-00805f9b34fb"

    fun shortUuid(uuid: String): String {
        val u = uuid.lowercase()
        return if (u.endsWith(STANDARD_SUFFIX) && u.length >= 8) {
            if (u.startsWith("0000")) u.substring(4, 8) else u.substring(0, 8)
        } else {
            u.substringBefore("-").take(8)
        }
    }

    fun normalizeUuid(uuid: String): String = uuid.lowercase()

    /** "AB 55 0x00, 17" 같은 입력을 "AB 55 00 17"으로 정규화. 홀수 자리/비헥스는 null. */
    fun normalizeHex(input: String): String? {
        val cleaned = input
            .replace("0x", "", ignoreCase = true)
            .replace(Regex("[\\s,;:\\-]"), "")
        if (cleaned.isEmpty() || cleaned.length % 2 != 0) return null
        if (!cleaned.all { it in "0123456789abcdefABCDEF" }) return null
        return cleaned.uppercase().chunked(2).joinToString(" ")
    }

    fun hexToBytes(hex: String): ByteArray? {
        val normalized = normalizeHex(hex) ?: return null
        val parts = normalized.split(" ")
        val out = ByteArray(parts.size)
        for (i in parts.indices) {
            out[i] = parts[i].toInt(16).toByte()
        }
        return out
    }

    fun toHex(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(bytes.size * 3)
        for (i in bytes.indices) {
            if (i > 0) sb.append(' ')
            val v = bytes[i].toInt() and 0xFF
            sb.append("0123456789ABCDEF"[v ushr 4])
            sb.append("0123456789ABCDEF"[v and 0x0F])
        }
        return sb.toString()
    }

    fun asciiPreview(bytes: ByteArray, max: Int = 64): String {
        val n = minOf(bytes.size, max)
        val sb = StringBuilder(n)
        for (i in 0 until n) {
            val v = bytes[i].toInt() and 0xFF
            sb.append(if (v in 0x20..0x7E) v.toChar() else '.')
        }
        return sb.toString()
    }

    fun hexAsciiPreview(hex: String, max: Int = 64): String {
        val b = hexToBytes(hex) ?: return ""
        return asciiPreview(b, max)
    }

    /** EyeVue 후보 프레임: AB 55 | len BE16 (=payload+2) | cmd | payload | crc */
    fun eyevueFrame(cmd: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 2
        val out = ByteArray(6 + payload.size)
        out[0] = 0xAB.toByte()
        out[1] = 0x55
        out[2] = ((len shr 8) and 0xFF).toByte()
        out[3] = (len and 0xFF).toByte()
        out[4] = (cmd and 0xFF).toByte()
        payload.copyInto(out, 5)
        var crc = cmd and 0xFF
        for (b in payload) crc = (crc + (b.toInt() and 0xFF)) and 0xFF
        out[5 + payload.size] = crc.toByte()
        return out
    }

    /** HeyCyan 후보 프레임: BC | cmd | len LE16 | crc LE16 | payload (빈 payload면 CRC=FFFF) */
    fun heycyanFrame(cmd: Int, payload: ByteArray): ByteArray {
        val crc = if (payload.isEmpty()) 0xFFFF else crc16Modbus(payload)
        val out = ByteArray(6 + payload.size)
        out[0] = 0xBC.toByte()
        out[1] = (cmd and 0xFF).toByte()
        out[2] = (payload.size and 0xFF).toByte()
        out[3] = ((payload.size shr 8) and 0xFF).toByte()
        out[4] = (crc and 0xFF).toByte()
        out[5] = ((crc shr 8) and 0xFF).toByte()
        payload.copyInto(out, 6)
        return out
    }

    fun crc16Modbus(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            var i = 0
            while (i < 8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
                i++
            }
        }
        return crc and 0xFFFF
    }

    fun detectFamily(services: List<GattServiceInfo>): String? {
        val uuids = ArrayList<String>()
        for (s in services) {
            uuids.add(s.serviceUuid.lowercase())
            for (c in s.characteristics) uuids.add(c.uuid.lowercase())
        }
        if (uuids.any { it.startsWith("0000aa12") || it.startsWith("0000aa13") || it.startsWith("0000aa14") || it.startsWith("0000aa15") }) {
            return "eyevue"
        }
        if (uuids.any { it.startsWith("de5bf728") || it.startsWith("de5bf72a") || it.startsWith("de5bf729") }) {
            return "heycyan"
        }
        return null
    }

    fun familyLabel(family: String?): String = when (family) {
        "eyevue" -> "EyeVue(AA12) 계열"
        "heycyan" -> "HeyCyan(DE5BF728) 계열"
        else -> "계열 미확인"
    }

    fun propertyLabels(properties: Int): List<String> {
        val out = ArrayList<String>()
        if ((properties and BluetoothGattCharacteristic.PROPERTY_BROADCAST) != 0) out.add("BROADCAST")
        if ((properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) out.add("READ")
        if ((properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) out.add("WRITE_NO_RESPONSE")
        if ((properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) out.add("WRITE")
        if ((properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) out.add("NOTIFY")
        if ((properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) out.add("INDICATE")
        if ((properties and BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE) != 0) out.add("SIGNED_WRITE")
        return out
    }

    fun serviceLabel(uuid: String): String {
        val u = uuid.lowercase()
        return when {
            u.startsWith("0000aa12") -> "EyeVue 명령 서비스(후보)"
            u.startsWith("0000ae00") -> "JieLi RCSP/OTA — 안전상 쓰기 차단"
            u.startsWith("0000180f") -> "표준 배터리 서비스"
            u.startsWith("0000180a") -> "표준 Device Information"
            u.startsWith("00001800") -> "Generic Access"
            u.startsWith("00001801") -> "Generic Attribute"
            u.startsWith("de5bf728") -> "HeyCyan 직렬 명령 채널(후보)"
            u.startsWith("0000ae30") -> "HeyCyan/oudmon 벤더 서비스(후보)"
            u.startsWith("00003802") -> "HeyCyan 페어링(후보)"
            u.startsWith("0000ae3a") -> "HeyCyan DFU/OTA — 쓰기 차단"
            u.startsWith("6e40fff0") -> "QCSDK Nordic UART(후보)"
            u.startsWith("0000fee1") || u.startsWith("0000fee0") -> "Huami 계열(후보)"
            else -> "알 수 없는 서비스"
        }
    }

    fun charLabel(uuid: String): String {
        val u = uuid.lowercase()
        return when {
            u.startsWith("0000aa13") -> "EyeVue Write (앱→안경)"
            u.startsWith("0000aa14") -> "EyeVue Notify (명령 응답·오디오)"
            u.startsWith("0000aa15") -> "EyeVue Notify (사진 전송)"
            u.startsWith("0000aa12") -> "EyeVue 서비스 선언"
            u.startsWith("de5bf72a") -> "HeyCyan Write"
            u.startsWith("de5bf729") -> "HeyCyan Notify"
            u.startsWith("0000ae01") -> "oudmon ae01"
            u.startsWith("0000ae02") -> "oudmon ae02"
            u.startsWith("0000ae03") -> "oudmon ae03"
            u.startsWith("0000ae04") -> "oudmon ae04"
            u.startsWith("0000ae05") -> "oudmon ae05"
            u.startsWith("6e400002") -> "Nordic UART Write"
            u.startsWith("6e400003") -> "Nordic UART Notify"
            u.startsWith("00002a19") -> "Battery Level"
            u.startsWith("00002a24") || u.startsWith("00002a25") || u.startsWith("00002a26") || u.startsWith("00002a27") || u.startsWith("00002a28") || u.startsWith("00002a29") -> "Device Information"
            else -> ""
        }
    }

    fun isOtaBlocked(serviceUuid: String, charUuid: String): Boolean {
        val s = serviceUuid.lowercase()
        val c = charUuid.lowercase()
        return s.startsWith("0000ae00") || s.startsWith("0000ae3a") ||
            c.startsWith("0000ae01") || c.startsWith("0000ae02") || c.startsWith("0000ae03") ||
            c.startsWith("0000ae04") || c.startsWith("0000ae05") || c.startsWith("0000ae3b") || c.startsWith("0000ae3c")
    }

    /** 명령 위험 패턴 안내 (자동 차단 아님 — 확인 대화상자용). */
    fun riskReason(hex: String): String? {
        val h = normalizeHex(hex) ?: return null
        if (h.contains("02 01 0A")) return "공장 초기화로 보이는 HeyCyan 명령(02 01 0A)이에요"
        if (h.contains("02 01 0E")) return "재시작으로 보이는 HeyCyan 명령(02 01 0E)이에요"
        if (h.startsWith("BC FC")) return "OTA(0xFC)로 보이는 명령이에요"
        val parts = h.split(" ")
        if (parts.size >= 6 && parts[0] == "AB" && parts[1] == "55") {
            val cmd = parts[4]
            if (cmd == "44") return "전송 완료·삭제(0x44) 명령은 파일이 지워질 수 있어요"
            if (cmd == "67") return "라이브 모드(0x67) 전환 명령이에요"
        }
        return null
    }
}
