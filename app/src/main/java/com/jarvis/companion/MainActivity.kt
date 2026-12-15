package com.jarvis.companion

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        JarvisService.loadPersistedMemory(applicationContext)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    JarvisHomeScreen()
                }
            }
        }
    }
}

@Composable
fun JarvisHomeScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isRunning by JarvisService.isRunning.collectAsState()
    val phase by JarvisService.phase.collectAsState()
    val personality by JarvisService.personality.collectAsState()
    val diaryList by JarvisService.diaryList.collectAsState()

    var showDiaryDialog by remember { mutableStateOf(false) }
    var showKeyDialog by remember { mutableStateOf(false) }
    var showBatteryGuide by remember { mutableStateOf(false) }
    var showRemoteDialog by remember { mutableStateOf(false) }
    var isBatteryUnrestricted by remember {
        mutableStateOf(checkBatteryUnrestricted(context))
    }
    var proactiveMinutes by remember {
        mutableStateOf(JarvisPrefs.getProactiveIdleMinutes(context))
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            JarvisService.startService(context)
        }
    }

    fun toggleJarvis() {
        if (isRunning) {
            JarvisService.stopService(context)
        } else {
            val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            val missing = needed.filter {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) {
                JarvisService.startService(context)
            } else {
                permissionLauncher.launch(missing.toTypedArray())
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "자비스",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (isRunning) phase.label else "대기 중 (꺼짐)",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { showBatteryGuide = true }) {
                    Icon(
                        imageVector = Icons.Default.BatteryChargingFull,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("배터리")
                }
                OutlinedButton(onClick = { showKeyDialog = true }) {
                    Icon(
                        imageVector = Icons.Default.Key,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("API 키")
                }
                OutlinedButton(onClick = { showRemoteDialog = true }) {
                    Icon(
                        imageVector = Icons.Default.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("두뇌JSON")
                }
            }
        }

        Button(
            onClick = { toggleJarvis() },
            shape = CircleShape,
            modifier = Modifier.size(190.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isRunning) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.secondaryContainer
                },
                contentColor = if (isRunning) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSecondaryContainer
                }
            )
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = if (isRunning) Icons.Default.Mic else Icons.Default.MicOff,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp)
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (isRunning) "ON" else "OFF",
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "성격 선택",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                JarvisPersonality.entries.forEach { mode ->
                    FilterChip(
                        selected = personality == mode,
                        onClick = { JarvisService.setPersonality(context, mode) },
                        label = { Text(mode.label) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = personality.desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(18.dp))

            Text(
                text = "먼저 말 걸기",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val choices = listOf(0 to "끔") +
                    JarvisPrefs.PROACTIVE_MINUTE_CHOICES.map { it to "${it}분" }
                choices.forEach { choice ->
                    val minutes = choice.first
                    val label = choice.second
                    FilterChip(
                        selected = proactiveMinutes == minutes,
                        onClick = {
                            proactiveMinutes = minutes
                            JarvisPrefs.setProactiveIdleMinutes(context, minutes)
                            JarvisService.refreshTiming(context)
                        },
                        label = { Text(label) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = if (proactiveMinutes == 0) {
                    "먼저 말 걸기 꺼져 있음"
                } else {
                    "${proactiveMinutes}분 조용하면 한마디 · 하루 최대 ${JarvisPrefs.PROACTIVE_DAILY_LIMIT}번 · 밤 11시~아침 7시는 조용히"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedButton(
                onClick = { JarvisService.proactiveNow(context) },
                enabled = isRunning
            ) {
                Text("지금 말 걸어보기")
            }

            Spacer(modifier = Modifier.height(18.dp))

            OutlinedButton(
                onClick = { showDiaryDialog = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(imageVector = Icons.Default.Book, contentDescription = null)
                Spacer(modifier = Modifier.size(8.dp))
                Text("기억 / 일기 보기 (${diaryList.size})")
            }
        }
    }

    if (showBatteryGuide) {
        AlertDialog(
            onDismissRequest = { showBatteryGuide = false },
            title = { Text("갤럭시 배터리 최적화 예외") },
            text = {
                Text(
                    "1. 아래 [설정 열기]를 눌러 배터리 최적화를 해제하세요.\n" +
                        "2. 갤럭시 설정 > 애플리케이션 > 자비스 > 배터리 > [제한 없음]을 선택하세요.\n" +
                        "현재 상태: ${if (isBatteryUnrestricted) "예외 허용됨" else "확인 필요"}"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        requestBatteryExemption(context)
                        isBatteryUnrestricted = checkBatteryUnrestricted(context)
                        showBatteryGuide = false
                    }
                ) {
                    Text("설정 열기")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatteryGuide = false }) {
                    Text("닫기")
                }
            }
        )
    }

    if (showKeyDialog) {
        var keyInput by remember { mutableStateOf(JarvisPrefs.getApiKey(context)) }
        var modelInput by remember { mutableStateOf(JarvisPrefs.getModel(context)) }

        AlertDialog(
            onDismissRequest = { showKeyDialog = false },
            title = { Text("Gemini API 설정") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        label = { Text("Gemini API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = modelInput,
                        onValueChange = { modelInput = it },
                        label = { Text("모델 ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        JarvisPrefs.setApiKey(context, keyInput)
                        JarvisPrefs.setModel(context, modelInput)
                        showKeyDialog = false
                    }
                ) {
                    Text("저장")
                }
            },
            dismissButton = {
                TextButton(onClick = { showKeyDialog = false }) {
                    Text("취소")
                }
            }
        )
    }

    if (showRemoteDialog) {
        var urlInput by remember { mutableStateOf(JarvisPrefs.getConfigUrl(context)) }
        var statusMsg by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showRemoteDialog = false },
            title = { Text("원격 프롬프트 JSON 동기화") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        label = { Text("JSON 설정 URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (statusMsg.isNotBlank()) {
                        Text(statusMsg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            statusMsg = "불러오는 중..."
                            val res = RemoteConfigClient.fetchConfig(urlInput)
                            res.onSuccess { cfg ->
                                JarvisPrefs.saveRemoteConfig(context, urlInput, cfg)
                                JarvisService.appendDiary("원격 성격/말투 설정 업데이트 완료")
                                showRemoteDialog = false
                            }.onFailure { err ->
                                statusMsg = "실패: ${err.message}"
                            }
                        }
                    }
                ) {
                    Text("동기화")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRemoteDialog = false }) {
                    Text("닫기")
                }
            }
        )
    }

    if (showDiaryDialog) {
        AlertDialog(
            onDismissRequest = { showDiaryDialog = false },
            title = { Text("자비스 기억 / 일기") },
            text = {
                if (diaryList.isEmpty()) {
                    Text("아직 기록된 내용이 없습니다.")
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.height(280.dp)
                    ) {
                        items(diaryList) { item ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        text = item.time,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = item.note,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDiaryDialog = false }) {
                    Text("닫기")
                }
            }
        )
    }
}

private fun checkBatteryUnrestricted(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun requestBatteryExemption(context: Context) {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        context.startActivity(intent)
    } else {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}
