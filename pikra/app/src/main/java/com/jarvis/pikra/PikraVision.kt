package com.jarvis.pikra

import android.content.ContentUris
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 피크라 자체 Gemini 시각 분석("이거 뭐야?") 과 "방금 찍은 사진 삭제" 흐름.
 *
 * 2026-12-26 영빈님 확정:
 *  · "이거 뭐야?" → 안경 카메라로 사진 촬영(0x41 02 01 01) → 안경의 촬영 완료 알림(0x73 01 계열) 대기
 *    → Wi-Fi(P2P) media.config에서 최신 사진 1장 확보 → 피크라 자체 Gemini API(저장된 GEMINI_API_KEY 재사용)로
 *    간결한 한국어 2~3문장 설명 생성 → Android TextToSpeech(USAGE_MEDIA → 안경 스피커, 피크라 소리 크기 % 적용)로 읽어 준다.
 *  · "방금 찍은 사진 삭제" → 마지막 촬영/최신 파일명 확인 → HeyCyan 0x39 삭제 명령 전송 → media.config를 짧게 다시 조회해
 *    그 파일명이 실제로 사라졌는지 검증 → 안경 스피커로 "방금 찍은 사진, 삭제 완료했어요." / "사진 삭제에 실패했어요. (이유)" 말로 알림.
 *    폰 갤러리 삭제는 아직 사용자 확인 전이라 하지 않는다(안경에서만 삭제).
 *
 * · 어떤 경우에도 사진 내용·설명 원문은 저장·진단 로그에 남기지 않는다(길이·성공 여부만 남김).
 * · API 키는 요청 헤더(x-goog-api-key)에만 쓰고 로그에 남기지 않는다.
 * · 작업이 끝나면(성공·실패·예외 모두) finally에서 Wi-Fi Direct(P2P) 연결을 즉시 해제한다(배터리).
 */
object PikraVision {

    /** 검증(2026-12-26 실서버): gemini-3.5-flash-lite 1.0초·185자 정상, gemini-2.5-flash는 신규 사용자 404. */
    private const val VISION_MODEL_PRIMARY = "gemini-3.5-flash-lite"
    private const val VISION_MODEL_FALLBACK = "gemini-3.5-flash"
    private const val VISION_URL_BASE = "https://generativelanguage.googleapis.com/v1beta/models/"

    private const val PHOTO_WAIT_TIMEOUT_MS = 12_000L

    /** 촬영 완료 알림이 아직 안 왔을 때, 목록·다운로드 실패 뒤 이만큼 더 기다렸다가 Wi-Fi를 한 번 더 시도한다. */
    private const val CAPTURE_EXTRA_WAIT_MS = 18_000L

    /** 폰에 이미 가져온 사진 중 "방금 찍은 사진"으로 볼 파일명 촬영 시각의 여유(안경·폰 시계 오차). */
    private const val JUST_CAPTURED_SLACK_MS = 5_000L

    /** 자동 동기화·수동 가져오기가 저장하는 폴더(MediaStore RELATIVE_PATH Pictures/자비스 안경). */
    private const val LOCAL_ALBUM = "자비스 안경"
    private const val MAX_LOCAL_PHOTO_BYTES = 20 * 1024 * 1024

    /** 안경 Wi-Fi 작업(설명·삭제) 소유자 표시 — 자동 동기화와 겹치지 않게 한다. */
    private const val JOB_OWNER = "vision"

    private const val DELETE_SETTLE_MS = 1_200L
    private const val DELETE_VERIFY_ATTEMPTS = 3
    private const val DELETE_VERIFY_GAP_MS = 900L

    private const val VISION_PROMPT =
        "안경 카메라로 방금 찍은 사진이야. 무엇이 보이는지 한국어로 아주 간결하게 2~3문장으로 설명해 줘. " +
            "화면이나 간판에 글자가 있으면 함께 읽어 줘. 인사말이나 '이 사진은' 같은 서론 없이 바로 본론만 말해 줘. " +
            "소리로 읽을 거라 이모지·마크다운·줄바꿈 없이 평문으로."

