package com.jarvis.companion

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------- (5) Wi-Fi·파일 ----------------

private fun isKnownGlassesAp(ssid: String): Boolean {
    val s = ssid.lowercase()
    return listOf("m89", "m88", "eyevue", "genimiro", "heycyan", "cyan", "m02", "a02s").any { s.contains(it) }
}

@Composable
fun WifiTab(
    state: ExplorerState,
    wifiGranted: Boolean,
    onRequestPermissions: () -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ssidInput by remember { mutableStateOf("") }
    var passwordInput by remember { mutableStateOf("") }
    var baseUrlInput by remember { mutableStateOf("http://192.168.169.1") }

    LaunchedEffect(Unit) {
        GlassesWifiProbe.refreshPhoneWifiInfo(context)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("Wi-Fi 상태", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(
                    "폰 Wi-Fi: ${state.wifiPhoneSsid.ifBlank { "알 수 없음" }} · IP ${state.wifiPhoneIp.ifBlank { "-" }}",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "글래스 AP: ${if (state.wifiConnected) state.wifiSsid else "연결 안 됨"}",
                    fontSize = 12.sp,
                    color = if (state.wifiConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (state.wifiStatus.isNotBlank()) {
                    Text(state.wifiStatus, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                }
                if (!wifiGranted) {
                    Text(
                        "Wi-Fi 검색·연결에는 근처 Wi-Fi 기기(Android 13+) 및 위치 권한이 필요해요.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.error
                    )
                    OutlinedButton(onClick = onRequestPermissions) { Text("Wi-Fi 권한 요청") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = {
                        if (!wifiGranted) {
                            onRequestPermissions()
                        } else {
                            scope.launch {
                                GlassesExplorerStore.setWifiStatus("AP 스캔 중…")
                                val list = withContext(Dispatchers.IO) { GlassesWifiProbe.scanAps(context) }
                                GlassesExplorerStore.setApList(list)
                                GlassesExplorerStore.setWifiStatus("주변 AP ${list.size}개 검색됨")
                                GlassesWifiProbe.refreshPhoneWifiInfo(context)
                                if (list.isEmpty()) onToast("AP가 안 보여요 — Wi-Fi와 권한을 확인하세요")
                            }
                        }
                    }) { Text("주변 AP 스캔") }
                    OutlinedButton(onClick = {
                        GlassesWifiProbe.disconnect(context)
                        GlassesWifiProbe.refreshPhoneWifiInfo(context)
                        onToast("Wi-Fi 연결 해제")
                    }) { Text("연결 해제") }
                }
            }
        }

        if (state.apList.isNotEmpty()) {
            Text("주변 AP (${state.apList.size}) — 항목을 누르면 SSID 입력", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            state.apList.forEach { ap ->
                val known = isKnownGlassesAp(ap.ssid)
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = if (known) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                    else CardDefaults.cardColors()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text((if (known) "★ " else "") + ap.ssid, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            Text("${ap.rssi}dBm · ${ap.capabilities}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { ssidInput = ap.ssid }) { Text("선택") }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("글래스 AP 연결", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                OutlinedTextField(
                    value = ssidInput,
                    onValueChange = { ssidInput = it },
                    label = { Text("SSID (예: M89-S_…)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                OutlinedTextField(
                    value = passwordInput,
                    onValueChange = { passwordInput = it },
                    label = { Text("비밀번호 (EyeVue 문헌값: 12345678 — 미확인)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Button(onClick = {
                    if (!wifiGranted) {
                        onRequestPermissions()
                    } else {
                        GlassesWifiProbe.connect(context, ssidInput, passwordInput)
                    }
                }) { Text("연결 (시스템 승인 대화상자)") }
                Text(
                    "· Android 10 이상: WifiNetworkSpecifier로 요청하면 시스템 승인 대화상자가 뜹니다. 승인해야 연결돼요.\n" +
                        "· 모바일 데이터로 요청이 새지 않도록 연결된 네트워크에 프로세스를 바인딩합니다.\n" +
                        "· EyeVue AP 기본 IP 후보: 192.168.169.1 (라이브 192.168.1.254, P2P 192.168.49.207)",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("HTTP 경로 탐색 (사설 IP만)", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                OutlinedTextField(
                    value = baseUrlInput,
                    onValueChange = { baseUrlInput = it },
                    label = { Text("글래스 IP/URL (예: 192.168.169.1)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = {
                            if (GlassesWifiProbe.normalizeBaseUrl(baseUrlInput) == null) {
                                GlassesExplorerStore.setWifiStatus("사설 IP 주소만 입력할 수 있어요 (예: 192.168.169.1)")
                                onToast("사설 IP(192.168.x.x 등)만 허용돼요")
                            } else {
                                scope.launch {
                                    GlassesExplorerStore.setBusy(true)
                                    GlassesExplorerStore.setWifiStatus("HTTP 경로 탐색 중… (경로 ${10}개, 각 2.5초 타임아웃)")
                                    withContext(Dispatchers.IO) {
                                        GlassesWifiProbe.probePaths(context, baseUrlInput.trim(), state.familyGuess)
                                    }
                                    GlassesExplorerStore.setBusy(false)
                                    onToast("HTTP 탐색 완료 — 결과/로그 확인")
                                }
                            }
                        },
                        enabled = !state.busy
                    ) { Text("HTTP 경로 탐색") }
                    OutlinedButton(onClick = {
                        val text = GlassesLogExporter.buildWifiText(state)
                        onToast(GlassesLogExporter.copyToClipboard(context, text))
                    }) { Text("Wi-Fi 결과 복사") }
                }
                Text(
                    "후보 경로: / · /index.html · /DCIM/ · /DCIM/100HUNTI/ · /files/media.config · /files/ · /app/getfilelist · /?custom=1&cmd=3015 · /manifest.json · /cgi-bin/\n" +
                        "라이브 트리거(/?custom=1&cmd=3001&par=1)는 자동 탐색에서 제외했어요.",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (state.probeResults.isNotEmpty()) {
            Text("HTTP 결과 (${state.probeResults.size})", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            state.probeResults.forEach { r ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Text(
                            r.url,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (r.status == 0) {
                            Text("오류: ${r.error}", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                        } else {
                            Text(
                                "${r.status} · ${r.contentType.ifBlank { "-" }} · ${r.length}B · ${r.elapsedMs}ms",
                                fontSize = 11.sp,
                                color = if (r.status in 200..299) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (r.preview.isNotBlank()) {
                                Text(r.preview, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }

        if (state.remoteFiles.isNotEmpty()) {
            Text("파일 목록 (${state.remoteFiles.size})", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            state.remoteFiles.forEach { f ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(8.dp).fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(f.name, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            Text("${f.size}B · ${f.timecode}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(f.url, fontFamily = FontFamily.Monospace, fontSize = 9.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = {
                            scope.launch {
                                onToast("다운로드 중: ${f.name}")
                                val saved = withContext(Dispatchers.IO) { GlassesWifiProbe.downloadFile(context, f) }
                                if (saved != null) {
                                    onToast("저장됨: ${saved.absolutePath}")
                                } else {
                                    onToast("다운로드 실패 — 로그의 SYS 줄 확인")
                                }
                            }
                        }) { Text("다운로드") }
                    }
                }
            }
        }

        if (state.lastSavedPath.isNotBlank()) {
            Text("마지막 저장: ${state.lastSavedPath}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            "· 파일 1개 다운로드 테스트만 지원해요. 삭제 통지(0x44 등)는 보내지 않아요.\n" +
                "· 다른 사람의 기기/공용 네트워크에 연결하지 말고, 본인 소유 안경에만 사용하세요.",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ---------------- (6) 내보내기 ----------------

@Composable
fun ExportTab(
    state: ExplorerState,
    range: ExportRange,
    onRange: (ExportRange) -> Unit,
    compress: Boolean,
    onCompress: (Boolean) -> Unit,
    format: ExportFormat,
    onFormat: (ExportFormat) -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var previewText by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("클립보드 복사 (피클 채팅에 붙여넣기)", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text("줄 수 선택", fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    ExportRange.entries.forEach { r ->
                        FilterChip(
                            selected = range == r,
                            onClick = { onRange(r) },
                            label = { Text(r.label, fontSize = 11.sp) }
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("연속 중복 패킷 ×N 압축", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text("헤더(기기명·MAC·연결 시각·앱 버전·GATT 요약)가 항상 포함됩니다.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = compress, onCheckedChange = onCompress)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = {
                        val text = GlassesLogExporter.buildText(context, state, range, compress)
                        onToast(GlassesLogExporter.copyToClipboard(context, text))
                    }) { Text("복사 (${range.label}${if (compress) ", 압축" else ""})") }
                    OutlinedButton(onClick = {
                        val text = GlassesLogExporter.buildText(context, state, ExportRange.ALL, compress)
                        onToast(GlassesLogExporter.copyToClipboard(context, text))
                    }) { Text("전체 복사") }
                }
                Text(
                    "200KB를 넘으면 클립보드에 넣지 않고 '파일로 저장/공유'를 안내해요.",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("파일 저장 · 공유", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text("형식", fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ExportFormat.entries.forEach { f ->
                        FilterChip(
                            selected = format == f,
                            onClick = { onFormat(f) },
                            label = { Text(f.label, fontSize = 11.sp) }
                        )
                    }
                }
                Text(
                    when (format) {
                        ExportFormat.TXT -> "TXT: 사람이 읽는 형식 (${range.label}, 중복 압축 ${if (compress) "ON" else "OFF"})"
                        ExportFormat.CSV -> "CSV: UTF-8 BOM, 원본 그대로(압축 없음) — Excel 호환"
                    },
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(onClick = {
                    scope.launch {
                        saveAndShare(context, state, range, compress, format, onToast)
                    }
                }) { Text("저장하고 공유 시트 열기") }
                Text(
                    "저장 위치: 앱 전용 폴더(glasses_logs) — 권한 불필요. 공유 시트에서 피클 채팅을 선택하면 파일이 첨부됩니다.\n" +
                        "로그에 기기 MAC·SSID가 포함될 수 있어요.",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (state.lastSavedPath.isNotBlank()) {
                    Text("마지막 저장: ${state.lastSavedPath}", fontSize = 10.sp, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("부분 복사", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = {
                        val text = GlassesLogExporter.buildGattText(context, state)
                        onToast(GlassesLogExporter.copyToClipboard(context, text))
                    }) { Text("GATT 표만 복사") }
                    OutlinedButton(onClick = {
                        val text = GlassesLogExporter.buildWifiText(state)
                        onToast(GlassesLogExporter.copyToClipboard(context, text))
                    }) { Text("Wi-Fi 결과만 복사") }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("미리보기", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                OutlinedButton(onClick = {
                    val full = GlassesLogExporter.buildForFormat(context, state, range, compress, format)
                    val lines = full.lines()
                    previewText = lines.take(30).joinToString("\n") +
                        (if (lines.size > 30) "\n… (총 ${lines.size}줄)" else "")
                }) { Text("미리보기 갱신 (${range.label} · ${format.label})") }
                if (previewText.isNotBlank()) {
                    Text(
                        previewText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        lineHeight = 12.sp
                    )
                }
                HorizontalDivider()
                Text(
                    "현재 세션: ${state.deviceName.ifBlank { "-" }} (${state.deviceMac.ifBlank { "-" }}) · ${state.sessionId.ifBlank { "-" }}\n" +
                        "로그 ${state.entries.size}줄 · 세션 기록 시작 시각 이후의 경과(초.밀리초)로 표기",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
