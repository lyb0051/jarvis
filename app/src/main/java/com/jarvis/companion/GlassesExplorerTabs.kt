package com.jarvis.companion

import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private fun bondText(bond: Int): String = when (bond) {
    BluetoothDevice.BOND_BONDED -> "BONDED"
    BluetoothDevice.BOND_BONDING -> "BONDING"
    else -> "NONE"
}

private fun isGlassesName(name: String?): Boolean {
    val n = (name ?: "").lowercase()
    return listOf("m89", "m88", "eyevue", "genimiro", "cyan", "m02", "a02s").any { n.contains(it) }
}

// ---------------- (1) 기기 ----------------

@Composable
fun DeviceTab(
    state: ExplorerState,
    bleGranted: Boolean,
    onRequestPermissions: () -> Unit,
    onToast: (String) -> Unit,
    onOpenGatt: () -> Unit
) {
    val context = LocalContext.current
    val btOn = GlassesBleManager.isBluetoothEnabled(context)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!bleGranted) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("블루투스 권한이 필요해요", fontWeight = FontWeight.SemiBold)
                    Text(
                        "근처 기기(블루투스 스캔·연결) 권한을 허용해야 안경을 찾을 수 있어요.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Button(onClick = onRequestPermissions) { Text("권한 요청") }
                }
            }
        }

        if (!btOn) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(12.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Bluetooth가 꺼져 있어요", fontWeight = FontWeight.SemiBold)
                        Text("설정에서 Bluetooth를 켜 주세요.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = {
                        try {
                            context.startActivity(
                                Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } catch (e: Exception) {
                            onToast("설정을 열 수 없어요")
                        }
                    }) { Text("설정") }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                if (!bleGranted) {
                    onRequestPermissions()
                } else if (state.scanning) {
                    GlassesBleManager.stopScan()
                } else {
                    GlassesBleManager.startScan(context)
                }
            }) {
                Text(if (state.scanning) "스캔 중지" else "스캔 시작")
            }
            OutlinedButton(onClick = onOpenGatt) { Text("GATT 보기") }
        }

        Text(
            "검색된 기기 ${state.devices.size}개 · 10초 후 자동 중지 · RSSI 높은 순",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (state.devices.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "아직 검색된 기기가 없어요.\n안경 전원을 켜고(페어링 대기) 주변의 제조사 앱(Genimiro/EYEVUE)을 종료한 뒤 다시 스캔해 보세요.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        state.devices.forEach { d ->
            val highlight = isGlassesName(d.name)
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = if (highlight) {
                    CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                } else {
                    CardDefaults.cardColors()
                }
            ) {
                Row(
                    modifier = Modifier.padding(10.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = (if (highlight) "★ " else "") + (d.name ?: "(이름 없음)"),
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                        Text(
                            text = "${d.mac} · ${d.rssi}dBm · ${bondText(d.bondState)}",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (d.advertisedServiceUuids.isNotEmpty()) {
                            Text(
                                text = "광고 UUID: " + d.advertisedServiceUuids.joinToString(", ") { GlassesProtocols.shortUuid(it) },
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Button(
                        onClick = {
                            if (!bleGranted) {
                                onRequestPermissions()
                            } else {
                                GlassesBleManager.connectToMac(d.mac)
                                onToast("연결 시도: ${d.name ?: d.mac}")
                            }
                        },
                        enabled = state.connectionState != "CONNECTING"
                    ) { Text("연결") }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("연결 상태", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text(
                    "상태: ${state.connectionState} · MTU ${state.mtu} · 본딩 ${bondText(state.bondState)}",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (state.deviceMac.isNotBlank()) {
                    Text(
                        "세션 기기: ${state.deviceName} (${state.deviceMac}) · 세션 ${state.sessionId}",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { GlassesBleManager.disconnect() },
                        enabled = state.connected != null || state.connectionState == "CONNECTING"
                    ) { Text("연결 해제") }
                    OutlinedButton(
                        onClick = {
                            GlassesBleManager.createBond()
                            onToast("본딩 요청 — 시스템 대화상자를 확인하세요")
                        },
                        enabled = state.connected != null
                    ) { Text("페어링(본딩)") }
                }
                Text(
                    "· 연결 후에는 아무 명령도 자동으로 쓰지 않아요. GATT 탭에서 '전체 구독'을 누른 뒤 안경 버튼을 눌러 보세요.\n· 안경에 쓰기가 막히면(status 5 등) 이 화면에서 페어링을 시도해 보세요.\n· 탐색기 연결 중에는 자비스(마이크)를 잠시 꺼 두는 편이 안전해요.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

// ---------------- (2) GATT ----------------

@Composable
fun GattTab(
    state: ExplorerState,
    onSelectWrite: (String) -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val connected = state.connected != null
    val charTotal = state.services.sumOf { it.characteristics.size }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "GATT 덤프 · ${GlassesProtocols.familyLabel(state.familyGuess)}",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp
                )
                Text(
                    "MTU ${state.mtu} · 서비스 ${state.services.size}개 · 캐릭터리스틱 ${charTotal}개",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = {
                            GlassesBleManager.subscribeAll()
                            onToast("전체 구독 요청 — 로그에서 결과를 확인하세요")
                        },
                        enabled = connected
                    ) { Text("전체 구독") }
                    OutlinedButton(
                        onClick = {
                            GlassesBleManager.readAll()
                            onToast("전체 읽기 요청")
                        },
                        enabled = connected
                    ) { Text("전체 읽기") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = {
                        val text = GlassesLogExporter.buildGattText(context, state)
                        onToast(GlassesLogExporter.copyToClipboard(context, text))
                    }) { Text("GATT 표 복사") }
                    OutlinedButton(
                        onClick = { GlassesBleManager.requestMtu() },
                        enabled = connected
                    ) { Text("MTU 재요청") }
                }
            }
        }

        if (state.services.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    if (connected) "서비스를 찾는 중이에요…" else "안경에 연결하면 모든 서비스/캐릭터리스틱이 여기에 표시됩니다.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        state.services.forEach { svc ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "[${svc.shortUuid}]",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(svc.label, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    }
                    Text(
                        svc.serviceUuid,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    HorizontalDivider()
                    svc.characteristics.forEach { c ->
                        CharRow(c, onSelectWrite)
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun CharRow(c: GattCharInfo, onSelectWrite: (String) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                c.shortUuid,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp
            )
            Spacer(modifier = Modifier.width(6.dp))
            if (c.subscribed) {
                Text("구독중", color = Color(0xFF1E6FD9), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.width(4.dp))
            }
            if (c.blocked) {
                Text("OTA 차단", color = MaterialTheme.colorScheme.error, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
        }
        val label = GlassesProtocols.charLabel(c.uuid)
        if (label.isNotBlank()) {
            Text(label, fontSize = 11.sp)
        }
        Text(
            c.propertyLabels.joinToString(" · ").ifEmpty { "(속성 없음)" },
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            c.uuid,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (c.descriptors.isNotEmpty()) {
            Text(
                "desc: " + c.descriptors.joinToString(", ") { GlassesProtocols.shortUuid(it) },
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        val last = c.lastValueHex
        if (!last.isNullOrEmpty()) {
            Text(
                "값: $last | ${GlassesProtocols.hexAsciiPreview(last)}",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            if (c.readable && !c.blocked) {
                TextButton(onClick = { GlassesBleManager.readChar(c.uuid) }) {
                    Text("읽기", fontSize = 11.sp)
                }
            }
            if (c.subscribable) {
                TextButton(onClick = { GlassesBleManager.subscribeChar(c.uuid) }) {
                    Text(if (c.subscribed) "재구독" else "구독", fontSize = 11.sp)
                }
            }
            if (c.writable && !c.blocked) {
                TextButton(onClick = { onSelectWrite(c.uuid) }) {
                    Text("쓰기 대상 →", fontSize = 11.sp)
                }
            }
        }
    }
}

// ---------------- (3) 로그 ----------------

private data class DisplayRow(val entry: LogEntry, val count: Int, val lastTMs: Long)

private fun hexPreview(hex: String, maxBytes: Int): String {
    if (hex.isEmpty()) return ""
    val parts = hex.split(" ")
    return if (parts.size > maxBytes) parts.take(maxBytes).joinToString(" ") else hex
}

@Composable
fun LogTab(state: ExplorerState, onToast: (String) -> Unit) {
    val listState = rememberLazyListState()
    var dirFilter by remember { mutableStateOf(0) }
    var markerOnly by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var selectedId by remember { mutableStateOf<Long?>(null) }

    val dirLabels = listOf("전체", "RX", "TX", "SYS", "마커")

    val rows = remember(state.entries, dirFilter, markerOnly, search) {
        val filtered = state.entries.filter { e ->
            val dirOk = when (dirFilter) {
                1 -> e.direction == LogDirection.RX
                2 -> e.direction == LogDirection.TX
                3 -> e.direction == LogDirection.SYS
                4 -> e.direction == LogDirection.MARKER
                else -> true
            }
            val markerOk = !markerOnly || e.direction == LogDirection.MARKER
            val q = search.trim()
            val textOk = q.isEmpty() || when (e) {
                is MarkerEntry -> e.title.contains(q, true) || (e.note ?: "").contains(q, true)
                is PacketEntry -> e.hex.contains(q, true) || (e.label ?: "").contains(q, true) ||
                    (e.note ?: "").contains(q, true) || e.charShortUuid.contains(q, true)
            }
            dirOk && markerOk && textOk
        }
        val out = ArrayList<DisplayRow>()
        for (e in filtered) {
            val prev = out.lastOrNull()
            val prevP = prev?.entry as? PacketEntry
            val merge = prev != null && prevP != null && e is PacketEntry &&
                e.direction != LogDirection.SYS &&
                e.direction == prevP.direction &&
                e.charFullUuid == prevP.charFullUuid &&
                e.hex == prevP.hex &&
                e.label == prevP.label &&
                e.note == prevP.note
            if (merge) {
                out[out.size - 1] = DisplayRow(prev!!.entry, prev.count + 1, e.tRelMs)
            } else {
                out.add(DisplayRow(e, 1, e.tRelMs))
            }
        }
        out
    }

    LaunchedEffect(rows.size, state.isFollowing) {
        if (state.isFollowing && rows.isNotEmpty()) {
            listState.scrollToItem(rows.size - 1)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                dirLabels.forEachIndexed { i, label ->
                    FilterChip(
                        selected = dirFilter == i,
                        onClick = { dirFilter = i },
                        label = { Text(label, fontSize = 11.sp) }
                    )
                }
                FilterChip(
                    selected = markerOnly,
                    onClick = { markerOnly = !markerOnly },
                    label = { Text("마커만", fontSize = 11.sp) }
                )
                FilterChip(
                    selected = state.isFollowing,
                    onClick = { GlassesExplorerStore.setFollowing(!state.isFollowing) },
                    label = { Text("따라가기", fontSize = 11.sp) }
                )
            }
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("검색: hex / 라벨 / 메모 / UUID", fontSize = 12.sp) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            Text(
                "표시 ${rows.size}줄 / 원본 ${state.entries.size}줄 · 같은 패킷은 ×N으로 접어 표시 · 줄을 누르면 라벨/메모",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (rows.isEmpty()) {
            Text(
                "아직 기록된 패킷이 없어요.\n연결 → GATT 전체 구독 → 기록 시작 후 안경 버튼을 눌러 보세요.",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp)
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 8.dp)
        ) {
            itemsIndexed(rows, key = { _, r -> r.entry.id }) { _, r ->
                LogRowView(r, onClick = { selectedId = r.entry.id })
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            }
        }
    }

    val selected = selectedId?.let { id -> state.entries.find { it.id == id } }
    if (selected != null) {
        LogDetailDialog(
            entry = selected,
            onDismiss = { selectedId = null },
            onSave = { label, note ->
                GlassesExplorerStore.updateLabel(selected.id, label, note)
                selectedId = null
                onToast("라벨/메모 저장")
            },
            onToast = onToast
        )
    }
}

@Composable
private fun LogRowView(r: DisplayRow, onClick: () -> Unit) {
    val e = r.entry
    when (e) {
        is MarkerEntry -> {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("===", color = MaterialTheme.colorScheme.tertiary, fontWeight = FontWeight.Bold, fontSize = 10.sp)
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = "${GlassesLogExporter.tStr(e.tRelMs)}  ${e.title}" + (e.note?.let { " — $it" } ?: ""),
                    color = MaterialTheme.colorScheme.tertiary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("===", color = MaterialTheme.colorScheme.tertiary, fontWeight = FontWeight.Bold, fontSize = 10.sp)
            }
        }
        is PacketEntry -> {
            if (e.direction == LogDirection.SYS) {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 3.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Text(
                        GlassesLogExporter.tStr(e.tRelMs),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(50.dp)
                    )
                    Text(
                        "SYS",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(30.dp)
                    )
                    Text(
                        e.note ?: e.label ?: "",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 3.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Text(
                        GlassesLogExporter.tStr(e.tRelMs),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        modifier = Modifier.width(50.dp)
                    )
                    DirectionBadge(e.direction)
                    Spacer(modifier = Modifier.width(4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                e.charShortUuid,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp
                            )
                            Text(
                                " ${e.byteCount}B",
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (r.count >= 2) {
                                Text(
                                    " ×${r.count}",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            e.label?.let {
                                Text(
                                    " [$it]",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        val preview = hexPreview(e.hex, 24)
                        Text(
                            text = preview + (if (e.hex.split(" ").size > 24) " …" else ""),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val note = e.note
                        if (!note.isNullOrBlank()) {
                            Text(
                                note,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogDetailDialog(
    entry: LogEntry,
    onDismiss: () -> Unit,
    onSave: (String?, String?) -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    if (entry is MarkerEntry) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("📍 마커") },
            text = {
                Column {
                    Text("${GlassesLogExporter.tStr(entry.tRelMs)} · ${entry.title}", fontWeight = FontWeight.SemiBold)
                    if (!entry.note.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(entry.note ?: "", fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = onDismiss) { Text("닫기") }
            }
        )
        return
    }

    val packet = entry as? PacketEntry ?: return
    var label by remember(packet.id) { mutableStateOf(packet.label ?: "") }
    var note by remember(packet.id) { mutableStateOf(packet.note ?: "") }
    val quickLabels = listOf(
        "배터리 응답", "기기 정보", "사진 버튼", "영상 시작", "영상 정지",
        "오디오 녹음", "AI 대화", "핸드셰이크", "에러/NAK", "기타"
    )
    val ascii = GlassesProtocols.hexAsciiPreview(packet.hex, 64)
    val lineText = "${GlassesLogExporter.tStr(packet.tRelMs)} | ${packet.direction.name} | ${packet.charShortUuid} | ${packet.hex} | ${packet.label ?: ""}${if (!packet.note.isNullOrBlank()) " · ${packet.note}" else ""}"
    val abs = remember(packet.id) {
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.KOREA)
            .format(java.util.Date(packet.absEpochMs))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("로그 줄 상세") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "t=${GlassesLogExporter.tStr(packet.tRelMs)} · $abs",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "${packet.direction.name} · ${packet.charShortUuid} · ${packet.byteCount}B" +
                        (packet.writeStatus?.let { " · write_status=$it" } ?: ""),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    packet.charFullUuid,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text("HEX", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                Text(packet.hex.ifEmpty { "(없음)" }, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                if (ascii.isNotBlank()) {
                    Text("ASCII: $ascii", fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text("빠른 라벨", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    quickLabels.forEach { q ->
                        FilterChip(
                            selected = label == q,
                            onClick = { label = q },
                            label = { Text(q, fontSize = 11.sp) }
                        )
                    }
                }
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("라벨") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("메모") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Spacer(modifier = Modifier.height(4.dp))
                TextButton(onClick = {
                    onToast(GlassesLogExporter.copyToClipboard(context, lineText))
                }) { Text("이 줄 복사") }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(label.trim().ifBlank { null }, note.trim().ifBlank { null }) }) {
                Text("저장")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("닫기") }
        }
    )
}
