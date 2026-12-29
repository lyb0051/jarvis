package com.jarvis.pikra

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 피크라 실시간 통역(통역 탭) — 마이크로 주변 말소리를 받아 Gemini Live Translate로 번역하고
 * 번역된 소리를 폰 스피커(또는 연결된 블루투스·안경)로 바로 읽어 준다.
 *
 * · 듣는 언어(원어)는 기본 '자동 감지'(모델이 알아서 캐치), 사용자가 고르면 그 언어로만 지시한다.
 * · 번역할 언어(도착 언어)만 고르면 된다 — 기본 한국어.
 * · 받아쓴 원문·번역문 텍스트는 저장하지 않는다(오디오만 주고받는다).
 * · 통역 중에는 피크라 호출어 듣기를 잠시 멈춘다(같은 마이크) — [PikraService.interpPause]/[interpResume].
 *
 * 2026-12-26 통역 무음(전송 영구 정지) 원인 수정:
 *  · `gemini-4-live-translate`는 말이 없어도 초당 4조각(12,000B = 0.25초, 24kHz s16le)의 **무음 패딩 PCM**을 계속 내려보낸다
 *    (실측 `translate_out_en.pcm`: 111조각 중 101조각이 RMS<30 순수 무음).
 *  · 이전 코드는 무음 조각까지 write한 뒤 `lastAudioWrittenAt`을 갱신하고, `isPlayingBack()`이
 *    '큐에 뭐라도 있거나 최근 400ms 안에 write했으면 true'라서 말이 없을 때도 마이크 전송이 첫 몇 초 뒤 영구 차단됐다.
 *  · 이제 `lastAudioWrittenAt`은 **실제 번역 음성(outRms >= OUT_SPEECH_RMS)** 일 때만 갱신하고, 에코 가드는
 *    **폰 스피커 출력일 때만 · 실제 음성 재생 중 + 짧은 테일 · 최대 상한**으로 제한한다.
 *    안경·블루투스·유선 출력은 에코가 거의 없어 풀 전송(차단 없음), 무음 수신 중에는 항상 100% 전송.
 *
 * 2026-12-26 통역 에코 반복 수정 (실기 제보: "번역후 들리는게 끝났을때 마지막 문장 반복하네"):
 *  · 스피커로 번역 음성이 나오는 동안 마이크가 다시 열리면 그 소리가 마이크로 되돌아가 모델이 자기 말을
 *    다시 번역해 마지막 문장을 반복한다(실서버 실측: 자기 번역 음성 x4 → `"오늘 날씨가 정말 날씨가 오늘 정말…"`).
 *  · 그래서 실제 번역 음성이 나오는 동안의 에코 가드 상한을 1.2초 → **6초(OUT_ECHO_GUARD_MAX_MS)**,
 *    재생이 끝난 뒤 테일을 200ms → **450ms(OUT_ECHO_TAIL_MS)** 로 늘려 문장 끝이 스피커에서 나오는 동안
 *    마이크를 닫아 둔다(6초 상한과 400ms 발화 간격으로 연속 발화에서도 영구 차단되지 않는다).
 *  · AudioRecord 세션에 `AcousticEchoCanceler` · `NoiseSuppressor` 를 지원 시 부착 시도(실패해도 통역은 계속).
 *    결과는 `[통역 로그]`에 `AEC=켜짐/미지원 · NS=켜짐/미지원`으로 남긴다.
 *
 * 2026-12-26 무음 수정·진단:
 *  · [start]는 호출어 서비스에 '마이크 놓기'를 요청한 뒤, PikraService가 stopCapture()+destroySpeechRecognizer()를
 *    **완전히 끝내고 [PikraState.interpWakeReleasedAt]을 남길 때까지** 기다렸다가 AudioRecord를 연다(최대 1.5초).
 *    (이전엔 비동기 요청 직후 바로 마이크를 열어, 안드로이드 16에서 호출어 AudioRecord가 아직 잡고 있는 동안
 *     연 통역 AudioRecord가 무음(0)으로 들어가는 경쟁 상태가 있었다.)
 *  · `[통역 로그]` 지표를 PikraDiag와 통역 탭 하단 한 줄에 바로 보인다:
 *    setupComplete/재연결/오류(키 마스킹), 마이크 routedDevice·AudioManager.mode·최근/최대 RMS·전송 청크 수,
 *    수신 오디오 조각/바이트·피크라 소리 크기 %·AudioTrack.write() 반환값/실패 수·출력 장치·STREAM_MUSIC 볼륨.
 *  · 받아쓴 원문·번역문 텍스트는 절대 저장·로그하지 않는다.
 *  · AudioRecord.read() 오류(<=0)·AudioTrack.write() 실패·STREAM_MUSIC 볼륨 0·track.play() 실패를 점검·기록한다.
 */
object PikraInterpreter {

    const val SOURCE_AUTO = "auto"
    const val TARGET_DEFAULT = "ko"

    data class InterpLang(
        val code: String,
        val label: String,
        /** 번역 API(translationConfig.targetLanguageCode)에 넣는 BCP-47 코드. */
        val bcp47: String,
        /** systemInstruction에 넣는 영어 이름. */
        val englishName: String
    )

    val languages: List<InterpLang> = listOf(
        InterpLang("ko", "한국어", "ko", "Korean"),
        InterpLang("en", "English", "en", "English"),
        InterpLang("zh", "中文", "zh-Hans", "Chinese"),
        InterpLang("ja", "日本語", "ja", "Japanese"),
        InterpLang("es", "Español", "es", "Spanish"),
        InterpLang("fr", "Français", "fr", "French"),
        InterpLang("de", "Deutsch", "de", "German")
    )

