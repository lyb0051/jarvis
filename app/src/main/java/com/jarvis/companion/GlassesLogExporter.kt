package com.jarvis.companion

import android.bluetooth.BluetoothDevice
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ExportRange(val label: String, val limit: Int) {
    LAST_100("100줄", 100),
    LAST_500("500줄", 500),
    LAST_2000("2000줄", 2000),
    ALL("전체", Int.MAX_VALUE)
}

enum class ExportFormat(val label: String, val ext: String, val mime: String) {
    TXT("TXT", "txt", "text/plain"),
    CSV("CSV", "csv", "text/csv")
}

/** 안경 탐색기 — 텍스트/CSV 내보내기, 클립보드, 파일 저장·공유 */
object GlassesLogExporter {

    private const val CLIPBOARD_LIMIT_BYTES = 200_000

    private data class Group(val entry: LogEntry, val count: Int, val lastTMs: Long)

    fun tStr(ms: Long): String {
        val safe = if (ms < 0) 0 else ms
        val sec = safe / 1000
        val milli = safe % 1000
        return "$sec.${milli.toString().padStart(3, '0')}"
    }

    private fun absTime(epochMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS z", Locale.KOREA).format(Date(epochMs))

    private fun absTimeCsv(epochMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.KOREA).format(Date(epochMs))

    private fun bondLabel(bond: Int): String = when (bond) {
        BluetoothDevice.BOND_BONDED -> "BONDED"
        BluetoothDevice.BOND_BONDING -> "BONDING"
        BluetoothDevice.BOND_NONE -> "BOND_NONE"
        else -> "UNKNOWN($bond)"
    }

    private fun appVersion(context: Context): String {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val name = info.versionName ?: "?"
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "$name ($code)"
        } catch (e: Exception) {
            "?"
        }
    }

    private fun gattHeaderLines(state: ExplorerState): List<String> {
        val out = ArrayList<String>()
        if (state.services.isEmpty()) {
            out.add("#   (GATT 덤프 없음)")
            return out
        }
        for (svc in state.services) {
            out.add("#   [${svc.shortUuid}] ${svc.label} (${svc.serviceUuid})")
            for (c in svc.characteristics) {
                val props = c.propertyLabels.joinToString("/").ifEmpty { "?" }
                val lbl = GlassesProtocols.charLabel(c.uuid)
                val desc = if (c.descriptors.isEmpty()) "" else " · desc=" + c.descriptors.joinToString(",") { GlassesProtocols.shortUuid(it) }
                out.add("#     ${c.shortUuid} $props | ${c.uuid} | $lbl$desc")
            }
        }
        return out
    }

    private fun headerLines(context: Context, state: ExplorerState): List<String> {
        val out = ArrayList<String>()
        out.add("# 자비스 안경 탐색기 로그 v1")
        out.add("# 기기: ${state.deviceName.ifBlank { "?" }} (${state.deviceMac.ifBlank { "?" }})")
        val startAbs = if (state.connectStartEpochMs > 0) absTime(state.connectStartEpochMs) else "-"
        out.add("# 연결 시작: $startAbs (t=0.000)")
        out.add("# 세션: ${state.sessionId.ifBlank { "-" }}")
        out.add("# 앱: 자비스 ${appVersion(context)}")
        out.add("# 폰: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.SDK_INT}")
        out.add("# MTU: ${state.mtu}  |  본딩: ${bondLabel(state.bondState)}  |  계열 추정: ${GlassesProtocols.familyLabel(state.familyGuess)}")
        out.add("# GATT:")
        out.addAll(gattHeaderLines(state))
        out.add("# 표기: 시각(연결 후 초.밀리초) | 방향(RX/TX/SYS) | UUID 짧은표기 | hex | 라벨/메모")
        out.add("# 중복압축: 연속으로 완전히 같은 (방향+UUID+hex) 패킷은 \"×N (시작~끝)\"으로 묶음")
        return out
    }

    private fun rangeEntries(entries: List<LogEntry>, range: ExportRange): List<LogEntry> {
        return if (range.limit >= entries.size) entries else entries.takeLast(range.limit)
    }

