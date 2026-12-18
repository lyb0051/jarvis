package com.jarvis.companion

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 0.4.5 범블비 모드 — 영빈이 했던 재밌는 한마디를 영빈 목소리 그대로 다시 틀어 주기.
 *
 * - 마이크 소리는 메모리 링버퍼([VoiceRing])에 최근 12초만 계속 덮어쓴다(파일 저장 없음).
 * - 자비스에게 직접 한 말(호출어 대화)만 클립 후보가 된다. 주변 사람 목소리는 저장하지 않는다.
 * - 저장 조건: "방금 거 저장해"라고 했을 때, 또는 순간 기억 판단에서 '다시 들으면 같이 웃을 한마디'로 본 때.
 * - 재생: 자비스가 대답 끝에 [CLIP:id]를 붙이면 대답 뒤에 그 클립을 튼다.
 */
object VoiceClipStore {

    data class Clip(val id: String, val at: Long, val text: String, val path: String, val auto: Boolean)

    const val SAMPLE_RATE = 16000
    private const val FILE_NAME = "jarvis_clips.json"
    private const val DIR = "clips"
    const val MAX_CLIPS = 50

    private val lock = Any()
    private var appContext: Context? = null
    private var clips: List<Clip> = emptyList()
    private var loaded = false

    fun init(context: Context) {
        synchronized(lock) {
            appContext = context.applicationContext
            if (loaded) return
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            if (file.exists()) {
                try {
                    val arr = JSONObject(file.readText()).optJSONArray("clips") ?: JSONArray()
                    val list = mutableListOf<Clip>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val path = o.optString("path")
                        if (path.isBlank() || !File(path).exists()) continue
                        list.add(Clip(o.optString("id"), o.optLong("at"), o.optString("text"), path, o.optBoolean("auto", true)))
                    }
                    clips = list.sortedByDescending { it.at }
                } catch (_: Exception) {
                    clips = emptyList()
                }
            }
            loaded = true
        }
    }

    fun list(): List<Clip> = synchronized(lock) { clips }

    fun find(id: String): Clip? = list().firstOrNull { it.id == id }

    fun delete(id: String) {
        synchronized(lock) {
            clips.firstOrNull { it.id == id }?.let { File(it.path).delete() }
            clips = clips.filter { it.id != id }
            persistLocked()
        }
    }

    /** 클립을 WAV로 저장한다. 너무 짧거나(0.6초 미만) 거의 무음이면 저장하지 않는다. */
    fun save(context: Context, pcm: ShortArray, text: String, auto: Boolean): Clip? {
        init(context)
        if (pcm.size < SAMPLE_RATE * 6 / 10) return null
        var peak = 0
        for (s in pcm) {
            val a = if (s < 0) -s.toInt() else s.toInt()
            if (a > peak) peak = a
        }
        if (peak < 800) return null
        return try {
            val id = "c" + System.currentTimeMillis()
            val dir = File(context.filesDir, DIR).apply { mkdirs() }
            val file = File(dir, "$id.wav")
            writeWav(file, pcm)
            val clip = Clip(id, System.currentTimeMillis(), text.trim().take(120), file.absolutePath, auto)
            synchronized(lock) {
                val all = listOf(clip) + clips
                all.drop(MAX_CLIPS).forEach { File(it.path).delete() }
                clips = all.take(MAX_CLIPS)
                persistLocked()
            }
            clip
        } catch (_: Exception) {
            null
        }
    }

    /** 대답 프롬프트에 넣는 클립 목록과 사용법. 클립이 없으면 빈 문자열. */
    fun promptBlock(limit: Int = 8): String {
        val recent = list().take(limit)
        if (recent.isEmpty()) return ""
        val fmt = SimpleDateFormat("M월 d일", Locale.KOREA)
        return buildString {
            append("[사용자 목소리 클립 — 범블비처럼 쓰는 비밀 무기]\n")
            append("아래는 사용자가 예전에 한 재밌는 한마디를 사용자 목소리 그대로 녹음해 둔 거야.\n")
            recent.forEach { c ->
                append("- ").append(c.id).append(": \"").append(c.text).append("\" (").append(fmt.format(Date(c.at))).append(")\n")
            }
            append("분위기가 가볍고 사용자가 즐거워 보일 때, 지금 대화에 딱 들어맞는 클립이 있으면 대답 맨 끝에 [CLIP:아이디] 하나만 붙여. ")
            append("그러면 네 말이 끝난 뒤 그 목소리가 그대로 재생돼. 예: \"아 그때 네가 뭐라 했더라~ [CLIP:c123]\"\n")
            append("자주 쓰면 재미없어. 정말 딱 맞을 때만, 한 번에 하나만. 사용자가 힘들거나 진지할 땐 절대 쓰지 마. ")
            append("사용자가 \"아까 그거 틀어 줘\"처럼 직접 부탁하면 써도 돼.")
        }
    }

    /** 클립 하나를 끝까지 재생한다(호출한 스레드를 막는다 — 메인 스레드에서 부르지 말 것). */
    fun play(clip: Clip) {
        val bytes = try {
            File(clip.path).readBytes()
        } catch (_: Exception) {
            return
        }
        if (bytes.size <= 44) return
        val pcm = bytes.copyOfRange(44, bytes.size)
        val minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(4096)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 4)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: Exception) {
            return
        }
        try {
            track.play()
            var offset = 0
            while (offset < pcm.size) {
                val n = track.write(pcm, offset, minOf(4096, pcm.size - offset))
                if (n <= 0) break
                offset += n
            }
            val frames = pcm.size / 2
            val deadline = System.currentTimeMillis() + 3000L
            while (track.playbackHeadPosition < frames && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
        } catch (_: Exception) {
        } finally {
            try {
                track.stop()
            } catch (_: Exception) {
            }
            track.release()
        }
    }

    /** 메모리 안에서 WAV 바이트로(받아쓰기용). */
    fun wavBytes(pcm: ShortArray): ByteArray {
        val tmp = java.io.ByteArrayOutputStream()
        val header = wavHeader(pcm.size * 2)
        tmp.write(header)
        val body = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            val v = pcm[i].toInt()
            body[i * 2] = (v and 0xFF).toByte()
            body[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        tmp.write(body)
        return tmp.toByteArray()
    }

    private fun wavHeader(dataLen: Int): ByteArray {
        val header = ByteArray(44)
        fun putStr(pos: Int, s: String) = s.toByteArray(Charsets.US_ASCII).copyInto(header, pos)
        fun putInt(pos: Int, v: Int) {
            header[pos] = (v and 0xFF).toByte()
            header[pos + 1] = ((v shr 8) and 0xFF).toByte()
            header[pos + 2] = ((v shr 16) and 0xFF).toByte()
            header[pos + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun putShort(pos: Int, v: Int) {
            header[pos] = (v and 0xFF).toByte()
            header[pos + 1] = ((v shr 8) and 0xFF).toByte()
        }
        putStr(0, "RIFF"); putInt(4, 36 + dataLen); putStr(8, "WAVE")
        putStr(12, "fmt "); putInt(16, 16); putShort(20, 1); putShort(22, 1)
        putInt(24, SAMPLE_RATE); putInt(28, SAMPLE_RATE * 2); putShort(32, 2); putShort(34, 16)
        putStr(36, "data"); putInt(40, dataLen)
        return header
    }

    private fun writeWav(file: File, pcm: ShortArray) {
        val dataLen = pcm.size * 2
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0)
            val header = ByteArray(44)
            fun putStr(pos: Int, s: String) = s.toByteArray(Charsets.US_ASCII).copyInto(header, pos)
            fun putInt(pos: Int, v: Int) {
                header[pos] = (v and 0xFF).toByte()
                header[pos + 1] = ((v shr 8) and 0xFF).toByte()
                header[pos + 2] = ((v shr 16) and 0xFF).toByte()
                header[pos + 3] = ((v shr 24) and 0xFF).toByte()
            }
            fun putShort(pos: Int, v: Int) {
                header[pos] = (v and 0xFF).toByte()
                header[pos + 1] = ((v shr 8) and 0xFF).toByte()
            }
            putStr(0, "RIFF"); putInt(4, 36 + dataLen); putStr(8, "WAVE")
            putStr(12, "fmt "); putInt(16, 16); putShort(20, 1); putShort(22, 1)
            putInt(24, SAMPLE_RATE); putInt(28, SAMPLE_RATE * 2); putShort(32, 2); putShort(34, 16)
            putStr(36, "data"); putInt(40, dataLen)
            raf.write(header)
            val body = ByteArray(dataLen)
            for (i in pcm.indices) {
                val v = pcm[i].toInt()
                body[i * 2] = (v and 0xFF).toByte()
                body[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            raf.write(body)
        }
    }

    private fun persistLocked() {
        val ctx = appContext ?: return
        try {
            val arr = JSONArray()
            clips.forEach { c ->
                arr.put(
                    JSONObject().put("id", c.id).put("at", c.at).put("text", c.text)
                        .put("path", c.path).put("auto", c.auto)
                )
            }
            File(ctx.filesDir, FILE_NAME).writeText(JSONObject().put("clips", arr).toString())
        } catch (_: Exception) {
        }
    }
}

/**
 * 마이크 소리 최근 [seconds]초를 메모리에만 들고 있는 링버퍼.
 * 마이크 스레드가 쓰고, 메인 스레드가 '방금 말한 한 마디'를 잘라 간다.
 */
class VoiceRing(seconds: Int = 20) {
    private val capacity = VoiceClipStore.SAMPLE_RATE * seconds
    private val buf = ShortArray(capacity)
    private var total = 0L

    /** 지금 말하고 있는(또는 방금 끝난) 한 마디가 시작된 위치(전체 샘플 번호). */
    @Volatile
    var utteranceStart = -1L

    @Synchronized
    fun write(samples: ShortArray, count: Int) {
        for (i in 0 until count) {
            buf[((total + i) % capacity).toInt()] = samples[i]
        }
        total += count
    }

    @Synchronized
    fun position(): Long = total

    /** [start] 샘플부터 지금까지(최대 [maxSeconds]초)를 잘라 준다. 받아쓰기용. */
    @Synchronized
    fun snapshotFrom(start: Long, maxSeconds: Int): ShortArray? {
        if (start < 0 || total == 0L) return null
        val earliest = maxOf(0L, total - capacity)
        val from = maxOf(earliest, start, total - VoiceClipStore.SAMPLE_RATE.toLong() * maxSeconds)
        val len = (total - from).toInt()
        if (len <= 0) return null
        val out = ShortArray(len)
        for (i in 0 until len) out[i] = buf[((from + i) % capacity).toInt()]
        return out
    }

    /** 마지막 한 마디(시작 0.2초 전부터 지금까지, 최대 8초)를 잘라 준다. */
    @Synchronized
    fun snapshotUtterance(maxSeconds: Int = 8): ShortArray? {
        val start0 = utteranceStart
        if (start0 < 0 || total == 0L) return null
        val earliest = maxOf(0L, total - capacity)
        val from = maxOf(earliest, start0 - VoiceClipStore.SAMPLE_RATE / 5, total - VoiceClipStore.SAMPLE_RATE.toLong() * maxSeconds)
        val len = (total - from).toInt()
        if (len <= 0) return null
        val out = ShortArray(len)
        for (i in 0 until len) {
            out[i] = buf[((from + i) % capacity).toInt()]
        }
        return out
    }
}
