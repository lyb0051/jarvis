package com.jarvis.companion

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 0.6.1 통화 녹음 '성격 카피' 화면.
 *
 * 흐름: 파일 고르기 → 준비(구간 자르기·16kHz·AAC) → 화자 분리(Gemini)
 *   → 화자 고르기(3~5초 미리 듣기 / 내가 어느 쪽인지 먼저 고르기 / 직접 구간 표시)
 *   → 성격·목소리 미리보기·편집 → 저장하고 이 성격 쓰기
 */
class PersonaCopyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PersonaCopyStore.init(applicationContext)
        setContent {
            JarvisTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    PersonaCopyScreen(onClose = { finish() })
                }
            }
        }
    }
}

private sealed interface CopyStage {
    data object Home : CopyStage
    data class Busy(val title: String, val detail: String) : CopyStage
    data class Failed(val title: String, val message: String, val retry: (() -> Unit)? = null) : CopyStage
    data class ShortWarn(val prepared: CallAudioPreparer.Prepared) : CopyStage
    data class PickSpeaker(
        val prepared: CallAudioPreparer.Prepared,
        val diarization: PersonaCopyAnalyzer.Diarization
    ) : CopyStage

    data class Review(val draft: PersonaCopyAnalyzer.Draft, val editingId: String?) : CopyStage
}