    /** 설명·삭제 작업이 겹치지 않게 하는 표시. */
    @Volatile
    var busy: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private val logs = ArrayDeque<String>()
    private fun appendLog(line: String) {
        synchronized(logs) {
            logs.addLast(line)
            while (logs.size > 40) logs.removeFirst()
        }
    }

    fun logSnapshot(): List<String> = synchronized(logs) { logs.toList() }

    private fun note(text: String) {
        PikraState.lastVisionNote = "${PikraDiag.formatTime(System.currentTimeMillis())} · $text"
        PikraState.lastVisionNoteAt = System.currentTimeMillis()
        appendLog("${PikraDiag.formatTime(System.currentTimeMillis()).substringAfter(' ')} $text")
    }

    // ---------------- "이거 뭐야?" ----------------

    fun startExplain(context: Context, source: String) {
        val ctx = context.applicationContext
        if (busy) {
            speak(ctx, "지금 다른 안경 작업 중이에요. 잠시 뒤에 다시 불러 주세요.", "건너뜀: 다른 작업 진행 중")
            return
        }
        if (GlassesManager.connectionState != "connected") {
            speak(ctx, "안경이 연결돼 있지 않아서 사진을 찍을 수 없어요.", "실패: 안경 연결 안 됨")
            return
        }
        if (GlassesWifi.busy || PikraAutoSync.isRunning()) {
            speak(ctx, "지금 안경 사진을 가져오는 중이에요. 끝나면 다시 불러 주세요.", "건너뜀: 가져오기 진행 중")
            return
        }
        if (!GlassesWifi.claimJob(JOB_OWNER)) {
            speak(ctx, "지금 다른 안경 작업 중이에요. 잠시 뒤에 다시 불러 주세요.", "건너뜀: 다른 작업 진행 중")
            return
        }
        busy = true
        Thread({ doExplain(ctx, source) }, "pikra-vision-explain").start()
    }

