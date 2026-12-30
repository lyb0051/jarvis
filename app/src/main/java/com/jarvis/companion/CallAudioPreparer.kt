package com.jarvis.companion

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 0.6.1 통화 녹음 '성격 카피' — 분석용 오디오 준비.
 *
 * 갤럭시 통화 녹음(m4a/aac·mp3·amr·3gp·ogg·wav)을 받아
 *  1) 앞/중간에서 최대 15분 구간만 고르고(20분 이상은 12분 구간, 20분 미만은 15분까지),
 *  2) 16kHz 모노로 디코딩·리샘플하고,
 *  3) AAC(ADTS, 48kbps)로 다시 묶어 Gemini 1회 요청에 넣을 크기(몇 MB)로 줄인다.
 * AAC 인코더를 못 쓰는 기기에서는 WAV(16kHz mono 16bit, 12MB 상한)로 대신한다.
 *
 * 원본 파일은 복사하지 않는다 — ContentResolver 스트림에서 곧바로 읽는다.
 */
object CallAudioPreparer {
    const val TARGET_RATE = 16000
    const val SHORT_FILE_MS = 30_000L
    const val LONG_FILE_MS = 20 * 60_000L          // 20분 이상 → 잘라서
    const val MAX_WINDOW_MS = 15 * 60_000L         // 최대 15분 구간
    const val LONG_WINDOW_MS = 12 * 60_000L        // 20분 이상 파일에서 쓰는 구간
    const val MAX_AAC_BYTES = 13 * 1024 * 1024     // 요청 20MB(베이스64 포함) 안쪽
    const val MAX_WAV_PCM_BYTES = 12 * 1024 * 1024 // WAV 폴백 상한(16kHz 16bit → 약 6.5분)
    const val AAC_BIT_RATE = 48_000

    data class Prepared(
        val bytes: ByteArray,
        val mime: String,
        val durationMs: Long,
        val totalDurationMs: Long,
        val windowStartMs: Long,
        val windowMs: Long,
        val trimmed: Boolean,
        val truncated: Boolean
    )

    class AudioException(message: String) : Exception(message)