    private fun groupEntries(entries: List<LogEntry>): List<Group> {
        val out = ArrayList<Group>()
        for (e in entries) {
            val prev = out.lastOrNull()
            val prevP = prev?.entry as? PacketEntry
            val canMerge = prev != null && prevP != null && e is PacketEntry &&
                e.direction != LogDirection.SYS &&
                e.direction == prevP.direction &&
                e.charFullUuid == prevP.charFullUuid &&
                e.hex == prevP.hex &&
                e.label == prevP.label &&
                e.note == prevP.note &&
                e.writeStatus == prevP.writeStatus
            if (canMerge) {
                val merged = Group(prev!!.entry, prev.count + 1, e.tRelMs)
                out[out.size - 1] = merged
            } else {
                out.add(Group(e, 1, e.tRelMs))
            }
        }
        return out
    }

    private fun labelNoteText(e: PacketEntry): String {
        val parts = ArrayList<String>()
        e.label?.takeIf { it.isNotBlank() }?.let { parts.add("[$it]") }
        e.note?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        e.writeStatus?.let { parts.add("write_status=$it") }
        return parts.joinToString(" · ")
    }

    private fun textLine(g: Group): String {
        val e = g.entry
        return when (e) {
            is MarkerEntry -> {
                val note = e.note?.let { " | $it" } ?: ""
                "=== ${tStr(e.tRelMs)} | MARKER | ${e.title}$note ==="
            }
            is PacketEntry -> {
                if (e.direction == LogDirection.SYS) {
                    "${tStr(e.tRelMs)} | SYS | - | | ${e.note ?: e.label ?: ""}"
                } else {
                    var last = labelNoteText(e)
                    if (g.count >= 2) {
                        val repeat = "×${g.count} (${tStr(e.tRelMs)}~${tStr(g.lastTMs)})"
                        last = if (last.isEmpty()) repeat else "$last $repeat"
                    }
                    "${tStr(e.tRelMs)} | ${e.direction.name} | ${e.charShortUuid} | ${e.hex} | $last"
                }
            }
        }
    }

    fun buildText(
        context: Context,
        state: ExplorerState,
        range: ExportRange,
        compressDuplicates: Boolean
    ): String {
        val selected = rangeEntries(state.entries, range)
        val groups = if (compressDuplicates) groupEntries(selected) else selected.map { Group(it, 1, it.tRelMs) }
        val sb = StringBuilder()
        for (line in headerLines(context, state)) sb.append(line).append('\n')
        sb.append("# 줄 수: 원본 ${selected.size} → 압축 후 ${groups.size} (중복압축 ${if (compressDuplicates) "ON" else "OFF"})\n")
        sb.append('\n')
        for (g in groups) {
            sb.append(textLine(g)).append('\n')
        }
        return sb.toString()
    }

    private fun csvEscape(value: String): String {
        if (value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')) {
            return "\"" + value.replace("\"", "\"\"") + "\""
        }
        return value
    }

    fun buildCsv(state: ExplorerState): String {
        val sb = StringBuilder()
        sb.append('\uFEFF')
        sb.append("t_ms,t_abs,direction,uuid,char_name,hex,length,label,note,marker_title,repeat_count\n")
        for (e in state.entries) {
            val cols = ArrayList<String>()
            when (e) {
                is MarkerEntry -> {
                    cols.add(e.tRelMs.toString())
                    cols.add(absTimeCsv(e.absEpochMs))
                    cols.add("MARKER")
                    cols.add("")
                    cols.add("")
                    cols.add("")
                    cols.add("0")
                    cols.add("")
                    cols.add(e.note ?: "")
                    cols.add(e.title)
                    cols.add("1")
                }
                is PacketEntry -> {
                    cols.add(e.tRelMs.toString())
                    cols.add(absTimeCsv(e.absEpochMs))
                    cols.add(e.direction.name)
                    cols.add(if (e.direction == LogDirection.SYS) "" else e.charShortUuid)
                    cols.add(if (e.direction == LogDirection.SYS) "" else GlassesProtocols.charLabel(e.charFullUuid))
                    cols.add(e.hex)
                    cols.add(e.byteCount.toString())
                    val lbl = e.label ?: ""
                    val note = buildString {
                        append(e.note ?: "")
                        e.writeStatus?.let { if (isNotEmpty()) append(" "); append("write_status=$it") }
                    }
                    cols.add(lbl)
                    cols.add(note)
                    cols.add("")
                    cols.add("1")
                }
            }
            sb.append(cols.joinToString(",") { csvEscape(it) }).append('\n')
        }
        return sb.toString()
    }