    fun language(code: String): InterpLang = languages.firstOrNull { it.code == code } ?: languages[0]

    fun sourceLabel(context: Context): String {
        val code = PikraState.getInterpSourceCode(context)
        return if (code == SOURCE_AUTO) "자동 감지" else language(code).label
    }

    fun targetLabel(context: Context): String = language(PikraState.getInterpTargetCode(context)).label

    @Volatile var running: Boolean = false

    @Volatile var ready: Boolean = false

    @Volatile var statusText: String = "꺼짐"

    @Volatile var lastError: String = ""

    @Volatile var lastNote: String = ""

    // ---- [통역 로그] 진단 지표 (받아쓴 원문·번역문 텍스트는 절대 저장하지 않는다) ----
    @Volatile var micReleaseMs: Long = -1L
    @Volatile var micRoutedText: String = "-"
    @Volatile var audioModeAtStart: String = "-"
    @Volatile var musicVolumeText: String = "-"
    @Volatile var rmsNow: Double = 0.0
    @Volatile var rmsMax: Double = 0.0
    @Volatile var sentChunks: Int = 0
    @Volatile var sendFails: Int = 0
    @Volatile var recvChunks: Int = 0
    @Volatile var recvBytes: Long = 0L
    @Volatile var recvSpeechChunks: Int = 0
    @Volatile var outRmsMax: Double = 0.0
    @Volatile var outRmsLast: Double = 0.0
    @Volatile var playedChunks: Int = 0
    @Volatile var writeOk: Int = 0
    @Volatile var writeFail: Int = 0
    @Volatile var writeLast: Int = 0
    @Volatile var outRoutedText: String = "-"
    /** 하드웨어/플랫폼 에코 캔슬러·노이즈 서프레서 부착 결과 (`AEC=켜짐 · NS=미지원` 등). */
    @Volatile var echoCancelText: String = "-"
    @Volatile var soundVolumePercent: Int = 100
    @Volatile var setupComplete: Boolean = false
    @Volatile var reconnectCount: Int = 0
    @Volatile var lastServerError: String = ""
    @Volatile var readErrors: Int = 0
    @Volatile var skippedNotReady: Int = 0
    @Volatile var skippedPlaying: Int = 0
    @Volatile var micStartOk: Boolean = false
    @Volatile var trackPlayOk: Boolean = false

    private val logLines = ArrayDeque<String>()
    private fun appendLog(line: String) {
        val stamped = "${SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())} $line"
        synchronized(logLines) {
            logLines.addLast(stamped)
            while (logLines.size > 80) logLines.removeFirst()
        }
    }

    fun logSnapshot(): List<String> = synchronized(logLines) { logLines.toList() }

    private fun resetStats() {
        micReleaseMs = -1L
        micRoutedText = "-"
        audioModeAtStart = "-"
        musicVolumeText = "-"
        rmsNow = 0.0
        rmsMax = 0.0
        sentChunks = 0
        sendFails = 0
        recvChunks = 0
        recvBytes = 0L
        recvSpeechChunks = 0
        outRmsMax = 0.0
        outRmsLast = 0.0
        playedChunks = 0
        writeOk = 0
        writeFail = 0
        writeLast = 0
        outRoutedText = "-"
        echoCancelText = "-"
        soundVolumePercent = 100
        setupComplete = false
        reconnectCount = 0
        lastServerError = ""
        readErrors = 0
        skippedNotReady = 0
        skippedPlaying = 0
        micStartOk = false
        trackPlayOk = false
    }

    /** 통역 탭 하단에 보이는 짧은 한 줄 지표(토글 없음 · 토스 디자인 유지). */
    fun oneLineDiag(): String {
        if (!running) {
            return "지금 꺼짐 · 마지막: setup ${if (setupComplete) "완료" else "없음"} · " +
                "전송 $sentChunks · 수신 ${recvChunks}조각/${recvBytes / 1024}KB · " +
                "음성수신 $recvSpeechChunks/$recvChunks · 출력RMS 최대 ${outRmsMax.toInt()} · " +
                "오류 ${lastServerError.ifBlank { lastError }.ifBlank { "-" }.take(40)}"
        }
        return "마이크 $micRoutedText · mode $audioModeAtStart · RMS ${rmsNow.toInt()}/${rmsMax.toInt()} · " +
            "전송 $sentChunks${if (sendFails > 0) "(실패 $sendFails)" else ""} · " +
            "수신 ${recvChunks}조각/${recvBytes / 1024}KB · 음성수신 $recvSpeechChunks/$recvChunks · 출력RMS 최대 ${outRmsMax.toInt()} · " +
            "출력 $soundVolumePercent% (write ${writeOk}성공/${writeFail}실패 · ${outRoutedText}) · " +
            "setup ${if (setupComplete) "완료" else "대기"} · 오류 ${lastServerError.ifBlank { "-" }.take(40)}"
    }