    fun durationMs(context: Context, uri: Uri): Long {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, uri)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            try {
                mmr.release()
            } catch (_: Exception) {
            }
        }
    }

    /** 녹음에서 분석할 구간을 정한다(앞쪽 기준). 20분 이상이면 앞 10% 지점에서 12분 구간. */
    fun chooseWindow(totalMs: Long): Pair<Long, Long> {
        if (totalMs <= 0L) return 0L to MAX_WINDOW_MS
        if (totalMs >= LONG_FILE_MS) {
            val windowMs = minOf(LONG_WINDOW_MS, totalMs)
            val startMs = ((totalMs * 10) / 100).coerceAtMost((totalMs - windowMs).coerceAtLeast(0L))
            return startMs to windowMs
        }
        if (totalMs > MAX_WINDOW_MS) return 0L to MAX_WINDOW_MS
        return 0L to totalMs
    }

    fun prepare(context: Context, uri: Uri): Prepared {
        val totalMs = durationMs(context, uri)
        val (startMs, windowMs) = chooseWindow(totalMs)
        val endMs = startMs + windowMs
        val trimmed = totalMs > 0L && (startMs > 0L || windowMs < totalMs)
        val isWav = looksLikeWav(context, uri)

        // 1) AAC(ADTS) — 16kHz 모노 48kbps라 15분도 5MB 남짓
        try {
            val (bytes, durMs, truncated) = runPipeline(context, uri, isWav, startMs, endMs, useAac = true)
            if (bytes.size > 2048) {
                return Prepared(
                    bytes = bytes,
                    mime = "audio/aac",
                    durationMs = durMs,
                    totalDurationMs = totalMs,
                    windowStartMs = startMs,
                    windowMs = windowMs,
                    trimmed = trimmed,
                    truncated = truncated
                )
            }
        } catch (_: Exception) {
            // 아래 WAV 폴백으로
        }

        // 2) WAV 폴백
        try {
            val (bytes, durMs, truncated) = runPipeline(context, uri, isWav, startMs, endMs, useAac = false)
            if (bytes.size <= 44) {
                throw AudioException("이 녹음에서 소리를 읽지 못했어요. 소리가 없는 파일이거나 손상됐을 수 있어요.")
            }
            return Prepared(
                bytes = bytes,
                mime = "audio/wav",
                durationMs = durMs,
                totalDurationMs = totalMs,
                windowStartMs = startMs,
                windowMs = windowMs,
                trimmed = trimmed,
                truncated = truncated
            )
        } catch (e: AudioException) {
            throw e
        } catch (_: Exception) {
            throw AudioException("이 녹음 파일의 소리를 읽지 못했어요. 다른 통화 녹음 파일로 시도해 주세요.")
        }
    }

    // ---------- 내부 구현 ----------

    private data class PipelineResult(val bytes: ByteArray, val durationMs: Long, val truncated: Boolean)

    private fun runPipeline(
        context: Context,
        uri: Uri,
        isWav: Boolean,
        startMs: Long,
        endMs: Long,
        useAac: Boolean
    ): PipelineResult {
        val sink: Sink = if (useAac) AacSink() else WavSink()
        try {
            val res = if (isWav) {
                decodeWav(context, uri, startMs, endMs, sink)
            } else {
                decodeWithCodec(context, uri, startMs, endMs, sink)
            }
            val bytes = sink.finish()
            val durMs = if (res.samples > 0) res.samples * 1000L / TARGET_RATE else (endMs - startMs)
            return PipelineResult(bytes, durMs, sink.truncated)
        } finally {
            try {
                sink.close()
            } catch (_: Exception) {
            }
        }
    }

    private data class DecodeResult(val samples: Long)

    private fun looksLikeWav(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                val head = ByteArray(12)
                val n = readFully(ins, head)
                n >= 12 &&
                    String(head, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                    String(head, 8, 4, Charsets.US_ASCII) == "WAVE"
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun decodeWithCodec(
        context: Context,
        uri: Uri,
        startMs: Long,
        endMs: Long,
        sink: Sink
    ): DecodeResult {
        val afd = context.contentResolver.openAssetFileDescriptor(uri, "r")
            ?: throw AudioException("파일을 열지 못했어요. 다시 한 번 골라 주세요.")
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) {
                throw AudioException("이 파일에는 소리가 들어 있지 않아요.")
            }
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (_: Exception) {
                throw AudioException("이 형식의 녹음($mime)은 이 폰에서 읽지 못했어요.")
            }
            try {
                try {
                    format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                } catch (_: Exception) {
                }
                codec.configure(format, null, null, 0)
                codec.start()
                extractor.selectTrack(trackIndex)
                val startUs = startMs * 1000L
                val endUs = endMs * 1000L
                if (startUs > 0L) {
                    extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                }

                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                var writer: Mono16k? = null
                var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
                var guard = 0

                while (!outputDone && guard++ < 5_000_000) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val buf = codec.getInputBuffer(inIdx)
                            val sampleTime = extractor.sampleTime
                            if (buf == null) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else if (sampleTime < 0L || sampleTime >= endUs) {
                                codec.queueInputBuffer(inIdx, 0, 0, maxOf(sampleTime, 0L), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                buf.clear()
                                val size = extractor.readSampleData(buf, 0)
                                if (size < 0) {
                                    codec.queueInputBuffer(inIdx, 0, 0, sampleTime, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    codec.queueInputBuffer(inIdx, 0, size, sampleTime, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(info, 20_000L)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFormat = codec.outputFormat
                            val rate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            val channels = maxOf(1, outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                            pcmEncoding = if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            } else {
                                AudioFormat.ENCODING_PCM_16BIT
                            }
                            writer = Mono16k(rate, channels, sink)
                        }
                        outIdx >= 0 -> {
                            val buf = codec.getOutputBuffer(outIdx)
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val tsUs = info.presentationTimeUs
                            if (buf != null && info.size > 0 && !isConfig && writer != null &&
                                tsUs >= startUs - 1_000L && tsUs < endUs
                            ) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                writer.feedBuffer(buf, pcmEncoding, info.size)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }
                        else -> {
                            // INFO_TRY_AGAIN_LATER — 계속
                        }
                    }
                }
                val w = writer ?: throw AudioException("이 녹음에서 소리를 읽지 못했어요.")
                w.finish()
                if (w.totalSamples <= 0L) {
                    throw AudioException("이 녹음 구간에 소리가 없어요.")
                }
                return DecodeResult(w.totalSamples)
            } finally {
                try {
                    codec.stop()
                } catch (_: Exception) {
                }
                try {
                    codec.release()
                } catch (_: Exception) {
                }
            }
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
            try {
                afd.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun decodeWav(
        context: Context,
        uri: Uri,
        startMs: Long,
        endMs: Long,
        sink: Sink
    ): DecodeResult {
        val ins = context.contentResolver.openInputStream(uri)
            ?: throw AudioException("파일을 열지 못했어요. 다시 한 번 골라 주세요.")
        ins.use { input ->
            val header = ByteArray(12)
            if (readFully(input, header) < 12 ||
                String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(header, 8, 4, Charsets.US_ASCII) != "WAVE"
            ) {
                throw AudioException("WAV 파일이 아니에요.")
            }
            var formatTag = 1
            var channels = 1
            var sampleRate = TARGET_RATE
            var bits = 16
            var dataBytes = -1L
            val chunkHead = ByteArray(8)
            var guard = 0
            while (guard++ < 100) {
                if (readFully(input, chunkHead) < 8) break
                val id = String(chunkHead, 0, 4, Charsets.US_ASCII)
                val size = le32(chunkHead, 4)
                if (id == "fmt ") {
                    val fmt = ByteArray(size.coerceAtMost(64L).toInt())
                    readFully(input, fmt)
                    if (size > fmt.size) skipFully(input, size - fmt.size)
                    formatTag = le16(fmt, 0)
                    channels = maxOf(1, le16(fmt, 2))
                    sampleRate = maxOf(4000, le32(fmt, 4).toInt())
                    bits = le16(fmt, 14)
                } else if (id == "data") {
                    dataBytes = size
                    break
                } else {
                    skipFully(input, size + (size and 1L))
                }
            }
            if (dataBytes <= 0L) throw AudioException("WAV 파일에 소리 데이터가 없어요.")
            if (formatTag != 1 || (bits != 16 && bits != 8)) {
                throw AudioException("이 WAV 형식은 지원하지 않아요.")
            }
            val bytesPerFrame = channels * bits / 8
            val totalFrames = dataBytes / bytesPerFrame
            val startFrame = (startMs * sampleRate / 1000L).coerceAtMost(totalFrames)
            val endFrame = minOf(totalFrames, endMs * sampleRate / 1000L)
            skipFully(input, startFrame * bytesPerFrame)

            val writer = Mono16k(sampleRate, channels, sink)
            val framesPerChunk = 2048
            val buf = ByteArray(framesPerChunk * bytesPerFrame)
            var framesRead = startFrame
            while (framesRead < endFrame) {
                val wantFrames = minOf((endFrame - framesRead), framesPerChunk.toLong()).toInt()
                val want = wantFrames * bytesPerFrame
                if (readFully(input, buf, want) < want) break
                if (bits == 16) {
                    if (channels == 1) {
                        val sb = ByteBuffer.wrap(buf, 0, want).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        while (sb.hasRemaining()) writer.feed(sb.get().toDouble())
                    } else {
                        for (f in 0 until wantFrames) {
                            var sum = 0.0
                            for (c in 0 until channels) {
                                sum += le16(buf, f * bytesPerFrame + c * 2).toShort().toDouble()
                            }
                            writer.feed(sum / channels)
                        }
                    }
                } else {
                    for (f in 0 until wantFrames) {
                        var sum = 0.0
                        for (c in 0 until channels) {
                            sum += ((buf[f * bytesPerFrame + c].toInt() and 0xFF) - 128) * 256.0
                        }
                        writer.feed(sum / channels)
                    }
                }
                framesRead += wantFrames
            }
            writer.finish()
            if (writer.totalSamples <= 0L) throw AudioException("이 녹음 구간에 소리가 없어요.")
            return DecodeResult(writer.totalSamples)
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray, length: Int = buf.size): Int {
        var off = 0
        while (off < length) {
            val n = input.read(buf, off, length - off)
            if (n < 0) break
            off += n
        }
        return off
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else {
                if (input.read() < 0) break
                left--
            }
        }
    }

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    // ---------- 16kHz 모노 PCM 쓰기 ----------

    private interface Sink {
        val truncated: Boolean
        fun write(pcm16le: ByteArray, offset: Int, length: Int)
        fun finish(): ByteArray
        fun close()
    }

    /** AAC-LC(ADTS) 16kHz 모노 인코더 싱크. */
    private class AacSink : Sink {
        private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        private val out = ByteArrayOutputStream(256 * 1024)
        private val info = MediaCodec.BufferInfo()
        private var ptsUs = 0L
        private var sampleRate = TARGET_RATE
        private var channelCount = 1
        private var aacProfile = MediaCodecInfo.CodecProfileLevel.AACObjectLC

        override var truncated: Boolean = false

        init {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, TARGET_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AAC_BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        }

        override fun write(pcm16le: ByteArray, offset: Int, length: Int) {
            var off = offset
            var remaining = length
            while (remaining > 0) {
                val inIdx = codec.dequeueInputBuffer(20_000L)
                if (inIdx >= 0) {
                    val buf = codec.getInputBuffer(inIdx)
                    if (buf != null) {
                        buf.clear()
                        val n = minOf(remaining, buf.capacity())
                        buf.put(pcm16le, off, n)
                        val frames = n / 2
                        codec.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                        ptsUs += frames * 1_000_000L / TARGET_RATE
                        off += n
                        remaining -= n
                    }
                }
                drainAvailable(0L)
            }
        }

        private fun drainAvailable(timeoutUs: Long) {
            var first = true
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(info, if (first) timeoutUs else 0L)
                first = false
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channelCount = maxOf(1, f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                    if (f.containsKey(MediaFormat.KEY_AAC_PROFILE)) {
                        aacProfile = f.getInteger(MediaFormat.KEY_AAC_PROFILE)
                    }
                    continue
                }
                if (outIdx < 0) break
                val buf = codec.getOutputBuffer(outIdx)
                val size = info.size
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (buf != null && size > 0 && !isConfig) {
                    val data = ByteArray(size)
                    buf.position(info.offset)
                    buf.get(data, 0, size)
                    appendAdts(data)
                }
                codec.releaseOutputBuffer(outIdx, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        }

        private fun appendAdts(frame: ByteArray) {
            if (out.size() + frame.size + 7 > MAX_AAC_BYTES) {
                truncated = true
                return
            }
            val freqIdx = when (sampleRate) {
                96000 -> 0
                88200 -> 1
                64000 -> 2
                48000 -> 3
                44100 -> 4
                32000 -> 5
                24000 -> 6
                22050 -> 7
                16000 -> 8
                12000 -> 9
                11025 -> 10
                8000 -> 11
                7350 -> 12
                else -> 8
            }
            val chanCfg = if (channelCount >= 2) 2 else 1
            val profileBits = ((aacProfile - 1) and 0x03).let { if (it == 0) 1 else it }
            val frameLen = 7 + frame.size
            val h = ByteArray(7)
            h[0] = 0xFF.toByte()
            h[1] = 0xF1.toByte()
            h[2] = ((profileBits shl 6) or (freqIdx shl 2) or (chanCfg shr 2)).toByte()
            h[3] = (((chanCfg and 3) shl 6) or ((frameLen shr 11) and 0x03)).toByte()
            h[4] = ((frameLen shr 3) and 0xFF).toByte()
            h[5] = (((frameLen and 7) shl 5) or 0x1F).toByte()
            h[6] = 0xFC.toByte()
            out.write(h)
            out.write(frame)
        }

        override fun finish(): ByteArray {
            try {
                val inIdx = codec.dequeueInputBuffer(50_000L)
                if (inIdx >= 0) {
                    codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                var guard = 0
                while (guard++ < 2000) {
                    val outIdx = codec.dequeueOutputBuffer(info, 20_000L)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                    if (outIdx < 0) continue
                    val buf = codec.getOutputBuffer(outIdx)
                    val size = info.size
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (buf != null && size > 0 && !isConfig) {
                        val data = ByteArray(size)
                        buf.position(info.offset)
                        buf.get(data, 0, size)
                        appendAdts(data)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            } finally {
                close()
            }
            return out.toByteArray()
        }

        override fun close() {
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            try {
                codec.release()
            } catch (_: Exception) {
            }
        }
    }

    /** AAC 인코더를 못 쓸 때 쓰는 WAV(16kHz mono 16bit) 싱크. */
    private class WavSink : Sink {
        private val pcm = ByteArrayOutputStream(1024 * 1024)

        override var truncated: Boolean = false

        override fun write(pcm16le: ByteArray, offset: Int, length: Int) {
            val room = MAX_WAV_PCM_BYTES - pcm.size()
            if (room <= 0) {
                truncated = true
                return
            }
            if (length > room) {
                pcm.write(pcm16le, offset, room)
                truncated = true
            } else {
                pcm.write(pcm16le, offset, length)
            }
        }

        override fun finish(): ByteArray {
            val data = pcm.toByteArray()
            val head = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            head.put("RIFF".toByteArray(Charsets.US_ASCII))
            head.putInt(36 + data.size)
            head.put("WAVE".toByteArray(Charsets.US_ASCII))
            head.put("fmt ".toByteArray(Charsets.US_ASCII))
            head.putInt(16)
            head.putShort(1)
            head.putShort(1)
            head.putInt(TARGET_RATE)
            head.putInt(TARGET_RATE * 2)
            head.putShort(2)
            head.putShort(16)
            head.put("data".toByteArray(Charsets.US_ASCII))
            head.putInt(data.size)
            val res = ByteArray(44 + data.size)
            System.arraycopy(head.array(), 0, res, 0, 44)
            System.arraycopy(data, 0, res, 44, data.size)
            return res
        }

        override fun close() {
        }
    }

    /**
     * 디코더가 준 PCM(여러 채널·다양한 샘플레이트·8/16bit/float)을
     * 모노 16kHz 16bit LE로 바꿔 싱크에 흘려보낸다.
     */
    private class Mono16k(
        private val srcRate: Int,
        private val channels: Int,
        private val sink: Sink
    ) {
        private val out = ByteArrayOutputStream(32768)
        private val downsample = srcRate > TARGET_RATE
        private val ratioDown = if (srcRate > TARGET_RATE) TARGET_RATE.toDouble() / srcRate.toDouble() else 1.0
        private val ratioUp = if (srcRate < TARGET_RATE) srcRate.toDouble() / TARGET_RATE.toDouble() else 1.0

        private var acc = 0.0
        private var accCount = 0
        private var phase = 0.0

        private var prev = 0.0
        private var hasPrev = false
        private var outPos = 0.0
        private var inIdx = 0L

        var totalSamples: Long = 0L
            private set

        fun feed(sample: Double) {
            when {
                srcRate == TARGET_RATE -> emit(sample)
                downsample -> {
                    acc += sample
                    accCount++
                    phase += ratioDown
                    if (phase >= 1.0) {
                        emit(acc / accCount)
                        phase -= 1.0
                        acc = 0.0
                        accCount = 0
                    }
                }
                else -> {
                    if (!hasPrev) {
                        prev = sample
                        hasPrev = true
                        inIdx = 1L
                        return
                    }
                    while (outPos <= inIdx.toDouble()) {
                        val frac = (outPos - (inIdx - 1).toDouble()).coerceIn(0.0, 1.0)
                        emit(prev + (sample - prev) * frac)
                        outPos += ratioUp
                    }
                    prev = sample
                    inIdx++
                }
            }
        }

        private fun emit(value: Double) {
            val s = value.coerceIn(-32768.0, 32767.0).toInt()
            out.write(s and 0xFF)
            out.write((s shr 8) and 0xFF)
            totalSamples++
            if (out.size() >= 32768) flushChunk()
        }

        private fun flushChunk() {
            if (out.size() == 0) return
            val bytes = out.toByteArray()
            out.reset()
            sink.write(bytes, 0, bytes.size)
        }

        fun feedBuffer(buf: ByteBuffer, encoding: Int, size: Int) {
            val list = buf.order(ByteOrder.LITTLE_ENDIAN)
            when (encoding) {
                AudioFormat.ENCODING_PCM_FLOAT -> {
                    val fb = list.asFloatBuffer()
                    val frames = fb.remaining() / channels
                    if (channels == 1) {
                        for (i in 0 until frames) feed(fb.get().toDouble() * 32767.0)
                    } else {
                        for (f in 0 until frames) {
                            var sum = 0.0
                            for (c in 0 until channels) sum += fb.get().toDouble()
                            feed((sum / channels) * 32767.0)
                        }
                    }
                }
                AudioFormat.ENCODING_PCM_8BIT -> {
                    val frames = list.remaining() / channels
                    for (f in 0 until frames) {
                        var sum = 0.0
                        for (c in 0 until channels) sum += ((list.get().toInt() and 0xFF) - 128) * 256.0
                        feed(sum / channels)
                    }
                }
                else -> {
                    val sb = list.asShortBuffer()
                    val frames = sb.remaining() / channels
                    if (channels == 1) {
                        for (i in 0 until frames) feed(sb.get().toDouble())
                    } else {
                        for (f in 0 until frames) {
                            var sum = 0.0
                            for (c in 0 until channels) sum += sb.get().toDouble()
                            feed(sum / channels)
                        }
                    }
                }
            }
        }

        fun finish() {
            flushChunk()
        }
    }
}
