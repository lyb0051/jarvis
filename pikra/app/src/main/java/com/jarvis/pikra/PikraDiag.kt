package com.jarvis.pikra

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.app.KeyguardManager
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 진단 화면·진단 로그 한 곳. 홈 탭 카드와 설정 탭의 '진단 로그 복사/공유'가 같은 내용을 쓴다.
 * 안경(BLE) 명령·Wi-Fi 가져오기·문자 신호·마이크 인터락 상태를 함께 담아 한 장으로 원인을 볼 수 있게 한다.
 */
object PikraDiag {

    fun stateLines(context: Context): List<String> {
        val now = System.currentTimeMillis()
        val listening = PikraState.isListening
        val rawStatus = PikraState.displayEngineStatus()
        val status = if (rawStatus.isNotBlank()) rawStatus else if (listening) "듣는 중" else "듣기 꺼짐"
        val rms = PikraState.lastRms
        val heardAt = PikraState.lastHeardAt
        val heard = if (heardAt > 0L && PikraState.lastHeardText.isNotBlank()) {
            "\"${PikraState.lastHeardText}\" (${agoText(now - heardAt)})"
        } else "(아직 없음)"
        val matchedAt = PikraState.lastMatchedAt
        val matched = if (matchedAt > 0L) {
            "\"${PikraState.lastMatchedText}\" (${formatTime(matchedAt)})"
        } else "아직 없음"
        val source = PikraState.audioSourceName.takeIf { it.isNotBlank() } ?: "-"
        val engine = PikraState.engineName.takeIf { it.isNotBlank() } ?: "-"
        val rmsLine = if (PikraState.rmsIsDb) {
            String.format(Locale.US, "마이크 소리(dB): %.1f (0~10, 클수록 큼) · 호출어 민감도 %s", rms, PikraState.wakeSensitivityLabel(context))
        } else {
            String.format(
                Locale.US, "마이크 소리(RMS): %.0f (게이트 %.0f · Gemini 게이트 %.0f · 민감도 %s)",
                rms, PikraState.wakeMicGateRms(context), PikraState.wakeGeminiGateRms(context), PikraState.wakeSensitivityLabel(context)
            )
        }
        return listOf(
            "상태: $status",
            rmsLine,
            "방금 들은 말: $heard",
            "호출어·명령 매칭: $matched",
            "인식 엔진: $engine",
            "마이크 소스: $source",
            "마이크 입력 장치: ${micInputLine(context)}",
            "마이크 시작/정지: ${micTimingLine()}",
            audioStateLine(context),
            "호출어 엔진: ${wakeEngineDiagLine(context)}",
            "Gemini API 키: ${if (PikraState.hasGeminiApiKey(context)) "설정됨" else "미설정"}",
            "마지막 Gemini 상태: ${PikraState.geminiLastStatus.ifBlank { "(아직 없음)" }}",
            geminiResultLine(now),
            amplifyDiagLine(context),
            "Vosk 문법 상태: ${PikraState.voskGrammarState.ifBlank { "(아직 없음)" }}",
            voskHeardLine(now),
            "마이크 인터락: ${PikraState.micInterlockText.ifBlank { "-" }}",
            "통화 판정: ${PikraState.callStateDiag.ifBlank { "(아직 없음)" }}",
            "안경 볼륨·모드(0x73 0x12): ${GlassesManager.volumeModeShortText(now)}",
            "절전 대기: ${powerSaveStateText(context)}"
        )
    }

    /** 절전 대기 상태 한 줄 — 설정과 현재 상태(폰 마이크 꺼짐·안경 BLE 유지). */
    private fun powerSaveStateText(context: Context): String {
        val enabled = PikraState.isPowerSaveStandbyEnabled(context)
        val sec = PikraService.POWER_SAVE_STANDBY_DELAY_MS / 1000
        return when {
            PikraState.isPowerSaveStandby -> "대기 중(폰 마이크 꺼짐 · 안경 BLE 유지 · 0x59/'헤이사이언'으로 통화, '사진 찍어'는 사진만)"
            !enabled -> "꺼짐(설정 꺼짐 — 예전 동작)"
            else -> "꺼짐(설정 켜짐 — 통화 종료음 뒤 ${sec}초에 진입)"
        }
    }

