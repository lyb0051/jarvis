package com.jarvis.companion

import android.bluetooth.BluetoothGattCharacteristic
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun SendTab(
    state: ExplorerState,
    writeCharUuid: String,
    onSelectWriteChar: (String) -> Unit,
    writeType: Int,
    onSelectWriteType: (Int) -> Unit,
    onToast: (String) -> Unit
) {
    val context = LocalContext.current
    val writableChars = state.services.flatMap { it.characteristics }.filter { it.writable && !it.blocked }
    val selectedChar = writableChars.find { it.uuid.equals(writeCharUuid, true) }

    var hexInput by remember { mutableStateOf("") }
    var confirmRisk by remember { mutableStateOf<String?>(null) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var customPresets by remember { mutableStateOf(GlassesPresets.loadCustom(context)) }

    LaunchedEffect(writableChars.map { it.uuid }.joinToString(",")) {
        if (writableChars.none { it.uuid.equals(writeCharUuid, true) }) {
            val preferred = when (state.familyGuess) {
                "eyevue" -> writableChars.find { it.uuid.startsWith("0000aa13") }
                "heycyan" -> writableChars.find { it.uuid.startsWith("de5bf72a") }
                else -> null
            } ?: writableChars.firstOrNull()
            onSelectWriteChar(preferred?.uuid ?: "")
        }
    }

    LaunchedEffect(selectedChar?.uuid) {
        val c = selectedChar
        if (c != null) {
            val supportsWrite = (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
            onSelectWriteType(
                if (supportsWrite) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            )
        }
    }

    val normalized = GlassesProtocols.normalizeHex(hexInput)
    val bytes = normalized?.let { GlassesProtocols.hexToBytes(it) }
    val maxWrite = state.mtu - 3
    val ascii = if (bytes != null) GlassesProtocols.asciiPreview(bytes, 64) else ""
    val risk = normalized?.let { GlassesProtocols.riskReason(it) }

    fun sendBytes(targetUuid: String, data: ByteArray, type: Int, label: String?, note: String?) {
        if (state.connected == null) {
            onToast("먼저 안경에 연결하세요")
            return
        }
        if (data.size > maxWrite) {
            onToast("MTU-3(${maxWrite}B)보다 길어요 — 청크 분할이 필요해요 (${data.size}B)")
            return
        }
        val c = state.services.flatMap { it.characteristics }.find { it.uuid.equals(targetUuid, true) }
        if (c == null) {
            onToast("이 GATT에 해당 UUID가 없어요: ${GlassesProtocols.shortUuid(targetUuid)}")
            return
        }
        if (c.blocked) {
            onToast("OTA 서비스로의 쓰기는 차단되어 있어요")
            return
        }
        GlassesBleManager.writeHex(targetUuid, data, type, label = label, note = note)
        onToast("전송 대기열에 넣었어요 — 로그에서 TX/status 확인")
    }

    fun sendFromInput() {
        val data = bytes ?: return
        val target = selectedChar ?: return
        sendBytes(target.uuid, data, writeType, label = "수동 전송", note = null)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("대상 캐릭터리스틱 (Writable)", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                if (writableChars.isEmpty()) {
                    Text(
                        if (state.connected == null) "안경에 연결하면 쓰기 가능한 캐릭터리스틱이 여기에 표시됩니다."
                        else "쓰기 가능한 캐릭터리스틱이 없어요. (OTA 서비스는 차단됨)",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        writableChars.forEach { c ->
                            FilterChip(
                                selected = selectedChar?.uuid == c.uuid,
                                onClick = { onSelectWriteChar(c.uuid) },
                                label = {
                                    val lbl = GlassesProtocols.charLabel(c.uuid)
                                    Text(
                                        "${c.shortUuid}" + (if (lbl.isNotBlank()) " $lbl" else ""),
                                        fontSize = 11.sp
                                    )
                                }
                            )
                        }
                    }
                }
                Text("쓰기 타입", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                        onClick = { onSelectWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) },
                        label = { Text("응답 있음(WRITE)", fontSize = 11.sp) }
                    )
                    FilterChip(
                        selected = writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
                        onClick = { onSelectWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) },
                        label = { Text("응답 없음(NO_RESPONSE)", fontSize = 11.sp) }
                    )
                }
                OutlinedTextField(
                    value = hexInput,
                    onValueChange = { hexInput = it },
                    label = { Text("보낼 HEX (예: AB 55 00 03 17 00 17)") },
                    modifier = Modifier.fillMaxWidth()
                )
                if (hexInput.isNotBlank()) {
                    if (normalized == null) {
                        Text("HEX 형식이 아니에요 (짝수 자리, 0-9/A-F, 공백·0x·콤마 허용)", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                    } else {
                        Text(
                            "정규화: $normalized",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp
                        )
                        Text(
                            "${bytes?.size ?: 0}B · MTU-3=${maxWrite}B" +
                                (if ((bytes?.size ?: 0) > maxWrite) " — 너무 김(청크 필요)" else "") +
                                (if (ascii.isNotBlank()) " · ASCII: $ascii" else ""),
                            fontSize = 11.sp,
                            color = if ((bytes?.size ?: 0) > maxWrite) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (risk != null) {
                    Text("⚠ $risk — 전송 전에 확인 대화상자가 뜹니다", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = {
                            if (risk != null) {
                                confirmRisk = risk
                            } else {
                                sendFromInput()
                            }
                        },
                        enabled = state.connected != null && selectedChar != null && bytes != null &&
                            (bytes.size <= maxWrite) && normalized != null
                    ) { Text("전송") }
                    OutlinedButton(
                        onClick = { showSaveDialog = true },
                        enabled = normalized != null && selectedChar != null
                    ) { Text("내 프리셋 저장") }
                }
                Text(
                    "· 같은 명령을 연타하지 않도록 전송 중에는 버튼을 비활성화해요.\n" +
                        "· OTA/JieLi RCSP 서비스는 쓰기 대상에서 제외됩니다.\n" +
                        "· 모든 프리셋은 '후보/미확인' 값이에요. 응답 hex를 보고 판단하세요.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 후보 프리셋
        val sections: List<Pair<String, List<PresetCommand>>> = when (state.familyGuess) {
            "eyevue" -> listOf("EyeVue 후보 프리셋" to GlassesPresets.presetsForFamily("eyevue"))
            "heycyan" -> listOf("HeyCyan 후보 프리셋" to GlassesPresets.presetsForFamily("heycyan"))
            else -> listOf(
                "EyeVue 후보 프리셋" to GlassesPresets.allCandidatePresets().filter { it.family == "eyevue" },
                "HeyCyan 후보 프리셋" to GlassesPresets.allCandidatePresets().filter { it.family == "heycyan" }
            )
        }
        sections.forEach { (title, presets) ->
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            if (state.familyGuess == null) {
                Text(
                    "GATT 계열이 아직 감지되지 않았어요. 연결된 UUID에 맞는 것만 전송됩니다.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            presets.forEach { p ->
                PresetRow(
                    p = p,
                    enabled = state.connected != null,
                    onSend = {
                        val data = GlassesProtocols.hexToBytes(p.hex)
                        if (data == null) {
                            onToast("프리셋 hex 오류: ${p.name}")
                        } else {
                            sendBytes(p.charUuid, data, p.writeType, label = "프리셋: ${p.name}", note = "후보")
                        }
                    }
                )
            }
        }

        // 내 프리셋
        Text("내 프리셋 (${customPresets.size})", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        if (customPresets.isEmpty()) {
            Text("저장한 프리셋이 없어요. 위 입력창에서 HEX를 보내고 '내 프리셋 저장'을 눌러 보세요.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        customPresets.forEach { p ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(10.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(p.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        Text(
                            "${GlassesProtocols.shortUuid(p.charUuid)} · ${p.hex}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = {
                        val data = GlassesProtocols.hexToBytes(p.hex)
                        if (data != null) {
                            sendBytes(p.charUuid, data, p.writeType, label = "내 프리셋: ${p.name}", note = null)
                        }
                    }) { Text("전송") }
                    TextButton(onClick = {
                        GlassesPresets.removeCustom(context, p.id)
                        customPresets = GlassesPresets.loadCustom(context)
                        onToast("내 프리셋 삭제: ${p.name}")
                    }) { Text("삭제") }
                }
            }
        }
    }

    if (confirmRisk != null) {
        AlertDialog(
            onDismissRequest = { confirmRisk = null },
            title = { Text("⚠ 위험할 수 있는 명령") },
            text = { Text("$confirmRisk\n\n정말 전송할까요?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRisk = null
                    sendFromInput()
                }) { Text("전송") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRisk = null }) { Text("취소") }
            }
        )
    }

    if (showSaveDialog) {
        var presetName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("내 프리셋 저장") },
            text = {
                Column {
                    Text("HEX: ${normalized ?: ""}", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    Text("대상: ${selectedChar?.shortUuid ?: ""} · write_type=$writeType", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = presetName,
                        onValueChange = { presetName = it },
                        label = { Text("프리셋 이름") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = presetName.isNotBlank() && normalized != null && selectedChar != null,
                    onClick = {
                        val target = selectedChar
                        val hex = normalized
                        if (target != null && hex != null) {
                            GlassesPresets.addCustom(
                                context,
                                PresetCommand(
                                    id = "custom_${System.currentTimeMillis()}",
                                    name = presetName.trim(),
                                    family = "custom",
                                    charUuid = target.uuid,
                                    hex = hex,
                                    writeType = writeType,
                                    description = "내 프리셋",
                                    unverified = false
                                )
                            )
                            customPresets = GlassesPresets.loadCustom(context)
                            onToast("내 프리셋 저장: ${presetName.trim()}")
                        }
                        showSaveDialog = false
                    }
                ) { Text("저장") }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) { Text("취소") }
            }
        )
    }
}

@Composable
private fun PresetRow(p: PresetCommand, enabled: Boolean, onSend: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(10.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(p.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    if (p.unverified) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("후보", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.tertiary)
                    }
                }
                if (p.description.isNotBlank()) {
                    Text(p.description, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(p.hex, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
            }
            Button(onClick = onSend, enabled = enabled) { Text("전송") }
        }
    }
}