@Composable
private fun PersonaCopyScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var stage by remember { mutableStateOf<CopyStage>(CopyStage.Home) }
    var preparedAudio by remember { mutableStateOf<CallAudioPreparer.Prepared?>(null) }
    var sourceUri by remember { mutableStateOf<Uri?>(null) }
    var diarization by remember { mutableStateOf<PersonaCopyAnalyzer.Diarization?>(null) }
    var storeVersion by remember { mutableStateOf(0) }
    var playingKey by remember { mutableStateOf<String?>(null) }
    var renameTarget by remember { mutableStateOf<PersonaCopyStore.ClonedPersona?>(null) }
    var deleteTarget by remember { mutableStateOf<PersonaCopyStore.ClonedPersona?>(null) }

    val clipPlayer = remember { ClipPlayer(context) { key -> playingKey = key } }
    DisposableEffect(Unit) {
        onDispose { clipPlayer.release() }
    }

    fun log(msg: String) {
        JarvisService.appendDiary("[성격 카피] $msg")
    }

    fun playRange(relStartMs: Long, relEndMs: Long, key: String) {
        val uri = sourceUri ?: return
        val prep = preparedAudio ?: return
        if (playingKey == key) {
            clipPlayer.stop()
            return
        }
        val absStart = prep.windowStartMs + relStartMs.coerceAtLeast(0L)
        val absEnd = prep.windowStartMs + relEndMs.coerceAtLeast(relStartMs + 500L)
        clipPlayer.play(uri, absStart, absEnd, key)
    }

    fun speakerHint(sp: PersonaCopyAnalyzer.Speaker, diar: PersonaCopyAnalyzer.Diarization): String {
        val others = diar.speakers.filter { it.id != sp.id }.joinToString(", ") { it.id }
        val desc = if (sp.description.isNotBlank()) " ${sp.description}." else ""
        val quote = if (sp.previewText.isNotBlank()) " 대표 대사: \"${sp.previewText}\"." else ""
        return "화자 ${sp.id} (${others.ifBlank { "다른 화자" }}가 아닌 쪽). " +
            "대략 ${sp.previewStartMs / 1000}~${sp.previewEndMs / 1000}초 구간에서 말하는 사람.$desc$quote 이 화자만 골라 분석해."
    }

    fun useClonedPersona(p: PersonaCopyStore.ClonedPersona) {
        JarvisService.setClonedPersonaActive(context, p.id)
        log("복제 성격 적용 — '${p.name}' · 목소리 ${p.voice}")
        Toast.makeText(context, "지금부터 '${p.name}' 성격으로 말할게", Toast.LENGTH_SHORT).show()
        clipPlayer.stop()
        onClose()
    }

    fun runAnalyze(prep: CallAudioPreparer.Prepared, targetHint: String, editingId: String? = null) {
        scope.launch {
            clipPlayer.stop()
            stage = CopyStage.Busy("성격과 말투를 분석하는 중…", "고른 사람의 말투·말버릇·성격을 정리하고 어울리는 목소리를 고르고 있어요")
            val res = withContext(Dispatchers.IO) { PersonaCopyAnalyzer.analyze(context, prep, targetHint) }
            res.onSuccess { draft ->
                log("성격 분석 성공 — 지시문 ${draft.personaPrompt.length}자 · 목소리 ${draft.voice}")
                stage = CopyStage.Review(draft, editingId)
            }.onFailure { err ->
                log("성격 분석 실패 — ${PersonaCopyAnalyzer.logReason(err)}")
                stage = CopyStage.Failed(
                    "성격 분석에 실패했어요",
                    PersonaCopyAnalyzer.userMessage(err),
                    retry = { runAnalyze(prep, targetHint, editingId) }
                )
            }
        }
    }

    fun runDiarize(prep: CallAudioPreparer.Prepared) {
        scope.launch {
            clipPlayer.stop()
            stage = CopyStage.Busy("누가 말하는지 나누는 중…", "두 사람 목소리를 구분하고 있어요. 보통 20초~1분쯤 걸려요")
            val res = withContext(Dispatchers.IO) { PersonaCopyAnalyzer.diarize(context, prep) }
            res.onSuccess { d ->
                diarization = d
                log("화자 분리 성공 — ${d.speakers.size}명 · ${prep.durationMs / 1000}초 · ${prep.bytes.size / 1024}KB ${prep.mime}")
                stage = CopyStage.PickSpeaker(prep, d)
            }.onFailure { err ->
                log("화자 분리 실패 — ${PersonaCopyAnalyzer.logReason(err)}")
                stage = CopyStage.Failed(
                    "화자 분리에 실패했어요",
                    PersonaCopyAnalyzer.userMessage(err),
                    retry = { runDiarize(prep) }
                )
            }
        }
    }

    fun startPrepare(uri: Uri) {
        scope.launch {
            clipPlayer.stop()
            stage = CopyStage.Busy("녹음 파일을 준비하는 중…", "길이를 확인하고 분석하기 좋게 16kHz 모노로 줄이는 중이에요")
            val res = withContext(Dispatchers.IO) { runCatching { CallAudioPreparer.prepare(context, uri) } }
            res.onSuccess { prep ->
                preparedAudio = prep
                log(
                    "준비 완료 — 전체 ${prep.totalDurationMs / 1000}초 · 분석 구간 ${prep.windowStartMs / 1000}~${(prep.windowStartMs + prep.durationMs) / 1000}초" +
                        " (${prep.durationMs / 1000}초) · ${prep.bytes.size / 1024}KB ${prep.mime}" +
                        (if (prep.trimmed) " · 길어서 구간 잘라냄" else "") +
                        (if (prep.truncated) " · 크기 상한으로 뒤 잘림" else "")
                )
                if (prep.totalDurationMs in 1..CallAudioPreparer.SHORT_FILE_MS) {
                    stage = CopyStage.ShortWarn(prep)
                } else {
                    runDiarize(prep)
                }
            }.onFailure { err ->
                val msg = if (err is CallAudioPreparer.AudioException) {
                    err.message ?: "녹음 파일을 읽지 못했어요."
                } else {
                    "녹음 파일을 읽지 못했어요. (${err.javaClass.simpleName})"
                }
                log("오디오 준비 실패 — ${err.javaClass.simpleName}: ${err.message?.take(80).orEmpty()}")
                stage = CopyStage.Failed("녹음 파일을 열지 못했어요", msg)
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
            sourceUri = uri
            startPrepare(uri)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // 0.6.5: Android 15+ edge-to-edge — 상태 표시줄·내비게이션 바와 겹치지 않게 여백
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "PERSONALITY COPY",
                    color = Stark.Arc,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    letterSpacing = 2.sp
                )
                Text(
                    "통화 녹음으로 성격 카피",
                    color = Stark.Text,
                    fontWeight = FontWeight.Bold,
                    fontSize = 20.sp
                )
            }
            TextButton(onClick = {
                clipPlayer.stop()
                onClose()
            }) { Text("닫기", color = Stark.TextDim) }
        }

        when (val s = stage) {
            is CopyStage.Home -> {
                HudPanel(title = "통화 녹음 선택") {
                    Text(
                        "휴대폰에 저장된 통화 녹음 파일을 고르면 두 사람 목소리를 나눠서, 고른 사람의 말투·성격·목소리를 자비스에게 입혀요.\n" +
                            "· 3~10분 녹음이면 충분해요. 30초 미만은 짧다고 한 번 더 물어봐요.\n" +
                            "· 20분 이상 긴 녹음은 앞쪽에서 12분 구간만 잘라 한 번만 보내요.\n" +
                            "· 원본 파일은 복사하지 않고, 분석이 끝나면 앱 안의 임시 데이터도 바로 지워요.",
                        color = Stark.TextDim,
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = { picker.launch(arrayOf("audio/*")) },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Stark.Arc, contentColor = Stark.Night)
                    ) {
                        Text("통화 녹음 파일 고르기")
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "m4a · mp3 · wav · ogg · 3gp · amr 등 갤럭시 통화 녹음 형식을 읽어요. 파일 선택 화면에서 '오디오' 또는 '내 파일'을 고르면 돼요.",
                        color = Stark.TextDim,
                        fontSize = 11.sp
                    )
                }

                val personas = remember(storeVersion) { PersonaCopyStore.list(context) }
                HudPanel(title = "저장된 성격 카피") {
                    if (personas.isEmpty()) {
                        Text(
                            "아직 저장된 성격 카피가 없어요. 통화 녹음으로 첫 성격을 만들어 보세요.",
                            color = Stark.TextDim,
                            fontSize = 13.sp
                        )
                    } else {
                        personas.forEachIndexed { idx, p ->
                            if (idx > 0) Spacer(Modifier.height(8.dp))
                            val isActive = p.id == PersonaCopyStore.activeId()
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Stark.Deep)
                                    .border(
                                        BorderStroke(if (isActive) 1.5.dp else 1.dp, if (isActive) Stark.Gold else Stark.Line),
                                        RoundedCornerShape(12.dp)
                                    )
                                    .padding(10.dp)
                            ) {
                                Text(
                                    text = p.name + if (isActive) "  · 지금 쓰는 성격" else "",
                                    color = if (isActive) Stark.Gold else Stark.Text,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp
                                )
                                if (p.summary.isNotBlank()) {
                                    Text(p.summary, color = Stark.TextDim, fontSize = 12.sp)
                                }
                                Text(
                                    "목소리 ${p.voice} · " + SimpleDateFormat("yyyy.MM.dd", Locale.KOREA).format(Date(p.createdAt)),
                                    color = Stark.TextDim,
                                    fontSize = 11.sp
                                )
                                Spacer(Modifier.height(6.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(
                                        onClick = { useClonedPersona(p) },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) { Text("이 성격 쓰기", fontSize = 12.sp) }
                                    OutlinedButton(
                                        onClick = { renameTarget = p },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) { Text("이름 바꾸기", fontSize = 12.sp) }
                                    OutlinedButton(
                                        onClick = { deleteTarget = p },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) { Text("삭제", color = Stark.Gold, fontSize = 12.sp) }
                                }
                            }
                        }
                    }
                }
            }

            is CopyStage.Busy -> {
                HudPanel(title = "잠시만요") {
                    Text(s.title, color = Stark.Text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(s.detail, color = Stark.TextDim, fontSize = 13.sp)
                    Spacer(Modifier.height(14.dp))
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = Stark.Arc,
                        trackColor = Stark.Line
                    )
                }
            }

            is CopyStage.Failed -> {
                HudPanel(title = "문제가 생겼어요") {
                    Text(s.title, color = Stark.Gold, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(s.message, color = Stark.Text, fontSize = 13.sp)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (s.retry != null) {
                            Button(onClick = { s.retry.invoke() }) { Text("다시 시도") }
                        }
                        OutlinedButton(onClick = {
                            clipPlayer.stop()
                            stage = CopyStage.Home
                        }) { Text("처음으로") }
                    }
                }
            }

            is CopyStage.ShortWarn -> {
                val sec = (s.prepared.totalDurationMs / 1000).coerceAtLeast(1)
                HudPanel(title = "짧은 녹음") {
                    Text(
                        "이 녹음은 ${sec}초로 짧아요. 30초 미만이면 말투를 알아보기에 정보가 적어 성격이 어색하게 나올 수 있어요.",
                        color = Stark.Gold,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { runDiarize(s.prepared) },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("그래도 분석") }
                        OutlinedButton(
                            onClick = { picker.launch(arrayOf("audio/*")) },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("다른 파일 고르기") }
                        OutlinedButton(
                            onClick = { stage = CopyStage.Home },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("처음으로") }
                    }
                }
            }

            is CopyStage.PickSpeaker -> {
                val prep = s.prepared
                val diar = s.diarization
                HudPanel(title = "누구 성격을 카피할까요?") {
                    Text(
                        "녹음 ${prep.totalDurationMs / 1000}초 중 분석 구간 ${prep.durationMs / 1000}초를 들었어요. " +
                            (if (prep.trimmed) "긴 녹음이라 ${prep.windowStartMs / 1000}초 지점부터 ${prep.durationMs / 1000}초 구간만 썼어요. " else "") +
                            "3~5초 들어 보고 카피할 사람을 고르세요.",
                        color = Stark.TextDim,
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    diar.speakers.forEach { sp ->
                        val key = "speaker_${sp.id}"
                        val playing = playingKey == key
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Stark.Deep)
                                .border(BorderStroke(1.dp, Stark.Line), RoundedCornerShape(14.dp))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("화자 ${sp.id}", color = Stark.Arc, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "${sp.previewStartMs / 1000}~${sp.previewEndMs / 1000}초 구간",
                                    color = Stark.TextDim,
                                    fontSize = 12.sp
                                )
                            }
                            if (sp.description.isNotBlank()) {
                                Text(sp.description, color = Stark.TextDim, fontSize = 12.sp)
                            }
                            if (sp.previewText.isNotBlank()) {
                                Text("\"${sp.previewText}\"", color = Stark.Text, fontSize = 14.sp)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { playRange(sp.previewStartMs, sp.previewEndMs, key) }) {
                                    Text(if (playing) "■ 멈추기" else "▶ 3~5초 듣기", fontSize = 12.sp)
                                }
                                Button(onClick = { runAnalyze(prep, speakerHint(sp, diar)) }) {
                                    Text("이 사람 성격 카피하기", fontSize = 13.sp)
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    if (diar.speakers.size < 2) {
                        Text(
                            "한 사람 목소리만 뚜렷하게 들려서 화자가 1명으로 나왔어요. 통화 녹음이 맞다면 아래 '직접 구간 표시'로 이어서 분석해 보세요.",
                            color = Stark.Gold,
                            fontSize = 12.sp
                        )
                    }
                }

                // 폴백 1: 내가 어느 쪽인지 먼저 고르기
                if (diar.speakers.size >= 2) {
                    val a = diar.speakers[0]
                    val b = diar.speakers[1]
                    HudPanel(title = "내가 어느 쪽인지 먼저 고르기") {
                        Text(
                            "헷갈리면 내가 어느 화자인지 먼저 고르세요. 나머지 한 명을 카피해요.",
                            color = Stark.TextDim,
                            fontSize = 12.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    runAnalyze(
                                        prep,
                                        "화자 ${b.id}. 사용자 본인인 화자 ${a.id}가 아닌 상대방 쪽 화자야. " + speakerHint(b, diar)
                                    )
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("나는 화자 ${a.id}야 → 화자 ${b.id} 카피하기") }
                            OutlinedButton(
                                onClick = {
                                    runAnalyze(
                                        prep,
                                        "화자 ${a.id}. 사용자 본인인 화자 ${b.id}가 아닌 상대방 쪽 화자야. " + speakerHint(a, diar)
                                    )
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("나는 화자 ${b.id}야 → 화자 ${a.id} 카피하기") }
                        }
                    }
                }

                // 폴백 2: 직접 구간 표시 (분석 구간 처음 30초)
                HudPanel(title = "직접 구간 표시") {
                    Text(
                        "분석 구간의 처음 30초를 10초씩 들어 보고, 카피할 사람이 말하고 있는 구간을 고르세요. 그 구간 목소리로 성격을 분석해요.",
                        color = Stark.TextDim,
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(8.dp))
                    val segLen = 10_000L
                    for (i in 0..2) {
                        val relStart = i * segLen
                        if (relStart >= prep.durationMs) break
                        val relEnd = minOf(relStart + segLen, prep.durationMs)
                        val key = "chunk_$i"
                        val playing = playingKey == key
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OutlinedButton(
                                onClick = { playRange(relStart, relEnd, key) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(if (playing) "■ 멈춤" else "▶ ${relStart / 1000}~${relEnd / 1000}초", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    runAnalyze(
                                        prep,
                                        "분석 구간의 ${relStart / 1000}~${relEnd / 1000}초 사이에서 말하고 있는 화자. 이 구간에서 말하는 사람의 말투와 성격을 분석해."
                                    )
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) { Text("이 구간이 카피할 사람", fontSize = 12.sp) }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { picker.launch(arrayOf("audio/*")) }) { Text("다른 파일 고르기", fontSize = 12.sp) }
                    OutlinedButton(onClick = {
                        clipPlayer.stop()
                        stage = CopyStage.Home
                    }) { Text("처음으로", fontSize = 12.sp) }
                }
            }

            is CopyStage.Review -> {
                var name by remember(s) { mutableStateOf(s.draft.name) }
                var personaPrompt by remember(s) { mutableStateOf(s.draft.personaPrompt) }
                var voice by remember(s) { mutableStateOf(PersonaCopyStore.normalizeVoice(s.draft.voice)) }
                var voiceStyle by remember(s) { mutableStateOf(s.draft.voiceStyle) }
                var voicePreviewMsg by remember(s) { mutableStateOf("") }
                var voicePreviewBusy by remember(s) { mutableStateOf(false) }

                HudPanel(title = "성격 미리보기 · 편집") {
                    if (s.draft.summary.isNotBlank()) {
                        Text(s.draft.summary, color = Stark.TextDim, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                    }
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("성격 이름") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = personaPrompt,
                        onValueChange = { personaPrompt = it },
                        label = { Text("성격 지시문 (말투·성격)") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(230.dp)
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("목소리 (참고용 · 실제 재생 목소리는 설정 > 목소리에서 고른 엣지 목소리)", color = Stark.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PersonaCopyStore.voicePresets().forEach { (v, _) ->
                            FilterChip(
                                selected = voice == v,
                                onClick = { voice = v },
                                label = { Text(v, fontSize = 12.sp) }
                            )
                        }
                    }
                    val voiceDesc = PersonaCopyStore.voicePresets().firstOrNull { it.first == voice }?.second.orEmpty()
                    Text("선택한 목소리: $voice · $voiceDesc", color = Stark.TextDim, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = voiceStyle,
                        onValueChange = { voiceStyle = it },
                        label = { Text("목소리 말투 지시문 (억양·분위기)") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(110.dp)
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            voicePreviewBusy = true
                            voicePreviewMsg = "미리 들을 목소리를 만드는 중…"
                            val currentVoice = voice
                            val currentStyle = voiceStyle
                            scope.launch {
                                val pcm = withContext(Dispatchers.IO) {
                                    synthVoiceSample(context, currentVoice, currentStyle)
                                }
                                voicePreviewBusy = false
                                if (pcm != null && pcm.isNotEmpty()) {
                                    voicePreviewMsg = "미리 듣기 재생 중"
                                    playPcm24k(pcm)
                                } else {
                                    voicePreviewMsg = "미리 듣기를 만들지 못했어요. API 키와 한도를 확인해 주세요."
                                }
                            }
                        },
                        enabled = !voicePreviewBusy,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("이 목소리로 미리 듣기") }
                    if (voicePreviewMsg.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(voicePreviewMsg, color = Stark.TextDim, fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = {
                            val existing = s.editingId?.let { id ->
                                PersonaCopyStore.list(context).firstOrNull { it.id == id }
                            }
                            val persona = PersonaCopyStore.ClonedPersona(
                                id = s.editingId ?: PersonaCopyStore.newId(),
                                name = name.trim().take(20).ifBlank { "복제한 성격" },
                                summary = s.draft.summary,
                                personaPrompt = personaPrompt.trim(),
                                voice = PersonaCopyStore.normalizeVoice(voice),
                                voiceStyle = voiceStyle.trim().ifBlank { PersonaCopyStore.DEFAULT_VOICE_STYLE },
                                createdAt = existing?.createdAt ?: System.currentTimeMillis()
                            )
                            if (persona.personaPrompt.isBlank()) {
                                voicePreviewMsg = "성격 지시문이 비어 있어요. 한 줄이라도 적어 주세요."
                            } else {
                                PersonaCopyStore.save(context, persona)
                                storeVersion++
                                JarvisService.setClonedPersonaActive(context, persona.id)
                                log("성격 저장 — '${persona.name}' · 목소리 ${persona.voice} · 지시문 ${persona.personaPrompt.length}자")
                                Toast.makeText(context, "저장했어요. 지금부터 '${persona.name}' 성격으로 말할게", Toast.LENGTH_SHORT).show()
                                clipPlayer.stop()
                                onClose()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Stark.Gold, contentColor = Stark.Night)
                    ) { Text("저장하고 이 성격 쓰기") }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val diar = diarization
                            val prep = preparedAudio
                            if (diar != null && prep != null) {
                                stage = CopyStage.PickSpeaker(prep, diar)
                            } else {
                                stage = CopyStage.Home
                            }
                        }) { Text("다시 고르기", fontSize = 12.sp) }
                        OutlinedButton(onClick = {
                            clipPlayer.stop()
                            stage = CopyStage.Home
                        }) { Text("처음으로", fontSize = 12.sp) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "저장하면 자비스의 '성격 카피'로 바로 바뀌어요. 홈 화면 PERSONALITY에서 언제든 다른 성격으로 바꿀 수 있어요.",
                        color = Stark.TextDim,
                        fontSize = 11.sp
                    )
                }
            }
        }

        Box(modifier = Modifier.height(8.dp))
    }

    renameTarget?.let { target ->
        var newName by remember(target) { mutableStateOf(target.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("성격 이름 바꾸기") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("새 이름") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    PersonaCopyStore.rename(context, target.id, newName)
                    storeVersion++
                    renameTarget = null
                }) { Text("저장") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("취소") }
            }
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("성격 삭제") },
            text = { Text("'${target.name}' 성격을 지울까요? 지금 이 성격을 쓰고 있다면 다정한 친구로 돌아가요.") },
            confirmButton = {
                Button(onClick = {
                    val wasActive = target.id == PersonaCopyStore.activeId()
                    val remaining = PersonaCopyStore.delete(context, target.id)
                    storeVersion++
                    deleteTarget = null
                    if (wasActive) {
                        if (remaining.isNotBlank()) {
                            JarvisService.setClonedPersonaActive(context, remaining)
                        } else if (JarvisService.personality.value == JarvisPersonality.CLONED) {
                            JarvisService.setPersonality(context, JarvisPersonality.FRIEND)
                        }
                    }
                    log("성격 삭제 — '${target.name}'")
                }) { Text("삭제") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("취소") }
            }
        )
    }
}

