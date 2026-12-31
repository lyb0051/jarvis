package com.jarvis.companion

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 안경 탐색기 화면 (BLE GATT·패킷 로그·Wi-Fi 탐색) — 0.3.9 */
class GlassesExplorerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GlassesBleManager.init(applicationContext)
        setContent {
            JarvisTheme {
                GlassesExplorerScreen(onClose = { finish() })
            }
        }
    }

    override fun onDestroy() {
        GlassesBleManager.disconnect()
        GlassesWifiProbe.disconnect(applicationContext, silent = true)
        // 0.6.4: 탐색기 연결 상태를 바로 내려 GlassesLink가 새 연결을 맺을 수 있게 한다(콜백이 늦게 오거나 안 오는 경우 대비).
        try {
            GlassesExplorerStore.markDisconnected("탐색기 닫힘")
        } catch (_: Exception) {
        }
        // 0.6.1: 탐색기 화면이 닫히면 자비스가 저장된 안경 연결을 이어받는다(탐색기 연결 중 양보했던 것).
        // 0.6.4: GlassesLink가 남아 있던 GATT를 내리고 새 GATT 연결을 맺는다(인계 버그 수정).
        try {
            GlassesLink.onExplorerClosed()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}

private val TAB_LABELS = listOf("기기", "GATT", "로그", "보내기", "Wi-Fi·파일", "내보내기")

@Composable
fun GlassesExplorerScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by GlassesExplorerStore.state.collectAsState()

    var tab by remember { mutableStateOf(0) }
    var showMarkerDialog by remember { mutableStateOf(false) }
    var showShareDialog by remember { mutableStateOf(false) }
    var exportRange by remember { mutableStateOf(ExportRange.LAST_500) }
    var exportCompress by remember { mutableStateOf(true) }
    var exportFormat by remember { mutableStateOf(ExportFormat.TXT) }
    var writeCharUuid by remember { mutableStateOf("") }
    var writeType by remember { mutableStateOf(2) }

    var bleGranted by remember { mutableStateOf(GlassesBleManager.hasBlePermissions(context)) }
    var wifiGranted by remember { mutableStateOf(GlassesWifiProbe.hasWifiPermissions(context)) }

    val bleLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        bleGranted = GlassesBleManager.hasBlePermissions(context)
    }
    val wifiLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        wifiGranted = GlassesWifiProbe.hasWifiPermissions(context)
        GlassesWifiProbe.refreshPhoneWifiInfo(context)
    }

    fun requestBlePermissions() {
        bleLauncher.launch(GlassesBleManager.requiredBlePermissions())
    }

    fun requestWifiPermissions() {
        wifiLauncher.launch(GlassesWifiProbe.requiredWifiPermissions())
    }

    fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(Unit) {
        if (!bleGranted) requestBlePermissions()
    }

    Surface(modifier = Modifier.fillMaxSize()) {
        // 0.6.5: Android 15+ edge-to-edge — 상태 표시줄·내비게이션 바와 겹치지 않게 여백
        Column(modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            // 상단 바
            Surface(tonalElevation = 2.dp) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = onClose) { Text("← 닫기") }
                        Column(modifier = Modifier.weight(1f)) {
                            val title = state.deviceName.ifBlank { "🕶️ 안경 탐색기" }
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                            val macTail = if (state.deviceMac.isNotBlank()) "MAC …${state.deviceMac.takeLast(5)}" else "연결 없음"
                            val rec = if (state.isRecording) "기록 중" else "일시정지"
                            Text(
                                text = "$macTail · ${state.connectionState} · MTU ${state.mtu} · $rec" +
                                    (if (state.dropCount > 0) " · 드롭 ${state.dropCount}" else ""),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                        if (state.sessionId.isNotBlank() || state.connected != null) {
                            TextButton(onClick = {
                                if (state.connected != null) {
                                    GlassesBleManager.disconnect()
                                } else {
                                    GlassesExplorerStore.endSession()
                                }
                            }) { Text("초기화") }
                        }
                    }
                    val status = state.statusMessage
                    if (status.isNotBlank()) {
                        Text(
                            text = status,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 2.dp)
                        )
                    }
                }
            }

            ScrollableTabRow(
                selectedTabIndex = tab,
                edgePadding = 4.dp
            ) {
                TAB_LABELS.forEachIndexed { i, label ->
                    Tab(
                        selected = tab == i,
                        onClick = { tab = i },
                        text = { Text(label, fontSize = 12.sp, maxLines = 1) }
                    )
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    0 -> DeviceTab(
                        state = state,
                        bleGranted = bleGranted,
                        onRequestPermissions = { requestBlePermissions() },
                        onToast = { toast(it) },
                        onOpenGatt = { tab = 1 }
                    )
                    1 -> GattTab(
                        state = state,
                        onSelectWrite = { uuid ->
                            writeCharUuid = uuid
                            tab = 3
                        },
                        onToast = { toast(it) }
                    )
                    2 -> LogTab(
                        state = state,
                        onToast = { toast(it) }
                    )
                    3 -> SendTab(
                        state = state,
                        writeCharUuid = writeCharUuid,
                        onSelectWriteChar = { uuid ->
                            writeCharUuid = uuid
                        },
                        writeType = writeType,
                        onSelectWriteType = { writeType = it },
                        onToast = { toast(it) }
                    )
                    4 -> WifiTab(
                        state = state,
                        wifiGranted = wifiGranted,
                        onRequestPermissions = { requestWifiPermissions() },
                        onToast = { toast(it) }
                    )
                    5 -> ExportTab(
                        state = state,
                        range = exportRange,
                        onRange = { exportRange = it },
                        compress = exportCompress,
                        onCompress = { exportCompress = it },
                        format = exportFormat,
                        onFormat = { exportFormat = it },
                        onToast = { toast(it) }
                    )
                }
            }

            // 하단 고정 액션 바
            Surface(tonalElevation = 3.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { GlassesExplorerStore.setRecording(!state.isRecording) },
                        modifier = Modifier.weight(1f),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                    ) {
                        Text(if (state.isRecording) "■ 중지" else "● 기록", fontSize = 12.sp, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { showMarkerDialog = true },
                        modifier = Modifier.weight(1f),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                    ) {
                        Text("📍 마커", fontSize = 12.sp, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            val text = GlassesLogExporter.buildText(context, state, exportRange, exportCompress)
                            toast(GlassesLogExporter.copyToClipboard(context, text))
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                    ) {
                        Text("📋 복사", fontSize = 12.sp, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { showShareDialog = true },
                        modifier = Modifier.weight(1f),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 8.dp)
                    ) {
                        Text("↗ 공유", fontSize = 12.sp, maxLines = 1)
                    }
                }
            }
        }
    }

    if (showMarkerDialog) {
        MarkerDialog(
            onDismiss = { showMarkerDialog = false },
            onConfirm = { title, note ->
                GlassesExplorerStore.addMarker(title, note.ifBlank { null })
                showMarkerDialog = false
                toast("마커 추가: $title")
            }
        )
    }

    if (showShareDialog) {
        AlertDialog(
            onDismissRequest = { showShareDialog = false },
            title = { Text("저장/공유") },
            text = {
                Column {
                    Text("현재 세션 로그를 파일로 저장하고 공유 시트를 엽니다.", fontSize = 13.sp)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "TXT: 사람이 읽는 형식 (${exportRange.label}, 압축 ${if (exportCompress) "ON" else "OFF"})\nCSV: 원본 그대로, UTF-8 BOM (Excel 호환)",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "로그에 기기 MAC·SSID가 포함될 수 있어요.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        showShareDialog = false
                        scope.launch {
                            saveAndShare(context, state, exportRange, exportCompress, ExportFormat.CSV) { msg -> toast(msg) }
                        }
                    }) { Text("CSV") }
                    TextButton(onClick = {
                        showShareDialog = false
                        scope.launch {
                            saveAndShare(context, state, exportRange, exportCompress, ExportFormat.TXT) { msg -> toast(msg) }
                        }
                    }) { Text("TXT") }
                }
            },
            dismissButton = {
                TextButton(onClick = { showShareDialog = false }) { Text("취소") }
            }
        )
    }
}

