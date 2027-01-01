package com.jarvis.companion

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.WpsInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.bluetooth.BluetoothAdapter

enum class ShareState { OFF, CONNECTING, STREAMING, ERROR }

data class ShareStatus(
    val state: ShareState = ShareState.OFF,
    /** 지금 단계(화면 표시용): "효과음", "안경 연결 확인 중", "안경 Wi-Fi 연결 중…" 등 */
    val stage: String = "",
    /** 자세한 한 줄 */
    val detail: String = "",
    /** "HeyCyan" / "EyeVue" */
    val source: String = "",
    val url: String = "",
    val error: String = "",
    val startedAt: Long = 0L,
    val firstFrameAt: Long = 0L,
    val frames: Long = 0L
) {
    val isActive: Boolean get() = state == ShareState.CONNECTING || state == ShareState.STREAMING
}

/**
 * 0.5.2 '같이 보자' — 안경 실시간 영상 공유.
 *
 * 순서(영빈님 확인): ① 효과음(서비스가 명령 즉시 재생) → ② 안경 Wi-Fi·스트림 연결(여기) →
 * ③ 앱 화면에 안경 실시간 영상 → ④ 그 프레임이 VisionFrameStore에 계속 최신으로 올라가
 *    제미나이(gemini-3.5-flash-lite)가 질문 시점의 최신 화면을 함께 본다.
 *
 * 연결은 두 계열을 순서대로 시도한다(안경이 어느 쪽인지 실기 미확인):
 *   · HeyCyan: BLE 0x41 [02 01 14 01] → 0x41 [02 03] 폴 → 0x73 08/0x41 IP → Wi-Fi Direct(P2P)
 *              → rtsp://<ip>:8554/ch0 → rtsp://<ip>:554/testH264VideoStreamer / 정지 0x41 [02 01 15 01]
 *   · EyeVue : BLE 0x67 [30](AP 라이브) → SSID 알림 0x25 → WifiNetworkSpecifier(비번 12345678)
 *              → http://<ip>/?custom=1&cmd=3001&par=1 → rtsp://<ip>/xxx.mov → rtsp://<ip>/h264
 *              / 정지 0x44 [30 01]
 * 모든 단계 결과(성공/실패, IP, URL, 첫 프레임 유무)를 진단 로그 "[안경 영상] ..."로 남긴다.
 */
object GlassesLivePreview {

    const val SOURCE_NAME = "안경"
    private const val TAG = "[안경 영상]"

    private val _status = MutableStateFlow(ShareStatus())
    val status: StateFlow<ShareStatus> = _status.asStateFlow()

    /** 화면에 띄울 최신 프레임(회전 보정됨). */
    private val _frame = MutableStateFlow<Bitmap?>(null)
    val frame: StateFlow<Bitmap?> = _frame.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    private var generation = 0

    @Volatile
    private var stopRequested = false

    private var worker: Thread? = null

    // 활성 자원(정리용)
    private var attempt: PlayerSession? = null
    private var p2p: P2pSession? = null
    private var apSession: ApSession? = null
    private var p2pNet: Network? = null
    private var apNet: Network? = null
    private var activeProtocol: String = ""
    private var lastPublishAt = 0L
    private var streamStartedAt = 0L

    // 0.6.6: 라이브 모드(0x41 02 01 14 01 / 14 02) 상태 — heycyan-ref HeyCyanLiveMode 규칙.
    //  · 0x14 시작을 보냈으면 응답을 확인한 뒤 0x15 01 정지, 정지 뒤 늦은 0x14 수락이 오면 0x15 01 한 번 더.
    //  · 0x04 전송 모드(0.6.4/0.6.5)는 0.6.6에서 더 이상 쓰지 않는다.
    @Volatile private var heycyanLiveStarted = false
    @Volatile private var heycyanLiveStartAt = 0L
    @Volatile private var heycyanLiveStartAckedAt = 0L
    @Volatile private var heycyanLiveStopSentAt = 0L
    // 0.6.6: 14 02 핫스폿 응답으로 받은 SSID·비번(0xFD 실패 뒤 HTTP 사진 폴백 재연결용).
    @Volatile private var heycyanSsid = ""
    @Volatile private var heycyanPass = ""

    val isActive: Boolean get() = _status.value.isActive

    /** 0.6.3: 영상 연결(BLE → 피어 검색 → P2P/핫스폿 → 첫 프레임) 진행 중인지. 이 동안은 다른 BLE 명령을 보류한다. */
    fun isConnecting(): Boolean = _status.value.state == ShareState.CONNECTING

    /** 0.6.2: Wi-Fi Direct(P2P)·안경 AP 연결에 필요한 런타임 권한. Android 13+는 근처 Wi-Fi 기기, 그 이하는 위치. */
    fun requiredWifiPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun hasWifiPermissions(context: Context): Boolean = requiredWifiPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    /** 폰 Wi-Fi가 켜져 있는지(P2P는 Wi-Fi가 꺼져 있으면 동작하지 않는다). */
    fun isPhoneWifiEnabled(context: Context): Boolean = try {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wm?.isWifiEnabled == true
    } catch (_: Exception) {
        false
    }

    private fun permissionName(p: String): String = p.substringAfterLast('.')

    private fun log(msg: String) {
        JarvisService.appendDiary("$TAG $msg")
    }

    private fun setStage(stage: String, detail: String = "") {
        val cur = _status.value
        if (cur.state == ShareState.OFF || cur.state == ShareState.ERROR) return
        _status.value = cur.copy(state = ShareState.CONNECTING, stage = stage, detail = detail)
    }

