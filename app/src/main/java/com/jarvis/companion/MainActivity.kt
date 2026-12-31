package com.jarvis.companion

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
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
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Visibility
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 서비스가 아직 안 떴어도 화면을 여는 순간 업데이트 직후 정리가 되도록 여기서도 한 번 확인한다.
        JarvisPrefs.applyPersonaPromptUpgradeIfNeeded(applicationContext)
        PersonaCopyStore.init(applicationContext)
        JarvisService.loadPersistedMemory(applicationContext)
        LongTermMemory.init(applicationContext)
        MomentMemory.init(applicationContext)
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

/** HUD 패널: 어두운 유리판 + 얇은 하늘색 테두리. 화면의 모든 구역이 이 모양을 쓴다. */
@Composable
fun HudPanel(
    modifier: Modifier = Modifier,
    title: String? = null,
    content: @Composable () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(
                Brush.verticalGradient(listOf(Stark.PanelHigh.copy(alpha = 0.85f), Stark.Panel.copy(alpha = 0.85f)))
            )
            .border(BorderStroke(1.dp, Stark.Arc.copy(alpha = 0.22f)), RoundedCornerShape(18.dp))
            .padding(16.dp)
    ) {
        if (title != null) {
            Text(
                text = title,
                color = Stark.Arc,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 2.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
        }
        content()
    }
}

/**
 * 아크 리액터 ON/OFF 버튼.
 * 켜져 있으면 바깥 고리가 천천히 돌고, 가운데 코어가 목소리 크기에 맞춰 숨 쉬듯 빛난다.
 * 말하는 중·생각 중에는 고리가 더 빨리 돈다.
 */
@Composable
fun ArcReactorButton(
    isRunning: Boolean,
    phase: JarvisState,
    micLevel: Float,
    onClick: () -> Unit
) {
    val transition = rememberInfiniteTransition(label = "arc")
    val spin by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(9000, easing = LinearEasing), RepeatMode.Restart),
        label = "spin"
    )
    val spinFast by transition.animateFloat(
        initialValue = 360f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(2600, easing = LinearEasing), RepeatMode.Restart),
        label = "spinFast"
    )
    val breathe by transition.animateFloat(
        initialValue = 0.85f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1800), RepeatMode.Reverse),
        label = "breathe"
    )
    val level by animateFloatAsState(targetValue = if (isRunning) micLevel else 0f, label = "level")
    val active = isRunning && (phase == JarvisState.THINKING || phase == JarvisState.SPEAKING ||
        phase == JarvisState.COMMAND_LISTENING)
    val glow = if (isRunning) Stark.Arc else Stark.Off
    val accent = if (active) Stark.Gold else glow

    Box(
        modifier = Modifier
            .size(250.dp)
            .clip(CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val c = center
            val r = size.minDimension / 2f
            // 바깥 은은한 빛
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(glow.copy(alpha = if (isRunning) 0.28f * breathe else 0.08f), Color.Transparent),
                    center = c,
                    radius = r
                ),
                radius = r,
                center = c
            )
            // 바깥 고리: 끊어진 12조각, 천천히 회전
            rotate(if (isRunning) spin else 0f, c) {
                val ringR = r * 0.86f
                for (i in 0 until 12) {
                    drawArc(
                        color = glow.copy(alpha = if (isRunning) 0.9f else 0.45f),
                        startAngle = i * 30f + 4f,
                        sweepAngle = 20f,
                        useCenter = false,
                        topLeft = Offset(c.x - ringR, c.y - ringR),
                        size = androidx.compose.ui.geometry.Size(ringR * 2, ringR * 2),
                        style = Stroke(width = r * 0.05f, cap = StrokeCap.Butt)
                    )
                }
            }
            // 가운데 고리: 눈금 + 반대로 도는 금색 호
            val tickR = r * 0.70f
            for (i in 0 until 60) {
                val a = Math.toRadians((i * 6).toDouble())
                val inner = if (i % 5 == 0) tickR * 0.90f else tickR * 0.95f
                drawLine(
                    color = glow.copy(alpha = if (i % 5 == 0) 0.8f else 0.35f),
                    start = Offset(c.x + inner * cos(a).toFloat(), c.y + inner * sin(a).toFloat()),
                    end = Offset(c.x + tickR * cos(a).toFloat(), c.y + tickR * sin(a).toFloat()),
                    strokeWidth = 2f
                )
            }
            rotate(if (isRunning) spinFast else 0f, c) {
                val arcR = r * 0.60f
                drawArc(
                    color = accent.copy(alpha = if (isRunning) 0.95f else 0.3f),
                    startAngle = 0f,
                    sweepAngle = if (active) 110f else 60f,
                    useCenter = false,
                    topLeft = Offset(c.x - arcR, c.y - arcR),
                    size = androidx.compose.ui.geometry.Size(arcR * 2, arcR * 2),
                    style = Stroke(width = r * 0.025f, cap = StrokeCap.Round)
                )
                drawArc(
                    color = accent.copy(alpha = if (isRunning) 0.6f else 0.2f),
                    startAngle = 180f,
                    sweepAngle = if (active) 110f else 60f,
                    useCenter = false,
                    topLeft = Offset(c.x - arcR, c.y - arcR),
                    size = androidx.compose.ui.geometry.Size(arcR * 2, arcR * 2),
                    style = Stroke(width = r * 0.025f, cap = StrokeCap.Round)
                )
            }
            // 코어: 목소리 크기에 맞춰 커지고 밝아진다
            val coreR = r * (0.36f + 0.10f * level.coerceIn(0f, 1f)) * (if (isRunning) breathe else 0.95f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = if (isRunning) {
                        listOf(Stark.ArcCore, Stark.Arc, Stark.ArcSoft.copy(alpha = 0.25f))
                    } else {
                        listOf(Color(0xFF2B3A50), Color(0xFF1A2638), Color(0xFF0F1828))
                    },
                    center = c,
                    radius = coreR
                ),
                radius = coreR,
                center = c
            )
            drawCircle(
                color = glow.copy(alpha = if (isRunning) 0.9f else 0.4f),
                radius = coreR,
                center = c,
                style = Stroke(width = 3f)
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (isRunning) "ONLINE" else "OFFLINE",
                color = if (isRunning) Stark.Night else Stark.TextDim,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                letterSpacing = 3.sp
            )
            Text(
                text = if (isRunning) "탭해서 끄기" else "탭해서 켜기",
                color = if (isRunning) Stark.Night.copy(alpha = 0.75f) else Stark.TextDim.copy(alpha = 0.8f),
                fontSize = 11.sp
            )
        }
    }
}

