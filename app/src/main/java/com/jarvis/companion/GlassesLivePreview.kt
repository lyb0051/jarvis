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

    // 0.6.4: HeyCyan 전송 모드(0x41 02 01 04) 관련 — 정리 때 0x41 02 01 09 로 빠져나가고, 받은 SSID·비번을 핫스폿 단계에 넘긴다.
    @Volatile private var heycyanTransferMode = false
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
            heycyanTransferMode = false
            heycyanSsid = ""
            heycyanPass = ""
            lastPublishAt = 0L
            streamStartedAt = 0L
            _frame.value = null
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
        if (was == ShareState.OFF) return
        synchronized(lock) {
            generation++
            stopRequested = true
        }
        log("종료 요청 ($reason)")
        cleanup(ctx, sendProtocolStop = true)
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
        GlassesLink.setLiveHeartbeat(false)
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

    private fun cleanup(ctx: Context, sendProtocolStop: Boolean) {
        GlassesLink.videoBleHold = false
        GlassesLink.setLiveHeartbeat(false)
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
                    log("정지 명령 전송 (HeyCyan 0x41 02 01 15 01)")
                    GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x15, 0x01), "라이브 정지(HeyCyan)")
                    if (heycyanTransferMode) {
                        heycyanTransferMode = false
                        log("전송 모드 종료 전송 (HeyCyan 0x41 02 01 09)")
                        GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x09), "전송 모드 종료(HeyCyan 0x41 09)")
                    }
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
                    log("${modeLabel(mode)} 건너뜀 — 이 안경의 BLE 명령 채널이 없음")
                    continue
                }
                val result = if (mode == "heycyan") tryHeyCyan(ctx, gen) else tryEyeVue(ctx, gen)
                if (result == null) {
                    if (cancelled(gen)) return
                    log("${modeLabel(mode)} 방식 성공 — 스트림 유지")
                    return
                }
                lastError = result
                log("${modeLabel(mode)} 방식 실패: $result")
                cleanup(ctx, sendProtocolStop = true)
                activeProtocol = ""
            }
            if (!cancelled(gen)) {
                fail(gen, "안경 실시간 영상을 열지 못했어요. ($lastError)")
            }
        } catch (e: Exception) {
            if (!cancelled(gen)) {
                cleanup(ctx, sendProtocolStop = true)
                fail(gen, "오류: ${e.javaClass.simpleName} ${e.message ?: ""}")
            }
        }
    }

    private fun modeLabel(mode: String) = if (mode == "heycyan") "HeyCyan" else "EyeVue"

    /** 성공하면 null, 실패하면 이유 문구. */
    private fun tryHeyCyan(ctx: Context, gen: Int): String? {
        activeProtocol = "heycyan"
        // 0.6.3: 영상 연결이 끝날 때까지(성공·실패 모두) 다른 BLE 명령(안경 마이크 등)을 보류시킨다.
        GlassesLink.videoBleHold = true
        // 0.6.4: 라이브 중에는 5초마다 0x45 [04 01] 하트비트를 보낸다(스트림 유지 중 계속, stop/fail 정리 때 정지).
        GlassesLink.setLiveHeartbeat(true)
        try {
            // ---- 1단계: Wi-Fi Direct(P2P) — 0x41 [02 01 04] 전송 모드(피크라 2026-12-26 실기 성공) 우선 ----
            val p2pOut = tryHeyCyanP2pNetwork(ctx, gen)
            if (cancelled(gen)) return "취소됨"
            if (p2pOut.net != null && p2pOut.openPorts.isNotEmpty()) {
                GlassesLink.videoBleHold = false
                val urls = p2pUrls(p2pOut.ip, p2pOut.openPorts)
                val err = playUrls(ctx, gen, "HeyCyan", urls, rotationDeg = 0, net = p2pOut.net)
                if (err == null) return null
                log("HeyCyan: P2P 연결됐지만 재생 실패 — $err · 핫스폿 방식으로 한 번 더 시도")
            } else if (p2pOut.net != null) {
                // 0.6.4 우회: P2P는 붙었는데 RTSP 포트(8554/554)가 닫혀 있으면 전송 모드의 HTTP 파일 서버로
                // 몇 초마다 안경 사진을 받아 화면·제미나이에 보여 주는 스냅샷 모드로 이어 간다.
                GlassesLink.videoBleHold = false
                log("HeyCyan: P2P 연결됨(${p2pOut.ip})이지만 RTSP 포트 무응답 — 사진 스냅샷 폴백으로 이어 시도")
                val photoErr = tryHeyCyanPhotoFallback(ctx, gen, p2pOut.net, p2pOut.ip)
                if (photoErr == null) return null
                log("HeyCyan: 사진 스냅샷 폴백 실패 — $photoErr · 핫스폿 방식으로 한 번 더 시도")
            } else {
                log("HeyCyan: P2P 방식 실패 — ${p2pOut.error}")
            }
            if (cancelled(gen)) return "취소됨"

            // P2P 자원 정리(정지 명령은 아직 보내지 않는다 — 핫스폿으로 이어서 시도)
            cleanup(ctx, sendProtocolStop = false)
            activeProtocol = "heycyan"
            GlassesLink.videoBleHold = true
            GlassesLink.setLiveHeartbeat(true)

            // ---- 2단계: 핫스폿(안경 AP) — 0x41 [02 01 04 02] (전송 모드·핫스폿) ----
            val hs = tryHeyCyanHotspotNetwork(ctx, gen)
            if (cancelled(gen)) return "취소됨"
            if (hs.net == null) {
                return "Wi-Fi Direct 실패 — ${p2pOut.error} · 핫스폿 실패 — ${hs.error}"
            }
            GlassesLink.videoBleHold = false
            // 후보 IP마다 8554/554를 TCP로 확인해 응답하는 IP만 고른다. 포트별 결과를 로그로 남긴다.
            val reachable = ArrayList<String>()
            for (ip in hs.ips) {
                if (cancelled(gen)) return "취소됨"
                val open = probeRtspPorts(hs.net, ip, "핫스폿")
                if (open.isNotEmpty()) reachable.add(ip)
            }
            if (reachable.isEmpty()) {
                return "Wi-Fi Direct 실패 — ${p2pOut.error} · 핫스폿 연결됨(${hs.ips.joinToString(",")})이지만 RTSP 포트 무응답"
            }
            val errs = ArrayList<String>()
            for (ip in reachable) {
                if (cancelled(gen)) return "취소됨"
                val urls = listOf("rtsp://$ip:8554/ch0", "rtsp://$ip:554/testH264VideoStreamer")
                val err = playUrls(ctx, gen, "HeyCyan(핫스폿)", urls, rotationDeg = 0, net = hs.net)
                if (err == null) return null
                errs.add("$ip:$err")
            }
            return "Wi-Fi Direct 실패 — ${p2pOut.error} · 핫스폿 연결됨(${hs.ips.joinToString(",")})이지만 RTSP 재생 실패 (${errs.joinToString(" · ")})"
        } finally {
            GlassesLink.videoBleHold = false
        }
    }

    /** TCP로 열려 있는 포트에 맞는 RTSP 주소를 먼저 시도한다. */
    private fun p2pUrls(ip: String, openPorts: List<Int>): List<String> {
        val out = ArrayList<String>()
        if (openPorts.contains(8554)) out.add("rtsp://$ip:8554/ch0")
        if (openPorts.contains(554)) out.add("rtsp://$ip:554/testH264VideoStreamer")
        if (out.isEmpty()) {
            out.add("rtsp://$ip:8554/ch0")
            out.add("rtsp://$ip:554/testH264VideoStreamer")
        }
        return out
    }

    private class NetPhase(
        val net: Network?,
        val ip: String,
        val ips: List<String>,
        val error: String,
        val openPorts: List<Int> = emptyList()
    ) {
        constructor(net: Network?, ip: String, error: String) : this(net, ip, if (ip.isBlank()) emptyList() else listOf(ip), error)
    }

    private fun clockText(ms: Long): String {
        val fmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.KOREA)
        return fmt.format(java.util.Date(ms))
    }

    /**
     * 0.6.4 HeyCyan P2P 1단계 — 전송 모드 0x41 [02 01 04] 우선(피크라 2026-12-26 실기 성공 경로).
     *
     * 0.6.3 실기(19:13~19:15): 이 안경(W630)은 라이브 0x14 01/02 에 status=0xFF 로 답했고 P2P 피어·SSID가 나오지 않았다.
     * 피크라가 같은 안경에서 성공한 순서:
     *  ① discoverPeers 먼저 → ② BLE 0x41 [02 01 04] → 응답 02 01 04 01 <ssidLen LE16> <passLen LE16> <SSID> <비번>
     *  (status 0x01 = 수락) → ③ 안경 IP(0x73 08 / 0x41 dataType 3 폴) → ④ 피어(W630_<MAC>) → 그룹 연결 → TCP 8554/554.
     * 0x04 가 무응답·거절이면 예전 라이브 0x14 01 을 보조로 한 번 보내 다른 HeyCyan 모델도 계속 지원한다.
     */
    private fun tryHeyCyanP2pNetwork(ctx: Context, gen: Int): NetPhase {
        setStage("안경 Wi-Fi Direct(P2P) 피어 찾는 중…")
        val p = P2pSession(ctx, ::log)
        synchronized(lock) { p2p = p }
        if (!p.begin()) {
            return NetPhase(null, "", "P2P 시작 실패 — ${p.lastError.ifBlank { "피어 검색을 켜지 못함" }}")
        }
        GlassesLink.clearWifiInfo()
        heycyanSsid = ""
        heycyanPass = ""
        val t0 = System.currentTimeMillis()
        log("HeyCyan 0.6.4 방식 시도 — ① P2P 피어 검색 먼저 켬 · ② BLE 0x41 [02 01 04] 전송 모드 @${clockText(t0)}")
        if (!GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x04), "전송 모드 시작(HeyCyan 0x41 04)", videoCommand = true)) {
            return NetPhase(null, "", "BLE 명령 전송 실패")
        }
        heycyanTransferMode = true

        // ---- 0x04 응답(SSID·비번 / status) 기다리기 ----
        setStage("안경 Wi-Fi 정보 기다리는 중 (HeyCyan 0x41 04)")
        var ssid = ""
        var pass = ""
        var replyMode = -1
        var replyStatus = -1
        var resent4 = false
        val replyDeadline = t0 + 6_500L
        while (System.currentTimeMillis() < replyDeadline && !cancelled(gen)) {
            if (GlassesLink.lastControlReplyAt >= t0 && GlassesLink.lastControlMode == 0x04) {
                replyMode = GlassesLink.lastControlMode
                replyStatus = GlassesLink.lastControlStatus
            }
            if (GlassesLink.lastWifiSsidAt >= t0 && GlassesLink.wifiSsid.isNotBlank()) {
                ssid = GlassesLink.wifiSsid
                pass = GlassesLink.wifiPass
                break
            }
            if (!resent4 && replyMode < 0 && System.currentTimeMillis() - t0 >= 4_000L) {
                resent4 = true
                log("HeyCyan: 0x41 [02 01 04] 응답이 4초 동안 없음 → 4바이트 형식 0x41 [02 01 04 01] 한 번 더 @${clockText(System.currentTimeMillis())}")
                GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x04, 0x01), "전송 모드(Wi-Fi Direct 형식 0x41 04 01)", videoCommand = true)
            }
            Thread.sleep(100L)
        }
        if (cancelled(gen)) return NetPhase(null, "", "취소됨")
        val replyMs = System.currentTimeMillis() - t0
        if (ssid.isNotBlank()) {
            heycyanSsid = ssid
            heycyanPass = pass
            log("HeyCyan: 0x04 응답 수신 — mode=0x${"%02X".format(replyMode)} status=0x${"%02X".format(replyStatus)}(수락 기준=0x01) · SSID=$ssid · 비번 ${if (pass.isBlank()) "없음" else "받음"} (${replyMs}ms)")
        } else {
            val modeText = if (replyMode < 0) "응답 없음" else "mode=0x${"%02X".format(replyMode)} status=0x${"%02X".format(replyStatus)}"
            log("HeyCyan: 0x04 전송 모드에서 SSID를 받지 못함 — $modeText (${replyMs}ms)")
        }

        // ---- 0x04가 무응답·거절이면 라이브 0x14 01을 보조로 (다른 HeyCyan 모델 호환) ----
        if (ssid.isBlank() && replyStatus != 0x01) {
            val fbAt = System.currentTimeMillis()
            log("HeyCyan: 0x04 불발 → 보조로 0x41 [02 01 14 01] 라이브 시작 전송 @${clockText(fbAt)}")
            GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x14, 0x01), "라이브 시작 보조(HeyCyan 0x41 14 01)", videoCommand = true)
            val fbDeadline = fbAt + 4_500L
            while (System.currentTimeMillis() < fbDeadline && !cancelled(gen)) {
                if (GlassesLink.lastWifiSsidAt >= t0 && GlassesLink.wifiSsid.isNotBlank()) {
                    ssid = GlassesLink.wifiSsid
                    pass = GlassesLink.wifiPass
                    log("HeyCyan: 0x14 보조 경로로 Wi-Fi 정보 수신 — SSID=$ssid")
                    break
                }
                if (GlassesLink.lastControlReplyAt >= fbAt && GlassesLink.lastControlMode == 0x14) {
                    log("HeyCyan: 0x14 보조 응답 mode=0x14 status=0x${"%02X".format(GlassesLink.lastControlStatus)}")
                    break
                }
                Thread.sleep(100L)
            }
        }

        // ---- 안경 IP 폴(0x41 02 03) — 0x73 08 알림도 GlassesLink가 받는다 ----
        var nextIpPoll = 0L
        val ipTick = {
            val now = System.currentTimeMillis()
            val gotIp = GlassesLink.lastWifiIpAt >= t0 && GlassesLink.wifiIp.isNotBlank()
            // IP를 이미 받았으면 더 폴하지 않는다(0x41 응답 2줄이 매번 쌓여 로그를 덮지 않게).
            if (!gotIp && now >= nextIpPoll) {
                nextIpPoll = now + 1_500L
                GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x03), "IP 요청(HeyCyan 0x41 02 03)", videoCommand = true, logTx = false)
            }
        }
        ipTick()

        // ---- 피어 찾기(피어가 0개이면 0x0F 재설정 뒤 재검색) ----
        var peer = p.waitForPeer(GlassesLink.deviceName, GlassesLink.deviceMac, 14_000L, { cancelled(gen) }, ssid, ipTick)
        if (peer == null && !cancelled(gen)) {
            val resetAt = System.currentTimeMillis()
            log("[안경 영상] P2P 피어를 못 찾음 — 안경 P2P 재설정 0x41 02 01 0F 전송 @${clockText(resetAt)} (${p.statsLine()})")
            GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x0F), "P2P 재설정(HeyCyan 0x41 0F)", videoCommand = true)
            Thread.sleep(1_200L)
            p.restartDiscovery()
            peer = p.waitForPeer(GlassesLink.deviceName, GlassesLink.deviceMac, 12_000L, { cancelled(gen) }, ssid, ipTick)
        }
        if (cancelled(gen)) return NetPhase(null, "", "취소됨")
        if (peer == null) {
            return NetPhase(
                null, "",
                "안경 피어를 찾지 못함 (${p.wifiStateLine()} · ${p.statsLine()} · 마지막 discover 오류 ${p.discoverError.ifBlank { "없음" }} · requestPeers 실패 ${p.peerRequestFailures}회)"
            )
        }
        log(
            "[안경 영상] P2P 피어 선택: ${peer.deviceName.ifBlank { "(이름없음)" }} / ${peer.deviceAddress} (status=${peer.status}) · ${p.statsLine()}"
        )

        val net = p.connect(peer, 20_000L) { cancelled(gen) }
        if (cancelled(gen)) return NetPhase(null, "", "취소됨")
        if (net == null) return NetPhase(null, "", "Wi-Fi Direct 그룹 실패 — ${p.lastError.ifBlank { "그룹이 형성되지 않음" }}")
        synchronized(lock) { p2pNet = net }

        // ---- 안경 IP: 지금까지 받은 0x73 08 / 0x41 dataType 3. 없으면 그룹 연결 뒤 4초 더 폴 ----
        var ip = if (GlassesLink.lastWifiIpAt >= t0 && GlassesLink.wifiIp.isNotBlank()) GlassesLink.wifiIp else ""
        if (ip.isBlank()) {
            val ipDeadline = System.currentTimeMillis() + 4_000L
            while (ip.isBlank() && System.currentTimeMillis() < ipDeadline && !cancelled(gen)) {
                ipTick()
                if (GlassesLink.lastWifiIpAt >= t0 && GlassesLink.wifiIp.isNotBlank()) ip = GlassesLink.wifiIp
                Thread.sleep(150L)
            }
        }
        if (ip.isBlank()) {
            val gw = gatewayIp(ctx, net)
            log("HeyCyan: P2P 그룹 연결됨 · 안경 IP 없음 (게이트웨이=${gw.ifBlank { "-" }})")
            if (gw.isNotBlank()) ip = gw
        }
        if (ip.isBlank()) return NetPhase(null, "", "P2P 그룹은 형성됐지만 안경 IP를 받지 못함")
        log("HeyCyan: P2P 네트워크 연결됨 · 안경 IP=$ip")

        // ---- RTSP 포트 확인: 8554 / 554 둘 다 로그 ----
        var openPorts = probeRtspPorts(net, ip, "P2P")
        if (openPorts.isEmpty() && !cancelled(gen)) {
            // 전송 모드(0x04)로는 파일 서버만 뜨고 RTSP가 안 열릴 수 있다 — 그룹이 붙은 상태에서 라이브 0x14 01을 한 번 보낸다.
            // heycyan-ref: 라이브 시작 응답은 보통 3.5~4.2초 뒤에 오므로 그만큼 기다린 뒤 포트를 다시 본다.
            val liveAt = System.currentTimeMillis()
            log("HeyCyan: P2P 연결·TCP 무응답 → 그룹 유지 상태에서 0x41 [02 01 14 01] 라이브 시작 한 번 더 @${clockText(liveAt)}")
            GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x14, 0x01), "라이브 시작(그룹 연결 뒤, HeyCyan 0x41 14 01)", videoCommand = true)
            val waitUntil = liveAt + 4_600L
            while (System.currentTimeMillis() < waitUntil && !cancelled(gen)) Thread.sleep(150L)
            if (!cancelled(gen)) {
                openPorts = probeRtspPorts(net, ip, "P2P·0x14 재요청 +${System.currentTimeMillis() - liveAt}ms")
                if (openPorts.isNotEmpty()) {
                    log("HeyCyan: 라이브 재요청 뒤 RTSP 포트 열림 — ${openPorts.joinToString(",")}")
                } else {
                    log("HeyCyan: 라이브 재요청 뒤에도 RTSP 포트 8554/554 무응답")
                }
            }
        }
        if (openPorts.isEmpty()) {
            return NetPhase(net, ip, emptyList(), "P2P 그룹 연결됨($ip)이지만 RTSP 포트 8554/554 무응답")
        }
        return NetPhase(net, ip, emptyList(), "", openPorts)
    }

    /**
     * 0.6.4 HeyCyan 핫스폿(안경 AP) 2단계 — 0x41 [02 01 04 02] (전송 모드·핫스폿).
     * 0.6.3 에서 쓰던 0x41 [02 01 14 02] 는 이 안경이 status=0xFF 로 거절했다.
     * 응답에 SSID·비번이 오면 WifiNetworkSpecifier(ApSession)로 잡는다. 8초 안에 새 응답이 없으면
     * P2P 단계에서 받아 둔 SSID·비번으로 한 번 시도한다.
     */
    private fun tryHeyCyanHotspotNetwork(ctx: Context, gen: Int): NetPhase {
        setStage("안경 핫스폿 연결 시도 중 (HeyCyan)")
        GlassesLink.clearWifiInfo()
        val sentAt = System.currentTimeMillis()
        log("HeyCyan: 전송 모드·핫스폿 시작 — BLE 0x41 [02 01 04 02] 전송 @${clockText(sentAt)}")
        if (!GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x04, 0x02), "전송 모드·핫스폿 시작(HeyCyan 0x41 04 02)", videoCommand = true)) {
            return NetPhase(null, "", "BLE 명령 전송 실패")
        }
        heycyanTransferMode = true
        var ssid = ""
        var pass = ""
        val waitDeadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < waitDeadline && !cancelled(gen)) {
            if (GlassesLink.lastWifiSsidAt >= sentAt && GlassesLink.wifiSsid.isNotBlank()) {
                ssid = GlassesLink.wifiSsid
                pass = GlassesLink.wifiPass
                break
            }
            Thread.sleep(150L)
        }
        if (cancelled(gen)) return NetPhase(null, "", "취소됨")
        if (ssid.isBlank()) {
            if (heycyanSsid.isNotBlank()) {
                ssid = heycyanSsid
                pass = heycyanPass
                log("HeyCyan: 핫스폿 응답(SSID·비번)이 8초 안에 없음 — P2P 단계에서 받은 SSID=$ssid 로 한 번 시도")
            } else {
                log("HeyCyan: 핫스폿 응답(SSID·비번)을 8초 안에 받지 못함")
                return NetPhase(null, "", "핫스폿 SSID 응답 없음(8초)")
            }
        } else {
            log("HeyCyan: 핫스폿 정보 수신 — SSID=$ssid · 비번 ${if (pass.isNotBlank()) "받음" else "없음"} (${System.currentTimeMillis() - sentAt}ms)")
        }
        if (pass.isBlank()) pass = "123456789"
        setStage("안경 핫스폿 연결 중… ($ssid)")
        val ap = ApSession(ctx, ::log)
        synchronized(lock) { apSession = ap }
        // W630 은 Wi-Fi Direct(위 1단계)로 붙는 기종이라 AP 시도는 짧게(12초)만 기다린다.
        val net = ap.connect(ssid, pass, 12_000L) { cancelled(gen) }
        if (cancelled(gen)) return NetPhase(null, "", "취소됨")
        if (net == null) {
            log("HeyCyan: 핫스폿 연결 실패 — ${ap.lastError.ifBlank { "시간 초과" }}")
            return NetPhase(null, "", "핫스폿 AP 연결 실패 — ${ap.lastError.ifBlank { "시간 초과" }}")
        }
        synchronized(lock) { apNet = net }
        val gw = gatewayIp(ctx, net)
        val candidates = ArrayList<String>()
        if (GlassesLink.wifiIp.isNotBlank()) candidates.add(GlassesLink.wifiIp)
        if (gw.isNotBlank()) candidates.add(gw)
        for (fallback in listOf("192.168.4.1", "192.168.43.1", "192.168.169.1")) if (!candidates.contains(fallback)) candidates.add(fallback)
        log("HeyCyan: 핫스폿 연결됨 (SSID=$ssid) · 안경 IP 후보=${candidates.joinToString(",")} (게이트웨이=$gw)")
        return NetPhase(net, "", candidates, "")
    }

    /** 8554 / 554 TCP 확인 — 포트마다 결과를 로그로 남기고 열린 포트 목록을 돌려준다. */
    private fun probeRtspPorts(net: Network, ip: String, tag: String): List<Int> {
        val open = ArrayList<Int>()
        for (port in intArrayOf(8554, 554)) {
            val started = System.currentTimeMillis()
            val detail = tcpProbeDetail(net, ip, port, 1_500)
            log("HeyCyan: TCP 확인($tag) $ip:$port → $detail (${System.currentTimeMillis() - started}ms)")
            if (detail.startsWith("응답")) open.add(port)
        }
        return open
    }

    /**
     * 0.6.4 우회 폴백: RTSP(8554/554)가 열리지 않을 때, 이미 붙은 P2P 그룹의 안경 HTTP 파일 서버로
     * 몇 초마다 사진을 받아 '같이 보기'로 보여 준다.
     *  · 목록: GET http://<ip>/files/media.config (User-Agent: okhttp/4.9.2 필수 — 피크라 실기)
     *  · 사진: GET http://<ip>/files/<이름> → Bitmap → 화면(_frame) + 제미나이(VisionFrameStore)
     *  · 8초마다 BLE 0x41 [02 01 01] 사진 촬영 요청(전송 모드에서 촬영이 거절되면 이미 있던 최신 사진을 계속 보여 준다).
     * 성공(사용자가 멈춰서 끝남)하면 null, 실패하면 이유 문구.
     */
    private fun tryHeyCyanPhotoFallback(ctx: Context, gen: Int, net: Network, ip: String): String? {
        setStage("안경 사진으로 보기 준비 중… (RTSP 대신)")
        val base = "http://$ip"
        val listUrl = "$base/files/media.config"
        var lastShownName = ""
        var photoCmdAt = 0L
        var listFails = 0
        var photoFails = 0
        var total = 0
        var listOkOnce = false
        var shownOnce = false
        var lastListLogAt = 0L
        val startedAt = System.currentTimeMillis()
        while (!cancelled(gen)) {
            val now = System.currentTimeMillis()
            if (now - photoCmdAt >= 8_000L) {
                photoCmdAt = now
                GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x01), "사진 촬영(폴백, HeyCyan 0x41 01)", videoCommand = true)
            }
            val list = httpGetWithUa(net, listUrl, 3_000, 8_000)
            if (list == null || list.first !in 200..299) {
                listFails++
                if (!listOkOnce || now - lastListLogAt >= 10_000L) {
                    lastListLogAt = now
                    log("HeyCyan(사진): 목록 GET $listUrl → ${list?.first?.let { "HTTP $it" } ?: "응답 없음"} (목록 실패 $listFails)")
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
                if (photos.isEmpty()) {
                    listFails++
                    if (now - lastListLogAt >= 10_000L) {
                        lastListLogAt = now
                        log("HeyCyan(사진): media.config 응답 있음 · 사진 없음 (파일 ${names.size}개)")
                    }
                } else {
                    val newest = photos.first()
                    if (newest != lastShownName) {
                        val img = httpGetWithUa(net, "$base/files/$newest", 3_000, 12_000)
                        if (img == null || img.first !in 200..299 || img.second.isEmpty()) {
                            photoFails++
                            log("HeyCyan(사진): 사진 GET /files/$newest → ${img?.first?.let { "HTTP $it" } ?: "응답 없음"} (사진 실패 $photoFails)")
                        } else {
                            val bmp = BitmapFactory.decodeByteArray(img.second, 0, img.second.size)
                            if (bmp == null) {
                                photoFails++
                                log("HeyCyan(사진): 사진 디코드 실패 /files/$newest (${img.second.size}B)")
                            } else {
                                lastShownName = newest
                                total++
                                if (!shownOnce) {
                                    log("HeyCyan(사진): 스냅샷 폴백 시작 — 최신 사진 $newest (${bmp.width}x${bmp.height}, ${img.second.size}B)")
                                } else {
                                    log("HeyCyan(사진): 새 사진 $newest (${bmp.width}x${bmp.height}, ${img.second.size}B)")
                                }
                                shownOnce = true
                                _frame.value = bmp
                                try {
                                    VisionFrameStore.encodeForVision(bmp).let { jpeg ->
                                        VisionFrameStore.update(jpeg, SOURCE_NAME, null)
                                    }
                                } catch (_: Exception) {
                                }
                                synchronized(lock) {
                                    val cur = _status.value
                                    if (cur.state == ShareState.CONNECTING || cur.state == ShareState.STREAMING) {
                                        _status.value = cur.copy(
                                            state = ShareState.STREAMING,
                                            stage = "안경 사진 보기 (실시간 영상 대신 몇 초마다)",
                                            detail = "안경 사진 $newest · RTSP 포트가 열리지 않아 사진으로 보여줘요",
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
            }
            if (!shownOnce && System.currentTimeMillis() - startedAt >= 25_000L) {
                return "25초 안에 안경 사진을 받지 못함 (목록 ${if (listOkOnce) "응답 있음" else "응답 없음"} · 목록 실패 $listFails · 사진 실패 $photoFails)"
            }
            // 2초 간격 — 그 사이에도 멈춤 요청을 빨리 본다.
            for (i in 0 until 8) {
                if (cancelled(gen)) break
                Thread.sleep(250L)
            }
        }
        if (shownOnce) {
            log("HeyCyan(사진): 스냅샷 폴백 종료 — 사진 ${total}장 표시")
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
            val ok = session.awaitFirstFrame(12_000L)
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
}
