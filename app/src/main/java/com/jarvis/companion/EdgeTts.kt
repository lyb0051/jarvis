package com.jarvis.companion

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString


/**
 * 0.6.3 엣지(Edge) 무료 목소리 — Microsoft Edge 읽기용 TTS WebSocket 클라이언트.
 *
 * python edge-tts 7.4.3 의 DRM(Sec-MS-GEC v2)·프로토콜을 Kotlin으로 그대로 옮긴 것이다.
 *  · 토큰 계산: drm.py 의 _sha256_digest / _cs64_digest / generate_sec_ms_gec_v2
 *  · 메시지: speech.config(JSON) → SSML → 바이너리 오디오(MP3) → turn.end
 *  · 403 이면 응답 Date 헤더로 시계 차이(clock skew)를 보정해 한 번 더 시도한다.
 * Android 의존성이 없어 JVM 시험 프로그램에서도 같은 코드를 그대로 돌려 검증한다.
 */
object EdgeDrm {
    private const val MASK = 0xFFFFFFFFL
    private const val WIN_EPOCH = 11644473600.0
    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"

    @Volatile
    var clockSkewSeconds: Double = 0.0

    private val INITIAL = longArrayOf(
        0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
        0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L
    )
    private val STATE = longArrayOf(
        0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
        0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L
    )
    private val SCHEDULE = longArrayOf(
        0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
        0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
        0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
        0xD258B060L, 0x72766564L
    )
    private val ROUND_CONSTANTS = longArrayOf(
        0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L, 0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
        0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L, 0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
        0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL, 0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
        0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L, 0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
        0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L, 0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
        0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L, 0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
        0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L, 0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
        0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L, 0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L
    )
    private const val SHA256_ADJUSTMENT = 0xC9DC06A7L
    private val BLOCK_CONSTANTS = ROUND_CONSTANTS.copyOf().also { it[14] = SHA256_ADJUSTMENT }
    private const val SIGMA0_ADJUSTMENT = 0x059C0B80L
    private const val SIGMA1_ADJUSTMENT = 0x000B92C0L

    private val CS64_COEFFICIENTS = arrayOf(
        longArrayOf(0xE82E91B1L, 0xB32700D0L),
        longArrayOf(0x44DE24C6L, 0x88DFF51DL),
        longArrayOf(0x3BEB65BCL, 0x29514038L),
        longArrayOf(0xC89C5933L, 0xB328CBDFL),
        longArrayOf(0x8D1EC211L, 0xD405B4D5L),
        longArrayOf(0x314EF5D5L, 0x26E55F3CL),
        longArrayOf(0xE92491B1L, 0x607801C6L),
        longArrayOf(0xF0A5B9D5L, 0x82B2C1FBL),
        longArrayOf(0x06064CF3L, 0xFA51A3DAL),
        longArrayOf(0xDA79FA60L, 0x207CC464L),
        longArrayOf(0xBED20560L, 0x3C3C74F3L),
        longArrayOf(0x89F9C9F8L, 0xD2D14B61L),
        longArrayOf(0x35FA38C6L, 0xBB04A2C1L),
        longArrayOf(0xCB49E3C6L, 0xC5626167L)
    )
    private const val CS64_FACTOR = 0x82893933L
    private const val CS64_ADJUSTMENT0 = 0xF2F90B1AL
    private const val CS64_ADJUSTMENT1 = 0x0B1A0000L

    private fun rol16(v: Long): Long {
        val x = v and MASK
        return ((x shl 16) or (x ushr 16)) and MASK
    }

    private fun rotr(x: Long, n: Int): Long {
        val v = x and MASK
        return ((v ushr n) or (v shl (32 - n))) and MASK
    }

    private fun sigma0(v: Long): Long {
        val x = v and MASK
        return ((x ushr 7) xor (x shl 25) xor (x ushr 18) xor (x shl 14) xor (x ushr 3)) and MASK
    }

    private fun sigma1(v: Long): Long {
        val x = v and MASK
        return ((x ushr 17) xor (x shl 15) xor (x ushr 19) xor (x shl 13) xor (x ushr 10)) and MASK
    }

    private fun expandSchedule(words: LongArray, firstWord: Int) {
        for (index in firstWord until 64) {
            val x = words[index - 2]
            val y = words[index - 15]
            val s1 = (x ushr 17) xor (x shl 15) xor (x ushr 19) xor (x shl 13) xor (x ushr 10)
            val s0 = (y ushr 7) xor (y shl 25) xor (y ushr 18) xor (y shl 14) xor (y ushr 3)
            words[index] = (s1 + words[index - 7] + s0 + words[index - 16]) and MASK
        }
    }