    /** 실제로 신호가 들어간 입력 장치(record.routedDevice) + 설정·선호 장치 결과 한 줄. */
    private fun micInputLine(context: Context): String {
        val routed = PikraState.micRoutedDeviceText.ifBlank { "(아직 시작 전)" }
        val pref = PikraState.micPreferredNote.ifBlank { "자동 (설정 안 함)" }
        val modeSetting = if (PikraState.isBuiltinMicForced(context)) "폰 내장 고정" else "자동 (기본)"
        return "$routed · 설정=$modeSetting · 선호=$pref"
    }

    /** 마지막 마이크 시작·정지 시각과 최근 1분 시작 횟수(1초 재시작 루프 감지용). */
    private fun micTimingLine(): String {
        val start = PikraState.lastMicStartAt
        val stop = PikraState.lastMicStopAt
        val startText = if (start > 0L) formatTime(start) else "없음"
        val stopText = if (stop > 0L) {
            formatTime(stop) + (if (PikraState.lastMicStopReason.isNotBlank()) " (${PikraState.lastMicStopReason})" else "")
        } else "없음"
        return "마지막 시작 $startText · 마지막 정지 $stopText · 최근 1분 시작 ${PikraState.micStartsLastMinute}회"
    }

    /** 지금 AudioManager 상태 — 통화 오디오 모드·SCO·통화 장치. */
    @Suppress("DEPRECATION")
    private fun audioStateLine(context: Context): String {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val mode = when (am.mode) {
                AudioManager.MODE_NORMAL -> "NORMAL"
                AudioManager.MODE_RINGTONE -> "RINGTONE"
                AudioManager.MODE_IN_CALL -> "IN_CALL"
                AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
                else -> "mode=${am.mode}"
            }
            val sco = if (am.isBluetoothScoOn) "켜짐" else "꺼짐"
            val comm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val d = am.communicationDevice
                if (d == null) "없음"
                else PikraState.audioDeviceTypeLabel(d.type) + "(" + (d.productName?.toString()?.trim().orEmpty().ifBlank { "-" }) + ")"
            } else "-"
            "오디오 모드: $mode · SCO=$sco · 통화 장치=$comm"
        } catch (_: Exception) {
            "오디오 모드: 확인 못 함"
        }
    }

    /** 지금 호출어를 듣는 엔진 한 줄. 예: "Gemini Live 1 (연결됨)" / "Vosk 폴백 (API 키 없음)". */
    fun wakeEngineDiagLine(context: Context): String {
        if (!PikraState.isListening) return "듣기 꺼짐"
        val label = PikraState.wakeEngineLabel
        if (label.isNotBlank()) return label
        return when {
            PikraState.getWakeEngineMode(context) == PikraState.WAKE_ENGINE_VOSK -> "Vosk 오프라인 (오프라인만 설정)"
            !PikraState.hasGeminiApiKey(context) -> "Vosk 폴백 (API 키 없음)"
            else -> "Gemini Live 1 (연결 중…)"
        }
    }

    /** 최근 Gemini 인식 결과 요약 한 줄 — 화면에는 전사 원문 없이 요약과 시각만 보인다([호출어 원문 로그]는 진단 내보내기 전용). */
    private fun geminiResultLine(now: Long): String {
        val at = PikraState.geminiLastResultAt
        val summary = PikraState.geminiLastResultSummary
        if (at <= 0L || summary.isBlank()) return "최근 Gemini 인식: (아직 없음)"
        return "최근 Gemini 인식: $summary (${agoText(now - at)})"
    }

    /** 오프라인 Vosk가 최근에 들은 비-UNK 말, [unk] 횟수, 마지막 무시된 후보(사유) 한 줄. */
    private fun voskHeardLine(now: Long): String {
        val cand = if (PikraState.voskLastCandidateAt > 0L && PikraState.voskLastCandidate.isNotBlank()) {
            "\"${PikraState.voskLastCandidate}\" (${agoText(now - PikraState.voskLastCandidateAt)})"
        } else "(아직 없음)"
        val ignored = if (PikraState.voskLastIgnoredAt > 0L && PikraState.voskLastIgnored.isNotBlank()) {
            "${PikraState.voskLastIgnored} (${agoText(now - PikraState.voskLastIgnoredAt)})"
        } else "(없음)"
        return "Vosk 최근 비-UNK 말: $cand · [unk] ${PikraState.voskUnkCount}회 · 마지막 무시된 후보: $ignored"
    }

    fun amplifyDiagLine(context: Context): String {
        val alwaysOffline = PikraState.isAlwaysOfflineWakeEnabled(context)
        val enabled = PikraState.isWakeAmplifyEnabled(context)
        val screenOffOrLocked = try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val interactive = pm.isInteractive
            (!interactive) || km.isKeyguardLocked
        } catch (_: Exception) {
            false
        }
        val stateText = when {
            PikraState.screenOffVoskActive -> if (alwaysOffline) "사용 중(상시 오프라인 대기)" else "사용 중(화면 꺼짐)"
            !PikraState.isListening -> "꺼짐(듣기 꺼짐)"
            alwaysOffline -> "꺼짐(전환 대기)"
            !enabled -> "꺼짐(설정 꺼짐)"
            !screenOffOrLocked -> "꺼짐(화면 켜짐)"
            else -> "꺼짐(전환 대기)"
        }
        val gain = if (PikraState.screenOffVoskGain > 0.0) {
            String.format(Locale.US, "%.1f배", PikraState.screenOffVoskGain)
        } else "-"
        val inRms = String.format(Locale.US, "%.0f", PikraState.screenOffVoskInputRms)
        val outRms = String.format(Locale.US, "%.0f", PikraState.amplifyOutputRms)
        val note = PikraState.amplifyNote.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""
        return "오프라인 호출어 감지: $stateText" +
            " · Vosk 입력 RMS $inRms → 증폭 $outRms (게인 $gain)$note"
    }

    fun recentRecords(context: Context): String {
        val lines = mutableListOf<String>()
        val kgStatus = PikraState.lastKeyguardStatus
        if (kgStatus.isNotBlank()) lines.add("최근 잠금 상태: $kgStatus")
        val wakeStatus = PikraState.lastWakeStatus
        if (wakeStatus.isNotBlank()) lines.add("최근 화면 켜짐 호출: $wakeStatus")
        val release = PikraState.lastCallReleaseNote
        if (release.isNotBlank()) lines.add("통화 전 마이크 반납: $release")
        val micNote = PikraState.lastMicNote
        if (micNote.isNotBlank()) lines.add("최근 마이크: $micNote")
        val buttonAt = GlassesManager.lastButtonAt
        if (buttonAt > 0L) {
            val action = PikraState.lastGlassesButtonNote.ifBlank { "피클 통화 열기" }
            lines.add("마지막 안경 버튼: ${formatTime(buttonAt)} — $action")
        }
        val endCallNote = PikraState.lastEndCallNote
        if (endCallNote.isNotBlank()) {
            lines.add("마지막 안경 버튼 끊기: $endCallNote")
            val candidates = PikraState.lastEndCallCandidates
            if (candidates.isNotBlank()) lines.add("끊기 버튼 후보: $candidates")
        }
        val endToneNote = PikraState.lastEndToneNote
        if (endToneNote.isNotBlank()) lines.add("마지막 종료음: $endToneNote")
        val endToneDiag = PikraState.lastEndToneDiag
        if (endToneDiag.isNotBlank()) lines.add("[통화·종료음] $endToneDiag")
        val powerSaveNote = PikraState.lastPowerSaveNote
        if (powerSaveNote.isNotBlank()) lines.add(powerSaveNote)
        val callEndNote = PikraState.lastCallEndNote
        if (callEndNote.isNotBlank()) lines.add("최근 통화 종료 판정: $callEndNote")
        val skipNote = PikraState.lastResumeSkipNote
        if (skipNote.isNotBlank()) lines.add("최근 재개 대기: $skipNote")
        val watchdogNote = PikraState.lastWatchdogNote
        if (watchdogNote.isNotBlank()) lines.add("워치독 복구: $watchdogNote")
        val visionNote = PikraState.lastVisionNote
        if (visionNote.isNotBlank()) lines.add("[사진 설명·삭제] $visionNote")
        val launchAt = PikraState.lastLaunchAt(context)
        if (launchAt > 0L) {
            val pkg = PikraState.lastLaunchPkg(context)
            lines.add("마지막 피클 통화 열기: ${formatTime(launchAt)}" + if (pkg.isNotBlank()) " ($pkg)" else "")
        }
        val clickAt = PikraState.lastClickAt(context)
        if (clickAt > 0L) {
            val label = PikraState.lastClickText(context)
            lines.add(
                "마지막 자동 클릭: ${formatTime(clickAt)} — " +
                    (if (PikraState.lastClickOk(context)) "성공" else "실패") +
                    if (label.isNotBlank()) " ('$label')" else ""
            )
        }
        val unavailableAt = PikraState.lastUnavailableAt(context)
        if (unavailableAt > 0L) {
            lines.add("마지막 문제: ${formatTime(unavailableAt)} — ${PikraState.lastUnavailableReason(context)}")
        }
        if (lines.isEmpty()) lines.add("아직 호출 기록이 없어요.")
        return lines.joinToString("\n")
    }

    fun buildText(context: Context): String {
        val sb = StringBuilder()
        sb.appendLine("=== 피크라 진단 로그 ===")
        sb.appendLine("시각: ${formatTime(System.currentTimeMillis())}")
        val versionName = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        } catch (_: Exception) {
            "?"
        }
        val versionCode = try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        } catch (_: Exception) {
            -1
        }
        sb.appendLine("앱: 피크라 v$versionName (code $versionCode)")
        sb.appendLine("기기: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("듣기: ${if (PikraState.isListening) "켜짐" else if (PikraState.isPowerSaveStandby) "절전 대기(폰 마이크 꺼짐)" else "꺼짐"}")
        sb.appendLine("[실시간 진단]")
        for (line in stateLines(context)) sb.appendLine(line)
        sb.appendLine("[기록]")
        sb.appendLine(recentRecords(context))
        sb.appendLine("[호출어 원문 로그]")
        val wakeOrigins = PikraService.wakeOriginLogSnapshot()
        if (wakeOrigins.isEmpty()) sb.appendLine("(아직 없음)") else for (line in wakeOrigins) sb.appendLine(line)
        sb.appendLine("[권한]")
        sb.appendLine("마이크: ${if (PikraPerms.hasMic(context)) "허용" else "꺼짐"}")
        sb.appendLine("알림: ${if (PikraPerms.hasNotification(context)) "허용" else "꺼짐"}")
        sb.appendLine("접근성 서비스: ${if (PikraPerms.isAccessibilityEnabled(context)) "켜짐" else "꺼짐"}")
        sb.appendLine("다른 앱 위에 표시: ${if (PikraPerms.canDrawOverlays(context)) "허용" else "꺼짐"}")
        sb.appendLine("전체 화면 알림: ${if (PikraPerms.hasFullScreenIntent(context)) "허용" else "꺼짐"}")
        sb.appendLine("방해 금지 모드 액세스: ${if (PikraPerms.hasDndAccess(context)) "허용" else "꺼짐"}")
        sb.appendLine("문자(SEND_SMS): ${if (PikraPerms.hasSms(context)) "허용" else "꺼짐"}")
        sb.appendLine("안경 Wi-Fi 권한: ${if (PikraPerms.hasWifiPermissions(context)) "허용" else "꺼짐"}")
        sb.appendLine("호출 확인음(띵): ${if (PikraState.isWakeToneEnabled(context)) "켜짐" else "꺼짐"}")
        sb.appendLine("시스템·알림 효과음 억제: ${if (PikraState.isMuteRecognizerBeepEnabled(context)) "켜짐" else "꺼짐"}")
        sb.appendLine(muteStreamsLine(context))
        sb.appendLine("호출어 인식 엔진 설정: ${if (PikraState.getWakeEngineMode(context) == PikraState.WAKE_ENGINE_VOSK) "오프라인(Vosk)만" else "자동 (Gemini Live → 오프라인)"}")
        sb.appendLine("호출어 마이크 설정: ${if (PikraState.isBuiltinMicForced(context)) "폰 내장 고정" else "자동 (기본)"}")
        sb.appendLine("호출어 민감도: ${PikraState.wakeSensitivityLabel(context)} · Gemini 게이트 ${PikraState.wakeGeminiGateRms(context).toInt()} · 마이크 게이트 ${PikraState.wakeMicGateRms(context).toInt()} · Vosk 말소리 ${PikraState.wakeVoskSpeechRms(context).toInt()}")
        sb.appendLine("통역: ${PikraInterpreter.diagLine(context)}")
        sb.appendLine("[통역 로그]")
        for (line in PikraInterpreter.logSnapshot().takeLast(25)) sb.appendLine(line)
        sb.appendLine("[사진 설명 로그]")
        for (line in PikraVision.logSnapshot().takeLast(25)) sb.appendLine(line)
        sb.appendLine("매일 자동 가져오기(날짜 변경): ${if (PikraState.isAutoSyncEnabled(context)) "켜짐" else "꺼짐"} · 마지막 날짜=${PikraState.getLastAutoSyncDate(context).ifBlank { "없음" }} · 오늘=${PikraState.todayDateString()} · 대기=${if (PikraState.isAutoSyncPending(context)) "예" else "아니요"}")
        sb.appendLine("자동 동기화 최근: ${PikraState.lastAutoSyncNote.ifBlank { "(아직 없음)" }}")
        sb.appendLine("사진 설명·삭제 최근: ${PikraState.lastVisionNote.ifBlank { "(아직 없음)" }}")
        sb.appendLine("Gemini API 키: ${if (PikraState.hasGeminiApiKey(context)) "설정됨" else "미설정"}")
        sb.appendLine("상시 오프라인 호출어 대기: ${if (PikraState.isAlwaysOfflineWakeEnabled(context)) "켜짐" else "꺼짐"}")
        sb.appendLine("안경 버튼(0x59) 통화 열기: ${if (PikraState.isGlassesButtonCallEnabled(context)) "켜짐" else "꺼짐"}")
        sb.appendLine("절전 대기(안경 버튼으로만 부르기): ${if (PikraState.isPowerSaveStandbyEnabled(context)) "켜짐" else "꺼짐"} · 상태=${if (PikraState.isPowerSaveStandby) "대기 중(폰 마이크 꺼짐 · 안경 BLE 유지)" else "아니오"} · 진입 지연 ${PikraService.POWER_SAVE_STANDBY_DELAY_MS / 1000}초")
        sb.appendLine("화면 꺼짐 호출어 증폭(Vosk 오프라인 감지): ${if (PikraState.isWakeAmplifyEnabled(context)) "켜짐" else "꺼짐"}")
        sb.appendLine("배터리 최적화 예외: ${if (PikraPerms.isIgnoringBatteryOptimizations(context)) "적용됨" else "꺼짐"}")
        sb.appendLine("[안경 (BLE)]")
        sb.appendLine("상태: ${GlassesManager.statusText}")
        sb.appendLine(
            "연결: ${GlassesManager.connectionState} · 기기: ${GlassesManager.activeName.ifBlank { "-" }}" +
                " (${GlassesManager.activeMac.ifBlank { "-" }})"
        )
        sb.appendLine("계열: ${GlassesManager.familyText.ifBlank { "-" }} · 서비스: ${GlassesManager.serviceListText.ifBlank { "-" }}")
        val gbp = GlassesManager.batteryPercent
        val gbatt = if (gbp >= 0) "$gbp%" + (if (GlassesManager.batteryCharging) " (충전 중)" else "") else "확인 전"
        sb.appendLine("배터리: $gbatt · 원문: ${GlassesManager.batteryRawHex.ifBlank { "-" }}")
        sb.appendLine("마지막 안경 명령: ${GlassesManager.lastActionText.ifBlank { "-" }} (${GlassesManager.lastTxName.ifBlank { "-" }}) ${GlassesManager.lastTxHex.ifBlank { "" }}")
        sb.appendLine("마지막 notify: ${GlassesManager.lastNotifyHex.ifBlank { "-" }} (${GlassesManager.lastNotifyAt})")
        sb.appendLine(
            "볼륨·모드(마지막 0x73 0x12): ${GlassesManager.volumeModeDiagText()}" +
                if (GlassesManager.lastVolumeModeHex.isNotBlank()) " · ${GlassesManager.lastVolumeModeHex}" else ""
        )
        val gbtnAt = GlassesManager.lastButtonAt
        val gbtnAction = PikraState.lastGlassesButtonNote.takeIf { it.isNotBlank() }?.let { " — $it" } ?: ""
        sb.appendLine(
            "마지막 안경 버튼: " + (if (gbtnAt > 0L) "${formatTime(gbtnAt)} (0x59: ${GlassesManager.lastButtonHex.take(80)})$gbtnAction" else "아직 없음")
        )
        val recStart = GlassesManager.lastRecordingStartAt
        if (recStart > 0L) {
            sb.appendLine("마지막 안경 내장 녹음 시작(0x73 03 01): ${formatTime(recStart)}")
        }
        sb.appendLine("[안경 Wi-Fi 가져오기]")
        sb.appendLine("단계: ${GlassesWifi.stage} · 연결: ${if (GlassesWifi.wifiConnected) "연결됨(${GlassesWifi.wifiNetworkName})" else "끊김"}")
        sb.appendLine("연결 상태: ${GlassesWifi.linkStateText.ifBlank { "-" }} · 방식: ${GlassesWifi.transportText.ifBlank { "-" }}")
        sb.appendLine("목록 경로: ${GlassesWifi.listPath.ifBlank { "-" }} · 파일 ${GlassesWifi.files.size}개")
        sb.appendLine("썸네일: ${GlassesWifi.thumbText.ifBlank { if (GlassesWifi.thumbBusy) "불러오는 중" else "-" }}")
        sb.appendLine("가져온 뒤 안경에서 삭제: ${if (PikraState.isDeleteAfterDownloadEnabled(context)) "켜짐" else "꺼짐"}")
        sb.appendLine("다운로드: ${GlassesWifi.downloadText.ifBlank { "-" }}")
        if (GlassesWifi.lastError.isNotBlank()) sb.appendLine("오류: ${GlassesWifi.lastError}")
        sb.appendLine("[안경·문자 로그]")
        for (line in GlassesManager.logSnapshot().takeLast(40)) sb.appendLine(line)
        sb.appendLine("[Wi-Fi 로그]")
        for (line in GlassesWifi.logSnapshot().takeLast(45)) sb.appendLine(line)
        return sb.toString().trimEnd()
    }

    fun copy(context: Context) {
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("피크라 진단 로그", buildText(context)))
            Toast.makeText(context, "진단 로그를 복사했어요", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(context, "복사하지 못했어요", Toast.LENGTH_SHORT).show()
        }
    }

    fun share(context: Context) {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "피크라 진단 로그")
                putExtra(Intent.EXTRA_TEXT, buildText(context))
            }
            context.startActivity(Intent.createChooser(send, "피크라 진단 로그 공유"))
        } catch (_: Exception) {
            copy(context)
        }
    }

    fun formatTime(epochMs: Long): String =
        SimpleDateFormat("M월 d일 HH:mm:ss", Locale.KOREA).format(Date(epochMs))

    /** 듣기 동안 음소거하는 두 스트림(시스템·알림)의 현재 음소거 상태를 한 줄로 보여 준다. */
    private fun muteStreamsLine(context: Context): String {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            @Suppress("DEPRECATION")
            val sys = am.isStreamMute(AudioManager.STREAM_SYSTEM)
            @Suppress("DEPRECATION")
            val noti = am.isStreamMute(AudioManager.STREAM_NOTIFICATION)
            "볼륨 스트림: 시스템=${if (sys) "음소거" else "켜짐"} · 알림=${if (noti) "음소거" else "켜짐"}" +
                " (우리가 음소거: 시스템=${if (PikraState.isSystemMutedByUs(context)) "예" else "아니오"}, 알림=${if (PikraState.isNotificationMutedByUs(context)) "예" else "아니오"})"
        } catch (_: Exception) {
            "볼륨 스트림: 확인 못 함"
        }
    }

    private fun agoText(ms: Long): String = when {
        ms < 1_500L -> "방금"
        ms < 60_000L -> "${ms / 1000}초 전"
        ms < 3_600_000L -> "${ms / 60_000}분 전"
        else -> "${ms / 3_600_000L}시간 전"
    }
}
