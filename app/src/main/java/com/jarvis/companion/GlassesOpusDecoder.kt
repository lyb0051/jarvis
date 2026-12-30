package com.jarvis.companion

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 안경 0x59(GPT_UPLOAD) 스트림의 40바이트 원시 Opus 패킷(16kHz 모노, 20ms)을 안드로이드 기본 Opus 디코더
 * (MediaCodec "audio/opus", Android 5.0+에 존재)로 PCM16LE 16kHz 모노로 푼다.
 *
 *  · 2026-12-30: 절전 대기 중 폰 마이크를 끈 상태에서 안경 마이크 스트림의 '사진 찍어'를 알아듣기 위해 추가.
 *  · 디코더에는 OpusHead(csd-0)·pre-skip(csd-1)·seek pre-roll(csd-2)을 코덱 설정으로 넘긴다.
 *  · 기기에 따라 출력 샘플레이트가 48kHz로 나오므로 실제 출력 레이트를 읽어 16kHz로 정수배 상자 필터 다운샘플한다.
 *  · 한 인스턴스는 한 스레드에서만 쓴다(MediaCodec은 스레드 안전하지 않음).
 */
class GlassesOpusDecoder {

    private var codec: MediaCodec? = null
    private var outputRate = TARGET_SAMPLE_RATE
    private var outputChannels = 1
    private var presentationUs = 0L

    /** 디코더를 준비한다. 기기에 Opus 디코더가 없거나 실패하면 false. */
    fun start(): Boolean {
        release()
        return try {
            val format = MediaFormat.createAudioFormat(MIME_TYPE, TARGET_SAMPLE_RATE, 1).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(opusHead()))
                setByteBuffer("csd-1", ByteBuffer.wrap(longLe(PRE_SKIP_NS)))
                setByteBuffer("csd-2", ByteBuffer.wrap(longLe(SEEK_PRE_ROLL_NS)))
            }
            codec = MediaCodec.createDecoderByType(MIME_TYPE).apply {
                configure(format, null, null, 0)
                start()
            }
            presentationUs = 0L
            outputRate = TARGET_SAMPLE_RATE
            outputChannels = 1
            true
        } catch (_: Exception) {
            release()
            false
        }
    }

    /** Opus 패킷 하나를 넣고 이번에 나온 PCM(16kHz 모노 PCM16LE)을 돌려준다. 없으면 빈 배열. */
    fun decode(packet: ByteArray): ByteArray {
        val decoder = codec ?: return ByteArray(0)
        val out = ByteArrayOutputStream()
        var queued = false
        var attempts = 0
        while (!queued && attempts++ < MAX_QUEUE_ATTEMPTS) {
            val index = try {
                decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
            } catch (_: Exception) {
                -1
            }
            if (index >= 0) {
                try {
                    decoder.getInputBuffer(index)?.apply {
                        clear()
                        put(packet)
                    }
                    decoder.queueInputBuffer(index, 0, packet.size, presentationUs, 0)
                    presentationUs += FRAME_US
                    queued = true
                } catch (_: Exception) {
                }
            }
            drain(decoder, out)
        }
        return toTarget(out.toByteArray())
    }

    fun release() {
        val decoder = codec ?: return
        codec = null
        try {
            decoder.stop()
        } catch (_: Exception) {
        }
        try {
            decoder.release()
        } catch (_: Exception) {
        }
    }

    private fun drain(decoder: MediaCodec, out: ByteArrayOutputStream) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = try {
                decoder.dequeueOutputBuffer(info, 0)
            } catch (_: Exception) {
                -1
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                try {
                    val actual = decoder.outputFormat
                    outputRate = actual.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    outputChannels = actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } catch (_: Exception) {
                }
                continue
            }
            if (index < 0) return
            if (info.size > 0) {
                try {
                    val buffer = decoder.getOutputBuffer(index)
                    if (buffer != null) {
                        val chunk = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.get(chunk)
                        out.write(chunk, 0, chunk.size)
                    }
                } catch (_: Exception) {
                }
            }
            try {
                decoder.releaseOutputBuffer(index, false)
            } catch (_: Exception) {
            }
        }
    }

    /** 디코더 출력이 16kHz 모노가 아니면 정수배 상자 필터로 줄이고 채널을 합친다. */
    private fun toTarget(pcm: ByteArray): ByteArray {
        if (pcm.isEmpty()) return pcm
        val factor = if (outputRate > 0 && outputRate % TARGET_SAMPLE_RATE == 0) outputRate / TARGET_SAMPLE_RATE else 1
        val channels = outputChannels.coerceAtLeast(1)
        if (factor == 1 && channels == 1) return pcm
        val input = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val group = factor * channels
        if (group <= 0) return ByteArray(0)
        val output = ByteBuffer.allocate(input.remaining() / group * 2).order(ByteOrder.LITTLE_ENDIAN)
        while (input.remaining() >= group) {
            var sum = 0
            repeat(group) { sum += input.get().toInt() }
            output.putShort((sum / group).toShort())
        }
        return output.array()
    }

    companion object {
        const val TARGET_SAMPLE_RATE = 16_000
        private const val MIME_TYPE = "audio/opus"
        private const val FRAME_US = 20_000L
        private const val DEQUEUE_TIMEOUT_US = 5_000L
        private const val MAX_QUEUE_ATTEMPTS = 50
        private const val PRE_SKIP_NS = 0L
        private const val SEEK_PRE_ROLL_NS = 80_000_000L

        /** RFC 7845 식별 헤더: 버전 1, 모노, 16kHz 입력, 매핑 패밀리 0. */
        private fun opusHead(): ByteArray = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII))
            put(1)
            put(1)
            putShort(0)
            putInt(TARGET_SAMPLE_RATE)
            putShort(0)
            put(0)
        }.array()

        private fun longLe(value: Long): ByteArray =
            ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
    }
}
