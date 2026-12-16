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
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 서비스가 아직 안 떴어도 화면을 여는 순간 업데이트 직후 정리가 되도록 여기서도 한 번 확인한다.
        JarvisPrefs.applyPersonaPromptUpgradeIfNeeded(applicationContext)
        JarvisService.loadPersistedMemory(applicationContext)
        setContent {
            JarvisTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    JarvisHomeScreen(lifecycleOwner = this@MainActivity)
                }
            }
        }
    }

    /** 자비스 화면을 보고 있는 동안에는 폰 사용 중으로 보지 않아 주변 반응이 동작한다. */
    override fun onStart() {
        super.onStart()
        JarvisService.setUiVisible(true)
    }

    override fun onStop() {
        JarvisService.setUiVisible(false)
        super.onStop()
    }
}

@Composable
fun JarvisHomeScreen(lifecycleOwner: LifecycleOwner) {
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
    var reaction by remember { mutableStateOf(JarvisPrefs.getReaction(context)) }
    var speechSpeed by remember { mutableStateOf(JarvisPrefs.getSpeechSpeed(context)) }
    var sensitivity by remember { mutableStateOf(JarvisPrefs.getSensitivity(context)) }
    var wakeWordRequired by remember { mutableStateOf(JarvisPrefs.isWakeWordRequired(context)) }
    val micLevel by JarvisService.inputLevel.collectAsState()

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
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(24.dp)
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
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "'자비스'라고 부를 때만 대답해요",
                style = MaterialTheme.typography.bodySmall,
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
            CameraPreviewCard(lifecycleOwner = lifecycleOwner)

            Spacer(modifier = Modifier.height(12.dp))

            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "🕶️ 안경 탐색기",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "스마트 안경의 BLE GATT·패킷·Wi-Fi 경로를 확인해요",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.size(8.dp))
                    OutlinedButton(onClick = {
                        context.startActivity(Intent(context, GlassesExplorerActivity::class.java))
                    }) {
                        Text("열기")
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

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
                        onClick = {
                            JarvisService.setPersonality(context, mode)
                            Toast.makeText(context, "지금부터 ${mode.label} 말투로 말할게", Toast.LENGTH_SHORT).show()
                        },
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
                text = "말 속도",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SpeechSpeed.entries.forEach { speed ->
                    FilterChip(
                        selected = speechSpeed == speed,
                        onClick = {
                            speechSpeed = speed
                            JarvisService.setSpeechSpeed(context, speed)
                        },
                        label = { Text(speed.label) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "기본은 '빠르게'(1.28배)예요 · 바꾸면 바로 적용됩니다",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(18.dp))

            Text(
                text = "주변 반응",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AmbientReaction.entries.forEach { level ->
                    FilterChip(
                        selected = reaction == level,
                        onClick = {
                            reaction = level
                            JarvisPrefs.setReaction(context, level)
                        },
                        label = { Text(level.label) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = reaction.desc + " · 기본은 '끄기'이고, 여러 사람이 대화하는 것처럼 들리면 말을 걸지 않아요",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedButton(
                onClick = { JarvisService.proactiveNow(context) },
                enabled = isRunning
            ) {
                Text("지금 보고 듣고 한마디")
            }

            Spacer(modifier = Modifier.height(18.dp))

            Text(
                text = "마이크 민감도",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MicSensitivity.entries.forEach { level ->
                    FilterChip(
                        selected = sensitivity == level,
                        onClick = {
                            sensitivity = level
                            JarvisService.setSensitivity(context, level)
                        },
                        label = { Text(level.label) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = sensitivity.desc + " · 멀리서 말해도 잡히게 하려면 '멀리'",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "지금 들어오는 소리",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            LinearProgressIndicator(
                progress = { micLevel },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(6.dp))
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "이 막대가 거의 안 움직이면 '멀리'로 바꾸고 다시 말해 보세요",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "호출어 없이 대답",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "기본은 꺼짐 · '자비스'라고 불러야만 대답해요. 켜면 부르지 않아도 말을 받아요.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = !wakeWordRequired,
                    onCheckedChange = { answerWithoutWakeWord ->
                        wakeWordRequired = !answerWithoutWakeWord
                        JarvisPrefs.setWakeWordRequired(context, !answerWithoutWakeWord)
                    }
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "· 다른 앱(피클 통화·전화·녹음)이 마이크를 쓰면 자동으로 양보하고, 끝나면 다시 들어요",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "· '헤이 구글'·'오케이 구글'이라고 하면 구글 어시스턴트를 바로 띄우고 2분 뒤 다시 들어와요",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!Settings.canDrawOverlays(context)) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "· 화면이 꺼졌을 때도 어시스턴트가 바로 뜨려면 '다른 앱 위에 표시'를 허용해 주세요(안 해도 앱은 동작해요)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = {
                        try {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                )
                            )
                        } catch (_: Exception) {
                        }
                    }
                ) {
                    Text("다른 앱 위에 표시 허용")
                }
            }
            Text(
                text = "· 목소리가 기계적으로 들리면 폰 설정 > 일반 > 언어 및 입력 > TTS에서 Google 음성(한국어) 데이터를 설치해 주세요",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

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

/**
 * 실시간 카메라 미리보기 카드.
 *
 * 켜 두면 자비스가 1.5초마다 화면 한 장을 조용히 봐 두고, 호출어로 말을 걸면 그 장면을 함께 본다.
 * 나중에 안경 스트림을 붙일 때도 이 카드의 영상 소스만 바꾸면 된다([JarvisVisionSource]).
 */
@Composable
fun CameraPreviewCard(lifecycleOwner: LifecycleOwner) {
    val context = LocalContext.current
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    val controller = remember { PhoneCameraController(context, lifecycleOwner) }

    var cameraOn by remember { mutableStateOf(false) }
    var facing by remember { mutableStateOf(CameraSelector.LENS_FACING_BACK) }
    var statusText by remember { mutableStateOf("꺼짐 · 켜면 자비스가 이 화면을 같이 봐요") }

    fun lensLabel(target: Int): String =
        if (target == CameraSelector.LENS_FACING_FRONT) "켜짐 · 앞면" else "켜짐 · 뒷면"

    fun openCamera(target: Int) {
        controller.bind(previewView.surfaceProvider, target) { error ->
            if (error == null) {
                cameraOn = true
                facing = target
                statusText = lensLabel(target)
            } else {
                cameraOn = false
                statusText = "카메라를 열 수 없어요: $error"
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            openCamera(facing)
        } else {
            statusText = "카메라 권한을 허용해야 켜져요"
        }
    }

    DisposableEffect(Unit) {
        onDispose { controller.release() }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "카메라 · 자비스의 눈",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            if (cameraOn) {
                                controller.unbind()
                                cameraOn = false
                                statusText = "꺼짐 · 켜면 자비스가 이 화면을 같이 봐요"
                            } else {
                                val granted = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.CAMERA
                                ) == PackageManager.PERMISSION_GRANTED
                                if (granted) {
                                    openCamera(facing)
                                } else {
                                    permissionLauncher.launch(Manifest.permission.CAMERA)
                                }
                            }
                        }
                    ) {
                        Text(if (cameraOn) "끄기" else "켜기")
                    }
                    TextButton(
                        enabled = cameraOn,
                        onClick = {
                            controller.switchLens { error ->
                                if (error == null) {
                                    facing = if (facing == CameraSelector.LENS_FACING_BACK) {
                                        CameraSelector.LENS_FACING_FRONT
                                    } else {
                                        CameraSelector.LENS_FACING_BACK
                                    }
                                    statusText = lensLabel(facing)
                                } else {
                                    statusText = "카메라를 전환할 수 없어요: $error"
                                }
                            }
                        }
                    ) {
                        Text("전환")
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp)
                    .clip(RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center
            ) {
                AndroidView(
                    factory = { previewView },
                    modifier = Modifier.fillMaxSize()
                )
                if (!cameraOn) {
                    Text(
                        text = "카메라 꺼짐",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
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
