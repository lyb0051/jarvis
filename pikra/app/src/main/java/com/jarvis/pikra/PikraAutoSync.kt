package com.jarvis.pikra

import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 매일 자동 가져오기 — 2026-12-26 영빈님 추가 요청:
 *   "그날 안경에서 찍은거 전부 내폰 갤러리로 넘겨줘, 날이 바뀌고 자동으로, 와이파이 없으면 켜질때."
 *
 *  · 설정 → 안경 → '매일 자동 가져오기 (날짜 변경 시)'(기본 켜짐)가 켜져 있을 때만 돈다.
 *  · 트리거: 날짜 변경(자정) · 안경 BLE 연결 직후(재연결) · Wi-Fi 라디오가 켜질 때 · 서비스 주기 체크(1분) ·
 *    통화/통역/수동 가져오기가 끝난 직후.
 *  · 조건: 오늘 날짜 != 마지막 자동 동기화 날짜(last_auto_sync_date) 이거나 미전송 대기 플래그(auto_sync_pending).
 *  · 미루기: 통화 중 · 통역 중 · 수동 가져오기/다운로드 중 · 안경 BLE 끊김 · Wi-Fi 라디오 꺼짐이면
 *    auto_sync_pending=true만 남기고 나중에 실행한다.
 *    HeyCyan Wi-Fi Direct(P2P)는 인터넷 Wi-Fi 없이 **Wi-Fi 라디오만 켜져 있으면** 동작한다.
 *    안드로이드 정책상 앱이 꺼진 Wi-Fi 라디오를 몰래 켤 수는 없으므로, 켜지는 순간(WIFI_STATE_ENABLED)을 감지해 실행한다.
 *  · 동작: 기존 GlassesWifi 다운로드 경로로 전부 Pictures/Movies/Music/자비스 안경에 저장 →
 *    '가져온 뒤 안경에서 삭제' 설정을 존중해 0x39 삭제 → 실제로 사라졌는지 짧게 재조회해 확인.
 *  · 성공하면 last_auto_sync_date=오늘 · pending=false. 실패하면 pending=true + 15분 쿨다운(배터리 보호).
 *  · 성공·실패·예외 모두 finally에서 Wi-Fi Direct(P2P)를 즉시 해제하고 [자동 동기화] 로그를 남긴다.
 */
object PikraAutoSync {

    /** 실패 뒤 재시도 최소 간격(배터리 보호). */
    private const val RETRY_COOLDOWN_MS = 15 * 60_000L

    /** 트리거가 연달아 와도 이 간격 안에는 다시 시도하지 않는다. */
    private const val MIN_INTERVAL_MS = 60_000L

    /**
     * 'Wi-Fi 라디오 꺼짐 — 켜지면 실행 대기' 로그 반복 최소 간격(2026-12-26).
     * 예전에는 1분 주기 틱마다 같은 줄이 쪄져 [Wi-Fi 로그]가 45줄 도배되고 중요한 Wi-Fi 로그를 덮었다.
     * 이제 '꺼짐 대기' 상태로 처음 바뀔 때만 로그로 남기고, 이어지는 반복은 30분에 한 번만 남긴다.
     */
    private const val WIFI_OFF_NOTE_REPEAT_MS = 30 * 60_000L

    private val running = AtomicBoolean(false)

    @Volatile
    private var lastAttemptAt = 0L

    /** Wi-Fi 꺼짐으로 대기 중이라는 로그를 이미 남겼는지(상태 전환 1회 로그용). */
    @Volatile
    private var wifiOffNoteActive = false

    /** 마지막으로 Wi-Fi 꺼짐 대기 로그를 남긴 시각. */
    @Volatile
    private var lastWifiOffNoteAt = 0L

    private fun stamp(ms: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(ms))

    private fun note(ctx: Context, text: String) {
        val line = "${PikraDiag.formatTime(System.currentTimeMillis())} · $text"
        PikraState.lastAutoSyncNote = line
        GlassesWifi.appendLog("${stamp()} [자동 동기화] $text")
    }

    /** 날짜·시간·시간대 변경 브로드캐스트 처리. 날짜가 바뀜면 대기 플래그를 세우고 실행을 시도한다. */
    fun onDateOrTimeChanged(ctx: Context, action: String) {
        val app = ctx.applicationContext
        try {
            if (!PikraState.isAutoSyncEnabled(app)) return
            if (action == Intent.ACTION_DATE_CHANGED) {
                PikraState.setAutoSyncPending(app, true)
            }
        } catch (_: Exception) {
        }
        val label = when (action) {
            Intent.ACTION_DATE_CHANGED -> "날짜 변경"
            Intent.ACTION_TIMEZONE_CHANGED -> "시간대 변경"
            else -> "시간 변경"
        }
        maybeRun(app, label)
    }