/** 최근 대화 한 줄씩(내 말 · 자비스 말)을 영화 자막처럼. */
@Composable
fun SubtitlePanel(diaryList: List<DiaryEntry>) {
    val lastJarvis = diaryList.firstOrNull { it.role == DiaryEntry.ROLE_JARVIS }
    val lastMe = diaryList.firstOrNull { it.role == DiaryEntry.ROLE_USER }
    HudPanel(title = "LAST EXCHANGE") {
        if (lastJarvis == null && lastMe == null) {
            Text(
                text = "아직 나눈 얘기가 없어요. 켜고 \"자비스\"라고 불러 보세요.",
                color = Stark.TextDim,
                fontSize = 14.sp
            )
        } else {
            if (lastMe != null) {
                Text(
                    text = lastMe.note.removePrefix("나: "),
                    color = Stark.TextDim,
                    fontSize = 14.sp
                )
                Spacer(modifier = Modifier.height(6.dp))
            }
            if (lastJarvis != null) {
                Text(
                    text = lastJarvis.note.removePrefix("자비스: "),
                    color = Stark.Text,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

/** 성격 고르기: 내장 3장 + 통화 녹음에서 복제한 '성격 카피' 1장. 고른 카드는 금색 테두리. */
@Composable
fun PersonaSelector(
    selected: JarvisPersonality,
    refresh: Int = 0,
    onOpenCopy: () -> Unit = {},
    onSelect: (JarvisPersonality) -> Unit
) {
    val context = LocalContext.current
    val activeCloned = remember(refresh) {
        PersonaCopyStore.init(context)
        PersonaCopyStore.active()
    }
    HudPanel(title = "PERSONALITY") {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            JarvisPersonality.entries.forEach { mode ->
                val isOn = mode == selected
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (isOn) Stark.Gold.copy(alpha = 0.14f) else Stark.Deep)
                        .border(
                            BorderStroke(if (isOn) 1.5.dp else 1.dp, if (isOn) Stark.Gold else Stark.Line),
                            RoundedCornerShape(14.dp)
                        )
                        .clickable { onSelect(mode) }
                        .padding(horizontal = 4.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = mode.label,
                        color = if (isOn) Stark.Gold else Stark.Text,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                    if (mode == JarvisPersonality.CLONED) {
                        Text(
                            text = activeCloned?.name ?: "녹음으로 만들기",
                            color = if (isOn) Stark.Gold else Stark.TextDim,
                            fontSize = 10.sp,
                            maxLines = 1,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        val descText = if (selected == JarvisPersonality.CLONED && activeCloned != null) {
            "${activeCloned.name} · ${activeCloned.summary.ifBlank { selected.desc }}"
        } else {
            selected.desc
        }
        Text(text = descText, color = Stark.TextDim, fontSize = 13.sp)

        // 0.6.1 통화 녹음으로 성격 카피 만들기
        Spacer(modifier = Modifier.height(10.dp))
        OutlinedButton(
            onClick = onOpenCopy,
            modifier = Modifier.fillMaxWidth(),
            border = BorderStroke(1.dp, Stark.Arc.copy(alpha = 0.5f))
        ) {
            Icon(imageVector = Icons.Default.Psychology, contentDescription = null, tint = Stark.Arc)
            Spacer(modifier = Modifier.width(8.dp))
            Text("통화 녹음으로 성격 만들기", color = Stark.Arc, fontSize = 13.sp)
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            "통화 녹음에서 말투·성격·목소리를 뽑아 새 성격으로 저장해요",
            color = Stark.TextDim,
            fontSize = 11.sp
        )

        // 0.4.7 우리 사이(친밀도)
        val stage = remember(refresh) { Intimacy.stage(context) }
        val progress = remember(refresh) { Intimacy.progress(context) }
        Spacer(modifier = Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("우리 사이", color = Stark.TextDim, fontSize = 12.sp)
            Spacer(modifier = Modifier.width(8.dp))
            Text(stage.label, color = Stark.Gold, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Spacer(modifier = Modifier.width(8.dp))
            Text("${stage.level}/4", color = Stark.TextDim, fontSize = 12.sp)
        }
        Spacer(modifier = Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Stark.Line)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(if (stage.next == null) 1f else progress)
                    .height(6.dp)
                    .background(Stark.Gold)
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            if (stage.next == null) "말 안 해도 통하는 사이예요" else "같이 얘기하고 추억이 쌓일수록 조금씩 가까워져요",
            color = Stark.TextDim,
            fontSize = 12.sp
        )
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
    val micLevel by JarvisService.inputLevel.collectAsState()
    val hasApiKey = JarvisPrefs.getApiKey(context).isNotBlank()
    val appVersion = remember { appVersionText(context) }

    // 0.6.2: 하단 메뉴 3칸 — 홈 / 안경 / 설정. (기록 보기는 홈의 MEMORY 버튼 그대로)
    var tab by rememberSaveable { mutableStateOf(0) }
    var showDiaryDialog by remember { mutableStateOf(false) }
    var showKeyDialog by remember { mutableStateOf(false) }
    var showBatteryGuide by remember { mutableStateOf(false) }
    var showRemoteDialog by remember { mutableStateOf(false) }
    var personaTick by remember { mutableStateOf(0) }
    var isBatteryUnrestricted by remember {
        mutableStateOf(checkBatteryUnrestricted(context))
    }
    var reaction by remember { mutableStateOf(JarvisPrefs.getReaction(context)) }
    var speechSpeed by remember { mutableStateOf(JarvisPrefs.getSpeechSpeed(context)) }
    var sensitivity by remember { mutableStateOf(JarvisPrefs.getSensitivity(context)) }
    var wakeWordRequired by remember { mutableStateOf(JarvisPrefs.isWakeWordRequired(context)) }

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

    val personaCopyLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { personaTick++ }

    // 0.6.2: '같이 보기' 시작 전에 근처 Wi-Fi 기기 권한을 실제로 요청한다.
    // (0.6.1 실기에서 이 권한이 없어 P2P 피어 검색이 조용히 실패했다.)
    val wifiPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (GlassesLivePreview.hasWifiPermissions(context)) {
            JarvisService.startShare(context)
        } else {
            Toast.makeText(
                context,
                "근처 Wi-Fi 기기 권한을 허용해야 안경 영상이 연결돼요",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun startShareWithPermission() {
        if (GlassesLivePreview.hasWifiPermissions(context)) {
            JarvisService.startShare(context)
        } else {
            wifiPermLauncher.launch(GlassesLivePreview.requiredWifiPermissions())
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
            // 순간 기억에 '어디서'를 남기려고 위치 권한을 처음 한 번만 물어본다(거절해도 앱은 그대로 동작).
            val prefs = context.getSharedPreferences("jarvis_ui", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("location_asked", false)) {
                prefs.edit().putBoolean("location_asked", true).apply()
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
                needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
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

    fun selectPersona(mode: JarvisPersonality) {
        if (mode == JarvisPersonality.CLONED && PersonaCopyStore.active(context) == null) {
            // 아직 복제 성격이 없으면 카드를 눌렀을 때 바로 '성격 카피' 만들기 화면으로
            personaCopyLauncher.launch(Intent(context, PersonaCopyActivity::class.java))
        } else {
            JarvisService.setPersonality(context, mode)
            Toast.makeText(
                context,
                "지금부터 ${JarvisService.personalityLabel(mode)} 말투로 말할게",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF0B2236), Stark.Night),
                    center = Offset(540f, 520f),
                    radius = 1400f
                )
            )
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 0.6.5: Android 15+ edge-to-edge — 상태 표시줄 아래로 내용이 들어가지 않게 상단 여백을 띄운다.
            Box(modifier = Modifier.weight(1f).fillMaxWidth().statusBarsPadding()) {
                when (tab) {
                    0 -> HomeTab(
                        isRunning = isRunning,
                        phase = phase,
                        personality = personality,
                        diaryList = diaryList,
                        micLevel = micLevel,
                        hasApiKey = hasApiKey,
                        personaTick = personaTick,
                        lifecycleOwner = lifecycleOwner,
                        onToggle = { toggleJarvis() },
                        onOpenSettings = { tab = 2 },
                        onOpenApiKey = { showKeyDialog = true },
                        onOpenDiary = { showDiaryDialog = true },
                        onOpenPersonaCopy = {
                            personaCopyLauncher.launch(Intent(context, PersonaCopyActivity::class.java))
                        },
                        onSelectPersona = { selectPersona(it) },
                        onStartShare = { startShareWithPermission() }
                    )
                    1 -> GlassesTab(
                        onOpenExplorer = {
                            context.startActivity(Intent(context, GlassesExplorerActivity::class.java))
                        },
                        onStartShare = { startShareWithPermission() }
                    )
                    else -> SettingsTab(
                        isRunning = isRunning,
                        speechSpeed = speechSpeed,
                        onSpeechSpeed = {
                            speechSpeed = it
                            JarvisService.setSpeechSpeed(context, it)
                        },
                        reaction = reaction,
                        onReaction = {
                            reaction = it
                            JarvisPrefs.setReaction(context, it)
                        },
                        sensitivity = sensitivity,
                        onSensitivity = {
                            sensitivity = it
                            JarvisService.setSensitivity(context, it)
                        },
                        micLevel = micLevel,
                        wakeWordRequired = wakeWordRequired,
                        onWakeWordRequired = {
                            wakeWordRequired = it
                            JarvisPrefs.setWakeWordRequired(context, it)
                        },
                        onBattery = { showBatteryGuide = true },
                        onApiKey = { showKeyDialog = true },
                        onRemote = { showRemoteDialog = true },
                        onOpenPersonaCopy = {
                            personaCopyLauncher.launch(Intent(context, PersonaCopyActivity::class.java))
                        },
                        appVersion = appVersion
                    )
                }
            }
            JarvisBottomBar(selected = tab, onSelect = { tab = it })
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
                    Text(
                        "모델이 없어지면 자동으로 ${GeminiClient.FALLBACK_MODEL}로 바꿔 시도해요.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Stark.TextDim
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
        var urlInput by remember {
            mutableStateOf(JarvisPrefs.getConfigUrl(context).ifBlank { JarvisPrefs.DEFAULT_CONFIG_URL })
        }
        var statusMsg by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showRemoteDialog = false },
            title = { Text("자비스 두뇌 업데이트") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "성격·말투 설명서를 인터넷에서 새로 받아와요. 앱을 다시 설치하지 않아도 말투가 바뀌어요. 보통은 그냥 [동기화]만 누르면 돼요.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Stark.TextDim
                    )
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
        var showSystem by remember { mutableStateOf(false) }
        val facts = LongTermMemory.facts()
        val moments = MomentMemory.list()
        var clipsVersion by remember { mutableStateOf(0) }
        val clips = remember(clipsVersion) {
            VoiceClipStore.init(context)
            VoiceClipStore.list()
        }
        val shown = if (showSystem) diaryList else diaryList.filter { it.role != DiaryEntry.ROLE_SYSTEM }
        AlertDialog(
            onDismissRequest = { showDiaryDialog = false },
            title = { Text("자비스의 기억") },
            text = {
                LazyColumn(
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.height(420.dp)
                ) {
                    item {
                        Text(
                            "목소리 클립 (범블비 모드)",
                            color = Stark.Gold,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                    }
                    if (clips.isEmpty()) {
                        item {
                            Text(
                                "아직 없어요. 자비스한테 웃긴 말을 하거나 \"방금 거 저장해\"라고 하면 남겨요.",
                                color = Stark.TextDim,
                                fontSize = 13.sp
                            )
                        }
                    } else {
                        items(clips) { c ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Stark.Deep)
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(onClick = { Thread { VoiceClipStore.play(c) }.start() }) {
                                    Text("▶", color = Stark.Arc)
                                }
                                Text(
                                    text = "\"${c.text}\"",
                                    color = Stark.Text,
                                    fontSize = 14.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = {
                                    VoiceClipStore.delete(c.id)
                                    clipsVersion++
                                }) {
                                    Text("지우기", color = Stark.TextDim, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                    item {
                        Text(
                            "기억해 둔 순간",
                            color = Stark.Gold,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                    }
                    if (moments.isEmpty()) {
                        item {
                            Text(
                                "아직 없어요. 주차한 곳, 누구 만난 일, 맛집처럼 기억할 만한 순간이면 자비스가 알아서 사진과 함께 남겨요.",
                                color = Stark.TextDim,
                                fontSize = 13.sp
                            )
                        }
                    } else {
                        items(moments.take(60)) { m ->
                            MomentRow(m)
                        }
                    }
                    item {
                        Text(
                            "기억하고 있는 것",
                            color = Stark.Gold,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                    }
                    if (facts.isEmpty()) {
                        item {
                            Text(
                                "아직 정리된 기억이 없어요. 대화가 몇 번 쌓이거나 \"이거 기억해\"라고 하면 정리해요.",
                                color = Stark.TextDim,
                                fontSize = 13.sp
                            )
                        }
                    } else {
                        items(facts) { fact ->
                            Text("· $fact", color = Stark.Text, fontSize = 14.sp)
                        }
                    }
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "대화 기록",
                                color = Stark.Gold,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                                modifier = Modifier.weight(1f)
                            )
                            FilterChip(
                                selected = showSystem,
                                onClick = { showSystem = !showSystem },
                                label = { Text("시스템 기록", fontSize = 12.sp) }
                            )
                        }
                    }
                    if (shown.isEmpty()) {
                        item { Text("아직 기록된 내용이 없습니다.", color = Stark.TextDim) }
                    } else {
                        items(shown) { item ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        text = item.time,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = item.note,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = when (item.role) {
                                            DiaryEntry.ROLE_JARVIS -> Stark.Arc
                                            DiaryEntry.ROLE_USER -> Stark.Text
                                            else -> Stark.TextDim
                                        }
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

/** 0.6.2 하단 메뉴 바 — 홈 / 안경 / 설정 3칸. */
@Composable
private fun JarvisBottomBar(selected: Int, onSelect: (Int) -> Unit) {
    val items = listOf(
        Triple(0, "홈", Icons.Default.Home),
        Triple(1, "안경", Icons.Default.Visibility),
        Triple(2, "설정", Icons.Default.Settings)
    )
    Surface(color = Stark.Deep, tonalElevation = 0.dp) {
        // 0.6.5: 갤럭시 3버튼 내비게이션 바와 겹치지 않게 하단 시스템 바 높이만큼 띄운다(배경색은 그대로 아래까지 채움).
        Column(modifier = Modifier.navigationBarsPadding()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(Stark.Line)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items.forEach { (index, label, icon) ->
                    val on = selected == index
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (on) Stark.Arc.copy(alpha = 0.10f) else Color.Transparent)
                            .clickable { onSelect(index) }
                            .padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = label,
                            tint = if (on) Stark.Arc else Stark.TextDim,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = label,
                            color = if (on) Stark.Arc else Stark.TextDim,
                            fontSize = 11.sp,
                            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                }
            }
        }
    }
}

/** 홈 탭: 전원(아크 리액터)·자막·성격·같이 보기(카메라/안경 미리보기)·기억. */
@Composable
private fun HomeTab(
    isRunning: Boolean,
    phase: JarvisState,
    personality: JarvisPersonality,
    diaryList: List<DiaryEntry>,
    micLevel: Float,
    hasApiKey: Boolean,
    personaTick: Int,
    lifecycleOwner: LifecycleOwner,
    onToggle: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenApiKey: () -> Unit,
    onOpenDiary: () -> Unit,
    onOpenPersonaCopy: () -> Unit,
    onSelectPersona: (JarvisPersonality) -> Unit,
    onStartShare: () -> Unit
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // 머리말
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "J.A.R.V.I.S.",
                    color = Stark.Text,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 24.sp,
                    letterSpacing = 4.sp
                )
                Text(
                    text = "${JarvisService.personalityLabel(personality)} · ${if (isRunning) phase.label else "꺼져 있어요"}",
                    color = if (isRunning) Stark.Arc else Stark.TextDim,
                    fontSize = 13.sp
                )
            }
            TextButton(onClick = onOpenSettings) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "설정 화면으로",
                    tint = Stark.TextDim
                )
            }
        }

        if (!hasApiKey) {
            HudPanel {
                Text(
                    text = "먼저 Gemini API 키를 넣어 주세요. 키가 없으면 불러도 대답을 못 해요.",
                    color = Stark.Gold,
                    fontSize = 14.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = onOpenApiKey,
                    colors = ButtonDefaults.buttonColors(containerColor = Stark.Gold, contentColor = Stark.Night)
                ) {
                    Text("API 키 넣기")
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        ArcReactorButton(
            isRunning = isRunning,
            phase = phase,
            micLevel = micLevel,
            onClick = onToggle
        )
        Text(
            text = if (isRunning) "\"자비스\" 또는 \"피크라\"라고 부르면 '띵' 하고 들어요" else "켜 두면 화면이 꺼져도 곁에 있어요",
            color = Stark.TextDim,
            fontSize = 13.sp,
            textAlign = TextAlign.Center
        )

        SubtitlePanel(diaryList)

        PersonaSelector(
            selected = personality,
            refresh = diaryList.size + personaTick,
            onOpenCopy = onOpenPersonaCopy,
            onSelect = onSelectPersona
        )

        CameraPreviewCard(lifecycleOwner = lifecycleOwner, onStartGlasses = onStartShare)

        HudPanel(title = "MEMORY") {
            val facts = LongTermMemory.facts()
            val momentCount = MomentMemory.list().size
            Text(
                text = if (facts.isEmpty() && momentCount == 0) {
                    "대화하다 보면 자비스가 알아서 기억할 순간과 영빈에 대한 것들을 여기 모아요."
                } else {
                    "기억하는 것 ${facts.size}가지 · 순간 ${momentCount}장 · 대화 ${diaryList.count { it.role != DiaryEntry.ROLE_SYSTEM }}줄"
                },
                color = Stark.TextDim,
                fontSize = 13.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = onOpenDiary,
                modifier = Modifier.fillMaxWidth(),
                border = BorderStroke(1.dp, Stark.Arc.copy(alpha = 0.5f))
            ) {
                Icon(imageVector = Icons.Default.Psychology, contentDescription = null, tint = Stark.Arc)
                Spacer(modifier = Modifier.width(8.dp))
                Text("기억 · 대화 기록 보기", color = Stark.Arc)
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
    }
}

/** 안경 탭: 안경 연결 상태 · 탐색기 · 같이 보기(실시간 영상) 상태와 시작/종료. */
@Composable
private fun GlassesTab(
    onOpenExplorer: () -> Unit,
    onStartShare: () -> Unit
) {
    val context = LocalContext.current
    val shareStatus by GlassesLivePreview.status.collectAsState()
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(1500L)
            tick++
        }
    }
    val glassesSummary = remember(tick) { GlassesLink.statusSummary() }
    val glassesConnected = remember(tick) { GlassesLink.isConnected() }
    val savedMac = remember(tick) { GlassesLink.savedMac }
    val wifiPermGranted = remember(tick) { GlassesLivePreview.hasWifiPermissions(context) }
    val phoneWifiOn = remember(tick) { GlassesLivePreview.isPhoneWifiEnabled(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "안경",
                color = Stark.Text,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 24.sp,
                letterSpacing = 4.sp
            )
            Text(
                text = if (glassesConnected) "안경 연결됨" else "안경 연결 안 됨",
                color = if (glassesConnected) Stark.Arc else Stark.TextDim,
                fontSize = 13.sp
            )
        }

        HudPanel(title = "GLASSES") {
            Text(
                text = if (glassesConnected) "연결됨" else "끊김",
                color = if (glassesConnected) Stark.Arc else Stark.TextDim,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(text = glassesSummary, color = Stark.Text, fontSize = 13.sp)
            if (savedMac.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(text = "저장된 안경 MAC: …${savedMac.takeLast(5)}", color = Stark.TextDim, fontSize = 11.sp)
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        GlassesLink.connectSaved(context)
                        tick++
                    },
                    enabled = savedMac.isNotBlank()
                ) {
                    Text("다시 연결", fontSize = 12.sp)
                }
                OutlinedButton(onClick = { tick++ }) {
                    Text("새로고침", fontSize = 12.sp)
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = onOpenExplorer,
                modifier = Modifier.fillMaxWidth(),
                border = BorderStroke(1.dp, Stark.Arc.copy(alpha = 0.5f))
            ) {
                Text("안경 탐색기 열기 (BLE · Wi-Fi 신호 확인)", color = Stark.Arc)
            }
        }

        HudPanel(title = "같이 보기 · 실시간 영상") {
            val shareLine = when (shareStatus.state) {
                ShareState.CONNECTING -> "연결 중… ${shareStatus.stage}"
                ShareState.STREAMING -> "보는 중 · ${shareStatus.source} · 프레임 ${shareStatus.frames}"
                ShareState.ERROR -> "연결 실패"
                ShareState.OFF -> "꺼져 있음"
            }
            Text(
                text = shareLine,
                color = when (shareStatus.state) {
                    ShareState.STREAMING -> Stark.Arc
                    ShareState.ERROR -> Stark.Gold
                    else -> Stark.Text
                },
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp
            )
            if (shareStatus.state == ShareState.ERROR && shareStatus.error.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(text = shareStatus.error, color = Stark.Gold, fontSize = 12.sp)
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "폰 Wi-Fi: ${if (phoneWifiOn) "켜짐" else "꺼짐 — Wi-Fi를 켜야 연결돼요"}",
                color = if (phoneWifiOn) Stark.TextDim else Stark.Gold,
                fontSize = 12.sp
            )
            Text(
                text = "근처 Wi-Fi 기기 권한: ${if (wifiPermGranted) "허용됨" else "필요 — 같이 보기를 누르면 물어봐요"}",
                color = if (wifiPermGranted) Stark.TextDim else Stark.Gold,
                fontSize = 12.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
            if (shareStatus.isActive) {
                OutlinedButton(
                    onClick = { JarvisService.stopShare(context) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("그만 보기")
                }
            } else {
                Button(
                    onClick = onStartShare,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Stark.Arc, contentColor = Stark.Night)
                ) {
                    Text("같이 보기 시작 (안경 실시간 영상)")
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "'같이 보자'라고 말해도 시작돼요. 실시간 영상 화면은 [홈] 탭의 VISION 카드에 나와요.",
                color = Stark.TextDim,
                fontSize = 11.sp
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
    }
}

/** 설정 탭: 설정 전부 + 버전 + 맨 아래 진단 로그 복사(0.6.1 동작 그대로). */
@Composable
private fun SettingsTab(
    isRunning: Boolean,
    speechSpeed: SpeechSpeed,
    onSpeechSpeed: (SpeechSpeed) -> Unit,
    reaction: AmbientReaction,
    onReaction: (AmbientReaction) -> Unit,
    sensitivity: MicSensitivity,
    onSensitivity: (MicSensitivity) -> Unit,
    micLevel: Float,
    wakeWordRequired: Boolean,
    onWakeWordRequired: (Boolean) -> Unit,
    onBattery: () -> Unit,
    onApiKey: () -> Unit,
    onRemote: () -> Unit,
    onOpenPersonaCopy: () -> Unit,
    appVersion: String
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "설정",
                color = Stark.Text,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 24.sp,
                letterSpacing = 4.sp
            )
            Text(text = "자비스 $appVersion", color = Stark.TextDim, fontSize = 13.sp)
        }

        SettingsPanel(
            isRunning = isRunning,
            speechSpeed = speechSpeed,
            onSpeechSpeed = onSpeechSpeed,
            reaction = reaction,
            onReaction = onReaction,
            sensitivity = sensitivity,
            onSensitivity = onSensitivity,
            micLevel = micLevel,
            wakeWordRequired = wakeWordRequired,
            onWakeWordRequired = onWakeWordRequired,
            onBattery = onBattery,
            onApiKey = onApiKey,
            onRemote = onRemote,
            onOpenPersonaCopy = onOpenPersonaCopy
        )

        // 0.6.1: 맨 아래 단독 '진단 로그 복사' — 다른 화면에 들어가지 않고 한 번에 복사(0.6.2에서 설정 탭 맨 아래로 옮김)
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                Toast.makeText(context, DiagnosticsLog.copy(context), Toast.LENGTH_SHORT).show()
            },
            modifier = Modifier.fillMaxWidth(),
            border = BorderStroke(1.dp, Stark.Arc.copy(alpha = 0.5f))
        ) {
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = null,
                tint = Stark.Arc,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("진단 로그 복사", color = Stark.Arc)
        }
        Spacer(modifier = Modifier.height(12.dp))
    }
}

private fun appVersionText(context: Context): String = try {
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

/** 설정 묶음 — 0.6.2부터 설정 탭 화면 전체에 들어간다. */
@Composable
fun SettingsPanel(
    isRunning: Boolean,
    speechSpeed: SpeechSpeed,
    onSpeechSpeed: (SpeechSpeed) -> Unit,
    reaction: AmbientReaction,
    onReaction: (AmbientReaction) -> Unit,
    sensitivity: MicSensitivity,
    onSensitivity: (MicSensitivity) -> Unit,
    micLevel: Float,
    wakeWordRequired: Boolean,
    onWakeWordRequired: (Boolean) -> Unit,
    onBattery: () -> Unit,
    onApiKey: () -> Unit,
    onRemote: () -> Unit,
    onOpenPersonaCopy: () -> Unit = {}
) {
    val context = LocalContext.current
    HudPanel(title = "SETTINGS") {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = onBattery,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
            ) {
                Icon(Icons.Default.BatteryChargingFull, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.size(3.dp))
                Text("배터리", fontSize = 13.sp, maxLines = 1)
            }
            OutlinedButton(
                onClick = onApiKey,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
            ) {
                Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.size(3.dp))
                Text("API 키", fontSize = 13.sp, maxLines = 1)
            }
            OutlinedButton(
                onClick = onRemote,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
            ) {
                Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.size(3.dp))
                Text("두뇌", fontSize = 13.sp, maxLines = 1)
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
        var naturalVoice by remember { mutableStateOf(JarvisPrefs.isNaturalVoice(context)) }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("자연스러운 목소리 (엣지 무료)", color = Stark.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                SettingHint("사람 같은 AI 목소리로 말해요. 인터넷으로 엣지(Edge) 무료 목소리를 받아 재생해요 — 한도·API 키 없이 써요. 끄면 폰 기본 목소리")
            }
            Switch(
                checked = naturalVoice,
                onCheckedChange = {
                    naturalVoice = it
                    JarvisPrefs.setNaturalVoice(context, it)
                }
            )
        }

        // 0.6.3: 목소리 선택 — 성격(3종·성격 카피)과 완전히 별개. 성격을 바꿔도 여기서 고른 목소리는 그대로다.
        SettingTitle("목소리")
        var edgeVoice by remember { mutableStateOf(JarvisPrefs.getEdgeVoice(context)) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EdgeVoice.entries.forEach { v ->
                FilterChip(
                    selected = edgeVoice == v,
                    onClick = {
                        edgeVoice = v
                        JarvisPrefs.setEdgeVoice(context, v)
                    },
                    label = { Text(v.label, fontSize = 12.sp) }
                )
            }
        }
        SettingHint(
            "${edgeVoice.desc} · 성격을 바꿔도 이 목소리는 바뀌지 않아요" +
                if (edgeVoice == EdgeVoice.HYUNSU) " · Hyunsu는 서버 상태에 따라 가끔 연결이 끊겨 그 문장을 건너뛸 수 있어요" else ""
        )

        SettingTitle("음성 인식 엔진")
        var sttEngine by remember { mutableStateOf(JarvisPrefs.getSttEngine(context)) }
        val engineLabel by JarvisService.sttEngineLabel.collectAsState()
        val geminiLiveStatus by JarvisService.geminiLiveStatus.collectAsState()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = sttEngine == JarvisPrefs.STT_ENGINE_AUTO,
                onClick = {
                    sttEngine = JarvisPrefs.STT_ENGINE_AUTO
                    JarvisPrefs.setSttEngine(context, sttEngine)
                    JarvisService.refreshTiming(context)
                },
                label = { Text("자동 (Gemini Live)", fontSize = 12.sp) }
            )
            FilterChip(
                selected = sttEngine == JarvisPrefs.STT_ENGINE_VOSK,
                onClick = {
                    sttEngine = JarvisPrefs.STT_ENGINE_VOSK
                    JarvisPrefs.setSttEngine(context, sttEngine)
                    JarvisService.refreshTiming(context)
                },
                label = { Text("오프라인 Vosk만", fontSize = 12.sp) }
            )
        }
        SettingHint(
            "자동(기본): 무료 Gemini Transcribe Live 1(실시간)로 '자비스'·'피크라' 호출어와 말을 받아 적어요. " +
                "API 키가 없거나 인터넷이 끊기거나 연결이 실패하면 오프라인 Vosk가 이어받아요."
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text("지금 듣는 중: $engineLabel", color = Stark.Arc, fontSize = 12.sp)
        Text("Gemini Live 상태: $geminiLiveStatus", color = Stark.TextDim, fontSize = 12.sp)
        Spacer(modifier = Modifier.height(6.dp))
        var liveTestMsg by remember { mutableStateOf("") }
        var liveTesting by remember { mutableStateOf(false) }
        OutlinedButton(
            onClick = {
                val key = JarvisPrefs.getApiKey(context)
                if (key.isBlank()) {
                    liveTestMsg = "✗ API 키가 없어요. 위 [API 키]에서 먼저 넣어 주세요."
                } else {
                    liveTesting = true
                    liveTestMsg = "연결 확인 중..."
                    GeminiLiveSttClient.testConnection(key) { ok, message ->
                        liveTesting = false
                        liveTestMsg = (if (ok) "✓ " else "✗ ") + message
                    }
                }
            },
            enabled = !liveTesting
        ) {
            Text("Gemini Live 연결 테스트")
        }
        if (liveTestMsg.isNotBlank()) {
            Text(
                liveTestMsg,
                color = if (liveTestMsg.startsWith("✓")) Stark.Arc else Stark.Gold,
                fontSize = 12.sp
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        var geminiStt by remember { mutableStateOf(JarvisPrefs.isGeminiStt(context)) }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("정확한 받아쓰기 (Gemini · 오프라인 Vosk로 들을 때)", color = Stark.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                SettingHint("'자비스'·'피크라' 뒤에 한 말을 Gemini가 한 번 더 받아 적어요. 차 안처럼 시끄러워도 잘 알아들어요. Gemini Live로 들을 때는 이미 실시간으로 받아 적으므로 이 설정을 쓰지 않아요")
            }
            Switch(
                checked = geminiStt,
                onCheckedChange = {
                    geminiStt = it
                    JarvisPrefs.setGeminiStt(context, it)
                }
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        var fillers by remember { mutableStateOf(JarvisPrefs.isFillers(context)) }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("바로 맞장구", color = Stark.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                SettingHint("말이 끝나자마자 \"응\", \"음~\", \"아이고\"로 먼저 반응하고 대답을 이어요. 너무 자주 하진 않게 알아서 조절해요")
            }
            Switch(
                checked = fillers,
                onCheckedChange = {
                    fillers = it
                    JarvisPrefs.setFillers(context, it)
                }
            )
        }

        SettingTitle("카메라 보는 방식")
        var cameraMode by remember { mutableStateOf(JarvisPrefs.getCameraMode(context)) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = cameraMode == JarvisPrefs.CAMERA_ON_DEMAND,
                onClick = {
                    cameraMode = JarvisPrefs.CAMERA_ON_DEMAND
                    JarvisPrefs.setCameraMode(context, cameraMode)
                },
                label = { Text("필요할 때만") }
            )
            FilterChip(
                selected = cameraMode == JarvisPrefs.CAMERA_ALWAYS,
                onClick = {
                    cameraMode = JarvisPrefs.CAMERA_ALWAYS
                    JarvisPrefs.setCameraMode(context, cameraMode)
                },
                label = { Text("계속 보기") }
            )
        }
        SettingHint(
            if (cameraMode == JarvisPrefs.CAMERA_ON_DEMAND) {
                "부를 때나 일이 생길 때만 한 장 보고, 그 뒤 3분은 계속 봐요. 배터리 절약(안경용 방식)"
            } else {
                "1.5초마다 계속 봐요. 장면이 바뀌면 먼저 말 걸기도 해요. 배터리를 더 써요"
            }
        )

        Spacer(modifier = Modifier.height(12.dp))
        var powerSaveStandby by remember { mutableStateOf(JarvisPrefs.isPowerSaveStandby(context)) }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("절전 대기 (평상시 폰 마이크 끄기)", color = Stark.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                SettingHint(
                    "자비스 ON 상태에서 10초쯤 조용하면 폰 마이크·호출어 듣기·CPU 워크록을 내려요. 안경 블루투스 연결은 유지하고, " +
                        "안경에 대고 '헤이사이언'을 부르거나 안경 뒤쪽 버튼을 누르면 띵동 소리와 인사로 깨워 안경 마이크로 대화해요. " +
                        "안경이 연결돼 있지 않으면 절전 대기로 들어가지 않아요"
                )
            }
            Switch(
                checked = powerSaveStandby,
                onCheckedChange = {
                    powerSaveStandby = it
                    JarvisPrefs.setPowerSaveStandby(context, it)
                    JarvisService.refreshTiming(context)
                }
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        var glassesStatus by remember { mutableStateOf(GlassesLink.statusSummary()) }
        Text("안경: $glassesStatus", color = Stark.TextDim, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                GlassesLink.connectSaved(context)
                glassesStatus = GlassesLink.statusSummary()
            }) {
                Text("안경 다시 연결", fontSize = 12.sp)
            }
            OutlinedButton(onClick = { glassesStatus = GlassesLink.statusSummary() }) {
                Text("상태 새로고침", fontSize = 12.sp)
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        var pauseMedia by remember { mutableStateOf(JarvisPrefs.isPauseDuringMedia(context)) }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("영상·음악 재생 중엔 쉬기", color = Stark.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                SettingHint("유튜브나 음악이 나오는 동안은 자비스가 아예 안 들어요. 끝나면 자동으로 다시 들어요")
            }
            Switch(
                checked = pauseMedia,
                onCheckedChange = {
                    pauseMedia = it
                    JarvisPrefs.setPauseDuringMedia(context, it)
                }
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        var voiceClips by remember { mutableStateOf(JarvisPrefs.isVoiceClips(context)) }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("범블비 모드 (목소리 클립)", color = Stark.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                SettingHint("자비스한테 한 재밌는 한마디를 내 목소리 그대로 남겼다가, 분위기 좋을 때 다시 틀어 줘요. \"방금 거 저장해\"로 직접 남길 수도 있어요")
            }
            Switch(
                checked = voiceClips,
                onCheckedChange = {
                    voiceClips = it
                    JarvisPrefs.setVoiceClips(context, it)
                }
            )
        }

        SettingTitle("말 속도")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SpeechSpeed.entries.forEach { speed ->
                FilterChip(
                    selected = speechSpeed == speed,
                    onClick = { onSpeechSpeed(speed) },
                    label = { Text(speed.label) }
                )
            }
        }

        SettingTitle("먼저 말 걸기")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AmbientReaction.entries.forEach { level ->
                FilterChip(
                    selected = reaction == level,
                    onClick = { onReaction(level) },
                    label = { Text(level.label) }
                )
            }
        }
        SettingHint(reaction.desc + " · 통화 중, 영상·음악 재생 중, 여러 사람이 대화 중이면 끼어들지 않아요")
        Spacer(modifier = Modifier.height(6.dp))
        OutlinedButton(
            onClick = { JarvisService.proactiveNow(context) },
            enabled = isRunning
        ) {
            Text("지금 보고 듣고 한마디 해 보기")
        }

        SettingTitle("마이크 민감도")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MicSensitivity.entries.forEach { level ->
                FilterChip(
                    selected = sensitivity == level,
                    onClick = { onSensitivity(level) },
                    label = { Text(level.label) }
                )
            }
        }
        SettingHint(sensitivity.desc + " · 불러도 대답이 없으면 '멀리'로 바꿔 보세요")
        Spacer(modifier = Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Stark.Line)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(micLevel.coerceIn(0f, 1f))
                    .height(6.dp)
                    .background(Stark.Arc)
            )
        }

        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("호출어 없이 대답", color = Stark.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                SettingHint("기본은 꺼짐 · '자비스' 또는 '피크라'라고 불러야만 대답해요")
            }
            Switch(
                checked = !wakeWordRequired,
                onCheckedChange = { answerWithoutWakeWord -> onWakeWordRequired(!answerWithoutWakeWord) }
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        SettingHint("· 전화나 다른 앱이 마이크를 쓰면 자동으로 양보하고, 끝나면 다시 들어요")
        SettingHint("· '헤이 구글'이라고 하면 구글 어시스턴트에 2분간 마이크를 넘겨요")
        SettingHint("· 목소리가 기계 같으면 폰 설정 > 일반 > 언어 및 입력 > TTS에서 Google 음성(한국어)을 설치해 주세요")
        if (!Settings.canDrawOverlays(context)) {
            Spacer(modifier = Modifier.height(6.dp))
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
                Text("다른 앱 위에 표시 허용 (어시스턴트 바로 띄우기)")
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        OutlinedButton(
            onClick = onOpenPersonaCopy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(imageVector = Icons.Default.Psychology, contentDescription = null, tint = Stark.Arc)
            Spacer(modifier = Modifier.width(8.dp))
            Text("통화 녹음으로 성격 카피 만들기", color = Stark.Arc)
        }

        Spacer(modifier = Modifier.height(10.dp))
        OutlinedButton(
            onClick = { context.startActivity(Intent(context, GlassesExplorerActivity::class.java)) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("안경 탐색기 열기 (BLE · Wi-Fi 신호 확인)")
        }
    }
}

@Composable
private fun SettingTitle(text: String) {
    Spacer(modifier = Modifier.height(14.dp))
    Text(text, color = Stark.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    Spacer(modifier = Modifier.height(6.dp))
}

@Composable
private fun SettingHint(text: String) {
    Text(text, color = Stark.TextDim, fontSize = 12.sp)
}

/**
 * 실시간 카메라 미리보기 카드 (0.5.2: 폰 카메라 ↔ 안경 실시간 영상 전환).
 *
 *  · 폰 카메라: 켜 두면 자비스가 1.5초마다 화면 한 장을 조용히 봐 두고, 호출어로 말을 걸면 그 장면을 함께 본다.
 *  · 안경: '같이 보자'로 시작된 안경 실시간 영상을 그대로 띄운다(연결 중·실패 상태도 카드에 표시).
 */
@Composable
fun CameraPreviewCard(lifecycleOwner: LifecycleOwner, onStartGlasses: () -> Unit = {}) {
    val context = LocalContext.current
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    val controller = remember { PhoneCameraController(context, lifecycleOwner) }
    val shareStatus by GlassesLivePreview.status.collectAsState()
    val shareFrame by GlassesLivePreview.frame.collectAsState()

    var cameraOn by remember { mutableStateOf(false) }
    var facing by remember { mutableStateOf(CameraSelector.LENS_FACING_BACK) }
    var statusText by remember { mutableStateOf("꺼짐 · 켜면 자비스가 이 화면을 같이 봐요") }
    // 0.5.2: false = 폰 카메라, true = 안경 실시간 영상
    var showGlasses by remember { mutableStateOf(false) }

    val shareActive = shareStatus.isActive

    // '같이 보자'가 시작되면 카드가 자동으로 안경 영상으로 바뀐다. 폰 카메라가 켜져 있었으면 끈다.
    LaunchedEffect(shareActive) {
        if (shareActive) {
            showGlasses = true
            if (cameraOn) {
                controller.unbind()
                cameraOn = false
                statusText = "꺼짐 · 켜면 자비스가 이 화면을 같이 봐요"
            }
        }
    }

    fun lensLabel(target: Int): String =
        if (target == CameraSelector.LENS_FACING_FRONT) "켜짐 · 앞면" else "켜짐 · 뒷면"

    fun stopPhoneCamera() {
        controller.unbind()
        cameraOn = false
        statusText = "꺼짐 · 켜면 자비스가 이 화면을 같이 봐요"
    }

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

    val glassesLine = when (shareStatus.state) {
        ShareState.CONNECTING -> "안경 연결 중… ${shareStatus.stage}"
        ShareState.STREAMING -> "안경 화면 보는 중 · 실시간 공유 · ${shareStatus.source}"
        ShareState.ERROR -> "안경 연결 실패 · ${shareStatus.error}"
        ShareState.OFF -> "안경 영상 꺼짐"
    }

    HudPanel(title = "VISION") {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (showGlasses || shareActive) "안경 · 자비스의 눈" else "카메라 · 자비스의 눈",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (showGlasses || shareActive) glassesLine else statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (showGlasses && shareStatus.state == ShareState.ERROR) Stark.Gold
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (shareActive) {
                        TextButton(onClick = { JarvisService.stopShare(context) }) {
                            Text("그만 보기")
                        }
                    } else if (showGlasses) {
                        TextButton(onClick = { onStartGlasses() }) {
                            Text("안경 보기 시작")
                        }
                        TextButton(onClick = { showGlasses = false }) {
                            Text("폰 카메라")
                        }
                    } else {
                        TextButton(
                            onClick = {
                                if (cameraOn) {
                                    stopPhoneCamera()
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
                        TextButton(
                            onClick = {
                                // 안경 실시간 영상으로 전환 — 꺼져 있으면 '같이 보기'를 시작한다.
                                if (cameraOn) stopPhoneCamera()
                                showGlasses = true
                                onStartGlasses()
                            }
                        ) {
                            Text("안경")
                        }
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
                if (showGlasses || shareActive) {
                    val frame = shareFrame
                    if (frame != null) {
                        Image(
                            bitmap = frame.asImageBitmap(),
                            contentDescription = "안경 실시간 영상",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    if (frame == null) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = when (shareStatus.state) {
                                    ShareState.CONNECTING -> "안경 영상 연결 중…"
                                    ShareState.ERROR -> "안경 영상 연결 실패"
                                    else -> "안경 영상 꺼짐"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (shareStatus.state == ShareState.ERROR) Stark.Gold
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (shareStatus.state == ShareState.CONNECTING && shareStatus.stage.isNotBlank()) {
                                Text(
                                    text = shareStatus.stage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (shareStatus.state == ShareState.ERROR && shareStatus.error.isNotBlank()) {
                                Text(
                                    text = shareStatus.error,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Stark.Gold,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                    if (shareStatus.state == ShareState.STREAMING) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(8.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Stark.Night.copy(alpha = 0.72f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "● 안경 화면 보는 중 · ${shareStatus.source}",
                                color = Stark.Arc,
                                fontSize = 11.sp
                            )
                        }
                    }
                } else {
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

/** 순간 기억 한 줄: 작은 사진 + 시간·장소 + 설명. */
@Composable
fun MomentRow(m: MomentMemory.Moment) {
    val thumb = remember(m.photoPath) {
        m.photoPath?.let { path ->
            try {
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
            } catch (_: Exception) {
                null
            }
        }
    }
    val time = remember(m.at) {
        java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.KOREA).format(java.util.Date(m.at))
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Stark.Deep)
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (thumb != null) {
            Image(
                bitmap = thumb,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(60.dp)
                    .clip(RoundedCornerShape(8.dp))
            )
            Spacer(modifier = Modifier.width(10.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = time + (m.place?.let { " · $it" } ?: "") + if (m.auto) " · 자동" else "",
                color = Stark.TextDim,
                fontSize = 11.sp,
                maxLines = 1
            )
            Text(text = m.note, color = Stark.Text, fontSize = 14.sp)
        }
    }
}