/** 원본 녹음 파일의 일부 구간만 미리 들어 보는 재생기(MediaPlayer). */
private class ClipPlayer(private val context: Context, private val onState: (String?) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var stopTask: Runnable? = null
    private var currentKey: String? = null

    fun play(uri: Uri, startMs: Long, endMs: Long, key: String) {
        stop()
        try {
            val mp = MediaPlayer()
            player = mp
            currentKey = key
            onState(key)
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(context, uri)
            mp.setOnPreparedListener { p ->
                if (player !== p) return@setOnPreparedListener
                try {
                    p.seekTo(startMs.coerceAtLeast(0L).toInt())
                } catch (_: Exception) {
                }
                try {
                    p.start()
                } catch (_: Exception) {
                }
                val dur = (endMs - startMs).coerceIn(500L, 30_000L)
                val task = Runnable { if (player === p) stop() }
                stopTask = task
                handler.postDelayed(task, dur + 150L)
            }
            mp.setOnCompletionListener { p -> if (player === p) stop() }
            mp.setOnErrorListener { p, _, _ ->
                if (player === p) stop()
                true
            }
            mp.prepareAsync()
        } catch (_: Exception) {
            stop()
        }
    }

    fun stop() {
        stopTask?.let { handler.removeCallbacks(it) }
        stopTask = null
        val p = player
        player = null
        if (p != null) {
            try {
                p.stop()
            } catch (_: Exception) {
            }
            try {
                p.release()
            } catch (_: Exception) {
            }
        }
        if (currentKey != null) {
            currentKey = null
            onState(null)
        }
    }

    fun release() = stop()
}