    /** 진단 로그 한 줄. */
    fun diagLine(context: Context): String {
        val settings = "듣는 언어=${sourceLabel(context)} → 번역할 언어=${targetLabel(context)}"
        val state = if (running) "듣는 중" else "꺼짐"
        val detail = "setup=${if (setupComplete) "✓" else "✗"}·재연결=${reconnectCount}회·" +
            "마이크=$micRoutedText·해제대기=${if (micReleaseMs >= 0) "${micReleaseMs}ms" else "타임아웃"}·" +
            "mode=$audioModeAtStart·RMS=${rmsNow.toInt()}/${rmsMax.toInt()}·" +
            "전송=$sentChunks(실패 $sendFails·미준비 $skippedNotReady·재생중 $skippedPlaying)·" +
            "수신=${recvChunks}조각/${recvBytes}B·음성수신=$recvSpeechChunks/전체$recvChunks·출력RMS=최대${outRmsMax.toInt()}·" +
            "에코가드=${if (outputIsSpeaker()) "스피커(최대 ${OUT_ECHO_GUARD_MAX_MS}ms·테일 ${OUT_ECHO_TAIL_MS}ms)" else "외부출력(풀전송)"}·" +
            "에코억제($echoCancelText)·" +
            "write=${writeOk}/${writeFail}(마지막 $writeLast)·" +
            "출력=$outRoutedText·소리크기=${soundVolumePercent}%·STREAM_MUSIC=$musicVolumeText" +
            (if (lastServerError.isNotBlank()) "·최근오류=${lastServerError.take(120)}" else "") +
            (if (lastError.isNotBlank()) "·오류=${lastError.take(120)}" else "")
        return "$state · $settings · $detail"
    }

    private const val SAMPLE_RATE = 16000
    private const val CHUNK_SAMPLES = 1600 // 100ms @16kHz
    private const val CHUNK_BYTES = CHUNK_SAMPLES * 2

    /** 호출어 마이크가 완전히 닫혔다고 알려 올 때까지 기다리는 최대 시간. */
    private const val WAKE_RELEASE_TIMEOUT_MS = 1_500L

    // ---- 2026-12-26 통역 무음(전송 영구 정지) 수정 상수 ----
    /** 수신 24kHz PCM 조각을 '실제 번역 음성'으로 볼 최소 RMS(실측: 무음 패딩 < 30, 실제 말소리 1594~4906). */
    const val OUT_SPEECH_RMS = 150.0
    /** 마지막 실제 음성 조각을 쓴 뒤에도 에코 가드를 유지하는 테일(스피커 출력일 때만). 200ms → 450ms(2026-12-26). */
    private const val OUT_ECHO_TAIL_MS = 450L
    /** 스피커 출력이라도 실제 음성이 이 시간을 넘겨 계속되면 마이크를 다시 통과시킨다(영구 차단 방지). 1.2초 → 6초(2026-12-26). */
    private const val OUT_ECHO_GUARD_MAX_MS = 6_000L
    /** 이 간격 이상 음성이 끊기면 다음 음성은 새 발화(새 보호 시간)로 본다. */
    private const val SPEECH_BURST_GAP_MS = 400L

    @Volatile private var appContext: Context? = null
    private var client: GeminiLiveTranslateClient? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private val captureFlag = AtomicBoolean(false)

    /** 수신 조각 하나(24kHz s16le PCM + 그 조각의 RMS). 무음 패딩과 실제 번역 음성을 구분한다. */
    private class OutChunk(val pcm: ByteArray, val rms: Double)

    private val audioQueue = LinkedBlockingQueue<OutChunk>()
    /** 실제 번역 음성(outRms >= OUT_SPEECH_RMS) 조각을 마지막으로 쓴 시각. 무음 패딩은 갱신하지 않는다. */
    @Volatile private var lastAudioWrittenAt: Long = 0L
    /** 지금 실제 번역 음성 조각을 쓰고 있는 중인지(무음 패딩은 false). */
    @Volatile private var playingRealSpeech: Boolean = false
    /** 현재 음성 묶음이 시작된 시각(보호 시간 상한 계산용). */
    @Volatile private var speechBurstStartAt: Long = 0L
    /** 마지막 실제 음성 조각 쓰기가 끝난 시각(묶음 끊김 판정용). */
    @Volatile private var lastSpeechPlayedAt: Long = 0L
    /** 마지막으로 확인한 출력 장치 type(AudioDeviceInfo.TYPE_*, -1 = 아직 모름). */
    @Volatile private var outDeviceType: Int = -1
    /** 직전 수신 조각이 실제 음성이었는지(로그 전환용). */
    @Volatile private var lastOutWasSpeech: Boolean = false
    @Volatile private var interrupted: Boolean = false
    /** AudioRecord 세션에 붙인 하드웨어/플랫폼 에코 캔슬러·노이즈 서프레서. stop()·마이크 재열기 때 반드시 release(). */
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var noiseSuppressor: NoiseSuppressor? = null
    private var pauseWakeRequested = false
    @Volatile private var startGeneration: Int = 0

    /** 통역 시작. 키·마이크 권한이 없으면 [lastError]를 남기고 false. 실제 마이크·연결 준비는 작업 스래드에서 한다. */
    fun start(context: Context): Boolean {
        if (running) return true
        val ctx = context.applicationContext
        appContext = ctx
        val key = PikraState.getGeminiApiKey(ctx)
        if (key.isEmpty()) {
            lastError = "설정에서 Gemini API 키를 먼저 넣어 주세요"
            statusText = lastError
            return false
        }
        if (!PikraPerms.hasMic(ctx)) {
            lastError = "마이크 권한이 필요해요"
            statusText = lastError
            return false
        }
        lastError = ""
        lastNote = ""
        interrupted = false
        ready = false
        resetStats()
        running = true
        val gen = ++startGeneration
        val needReleaseWait = PikraState.isListening || PikraState.isPowerSaveStandby
        statusText = if (needReleaseWait) "호출어 마이크를 놓는 중…" else "연결 준비 중…"
        appendLog("통역 시작 요청 (호출어 듣기=${if (needReleaseWait) "켜짐 → 마이크 해제 대기" else "꺼짐"})")

        // 호출어 듣기 서비스가 돌고 있으면 같은 마이크를 쓰므로 잠시 멈추고, 완전히 닫힐 때까지 기다린다.
        if (needReleaseWait) {
            pauseWakeRequested = true
            PikraState.interpPauseRequestedAt = System.currentTimeMillis()
            PikraState.interpWakeReleasedAt = 0L
            try {
                PikraService.interpPause(ctx)
            } catch (_: Exception) {
            }
        }
        Thread({ startInternal(ctx, gen, key, needReleaseWait) }, "pikra-interp-start").start()
        return true
    }