    private fun doExplain(ctx: Context, source: String) {
        var ok = false
        try {
            val before = GlassesWifi.latestPhotoName()
            note("설명 시작($source) · 이전 최신=${before.ifBlank { "-" }}")
            // 1) 안경으로 사진 촬영
            val sentAt = System.currentTimeMillis()
            val sent = GlassesManager.runCommand(ctx, GlassesManager.GlassesCommand.PHOTO, "이거 뭐야")
            if (!sent) {
                speak(ctx, "안경에 사진 촬영 명령을 보내지 못했어요.", "실패: 촬영 명령 전송 실패")
                return
            }
            // 2) 안경의 촬영 완료 알림(0x73 01 계열) 대기 — 오면 바로(더 기다리지 않는다), 12초 넘으면 일단 진행
            val gotEvent = GlassesManager.waitForPhotoCaptured(sentAt, PHOTO_WAIT_TIMEOUT_MS)
            note("촬영 완료 알림 ${if (gotEvent) "수신" else "없음(${PHOTO_WAIT_TIMEOUT_MS / 1000}초 시간 초과)"} — 사진 가져와 설명 시도")
            if (gotEvent) Thread.sleep(300L)
            // 3) 방금 찍은 사진 확보 — 안경 Wi-Fi → (실패 시) 알림 더 기다렸다 한 번 더 → 폰에 이미 가져온 사진
            val photo = fetchJustTakenPhoto(ctx, before, sentAt, gotEvent)
            if (photo == null) {
                speak(
                    ctx,
                    "사진은 찍었는데 사진을 받아오지 못해서 설명하지 못했어요.",
                    "실패: 사진 확보 실패(안경 Wi-Fi 2회 실패 · 폰 사진 없음)"
                )
                return
            }
            // 4) 피크라 자체 Gemini로 설명 생성
            val desc = describeImage(ctx, photo.bytes, mimeOfName(photo.name))
            if (desc.isNullOrBlank()) {
                speak(ctx, "사진은 받았는데 설명을 만들지 못했어요.", "실패: Gemini 설명 생성 실패(경로=${photo.how})")
                return
            }
            ok = true
            // 5) 안경 스피커로 읽어 준다(설명 원문은 로그·저장 안 함).
            speak(ctx, desc, "사진 설명 준비 완료 (${desc.length}자 · $lastModelUsed · 경로=${photo.how}) → 말로 읽음")
        } catch (e: Exception) {
            note("설명 예외: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
            speak(ctx, "사진을 설명하다가 문제가 생겼어요.", "실패: 예외 ${e.javaClass.simpleName}")
        } finally {
            busy = false
            // 배터리 보호 — 작업이 끝나면 Wi-Fi Direct(P2P) 연결을 즉시 해제한다.
            try {
                GlassesWifi.releaseNetwork()
            } catch (_: Exception) {
            }
            GlassesWifi.releaseJob(JOB_OWNER)
            if (!ok) appendLog("설명 흐름 종료(실패)")
        }
    }

    private data class PhotoSource(val name: String, val bytes: ByteArray, val how: String)

    private class LocalCandidate(val name: String, val capturedAt: Long, val load: () -> ByteArray?)

    /**
     * 방금 "이거 뭐야"로 찍은 사진을 확보한다.
     *  1) 안경 Wi-Fi(P2P) 목록 → 이전 최신과 다른(방금 찍힌) 사진 1장의 바이트.
     *  2) 실패하면 — 촬영 완료 알림이 아직 없을 때는 그 알림을 더 기다렸다가(최대 CAPTURE_EXTRA_WAIT_MS)
     *     Wi-Fi를 한 번 더 시도한다(통화 중 촬영이 오래 걸려 그동안 안경 HTTP 서버가 500을 주던 2026-12-26 22:31 실기 대응).
     *  3) 그래도 안 되면 폰에 이미 가져와 있는 사진(Pictures/자비스 안경 — 자동 동기화·수동 가져오기)에서 고른다.
     *     파일명의 촬영 시각이 이번 촬영(sentAt) 이후면 '방금 찍은 사진', 아니면 폴더의 가장 최근 사진을
     *     '이미 가져온 사진'으로 쓰고 그 사실을 진단 로그에 남긴다.
     */
    private fun fetchJustTakenPhoto(ctx: Context, before: String, sentAt: Long, gotEvent: Boolean): PhotoSource? {
        var eventSeen = gotEvent
        for (attempt in 1..2) {
            if (attempt > 1) {
                try {
                    GlassesWifi.releaseNetwork()
                } catch (_: Exception) {
                }
                if (!eventSeen) {
                    note("촬영 완료 알림을 더 기다림(최대 ${CAPTURE_EXTRA_WAIT_MS / 1000}초) 뒤 Wi-Fi 한 번 더")
                    eventSeen = GlassesManager.waitForPhotoCaptured(sentAt, CAPTURE_EXTRA_WAIT_MS)
                    if (eventSeen) note("촬영 완료 알림 수신 — Wi-Fi 재시도")
                    if (eventSeen) Thread.sleep(300L)
                } else {
                    Thread.sleep(600L)
                }
            }
            if (!GlassesWifi.fetchListBlocking(ctx)) {
                note("목록 실패(${attempt}차): ${GlassesWifi.lastError.ifBlank { "원인 미상" }}")
                continue
            }
            val newest = GlassesWifi.newestPhoto()
            if (newest == null) {
                note("목록에 사진 없음(${attempt}차 · 파일 ${GlassesWifi.files.size}개)")
                continue
            }
            if (newest.name == before && !eventSeen) {
                note("목록 최신이 이전과 같음(${attempt}차 · ${newest.name.take(40)}) — 아직 촬영 중으로 보고 재시도")
                continue
            }
            GlassesWifi.noteCapturedName(newest.name)
            note("안경 최신 사진 확인(${attempt}차): ${newest.name.take(48)} (${GlassesWifi.formatSize(newest.size)})")
            val bytes = GlassesWifi.downloadFileBytesForTask(ctx, newest)
            if (bytes != null && bytes.isNotEmpty()) return PhotoSource(newest.name, bytes, "안경 Wi-Fi")
            note("사진 바이트 받기 실패(${attempt}차)")
        }
        try {
            GlassesWifi.releaseNetwork()
        } catch (_: Exception) {
        }
        // 안경 Wi-Fi로 못 받았다 — 폰에 이미 가져와 있는 사진으로 대신한다.
        val local = findLocalPhoto(ctx, sentAt) ?: return null
        note("안경 Wi-Fi 실패 → ${local.how}으로 설명: ${local.name.take(48)}")
        return PhotoSource(local.name, local.bytes, local.how)
    }

    /**
     * 폰에 이미 가져와 있는 안경 사진(Pictures/자비스 안경)에서 고른다.
     *  · 파일명 촬영 시각이 이번 촬영(sentAt) 이후(± JUST_CAPTURED_SLACK_MS)인 사진이 있으면 → "폰 사진(방금 찍은 사진)"
     *  · 없으면 폴더의 가장 최근 사진 → "폰 사진(이미 가져온 사진 · 방금 찍은 사진 확인 안 됨)"
     */
    private fun findLocalPhoto(ctx: Context, sentAt: Long): PhotoSource? {
        val candidates = ArrayList<LocalCandidate>()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val projection = arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.DATE_ADDED
                )
                val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
                ctx.contentResolver.query(collection, projection, selection, arrayOf("%$LOCAL_ALBUM%"), null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val name = c.getString(1) ?: continue
                        if (!isImageName(name)) continue
                        val addedMs = c.getLong(2) * 1000L
                        val capturedAt = GlassesWifi.capturedAtOfName(name).let { if (it > 0L) it else addedMs }
                        val uri = ContentUris.withAppendedId(collection, id)
                        candidates.add(LocalCandidate(name, capturedAt) { readLocalBytes(ctx, uri) })
                    }
                }
            } else {
                val base = ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: ctx.filesDir
                val dir = File(base, LOCAL_ALBUM)
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && isImageName(f.name)) {
                        val capturedAt = GlassesWifi.capturedAtOfName(f.name).let { if (it > 0L) it else f.lastModified() }
                        candidates.add(LocalCandidate(f.name, capturedAt) {
                            try {
                                if (f.length() in 1..MAX_LOCAL_PHOTO_BYTES.toLong()) f.readBytes() else null
                            } catch (_: Exception) {
                                null
                            }
                        })
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (candidates.isEmpty()) return null
        val justNow = candidates.filter { it.capturedAt >= sentAt - JUST_CAPTURED_SLACK_MS }.maxByOrNull { it.capturedAt }
        val pick = justNow ?: candidates.maxByOrNull { it.capturedAt } ?: return null
        val bytes = pick.load()
        if (bytes == null || bytes.isEmpty()) return null
        val how = if (justNow != null) {
            "폰 사진(방금 찍은 사진)"
        } else {
            "폰 사진(이미 가져온 사진 · 방금 찍은 사진 확인 안 됨)"
        }
        return PhotoSource(pick.name, bytes, how)
    }

    private fun isImageName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext == "jpg" || ext == "jpeg" || ext == "png" || ext == "webp" || ext == "heic" || ext == "heif"
    }

    private fun readLocalBytes(ctx: Context, uri: android.net.Uri): ByteArray? {
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                val buf = java.io.ByteArrayOutputStream()
                val tmp = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(tmp)
                    if (n <= 0) break
                    if (buf.size() + n > MAX_LOCAL_PHOTO_BYTES) return null
                    buf.write(tmp, 0, n)
                }
                buf.toByteArray()
            }
        } catch (_: Exception) {
            null
        }
    }

    @Volatile
    private var lastModelUsed: String = "-"

    private fun mimeOfName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heic", "heif" -> "image/heic"
            else -> "image/jpeg"
        }
    }

    /**
     * Gemini 비전 모델로 이미지를 설명한다. 성공하면 정리된 한국어 문장(평문), 실패하면 null.
     *  · gemini-3.5-flash-lite(검증·약 1초) → 실패하면 gemini-3.5-flash(thinkingBudget 0)로 한 번 더.
     *  · 설명 원문은 로그·진단에 남기지 않는다(성공 여부·길이·모델·소요 시간만).
     */
    private fun describeImage(ctx: Context, imageBytes: ByteArray, mime: String): String? {
        val key = PikraState.getGeminiApiKey(ctx)
        if (key.isEmpty()) {
            note("실패: Gemini API 키 없음")
            return null
        }
        val b64 = android.util.Base64.encodeToString(imageBytes, android.util.Base64.NO_WRAP)
        val attempts = listOf(
            VISION_MODEL_PRIMARY to false,
            VISION_MODEL_FALLBACK to true
        )
        for ((model, thinkingOff) in attempts) {
            lastModelUsed = model
            val t0 = System.currentTimeMillis()
            try {
                val body = JSONObject().apply {
                    put(
                        "contents",
                        JSONArray().put(
                            JSONObject().apply {
                                put("role", "user")
                                put(
                                    "parts",
                                    JSONArray().apply {
                                        put(JSONObject().put("text", VISION_PROMPT))
                                        put(
                                            JSONObject().put(
                                                "inline_data",
                                                JSONObject().put("mime_type", mime).put("data", b64)
                                            )
                                        )
                                    }
                                )
                            }
                        )
                    )
                    put(
                        "generationConfig",
                        JSONObject().apply {
                            put("temperature", 0.3)
                            put("maxOutputTokens", 512)
                            if (thinkingOff) {
                                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                            }
                        }
                    )
                }
                val result = postJson(VISION_URL_BASE + model + ":generateContent", key, body.toString())
                val elapsed = System.currentTimeMillis() - t0
                if (result.first !in 200..299) {
                    note("$model HTTP ${result.first} ${mask(result.second.take(120), key)} (${elapsed}ms)")
                    continue
                }
                val desc = extractText(result.second)
                if (desc.isBlank()) {
                    note("$model 응답에 텍스트 없음 (${elapsed}ms)")
                    continue
                }
                val clean = cleanForSpeech(desc)
                note("설명 생성 성공: $model · ${elapsed}ms · ${clean.length}자")
                return clean
            } catch (e: Exception) {
                note("$model 오류: ${e.javaClass.simpleName} ${mask(e.message ?: "", key).take(80)}")
            }
        }
        return null
    }

    private fun postJson(url: String, apiKey: String, json: String): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 45_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                // 키는 헤더에만 — 로그·오류 메시지에 남기지 않는다.
                setRequestProperty("x-goog-api-key", apiKey)
            }
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to text
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun extractText(raw: String): String {
        return try {
            val root = JSONObject(raw)
            val candidates = root.optJSONArray("candidates") ?: return ""
            val sb = StringBuilder()
            for (c in 0 until candidates.length()) {
                val cand = candidates.optJSONObject(c) ?: continue
                val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: continue
                for (i in 0 until parts.length()) {
                    val t = parts.optJSONObject(i)?.optString("text", "").orEmpty()
                    if (t.isNotBlank()) sb.append(t).append(' ')
                }
                if (sb.isNotBlank()) break
            }
            sb.toString().trim()
        } catch (_: Exception) {
            ""
        }
    }

    /** TTS로 읽기 좋게 — 줄바꿈·마크다운 기호·이모지 대부분을 걷어내고 한 줄 평문으로 만든다. */
    private fun cleanForSpeech(text: String): String {
        var s = text.replace(Regex("[\\r\\n]+"), " ")
        s = s.replace(Regex("[*#`_~>]+"), "")
        s = s.replace(Regex("[\\uD800-\\uDBFF][\\uDC00-\\uDFFF]"), "") // 이모지(UTF-16 서로게이트 쌍)
        s = s.replace(Regex("[\\u2600-\\u27BF]"), "") // 기타 심볼
        s = s.replace(Regex("\\s+"), " ").trim()
        return s.take(420)
    }

    private fun mask(text: String, key: String): String {
        var s = text
        if (key.isNotEmpty()) s = s.replace(key, "[key]")
        return GeminiLiveWakeClient.maskKey(s)
    }

    // ---------------- "방금 찍은 사진 삭제" ----------------

    fun startDeleteLast(context: Context, source: String) {
        val ctx = context.applicationContext
        if (busy) {
            speak(ctx, "지금 다른 안경 작업 중이에요. 잠시 뒤에 다시 불러 주세요.", "건너뜀: 다른 작업 진행 중")
            return
        }
        if (GlassesManager.connectionState != "connected") {
            speak(ctx, "안경이 연결돼 있지 않아서 사진을 지우지 못했어요.", "삭제 실패: 안경 연결 안 됨")
            return
        }
        if (GlassesWifi.busy || PikraAutoSync.isRunning()) {
            speak(ctx, "지금 안경 사진을 가져오는 중이에요. 끝나면 다시 불러 주세요.", "건너뜀: 가져오기 진행 중")
            return
        }
        if (!GlassesWifi.claimJob(JOB_OWNER)) {
            speak(ctx, "지금 다른 안경 작업 중이에요. 잠시 뒤에 다시 불러 주세요.", "건너뜀: 다른 작업 진행 중")
            return
        }
        busy = true
        Thread({ doDeleteLast(ctx, source) }, "pikra-vision-delete").start()
    }

    private fun doDeleteLast(ctx: Context, source: String) {
        try {
            note("방금 찍은 사진 삭제 시작($source)")
            // 1) 삭제할 파일명 확인 — 캐시(최신 목록/마지막 촬영) 우선, 없으면 Wi-Fi 목록 조회
            var target = GlassesWifi.latestPhotoName()
            if (target.isBlank()) {
                note("파일명 캐시 없음 — 안경 목록 조회")
                if (!GlassesWifi.fetchListBlocking(ctx)) {
                    speak(
                        ctx,
                        "사진 삭제에 실패했어요. 안경에서 사진 목록을 확인하지 못했어요.",
                        "삭제 실패: 목록을 못 받음(${GlassesWifi.lastError.ifBlank { "원인 미상" }})"
                    )
                    return
                }
                target = GlassesWifi.newestPhotoName()
            }
            if (target.isBlank()) {
                speak(ctx, "사진 삭제에 실패했어요. 안경에서 사진을 찾지 못했어요.", "삭제 실패: 최신 사진 파일명 없음")
                return
            }
            note("삭제 대상: ${target.take(48)}")
            // 2) HeyCyan 0x39 삭제 명령: BC 39 <len> <crc> 01 <파일명>
            val frame = GlassesManager.sendDeleteFileCommand(ctx, target)
            if (frame == null) {
                speak(ctx, "사진 삭제에 실패했어요. 안경에 삭제 명령을 보내지 못했어요.", "삭제 실패: 0x39 전송 불가(BLE 끊김?)")
                return
            }
            note("0x39 전송: ${target.take(48)} · ${frame.take(60)}")
            // 안경이 삭제를 처리할 시간을 잠깐 준다.
            try {
                Thread.sleep(DELETE_SETTLE_MS)
            } catch (_: InterruptedException) {
            }
            // 3) media.config를 짧게 다시 조회해 그 파일명이 실제로 사라졌는지 검증(최대 3회)
            var verified = false
            var gone = false
            for (attempt in 1..DELETE_VERIFY_ATTEMPTS) {
                if (attempt > 1) {
                    try {
                        Thread.sleep(DELETE_VERIFY_GAP_MS)
                    } catch (_: InterruptedException) {
                    }
                }
                if (GlassesWifi.refreshListForTask(ctx)) {
                    verified = true
                    gone = GlassesWifi.files.none { it.name == target }
                    note("삭제 검증 시도 $attempt: 목록 ${GlassesWifi.files.size}개 · ${if (gone) "사라짐" else "아직 남아 있음"}")
                    if (gone) break
                } else {
                    note("삭제 검증 시도 $attempt: 목록 재조회 실패")
                }
            }
            when {
                !verified -> {
                    speak(
                        ctx,
                        "삭제 확인에 실패했어요. 안경 목록을 다시 불러오지 못했어요.",
                        "삭제 확인 불가: 목록 재조회 실패(0x39는 보냄)"
                    )
                }
                gone -> {
                    GlassesWifi.forgetName(target)
                    speak(
                        ctx,
                        "방금 찍은 사진, 삭제 완료했어요.",
                        "삭제 완료: ${target.take(48)} — 안경 목록에서 사라진 것 확인"
                    )
                }
                else -> {
                    speak(
                        ctx,
                        "사진 삭제에 실패했어요. 안경에 사진이 아직 남아 있어요.",
                        "삭제 실패: 0x39 전송 뒤에도 ${target.take(48)} 이(가) 목록에 남아 있음"
                    )
                }
            }
        } catch (e: Exception) {
            speak(
                ctx,
                "사진 삭제에 실패했어요. ${e.javaClass.simpleName}",
                "삭제 실패: 예외 ${e.javaClass.simpleName}"
            )
        } finally {
            busy = false
            // 배터리 보호 — 작업이 끝나면 Wi-Fi Direct(P2P) 연결을 즉시 해제한다.
            try {
                GlassesWifi.releaseNetwork()
            } catch (_: Exception) {
            }
            GlassesWifi.releaseJob(JOB_OWNER)
        }
    }

    // ---------------- 말로 알림(TTS → 안경 스피커, 피크라 소리 크기 % 적용) ----------------

    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    private var ttsInitFailed = false
    private var pendingSpeech: String? = null

    /**
     * 안경 스피커(또는 연결된 블루투스·폰 스피커)로 말한다.
     *  · USAGE_MEDIA + CONTENT_TYPE_SPEECH + STREAM_MUSIC → 차임과 같은 라우팅(블루투스 안경 A2DP).
     *  · '피크라 소리 크기 %'를 KEY_PARAM_VOLUME(0~1)으로 그대로 적용한다.
     *  · 말한 문장(사진 설명 원문)은 진단 문구에 남기지 않고 [noteText]만 남긴다.
     */
    private fun speak(ctx: Context, text: String, noteText: String) {
        note(noteText)
        // 통화 중(SCO)에는 STREAM_MUSIC TTS가 통화 오디오에 묻혀 들리지 않을 수 있다(실기 미검증).
        // 같은 내용을 알림으로도 남겨 결과를 놓치지 않게 한다. 설명 원문은 로그에 남기지 않는다.
        if (PikraState.inCall) {
            try {
                PikraNotify.postAlert(ctx, text)
                appendLog("${PikraDiag.formatTime(System.currentTimeMillis()).substringAfter(' ')} 통화 중 — TTS와 함께 알림으로도 표시")
            } catch (_: Exception) {
            }
        }
        mainHandler.post {
            try {
                ensureTts(ctx)
                if (ttsReady) {
                    speakNow(ctx, text)
                } else {
                    pendingSpeech = text
                    if (ttsInitFailed) {
                        PikraNotify.postAlert(ctx, text)
                        note("TTS 불가 — 알림으로 대신 알림")
                    }
                }
            } catch (_: Exception) {
                PikraNotify.postAlert(ctx, text)
            }
        }
    }

    private fun ensureTts(ctx: Context) {
        if (tts != null || ttsInitFailed) return
        try {
            tts = TextToSpeech(ctx.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    try {
                        val t = tts
                        // 한국어 TTS 음성 우선(없으면 시스템 기본 음성으로 말한다).
                        try {
                            t?.setLanguage(Locale.KOREAN)
                        } catch (_: Exception) {
                        }
                        val attrs = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                        t?.setAudioAttributes(attrs)
                    } catch (_: Exception) {
                    }
                    ttsReady = true
                    val pending = pendingSpeech
                    pendingSpeech = null
                    if (pending != null) mainHandler.post { speakNow(ctx, pending) }
                } else {
                    ttsInitFailed = true
                    pendingSpeech = null
                    note("TTS 초기화 실패(status=$status)")
                }
            }
        } catch (_: Exception) {
            ttsInitFailed = true
        }
    }

    private fun speakNow(ctx: Context, text: String) {
        try {
            val vol = PikraState.getPikraSoundVolume(ctx).coerceIn(0f, 1f)
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, vol)
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            }
            val utteranceId = "pikra_vision_${System.currentTimeMillis()}"
            val res = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
            if (res == null || res == TextToSpeech.ERROR) {
                PikraNotify.postAlert(ctx, text)
                note("TTS 말하기 실패 — 알림으로 대신 알림")
            } else {
                appendLog("${PikraDiag.formatTime(System.currentTimeMillis()).substringAfter(' ')} TTS 재생(피크라 소리 ${(vol * 100).toInt()}%)")
            }
        } catch (_: Exception) {
            PikraNotify.postAlert(ctx, text)
        }
    }
}