/**
 * 0.6.3: 미리 듣기도 엣지 무료 목소리로 합성한다(24kHz 모노 16bit PCM).
 * 목소리는 성격과 별개로 설정에서 고른 엣지 목소리를 쓴다.
 */
private suspend fun synthVoiceSample(context: Context, voice: String, style: String): ByteArray? =
    withContext(Dispatchers.IO) {
        val nv = NaturalVoice(object : NaturalVoice.Listener {
            override fun onStart(utteranceId: String) {}
            override fun onDone(utteranceId: String) {}
            override fun onFailed(utteranceId: String, text: String) {}
        })
        try {
            val edgeVoice = JarvisPrefs.getEdgeVoice(context).id
            nv.synthesizeNow(
                JarvisPrefs.getApiKey(context),
                "안녕, 나야. 오늘 하루는 어땠어?",
                NaturalVoice.VoiceStyle(voice, style, edgeVoice = edgeVoice, rate = "+5%", pitch = "+0Hz")
            )
        } catch (_: Exception) {
            null
        } finally {
            nv.release()
        }
    }

/** 합성된 24kHz 모노 PCM을 그대로 들려준다. */
private fun playPcm24k(pcm: ByteArray) {
    try {
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(NaturalVoice.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(pcm.size.coerceAtLeast(4096))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(pcm, 0, pcm.size)
        track.play()
        val durationMs = (pcm.size / 2L * 1000L / NaturalVoice.SAMPLE_RATE) + 800L
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                track.stop()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }, durationMs)
    } catch (_: Exception) {
    }
}
