package com.jarvis.companion

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * 0.5.2 '같이 보자'·절전 대기 깨움 효과음.
 *
 * 기존 호출어 '띵'(ToneGenerator TONE_PROP_ACK 한 음)과 확실히 구분되게 AudioTrack으로 짧은 멜로디를 만든다.
 *  · 깨움(절전 대기 → '헤이사이언'/안경 버튼): "띵동" 두 음 (높은 음 → 낮은 음)
 *  · 같이 보기 시작: 올라가는 네 음 (띠리리링)
 *  · 같이 보기 종료: 내려가는 세 음 (띠로롱)
 * 소리는 작게(0.35) 내고, 안경 마이크 입력이 TTS·효과음을 주워듣지 않도록 재생 중에는 안경 마이크 캡처를 멈춘다(서비스 쪽 처리).
 */
object GlassesChime {

    private const val RATE = 44100
    private const val VOLUME = 0.35

    private val mainHandler = Handler(Looper.getMainLooper())

    private var wakePcm: ShortArray? = null
    private var shareStartPcm: ShortArray? = null
    private var shareEndPcm: ShortArray? = null

    /** 깨움 "띵동": 높은 음 → 낮은 음. */
    fun playWakeDingDong() = play(wakePcm ?: build(
        listOf(note(880.0, 150), note(659.25, 260))
    ).also { wakePcm = it })

    /** 같이 보기 시작: C5-E5-G5-C6 올라가는 소리. */
    fun playShareStart() = play(shareStartPcm ?: build(
        listOf(note(523.25, 85), note(659.25, 85), note(783.99, 85), note(1046.5, 220))
    ).also { shareStartPcm = it })

    /** 같이 보기 종료: G5-E5-C5 내려가는 소리. */
    fun playShareEnd() = play(shareEndPcm ?: build(
        listOf(note(783.99, 95), note(659.25, 95), note(523.25, 250))
    ).also { shareEndPcm = it })

    private data class Tone(val freq: Double, val ms: Int)

    private fun note(freq: Double, ms: Int) = Tone(freq, ms)

    private fun build(tones: List<Tone>): ShortArray {
        val gap = (RATE * 0.012).toInt()
        val total = tones.sumOf { (RATE * it.ms / 1000) } + gap * tones.size
        val out = ShortArray(total)
        var pos = 0
        for (t in tones) {
            val n = (RATE * t.ms / 1000)
            val fade = (RATE * 0.008).toInt().coerceAtLeast(1)
            for (i in 0 until n) {
                val tSec = i.toDouble() / RATE
                val attack = (i.toDouble() / fade).coerceAtMost(1.0)
                val release = ((n - i).toDouble() / fade).coerceAtMost(1.0)
                val env = attack * release * exp(-1.5 * i / n)
                val s = sin(2 * PI * t.freq * tSec) * 0.82 + sin(4 * PI * t.freq * tSec) * 0.18
                val v = (s * env * VOLUME * 32767).toInt().coerceIn(-32768, 32767)
                if (pos + i < out.size) out[pos + i] = v.toShort()
            }
            pos += n + gap
        }
        return out
    }

    private fun play(pcm: ShortArray) {
        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            val durationMs = pcm.size * 1000L / RATE + 250L
            mainHandler.postDelayed({
                try {
                    track.stop()
                } catch (_: Exception) {
                }
                try {
                    track.release()
                } catch (_: Exception) {
                }
            }, durationMs)
        } catch (_: Exception) {
        }
    }
}
