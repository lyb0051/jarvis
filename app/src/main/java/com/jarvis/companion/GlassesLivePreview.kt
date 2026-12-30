package com.jarvis.companion

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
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

    val isActive: Boolean get() = _status.value.isActive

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
            log("안경 BLE 연결 확인됨 · ${GlassesLink.familyLabel()}")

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
        setStage("안경에 실시간 영상 요청 중 (HeyCyan)")
        log("HeyCyan 방식 시도 — BLE 0x41 [02 01 14 01] 전송")
        if (!GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x01, 0x14, 0x01), "라이브 시작(HeyCyan 0x41 14 01)")) {
            return "BLE 명령 전송 실패"
        }
        val sentAt = System.currentTimeMillis()
        // ---- 안경 IP 기다리기 (0x73 08 / 0x41 dataType 3), 0x41 [02 03] 폴 ----
        setStage("안경 IP·Wi-Fi 정보 기다리는 중 (HeyCyan)")
        var ip = ""
        var nextPoll = 0L
        val ipDeadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < ipDeadline && !cancelled(gen)) {
            val now = System.currentTimeMillis()
            if (now >= nextPoll) {
                nextPoll = now + 1_000L
                GlassesLink.sendHeyCyanControl(byteArrayOf(0x02, 0x03), "IP 요청(HeyCyan 0x41 02 03)")
            }
            if (GlassesLink.lastWifiIpAt >= sentAt && GlassesLink.wifiIp.isNotBlank()) {
                ip = GlassesLink.wifiIp
                break
            }
            Thread.sleep(150L)
        }
        if (cancelled(gen)) return "취소됨"
        if (ip.isBlank()) return "10초 안에 안경 IP를 받지 못함 (0x73 08 / 0x41 dataType 3 없음)"
        log("HeyCyan: 안경 IP=$ip")

        // ---- Wi-Fi Direct(P2P) 연결 ----
        setStage("안경 Wi-Fi Direct(P2P) 연결 중…")
        val p = P2pSession(ctx, ::log)
        synchronized(lock) { p2p = p }
        val net = p.connect(GlassesLink.deviceName, GlassesLink.deviceMac, ip, 20_000L) { cancelled(gen) }
        if (cancelled(gen)) return "취소됨"
        if (net == null) return "Wi-Fi Direct 실패 — ${p.lastError.ifBlank { "피어를 찾지 못하거나 그룹 형성 실패" }}"
        synchronized(lock) { p2pNet = net }
        log("HeyCyan: P2P 네트워크 연결됨 · 안경 IP=$ip")

        val urls = listOf("rtsp://$ip:8554/ch0", "rtsp://$ip:554/testH264VideoStreamer")
        return playUrls(ctx, gen, "HeyCyan", urls, rotationDeg = 0, net = net)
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
            val session = PlayerSession(ctx, url, rotationDeg, isCancelled = { cancelled(gen) }, log = ::log)
            synchronized(lock) { attempt = session }
            // MediaPlayer가 RTSP 연결·RTP 소켓을 여는 동안만 프로세스를 안경 네트워크에 묶는다.
            NetRouter.bindToGlasses(ctx, net)
            val surface = session.startSurface() // EGL sink + MediaPlayer 준비
            if (surface == null) {
                log("$url → 화면 프레임 받을 Surface를 만들지 못함")
                NetRouter.unbind(ctx)
                session.release()
                continue
            }
            val ok = session.awaitFirstFrame(12_000L)
            if (cancelled(gen)) {
                NetRouter.unbind(ctx)
                session.release()
                return "취소됨"
            }
            // 첫 프레임이 오면 소켓은 이미 안경 네트워크에 묶였다 — 프로세스는 기본(인터넷)으로 되돌린다.
            NetRouter.unbind(ctx)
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
                log("$source 성공 — $url · 첫 프레임 도착 · 실시간 공유 중")
                return null
            }
            val why = session.error ?: "첫 프레임이 오지 않음(12초)"
            log("$url → 실패: $why")
            session.release()
            synchronized(lock) { attempt = null }
        }
        return "모든 RTSP 주소 실패"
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
     * Wi-Fi Direct(P2P) 연결. pikra 모듈의 검증된 흐름을 옮기고(0.6.0), 0.6.2에서 권한·상태 진단과
     * 재검색 루프를 보강했다.
     *  · 시작 전에 권한(NEARBY_WIFI_DEVICES / 위치)·폰 Wi-Fi·위치 서비스를 로그로 남기고,
     *    권한이 없으면 SecurityException을 조용히 먹지 않고 이유를 남긴다.
     *  · discoverPeers는 한 번만 부르지 않고 찾을 때까지 5초 간격으로 다시 부른다(BUSY는 기다림).
     *  · 피어 이름이 비어도 P2P 주소가 BLE MAC과 같으면 안경으로 고른다.
     *  · 그룹이 서도 allNetworks에 안 보이면 인터넷 없는 Wi-Fi 네트워크를 잠깐 요청해 잡는다(pikra 흐름).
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
        @Volatile private var discoverError: String = ""
        @Volatile private var connectError: String = ""
        @Volatile private var peerRequestFailures: Int = 0

        private fun p2pReason(reason: Int): String = when (reason) {
            WifiP2pManager.ERROR -> "ERROR"
            WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED"
            WifiP2pManager.BUSY -> "BUSY"
            WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS"
            else -> "$reason"
        }

        private fun wifiStateLine(): String = try {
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

        private fun discover(m: WifiP2pManager, ch: WifiP2pManager.Channel) {
            try {
                m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        discoverError = ""
                        log("[안경 영상] P2P 피어 검색 시작 (discoverPeers 성공)")
                    }

                    override fun onFailure(reason: Int) {
                        if (reason == WifiP2pManager.BUSY) {
                            log("[안경 영상] P2P discoverPeers BUSY — 이미 검색 중(잠시 뒤 다시 요청)")
                        } else {
                            discoverError = "reason=${p2pReason(reason)}"
                            log("[안경 영상] P2P 피어 검색 시작 실패: reason=${p2pReason(reason)}")
                        }
                    }
                })
            } catch (e: SecurityException) {
                discoverError = "SecurityException: ${e.message ?: ""}"
                log("[안경 영상] P2P discoverPeers 권한 예외(SecurityException): ${e.message ?: ""}")
            } catch (e: Exception) {
                discoverError = "${e.javaClass.simpleName}: ${e.message ?: ""}"
                log("[안경 영상] P2P discoverPeers 오류: ${e.javaClass.simpleName} ${e.message ?: ""}")
            }
        }

        @SuppressLint("MissingPermission")
        fun connect(bleName: String, bleMac: String, glassesIp: String, timeoutMs: Long, isCancelled: () -> Boolean): Network? {
            val context = ctx.applicationContext
            // ---- 0) 상태·권한 확인 ----
            val missing = GlassesLivePreview.requiredWifiPermissions().filter {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
            val wm = try {
                context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            } catch (_: Exception) {
                null
            }
            val wifiOn = try {
                wm?.isWifiEnabled == true
            } catch (_: Exception) {
                false
            }
            val lm = try {
                context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            } catch (_: Exception) {
                null
            }
            val locOn = try {
                lm?.isLocationEnabled == true
            } catch (_: Exception) {
                false
            }
            val permNames = missing.joinToString(",") { it.substringAfterLast('.') }
            log(
                "[안경 영상] P2P 시작 전 확인 — 폰 Wi-Fi ${if (wifiOn) "켜짐" else "꺼짐"} · 위치 서비스 ${if (locOn) "켜짐" else "꺼짐"} · " +
                    "근처 Wi-Fi 권한 ${if (missing.isEmpty()) "허용" else "없음($permNames)"} · " +
                    "안경 이름=${bleName.ifBlank { "-" }} MAC=${bleMac.ifBlank { "-" }} 안경 IP=$glassesIp"
            )
            if (missing.isNotEmpty()) {
                lastError = "근처 Wi-Fi 기기 권한이 없어요 — 앱 [안경] 탭에서 '같이 보기 시작'을 눌러 권한을 허용해 주세요"
                return null
            }
            if (wm != null && !wifiOn) {
                lastError = "폰 Wi-Fi가 꺼져 있어요 — Wi-Fi를 켜고 다시 해 주세요"
                return null
            }
            if (!initChannel()) return null
            val m = manager ?: return null
            val ch = channel ?: return null

            // ---- 1) 피어 찾기: 찾을 때까지 5초 간격으로 discoverPeers를 다시 부른다 ----
            val peerDeadline = System.currentTimeMillis() + minOf(timeoutMs, 15_000L)
            var nextDiscoverAt = 0L
            var lastLog = 0L
            var peer: WifiP2pDevice? = null
            while (System.currentTimeMillis() < peerDeadline && !isCancelled()) {
                val now = System.currentTimeMillis()
                if (now >= nextDiscoverAt) {
                    nextDiscoverAt = now + 5_000L
                    discover(m, ch)
                }
                requestPeers()
                Thread.sleep(300L)
                val list = peers
                if (list.isNotEmpty()) {
                    if (now - lastLog > 3_000L) {
                        lastLog = now
                        log(
                            "[안경 영상] P2P 피어 ${list.size}개: " +
                                list.joinToString(", ") {
                                    "${it.deviceName.ifBlank { "(이름없음)" }}/${it.deviceAddress}(status=${it.status})"
                                }
                        )
                    }
                    val pick = pickPeer(list, bleName, bleMac)
                    if (pick != null) {
                        peer = pick
                        break
                    }
                } else if (now - lastLog > 4_000L) {
                    lastLog = now
                    log(
                        "[안경 영상] P2P 피어 0개 — 검색 중 (${(peerDeadline - now) / 1000}초 남음" +
                            (if (discoverError.isNotBlank()) " · discover 오류 $discoverError" else "") + ")"
                    )
                }
            }
            if (isCancelled()) return null
            if (peer == null) {
                lastError = "안경 피어를 찾지 못함 (${wifiStateLine()}" +
                    (if (discoverError.isNotBlank()) " · discover $discoverError" else "") + ")"
                log(
                    "[안경 영상] P2P 피어 못 찾음 — ${wifiStateLine()} · 마지막 discover 오류 ${discoverError.ifBlank { "없음" }} · " +
                        "requestPeers 실패 ${peerRequestFailures}회"
                )
                return null
            }
            log("[안경 영상] P2P 피어 선택: ${peer.deviceName.ifBlank { "(이름없음)" }} / ${peer.deviceAddress} (status=${peer.status})")

            // ---- 2) 그룹 연결 ----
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
                    (if (connectError.isNotBlank()) " ($connectError)" else "") + " · ${wifiStateLine()}"
                return null
            }
            val info = lastGroupInfo
            log("[안경 영상] P2P 그룹 형성됨 (isGroupOwner=${info?.isGroupOwner} owner=${info?.groupOwnerAddress?.hostAddress ?: "-"})")

            // ---- 3) ConnectivityManager에서 P2P 네트워크 찾기 ----
            var net: Network? = null
            val netDeadline = System.currentTimeMillis() + 4_000L
            while (System.currentTimeMillis() < netDeadline && net == null && !isCancelled()) {
                net = findP2pNetwork(glassesIp)
                if (net == null) Thread.sleep(300L)
            }
            if (net == null && !isCancelled()) net = requestP2pNetworkObject(glassesIp, 4_000L)
            if (net == null) {
                lastError = "P2P 그룹은 형성됐지만 P2P 네트워크를 찾지 못함"
                log("[안경 영상] P2P 네트워크 못 찾음 · ${wifiStateLine()}")
                return null
            }
            log("[안경 영상] P2P 네트워크 선택: $net · ${describeNetwork(net)}")
            // 안경 RTSP 서버(8554/554)에 P2P 네트워크로 TCP가 닿는지 미리 확인(진단용)
            for (port in intArrayOf(8554, 554)) {
                val ok = tcpProbe(net, glassesIp, port, 1_200)
                log("[안경 영상] TCP 확인 $glassesIp:$port → ${if (ok) "응답" else "무응답"}")
                if (ok) break
            }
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

        private fun isP2pCandidate(cm: ConnectivityManager, n: Network, glassesIp: String): Boolean {
            val caps = cm.getNetworkCapabilities(n) ?: return false
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
            val lp = cm.getLinkProperties(n) ?: return false
            val iface = lp.interfaceName.orEmpty().lowercase()
            val addrs = lp.linkAddresses.mapNotNull { it.address?.hostAddress }
            val prefix = glassesIp.substringBeforeLast('.', "")
            return iface.contains("p2p") || iface.contains("wfd") ||
                addrs.any { it.startsWith("192.168.49.") } ||
                (prefix.isNotBlank() && addrs.any { it.startsWith("$prefix.") })
        }

        private fun findP2pNetwork(glassesIp: String): Network? {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            return try {
                cm.allNetworks.firstOrNull { isP2pCandidate(cm, it, glassesIp) }
            } catch (_: Exception) {
                null
            }
        }

        /** allNetworks에 P2P 네트워크가 안 보일 때: 인터넷 없는 Wi-Fi 네트워크를 잠깐 요청해 P2P 그룹을 잡는다(pikra 흐름). */
        private fun requestP2pNetworkObject(glassesIp: String, timeoutMs: Long): Network? {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val latch = CountDownLatch(1)
            val found = arrayOfNulls<Network>(1)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (found[0] == null && isP2pCandidate(cm, network, glassesIp)) {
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

        private fun tcpProbe(net: Network, ip: String, port: Int, timeoutMs: Int): Boolean {
            if (ip.isBlank()) return false
            return try {
                val s = net.socketFactory.createSocket()
                try {
                    s.connect(java.net.InetSocketAddress(ip, port), timeoutMs)
                    true
                } finally {
                    try {
                        s.close()
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
                false
            }
        }

        private fun scorePeer(peer: WifiP2pDevice, bleName: String, bleMac: String): Int {
            val name = peer.deviceName.orEmpty().uppercase()
            val addr = peer.deviceAddress.orEmpty().uppercase()
            val macNoColon = bleMac.replace(":", "").uppercase()
            var score = -1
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

        private fun pickPeer(list: List<WifiP2pDevice>, bleName: String, bleMac: String): WifiP2pDevice? {
            val scored = list.map { it to scorePeer(it, bleName, bleMac) }.filter { it.second > 0 }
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
        private val log: (String) -> Unit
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