    /** 시작. 효과음은 서비스가 이미 냈고, 여기서는 연결부터 한다. 즉시 반환(별도 스레드). */
    fun start(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (_status.value.isActive) return
            generation++
            val gen = generation
            stopRequested = false
            activeProtocol = ""
            heycyanLiveStarted = false
            heycyanLiveStartAt = 0L
            heycyanLiveStartAckedAt = 0L
            heycyanLiveStopSentAt = 0L
            heycyanSsid = ""
            heycyanPass = ""
            heycyanPass = ""
            lastPublishAt = 0L
            streamStartedAt = 0L
            _frame.value = null
            GlassesLink.onThumbnailFrame = null
            GlassesLink.resetWifiTemp()
            _status.value = ShareStatus(
                state = ShareState.CONNECTING,
                stage = "연결 준비 중…",
                startedAt = System.currentTimeMillis()
            )
        }
        VisionFrameStore.setEnabled(true)
        VisionFrameStore.setPreferredSource(SOURCE_NAME)
        log("공유 보기 시작 — 안경 영상 연결 준비")
        val gen = generation
        val t = Thread({ runSession(ctx, gen) }, "jarvis-glasses-live")
        worker = t
        t.start()
    }

    /** 종료(음성 '그만 보자' 또는 화면 버튼). */
    fun stop(context: Context, reason: String) {
        val ctx = context.applicationContext
        val was = _status.value.state
        // 0.6.5: 이미 OFF/ERROR 로 바뀌었어도 하트비트·콜백은 반드시 정리한다(누수 방지).
        GlassesLink.setLiveHeartbeat(false, "그만 보기 ($reason)")
        GlassesLink.onThumbnailFrame = null
        GlassesLink.videoBleHold = false
        if (was == ShareState.OFF) return
        synchronized(lock) {
            generation++
            stopRequested = true
        }
        log("종료 요청 ($reason)")
        cleanup(ctx, sendProtocolStop = true, reason = "그만 보기 ($reason)")
        _frame.value = null
        VisionFrameStore.setPreferredSource(null)
        VisionFrameStore.setEnabled(false)
        VisionFrameStore.clear()
        _status.value = ShareStatus(state = ShareState.OFF)
        if (was == ShareState.STREAMING) {
            log("공유 보기 종료 완료 ($reason)")
        }
    }

    private fun fail(gen: Int, message: String) {
        // 0.6.6: 실패로 끝날 때도 0x14 라이브를 보냈으면 0x15 01 정지 규칙을 지킨다.
        if (activeProtocol == "heycyan" && heycyanLiveStarted) {
            sendHeyCyanLiveStopAsync("공유 보기 실패 · $message")
        }
        GlassesLink.setLiveHeartbeat(false, "공유 보기 실패")
        GlassesLink.onThumbnailFrame = null
        synchronized(lock) {
            if (gen != generation) return
            _status.value = ShareStatus(
                state = ShareState.ERROR,
                stage = "연결 실패",
                error = message,
                startedAt = _status.value.startedAt
            )
        }
        log("실패: $message")
        VisionFrameStore.setPreferredSource(null)
        VisionFrameStore.setEnabled(false)
        VisionFrameStore.clear()
        _frame.value = null
    }

    private fun cleanup(ctx: Context, sendProtocolStop: Boolean, reason: String = "") {
        GlassesLink.videoBleHold = false
        GlassesLink.setLiveHeartbeat(false, reason.ifBlank { if (sendProtocolStop) "정리(정지 명령)" else "정리(다음 단계)" })
        GlassesLink.onThumbnailFrame = null
        val proto = activeProtocol
        val player = attempt
        attempt = null
        try {
            player?.release()
        } catch (_: Exception) {
        }
        try {
            p2pNet?.let { NetRouter.unbind(ctx) }
            apNet?.let { NetRouter.unbind(ctx) }
        } catch (_: Exception) {
        }
        p2pNet = null
        apNet = null
        val p = p2p
        p2p = null
        try {
            p?.stop()
        } catch (_: Exception) {
        }
        val a = apSession
        apSession = null
        try {
            a?.stop()
        } catch (_: Exception) {
        }
        if (sendProtocolStop) {
            when (proto) {
                "heycyan" -> {
                    // 0.6.6: 0x14 라이브를 보냈으면 HeyCyanLiveMode 규칙대로 0x15 01 정지 — 응답을 기다렸다 보내고,
                    // 정지 뒤 늦은 0x14 수락이 오면 0x15 01을 한 번 더 보낸다. 0x14를 보내지 않았으면 보내지 않는다.
                    if (heycyanLiveStarted) {
                        sendHeyCyanLiveStopAsync("정리 명령 · $reason")
                    } else {
                        log("HeyCyan 라이브 정지 생략 — 보낸 0x14 라이브 없음 ($reason)")
                    }
                    log("공유 보기 정리 완료 — 라이브 하트비트 정지 · Wi-Fi/P2P 자원 해제 ($reason)")
                }
                "eyevue" -> {
                    log("정지 명령 전송 (EyeVue 0x44 30 01)")
                    GlassesLink.sendEyeVueCommand(0x44, byteArrayOf(0x30, 0x01), "라이브 정지(EyeVue)")
                }
            }
        }
    }

    private fun cancelled(gen: Int): Boolean = gen != generation || stopRequested

    private fun runSession(ctx: Context, gen: Int) {
        try {
            // ---- 0.6.2: 권한·Wi-Fi 확인 ----
            // 0.6.1 실기(17:44:50~17:45:04): 안경 WiFi Direct 피어를 하나도 못 찾고 실패했는데 원인 로그가 전혀 없었다.
            // P2P discoverPeers에 필요한 근처 Wi-Fi 기기 권한이 '같이 보자' 경로에서는 요청된 적이 없었고
            // (SecurityException이 try/catch에 조용히 먹혔다), reason을 '안경 피어를 찾지 못함'으로 덮어버렸다.
            setStage("권한·Wi-Fi 확인 중…")
            val missingPerms = requiredWifiPermissions().filter {
                ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED
            }
            val wifiOn = isPhoneWifiEnabled(ctx)
            log(
                "시작 전 확인 — 폰 Wi-Fi ${if (wifiOn) "켜짐" else "꺼짐"} · " +
                    "근처 Wi-Fi 권한 ${if (missingPerms.isEmpty()) "허용" else "없음(" + missingPerms.joinToString(",") { permissionName(it) } + ")"}"
            )
            if (missingPerms.isNotEmpty()) {
                fail(gen, "근처 Wi-Fi 기기 권한이 없어요. 앱 아래 [안경] 탭에서 '같이 보기 시작'을 누르면 권한을 물어봐요.")
                return
            }
            if (!wifiOn) {
                fail(gen, "폰 Wi-Fi가 꺼져 있어요. Wi-Fi를 켜면 안경 영상이 연결돼요.")
                return
            }

            // ---- ② 안경 BLE 연결 확인 ----
            setStage("안경 연결 확인 중…")
            if (!GlassesLink.isConnected()) {
                log("안경 BLE 연결 없음 — 저장된 안경에 연결 시도")
                GlassesLink.connectSaved(ctx)
                val deadline = System.currentTimeMillis() + 12_000L
                while (System.currentTimeMillis() < deadline && !cancelled(gen) && !GlassesLink.isConnected()) {
                    Thread.sleep(200L)
                }
            }
            if (cancelled(gen)) return
            if (!GlassesLink.isConnected()) {
                fail(gen, "안경 블루투스에 연결되지 않았어요. 안경 탐색기에서 연결·블루투스 권한을 확인해 주세요.")
                return
            }
            log("안경 BLE 연결 확인됨 · ${GlassesLink.familyLabel()} · 마지막 수신 ${GlassesLink.lastNotifyHex.take(48).ifBlank { "없음" }}")

            // 시도 순서: 안경 계열로 추정되는 쪽 먼저 → 다른 계열 → (HeyCyan이면 EyeVue AP, EyeVue면 HeyCyan)
            val order = if (GlassesLink.family == GlassesLink.FAMILY_EYEVUE) {
                listOf("eyevue", "heycyan")
            } else {
                listOf("heycyan", "eyevue")
            }
            var lastError = ""
            for (mode in order) {
                if (cancelled(gen)) return
                if (!GlassesLink.supports(if (mode == "heycyan") GlassesLink.FAMILY_HEYCYAN else GlassesLink.FAMILY_EYEVUE)) {
                    // 0.6.5: 계열을 이미 알면 다른 계열 건너뜀 로그는 남기지 않는다(혼동·로그 낭비).
                    if (GlassesLink.family.isBlank() || GlassesLink.family == GlassesLink.FAMILY_UNKNOWN) {
                        log("${modeLabel(mode)} 건너뜀 — 이 안경의 BLE 명령 채널이 없음")
                    }
                    continue
                }
                val result = if (mode == "heycyan") tryHeyCyan(ctx, gen) else tryEyeVue(ctx, gen)
                if (result == null) {
                    if (cancelled(gen)) return
                    log("${modeLabel(mode)} 방식 성공 — 스트림 유지")
                    return
                }
                if (result == RESULT_REPORTED) return
                lastError = result
                log("${modeLabel(mode)} 방식 실패: $result")
                cleanup(ctx, sendProtocolStop = true, reason = "${modeLabel(mode)} 실패 정리")
                activeProtocol = ""
            }
            if (!cancelled(gen)) {
                // 0.6.5: 화면에는 쉬운 말만, 자세한 기술 원인은 로그로만.
                log("실패 상세 — $lastError")
                fail(gen, "안경에서 실시간 영상을 열지 못했어요")
            }
        } catch (e: Exception) {
            if (!cancelled(gen)) {
                log("오류 상세 — ${e.javaClass.simpleName} ${e.message ?: ""}")
                cleanup(ctx, sendProtocolStop = true, reason = "오류 정리")
                fail(gen, "안경에서 실시간 영상을 열지 못했어요")
            }
        }
    }

    private fun modeLabel(mode: String) = if (mode == "heycyan") "HeyCyan" else "EyeVue"

    /** 성공하면 null, 실패하면 이유 문구. 이미 화면에 실패를 보고했으면 RESULT_REPORTED. */
    private fun tryHeyCyan(ctx: Context, gen: Int): String? {
        activeProtocol = "heycyan"
        // 0.6.3: 영상 연결이 끝날 때까지(성공·실패 모두) 다른 BLE 명령(안경 마이크 등)을 보류시킨다.
        GlassesLink.videoBleHold = true
        GlassesLink.resetWifiTemp()
        try {
            // ---- 0.6.7 0단계: 안경 AI 대화 마이크(0x07) 해제 ----
            // 0.6.6 실기(14:43:46~14:44:18): 안경이 AI 대화 중(currentWork=0x07 · 0x59 마이크 스트림)이면 0x41 09/14/15/06/01 이
            //  전부 status=0x00(거부(작업 중))으로 막혔다. 공식 종료 명령 0x41 [02 01 0B](heycyan-ref HeyCyanBleMicrophone.STOP)를
            //  먼저 보내 0x45 [07 01] 하트비트를 정지하고, 0x0B 응답(최대 1.5초) + 800ms 유휴로 펌웨어가 0x07 을 완전히 풀게 한다.
            log("HeyCyan 0.6.7 시작 — 먼저 안경 AI 마이크(0x07) 해제: 0x41 [02 01 0B] + 0x45 [07 01] 정지 @${clockText(System.currentTimeMillis())}")
            val releaseStatus = GlassesLink.stopAiMicForVideo("같이 보기 시작")
            Thread.sleep(AI_MIC_RELEASE_IDLE_MS)
            log("HeyCyan: 0x07 해제(0x41 0B) 결과 확인 — 응답 ${if (releaseStatus < 0) "없음" else "status=0x${"%02X".format(releaseStatus)}(${GlassesLink.controlStatusText(releaseStatus)})"} · ${AI_MIC_RELEASE_IDLE_MS}ms 유휴 완료 → 0x41 09 → 0x14 01 순서 시작")
            if (cancelled(gen)) return "취소됨"

            // ---- 0.6.6 0단계: 직전 세션의 0x04 전송 모드가 남아 있을 가능성만 대비한 짧은 유휴 정리 ----
            //  · 라이브 시작(0x14) 전에는 0x41 06(화질)·0x41 01(사진 촬영)을 절대 보내지 않는다 — 안경 카메라가 유휴여야 한다.
            //  · 0x41 09 가 FF FF 여도 오류로 중단하지 않는다.
            log("HeyCyan 0.6.6 시작 — 공식 라이브 모드(0x41 [02 01 14 01]) 최우선 @${clockText(System.currentTimeMillis())}")
            val idleSeq = GlassesLink.controlReplySeq
            GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x09), "전송 모드 정리(0x41 09)", videoCommand = true)
            Thread.sleep(600L)
            if (GlassesLink.controlReplySeq > idleSeq && GlassesLink.lastControlMode == 0x09) {
                log(
                    "HeyCyan: 시작 전 0x41 09 정리 응답 — status=0x${"%02X".format(GlassesLink.lastControlStatus)}" +
                        "(${GlassesLink.controlStatusText(GlassesLink.lastControlStatus)}) ${GlassesLink.currentWorkText(GlassesLink.lastControlCurrentWork)}" +
                        (if (GlassesLink.lastControlStatus == 0xFF) " · 유휴 상태(무시하고 진행)" else "")
                )
            } else {
                log("HeyCyan: 시작 전 0x41 09 응답 없음 — 유휴 상태로 보고 그대로 진행")
            }
            if (cancelled(gen)) return "취소됨"

            // ---- 1단계: 공식 라이브 모드 0x41 [02 01 14 01] (Wi-Fi Direct) ----
            val p2pOut = tryHeyCyanLiveWifiDirect(ctx, gen)
            if (p2pOut.started) return null
            if (cancelled(gen)) return "취소됨"
            if (p2pOut.lowBattery) {
                heycyanLiveStarted = false
                cleanup(ctx, sendProtocolStop = false, reason = "배터리 부족 정리")
                fail(gen, "안경 배터리가 부족해서 실시간 영상을 켤 수 없어요. 충전한 뒤 다시 시도해 주세요.")
                return RESULT_REPORTED
            }
            if (p2pOut.tempHigh) {
                stopHeyCyanLiveBlocking("온도 높음 정리", gen)
                cleanup(ctx, sendProtocolStop = false, reason = "온도 높음 정리")
                fail(gen, "안경 온도가 높아요(${GlassesLink.wifiTempC}℃). 잠시 식힌 뒤 다시 시도해 주세요.")
                return RESULT_REPORTED
            }
            log("HeyCyan: 14 01 라이브(Wi-Fi Direct) 불발 — ${p2pOut.error}")
            stopHeyCyanLiveBlocking("Wi-Fi Direct 불발 정리", gen)
            cleanup(ctx, sendProtocolStop = false, reason = "Wi-Fi Direct 단계 정리")
            activeProtocol = "heycyan"
            GlassesLink.videoBleHold = true
            if (cancelled(gen)) return "취소됨"

            // ---- 2단계: 보조 라이브 0x41 [02 01 14 02] (글래스 핫스폿) 1회 ----
            val hsOut = tryHeyCyanLiveHotspot(ctx, gen)
            if (hsOut.started) return null
            if (cancelled(gen)) return "취소됨"
            if (hsOut.lowBattery) {
                heycyanLiveStarted = false
                cleanup(ctx, sendProtocolStop = false, reason = "배터리 부족 정리")
                fail(gen, "안경 배터리가 부족해서 실시간 영상을 켤 수 없어요. 충전한 뒤 다시 시도해 주세요.")
                return RESULT_REPORTED
            }
            if (hsOut.tempHigh) {
                stopHeyCyanLiveBlocking("온도 높음 정리", gen)
                cleanup(ctx, sendProtocolStop = false, reason = "온도 높음 정리")
                fail(gen, "안경 온도가 높아요(${GlassesLink.wifiTempC}℃). 잠시 식힌 뒤 다시 시도해 주세요.")
                return RESULT_REPORTED
            }
            log("HeyCyan: 14 02 라이브(핫스폿) 불발 — ${hsOut.error}")
            stopHeyCyanLiveBlocking("핫스폿 불발 정리", gen)
            cleanup(ctx, sendProtocolStop = false, reason = "핫스폿 단계 정리")
            activeProtocol = "heycyan"
            GlassesLink.videoBleHold = true
            if (cancelled(gen)) return "취소됨"
            // 0x15 01 정리가 끝난 유휴 상태 — 안경이 다음 제어 명령을 받을 짧은 틈.
            Thread.sleep(250L)
            if (cancelled(gen)) return "취소됨"

            // ---- 3단계: 0xFD BLE 새 사진 폴백 (14 01·14 02 시도와 0x15 01 정리가 모두 끝난 유휴 상태에서만) ----
            setStage("안경에서 새 사진 찍는 중…")
            log("HeyCyan: 라이브 14 01·14 02 모두 불발 → 유휴 상태에서 새 사진(0x41 01) + 0xFD 썸네일 폴백 @${clockText(System.currentTimeMillis())}")
            val shot = tryHeyCyanBlePhotoOnce(gen, qualitySent = false)
            if (cancelled(gen)) return "취소됨"
            if (shot != null) {
                // 0xFD 썸네일 성공 → Wi-Fi 전환 없이 BLE 사진 모드로 계속(발열·배터리 부담 없음)
                return tryHeyCyanBlePhotoLoop(gen, shot)
            }
            if (GlassesLink.isWifiTempHigh()) {
                fail(gen, "안경 온도가 높아요(${GlassesLink.wifiTempC}℃). 잠시 식힌 뒤 다시 시도해 주세요.")
                return RESULT_REPORTED
            }
            if (cancelled(gen)) return "취소됨"

            // ---- 4단계: 0xFD 도 실패 → HTTP 사진 폴백(14 02 핫스폿 네트워크가 있으면). 예전 사진 기준선 차단은 그대로 ----
            val httpErr = tryHeyCyanHttpPhotoFallbackAfterBle(ctx, gen)
            if (httpErr == null) return null
            if (httpErr == RESULT_REPORTED) return RESULT_REPORTED
            if (cancelled(gen)) return "취소됨"
            return "Wi-Fi Direct 실패 — ${p2pOut.error} · 핫스폿 실패 — ${hsOut.error} · 0xFD 사진 실패 · HTTP 사진 폴백 — $httpErr"
        } finally {
            GlassesLink.videoBleHold = false
        }
    }

    /** 0.6.6: 라이브 단계(14 01/14 02) 결과. */
    private class LiveOutcome(
        val started: Boolean = false,
        val lowBattery: Boolean = false,
        val tempHigh: Boolean = false,
        val error: String = ""
    )

    /** 0.6.6: 0x14 라이브 시작 응답 결과. */
    private class LiveStartResult(
        val kind: Int,
        val status: Int,
        val work: Int,
        val at: Long,
        val gotIp: String,
        val ssid: String,
        val pass: String
    )

    /**
     * 0.6.6 RTSP 주소 우선순위 — heycyan-ref LivePreviewManager 와 같다:
     *  rtsp://<ip>:8554/ch0 최우선 → rtsp://<ip>:554/testH264VideoStreamer → 추가 경로(live, stream, video, h264, "") + 추가 포트.
     */
    private fun liveRtspUrls(ip: String, openPorts: List<Int>): List<String> {
        val out = LinkedHashSet<String>()
        val rtspPorts = ArrayList<Int>()
        if (openPorts.contains(8554)) rtspPorts.add(8554)
        if (openPorts.contains(554)) rtspPorts.add(554)
        for (port in openPorts) {
            if (port in RTSP_PORTS && port !in rtspPorts) rtspPorts.add(port)
        }
        if (rtspPorts.isEmpty()) {
            rtspPorts.add(8554)
            rtspPorts.add(554)
        }
        if (rtspPorts.contains(8554)) out.add("rtsp://$ip:8554/ch0")
        if (rtspPorts.contains(554)) out.add("rtsp://$ip:554/testH264VideoStreamer")
        for (port in rtspPorts) {
            for (path in RTSP_STREAM_PATHS) {
                out.add(if (path.isEmpty()) "rtsp://$ip:$port/" else "rtsp://$ip:$port/$path")
            }
        }
        return out.toList()
    }

    private fun clockText(ms: Long): String {
        val fmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.KOREA)
        return fmt.format(java.util.Date(ms))
    }

    // ------------------------------------------------------------------
    // 0.6.5: 새 사진 촬영(0x41 01) + BLE 0xFD 썸네일
    //   · heycyan-ref HeyCyanPhotoCapture / HeyCyanThumbnailFrames:
    //     품질 0x41 [02 01 06 q q] → 250ms 뒤 셔터 0x41 [02 01 01] → 0x73 0x02(사진 찍힘) 알림
    //     → 0xFD 요청 [BC FD .. payload 01 <idx lo> <idx hi>] → 응답 [BC FD .. ?? total(2 LE) index(2 LE) data…]
    //   0.6.6: 0x06 거절(FF FF) 무시 · 0x01 응답이 status=0x00/currentWork=0x06 이어도 0x73 0x02 를 5초 끝까지 대기
    // ------------------------------------------------------------------

    /** 유휴 상태에서 시도한 마지막 촬영 시각·사진 찍힘 확인 여부(HTTP 폴백의 기준선 판단용). */
    @Volatile private var lastBleCaptureAt = 0L
    @Volatile private var lastBleCaptureReady = false

    private class BleShot(val jpeg: ByteArray, val captureAtMs: Long)

    /** 새 사진 1장을 유휴 상태에서 찍고 0xFD 썸네일까지 받아 본다. 성공하면 JPEG. */
    private fun tryHeyCyanBlePhotoOnce(gen: Int, qualitySent: Boolean): BleShot? {
        if (!GlassesLink.isConnected()) return null
        if (GlassesLink.isWifiTempHigh()) {
            log("0xFD 사진: 안경 온도 높음(${GlassesLink.wifiTempC}℃) — 촬영 시도 생략")
            return null
        }
        if (!qualitySent) {
            // 0.6.6: 화질 설정 0x41 06 은 FF FF 로 거절될 수 있다 — 결과만 로그로 남기고 무시한 뒤 400ms 뒤 0x41 01 단독 촬영.
            val q = 0x01 // heycyan-ref QUICK
            val qSeq = GlassesLink.controlReplySeq
            GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x06, q.toByte(), q.toByte()), "사진 품질(0x41 06 Quick)", videoCommand = true)
            Thread.sleep(400L)
            if (cancelled(gen)) return null
            val qReply = if (GlassesLink.controlReplySeq > qSeq && GlassesLink.lastControlMode == 0x06) {
                "status=0x${"%02X".format(GlassesLink.lastControlStatus)}(${GlassesLink.controlStatusText(GlassesLink.lastControlStatus)}) ${GlassesLink.currentWorkText(GlassesLink.lastControlCurrentWork)}"
            } else "응답 없음"
            log("0xFD 사진: 사진 품질(0x41 06 Quick) 결과 — $qReply · 무시하고 0x41 01 촬영 단독 진행")
        }
        var shutterAt = 0L
        var aiMicRetried = false
        var shutterTries = 0
        var lastShutterAt = 0L
        while (shutterTries < 2 && !cancelled(gen)) {
            shutterTries++
            lastShutterAt = System.currentTimeMillis()
            val seqBeforeShutter = GlassesLink.controlReplySeq
            if (!GlassesLink.sendHeyCyanControl(
                    byteArrayOf(0x02, 0x01, 0x01),
                    if (shutterTries == 1) "새 사진 촬영(0x41 01)" else "새 사진 촬영(0x41 01) 재시도",
                    videoCommand = true
                )
            ) return null
            lastBleCaptureAt = lastShutterAt
            lastBleCaptureReady = false
            var replyLogged = false
            var busyAi07 = false
            val readyDeadline = lastShutterAt + 5_000L
            while (System.currentTimeMillis() < readyDeadline && !cancelled(gen)) {
                if (GlassesLink.photoReadyAt >= lastShutterAt) break
                if (!replyLogged && GlassesLink.controlReplySeq > seqBeforeShutter && GlassesLink.lastControlMode == 0x01) {
                    replyLogged = true
                    val st = GlassesLink.lastControlStatus
                    val work = GlassesLink.lastControlCurrentWork
                    if (st == 0x01) {
                        log("0xFD 사진: 촬영 수락(status=0x01) — 0x73 0x02(사진 찍힘) 기다리는 중")
                    } else if (st == 0x00 && work == 0x07) {
                        // 0.6.7: AI 대화 중(0x07)이라 촬영이 거절됐다 — 5초를 기다려도 0x73 0x02 가 오지 않는다. 0x41 0B 로 해제하고 1회만 재시도.
                        busyAi07 = true
                        log("0xFD 사진: 촬영 응답 status=0x00 · ${GlassesLink.currentWorkText(work)} — 0x73 0x02 대기 대신 0x07 해제(0x41 0B) 뒤 1회만 재시도")
                        break
                    } else if (st == 0x00) {
                        // 0.6.5 버그 수정: status=0x00 & currentWork=0x06(카메라)은 '거부'가 아니라 '지금 찍는 중'이다.
                        //  0.6.5 는 여기서 바로 0xFD 를 생략해 버렸지만, 실기에서는 2.02초 뒤 0x73 0x02 가 도착했다.
                        log("0xFD 사진: 촬영 응답 status=0x00 · ${GlassesLink.currentWorkText(work)} — 작업 중. 0xFD 시도 생략하지 않고 0x73 0x02(사진 찍힘)를 5초 끝까지 기다림")
                    } else {
                        log("0xFD 사진: 촬영 응답 status=0x${"%02X".format(st)}(${GlassesLink.controlStatusText(st)}) · ${GlassesLink.currentWorkText(work)} — 0x73 0x02 대기 계속")
                    }
                }
                Thread.sleep(100L)
            }
            if (cancelled(gen)) return null
            if (busyAi07) {
                if (aiMicRetried) {
                    log("0xFD 사진: 촬영이 다시 currentWork=0x07 로 거절됨 — 재시도 없음")
                    return null
                }
                aiMicRetried = true
                GlassesLink.stopAiMicForVideo("currentWork=0x07 재해제 · 0x41 01")
                for (i in 0 until (AI_MIC_BUSY_RETRY_IDLE_MS / 100L).toInt()) {
                    if (cancelled(gen)) break
                    Thread.sleep(100L)
                }
                if (cancelled(gen)) return null
                continue
            }
            break
        }
        shutterAt = lastShutterAt
        if (cancelled(gen)) return null
        if (GlassesLink.photoReadyAt < shutterAt) {
            log("0xFD 사진: 사진 찍힘 알림(0x73 0x02)이 5초 안에 없음 — 0xFD 시도 생략")
            return null
        }
        lastBleCaptureReady = true
        log("0xFD 사진: 새 사진 찍힘 확인(${GlassesLink.photoReadyAt - shutterAt}ms) — 0xFD 썸네일 요청")
        val jpeg = downloadHeyCyanThumbnail(gen)
        if (jpeg == null) return null
        return BleShot(jpeg, shutterAt)
    }

    private val thumbLock = Any()
    private var thumbFrames: ArrayDeque<ByteArray>? = null

    private fun downloadHeyCyanThumbnail(gen: Int): ByteArray? {
        val queue = ArrayDeque<ByteArray>()
        synchronized(thumbLock) { thumbFrames = queue }
        GlassesLink.onThumbnailFrame = { frame ->
            synchronized(thumbLock) {
                val q = thumbFrames
                if (q != null && q.size < 1024) q.addLast(frame)
            }
        }
        GlassesLink.resetThumbnailLogCount()
        val maxMs = 12_000L
        try {
            val started = System.currentTimeMillis()
            var parts = ArrayList<ByteArray>()
            var total = -1
            var requestsSent = 0
            fun request(index: Int) {
                val payload = byteArrayOf(0x01, (index and 0xFF).toByte(), ((index shr 8) and 0xFF).toByte())
                GlassesLink.sendHeyCyanFrame(0xFD, payload, "썸네일 패킷 #$index 요청", logTx = requestsSent < 3, videoCommand = true)
                requestsSent++
            }
            var restarts = 0
            request(0)
            var lastProgressAt = System.currentTimeMillis()
            while (System.currentTimeMillis() - started < maxMs && !cancelled(gen)) {
                val frame = synchronized(thumbLock) { thumbFrames?.removeFirstOrNull() }
                if (frame == null) {
                    if (System.currentTimeMillis() - lastProgressAt >= 2_000L) {
                        if (restarts >= 3) break
                        restarts++
                        log("0xFD 썸네일: 2초 동안 응답 없음 — 패킷 ${parts.size}/${if (total > 0) total else "?"} 부터 다시 요청 ($restarts/3)")
                        request(parts.size)
                        lastProgressAt = System.currentTimeMillis()
                    } else {
                        Thread.sleep(15L)
                    }
                    continue
                }
                if (frame.size < 11 || (frame[1].toInt() and 0xFF) != 0xFD) continue
                val pTotal = u16le(frame, 7)
                val pIndex = u16le(frame, 9)
                if (pTotal == 0) {
                    // 안경이 전송 세션을 끝냈다 — 처음부터 다시 요청
                    restarts++
                    log("0xFD 썸네일: 안경이 전송 종료(count=0, index=$pIndex) — 처음부터 다시 요청 ($restarts/3)")
                    if (restarts > 3) break
                    parts = ArrayList(); total = -1
                    request(0); lastProgressAt = System.currentTimeMillis(); continue
                }
                if (total < 0) total = pTotal
                if (pTotal != total) {
                    log("0xFD 썸네일: 패킷 수가 바뀜($total→$pTotal) — 중단")
                    break
                }
                if (pIndex < parts.size) {
                    request(parts.size); continue
                }
                if (pIndex != parts.size) {
                    log("0xFD 썸네일: 순서 어긋남(기대 ${parts.size}, 받음 $pIndex) — 중단")
                    break
                }
                val data = frame.copyOfRange(11, frame.size)
                if (parts.sumOf { it.size } + data.size > 4 * 1024 * 1024) {
                    log("0xFD 썸네일: 크기 상한(4MB) 초과 — 중단")
                    break
                }
                parts.add(data)
                lastProgressAt = System.currentTimeMillis()
                if (parts.size <= 2 || parts.size == total || parts.size % 8 == 0) {
                    log("0xFD 썸네일: 패킷 ${parts.size}/$total (${data.size}B)")
                }
                if (parts.size == total) {
                    val out = ByteArray(parts.sumOf { it.size })
                    var off = 0
                    for (p in parts) {
                        p.copyInto(out, off); off += p.size
                    }
                    val ok = out.size > 4 && out[0] == 0xFF.toByte() && out[1] == 0xD8.toByte() &&
                        out[out.size - 2] == 0xFF.toByte() && out[out.size - 1] == 0xD9.toByte()
                    if (ok) {
                        log("0xFD 썸네일 완성 — ${out.size}B, 패킷 ${total}개, ${System.currentTimeMillis() - started}ms")
                        return out
                    }
                    log("0xFD 썸네일: 받은 데이터가 온전한 JPEG가 아님(${out.size}B) — 버리고 다시 요청")
                    parts = ArrayList(); total = -1
                    restarts++
                    if (restarts > 3) break
                    request(0); lastProgressAt = System.currentTimeMillis(); continue
                }
                request(parts.size)
            }
            log("0xFD 썸네일 실패 — ${System.currentTimeMillis() - started}ms (패킷 ${parts.size}/${if (total > 0) total else 0} · 재시도 ${restarts}회)")
            return null
        } finally {
            synchronized(thumbLock) { thumbFrames = null }
            if (GlassesLink.onThumbnailFrame != null) GlassesLink.onThumbnailFrame = null
        }
    }

    private fun u16le(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun decodeJpeg(bytes: ByteArray): Bitmap? = try {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: Exception) {
        null
    }

    /**
     * 0.6.5: 0xFD 썸네일이 되면 Wi-Fi 없이 BLE로 몇 초마다 새 사진을 찍어 화면·제미나이에 보여 준다.
     *  · 안전 간격 6초 · 최대 8분 · 연속 실패 3회 중단 · 온도 55℃ 이상 중단 · '그만 보기' 즉시 중단.
     * 성공(사용자가 멈춤)하면 null, 화면에 실패를 보고했으면 RESULT_REPORTED, 초기 실패면 이유 문구.
     */
    private fun tryHeyCyanBlePhotoLoop(gen: Int, first: BleShot): String? {
        GlassesLink.videoBleHold = true
        try {
            val firstBmp = decodeJpeg(first.jpeg)
            if (firstBmp == null) {
                log("0xFD 사진: 첫 썸네일 디코드 실패 (${first.jpeg.size}B)")
                return "0xFD 썸네일 디코드 실패"
            }
            var count = 0
            fun show(jpeg: ByteArray, bmp: Bitmap) {
                count++
                _frame.value = bmp
                try {
                    VisionFrameStore.encodeForVision(bmp).let { v -> VisionFrameStore.update(v, SOURCE_NAME, null) }
                } catch (_: Exception) {
                }
                val now = System.currentTimeMillis()
                synchronized(lock) {
                    val cur = _status.value
                    if (cur.state == ShareState.CONNECTING || cur.state == ShareState.STREAMING) {
                        _status.value = cur.copy(
                            state = ShareState.STREAMING,
                            stage = "안경 사진 보기 (몇 초마다 새로 찍어요)",
                            detail = "방금 찍은 안경 사진 ${bmp.width}x${bmp.height} · ${jpeg.size / 1024}KB",
                            source = "HeyCyan(사진)",
                            url = "ble://0xFD/${count}",
                            error = "",
                            firstFrameAt = if (cur.firstFrameAt > 0L) cur.firstFrameAt else now,
                            frames = count.toLong()
                        )
                    }
                }
            }
            show(first.jpeg, firstBmp)
            log("0xFD 사진: 첫 사진 표시 (${firstBmp.width}x${firstBmp.height}, ${first.jpeg.size}B) — BLE 사진 모드 계속")
            val loopStarted = System.currentTimeMillis()
            var fails = 0
            while (!cancelled(gen)) {
                if (System.currentTimeMillis() - loopStarted >= BLE_PHOTO_MAX_MS) {
                    log("0xFD 사진: 최대 유지 시간(${BLE_PHOTO_MAX_MS / 60_000}분) 도달 — 반복 촬영 종료")
                    fail(gen, "안경 사진 보기를 오래 해서 잠시 멈췄어요. 다시 '같이 보자'라고 말해 주세요.")
                    return RESULT_REPORTED
                }
                if (GlassesLink.isWifiTempHigh()) {
                    log("0xFD 사진: 안경 온도 높음(${GlassesLink.wifiTempC}℃) — 반복 촬영 중단")
                    fail(gen, "안경 온도가 높아요(${GlassesLink.wifiTempC}℃). 잠시 식힌 뒤 다시 시도해 주세요.")
                    return RESULT_REPORTED
                }
                // 다음 촬영까지 6초 간격 — 그 사이에도 멈춤 요청을 빨리 본다.
                val gapUntil = System.currentTimeMillis() + BLE_PHOTO_INTERVAL_MS
                while (System.currentTimeMillis() < gapUntil && !cancelled(gen)) Thread.sleep(150L)
                if (cancelled(gen)) break
                val shot = tryHeyCyanBlePhotoOnce(gen, qualitySent = true)
                if (cancelled(gen)) break
                if (shot == null) {
                    fails++
                    if (fails >= 3) {
                        log("0xFD 사진: 연속 3회 촬영·수신 실패 — 반복 촬영 중단")
                        fail(gen, "안경에서 새 사진을 더 못 받았어요. 다시 '같이 보자'라고 말해 주세요.")
                        return RESULT_REPORTED
                    }
                    continue
                }
                fails = 0
                val bmp = decodeJpeg(shot.jpeg)
                if (bmp != null) show(shot.jpeg, bmp)
            }
            log("0xFD 사진: BLE 사진 모드 종료 — 사진 ${count}장 표시")
            return if (count > 0) null else "0xFD 썸네일 실패"
        } finally {
            GlassesLink.videoBleHold = false
        }
    }

    /**
     * 0.6.6 HeyCyan 라이브 1단계 — 공식 실시간 라이브 모드 0x41 [02 01 14 01] (Wi-Fi Direct).
     * heycyan-ref LivePreviewManager + HeyCyanLiveMode 순서 그대로:
     *  ① discoverPeers 먼저(라이브 중 0x0F 재설정 금지 — 탐색 타임아웃 재설정 없음)
     *  ② 라이브 하트비트 0x45 [04 01] 시작(10분 상한·55℃ 가드·모든 종료 경로 정지는 GlassesLink 가 유지)
     *  ③ 0x41 [02 01 14 01] → 최대 8초 응답 대기(0x8A 저배터리 · 0x00 작업 중 · 0xFF 거절 · 무응답 규칙)
     *  ④ 시작 350ms 뒤부터 0x41 [02 03] IP 폴(첫 회 + 6회마다/500ms) · IP를 받으면 즉시 중단
     *  ⑤ W630_* 피어 → WPS PBC 연결 → P2P 대역(192.168.49.x) 안 IP 만 인정 → 포트 확인 → RTSP 재생
     *  ⑥ 정지 규칙: 0x14 를 보냈으면 응답 확인 뒤 0x15 01, 정지 뒤 늦은 0x14 수락이면 0x15 01 한 번 더.
     */
    private fun tryHeyCyanLiveWifiDirect(ctx: Context, gen: Int): LiveOutcome {
        setStage("안경 Wi-Fi Direct(P2P) 피어 찾는 중…")
        val p = P2pSession(ctx, ::log)
        synchronized(lock) { p2p = p }
        if (!p.begin()) {
            return LiveOutcome(error = "P2P 시작 실패 — ${p.lastError.ifBlank { "피어 검색을 켜지 못함" }}")
        }
        GlassesLink.clearWifiInfo()
        heycyanSsid = ""
        heycyanPass = ""
        val t0 = System.currentTimeMillis()
        if (!GlassesLink.isConnected()) return LiveOutcome(error = "BLE 명령 전송 실패 — 안경 연결 없음")
        log("HeyCyan 0.6.6 라이브 — ① P2P 피어 검색 먼저 시작(0x0F 재설정 금지) · ② 라이브 하트비트 0x45 [04 01] · ③ BLE 0x41 [02 01 14 01] @${clockText(t0)}")
        GlassesLink.setLiveHeartbeat(true, "라이브 0x14 01")

        val start = startHeyCyanLive(p, gen, byteArrayOf(0x02, 0x01, 0x14, 0x01), "라이브 시작(HeyCyan 0x41 14 01)", hotspot = false)
        if (cancelled(gen)) return LiveOutcome(error = "취소됨")
        when (start.kind) {
            START_LOW_BATTERY -> {
                heycyanLiveStarted = false
                return LiveOutcome(lowBattery = true, error = "안경 배터리 부족(0x8A)")
            }
            START_TEMP -> return LiveOutcome(tempHigh = true, error = "안경 온도 높음(${GlassesLink.wifiTempC}℃)")
            START_SEND_FAIL -> return LiveOutcome(error = "BLE 명령 전송 실패")
            START_TIMEOUT -> {
                // HeyCyanLiveMode: 무응답(NO_ANSWER)이어도 stop 은 남는다 — 0x15 01 정지 뒤 다음 단계로.
                log("HeyCyan: 0x14 01 응답이 두 번 모두 없음(NO_ANSWER) — HeyCyanLiveMode 정지 규칙대로 0x15 01 정리하고 다음 단계로")
                stopHeyCyanLiveBlocking("무응답 정리", gen)
                return LiveOutcome(error = "0x14 01 라이브 시작 무응답(2회 · 각 8초)")
            }
            START_BUSY -> {
                log("HeyCyan: 0x14 01 가 두 번 모두 작업 중 응답(${GlassesLink.currentWorkText(start.work)}) — 정지 0x15 01 정리 뒤 다음 단계로")
                stopHeyCyanLiveBlocking("작업 중 정리", gen)
                return LiveOutcome(error = "0x14 01 작업 중 응답(2회 · ${GlassesLink.currentWorkText(start.work)})")
            }
        }
        // START_ACCEPTED(0x01 수락) 또는 START_REFUSED(0xFF 등): 그대로 피어·IP 관찰 계속
        val refused = start.kind == START_REFUSED
        var ip = start.gotIp

        // ---- 피어 찾기: 0x0F 재설정 없이(라이브 중 금지) 남은 시간만 더 기다린다 ----
        val peerWaitMs = if (refused) 4_000L else 14_000L
        var lastIpPoll = 0L
        val peer = p.waitForPeer(GlassesLink.deviceName, GlassesLink.deviceMac, peerWaitMs, { cancelled(gen) }) {
            // IP 폴은 1.5초에 한 번, IP를 받으면 중단(로그 도배 방지)
            val now = System.currentTimeMillis()
            if (ip.isBlank() && now - lastIpPoll >= 1_500L) {
                lastIpPoll = now
                GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x03), "IP 요청(HeyCyan 0x41 02 03)", videoCommand = true, logTx = false)
            }
            if (ip.isBlank() && GlassesLink.lastWifiIpAt >= t0 && GlassesLink.wifiIp.isNotBlank()) {
                ip = GlassesLink.wifiIp
                log("HeyCyan: 피어를 기다리는 중 안경 IP 수신 $ip · IP 폴 중단")
            }
        }
        if (cancelled(gen)) return LiveOutcome(error = "취소됨")
        if (peer == null) {
            val ipNote = if (GlassesLink.lastWifiIpAt >= t0 && GlassesLink.wifiIp.isNotBlank()) " · 받은 IP ${GlassesLink.wifiIp}" else " · IP 없음"
            return LiveOutcome(error = "안경 피어를 찾지 못함 (${p.wifiStateLine()} · ${p.statsLine()} · 마지막 discover 오류 ${p.discoverError.ifBlank { "없음" }} · requestPeers 실패 ${p.peerRequestFailures}회$ipNote)")
        }
        log("[안경 영상] P2P 피어 선택: ${peer.deviceName.ifBlank { "(이름없음)" }} / ${peer.deviceAddress} (status=${peer.status}) · ${p.statsLine()}")

        val net = p.connect(peer, 20_000L) { cancelled(gen) }
        if (cancelled(gen)) return LiveOutcome(error = "취소됨")
        if (net == null) return LiveOutcome(error = "Wi-Fi Direct 그룹 실패 — ${p.lastError.ifBlank { "그룹이 형성되지 않음" }}")
        synchronized(lock) { p2pNet = net }

        // ---- P2P 그룹 대역(예: 192.168.49.x) 안의 IP만 안경 IP로 인정. 다른 대역 잔재 IP(192.168.31.1 등)는 배제 ----
        val gw = gatewayIp(ctx, net)
        val localP2p = localIpv4(ctx, net)
        val bandPrefix = subnetPrefix(localP2p.ifBlank { gw }).ifBlank { "192.168.49." }
        log("HeyCyan: P2P 그룹 연결됨 · 폰 주소=${localP2p.ifBlank { "-" }} · 게이트웨이=${gw.ifBlank { "-" }} · 안경 IP 대역=$bandPrefix")
        val ignoredIps = LinkedHashSet<String>()
        var ignoredLogged = false
        var bandIp = if (ip.startsWith(bandPrefix)) ip else ""
        if (ip.isNotBlank() && bandIp.isBlank() && ignoredIps.add(ip) && !ignoredLogged) {
            ignoredLogged = true
            log("HeyCyan: P2P 대역($bandPrefix) 밖의 IP $ip 는 무시 — 이전 핫스폿 잔재로 봄")
        }
        val ipDeadline = System.currentTimeMillis() + 6_000L
        var lastPoll = 0L
        while (bandIp.isBlank() && System.currentTimeMillis() < ipDeadline && !cancelled(gen)) {
            val now = System.currentTimeMillis()
            val cur = GlassesLink.wifiIp
            if (GlassesLink.lastWifiIpAt >= t0 && cur.isNotBlank()) {
                if (cur.startsWith(bandPrefix)) {
                    if (cur != bandIp) {
                        if (bandIp.isNotBlank()) log("HeyCyan: 새 P2P IP 도착 → TCP/HTTP 대상 즉시 교체 $bandIp → $cur")
                        bandIp = cur
                        break
                    }
                } else if (ignoredIps.add(cur) && !ignoredLogged) {
                    ignoredLogged = true
                    log("HeyCyan: P2P 대역($bandPrefix) 밖의 IP $cur 는 무시 — 이전 핫스폿 잔재로 봄")
                }
            }
            if (now - lastPoll >= 1_500L) {
                lastPoll = now
                GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x03), "IP 요청(HeyCyan 0x41 02 03)", videoCommand = true, logTx = false)
            }
            Thread.sleep(100L)
        }
        if (cancelled(gen)) return LiveOutcome(error = "취소됨")
        if (bandIp.isBlank()) {
            log("HeyCyan: P2P 그룹은 형성됐지만 대역($bandPrefix) 안에 안경 IP 없음 — 무시한 IP=${ignoredIps.joinToString(",").ifBlank { "없음" }} · 게이트웨이=$gw")
            return LiveOutcome(error = "P2P 그룹은 형성됐지만 안경 IP를 받지 못함 (대역 $bandPrefix · 무시한 IP ${ignoredIps.joinToString(",").ifBlank { "없음" }})")
        }
        log("HeyCyan: P2P 네트워크 연결됨 · 안경 IP=$bandIp")

        // ---- 포트 확인 + RTSP 재생 ----
        if (GlassesLink.isWifiTempHigh()) return LiveOutcome(tempHigh = true, error = "안경 온도 높음(${GlassesLink.wifiTempC}℃)")
        val probe = probeRtspPorts(net, bandIp, "P2P")
        var openPorts = probe.open
        if (probe.reachable) {
            openPorts = (openPorts + scanExtraPorts(net, bandIp, "P2P")).distinct()
        }
        val rtspOpen = openPorts.filter { it in RTSP_PORTS }
        if (rtspOpen.isEmpty()) {
            log("HeyCyan: P2P 연결됨($bandIp)이지만 RTSP 포트(8554/554 등)가 열려 있지 않음 — 열린 포트 ${if (openPorts.isEmpty()) "없음" else openPorts.joinToString(",")} (호스트 ${if (probe.reachable) "응답" else "무응답"})")
            return LiveOutcome(error = "P2P 연결됨($bandIp)이지만 RTSP 포트 없음 (열린 포트 ${if (openPorts.isEmpty()) "없음" else openPorts.joinToString(",")})")
        }
        GlassesLink.videoBleHold = false
        val urls = liveRtspUrls(bandIp, openPorts)
        log("HeyCyan: P2P RTSP 재생 시도 — 열린 포트 ${rtspOpen.joinToString(",")} · 주소 후보 ${urls.size}개 (${urls.take(3).joinToString(" → ")}${if (urls.size > 3) " → …" else ""})")
        val err = playUrls(ctx, gen, "HeyCyan", urls, rotationDeg = 0, net = net)
        if (err == null) return LiveOutcome(started = true)
        return LiveOutcome(error = "P2P RTSP 재생 실패 — $err")
    }

    /**
     * 0.6.6 보조 라이브 2단계 — 안경 핫스폿 0x41 [02 01 14 02] 1회 시험 (heycyan-ref HeyCyanCommands.LIVE_START_HOTSPOT).
     *  · 14 01(Wi-Fi Direct)이 피어·IP·RTSP를 못 열면 0x15 01 정리 뒤 유휴 상태에서 1회만 보낸다.
     *  · 응답 원문 hex 와 HeyCyanControlReply.liveHotspot 형식(SSID/비번 포함 여부)을 로그로 남긴다.
     *  · SSID·비번이 오면 핫스폿에 붙어 8554/554 + 추가 포트 스캔 뒤 RTSP 재생.
     */
    private fun tryHeyCyanLiveHotspot(ctx: Context, gen: Int): LiveOutcome {
        setStage("안경 핫스폿 라이브 시도 중…")
        GlassesLink.clearWifiInfo()
        heycyanSsid = ""
        heycyanPass = ""
        val sentAt = System.currentTimeMillis()
        if (!GlassesLink.isConnected()) return LiveOutcome(error = "BLE 명령 전송 실패 — 안경 연결 없음")
        log("HeyCyan 0.6.6 보조 — 유휴 상태에서 핫스폿 라이브 0x41 [02 01 14 02] 1회 시도 @${clockText(sentAt)}")
        GlassesLink.setLiveHeartbeat(true, "라이브 0x14 02 (핫스폿)")
        val start = startHeyCyanLive(null, gen, byteArrayOf(0x02, 0x01, 0x14, 0x02), "라이브 시작·핫스폿(HeyCyan 0x41 14 02)", hotspot = true)
        if (cancelled(gen)) return LiveOutcome(error = "취소됨")
        when (start.kind) {
            START_LOW_BATTERY -> {
                heycyanLiveStarted = false
                return LiveOutcome(lowBattery = true, error = "안경 배터리 부족(0x8A)")
            }
            START_TEMP -> return LiveOutcome(tempHigh = true, error = "안경 온도 높음(${GlassesLink.wifiTempC}℃)")
            START_SEND_FAIL -> return LiveOutcome(error = "BLE 명령 전송 실패")
        }
        val ssid = start.ssid
        val pass = start.pass
        val raw = GlassesLink.lastControlReplyHex.ifBlank { "없음" }
        log(
            "HeyCyan: 0x14 02 시도 결과 — status=0x${"%02X".format(start.status)}(${GlassesLink.controlStatusText(start.status)}) · " +
                "${GlassesLink.currentWorkText(start.work)} · liveHotspot 형식 SSID/비번 ${if (ssid.isBlank()) "없음(미포함)" else "포함(SSID=$ssid · 비번 ${if (pass.isBlank()) "없음" else "받음"})"} · 원문 hex=$raw"
        )
        if (ssid.isBlank()) {
            return LiveOutcome(error = "0x14 02 응답에 SSID·비번 없음 (status=0x${"%02X".format(start.status)} · ${GlassesLink.currentWorkText(start.work)})")
        }
        heycyanSsid = ssid
        heycyanPass = pass
        val wifiPass = pass.ifBlank { "123456789" }
        setStage("안경 핫스폿 연결 중… ($ssid)")
        val ap = ApSession(ctx, ::log)
        synchronized(lock) { apSession = ap }
        val net = ap.connect(ssid, wifiPass, 12_000L) { cancelled(gen) }
        if (cancelled(gen)) return LiveOutcome(error = "취소됨")
        if (net == null) {
            log("HeyCyan: 핫스폿 연결 실패 — ${ap.lastError.ifBlank { "시간 초과" }}")
            return LiveOutcome(error = "핫스폿 AP 연결 실패 — ${ap.lastError.ifBlank { "시간 초과" }}")
        }
        synchronized(lock) { apNet = net }
        val gw = gatewayIp(ctx, net)
        val candidates = LinkedHashSet<String>()
        if (GlassesLink.lastWifiIpAt >= sentAt && GlassesLink.wifiIp.isNotBlank()) candidates.add(GlassesLink.wifiIp)
        if (gw.isNotBlank()) candidates.add(gw)
        for (fallback in listOf("192.168.4.1", "192.168.43.1", "192.168.169.1")) candidates.add(fallback)
        val list = candidates.toList()
        log("HeyCyan: 핫스폿 연결됨 (SSID=$ssid) · 안경 IP 후보=${list.joinToString(",")} (게이트웨이=$gw)")
        GlassesLink.videoBleHold = false
        var lastPlayErr = ""
        for (ip in list) {
            if (cancelled(gen)) return LiveOutcome(error = "취소됨")
            if (GlassesLink.isWifiTempHigh()) return LiveOutcome(tempHigh = true, error = "안경 온도 높음(${GlassesLink.wifiTempC}℃)")
            val probe = probeRtspPorts(net, ip, "핫스폿")
            val extra = if (probe.reachable) scanExtraPorts(net, ip, "핫스폿") else emptyList()
            val allOpen = (probe.open + extra).distinct()
            val rtspOpen = allOpen.filter { it in RTSP_PORTS }
            if (rtspOpen.isNotEmpty()) {
                val urls = liveRtspUrls(ip, allOpen)
                log("HeyCyan: 핫스폿 RTSP 재생 시도 $ip — 열린 포트 ${allOpen.joinToString(",")} · 주소 후보 ${urls.size}개")
                val err = playUrls(ctx, gen, "HeyCyan(핫스폿)", urls, rotationDeg = 0, net = net)
                if (err == null) return LiveOutcome(started = true)
                lastPlayErr = "$ip:$err"
            } else if (probe.reachable) {
                log("HeyCyan: 핫스폿 연결됨($ip)이지만 RTSP 포트 없음 — 열린 포트 ${if (allOpen.isEmpty()) "없음" else allOpen.joinToString(",")}")
                lastPlayErr = "$ip:RTSP 포트 없음 (열린 포트 ${if (allOpen.isEmpty()) "없음" else allOpen.joinToString(",")})"
            }
            if (probe.reachable) break // 응답한 호스트가 안경이다 — 나머지 대체 후보는 더 찔러 보지 않는다
        }
        return LiveOutcome(error = "핫스폿 연결됨(${list.joinToString(",")})이지만 영상·사진을 받지 못함${if (lastPlayErr.isNotBlank()) " ($lastPlayErr)" else ""}")
    }

    /**
     * 0.6.6: 0x14 라이브 시작(+응답 대기·IP 폴·피어 감시). heycyan-ref HeyCyanLiveMode 규칙:
     *  · 0x8A 저배터리 → 중단(정지할 것 없음).
     *  · status=0x00 + currentWork 0x01/0x02/0x04/0x06 같은 작업 중 응답 → 0x73 0x02(사진 찍힘)나 최대 2.5초 대기 후 1회만 재시도.
     *  · 0xFF 등 거절 응답 → 원문 hex·currentWork 를 로그에 남기고, 남은 8초 창 동안 IP 폴·피어 감시(재대기 없음).
     *  · 무응답(8초) → 0x15 01 정리 → 2초 대기 → 1회 재시도. 두 번 다 무응답이면 NO_ANSWER.
     *  · 시작 350ms 뒤 첫 0x41 [02 03] IP 폴, 이후 500ms 간격 중 6회마다, IP를 받으면 즉시 중단.
     *  · hotspot=true(14 02)는 1회만 시도하고 SSID·비번이 올 때까지 응답 창을 유지한다.
     */
    private fun startHeyCyanLive(
        p: P2pSession?,
        gen: Int,
        command: ByteArray,
        label: String,
        hotspot: Boolean
    ): LiveStartResult {
        var attempt = 0
        // 0.6.7: currentWork=0x07(AI 대화 중) 때문에 작업 중 응답이 오면 0x41 0B 로 한 번 더 해제하고 1회만 재시도한다.
        var aiMicRetried = false
        var maxAttempts = 2
        var last = LiveStartResult(START_TIMEOUT, -1, -1, 0L, "", "", "")
        while (attempt < maxAttempts && !cancelled(gen)) {
            attempt++
            val sentAt = System.currentTimeMillis()
            heycyanLiveStarted = true
            heycyanLiveStartAt = sentAt
            heycyanLiveStartAckedAt = 0L
            val seqBefore = GlassesLink.controlReplySeq
            if (!GlassesLink.sendHeyCyanControl(command, if (attempt == 1) label else "$label 재시도", videoCommand = true)) {
                return LiveStartResult(START_SEND_FAIL, -1, -1, sentAt, "", "", "")
            }
            if (attempt == 1) setStage(if (hotspot) "안경 핫스폿 라이브 켜는 중…" else "안경 실시간 카메라 켜는 중…")

            val replyDeadline = sentAt + LIVE_START_REPLY_MS
            var kind = START_TIMEOUT
            var st = -1
            var work = -1
            var replyAt = 0L
            var gotIp = ""
            var gotSsid = ""
            var gotPass = ""
            var pollCount = 0
            var nextPollAt = sentAt + 350L
            var lastPeerReq = 0L

            while (System.currentTimeMillis() < replyDeadline && !cancelled(gen)) {
                val now = System.currentTimeMillis()
                if (GlassesLink.isWifiTempHigh()) { kind = START_TEMP; break }

                // ---- 0x8A 저배터리 응답 ----
                if (GlassesLink.lowBatteryAt >= sentAt) {
                    kind = START_LOW_BATTERY
                    st = 0
                    work = 0x8A
                    replyAt = GlassesLink.lowBatteryAt
                    log("HeyCyan: 라이브 시작 응답 — 배터리 부족(0x8A) @${clockText(replyAt)} · 안경 배터리가 부족해 라이브를 켤 수 없음")
                    break
                }

                // ---- 0x14 응답 (dataType 1, workType 0x14) ----
                if (kind == START_TIMEOUT && GlassesLink.controlReplySeq > seqBefore && GlassesLink.lastControlMode == 0x14) {
                    st = GlassesLink.lastControlStatus
                    work = GlassesLink.lastControlCurrentWork
                    replyAt = GlassesLink.lastControlReplyAt
                    heycyanLiveStartAckedAt = replyAt
                    kind = when (st) {
                        0x01 -> START_ACCEPTED
                        0x00 -> START_BUSY
                        else -> START_REFUSED
                    }
                    log(
                        "HeyCyan: ${if (hotspot) "0x14 02" else "0x14 01"} 응답 — status=0x${"%02X".format(st)}(${GlassesLink.controlStatusText(st)}) · " +
                            "${GlassesLink.currentWorkText(work)} (${now - sentAt}ms) · 원문 ${GlassesLink.lastControlReplyHex.take(160)}"
                    )
                    if (kind == START_ACCEPTED && !hotspot) {
                        // 수락(0x01) — 응답을 받았다. 안경 IP·피어는 이어지는 단계에서 계속 기다린다.
                        break
                    }
                    if (kind == START_REFUSED) {
                        log(
                            "HeyCyan: 0x14 ${if (hotspot) "02" else "01"} 응답이 수락(0x01)이 아님 — status=0x${"%02X".format(st)}" +
                                "${if (st == 0xFF) "(거절/무응답)" else ""} · ${GlassesLink.currentWorkText(work)} · " +
                                "펌웨어가 별도 응답 없이 IP/P2P/핫스폿을 여는지 남은 시간 동안 IP 폴·피어 감시 계속"
                        )
                    }
                }

                // ---- 안경 IP 수신: 받으면 즉시 IP 폴 중단(로그 도배 방지) ----
                val curIp = GlassesLink.wifiIp
                if (gotIp.isBlank() && GlassesLink.lastWifiIpAt >= sentAt && curIp.isNotBlank()) {
                    gotIp = curIp
                    log("HeyCyan: 라이브 시작 뒤 안경 IP 수신 $gotIp (${now - sentAt}ms) — IP 폴 중단")
                }

                // ---- 핫스폿 SSID·비번 수신 ----
                if (hotspot && GlassesLink.lastWifiSsidAt >= sentAt && GlassesLink.wifiSsid.isNotBlank()) {
                    gotSsid = GlassesLink.wifiSsid
                    gotPass = GlassesLink.wifiPass
                    log("HeyCyan: 0x14 02 응답에 핫스폿 SSID·비번 수신 — SSID=$gotSsid · 비번 ${if (gotPass.isBlank()) "없음" else "받음"} (${now - sentAt}ms)")
                    break
                }

                // ---- IP 폴(0x41 [02 03]): 시작 350ms 뒤 첫 회, 이후 500ms 간격 중 6회마다 ----
                if (gotIp.isBlank() && now >= nextPollAt) {
                    if (pollCount == 0 || pollCount % 6 == 0) {
                        GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x03), "IP 요청(HeyCyan 0x41 02 03)", videoCommand = true, logTx = false)
                    }
                    pollCount++
                    nextPollAt = now + 500L
                }

                // ---- 피어 감시(관찰) ----
                if (p != null && now - lastPeerReq >= 1_000L) {
                    lastPeerReq = now
                    p.refreshPeers()
                }

                // ---- 작업 중 응답: 0x73 0x02(사진 찍힘)나 최대 2.5초 대기 뒤 재시도 판단 ----
                if (kind == START_BUSY && (GlassesLink.photoReadyAt >= sentAt || now - sentAt >= 2_500L)) {
                    log("HeyCyan: 0x14 시작 응답이 작업 중(status=0x00 · ${GlassesLink.currentWorkText(work)}) — ${if (GlassesLink.photoReadyAt >= sentAt) "0x73 0x02(사진 찍힘) 확인" else "2.5초 대기"} 뒤 재시도 판단")
                    break
                }
                if (kind == START_REFUSED && gotIp.startsWith("192.168.49.")) break
                Thread.sleep(50L)
            }
            if (cancelled(gen)) return LiveStartResult(START_TIMEOUT, -1, -1, sentAt, gotIp, gotSsid, gotPass)
            last = LiveStartResult(kind, st, work, replyAt, gotIp, gotSsid, gotPass)

            if (kind == START_LOW_BATTERY || kind == START_TEMP || kind == START_SEND_FAIL) return last

            // 0.6.7: 응답이 currentWork=0x07(AI 대화 중)이면 0x41 0B 를 한 번 더 보내 해제하고 1.2초 뒤 해당 명령을 1회만 재시도한다.
            if (kind == START_BUSY && work == 0x07 && !aiMicRetried) {
                aiMicRetried = true
                log("HeyCyan: ${if (hotspot) "0x14 02" else "0x14 01"} 응답이 ${GlassesLink.currentWorkText(work)} — 0x07 해제(0x41 0B)를 한 번 더 보내고 ${AI_MIC_BUSY_RETRY_IDLE_MS}ms 뒤 해당 명령을 1회만 재시도")
                GlassesLink.stopAiMicForVideo("currentWork=0x07 재해제")
                for (i in 0 until (AI_MIC_BUSY_RETRY_IDLE_MS / 100L).toInt()) {
                    if (cancelled(gen)) break
                    Thread.sleep(100L)
                }
                maxAttempts = attempt + 1
                continue
            }
            if (hotspot) return last // 14 02 는 1회만 시도 (0x07 재해제 재시도는 위에서 1회만)

            if (attempt == 1) {
                when (kind) {
                    START_ACCEPTED -> return last
                    START_REFUSED -> return last // 명시적 FF 거절 — 쓸데없는 8초 재대기 없이 바로 다음 단계로
                    START_BUSY -> continue      // 0x73 0x02/2.5초 대기 완료 — 1회만 재시도
                    else -> {                   // START_TIMEOUT — HeyCyanLiveMode: 0x15 정리 → 2초 대기 → 1회 재시도
                        log("HeyCyan: 0x14 ${if (hotspot) "02" else "01"} 응답 없음(8초) — HeyCyanLiveMode 규칙대로 0x15 01 정리 → 2초 대기 → 1회 재시도")
                        stopHeyCyanLiveBlocking("응답 없음 1차 정리", gen)
                        for (i in 0 until 20) {
                            if (cancelled(gen)) break
                            Thread.sleep(100L)
                        }
                        continue
                    }
                }
            }
        }
        return last
    }

    /** 0.6.6: 0x15 01 정지 — 응답을 기다릴 수 있는 작업 스레드용. 정지 뒤 늦은 0x14 수락이 오면 0x15 01을 한 번 더 보낸다. */
    private fun stopHeyCyanLiveBlocking(reason: String, gen: Int) {
        if (!heycyanLiveStarted) {
            log("HeyCyan 정지 생략 — 보낸 0x14 라이브 없음 ($reason)")
            return
        }
        heycyanLiveStarted = false
        heycyanLiveStopSentAt = System.currentTimeMillis()
        val seqBefore = GlassesLink.controlReplySeq
        log("정지 명령 전송 (HeyCyan 0x41 02 01 15 01 · $reason)")
        GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x15, 0x01), "라이브 정지(HeyCyan)", videoCommand = true)
        var waited = 0L
        var lateHandled = false
        while (waited < LIVE_STOP_REPLY_MS && !cancelled(gen)) {
            Thread.sleep(100L)
            waited += 100L
            if (GlassesLink.controlReplySeq > seqBefore) {
                when (GlassesLink.lastControlMode) {
                    0x15 -> {
                        log("HeyCyan: 라이브 정지 응답 확인 — status=0x${"%02X".format(GlassesLink.lastControlStatus)}(${GlassesLink.controlStatusText(GlassesLink.lastControlStatus)}) ${GlassesLink.currentWorkText(GlassesLink.lastControlCurrentWork)} (${waited}ms)")
                        return
                    }
                    0x14 -> if (!lateHandled) {
                        lateHandled = true
                        log("HeyCyan: 정지 뒤 늦은 0x14 응답 수신(${GlassesLink.controlStatusText(GlassesLink.lastControlStatus)}) — 0x41 [02 01 15 01] 한 번 더 전송")
                        GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x15, 0x01), "라이브 정지 재전송(HeyCyan)", videoCommand = true)
                    }
                }
            }
        }
        log("HeyCyan: 라이브 정지 응답 대기 끝(${waited}ms) — 마지막 0x41 응답 ${GlassesLink.lastControlSummary()}")
    }

    /** 0.6.6: 0x15 01 정지 — 화면 스레드(중지 버튼·실패 정리)용. 응답 확인은 2초 뒤 메인 핸들러에서 한다. */
    private fun sendHeyCyanLiveStopAsync(reason: String) {
        if (!heycyanLiveStarted) return
        heycyanLiveStarted = false
        heycyanLiveStopSentAt = System.currentTimeMillis()
        val seqBefore = GlassesLink.controlReplySeq
        log("정지 명령 전송 (HeyCyan 0x41 02 01 15 01 · $reason)")
        GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x15, 0x01), "라이브 정지(HeyCyan)", videoCommand = true)
        mainHandler.postDelayed({
            val changed = GlassesLink.controlReplySeq > seqBefore
            val mode = GlassesLink.lastControlMode
            if (changed && mode == 0x15) {
                log("HeyCyan: 라이브 정지 응답 확인 — status=0x${"%02X".format(GlassesLink.lastControlStatus)}(${GlassesLink.controlStatusText(GlassesLink.lastControlStatus)}) ${GlassesLink.currentWorkText(GlassesLink.lastControlCurrentWork)}")
            } else if (changed && mode == 0x14) {
                log("HeyCyan: 정지 뒤 늦은 0x14 응답 수신(${GlassesLink.controlStatusText(GlassesLink.lastControlStatus)}) — 0x41 [02 01 15 01] 한 번 더 전송")
                GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x15, 0x01), "라이브 정지 재전송(HeyCyan)", videoCommand = true)
            } else {
                log("HeyCyan: 라이브 정지 응답 없음 — 마지막 0x41 응답 ${GlassesLink.lastControlSummary()}")
            }
        }, 2_000L)
    }

    /**
     * 0.6.6: 0xFD BLE 썸네일도 실패했을 때의 HTTP 사진 폴백.
     * 14 02 핫스폿 응답으로 받아 둔 SSID·비번이 있으면 그 핫스폿에 다시 붙어, 기존
     * tryHeyCyanPhotoFallback(기존 사진 기준선·촬영 시각 필터)으로 새 사진만 확인한다.
     * 핫스폿 정보가 없으면 네트워크가 없으므로 생략한다(기준선 차단은 그대로 유지).
     */
    private fun tryHeyCyanHttpPhotoFallbackAfterBle(ctx: Context, gen: Int): String? {
        val ssid = heycyanSsid
        if (ssid.isBlank()) {
            log("HeyCyan(사진): HTTP 사진 폴백 생략 — 핫스폿 정보(SSID) 없음 (0xFD 실패)")
            return "네트워크 없음(핫스폿 정보 없음)"
        }
        setStage("실시간 영상이 안 열려 새 사진 확인 중…")
        log("HeyCyan(사진): HTTP 사진 폴백 — 14 02 핫스폿 정보(SSID=$ssid)로 다시 연결 시도")
        val wifiPass = heycyanPass.ifBlank { "123456789" }
        val ap = ApSession(ctx, ::log)
        synchronized(lock) { apSession = ap }
        val net = ap.connect(ssid, wifiPass, 12_000L) { cancelled(gen) }
        if (cancelled(gen)) return "취소됨"
        if (net == null) {
            log("HeyCyan(사진): HTTP 사진 폴백 핫스폿 재연결 실패 — ${ap.lastError.ifBlank { "시간 초과" }}")
            return "핫스폿 재연결 실패"
        }
        synchronized(lock) { apNet = net }
        val gw = gatewayIp(ctx, net)
        val candidates = LinkedHashSet<String>()
        if (GlassesLink.wifiIp.isNotBlank()) candidates.add(GlassesLink.wifiIp)
        if (gw.isNotBlank()) candidates.add(gw)
        for (fallback in listOf("192.168.4.1", "192.168.43.1", "192.168.169.1")) candidates.add(fallback)
        GlassesLink.videoBleHold = false
        var lastErr = ""
        for (ip in candidates) {
            if (cancelled(gen)) return "취소됨"
            if (GlassesLink.isWifiTempHigh()) break
            val probe = probeRtspPorts(net, ip, "핫스폿")
            val extra = if (probe.reachable) scanExtraPorts(net, ip, "핫스폿") else emptyList()
            val allOpen = (probe.open + extra).distinct()
            if (probe.reachable || allOpen.isNotEmpty()) {
                val httpPort = pickHttpPort(allOpen) ?: 80
                log("HeyCyan: 핫스폿 HTTP 사진 확인 시도 — $ip:$httpPort (열린 포트 ${if (allOpen.isEmpty()) "없음" else allOpen.joinToString(",")})")
                val photoErr = tryHeyCyanPhotoFallback(ctx, gen, net, ip, httpPort, lastBleCaptureAt, lastBleCaptureReady)
                if (photoErr == null) return null
                if (photoErr == RESULT_REPORTED) return RESULT_REPORTED
                lastErr = "$ip:$photoErr"
                break
            }
        }
        return lastErr.ifBlank { "핫스폿 네트워크에서 HTTP 서버 응답 없음" }
    }
    private class PortProbe(val open: List<Int>, val reachable: Boolean)

    /** 8554 / 554 TCP 확인 — 포트마다 결과를 로그로 남기고 열린 포트·호스트 도달 여부를 돌려준다. */
    private fun probeRtspPorts(net: Network, ip: String, tag: String): PortProbe {
        val open = ArrayList<Int>()
        var reachable = false
        for (port in intArrayOf(8554, 554)) {
            val started = System.currentTimeMillis()
            val detail = tcpProbeDetail(net, ip, port, 1_500)
            log("HeyCyan: TCP 확인($tag) $ip:$port → $detail (${System.currentTimeMillis() - started}ms)")
            if (detail.startsWith("응답")) {
                open.add(port)
                reachable = true
            } else if (detail.contains("ConnectException")) {
                // 연결 거절(refused)은 호스트가 살아 있다는 뜻 — 추가 포트 스캔을 해 볼 가치가 있다.
                reachable = true
            }
        }
        return PortProbe(open, reachable)
    }

    /** 0.6.5: 8554/554 외 자주 쓰이는 스트림·HTTP 포트를 짧은 시간(450ms)으로 한 번 훑어 열린 포트를 모두 로그로 남긴다. */
    private fun scanExtraPorts(net: Network, ip: String, tag: String): List<Int> {
        val open = ArrayList<Int>()
        val started = System.currentTimeMillis()
        for (port in EXTRA_SCAN_PORTS) {
            val detail = tcpProbeDetail(net, ip, port, 450)
            if (detail.startsWith("응답")) {
                open.add(port)
                log("HeyCyan: 포트 열림($tag) $ip:$port · $detail")
            }
        }
        log("HeyCyan: 포트 스캔($tag) $ip → 열린 포트 ${if (open.isEmpty()) "없음" else open.joinToString(",")} (${EXTRA_SCAN_PORTS.size}개 확인 · ${System.currentTimeMillis() - started}ms)")
        return open
    }

    private fun pickHttpPort(openPorts: List<Int>): Int? =
        openPorts.firstOrNull { it in HTTP_PORTS }

    private fun localIpv4(ctx: Context, net: Network): String = try {
        val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        cm?.getLinkProperties(net)?.linkAddresses
            ?.mapNotNull { it.address?.hostAddress }
            ?.firstOrNull { it.contains('.') && !it.startsWith("127.") } ?: ""
    } catch (_: Exception) {
        ""
    }

    private fun subnetPrefix(ip: String): String {
        val parts = ip.split(".")
        if (parts.size != 4) return ""
        return "${parts[0]}.${parts[1]}.${parts[2]}."
    }

    /** 0.6.5: 안경 사진 파일명(예: 20261231035258995.jpg) 앞자리 yyyyMMddHHmmssSSS 를 로컬 시각(ms)으로. */
    private fun photoNameTimeMs(name: String): Long {
        val digits = name.substringBefore('.').takeWhile { it.isDigit() }
        if (digits.length < 14) return 0L
        return try {
            val pattern = if (digits.length >= 17) "yyyyMMddHHmmssSSS" else "yyyyMMddHHmmss"
            val fmt = java.text.SimpleDateFormat(pattern, java.util.Locale.KOREA)
            fmt.isLenient = false
            fmt.parse(digits.take(if (digits.length >= 17) 17 else 14))?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * 0.6.5 사진 확인 폴백: RTSP(8554/554 등)가 열리지 않을 때, 이미 붙은 P2P/핫스폿의 안경 HTTP 파일 서버로
     * **이번 세션에 새로 찍은 사진 1장만** 받아 화면·제미나이에 보여 준다.
     *  · 목록: GET http://<ip>[:port]/files/media.config (User-Agent: okhttp/4.9.2 필수 — 피크라 실기)
     *  · 세션 시작 뒤 첫 목록에 있던 파일명을 기준선(baseline)으로 저장하고 전부 제외한다.
     *    기준선 밖이면서 파일명 시각이 촬영 시각(게이트) 이후인 파일만 새 사진으로 인정한다.
     *  · 전송 모드(0x04) 안에서는 0x41 01 촬영이 거부되므로 여기서 반복 촬영하지 않는다.
     *  · 안경 IP가 바뀌면(0x73 08) 진행 중에도 주소를 즉시 교체한다.
     * 성공(사용자가 멈춤)하면 null, 실패하면 이유 문구.
     */
    private fun tryHeyCyanPhotoFallback(
        ctx: Context,
        gen: Int,
        net: Network,
        ip: String,
        httpPort: Int,
        captureAtMs: Long,
        captureReady: Boolean
    ): String? {
        setStage("실시간 영상이 안 열려 새 사진 확인 중…")
        var activeIp = ip
        val portSuffix = if (httpPort == 80) "" else ":$httpPort"
        var base = "http://$activeIp$portSuffix"
        var listUrl = "$base/files/media.config"
        var baseline: Set<String>? = null
        val gateMs = if (captureReady && captureAtMs > 0L) captureAtMs - 3_000L else 0L
        log("HeyCyan(사진): 새 사진만 찾는다 — 촬영 확인 ${if (captureReady) "됨" else "안 됨"} · 기준 시각 ${if (gateMs > 0L) clockText(gateMs) else "없음"} · 주소 $base")
        var lastShownName = ""
        var listFails = 0
        var photoFails = 0
        var total = 0
        var listOkOnce = false
        var shownOnce = false
        var lastListLogAt = 0L
        var usedPort = httpPort
        val startedAt = System.currentTimeMillis()
        while (!cancelled(gen)) {
            val now = System.currentTimeMillis()
            if (GlassesLink.isWifiTempHigh()) {
                log("HeyCyan(사진): 안경 온도 높음(${GlassesLink.wifiTempC}℃) — 사진 확인 중단")
                break
            }
            // 0.6.5: 그룹 연결 뒤 새 IP(0x73 08)가 오면 진행 중인 폴백 루프에서도 즉시 교체
            val curWifiIp = GlassesLink.wifiIp
            if (GlassesLink.lastWifiIpAt >= startedAt && curWifiIp.isNotBlank() && curWifiIp != activeIp &&
                (subnetPrefix(activeIp).isBlank() || curWifiIp.startsWith(subnetPrefix(activeIp)))
            ) {
                log("HeyCyan(사진): 안경 IP 변경 감지 $activeIp → $curWifiIp — 주소 즉시 교체")
                activeIp = curWifiIp
                base = "http://$activeIp$portSuffix"
                listUrl = "$base/files/media.config"
                lastShownName = ""
            }
            val list = httpGetWithUa(net, listUrl, 3_000, 8_000)
            if (list == null || list.first !in 200..299) {
                listFails++
                if (!listOkOnce || now - lastListLogAt >= 10_000L) {
                    lastListLogAt = now
                    log("HeyCyan(사진): 목록 GET $listUrl → ${list?.first?.let { "HTTP $it" } ?: "응답 없음"} (목록 실패 $listFails)")
                }
                // 0.6.5: 80 이 아닌 포트로 시도했다가 목록이 안 되면 기본 80도 한 번 확인해 본다
                if (!listOkOnce && usedPort != 80 && listFails == 2) {
                    usedPort = 80
                    base = "http://$activeIp"
                    listUrl = "$base/files/media.config"
                    log("HeyCyan(사진): $httpPort 포트 응답 없음 — 기본 80 포트로 한 번 더 시도")
                }
            } else {
                listOkOnce = true
                val names = list.second.toString(Charsets.UTF_8).lineSequence()
                    .map { it.trim().trim('\u0000') }
                    .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("[") && !it.startsWith("{") && !it.contains("=") }
                    .map { it.substringBefore(",").trim() }
                    .filter { it.isNotEmpty() && !it.equals("media.config", true) }
                    .toList()
                val photos = names.filter { n ->
                    when (n.substringAfterLast('.', "").lowercase()) {
                        "jpg", "jpeg", "png" -> true
                        else -> false
                    }
                }.sortedDescending()
                var baseSet = baseline
                if (baseSet == null) {
                    baseSet = photos.toSet()
                    baseline = baseSet
                    log("HeyCyan(사진): 기준선 저장 — 기존 사진 ${baseSet.size}장은 전부 제외 (파일 ${names.size}개)")
                }
                // 기준선에 없고 + 촬영 시각 이후에 만들어진 파일만 새 사진으로 인정한다. 예전 사진은 절대 표시하지 않는다.
                val fresh = photos.filter { n ->
                    if (n in baseSet) return@filter false
                    val ts = photoNameTimeMs(n)
                    ts > 0L && gateMs > 0L && ts >= gateMs
                }
                val newest = fresh.firstOrNull()
                if (newest != null && newest != lastShownName) {
                    val img = httpGetWithUa(net, "$base/files/$newest", 3_000, 12_000)
                    if (img == null || img.first !in 200..299 || img.second.isEmpty()) {
                        photoFails++
                        log("HeyCyan(사진): 새 사진 GET /files/$newest → ${img?.first?.let { "HTTP $it" } ?: "응답 없음"} (사진 실패 $photoFails)")
                    } else {
                        val bmp = decodeJpeg(img.second)
                        if (bmp == null) {
                            photoFails++
                            log("HeyCyan(사진): 사진 디코드 실패 /files/$newest (${img.second.size}B)")
                        } else {
                            lastShownName = newest
                            total++
                            log("HeyCyan(사진): 새 사진 수신 $newest (${bmp.width}x${bmp.height}, ${img.second.size}B) — 이번 세션에 찍힌 새 사진")
                            shownOnce = true
                            _frame.value = bmp
                            try {
                                VisionFrameStore.encodeForVision(bmp).let { jpeg -> VisionFrameStore.update(jpeg, SOURCE_NAME, null) }
                            } catch (_: Exception) {
                            }
                            synchronized(lock) {
                                val cur = _status.value
                                if (cur.state == ShareState.CONNECTING || cur.state == ShareState.STREAMING) {
                                    _status.value = cur.copy(
                                        state = ShareState.STREAMING,
                                        stage = "안경 사진 보기 (방금 찍은 새 사진)",
                                        detail = "새 사진 $newest · ${bmp.width}x${bmp.height}",
                                        source = "HeyCyan(사진)",
                                        url = "$base/files/$newest",
                                        error = "",
                                        firstFrameAt = if (cur.firstFrameAt > 0L) cur.firstFrameAt else now,
                                        frames = total.toLong()
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (!shownOnce && System.currentTimeMillis() - startedAt >= 8_000L) {
                return "예전 사진은 모두 숨기고 새 사진만 기다렸지만 8초 안에 새 사진이 오지 않음 (목록 ${if (listOkOnce) "응답 있음" else "응답 없음"} · 목록 실패 $listFails · 사진 실패 $photoFails)"
            }
            // 2초 간격 — 그 사이에도 멈춤 요청을 빨리 본다.
            for (i in 0 until 8) {
                if (cancelled(gen)) break
                Thread.sleep(250L)
            }
        }
        if (shownOnce) {
            log("HeyCyan(사진): 사진 확인 종료 — 새 사진 ${total}장 표시")
            return null
        }
        return "취소됨"
    }
    /** 안경 HTTP 서버용 GET — User-Agent: okhttp/4.9.2 필수(없으면 media.config가 400). */
    private fun httpGetWithUa(net: Network, urlStr: String, connectTimeoutMs: Int, readTimeoutMs: Int): Pair<Int, ByteArray>? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            conn = (net.openConnection(url) as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("User-Agent", "okhttp/4.9.2")
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            code to bytes
        } catch (_: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    /** TCP 연결 확인 — 결과와 걸린 시간·소켓 출발 주소를 한 줄로 돌려준다. */
    private fun tcpProbeDetail(net: Network, ip: String, port: Int, timeoutMs: Int): String {
        if (ip.isBlank()) return "무응답(IP 없음)"
        return try {
            val s = net.socketFactory.createSocket() as java.net.Socket
            try {
                val t = System.currentTimeMillis()
                s.connect(java.net.InetSocketAddress(ip, port), timeoutMs)
                val ms = System.currentTimeMillis() - t
                val src = try {
                    "${s.localAddress?.hostAddress}:${s.localPort}"
                } catch (_: Exception) {
                    "?"
                }
                "응답(${ms}ms source=$src)"
            } finally {
                try {
                    s.close()
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            "무응답(${e.javaClass.simpleName}${e.message?.let { ": " + it.take(40) } ?: ""})"
        }
    }

    private fun gatewayIp(ctx: Context, net: Network): String = try {
        val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val lp = cm?.getLinkProperties(net)
        lp?.routes?.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress.orEmpty()
    } catch (_: Exception) {
        ""
    }

    private fun tryEyeVue(ctx: Context, gen: Int): String? {
        activeProtocol = "eyevue"
        setStage("안경에 실시간 영상 요청 중 (EyeVue)")
        log("EyeVue 방식 시도 — BLE 0x67 [30] (AP 라이브) 전송")
        GlassesLink.clearWifiInfo()
        if (!GlassesLink.sendEyeVueCommand(0x67, byteArrayOf(0x30), "라이브 시작(EyeVue 0x67 30)")) {
            return "BLE 명령 전송 실패"
        }
        val sentAt = System.currentTimeMillis()
        // ---- SSID 알림(0x25) 기다리기 ----
        setStage("안경 Wi-Fi 정보 기다리는 중 (EyeVue)")
        var ssid = ""
        val ssidDeadline = System.currentTimeMillis() + 7_000L
        while (System.currentTimeMillis() < ssidDeadline && !cancelled(gen)) {
            if (GlassesLink.lastNotifyAt >= sentAt && GlassesLink.wifiSsid.isNotBlank()) {
                ssid = GlassesLink.wifiSsid
                break
            }
            Thread.sleep(150L)
        }
        if (cancelled(gen)) return "취소됨"
        if (ssid.isBlank()) return "SSID 알림(0x25)을 받지 못함"

        // ---- 안경 AP에 Wi-Fi 연결 ----
        setStage("안경 Wi-Fi 연결 중… ($ssid)")
        val ap = ApSession(ctx, ::log)
        synchronized(lock) { apSession = ap }
        val net = ap.connect(ssid, "12345678", 22_000L) { cancelled(gen) }
        if (cancelled(gen)) return "취소됨"
        if (net == null) return "안경 AP 연결 실패 — ${ap.lastError.ifBlank { "연결 시간 초과" }}"
        synchronized(lock) { apNet = net }
        log("EyeVue: 안경 Wi-Fi 연결됨 (SSID=$ssid)")

        // ---- HTTP 라이브 트리거 ----
        setStage("실시간 스트림 시작 요청 중 (EyeVue HTTP)")
        val ipCandidates = listOf("192.168.169.1", "192.168.1.254")
        var usedIp = ""
        for (ip in ipCandidates) {
            if (cancelled(gen)) return "취소됨"
            val url = "http://$ip/?custom=1&cmd=3001&par=1"
            var code = -1
            var err = ""
            for (attempt in 0 until 3) {
                val res = httpGet(net, url, 2500)
                code = res.first
                err = res.second
                if (code > 0) break
                Thread.sleep(350L)
            }
            log("EyeVue: 라이브 HTTP 트리거 $url → " + if (code > 0) "HTTP $code" else "응답 없음($err)")
            if (code in 200..299) {
                usedIp = ip
                break
            }
            if (code > 0) {
                // 글자 응답이라도 안경이 살아 있다는 뜻 — 이 IP로 진행
                usedIp = ip
                break
            }
        }
        if (usedIp.isBlank()) return "라이브 HTTP 트리거 응답 없음"

        val urls = listOf("rtsp://$usedIp/xxx.mov", "rtsp://$usedIp/h264")
        // EyeVue 계열은 영상이 옆으로(90도) 돌아서 온다고 알려져 있어 화면·제미나이용으로 바로 세운다.
        return playUrls(ctx, gen, "EyeVue", urls, rotationDeg = -90, net = net)
    }

    /** URL 후보를 차례로 재생 시도. 성공하면(첫 프레임 도착) null, 실패하면 이유. */
    private fun playUrls(ctx: Context, gen: Int, source: String, urls: List<String>, rotationDeg: Int, net: Network): String? {
        for (url in urls) {
            if (cancelled(gen)) return "취소됨"
            setStage("실시간 영상 연결 중… ($source)")
            log("재생 시도: $url")
            // 0.6.3: 앱 프로세스 안 RTSP 릴레이 — 안경 RTSP 소켓을 net.socketFactory(P2P/핫스폿 네트워크)로 직접 연다.
            // MediaPlayer 는 127.0.0.1 로만 붙으므로 mediaserver 소켓이 P2P 네트워크 밖에 생겨도 상관없다.
            var relay: LocalRtspRelay? = null
            var playUrl = url
            val parsed = parseRtspUrl(url)
            if (parsed != null) {
                try {
                    val r = LocalRtspRelay(net, parsed.first, parsed.second, ::log)
                    val lp = r.start()
                    relay = r
                    playUrl = "rtsp://127.0.0.1:$lp${parsed.third}"
                    log("RTSP 릴레이 시작 — $url → $playUrl (앱 프로세스가 안경 네트워크 소켓으로 직접 받아 중계)")
                } catch (e: Exception) {
                    log("RTSP 릴레이 시작 실패(${e.javaClass.simpleName} ${e.message ?: ""}) — MediaPlayer 직접 재생으로 대체")
                    relay = null
                    playUrl = url
                }
            }
            val session = PlayerSession(ctx, playUrl, rotationDeg, isCancelled = { cancelled(gen) }, log = ::log, relay = relay)
            synchronized(lock) { attempt = session }
            if (relay == null) {
                // 릴레이를 못 열었을 때만 예전처럼 프로세스를 잠시 안경 네트워크에 묶는다.
                NetRouter.bindToGlasses(ctx, net)
            }
            val surface = session.startSurface() // EGL sink + MediaPlayer 준비
            if (surface == null) {
                log("$url → 화면 프레임 받을 Surface를 만들지 못함")
                if (relay == null) NetRouter.unbind(ctx)
                session.release()
                continue
            }
            // 0.6.6: RTSP 주소 후보가 여러 개(8554/ch0 → 554/testH264 → 추가 경로·추가 포트)라
            //  첫 주소는 12초, 이후는 6초로 줄여 잘못된 경로에서 시간을 덜 쓴다.
            val ok = session.awaitFirstFrame(if (url == urls.first()) 12_000L else 6_000L)
            if (relay == null) NetRouter.unbind(ctx)
            if (cancelled(gen)) {
                session.release()
                return "취소됨"
            }
            if (ok) {
                synchronized(lock) {
                    attempt = session
                    streamStartedAt = System.currentTimeMillis()
                    _status.value = _status.value.copy(
                        state = ShareState.STREAMING,
                        stage = "안경 화면 보는 중",
                        detail = "실시간 공유 중 · 제미나이가 이 화면을 보고 있어요",
                        source = source,
                        url = url,
                        error = "",
                        startedAt = _status.value.startedAt
                    )
                }
                log("$source 성공 — $url${if (relay != null) " (RTSP 릴레이 경유)" else ""} · 첫 프레임 도착 · 실시간 공유 중")
                return null
            }
            val why = session.error ?: "첫 프레임이 오지 않음(12초)"
            log("$url → 실패: $why")
            session.release()
            synchronized(lock) { attempt = null }
        }
        return "모든 RTSP 주소 실패"
    }

    /** rtsp://host:port/path → (host, port, path). 실패하면 null. */
    private fun parseRtspUrl(url: String): Triple<String, Int, String>? {
        if (!url.startsWith("rtsp://")) return null
        val rest = url.removePrefix("rtsp://")
        val slash = rest.indexOf('/')
        val hostPort = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash) else "/"
        val host = hostPort.substringBefore(':')
        val port = hostPort.substringAfter(':', "554").toIntOrNull() ?: 554
        if (host.isBlank()) return null
        return Triple(host, port, path)
    }

    // ------------------------------------------------------------------
    // Wi-Fi 연결 도우미
    // ------------------------------------------------------------------

    private fun httpGet(net: Network?, urlStr: String, timeoutMs: Int): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            val opened = if (net != null) net.openConnection(url) else url.openConnection()
            conn = opened as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = false
            conn.connect()
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText().take(200) }.orEmpty()
            code to text
        } catch (e: Exception) {
            -1 to (e.javaClass.simpleName + ":" + (e.message ?: ""))
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    /** 안경 AP(WifiNetworkSpecifier) 연결. 연결된 Network를 돌려주고, 콜백은 stop()까지 유지한다. */
    private class ApSession(private val ctx: Context, private val log: (String) -> Unit) {
        @Volatile var lastError: String = ""
        private val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        private var callback: ConnectivityManager.NetworkCallback? = null

        @SuppressLint("MissingPermission")
        fun connect(ssid: String, password: String, timeoutMs: Long, isCancelled: () -> Boolean): Network? {
            val mgr = cm
            if (mgr == null) {
                lastError = "ConnectivityManager 없음"
                return null
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                lastError = "Android 10 이상에서만 지원"
                return null
            }
            val hasPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
            } else {
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            }
            if (!hasPerm) {
                lastError = "근처 Wi-Fi 기기 권한 없음"
                return null
            }
            val latch = CountDownLatch(1)
            val result = java.util.concurrent.atomic.AtomicReference<Network?>(null)
            val builder = WifiNetworkSpecifier.Builder().setSsid(ssid)
            if (password.isNotEmpty()) builder.setWpa2Passphrase(password)
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(builder.build())
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    result.set(network)
                    latch.countDown()
                }

                override fun onUnavailable() {
                    lastError = "안경 AP 연결 실패/거절"
                    latch.countDown()
                }
            }
            callback = cb
            try {
                mgr.requestNetwork(request, cb, Handler(Looper.getMainLooper()), timeoutMs.toInt())
            } catch (e: Exception) {
                lastError = "요청 실패(${e.javaClass.simpleName})"
                return null
            }
            val deadline = System.currentTimeMillis() + timeoutMs + 1000L
            while (System.currentTimeMillis() < deadline && !isCancelled()) {
                if (latch.await(150, TimeUnit.MILLISECONDS)) break
            }
            return result.get()
        }

        fun stop() {
            val cb = callback
            callback = null
            if (cb != null) {
                try {
                    cm?.unregisterNetworkCallback(cb)
                } catch (_: Exception) {
                }
            }
            try {
                cm?.bindProcessToNetwork(null)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Wi-Fi Direct(P2P) 연결 — 0.6.3 피크라 검증 흐름으로 수정.
     *
     * 0.6.2 실기(18:30:48~18:31:46): discoverPeers 성공 · 피어 0개가 3번 반복되며 15초 뒤 실패.
     * 원인은 (1) BLE 라이브 시작을 먼저 보내고 검색을 나중에 켠 순서, (2) 5초마다 discoverPeers를 다시 불러
     * 검색 중 스캔이 리셋될 수 있었던 것, (3) 피어 0개일 때 안경 P2P 재설정(0x41 02 01 0F)을 안 보낸 것.
     * 0.6.3은 pikra 의 검증된 순서를 따른다:
     *  ① discoverPeers 먼저 (호출 쪽에서 begin) → ② BLE 라이브 시작 → ③ 피어 찾기 → ④ 못 찾으면 0x0F 재설정 후
     *  재검색 → ⑤ 0x73 08 / 0x41 IP 로 그룹 연결.
     * discoverPeers 는 검색이 진행 중(discovering)이면 절대 다시 부르지 않는다. 진행 상태는
     * WIFI_P2P_DISCOVERY_CHANGED_ACTION 브로드캐스트(DISCOVERY_STARTED/STOPPED)로 추적한다.
     * 안드로이드가 검색을 멈춘 경우(DISCOVERY_STOPPED)에만 다시 켠다.
     */
    private class P2pSession(private val ctx: Context, private val log: (String) -> Unit) {
        private val manager: WifiP2pManager? = try {
            ctx.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        } catch (_: Exception) {
            null
        }
        private var channel: WifiP2pManager.Channel? = null
        private var receiver: BroadcastReceiver? = null

        @Volatile private var peers: List<WifiP2pDevice> = emptyList()
        @Volatile private var groupFormed: Boolean = false
        @Volatile private var lastGroupInfo: WifiP2pInfo? = null
        @Volatile var lastError: String = ""
        @Volatile private var p2pEnabled: Boolean = true
        @Volatile var discoverError: String = ""
        @Volatile private var connectError: String = ""
        @Volatile var peerRequestFailures: Int = 0

        // 0.6.3: 검색 진행 상태 추적
        @Volatile private var discovering: Boolean = false
        @Volatile private var discoverStarts: Int = 0
        @Volatile private var discoverStops: Int = 0
        @Volatile private var discoverBusy: Int = 0
        @Volatile private var discoverFailures: Int = 0

        fun statsLine(): String =
            "검색 시작 ${discoverStarts}회 · 정지 ${discoverStops}회 · BUSY ${discoverBusy}회 · 실패 ${discoverFailures}회"

        /** 0.6.6: 라이브 시작 관찰 중 피어를 주기적으로 새로 읽는다. */
        fun refreshPeers() = requestPeers()

        private fun p2pReason(reason: Int): String = when (reason) {
            WifiP2pManager.ERROR -> "ERROR"
            WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED"
            WifiP2pManager.BUSY -> "BUSY"
            WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS"
            else -> "$reason"
        }

        fun wifiStateLine(): String = try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val wifi = wm?.isWifiEnabled == true
            val lm = ctx.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val loc = try {
                lm?.isLocationEnabled == true
            } catch (_: Exception) {
                false
            }
            "폰 Wi-Fi ${if (wifi) "켜짐" else "꺼짐"} · 위치 서비스 ${if (loc) "켜짐" else "꺼짐"} · P2P ${if (p2pEnabled) "켜짐" else "꺼짐"} · 피어 ${peers.size}개"
        } catch (_: Exception) {
            "상태 읽기 실패"
        }

        private fun initChannel(): Boolean {
            val m = manager ?: run {
                lastError = "이 기기는 Wi-Fi Direct 미지원"
                return false
            }
            channel = try {
                m.initialize(ctx.applicationContext, Looper.getMainLooper()) {
                    log("[안경 영상] P2P 채널 연결 끊김 — 다시 연결 필요")
                }
            } catch (_: Exception) {
                null
            }
            if (channel == null) {
                lastError = "P2P 채널 초기화 실패"
                return false
            }
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION)
            }
            val r = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    when (intent?.action) {
                        WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                            val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                            p2pEnabled = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                            log("[안경 영상] P2P 상태 변경: ${if (p2pEnabled) "켜짐" else "꺼짐($state)"}")
                        }
                        WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestPeers()
                        WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> requestConnectionInfo()
                        WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION -> {
                            val st = intent.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1)
                            when (st) {
                                WifiP2pManager.WIFI_P2P_DISCOVERY_STARTED -> {
                                    discovering = true
                                    log("[안경 영상] P2P 검색 상태: 진행 중 시작 (브로드캐스트)")
                                }
                                WifiP2pManager.WIFI_P2P_DISCOVERY_STOPPED -> {
                                    discovering = false
                                    discoverStops++
                                    log("[안경 영상] P2P 검색 상태: 정지 (브로드캐스트 · 정지 ${discoverStops}회)")
                                }
                            }
                        }
                    }
                }
            }
            receiver = r
            return try {
                ContextCompat.registerReceiver(ctx.applicationContext, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                true
            } catch (_: Exception) {
                receiver = null
                lastError = "P2P 수신기 등록 실패"
                false
            }
        }

        private fun requestPeers() {
            val m = manager ?: return
            val ch = channel ?: return
            try {
                m.requestPeers(ch) { list -> peers = list?.deviceList?.toList().orEmpty() }
            } catch (e: SecurityException) {
                peerRequestFailures++
            } catch (_: Exception) {
            }
        }

        private fun requestConnectionInfo() {
            val m = manager ?: return
            val ch = channel ?: return
            try {
                m.requestConnectionInfo(ch) { info ->
                    if (info != null) {
                        lastGroupInfo = info
                        groupFormed = info.groupFormed
                    }
                }
            } catch (_: Exception) {
            }
        }

        /** 채널·수신기 준비 + 첫 피어 검색을 켠다. 영상 연결 시작 때 BLE 라이브 명령보다 먼저 부른다. */
        fun begin(): Boolean {
            if (!initChannel()) return false
            val m = manager ?: run {
                lastError = "이 기기는 Wi-Fi Direct 미지원"
                return false
            }
            val ch = channel ?: return false
            // 이전에 남아 있던 검색이 있으면 멈추고 새로 켠다.
            try {
                m.stopPeerDiscovery(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        discovering = false
                    }

                    override fun onFailure(reason: Int) {
                    }
                })
            } catch (_: Exception) {
            }
            discovering = false
            requestDiscover("처음")
            return true
        }

        /**
         * discoverPeers 요청. 검색이 이미 진행 중이면 다시 부르지 않는다(삼성 폰은 재호출 시 스캔이 리셋될 수 있다).
         * BUSY 응답도 '이미 검색 중'으로 보고 discovering=true 로 둔다.
         */
        fun requestDiscover(reason: String): Boolean {
            val m = manager ?: return false
            val ch = channel ?: return false
            if (discovering) {
                return false
            }
            try {
                m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        discovering = true
                        discoverStarts++
                        discoverError = ""
                        log("[안경 영상] P2P 피어 검색 시작 ($reason · 시작 ${discoverStarts}회)")
                    }

                    override fun onFailure(reason: Int) {
                        if (reason == WifiP2pManager.BUSY) {
                            discoverBusy++
                            discovering = true
                            log("[안경 영상] P2P discoverPeers BUSY — 이미 검색 중으로 보고 재호출하지 않음 (BUSY ${discoverBusy}회)")
                        } else {
                            discoverFailures++
                            discoverError = "reason=${p2pReason(reason)}"
                            log("[안경 영상] P2P 피어 검색 시작 실패: reason=${p2pReason(reason)} (실패 ${discoverFailures}회)")
                        }
                    }
                })
            } catch (e: SecurityException) {
                discoverFailures++
                discoverError = "SecurityException: ${e.message ?: ""}"
                log("[안경 영상] P2P discoverPeers 권한 예외(SecurityException): ${e.message ?: ""}")
            } catch (e: Exception) {
                discoverFailures++
                discoverError = "${e.javaClass.simpleName}: ${e.message ?: ""}"
                log("[안경 영상] P2P discoverPeers 오류: ${e.javaClass.simpleName} ${e.message ?: ""}")
            }
            return true
        }

        /** 0x0F 재설정 뒤 검색을 새로 켠다: 진행 중이던 스캔을 멈추고 다시 discoverPeers. */
        fun restartDiscovery() {
            val m = manager
            val ch = channel
            if (m != null && ch != null) {
                try {
                    m.stopPeerDiscovery(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            discovering = false
                            log("[안경 영상] P2P 검색 정지 완료 — 다시 켤 준비")
                        }

                        override fun onFailure(reason: Int) {
                            discovering = false
                        }
                    })
                } catch (_: Exception) {
                }
            }
            discovering = false
            requestDiscover("재설정 뒤")
        }

        /** 피어를 기다린다. 검색이 진행 중이면 재호출하지 않고, 안드로이드가 멈춘 경우에만 다시 켠다. */
        fun waitForPeer(
            bleName: String,
            bleMac: String,
            timeoutMs: Long,
            isCancelled: () -> Boolean,
            ssid: String = "",
            onTick: (() -> Unit)? = null
        ): WifiP2pDevice? {
            val deadline = System.currentTimeMillis() + timeoutMs
            var lastLog = 0L
            var lastRenewTry = 0L
            while (System.currentTimeMillis() < deadline && !isCancelled()) {
                val now = System.currentTimeMillis()
                if (!discovering && now - lastRenewTry > 1_500L) {
                    lastRenewTry = now
                    requestDiscover("검색이 멈춰 있어 다시 켬")
                }
                requestPeers()
                try {
                    onTick?.invoke()
                } catch (_: Exception) {
                }
                Thread.sleep(250L)
                val list = peers
                if (list.isNotEmpty()) {
                    if (now - lastLog > 3_000L) {
                        lastLog = now
                        log(
                            "[안경 영상] P2P 피어 ${list.size}개 (검색 ${if (discovering) "진행 중" else "정지"}): " +
                                list.joinToString(", ") {
                                    "${it.deviceName.ifBlank { "(이름없음)" }}/${it.deviceAddress}(status=${it.status})"
                                }
                        )
                    }
                    val pick = pickPeer(list, bleName, bleMac, ssid)
                    if (pick != null) return pick
                } else if (now - lastLog > 3_000L) {
                    lastLog = now
                    log(
                        "[안경 영상] P2P 피어 0개 — 검색 ${if (discovering) "진행 중" else "정지"} (${(deadline - now) / 1000}초 남음 · ${statsLine()}" +
                            (if (discoverError.isNotBlank()) " · discover 오류 $discoverError" else "") + ")"
                    )
                }
            }
            return null
        }

        @SuppressLint("MissingPermission")
        fun connect(peer: WifiP2pDevice, timeoutMs: Long, isCancelled: () -> Boolean): Network? {
            val m = manager ?: return null
            val ch = channel ?: return null

            // ---- 그룹 연결 ----
            val sent = try {
                @Suppress("DEPRECATION")
                val config = WifiP2pConfig().apply {
                    deviceAddress = peer.deviceAddress
                    wps.setup = WpsInfo.PBC
                }
                m.connect(ch, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        log("[안경 영상] P2P 연결 요청 전송 성공 (${peer.deviceAddress})")
                    }

                    override fun onFailure(reason: Int) {
                        connectError = "reason=${p2pReason(reason)}"
                        log("[안경 영상] P2P 연결 요청 실패: reason=${p2pReason(reason)}")
                    }
                })
                true
            } catch (e: SecurityException) {
                connectError = "SecurityException: ${e.message ?: ""}"
                log("[안경 영상] P2P connect 권한 예외: ${e.message ?: ""}")
                false
            } catch (e: Exception) {
                connectError = "${e.javaClass.simpleName}: ${e.message ?: ""}"
                log("[안경 영상] P2P connect 오류: ${e.javaClass.simpleName} ${e.message ?: ""}")
                false
            }
            if (!sent) {
                lastError = "P2P 연결 요청을 보내지 못함 (${connectError.ifBlank { "원인 미상" }})"
                return null
            }
            val groupDeadline = System.currentTimeMillis() + timeoutMs
            var lastGroupLog = 0L
            while (System.currentTimeMillis() < groupDeadline && !isCancelled()) {
                requestConnectionInfo()
                if (groupFormed) break
                val now = System.currentTimeMillis()
                if (now - lastGroupLog > 4_000L && connectError.isBlank()) {
                    lastGroupLog = now
                    log("[안경 영상] P2P 그룹 형성 대기 중… (${(groupDeadline - now) / 1000}초 남음)")
                }
                Thread.sleep(300L)
            }
            if (isCancelled()) return null
            if (!groupFormed) {
                lastError = "${timeoutMs / 1000}초 안에 P2P 그룹이 형성되지 않음" +
                    (if (connectError.isNotBlank()) " ($connectError)" else "") + " · ${wifiStateLine()} · ${statsLine()}"
                return null
            }
            val info = lastGroupInfo
            log("[안경 영상] P2P 그룹 형성됨 (isGroupOwner=${info?.isGroupOwner} owner=${info?.groupOwnerAddress?.hostAddress ?: "-"})")

            // ---- ConnectivityManager에서 P2P 네트워크 찾기 ----
            var net: Network? = null
            val netDeadline = System.currentTimeMillis() + 4_000L
            while (System.currentTimeMillis() < netDeadline && net == null && !isCancelled()) {
                net = findP2pNetwork()
                if (net == null) Thread.sleep(300L)
            }
            if (net == null && !isCancelled()) net = requestP2pNetworkObject(4_000L)
            if (net == null) {
                lastError = "P2P 그룹은 형성됐지만 P2P 네트워크를 찾지 못함"
                log("[안경 영상] P2P 네트워크 못 찾음 · ${wifiStateLine()}")
                return null
            }
            log("[안경 영상] P2P 네트워크 선택: $net · ${describeNetwork(net)}")
            return net
        }

        private fun describeNetwork(net: Network): String = try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val lp = cm?.getLinkProperties(net)
            val caps = cm?.getNetworkCapabilities(net)
            val capText = caps?.let { c ->
                listOfNotNull(
                    "WIFI".takeIf { c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) },
                    "INTERNET".takeIf { c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
                ).joinToString("+").ifBlank { "없음" }
            } ?: "없음"
            "if=${lp?.interfaceName ?: "-"} addrs=${lp?.linkAddresses?.mapNotNull { it.address?.hostAddress } ?: emptyList<String>()} caps=$capText"
        } catch (_: Exception) {
            "설명 실패"
        }

        private fun isP2pCandidate(cm: ConnectivityManager, n: Network): Boolean {
            val caps = cm.getNetworkCapabilities(n) ?: return false
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
            val lp = cm.getLinkProperties(n) ?: return false
            val iface = lp.interfaceName.orEmpty().lowercase()
            val addrs = lp.linkAddresses.mapNotNull { it.address?.hostAddress }
            return iface.contains("p2p") || iface.contains("wfd") ||
                addrs.any { it.startsWith("192.168.49.") }
        }

        private fun findP2pNetwork(): Network? {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            return try {
                cm.allNetworks.firstOrNull { isP2pCandidate(cm, it) }
            } catch (_: Exception) {
                null
            }
        }

        /** allNetworks에 P2P 네트워크가 안 보일 때: 인터넷 없는 Wi-Fi 네트워크를 잠깐 요청해 P2P 그룹을 잡는다(pikra 흐름). */
        private fun requestP2pNetworkObject(timeoutMs: Long): Network? {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val latch = CountDownLatch(1)
            val found = arrayOfNulls<Network>(1)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (found[0] == null && isP2pCandidate(cm, network)) {
                        found[0] = network
                        latch.countDown()
                    }
                }
            }
            return try {
                cm.requestNetwork(request, cb)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline && !latch.await(200, TimeUnit.MILLISECONDS)) {
                    // 대기
                }
                found[0]
            } catch (e: Exception) {
                log("[안경 영상] P2P 네트워크 요청 실패: ${e.javaClass.simpleName} ${e.message ?: ""}")
                null
            } finally {
                try {
                    cm.unregisterNetworkCallback(cb)
                } catch (_: Exception) {
                }
            }
        }

        private fun scorePeer(peer: WifiP2pDevice, bleName: String, bleMac: String, ssid: String = ""): Int {
            val name = peer.deviceName.orEmpty().uppercase()
            val addr = peer.deviceAddress.orEmpty().uppercase()
            val macNoColon = bleMac.replace(":", "").uppercase()
            var score = -1
            // 0.6.4: 전송 모드(0x04) 응답으로 받은 SSID(예: W630_80F4DA183224)가 곧 P2P 피어 이름이다.
            if (ssid.isNotBlank()) {
                val s = ssid.trim().uppercase()
                if (name.isNotBlank() && (name == s || name.contains(s))) score = maxOf(score, 106)
            }
            // 0.6.2: 이름이 비어도 P2P 주소가 BLE MAC과 같으면 안경이다.
            if (macNoColon.length >= 8 && addr.replace(":", "").equals(macNoColon, ignoreCase = true)) score = maxOf(score, 105)
            if (name.isBlank()) return score
            if (macNoColon.length >= 8 && name.contains(macNoColon)) score = maxOf(score, 100)
            if (macNoColon.length >= 4 && name.endsWith("_" + macNoColon.takeLast(4))) score = maxOf(score, 95)
            if (bleName.isNotBlank() && (name == bleName.uppercase() || name.endsWith("_" + bleName.uppercase().takeLast(4)))) {
                score = maxOf(score, 90)
            }
            if (name.contains("HEYCYAN") || name.contains("CYAN") || name.contains("EYEVUE") || name.startsWith("O_") || name.startsWith("Q_")) {
                score = maxOf(score, 80)
            }
            if (name.contains("W630") || name.contains("GLASS") || name.contains("M89") || name.contains("M88") || name.startsWith("AIM")) {
                score = maxOf(score, 78)
            }
            if (Regex("[A-F0-9]{12}").containsMatchIn(name)) score = maxOf(score, 30)
            return score
        }

        private fun pickPeer(list: List<WifiP2pDevice>, bleName: String, bleMac: String, ssid: String = ""): WifiP2pDevice? {
            val scored = list.map { it to scorePeer(it, bleName, bleMac, ssid) }.filter { it.second > 0 }
            if (scored.isEmpty()) return null
            val best = scored.maxOf { it.second }
            val top = scored.filter { it.second >= best }.map { it.first }
            // 약한 이름(16진수만)이 여럿이면 엉뚱한 기기에 붙지 않게 기다린다.
            if (best < 70 && (top.size > 1 || list.size > 1)) return null
            return top.firstOrNull { it.status == WifiP2pDevice.AVAILABLE } ?: top.firstOrNull()
        }

        fun stop() {
            val m = manager
            val ch = channel
            if (m != null && ch != null) {
                try {
                    m.cancelConnect(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {}
                        override fun onFailure(reason: Int) {}
                    })
                } catch (_: Exception) {
                }
                try {
                    m.stopPeerDiscovery(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {}
                        override fun onFailure(reason: Int) {}
                    })
                } catch (_: Exception) {
                }
                removeGroupWithRetry(m, ch, 0)
            }
            val r = receiver
            receiver = null
            if (r != null) {
                try {
                    ctx.applicationContext.unregisterReceiver(r)
                } catch (_: Exception) {
                }
            }
            channel = null
            groupFormed = false
            lastGroupInfo = null
            peers = emptyList()
            discovering = false
        }

        private fun removeGroupWithRetry(m: WifiP2pManager, ch: WifiP2pManager.Channel, attempt: Int) {
            try {
                m.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {}
                    override fun onFailure(reason: Int) {
                        if (reason == WifiP2pManager.BUSY && attempt < 3) {
                            Handler(Looper.getMainLooper()).postDelayed({
                                removeGroupWithRetry(m, ch, attempt + 1)
                            }, 300L * (attempt + 1))
                        }
                    }
                })
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------------
    // MediaPlayer + 프레임 받기
    // ------------------------------------------------------------------

    private class PlayerSession(
        private val ctx: Context,
        private val url: String,
        private val rotationDeg: Int,
        private val isCancelled: () -> Boolean,
        private val log: (String) -> Unit,
        private val relay: LocalRtspRelay? = null
    ) {
        private val mainHandler = Handler(Looper.getMainLooper())
        private var mp: MediaPlayer? = null
        private var sink: GlassesVideoSink? = null
        private val firstFrameLatch = CountDownLatch(1)
        private val preparedLatch = CountDownLatch(1)

        @Volatile var error: String? = null
        @Volatile var frames: Long = 0L
            private set
        @Volatile var videoW: Int = 0
        @Volatile var videoH: Int = 0
        @Volatile private var released = false
        private var lastPublishAt = 0L

        /** EGL sink과 MediaPlayer를 준비하고 Play까지 건다. 실패하면 null. */
        fun startSurface(): Surface? {
            val s = GlassesVideoSink(
                width = 640,
                height = 480,
                minReadIntervalMs = 70L,
                onFrame = { bmp -> onSinkFrame(bmp) }
            )
            sink = s
            val surface = s.start()
            if (surface == null) {
                error = "프레임 받기(EGL) 준비 실패"
                return null
            }
            mainHandler.post {
                if (released) return@post
                try {
                    val player = MediaPlayer()
                    mp = player
                    player.setAudioStreamType(AudioManager.STREAM_MUSIC)
                    player.setVolume(0f, 0f)
                    player.setDataSource(url)
                    player.setSurface(surface)
                    player.setOnPreparedListener { p ->
                        preparedLatch.countDown()
                        try {
                            p.start()
                        } catch (_: Exception) {
                        }
                    }
                    player.setOnVideoSizeChangedListener { _, w, h ->
                        videoW = w
                        videoH = h
                        s.setVideoSize(w, h)
                    }
                    player.setOnErrorListener { _, what, extra ->
                        error = "MediaPlayer 오류(what=$what extra=$extra)"
                        preparedLatch.countDown()
                        firstFrameLatch.countDown()
                        log("[안경 영상] $url → $error")
                        true
                    }
                    player.prepareAsync()
                } catch (e: Exception) {
                    error = "MediaPlayer 시작 실패: ${e.javaClass.simpleName} ${e.message ?: ""}"
                    preparedLatch.countDown()
                    firstFrameLatch.countDown()
                }
            }
            return surface
        }

        fun awaitFirstFrame(timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (isCancelled()) return false
                if (error != null) return false
                if (firstFrameLatch.await(150, TimeUnit.MILLISECONDS)) {
                    return error == null && frames > 0
                }
                if (preparedLatch.count == 0L && error == null) {
                    // 준비(prepare)는 됐는데 아직 프레임이 없다 — 계속 기다린다.
                }
            }
            if (frames > 0) return true
            if (error == null) error = "첫 프레임이 오지 않음(${timeoutMs / 1000}초)"
            return false
        }

        private fun onSinkFrame(raw: Bitmap) {
            if (isCancelled()) {
                raw.recycle()
                return
            }
            val idx = ++frames
            if (idx == 1L) {
                log("[안경 영상] 첫 프레임 도착 (${raw.width}x${raw.height})")
                firstFrameLatch.countDown()
            }
            // 회전·상하 반전 보정 → 화면·제미나이용
            val upright = transform(raw, rotationDeg)
            if (upright !== raw) raw.recycle()
            // 1) 화면 표시용 최신 프레임
            _frame.value = upright
            // 2) 제미나이에게 넘길 프레임 — 공유 중에는 0.35초마다 가장 최신 화면을 올린다.
            val now = System.currentTimeMillis()
            if (now - lastPublishAt >= PUBLISH_INTERVAL_MS) {
                lastPublishAt = now
                try {
                    val jpeg = VisionFrameStore.encodeForVision(upright)
                    VisionFrameStore.update(jpeg, SOURCE_NAME, null)
                } catch (_: Exception) {
                }
            }
            // 상태의 프레임 수·첫 프레임 시각 갱신
            if (idx == 1L || idx % 10L == 0L) {
                synchronized(lock) {
                    val cur = _status.value
                    if (cur.state == ShareState.STREAMING) {
                        _status.value = cur.copy(
                            frames = idx,
                            firstFrameAt = if (cur.firstFrameAt > 0L) cur.firstFrameAt else now
                        )
                    }
                }
            }
        }

        private fun transform(src: Bitmap, rotationDeg: Int): Bitmap {
            val w = src.width
            val h = src.height
            val m = Matrix()
            // GL로 읽은 픽셀은 아래에서 위로 읽혀 상하가 뒤집힌다 → 바로 세우고, 필요하면 회전한다.
            m.postScale(1f, -1f)
            if (rotationDeg != 0) m.postRotate(rotationDeg.toFloat())
            return try {
                Bitmap.createBitmap(src, 0, 0, w, h, m, true)
            } catch (_: Exception) {
                src
            }
        }

        fun release() {
            released = true
            try {
                relay?.stop()
            } catch (_: Exception) {
            }
            val s = sink
            sink = null
            mainHandler.post {
                try {
                    mp?.setOnPreparedListener(null)
                    mp?.setOnErrorListener(null)
                    mp?.setOnInfoListener(null)
                    mp?.setOnVideoSizeChangedListener(null)
                    mp?.reset()
                } catch (_: Exception) {
                }
                try {
                    mp?.release()
                } catch (_: Exception) {
                }
                mp = null
                try {
                    s?.stop()
                } catch (_: Exception) {
                }
            }
            firstFrameLatch.countDown()
            preparedLatch.countDown()
        }
    }

    /** 공유 보기 중 제미나이 프레임 갱신 간격. */
    private const val PUBLISH_INTERVAL_MS = 350L

    /** 0.6.5: 이미 화면에 실패를 보고했음을 알리는 반환값(다른 계열로 이어 시도하지 않는다). */
    private const val RESULT_REPORTED = "__reported__"
    /** 0.6.6: 0x14 라이브 시작 응답 대기 — heycyan-ref HeyCyanLiveMode.START_REPLY_MS 와 같은 8초. */
    private const val LIVE_START_REPLY_MS = 8_000L
    /** 0.6.6: 0x15 정지 응답 대기 — heycyan-ref HeyCyanLiveMode.STOP_REPLY_MS 와 같은 2초. */
    private const val LIVE_STOP_REPLY_MS = 2_000L
    /** 0.6.6: 0x14 응답 종류. */
    private const val START_TIMEOUT = 0
    private const val START_ACCEPTED = 1
    private const val START_REFUSED = 2
    private const val START_BUSY = 3
    private const val START_LOW_BATTERY = 4
    private const val START_TEMP = 5
    private const val START_SEND_FAIL = 6
    /** 0.6.6: RTSP 스트림 경로 후보 — heycyan-ref LivePreviewManager.STREAM_PATHS 와 같다. */
    private val RTSP_STREAM_PATHS = listOf("ch0", "testH264VideoStreamer", "live", "stream", "video", "h264", "")
    /** 0.6.5: RTSP/스트림 후보 포트 · HTTP 후보 포트 · 추가 스캔 포트. */
    private val RTSP_PORTS = listOf(8554, 554, 8555, 5543, 5544)
    private val HTTP_PORTS = listOf(80, 8080, 8081, 8088, 5000, 7070, 1935)
    private val EXTRA_SCAN_PORTS = intArrayOf(80, 8080, 8081, 8088, 8555, 1935, 5000, 5543, 5544, 7070)
    /** 0.6.5: BLE 0xFD 사진 모드 — 촬영 간격·최대 유지 시간·안전 상한. */
    private const val BLE_PHOTO_INTERVAL_MS = 6_000L
    private const val BLE_PHOTO_MAX_MS = 8 * 60_000L
    /** 0.6.7: 시작 전 AI 마이크(0x07) 해제 0x41 0B 뒤 펌웨어가 상태를 완전히 풀 유휴 시간. */
    private const val AI_MIC_RELEASE_IDLE_MS = 800L
    /** 0.6.7: currentWork=0x07 재해제(0x41 0B) 뒤 같은 명령을 1회만 재시도하기 전 대기. */
    private const val AI_MIC_BUSY_RETRY_IDLE_MS = 1_200L
}