    /**
     * 자동 동기화가 필요하면(날짜가 바뀜었거나 대기 플래그) 실행한다. 조건이 안 되면 pending만 남기고 돌아온다.
     * 어느 스래드에서 불러도 된다 — 실제 작업은 별도 스래드에서 돈다.
     */
    /** 자동 동기화가 지금 실행 중인지(다른 작업이 겹치지 않게 할 때 쓴다). */
    fun isRunning(): Boolean = running.get()

    fun maybeRun(context: Context, trigger: String) {
        val ctx = context.applicationContext
        try {
            if (!PikraState.isAutoSyncEnabled(ctx)) return
            val today = PikraState.todayDateString()
            val dueByDate = today != PikraState.getLastAutoSyncDate(ctx)
            val pending = PikraState.isAutoSyncPending(ctx)
            if (!dueByDate && !pending) return
            val now = System.currentTimeMillis()
            if (now - PikraState.getAutoSyncRetryAt(ctx) < RETRY_COOLDOWN_MS) return
            if (now - lastAttemptAt < MIN_INTERVAL_MS) return
            if (running.get()) return

            // ---- 미루는 조건: pending만 남긴다(끝난 뒤 다른 트리거가 다시 부른다). ----
            if (!isWifiRadioEnabled(ctx)) {
                PikraState.setAutoSyncPending(ctx, true)
                // 상태가 처음 '꺼짐 대기'로 바뀔 때(또는 30분에 1회)만 로그로 남긴다 — 1분 도배 방지.
                val first = !wifiOffNoteActive
                val due = now - lastWifiOffNoteAt >= WIFI_OFF_NOTE_REPEAT_MS
                if (first || due) {
                    wifiOffNoteActive = true
                    lastWifiOffNoteAt = now
                    val suffix = if (!first) " (30분마다 1회 기록)" else ""
                    note(ctx, "Wi-Fi 라디오 꺼짐 — 켜지면 실행 대기($trigger)$suffix")
                } else {
                    PikraState.lastAutoSyncNote = "${PikraDiag.formatTime(now)} · Wi-Fi 라디오 꺼짐 — 켜지면 실행 대기($trigger)"
                }
                return
            }
            // Wi-Fi 라디오가 켜져 있다 — 다음에 꺼졌을 때 다시 상태 전환 로그를 남긴다.
            wifiOffNoteActive = false
            lastWifiOffNoteAt = 0L
            if (GlassesManager.connectionState != "connected") {
                PikraState.setAutoSyncPending(ctx, true)
                note(ctx, "안경 연결 대기($trigger)")
                return
            }
            if (GlassesWifi.busy) {
                PikraState.setAutoSyncPending(ctx, true)
                note(ctx, "다른 가져오기 진행 중 — 끝나면 실행($trigger)")
                return
            }
            if (PikraVision.busy) {
                PikraState.setAutoSyncPending(ctx, true)
                note(ctx, "사진 설명·삭제 작업 중 — 끝나면 실행($trigger)")
                return
            }
            if (PikraInterpreter.running) {
                PikraState.setAutoSyncPending(ctx, true)
                note(ctx, "통역 중 — 끝나면 실행($trigger)")
                return
            }
            if (PikraState.inCall || PikraState.isPendingActive()) {
                PikraState.setAutoSyncPending(ctx, true)
                note(ctx, "통화 중 — 끝나면 실행($trigger)")
                return
            }
            if (!PikraPerms.hasWifiPermissions(ctx)) {
                PikraState.setAutoSyncPending(ctx, true)
                note(ctx, "근처 Wi-Fi 기기 권한 없음($trigger)")
                return
            }
            if (!running.compareAndSet(false, true)) return
            // 사진 설명·삭제(PikraVision)와 겹쳐 같은 GlassesWifi 상태를 덮어쓰지 않게 소유자 표시를 먼저 잡는다.
            if (!GlassesWifi.claimJob(JOB_OWNER)) {
                running.set(false)
                PikraState.setAutoSyncPending(ctx, true)
                return
            }
            lastAttemptAt = now
            // 실행 도중 앱이 종료되면 다음에 다시 시도하도록 pending을 남겨 둔다.
            PikraState.setAutoSyncPending(ctx, true)
            Thread({ runSync(ctx, trigger) }, "pikra-auto-sync").start()
        } catch (_: Exception) {
        }
    }

    private fun isWifiRadioEnabled(ctx: Context): Boolean = try {
        val wm = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wm.isWifiEnabled
    } catch (_: Exception) {
        false
    }

