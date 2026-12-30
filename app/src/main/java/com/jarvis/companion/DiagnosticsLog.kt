package com.jarvis.companion

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 0.6.1 홈 화면 맨 아래 '진단 로그 복사' 버튼이 쓰는 진단 로그 한 장.
 *
 * 다른 화면(자비스의 기억 → 시스템 기록, 안경 탐색기 → 내보내기)에 들어가지 않고도
 * 한 번에 붙여넣을 수 있게 아래를 한 텍스트로 묶는다.
 *  1) 상태 요약 한 블록 — 앱 버전·서비스/성격·안경 연결·저장된 MAC 유무·절전 대기/같이 보기·음성 인식 상태
 *     (API 키 값·비밀값은 넣지 않는다. API 키는 '설정됨/없음'만)
 *  2) MemoryStore 의 시스템 기록(ROLE_SYSTEM) — [같이 보기]·[안경 영상]·[안경]·[안경 마이크]·[절전 대기]·[깨움]·[성격 카피] 등
 *  3) 안경 탐색기 로그가 있으면 GlassesLogExporter 요약(최근 100줄, 중복 압축) — 기존 내보내기 로직 그대로 재사용
 *
 * 전체는 200KB를 넘지 않게 안전하게 자른다(오래된 시스템 기록부터 생략, 최신 기록은 유지).
 */
object DiagnosticsLog {

    private const val MAX_BYTES = 200_000
    private const val EXPLORER_BUDGET = 45_000
    private const val SYSTEM_HEADER = "\n[시스템 기록] (MemoryStore · ROLE_SYSTEM · 오래된 → 최신)\n"