    fun buildForFormat(
        context: Context,
        state: ExplorerState,
        range: ExportRange,
        compressDuplicates: Boolean,
        format: ExportFormat
    ): String {
        return when (format) {
            ExportFormat.TXT -> buildText(context, state, range, compressDuplicates)
            ExportFormat.CSV -> buildCsv(state)
        }
    }

    fun buildGattText(context: Context, state: ExplorerState): String {
        val sb = StringBuilder()
        for (line in headerLines(context, state)) sb.append(line).append('\n')
        return sb.toString()
    }

    fun buildWifiText(state: ExplorerState): String {
        val sb = StringBuilder()
        sb.append("# 자비스 안경 탐색기 — Wi-Fi·HTTP 결과\n")
        sb.append("# 기기: ${state.deviceName.ifBlank { "?" }} (${state.deviceMac.ifBlank { "?" }})\n")
        sb.append("# 세션: ${state.sessionId.ifBlank { "-" }}\n")
        sb.append("# Wi-Fi 상태: ${state.wifiStatus.ifBlank { "-" }}\n")
        sb.append("# 글래스 AP 연결: ${if (state.wifiConnected) state.wifiSsid else "없음"}\n")
        sb.append("# 폰 Wi-Fi: ${state.wifiPhoneSsid.ifBlank { "알 수 없음" }} · IP ${state.wifiPhoneIp.ifBlank { "-" }}\n")
        sb.append("# HTTP 경로 탐색 결과 (${state.probeResults.size}):\n")
        for (r in state.probeResults) {
            if (r.status == 0) {
                sb.append("#   ${r.url} → 오류: ${r.error}\n")
            } else {
                sb.append("#   ${r.url} → ${r.status} · ${r.contentType} · ${r.length}B · ${r.elapsedMs}ms\n")
                if (r.preview.isNotBlank()) sb.append("#     ${r.preview}\n")
            }
        }
        sb.append("# 파일 목록 (${state.remoteFiles.size}):\n")
        for (f in state.remoteFiles) {
            sb.append("#   ${f.name} · ${f.size}B · ${f.timecode} · ${f.url}\n")
        }
        if (state.lastSavedPath.isNotBlank()) sb.append("# 마지막 저장: ${state.lastSavedPath}\n")
        return sb.toString()
    }

    /** 클립보드 복사. 200KB 초과·실패 시 파일 공유를 권하는 메시지를 반환한다. */
    fun copyToClipboard(context: Context, text: String): String {
        val bytes = text.toByteArray(Charsets.UTF_8).size
        if (bytes > CLIPBOARD_LIMIT_BYTES) {
            val kb = bytes / 1024
            return "로그가 커요(${kb}KB > 200KB). '파일로 저장/공유'를 사용해 주세요."
        }
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("자비스 안경 로그", text))
            val lineCount = text.count { it == '\n' }
            "복사됨 (${lineCount}줄, ${bytes / 1024}KB) — 피클 채팅에 붙여넣으세요"
        } catch (e: Exception) {
            "복사 실패: ${e.javaClass.simpleName}. '파일로 저장/공유'를 사용해 주세요."
        }
    }

    fun sanitizeName(raw: String): String {
        val s = raw.trim().replace(Regex("[^A-Za-z0-9._가-힣-]"), "_")
        return s.take(24).ifBlank { "device" }
    }

    fun exportFileName(state: ExplorerState, format: ExportFormat): String {
        val model = sanitizeName(state.deviceName.ifBlank { "glasses" })
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.KOREA).format(Date())
        return "glasses_${model}_${stamp}.${format.ext}"
    }

    fun saveTextFile(context: Context, text: String, fileName: String): File? {
        return try {
            val dir = context.getExternalFilesDir("glasses_logs") ?: File(context.filesDir, "glasses_logs")
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            file.writeText(text, Charsets.UTF_8)
            file
        } catch (e: Exception) {
            null
        }
    }

    fun shareFile(context: Context, file: File, format: ExportFormat, subject: String) {
        val uri: Uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = format.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, "자비스 안경 탐색기 로그 파일입니다. (${file.name}, ${file.length()}B)")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newUri(context.contentResolver, "자비스 안경 로그", uri)
        }
        val chooser = Intent.createChooser(intent, "피클에 로그 보내기")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }
}