    private fun runSync(ctx: Context, trigger: String) {
        var total = 0
        var ok = 0
        var failed = 0
        var deletedRequested = 0
        var stillPresent = -1
        var deleteAfter = false
        var success = false
        try {
            note(ctx, "시작 · 트리거=$trigger")
            // 1) 안경 Wi-Fi(P2P) 연결 + media.config 목록
            if (!GlassesWifi.fetchListBlocking(ctx)) {
                failed = -1
                val reason = GlassesWifi.lastError.ifBlank { "목록을 받지 못함" }
                note(ctx, "실패 · $reason")
                PikraState.setAutoSyncRetryAt(ctx, System.currentTimeMillis())
                return
            }
            val all = GlassesWifi.files.toList()
            total = all.size
            if (all.isEmpty()) {
                success = true
                note(ctx, "완료 · 안경에 새 파일 없음")
                return
            }
            deleteAfter = PikraState.isDeleteAfterDownloadEnabled(ctx)
            note(ctx, "파일 ${total}개 저장 시작 · 가져온 뒤 삭제=${if (deleteAfter) "켜짐" else "꺼짐"}")

            // 2) 기존 GlassesWifi 다운로드 경로 그대로 — 저장 검증(바이트·Content-Length) 성공한 항목만,
            //    deleteAfter면 0x39 삭제. doDownload 끝에서 Wi-Fi를 해제한다.
            GlassesWifi.downloadFiles(ctx, all)
            GlassesWifi.waitDownload(10 * 60_000L)
            ok = GlassesWifi.lastDownloadOk
            failed = GlassesWifi.lastDownloadFailed
            if (GlassesWifi.lastDownloadTotal > 0) total = GlassesWifi.lastDownloadTotal
            val deleted = GlassesWifi.lastDeletedNames
            deletedRequested = deleted.size

            // 3) 삭제 설정이 켜져 있었다면 — 안경 media.config를 짧게 다시 조회해 실제로 사라졌는지 확인한다.
            if (deleteAfter && deleted.isNotEmpty()) {
                try {
                    Thread.sleep(800L)
                } catch (_: InterruptedException) {
                }
                if (GlassesWifi.fetchListBlocking(ctx, releaseAfter = true)) {
                    val names = GlassesWifi.files.map { it.name }.toSet()
                    stillPresent = deleted.count { it in names }
                    deleted.forEach { n -> if (n !in names) GlassesWifi.forgetName(n) }
                } else {
                    stillPresent = -1
                    // 확인을 못 했어도 파일은 폰에 저장됐다 — 목록에서만 지운다.
                    deleted.forEach { n -> GlassesWifi.forgetName(n) }
                }
            }

            val doneText = "가져온 파일 ${ok}/${total}개 · 실패 ${failed}개" +
                (if (deleteAfter && deletedRequested > 0) {
                    " · 안경 삭제 요청 ${deletedRequested}개" +
                        (if (stillPresent >= 0) " (확인: 남아 있음 ${stillPresent}개)" else " (삭제 확인 못 함)")
                } else "")

            if (failed == 0) {
                success = true
                PikraState.setAutoSyncRetryAt(ctx, 0L)
                note(ctx, "완료 · $doneText")
                if (ok > 0) PikraNotify.postAlert(ctx, "안경 사진 ${ok}개를 갤러리로 가져왔어요")
            } else {
                // 일부 실패 — 15분 쿨다운 뒤 남은 파일만 다시 시도한다.
                PikraState.setAutoSyncRetryAt(ctx, System.currentTimeMillis())
                note(ctx, "일부 실패 · $doneText · 15분 뒤 다시 시도")
                PikraNotify.postAlert(ctx, "안경 사진 ${ok}개를 가져왔고 ${failed}개는 실패했어요")
            }
        } catch (e: Exception) {
            note(ctx, "실패 · 예외 ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
            PikraState.setAutoSyncRetryAt(ctx, System.currentTimeMillis())
        } finally {
            try {
                if (success) {
                    PikraState.setLastAutoSyncDate(ctx, PikraState.todayDateString())
                    PikraState.setAutoSyncPending(ctx, false)
                } else {
                    PikraState.setAutoSyncPending(ctx, true)
                }
            } catch (_: Exception) {
            }
            // 배터리 최적화 — 성공·실패·예외 모두 Wi-Fi Direct(P2P)를 즉시 해제한다.
            try {
                GlassesWifi.releaseNetwork()
            } catch (_: Exception) {
            }
            GlassesWifi.releaseJob(JOB_OWNER)
            running.set(false)
        }
    }

    private const val JOB_OWNER = "autosync"
}