    /** 진단 로그 원문을 만들어 돌려준다. 실패해도 예외 없이 최소한의 요약을 돌려준다. */
    fun build(context: Context): String {
        try {
            MemoryStore.init(context)
        } catch (_: Exception) {
        }
        val head = buildHead(context)
        val sysLines = buildSystemLines()
        val explorerRaw = buildExplorerSection(context)
        val explorerText = if (explorerRaw.toByteArray(Charsets.UTF_8).size > EXPLORER_BUDGET) {
            capTail(explorerRaw, EXPLORER_BUDGET)
        } else {
            explorerRaw
        }

        val headBytes = head.toByteArray(Charsets.UTF_8).size
        val explorerBytes = if (explorerText.isBlank()) 0 else explorerText.toByteArray(Charsets.UTF_8).size + 1
        val footerReserve = 160
        val sysBudget = (MAX_BYTES - headBytes - explorerBytes - SYSTEM_HEADER.toByteArray(Charsets.UTF_8).size - footerReserve)
            .coerceAtLeast(1000)

        val keptReversed = ArrayList<String>()
        var used = 0
        var dropped = 0
        for (line in sysLines.asReversed()) {
            val b = line.toByteArray(Charsets.UTF_8).size + 1
            if (used + b > sysBudget) {
                dropped++
            } else {
                keptReversed.add(line)
                used += b
            }
        }
        val kept = keptReversed.asReversed()

        val sb = StringBuilder(minOf(MAX_BYTES, headBytes + used + explorerBytes + 1024))
        sb.append(head)
        sb.append(SYSTEM_HEADER)
        if (sysLines.isEmpty()) {
            sb.append("(아직 없음)\n")
        } else {
            if (dropped > 0) sb.append("… 오래된 기록 ${dropped}줄 생략 …\n")
            for (line in kept) sb.append(line).append('\n')
        }
        if (explorerBytes > 0) {
            sb.append('\n').append(explorerText)
            if (!explorerText.endsWith("\n")) sb.append('\n')
        }
        sb.append("\n=== 진단 로그 끝 · 시스템 기록 ${kept.size}/${sysLines.size}줄 ===\n")

        var result = sb.toString()
        val bytes = result.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) {
            val cut = String(bytes, 0, MAX_BYTES - 12, Charsets.UTF_8)
            result = cut + "\n… (200KB 상한으로 잘림)\n"
        }
        return result
    }

    /** 클립보드에 복사하고 토스트로 띄울 한 줄 안내를 돌려준다. */
    fun copy(context: Context): String {
        val text = build(context)
        val lineCount = text.count { it == '\n' }
        val kb = maxOf(1, text.toByteArray(Charsets.UTF_8).size / 1024)
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("자비스 진단 로그", text))
            "진단 로그 복사됨 (${lineCount}줄, ${kb}KB)"
        } catch (e: Exception) {
            "진단 로그를 복사하지 못했어요 (${e.javaClass.simpleName})"
        }
    }

    private fun buildHead(context: Context): String {
        val sb = StringBuilder()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date())
        sb.append("=== 자비스 진단 로그 ===\n")
        sb.append("시각: $now\n")
        sb.append("앱: 자비스 ${appVersion(context)} · 폰: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.SDK_INT}\n")
        sb.append("\n[상태 요약]\n")

        val running = JarvisService.isRunning.value
        val serviceLine = if (running) "켜짐 · ${JarvisService.phase.value.label}" else "꺼짐"
        sb.append("서비스: $serviceLine · 성격: ${JarvisService.personalityLabel(JarvisService.personality.value)}\n")

        val glassesLine = when {
            GlassesLink.isConnected() ->
                "안경 연결됨 · ${GlassesLink.deviceName.ifBlank { "이름 없음" }} · ${GlassesLink.familyLabel()}"
            GlassesLink.connectionState == "connecting" -> "안경 연결 중…"
            GlassesLink.savedMac.isNotBlank() ->
                "안경 연결 대기 중 · 저장된 안경 ${GlassesLink.savedName.ifBlank { "이름 없음" }}"
            else -> "안경 연결 안 됨 (안경 탐색기에서 한 번 연결해 주세요)"
        }
        sb.append("안경: $glassesLine\n")
        sb.append(
            "저장된 안경 MAC: " + if (GlassesLink.savedMac.isNotBlank()) "있음" else "없음" +
                " · 안경 연결 상태: " + if (GlassesLink.isConnected()) "연결됨" else "끊김/대기"
        ).append('\n')

        val share = GlassesLivePreview.status.value
        val shareText = when (share.state) {
            ShareState.OFF -> "꺼짐"
            ShareState.CONNECTING -> "연결 중 · ${share.stage.ifBlank { "-" }}"
            ShareState.STREAMING -> "보는 중 · ${share.source.ifBlank { "-" }} · 프레임 ${share.frames}"
            ShareState.ERROR -> "오류 · ${share.error.ifBlank { share.stage.ifBlank { "-" } }}"
        }
        sb.append("절전 대기: ${if (JarvisPrefs.isPowerSaveStandby(context)) "켜짐" else "꺼짐"} · 같이 보기: $shareText\n")

        val phase = JarvisService.phase.value
        sb.append("음성 인식: ${JarvisService.sttEngineLabel.value} · Gemini Live: ${JarvisService.geminiLiveStatus.value} · 단계: ${phase.label}\n")
        sb.append(
            "자연 목소리: ${if (JarvisPrefs.isNaturalVoice(context)) "켜짐" else "꺼짐"} · " +
                "엣지 목소리: ${JarvisPrefs.getEdgeVoice(context).label} · " +
                "상태: ${NaturalVoice.statusSummary()} · " +
                "Gemini 받아쓰기: ${if (JarvisPrefs.isGeminiStt(context)) "켜짐" else "꺼짐"} · 모델: ${JarvisPrefs.getModel(context)}\n"
        )
        sb.append("API 키: ${if (JarvisPrefs.getApiKey(context).isNotBlank()) "설정됨" else "없음"}\n")
        return sb.toString()
    }

    private fun buildSystemLines(): List<String> {
        val all = try {
            MemoryStore.snapshot()
        } catch (_: Exception) {
            emptyList()
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA)
        return all.filter { it.role == DiaryEntry.ROLE_SYSTEM }
            .sortedBy { it.epochMs }
            .map { e ->
                val ts = if (e.epochMs > 0L) fmt.format(Date(e.epochMs)) else e.time.ifBlank { "--" }
                "[$ts] ${e.note.replace('\n', ' ')}"
            }
    }

    private fun buildExplorerSection(context: Context): String {
        val state = try {
            GlassesExplorerStore.state.value
        } catch (_: Exception) {
            null
        } ?: return ""
        if (state.entries.isEmpty()) return ""
        return try {
            val text = GlassesLogExporter.buildText(context, state, ExportRange.LAST_100, compressDuplicates = true)
            "[안경 탐색기 로그 요약]\n$text"
        } catch (_: Exception) {
            ""
        }
    }

    /** 긴 로그에서 앞쪽 '#' 헤더 몇 줄은 남기고, 나머지는 뒤(최신)에서 maxBytes 안에 드는 만큼만 남긴다. */
    private fun capTail(text: String, maxBytes: Int): String {
        val lines = text.lines()
        val headLines = ArrayList<String>()
        var i = 0
        while (i < lines.size && i < 14 && lines[i].startsWith("#")) {
            headLines.add(lines[i])
            i++
        }
        val headBytes = headLines.sumOf { it.toByteArray(Charsets.UTF_8).size + 1 }
        val remaining = (maxBytes - headBytes - 40).coerceAtLeast(0)
        val tail = ArrayList<String>()
        var used = 0
        for (j in lines.size - 1 downTo i) {
            val b = lines[j].toByteArray(Charsets.UTF_8).size + 1
            if (used + b > remaining) break
            tail.add(lines[j])
            used += b
        }
        tail.reverse()
        val sb = StringBuilder()
        for (h in headLines) sb.append(h).append('\n')
        if (i < lines.size && tail.size < lines.size - i) sb.append("… 앞부분 생략 …\n")
        for (t in tail) sb.append(t).append('\n')
        return sb.toString()
    }

    private fun appVersion(context: Context): String = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        "${info.versionName ?: "?"} ($code)"
    } catch (_: Exception) {
        "?"
    }
}