    private fun sha256Rounds(state: LongArray, words: LongArray, firstRound: Int): LongArray {
        val constants = if (firstRound == 14) BLOCK_CONSTANTS else ROUND_CONSTANTS
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        for (index in firstRound until 64) {
            val t1 = (h +
                (rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)) +
                (g xor (e and (f xor g))) +
                constants[index] + words[index]) and MASK
            val t2 = ((rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)) +
                ((a and b) or (c and (a or b)))) and MASK
            h = g
            g = f
            f = e
            e = (d + t1) and MASK
            d = c
            c = b
            b = a
            a = (t1 + t2) and MASK
        }
        return longArrayOf(a, b, c, d, e, f, g, h)
    }

    /** drm.py _sha256_init — 첫 7바이트로 시작 상태를 만든다. */
    private fun sha256Init(data7: ByteArray): LongArray {
        val words = LongArray(64)
        words[14] = (((data7[0].toLong() and 0xFF) shl 16) or
            ((data7[1].toLong() and 0xFF) shl 8) or (data7[2].toLong() and 0xFF))
        words[15] = (((data7[3].toLong() and 0xFF) shl 24) or
            ((data7[4].toLong() and 0xFF) shl 16) or
            ((data7[5].toLong() and 0xFF) shl 8) or (data7[6].toLong() and 0xFF))
        for (index in 16..29) {
            var value = SCHEDULE[index - 16]
            if (index - 2 >= 14) {
                value += if (index == 16) (sigma1(words[index - 2]) xor SIGMA1_ADJUSTMENT) else sigma1(words[index - 2])
            }
            if (index - 7 >= 14) value += words[index - 7]
            if (index - 15 >= 14) {
                value += if (index == 29) (sigma0(words[index - 15]) xor SIGMA0_ADJUSTMENT) else sigma0(words[index - 15])
            }
            words[index] = value and MASK
        }
        words[30] = (sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
            SHA256_ADJUSTMENT - ROUND_CONSTANTS[14]) and MASK
        expandSchedule(words, 31)
        val working = sha256Rounds(STATE, words, 14)
        return LongArray(8) { (INITIAL[it] + working[it]) and MASK }
    }

    /** drm.py _sha256_digest 와 같은 값(표준 SHA-256과 다른 계열). */
    fun sha256Digest(data: ByteArray): ByteArray {
        require(data.size >= 7) { "Token salt must contain at least seven bytes" }
        val length = 57 + data.size
        val out = ByteArrayOutputStream()
        out.write(data, 7, data.size - 7)
        out.write(0x80)
        val zeros = ((55 - length) % 64 + 64) % 64
        for (i in 0 until zeros) out.write(0)
        val bits = length.toLong() * 8
        for (i in 7 downTo 0) out.write(((bits ushr (i * 8)) and 0xFF).toInt())
        val padded = out.toByteArray()
        var state = sha256Init(data.copyOfRange(0, 7))
        var offset = 0
        while (offset < padded.size) {
            val words = LongArray(64)
            for (i in 0 until 16) {
                val p = offset + i * 4
                words[i] = (((padded[p].toLong() and 0xFF) shl 24) or
                    ((padded[p + 1].toLong() and 0xFF) shl 16) or
                    ((padded[p + 2].toLong() and 0xFF) shl 8) or
                    (padded[p + 3].toLong() and 0xFF))
            }
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0)
            state = LongArray(8) { (state[it] + working[it]) and MASK }
            offset += 64
        }
        val digest = ByteArray(32)
        for (i in 0 until 8) {
            val v = state[i]
            digest[i * 4] = ((v ushr 24) and 0xFF).toByte()
            digest[i * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
            digest[i * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
            digest[i * 4 + 3] = (v and 0xFF).toByte()
        }
        return digest
    }

    private fun wordsLe4Even(data: ByteArray): LongArray {
        val pad = (4 - data.size % 4) % 4
        val padded = data.copyOf(data.size + pad)
        val count = padded.size / 4
        val budget = if (count % 2 == 1) count + 1 else count
        val words = LongArray(budget)
        for (i in 0 until count) {
            val p = i * 4
            words[i] = ((padded[p].toLong() and 0xFF) or
                ((padded[p + 1].toLong() and 0xFF) shl 8) or
                ((padded[p + 2].toLong() and 0xFF) shl 16) or
                ((padded[p + 3].toLong() and 0xFF) shl 24))
        }
        return words
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): LongArray {
        var keyA = (((digest[0].toLong() and 0xFF)) or
            ((digest[1].toLong() and 0xFF) shl 8) or
            ((digest[2].toLong() and 0xFF) shl 16) or
            ((digest[3].toLong() and 0xFF) shl 24)) or 1L
        var keyB = (((digest[4].toLong() and 0xFF)) or
            ((digest[5].toLong() and 0xFF) shl 8) or
            ((digest[6].toLong() and 0xFF) shl 16) or
            ((digest[7].toLong() and 0xFF) shl 24)) or 1L
        keyA = keyA and MASK
        keyB = keyB and MASK
        val factors = longArrayOf((keyA * CS64_FACTOR) and MASK, (keyB * CS64_FACTOR) and MASK)
        val terms = ArrayList<Long>()
        val offsets = ArrayList<Long>()
        for (i in CS64_COEFFICIENTS.indices) {
            terms.add((CS64_COEFFICIENTS[i][0] * factors[i % 2]) and MASK)
            offsets.add(CS64_COEFFICIENTS[i][1])
        }
        val input = ByteArray(data.size + 1)
        input[0] = 0
        System.arraycopy(data, 0, input, 1, data.size)
        val words = wordsLe4Even(input)
        for (index in words.indices) {
            val word = words[index]
            var term = word * (if (index % 2 == 0) keyA else keyB)
            var offset = rol16(word) * (if (index % 2 == 0) 0xEF0569FBL else 0xC31713DBL)
            if (index == 0) {
                term += CS64_ADJUSTMENT0 * factors[0]
                offset += CS64_ADJUSTMENT1
            }
            terms.add(term and MASK)
            offsets.add(offset and MASK)
        }
        var swapAcc = 0L
        var swapLast = 0L
        var state = 0L
        var acc = 0L
        var index = 0
        while (index < terms.size) {
            val x = terms[index]
            val y = terms[index + 1]
            var t = rol16((offsets[index] + x) and MASK)
            var q = (t * 0x76F50F34L) and MASK
            swapAcc += (rol16(q) * 0xC3EFEA97L + q) and MASK
            t = rol16((offsets[index + 1] + y) and MASK)
            q = (t * 0x1881CE3CL) and MASK
            swapLast = (rol16(q) * 0x35BD1EC9L + q) and MASK
            swapAcc = (swapAcc + swapLast) and MASK

            state = (state * keyA + x) and MASK
            state = (rol16(state) * 0xCF98B111L) and MASK
            state = (rol16(state) * 0x87085B9FL) and MASK
            state = (rol16(state) * 0x12CEB96DL) and MASK
            state = (rol16(state) * 0x257E1D83L) and MASK
            acc += state
            t = (state * keyB + y) and MASK
            t = (rol16(t) * 0xA27416F5L) and MASK
            t = (rol16(t) * 0xD38396FFL) and MASK
            state = (rol16((rol16(t) * 0x7C932B89L) and MASK) * 0xBFA49F69L) and MASK
            acc = (acc + state) and MASK
            index += 2
        }
        return longArrayOf(swapLast xor state, swapAcc xor acc)
    }

    private fun hexBytes(vararg bytes: Int): String = bytes.joinToString("") { "%02X".format(it and 0xFF) }

    private fun le32Hex(v: Long): String = hexBytes(
        (v and 0xFF).toInt(), ((v ushr 8) and 0xFF).toInt(), ((v ushr 16) and 0xFF).toInt(), ((v ushr 24) and 0xFF).toInt()
    )

    /** drm.py _token_hash — "CS64(16hex)-SHA256(64hex)". */
    fun tokenHash(data: ByteArray): String {
        val digest = sha256Digest(data)
        val cs = cs64Digest(data, digest)
        val cs64 = le32Hex(cs[0]) + le32Hex(cs[1])
        val sha = digest.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        return "$cs64-$sha"
    }

    /** drm.py generate_sec_ms_gec_v2. unixSeconds 를 안 주면 지금 시각(+시계 보정). */
    fun generateSecMsGec(unixSeconds: Double? = null): String {
        var ticks = (unixSeconds ?: (System.currentTimeMillis() / 1000.0 + clockSkewSeconds)) + WIN_EPOCH
        ticks -= ticks % 300.0
        ticks *= 10_000_000.0
        val ticksStr = BigDecimal(ticks).setScale(0, RoundingMode.HALF_EVEN).toPlainString()
        val data = (ticksStr + TRUSTED_CLIENT_TOKEN).toByteArray(Charsets.US_ASCII)
        return tokenHash(data)
    }

    /** 403 응답의 Date 헤더로 시계 차이를 보정한다(edge-tts DRM.handle_client_response_error). */
    fun adjustClockSkew(serverDateMs: Long) {
        val server = serverDateMs / 1000.0
        val now = System.currentTimeMillis() / 1000.0
        clockSkewSeconds = server - now
    }

    fun randomMuid(): String {
        val rnd = java.security.SecureRandom()
        val bytes = ByteArray(16)
        rnd.nextBytes(bytes)
        return bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
    }

    fun connectId(): String = UUID.randomUUID().toString().replace("-", "")
}