suspend fun saveAndShare(
    context: android.content.Context,
    state: ExplorerState,
    range: ExportRange,
    compress: Boolean,
    format: ExportFormat,
    toast: (String) -> Unit
) {
    val (file, message) = withContext(Dispatchers.IO) {
        val text = GlassesLogExporter.buildForFormat(context, state, range, compress, format)
        val name = GlassesLogExporter.exportFileName(state, format)
        val saved = GlassesLogExporter.saveTextFile(context, text, name)
        if (saved == null) {
            null to "파일 저장 실패"
        } else {
            GlassesExplorerStore.setLastSavedPath(saved.absolutePath)
            saved to "저장됨: ${saved.name} (${saved.length() / 1024}KB)"
        }
    }
    toast(message)
    if (file != null) {
        val ok = withContext(Dispatchers.Main) {
            try {
                GlassesLogExporter.shareFile(context, file, format, "자비스 안경 탐색기 로그")
                true
            } catch (e: Exception) {
                false
            }
        }
        if (!ok) toast("공유 시트를 열 수 없어요. 저장 위치: ${file.absolutePath}")
    }
}

@Composable
private fun MarkerDialog(onDismiss: () -> Unit, onConfirm: (String, String) -> Unit) {
    var title by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    val presets = listOf(
        "앞버튼 1회 — 사진",
        "앞버튼 2회 — 볼륨+",
        "앞버튼 3회 — 녹음",
        "뒤버튼 1회 — AI",
        "뒤버튼 길게 — 영상 시작",
        "뒤버튼 1회 — 영상 정지",
        "터치 1회",
        "시작",
        "끝"
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("📍 마커 추가") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text("자주 쓰는 마커", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(modifier = Modifier.height(4.dp))
                presets.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        row.forEach { p ->
                            FilterChip(
                                selected = title == p,
                                onClick = { title = p },
                                label = { Text(p, fontSize = 11.sp) }
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("마커 제목") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("메모(선택)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = title.isNotBlank(),
                onClick = { onConfirm(title.trim(), note.trim()) }
            ) { Text("추가") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("취소") }
        }
    )
}

@Composable
fun DirectionBadge(direction: LogDirection) {
    val (text, color) = when (direction) {
        LogDirection.RX -> "RX" to Color(0xFF1E6FD9)
        LogDirection.TX -> "TX" to Color(0xFFD97706)
        LogDirection.SYS -> "SYS" to MaterialTheme.colorScheme.onSurfaceVariant
        LogDirection.MARKER -> "MKR" to MaterialTheme.colorScheme.tertiary
    }
    Text(
        text = text,
        color = color,
        fontWeight = FontWeight.Bold,
        fontSize = 11.sp
    )
}