    private fun startInternal(ctx: Context, gen: Int, key: String, waitWakeRelease: Boolean) {
        try {
            // ---- 1) 호출어 마이크가 완전히 닫혔는지 확인 ----
            if (waitWakeRelease) {
                val reqAt = PikraState.interpPauseRequestedAt
                val deadline = System.currentTimeMillis() + WAKE_RELEASE_TIMEOUT_MS
                var released = false
                while (running && gen == startGeneration && System.currentTimeMillis() < deadline) {
                    val at = PikraState.interpWakeReleasedAt
                    if (at >= reqAt && at > 0L) {
                        released = true
                        break
                    }
                    try {
                        Thread.sleep(30L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                micReleaseMs = if (released) System.currentTimeMillis() - reqAt else -1L
                appendLog(
                    if (released) "호출어 마이크 완전 해제 확인(${micReleaseMs}ms) — 통역 마이크를 연다"
                    else "호출어 마이크 해제 신호 없음(타임아웃 ${WAKE_RELEASE_TIMEOUT_MS}ms) — 그대로 마이크를 연다"
                )
                if (!running || gen != startGeneration) return
                try {
                    Thread.sleep(80L)
                } catch (_: InterruptedException) {
                    return
                }
            } else {
                micReleaseMs = 0L
                appendLog("호출어 듣기 꺼짐 — 바로 통역 마이크를 연다")
                try {
                    Thread.sleep(150L)
                } catch (_: InterruptedException) {
                    return
                }
            }
            if (!running || gen != startGeneration) return

            // ---- 2) 오디오 상태 기록 (AudioManager.mode·STREAM_MUSIC 볼륨 0 여부) ----
            recordAudioState(ctx)

            val sourceCode = PikraState.getInterpSourceCode(ctx)
            val source = if (sourceCode == SOURCE_AUTO) null else language(sourceCode)
            val target = language(PikraState.getInterpTargetCode(ctx))
            val instruction = GeminiLiveTranslateClient.sourceInstructionFor(
                sourceCode,
                source?.englishName ?: "",
                target.englishName
            )
            appendLog("설정: 듣는 언어=${if (source == null) "자동 감지" else source.label} → ${target.label}")

            // ---- 3) 오디오 출력(AudioTrack 24kHz) ----
            val track = createPlaybackTrack()
            if (track == null) {
                failStart(ctx, "소리 출력(AudioTrack)을 열지 못했어요", gen)
                return
            }
            audioTrack = track
            trackPlayOk = try {
                track.play()
                true
            } catch (e: Exception) {
                appendLog("AudioTrack.play() 예외: ${e.javaClass.simpleName}")
                false
            }
            if (!trackPlayOk) {
                appendLog("AudioTrack.play() 실패 — state=${track.state} playState=${track.playState}")
            } else {
                appendLog("AudioTrack(MODE_STREAM 24k) 재생 시작 · state=${track.state} playState=${track.playState}")
            }

            // ---- 4) 오디오 입력(AudioRecord 16kHz) ----
            val record = createCaptureRecord(ctx)
            if (record == null) {
                try {
                    track.stop()
                    track.release()
                } catch (_: Exception) {
                }
                audioTrack = null
                failStart(ctx, "마이크를 열지 못했어요", gen)
                return
            }
            audioRecord = record
            try {
                record.startRecording()
            } catch (e: Exception) {
                try {
                    record.release()
                } catch (_: Exception) {
                }
                audioRecord = null
                try {
                    track.stop()
                    track.release()
                } catch (_: Exception) {
                }
                audioTrack = null
                failStart(ctx, "마이크를 시작하지 못했어요 (${e.javaClass.simpleName})", gen)
                return
            }
            micStartOk = record.recordingState == AudioRecord.RECORDSTATE_RECORDING
            appendLog("AudioRecord 시작 · recordingState=${record.recordingState} (RECORDING=${AudioRecord.RECORDSTATE_RECORDING}) · routed=$micRoutedText")

            // ---- 5) Gemini Live Translate 클라이언트 + 캡처·재생 스래드 ----
            val c = GeminiLiveTranslateClient(key, target.bcp47, instruction, listener)
            client = c
            ready = false
            setupComplete = false
            statusText = "연결 중…"
            captureFlag.set(true)
            audioQueue.clear()
            lastAudioWrittenAt = 0L
            playingRealSpeech = false
            speechBurstStartAt = 0L
            lastSpeechPlayedAt = 0L
            outDeviceType = -1
            lastOutWasSpeech = false
            c.start()
            captureThread = Thread({ captureLoop(record) }, "pikra-interp-mic").apply {
                priority = Thread.NORM_PRIORITY + 2
                start()
            }
            playbackThread = Thread({ playbackLoop(track) }, "pikra-interp-out").apply {
                priority = Thread.NORM_PRIORITY + 1
                start()
            }
            appendLog("통역 대기 시작 — WebSocket 연결·캡처·재생 스래드 시작")
        } catch (e: Exception) {
            appendLog("시작 예외: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
            if (gen == startGeneration) {
                failStart(ctx, "통역을 시작하지 못했어요 (${e.javaClass.simpleName})", gen)
            }
        }
    }

    private fun failStart(ctx: Context, message: String, gen: Int) {
        if (gen != startGeneration) return
        lastError = message
        statusText = message
        running = false
        ready = false
        captureFlag.set(false)
        appendLog("시작 실패: $message")
        resumeWakeIfNeeded(ctx)
    }

    private fun recordAudioState(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioModeAtStart = when (am.mode) {
                AudioManager.MODE_NORMAL -> "NORMAL(0)"
                AudioManager.MODE_RINGTONE -> "RINGTONE(1)"
                AudioManager.MODE_IN_CALL -> "IN_CALL(2)"
                AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION(3)"
                else -> "mode=${am.mode}"
            }
            @Suppress("DEPRECATION")
            val mute = am.isStreamMute(AudioManager.STREAM_MUSIC)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            musicVolumeText = "$cur/$max" + (if (mute) "(음소거)" else "")
            if (cur <= 0 || mute) {
                appendLog("주의: STREAM_MUSIC 볼륨이 0(또는 음소거) — 통역 소리가 들리지 않을 수 있어요 ($musicVolumeText)")
            }
        } catch (_: Exception) {
            audioModeAtStart = "-"
            musicVolumeText = "-"
        }
        appendLog("시작 시 오디오: mode=$audioModeAtStart · STREAM_MUSIC=$musicVolumeText")
    }

    /** 통역 중지 — 스트림·마이크·출력 정리 후 호출어 듣기를 다시 켠다. */
    fun stop(context: Context? = null) {
        startGeneration++
        running = false
        ready = false
        captureFlag.set(false)
        val c = client
        client = null
        try {
            c?.stop()
        } catch (_: Exception) {
        }
        val record = audioRecord
        audioRecord = null
        if (record != null) {
            try {
                record.stop()
            } catch (_: Exception) {
            }
            try {
                record.release()
            } catch (_: Exception) {
            }
        }
        releaseAudioEffects()
        val ct = captureThread
        captureThread = null
        if (ct != null && Thread.currentThread() !== ct) {
            try {
                ct.join(400L)
            } catch (_: InterruptedException) {
            }
        }
        audioQueue.clear()
        audioQueue.offer(OutChunk(ByteArray(0), 0.0)) // 재생 스레드 깨우기
        val pt = playbackThread
        playbackThread = null
        if (pt != null && Thread.currentThread() !== pt) {
            try {
                pt.join(400L)
            } catch (_: InterruptedException) {
            }
        }
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            try {
                track.pause()
                track.flush()
            } catch (_: Exception) {
            }
            try {
                track.stop()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
        audioQueue.clear()
        statusText = "꺼짐"
        appendLog(
            "통역 중지 · setup=$setupComplete · ${statsLine()} · write ${writeOk}/${writeFail} · " +
                "에코가드=${if (outputIsSpeaker()) "스피커" else "외부출력(풀전송)"}·$echoCancelText·출력=${outRoutedText}"
        )
        val ctx = context?.applicationContext ?: appContext
        if (ctx != null) resumeWakeIfNeeded(ctx)
    }

    private fun resumeWakeIfNeeded(ctx: Context) {
        pauseWakeRequested = false
        // 듣기 서비스가 돌고 있으면 멈췄던 호출어 듣기를 다시 켠다(멈춘 적이 없어도 안전한 재개 요청).
        if (PikraState.isListening) {
            try {
                PikraService.interpResume(ctx)
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Gemini Live Translate 콜백(메인 스레드)
    // ------------------------------------------------------------------

    private val listener = object : GeminiLiveTranslateClient.Listener {
        override fun onConnecting(reconnectCount: Int) {
            if (!running) return
            ready = false
            this@PikraInterpreter.reconnectCount = reconnectCount
            statusText = if (reconnectCount > 0) "다시 연결 중… ($reconnectCount)" else "연결 중…"
            appendLog("연결 시도 #${reconnectCount + 1}…")
        }

        override fun onReady(resumed: Boolean, reconnectCount: Int) {
            if (!running) return
            ready = true
            setupComplete = true
            this@PikraInterpreter.reconnectCount = reconnectCount
            lastError = ""
            statusText = "듣는 중 — 말하면 번역해서 읽어 줘요"
            appendLog("setupComplete 수신 — 번역 오디오 준비 완료 (재연결 ${reconnectCount}회, 재개=${resumed})")
        }

        override fun onAudio(pcm: ByteArray) {
            if (!running) return
            recvChunks++
            recvBytes += pcm.size
            // 수신 24kHz s16le 조각의 실제 RMS — 무음 패딩(< 150)과 번역 음성을 가른다.
            val rms = pcmRms(pcm)
            outRmsLast = rms
            if (rms > outRmsMax) outRmsMax = rms
            val isSpeech = rms >= OUT_SPEECH_RMS
            if (isSpeech) recvSpeechChunks++
            if (isSpeech != lastOutWasSpeech) {
                lastOutWasSpeech = isSpeech
                appendLog(
                    (if (isSpeech) "번역 음성 수신 시작" else "번역 음성 끝(무음 패딩)") +
                        " — 음성수신=$recvSpeechChunks/전체$recvChunks · 출력RMS=최대${outRmsMax.toInt()} (이번 ${rms.toInt()})"
                )
            }
            audioQueue.offer(OutChunk(pcm, rms))
        }

        override fun onInterrupted() {
            clearPlayback()
            appendLog("서버 interrupted — 재생 큐 비움")
        }

        override fun onFailure(reason: String, retryInMs: Long?, reconnectCount: Int) {
            if (!running) return
            ready = false
            lastServerError = GeminiLiveWakeClient.maskKey(reason).take(160)
            this@PikraInterpreter.reconnectCount = reconnectCount
            statusText = "연결 오류 — 잠시 뒤 다시 시도 (${(retryInMs ?: 1000L) / 1000}초)"
            appendLog("연결 오류: ${lastServerError} (재시도 ${(retryInMs ?: 1000L) / 1000}초 · #$reconnectCount)")
        }

        override fun onGivingUp(reason: String, reconnectCount: Int) {
            if (!running) return
            lastServerError = GeminiLiveWakeClient.maskKey(reason).take(160)
            appendLog("연결 실패(포기): $lastServerError (재연결 ${reconnectCount}회)")
            statusText = "연결에 실패했어요 — 네트워크와 API 키를 확인해 주세요"
            stop(appContext)
            statusText = "연결에 실패했어요 — 네트워크와 API 키를 확인해 주세요"
        }

        override fun onNote(note: String) {
            lastNote = note
            appendLog(note.take(160))
        }
    }

    // ------------------------------------------------------------------
    // 마이크 캡처 · 소리 재생
    // ------------------------------------------------------------------

    private fun createCaptureRecord(ctx: Context): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return null
        val bufBytes = maxOf(minBuf * 2, CHUNK_BYTES * 4)
        val sources = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (source in sources) {
            try {
                val record = AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    preferBuiltinMicIfConfigured(ctx, record)
                    val dev = try {
                        record.routedDevice
                    } catch (_: Exception) {
                        null
                    }
                    micRoutedText = if (dev != null) {
                        PikraState.audioDeviceTypeLabel(dev.type) +
                            "(" + (dev.productName?.toString()?.trim().orEmpty().ifBlank { "-" }) + ")"
                    } else "미확인"
                    // 하드웨어/플랫폼 AEC·노이즈 억제를 지원하면 붙여 본다(VOICE_RECOGNITION은 효과가 없을 수 있어 결과를 로그로 남긴다).
                    val fx = attachAudioEffects(record)
                    appendLog("AudioRecord 열림(source=$source) · routed=${micRoutedText} · $fx")
                    return record
                }
                appendLog("AudioRecord 초기화 실패(source=$source · state=${record.state})")
                try {
                    record.release()
                } catch (_: Exception) {
                }
            } catch (e: Exception) {
                appendLog("AudioRecord 예외(source=$source): ${e.javaClass.simpleName}")
            }
        }
        return null
    }

    /** '호출어 마이크=폰 내장 고정' 설정이면 통역 마이크도 같은 원칙(폰 내장)으로 연다. 기본은 자동. */
    private fun preferBuiltinMicIfConfigured(ctx: Context, record: AudioRecord) {
        if (!PikraState.isBuiltinMicForced(ctx)) return
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val builtins = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            val mic = builtins.firstOrNull {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && it.address.equals("bottom", ignoreCase = true)
            } ?: builtins.firstOrNull() ?: return
            record.setPreferredDevice(mic)
        } catch (_: Exception) {
        }
    }

    /**
     * AudioRecord 세션에 하드웨어/플랫폼 `AcousticEchoCanceler` · `NoiseSuppressor` 를 지원 시 부착한다.
     *  · `AcousticEchoCanceler.isAvailable()` / `NoiseSuppressor.isAvailable()` 일 때만 만지고 전부 try/catch.
     *  · VOICE_RECOGNITION 소스에서는 일부 기기에서 효과가 안 붙을 수 있다 — 그래도 시도하고 결과를
     *    `AEC=켜짐/미지원 · NS=켜짐/미지원`으로 돌려 `[통역 로그]`에 남긴다. 실패해도 통역은 계속 돈다.
     */
    private fun attachAudioEffects(record: AudioRecord): String {
        releaseAudioEffects()
        val session = try {
            record.audioSessionId
        } catch (_: Exception) {
            0
        }
        if (session <= 0) {
            echoCancelText = "AEC=미지원 · NS=미지원"
            return echoCancelText
        }
        var aec = "미지원"
        if (AcousticEchoCanceler.isAvailable()) {
            try {
                val h = AcousticEchoCanceler.create(session)
                if (h != null) {
                    h.enabled = true
                    echoCanceler = h
                    aec = if (h.enabled) "켜짐" else "꺼짐"
                } else {
                    aec = "생성실패"
                }
            } catch (e: Exception) {
                aec = "오류(${e.javaClass.simpleName})"
            }
        }
        var ns = "미지원"
        if (NoiseSuppressor.isAvailable()) {
            try {
                val h = NoiseSuppressor.create(session)
                if (h != null) {
                    h.enabled = true
                    noiseSuppressor = h
                    ns = if (h.enabled) "켜짐" else "꺼짐"
                } else {
                    ns = "생성실패"
                }
            } catch (e: Exception) {
                ns = "오류(${e.javaClass.simpleName})"
            }
        }
        echoCancelText = "AEC=$aec · NS=$ns"
        return echoCancelText
    }

    /** 부착한 AEC·NS 핸들을 해제한다(마이크 stop/재열기 전에 호출). */
    private fun releaseAudioEffects() {
        try {
            echoCanceler?.release()
        } catch (_: Exception) {
        }
        echoCanceler = null
        try {
            noiseSuppressor?.release()
        } catch (_: Exception) {
        }
        noiseSuppressor = null
    }

    private fun createPlaybackTrack(): AudioTrack? {
        val minBuf = AudioTrack.getMinBufferSize(
            GeminiLiveTranslateClient.OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            appendLog("AudioTrack.getMinBufferSize 실패($minBuf)")
            return null
        }
        val attrs = AudioAttributes.Builder()
            // USAGE_MEDIA + CONTENT_TYPE_SPEECH = 미디어 볼륨·라우팅(폰 스피커·블루투스·안경)을 그대로 탄다.
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(GeminiLiveTranslateClient.OUTPUT_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf * 2, 24_000))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            appendLog("AudioTrack 초기화 실패(state=${track.state})")
            try {
                track.release()
            } catch (_: Exception) {
            }
            return null
        }
        return track
    }

    private fun captureLoop(record: AudioRecord) {
        var rec = record
        val ctx = appContext
        val samples = ShortArray(CHUNK_SAMPLES)
        val bytes = ByteArray(CHUNK_BYTES)
        var lastReopenAt = 0L
        var lastStatsLogSent = -1
        try {
            while (captureFlag.get() && running) {
                var filled = 0
                while (filled < CHUNK_SAMPLES && captureFlag.get() && running) {
                    val read = try {
                        rec.read(samples, filled, CHUNK_SAMPLES - filled)
                    } catch (e: Exception) {
                        -100
                    }
                    if (read < 0) {
                        readErrors++
                        if (readErrors == 1 || readErrors % 20 == 0) {
                            appendLog("마이크 읽기 오류(read=$read) — 누적 ${readErrors}회")
                        }
                        // 잠깐 쉬고 재시도. 계속 실패하면(>=10회) 마이크를 한 번 다시 열어 본다.
                        try {
                            Thread.sleep(30L)
                        } catch (_: InterruptedException) {
                            break
                        }
                        val now = System.currentTimeMillis()
                        if (readErrors >= 10 && ctx != null && now - lastReopenAt > 3_000L) {
                            lastReopenAt = now
                            appendLog("마이크 재열기 시도 (누적 오류 ${readErrors}회)")
                            releaseAudioEffects()
                            try {
                                rec.stop()
                            } catch (_: Exception) {
                            }
                            try {
                                rec.release()
                            } catch (_: Exception) {
                            }
                            val nr = createCaptureRecord(ctx)
                            if (nr != null) {
                                try {
                                    nr.startRecording()
                                    rec = nr
                                    audioRecord = nr
                                    readErrors = 0
                                    micStartOk = nr.recordingState == AudioRecord.RECORDSTATE_RECORDING
                                    appendLog("마이크 재열기 성공 · recordingState=${nr.recordingState}")
                                } catch (e: Exception) {
                                    appendLog("마이크 재열기 시작 실패: ${e.javaClass.simpleName}")
                                    try {
                                        nr.release()
                                    } catch (_: Exception) {
                                    }
                                }
                            } else {
                                appendLog("마이크 재열기 실패(열 수 있는 마이크 없음)")
                            }
                        }
                        continue
                    }
                    if (read == 0) {
                        // 데이터가 아직 없음 — 바쁜 루프(busy-wait)를 막기 위해 아주 짧게 쉰다.
                        try {
                            Thread.sleep(5L)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }
                    filled += read
                }
                if (filled < CHUNK_SAMPLES || !running) continue
                // RMS(16bit 선형)
                var sum = 0.0
                for (i in 0 until CHUNK_SAMPLES) {
                    val v = samples[i].toDouble()
                    sum += v * v
                }
                val rms = Math.sqrt(sum / CHUNK_SAMPLES)
                rmsNow = rms
                if (rms > rmsMax) rmsMax = rms
                // 폰 스피커로 '실제 번역 음성'이 나오는 동안에만 잠시 보내지 않는다(무음 패딩·외부 출력은 항상 통과).
                if (isPlayingBack()) {
                    skippedPlaying++
                    continue
                }
                val c = client
                if (c == null) continue
                if (!c.isReady()) {
                    skippedNotReady++
                    continue
                }
                for (i in 0 until CHUNK_SAMPLES) {
                    val v = samples[i].toInt()
                    bytes[i * 2] = (v and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                }
                if (c.sendAudio(bytes)) {
                    sentChunks++
                    // 5초(50청크)마다 진행 요약을 [통역 로그]에 남긴다(진단 로그 복사용).
                    if (sentChunks % 50 == 0 && sentChunks != lastStatsLogSent) {
                        lastStatsLogSent = sentChunks
                        appendLog("진행 — ${statsLine()}")
                    }
                } else {
                    sendFails++
                    if (sendFails == 1 || sendFails % 20 == 0) appendLog("전송 실패 — 누적 ${sendFails}회")
                }
            }
        } catch (_: Exception) {
        }
    }

    /** 진단 한 줄용 지표 — 음성수신=X/전체Y · 출력RMS=최대Z (텍스트 원문은 저장하지 않는다). */
    private fun statsLine(): String =
        "음성수신=$recvSpeechChunks/전체$recvChunks · 출력RMS=최대${outRmsMax.toInt()} · " +
            "전송=$sentChunks · 수신=${recvChunks}조각/${recvBytes / 1024}KB · " +
            "스킵(재생중 $skippedPlaying·미준비 $skippedNotReady)"

    /** 24kHz s16le little-endian PCM 조각의 RMS(16bit 선형). */
    private fun pcmRms(pcm: ByteArray): Double {
        val n = pcm.size / 2
        if (n <= 0) return 0.0
        var sum = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toDouble()
            sum += s * s
            i += 2
        }
        return Math.sqrt(sum / n)
    }

    /**
     * 마이크 전송을 잠시 쉴지 결정한다(에코 가드).
     *  · 폰 스피커가 아니면(안경·블루투스·유선·USB) 에코가 거의 없으므로 항상 false — 풀 전송(동시통역 유지).
     *  · 무음 패딩 조각은 [playingRealSpeech]·[lastAudioWrittenAt]을 건드리지 않으므로 차단하지 않는다.
     *  · 스피커라도 실제 음성이 [OUT_ECHO_GUARD_MAX_MS]를 넘겨 이어지면 마이크를 다시 통과시킨다(영구 차단 금지).
     */
    private fun isPlayingBack(): Boolean {
        if (!outputIsSpeaker()) return false
        val now = System.currentTimeMillis()
        val last = lastAudioWrittenAt
        if (last <= 0L) return false
        val burstElapsed = if (speechBurstStartAt > 0L) now - speechBurstStartAt else Long.MAX_VALUE
        if (burstElapsed >= OUT_ECHO_GUARD_MAX_MS + OUT_ECHO_TAIL_MS) return false
        val speaking = playingRealSpeech && burstElapsed < OUT_ECHO_GUARD_MAX_MS
        val tail = !playingRealSpeech && now - last < OUT_ECHO_TAIL_MS && burstElapsed < OUT_ECHO_GUARD_MAX_MS + OUT_ECHO_TAIL_MS
        return speaking || tail
    }

    /** 출력이 폰 내장 스피커(또는 아직 모름)면 true. 외부 기기(블루투스·안경·유선·USB)면 false. */
    private fun outputIsSpeaker(): Boolean {
        val t = outDeviceType
        return t == -1 || t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    }

    /** 출력 장치(routedDevice)를 확인해 type을 갱신하고, 이름은 처음·가끔만 기록한다. */
    private fun refreshOutputRoute(track: AudioTrack) {
        val d = try {
            track.routedDevice
        } catch (_: Exception) {
            null
        }
        if (d == null) return
        outDeviceType = d.type
        if (outRoutedText == "-" || playedChunks % 20 == 1) {
            outRoutedText = PikraState.audioDeviceTypeLabel(d.type) +
                "(" + (d.productName?.toString()?.trim().orEmpty().ifBlank { "-" }) + ")"
        }
    }

    private fun playbackLoop(track: AudioTrack) {
        try {
            while (running) {
                val chunk = audioQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (chunk.pcm.isEmpty()) continue // 깨우기 신호
                if (!running) break
                refreshOutputRoute(track)
                val ctx = appContext
                val volPct = if (ctx != null) PikraState.getPikraSoundVolumePercent(ctx) else 100
                soundVolumePercent = volPct
                // 무음 패딩 조각(outRms < OUT_SPEECH_RMS)은 소리 없이 흘려보내되 lastAudioWrittenAt·에코 가드를
                // 갱신하지 않는다. 실제 번역 음성 조각만 '재생 중'으로 표시한다.
                val isSpeech = chunk.rms >= OUT_SPEECH_RMS
                if (isSpeech) {
                    val now = System.currentTimeMillis()
                    if (!playingRealSpeech && now - lastSpeechPlayedAt > SPEECH_BURST_GAP_MS) speechBurstStartAt = now
                    playingRealSpeech = true
                }
                val scaled = applyPikraSoundGain(chunk.pcm)
                var off = 0
                while (off < scaled.size && running) {
                    val written = try {
                        track.write(scaled, off, scaled.size - off)
                    } catch (e: Exception) {
                        -100
                    }
                    writeLast = written
                    if (written <= 0) {
                        writeFail++
                        if (writeFail == 1 || writeFail % 10 == 0) {
                            appendLog("AudioTrack.write 실패($written) — 누적 ${writeFail}회 · playState=${track.playState}")
                        }
                        break
                    }
                    writeOk++
                    off += written
                    if (isSpeech) lastAudioWrittenAt = System.currentTimeMillis()
                }
                playedChunks++
                if (isSpeech) {
                    val now = System.currentTimeMillis()
                    lastAudioWrittenAt = now
                    lastSpeechPlayedAt = now
                    playingRealSpeech = false
                }
            }
        } catch (_: Exception) {
        }
    }

    /** 피크라 소리 크기 설정(0~100%)을 PCM16 바이트에 그대로 곱한다(100%면 원본 그대로). */
    private fun applyPikraSoundGain(pcm: ByteArray): ByteArray {
        val ctx = appContext ?: return pcm
        val vol = PikraState.getPikraSoundVolume(ctx)
        if (vol >= 0.999f) return pcm
        val out = ByteArray(pcm.size)
        var i = 0
        while (i + 1 < pcm.size) {
            var s = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            s = (s * vol).toInt().coerceIn(-32768, 32767)
            out[i] = (s and 0xFF).toByte()
            out[i + 1] = ((s shr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

    /** 통역 중 미디어 볼륨이 너무 작으면(≤3/15 또는 음소거) 상태 한 줄에 붙일 힌트. */
    fun mediaVolumeHint(context: Context): String {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            @Suppress("DEPRECATION")
            val mute = am.isStreamMute(AudioManager.STREAM_MUSIC)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (mute || cur <= 3) " (미디어 볼륨을 올려 주세요)" else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun clearPlayback() {
        audioQueue.clear()
        val track = audioTrack ?: return
        try {
            track.pause()
            track.flush()
            if (running) track.play()
        } catch (_: Exception) {
        }
    }
}