object EdgeTtsClient {
    const val OUTPUT_SAMPLE_RATE = 24000
    private const val BASE = "https://speech.platform.bing.com/consumer/speech/synthesize/readaloud"
    private const val WSS_BASE = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val CHROMIUM_FULL_VERSION = "143.3650.75"
    private const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_FULL_VERSION"
    private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0"

    data class Result(
        val audio: ByteArray?,
        val detail: String,
        val httpCode: Int = 0,
        val retried: Boolean = false
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /** python config.py 의 보이스 이름 변환: ko-KR-SunHiNeural → Microsoft Server Speech Text to Speech Voice (ko-KR, SunHiNeural) */
    fun voiceFullName(voice: String): String {
        val m = Regex("^([a-z]{2,}(?:-[A-Z][a-z]{3})?)-([A-Z]{2,})-(.+Neural)$").matchEntire(voice)
            ?: return voice
        var lang = m.groupValues[1]
        var region = m.groupValues[2]
        var name = m.groupValues[3]
        val dash = name.indexOf('-')
        if (dash != -1) {
            region = "$region-${name.substring(0, dash)}"
            name = name.substring(dash + 1)
        }
        return "Microsoft Server Speech Text to Speech Voice ($lang-$region, $name)"
    }

    // text.py remove_incompatible_characters + xml.sax.saxutils.escape
    fun escapeText(text: String): String {
        val sb = StringBuilder(text.length + 16)
        for (ch in text) {
            val c = ch.code
            when {
                c == 0x26 -> sb.append("&amp;")
                c == 0x3C -> sb.append("&lt;")
                c == 0x3E -> sb.append("&gt;")
                (c in 0..8) || c == 11 || c == 12 || (c in 14..31) -> sb.append(' ')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun dateToString(nowMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(nowMs)) + " GMT+0000 (Coordinated Universal Time)"
    }

    private fun buildUrl(token: String): String {
        val url = ("$WSS_BASE?TrustedClientToken=$TRUSTED_CLIENT_TOKEN&ConnectionId=${EdgeDrm.connectId()}" +
            "&Sec-MS-GEC=$token&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION")
        return url
    }

    private fun configMessage(): String {
        val ts = dateToString()
        return "X-Timestamp:$ts\r\n" +
            "Content-Type:application/json; charset=utf-8\r\n" +
            "Path:speech.config\r\n\r\n" +
            "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
            "\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"" +
            "},\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n"
    }

    private fun ssmlMessage(text: String, voice: String, rate: String, pitch: String, volume: String): String {
        val escaped = escapeText(text)
        val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
            "<voice name='${voiceFullName(voice)}'>" +
            "<prosody pitch='$pitch' rate='$rate' volume='$volume'>" +
            "$escaped</prosody></voice></speak>"
        return "X-RequestId:${EdgeDrm.connectId()}\r\n" +
            "Content-Type:application/ssml+xml\r\n" +
            "X-Timestamp:${dateToString()}Z\r\n" +
            "Path:ssml\r\n\r\n" + ssml
    }

    private fun parseHeaders(bytes: ByteArray, start: Int, end: Int): Map<String, String> {
        val map = HashMap<String, String>()
        val text = String(bytes, start, end - start, Charsets.UTF_8)
        for (line in text.split("\r\n")) {
            if (line.isEmpty()) continue
            val idx = line.indexOf(':')
            if (idx > 0) map[line.substring(0, idx)] = line.substring(idx + 1)
        }
        return map
    }

    private class Session {
        val done = CountDownLatch(1)
        val audio = ByteArrayOutputStream()
        @Volatile var error: String = ""
        @Volatile var httpCode: Int = 0
        @Volatile var serverDateMs: Long = 0L
        @Volatile var turnEnded: Boolean = false
    }

    /**
     * 글 하나를 엣지 TTS로 합성해 MP3 바이트를 돌려준다.
     * 실패하면 audio=null, detail 에 사유. 403(토큰 시계 문제)이면 Date 로 시계를 맞춰 한 번 재시도.
     */
    fun synthesize(
        text: String,
        voice: String,
        rate: String = "+0%",
        pitch: String = "+0Hz",
        volume: String = "+0%",
        timeoutMs: Long = 12_000L
    ): Result {
        val clean = text.trim()
        if (clean.isEmpty()) return Result(null, "빈 글")
        var retried = false
        var attempt = 0
        while (attempt < 2) {
            attempt++
            val token = EdgeDrm.generateSecMsGec()
            val url = buildUrl(token)
            val session = Session()
            val request = Request.Builder()
                .url(url)
                .header("Pragma", "no-cache")
                .header("Cache-Control", "no-cache")
                .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Cookie", "muid=${EdgeDrm.randomMuid()};")
                .build()
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(configMessage())
                    webSocket.send(ssmlMessage(clean, voice, rate, pitch, volume))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    val sep = ("\r\n\r\n").toByteArray(Charsets.UTF_8)
                    var at = -1
                    var i = 0
                    while (i + 4 <= bytes.size) {
                        if (bytes[i] == sep[0] && bytes[i + 1] == sep[1] && bytes[i + 2] == sep[2] && bytes[i + 3] == sep[3]) {
                            at = i
                            break
                        }
                        i++
                    }
                    val headers = if (at >= 0) parseHeaders(bytes, 0, at) else parseHeaders(bytes, 0, bytes.size)
                    val path = headers["Path"].orEmpty()
                    if (path == "turn.end") {
                        session.turnEnded = true
                        session.done.countDown()
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val data = bytes.toByteArray()
                    if (data.size < 2) return
                    val headerLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                    if (2 + headerLen > data.size) return
                    val headers = parseHeaders(data, 2, 2 + headerLen)
                    if (headers["Path"] != "audio") return
                    val contentType = headers["Content-Type"]
                    val bodyStart = 2 + headerLen
                    val bodyLen = data.size - bodyStart
                    if (contentType == null && bodyLen == 0) return // 스트림 끝 알림
                    if (bodyLen == 0) return
                    synchronized(session) { session.audio.write(data, bodyStart, bodyLen) }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    session.done.countDown()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    session.done.countDown()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (response != null) {
                        session.httpCode = response.code
                        val d = response.headers.getDate("Date")
                        if (d != null) session.serverDateMs = d.time
                    }
                    session.error = "${t.javaClass.simpleName}: ${t.message ?: ""}"
                    session.done.countDown()
                }
            }
            val ws = try {
                client.newWebSocket(request, listener)
            } catch (e: Exception) {
                return Result(null, "WebSocket 연결 실패: ${e.javaClass.simpleName} ${e.message ?: ""}")
            }
            val finished = try {
                session.done.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                false
            }
            try {
                ws.cancel()
            } catch (_: Exception) {
            }
            val audio = synchronized(session) { session.audio.toByteArray() }
            if (session.turnEnded && audio.isNotEmpty()) {
                return Result(audio, "성공 · MP3 ${audio.size}바이트", session.httpCode, retried)
            }
            if (session.httpCode == 403 && session.serverDateMs > 0L && !retried) {
                EdgeDrm.adjustClockSkew(session.serverDateMs)
                retried = true
                continue
            }
            if (session.httpCode != 0) {
                return Result(null, "HTTP ${session.httpCode}", session.httpCode, retried)
            }
            if (!finished) {
                return Result(null, "시간 초과(${timeoutMs / 1000}초) — 오디오 ${audio.size}바이트", 0, retried)
            }
            if (session.error.isNotBlank()) {
                return Result(null, session.error.take(120), 0, retried)
            }
            return Result(null, "turn.end 없이 끝남 — 오디오 ${audio.size}바이트", 0, retried)
        }
        return Result(null, "HTTP 403")
    }
}


// ---------------------------------------------------------------------------
// 앱 쪽 엣지 목소리 엔진
// ---------------------------------------------------------------------------


/** 0.6.3 설정의 '목소리' 선택지 — 성격(3종+성격 카피)과 완전히 별개다. */
enum class EdgeVoice(val id: String, val label: String, val desc: String) {
    SUNHI("ko-KR-SunHiNeural", "SunHi", "여성 · 맑고 다정한 목소리"),
    INJOON("ko-KR-InJoonNeural", "InJoon", "남성 · 차분한 목소리"),
    HYUNSU("ko-KR-HyunsuMultilingualNeural", "Hyunsu", "남성 · 부드러운 다국어 목소리 (서버 상태에 따라 가끔 실패)");

    companion object {
        fun fromId(id: String?): EdgeVoice = entries.firstOrNull { it.id == id } ?: SUNHI
    }
}

/** 엣지 TTS가 돌려준 MP3(24kHz · 모노 · 48kbps)를 24kHz 16bit 모노 PCM으로 푼다. */
object Mp3ToPcm {
    fun decode(mp3: ByteArray, sampleRate: Int = EdgeTtsClient.OUTPUT_SAMPLE_RATE): ByteArray? {
        if (mp3.isEmpty()) return null
        var codec: MediaCodec? = null
        return try {
            codec = MediaCodec.createDecoderByType("audio/mpeg")
            val fmt = MediaFormat.createAudioFormat("audio/mpeg", sampleRate, 1)
            try {
                fmt.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            } catch (_: Exception) {
            }
            codec.configure(fmt, null, null, 0)
            codec.start()
            val out = ByteArrayOutputStream(mp3.size * 4)
            val info = MediaCodec.BufferInfo()
            var offset = 0
            var inputDone = false
            var outputDone = false
            var idle = 0
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)
                        if (buf == null) {
                            inputDone = true
                        } else {
                            buf.clear()
                            val remain = mp3.size - offset
                            if (remain <= 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val n = minOf(remain, buf.capacity())
                                buf.put(mp3, offset, n)
                                codec.queueInputBuffer(inIdx, 0, n, 0, 0)
                                offset += n
                            }
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                if (outIdx >= 0) {
                    if (info.size > 0) {
                        val b = codec.getOutputBuffer(outIdx)
                        if (b != null) {
                            b.position(info.offset)
                            b.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            b.get(chunk)
                            out.write(chunk)
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    idle = 0
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    idle = 0
                } else {
                    idle++
                    if (inputDone && idle > 300) break // 3초 넘게 새 출력이 없으면 그만
                }
            }
            val pcm = out.toByteArray()
            if (pcm.isEmpty()) null else pcm
        } catch (_: Exception) {
            null
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * 0.6.3 기본(그리고 유일한) 자연 목소리 엔진 — Microsoft Edge 무료 읽기 목소리.
 * 한도·API 키 없이 돈다. 실패하면 [NaturalVoice]가 1~2회 재시도 뒤 그 문장을 건너뛴다(폰 기본 TTS 폴백 없음).
 */
class EdgeTtsEngine : NaturalVoice.NaturalTtsEngine {
    override val name: String = "엣지 TTS(무료)"
    override val needsApiKey: Boolean = false

    override fun synthesize(apiKey: String, text: String, style: NaturalVoice.VoiceStyle, quick: Boolean): NaturalVoice.Outcome {
        val voiceId = style.edgeVoice.ifBlank { EdgeVoice.SUNHI.id }
        val voiceLabel = EdgeVoice.fromId(voiceId).label
        val rate = style.rate.ifBlank { "+0%" }
        val pitch = style.pitch.ifBlank { "+0Hz" }
        val trail = ArrayList<String>()
        val attempts = if (quick) 1 else 2
        for (i in 0 until attempts) {
            if (Thread.currentThread().isInterrupted) return NaturalVoice.Outcome(null, "중단됨", trail)
            val r = EdgeTtsClient.synthesize(text, voiceId, rate = rate, pitch = pitch)
            if (r.audio != null && r.audio.isNotEmpty()) {
                val pcm = Mp3ToPcm.decode(r.audio)
                if (pcm != null && pcm.isNotEmpty()) {
                    val extra = (if (r.retried) " · 403 시계보정 재시도" else "") + " · $voiceLabel $rate $pitch"
                    return NaturalVoice.Outcome(pcm, "성공 ${r.detail}$extra", trail)
                }
                trail.add("시도${i + 1}:MP3 디코딩 실패")
            } else {
                trail.add("시도${i + 1}:${r.detail}")
            }
            if (i + 1 < attempts) {
                try {
                    Thread.sleep(700L * (i + 1))
                } catch (_: InterruptedException) {
                    return NaturalVoice.Outcome(null, "중단됨", trail)
                }
            }
        }
        return NaturalVoice.Outcome(null, "엣지 TTS 실패 (${trail.lastOrNull() ?: "원인 미상"})", trail)
    }
}
