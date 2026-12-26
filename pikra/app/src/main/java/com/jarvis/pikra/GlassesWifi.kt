package com.jarvis.pikra

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.WpsInfo
import android.os.Build
import android.os.Environment
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 안경의 사진·동영상을 Wi-Fi로 받아 오는 작업(안경 탭 "사진·동영상 가져오기").
 *
 * 2026-12-26 HeyCyan(W630) 실기: 안경은 일반 Wi-Fi 핫스팟이 아니라 **Wi-Fi Direct(P2P)** 로 전송망을 연다.
 *  (CyanBridge / nisaetus 문서 확인) 그래서 HeyCyan은 아래 순서로 먼저 시도한다:
 *   1. WifiP2pManager.discoverPeers 로 주변 Wi-Fi Direct 피어 검색 시작
 *   2. BLE 0x41 [02 01 04] — 안경에 전송 모드 시작 요청(SSID 응답이 함께 온다)
 *   3. 안경 피어(W630_<BLE MAC>, BLE 이름, 0x73 IP의 MAC)를 찾아 connect(WPS PBC) → 그룹 형성 대기
 *   4. 안경이 BLE 0x73 0x08 로 알려 주는 IP(payload[1..4])와 0x41 dataType 3 IP를 받는다
 *      · 0x73 0x09 P2P/Wi-Fi 오류는 기록만 한다(0xFF=255 는 흔한 잡음, 중단 안 함)
 *   5. ConnectivityManager에서 P2P 네트워크(if=p2p0/wfd, 192.168.49.x, 안경과 같은 /24)를 찾아
 *      모든 HTTP 요청을 그 Network.openConnection으로만 보낸다(프로세스 전체 라우팅·Gemini Live는 안 건드림)
 *   6. GET http://<안경IP>/files/media.config (User-Agent: okhttp/4.9.2 필수 — 없으면 400)
 *      → GET http://<안경IP>/files/<이름> 으로 내려받아 Pictures/자비스 안경 · Movies/자비스 안경에 저장
 *   · 피어를 못 찾거나 P2P가 실패하면 기존 WifiNetworkSpecifier(안경 AP) 경로로 한 번 더 시도한다
 *     (2초 준비 대기 + 1회 재시도). EyeVue 계열은 이 기존 경로만 쓴다.
 *
 * 실기 미검증: W630에서 위 P2P 경로가 끝까지 되는지는 아직 확인 전이며, 시도한 단계·응답은 모두 [Wi-Fi 로그]에 남는다.
 */
object GlassesWifi {

    data class GlassesFile(
        val name: String,
        val size: Long,
        val timeText: String,
        val isVideo: Boolean,
        val source: String
    )

    @Volatile var busy: Boolean = false

    /** idle / requesting / connecting / listing / ready / downloading / done / error / idle_after_done */
    @Volatile var stage: String = "idle"

    @Volatile var statusText: String = ""
    @Volatile var files: List<GlassesFile> = emptyList()
    @Volatile var filesVersion: Int = 0
    @Volatile var listPath: String = ""
    @Volatile var downloadText: String = ""
    @Volatile var wifiConnected: Boolean = false
    @Volatile var wifiNetworkName: String = ""
    @Volatile var lastError: String = ""
    @Volatile var selectedDownloadedText: String = ""

    /** 지금 쓰는 연결 방식: "Wi-Fi Direct(P2P)" / "WifiNetworkSpecifier(안경 AP)" / "" */
    @Volatile var transportText: String = ""

    private const val WIFI_INFO_WAIT_MS = 8_000L
    private const val REQUEST_TIMEOUT_MS = 25_000L
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 15_000

    /** 안경 HTTP 서버는 User-Agent가 없으면 /files/media.config에 400을 돌려준다(PCAP 확인). */
    private const val USER_AGENT = "okhttp/4.9.2"

    /** P2P 피어 검색/그룹 형성 대기. */
    private const val P2P_PEER_TIMEOUT_MS = 14_000L
    private const val P2P_PEER_RETRY_TIMEOUT_MS = 12_000L
    private const val P2P_GROUP_TIMEOUT_MS = 20_000L
    private const val P2P_IP_WAIT_MS = 15_000L

    private const val TRANSPORT_P2P = "Wi-Fi Direct(P2P)"
    private const val TRANSPORT_AP = "WifiNetworkSpecifier(안경 AP)"

    private val logs = ArrayDeque<String>()

    fun appendLog(line: String) {
        synchronized(logs) {
            logs.addLast(line)
            while (logs.size > 120) logs.removeFirst()
        }
    }

    fun logSnapshot(): List<String> = synchronized(logs) { logs.toList() }

    private fun stamp(ms: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(ms))

    @Volatile private var appContext: Context? = null
    @Volatile private var cancelRequested = false
    private var fetchThread: Thread? = null
    private var downloadThread: Thread? = null

    private var connectivityManager: ConnectivityManager? = null
    @Volatile private var activeNetwork: Network? = null
    /** Wi-Fi Direct(P2P) 그룹 네트워크 — HTTP 요청을 이 네트워크로만 보낸다. */
    @Volatile private var p2pNetwork: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var baseIps: List<String> = emptyList()
    /** 안경이 BLE 0x73 0x08 / 0x41 dataType 3으로 알려 준 IP. */
    @Volatile private var bleReportedIp: String = ""
    private var p2pConnector: P2pConnector? = null
    /** 마지막 HTTP 시도가 연결 단계 예외였는지(HTTP 4xx/5xx 응답과 구분). */
    @Volatile private var lastHttpConnectError: Boolean = false

    private data class WifiInfo(val ssid: String, val pass: String, val ip: String)

    private data class HttpText(val code: Int, val body: String)

    // ---------------- 시작/취소 ----------------

    /** "사진·동영상 가져오기" 버튼: BLE Wi-Fi 정보 요청부터 파일 목록 조회까지 한 번에. */
    fun startFetch(context: Context) {
        if (busy) return
        val ctx = context.applicationContext
        appContext = ctx
        cancelRequested = false
        files = emptyList()
        filesVersion++
        listPath = ""
        downloadText = ""
        selectedDownloadedText = ""
        lastError = ""
        bleReportedIp = ""
        transportText = ""
        stage = "requesting"
        statusText = "안경 Wi-Fi 정보를 요청하는 중…"
        busy = true
        fetchThread = Thread({ doFetch(ctx) }, "pikra-wifi-fetch").apply { start() }
    }

    /** 진행 중인 가져오기/다운로드 중지 + Wi-Fi 해지. */
    fun cancelAll(context: Context? = null) {
        cancelRequested = true
        if (context != null) appContext = context.applicationContext
        releaseNetwork()
        if (busy && stage != "downloading") {
            busy = false
            stage = "error"
            lastError = "사용자가 중지했어요"
            statusText = lastError
        }
    }

    /** 안경 Wi-Fi 연결만 해지(폰 원래 네트워크로 복귀) + P2P 그룹 정리. */
    fun releaseNetwork() {
        val cm = connectivityManager ?: appContext?.let {
            try {
                it.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            } catch (_: Exception) {
                null
            }
        }
        val cb = networkCallback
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
        val connector = p2pConnector
        p2pConnector = null
        if (connector != null) {
            try {
                connector.stop()
            } catch (_: Exception) {
            }
        }
        if (activeNetwork != null || wifiConnected) {
            appendLog("${stamp()} 안경 Wi-Fi 연결 해지 — 폰 원래 네트워크로 복귀")
        }
        activeNetwork = null
        p2pNetwork = null
        networkCallback = null
        wifiConnected = false
        wifiNetworkName = ""
        baseIps = emptyList()
    }

    private fun fail(message: String) {
        lastError = message
        statusText = message
        stage = "error"
        busy = false
        appendLog("${stamp()} 실패: $message")
    }

    private fun effectiveFamily(): String {
        val f = GlassesManager.family
        return if (f.isBlank() || f == GlassesManager.FAMILY_UNKNOWN) GlassesManager.FAMILY_HEYCYAN else f
    }

    // ---------------- 1) BLE로 Wi-Fi 정보 요청 ----------------

    private fun doFetch(ctx: Context) {
        var connector: P2pConnector? = null
        try {
            val family = effectiveFamily()
            appendLog("${stamp()} 가져오기 시작 · 안경 계열: ${GlassesManager.familyText.ifBlank { "-" }} ($family)")
            GlassesManager.clearWifiInfo()
            bleReportedIp = ""
            // 안경이 0x73 0x08로 IP를 알려 주면 바로 받는다(BLE 콜백은 bleHandler 스레드에서 온다).
            GlassesManager.onWifiIp = { ip ->
                bleReportedIp = ip
                appendLog("${stamp()} BLE 안경 IP 알림 수신(0x73 08): $ip")
            }
            // HeyCyan(또는 계열 미확인)은 Wi-Fi Direct(P2P)를 먼저 준비한다 — 검색을 먼저 켜고 BLE로 전송 모드를 켠다.
            if (family != GlassesManager.FAMILY_EYEVUE) {
                val c = P2pConnector(ctx)
                if (c.start()) {
                    connector = c
                    p2pConnector = c
                    c.discover()
                } else {
                    appendLog("${stamp()} P2P를 쓸 수 없어 WifiNetworkSpecifier 경로로 진행")
                }
            }

            val info = requestWifiInfoViaBle(ctx)
            if (cancelRequested) return
            val earlyIp = bleReportedIp.ifBlank { GlassesManager.wifiIp }
            if (info != null) {
                appendLog("${stamp()} Wi-Fi 정보 수신: SSID=${info.ssid} · 비번 ${if (info.pass.isBlank()) "없음" else "받음"} · IP=${info.ip.ifBlank { "-" }}")
            } else if (connector != null && earlyIp.isNotBlank()) {
                appendLog("${stamp()} BLE SSID 응답은 없지만 안경 IP($earlyIp)를 받았다 — P2P로 계속 진행")
            } else {
                fail("안경에서 Wi-Fi 정보를 받지 못했어요 (무선 전송 명령 응답 없음)")
                return
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                fail("이 Android 버전에서는 안경 Wi-Fi 자동 연결을 지원하지 않아요 (Android 10 이상 필요)")
                return
            }

            // ---- HeyCyan: Wi-Fi Direct(P2P) 먼저 ----
            if (connector != null) {
                val ok = runP2pFlow(ctx, connector, info, earlyIp)
                if (cancelRequested) return
                if (ok) return
                if (stage == "error") return // 목록 실패는 이미 fail 처리
                appendLog("${stamp()} Wi-Fi Direct(P2P) 경로 실패 — WifiNetworkSpecifier(안경 AP) 경로로 다시 시도")
                // P2P 그룹·수신기 정리 후 아래 기존 경로로 내려간다.
                val c = p2pConnector
                p2pConnector = null
                try {
                    c?.stop()
                } catch (_: Exception) {
                }
                p2pNetwork = null
                activeNetwork = null
                wifiConnected = false
                transportText = ""
                if (info == null) {
                    fail("안경 Wi-Fi에 연결하지 못했어요 (Wi-Fi Direct·일반 모두 실패)")
                    return
                }
            }

            // ---- 기존 경로: WifiNetworkSpecifier(안경 AP, EyeVue 등) + 2초 준비 대기 + 1회 재시도 ----
            transportText = TRANSPORT_AP
            stage = "connecting"
            statusText = "안경 Wi-Fi에 연결하는 중… (${info!!.ssid})"
            val network = connectToWifiWithRetry(ctx, info.ssid, info.pass)
            if (cancelRequested) return
            if (network == null) {
                fail("안경 Wi-Fi에 연결하지 못했어요 (SSID ${info.ssid})")
                return
            }
            wifiConnected = true
            wifiNetworkName = info.ssid
            activeNetwork = network
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            try {
                cm.bindProcessToNetwork(network)
            } catch (e: Exception) {
                appendLog("${stamp()} bindProcessToNetwork 실패: ${e.javaClass.simpleName}")
            }
            val ips = buildIpCandidates(cm, network, info.ip.ifBlank { bleReportedIp })
            baseIps = ips
            appendLog("${stamp()} Wi-Fi 연결됨: SSID=${info.ssid} · 시도 IP ${ips.joinToString(", ")}")

            stage = "listing"
            statusText = "안경에서 파일 목록을 받아오는 중…"
            val found = fetchFileList(ips, heycyanFirst = false)
            if (cancelRequested) return
            if (found == null) {
                releaseNetwork()
                fail("이 안경에서는 아직 목록을 못 받아왔어요")
                return
            }
            val parsed = found.first
            val endpoint = found.second
            files = parsed
            filesVersion++
            listPath = endpoint
            statusText = "파일 ${parsed.size}개를 찾았어요 — 받을 파일을 골라 주세요"
            stage = "ready"
            busy = false
            appendLog("${stamp()} 목록 ${parsed.size}개 (경로 $endpoint · $TRANSPORT_AP)")
        } catch (e: Exception) {
            fail("가져오기 실패: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
        } finally {
            GlassesManager.onWifiIp = null
            if (stage != "ready" && stage != "downloading") busy = false
        }
    }

    // ---------------- 1-b) HeyCyan Wi-Fi Direct(P2P) 경로 ----------------

    /**
     * Wi-Fi Direct(P2P)로 안경 그룹에 붙어 파일 목록을 받는다.
     * 성공하면 files/status/stage를 채우고 true. 실패하면 false(호출 쪽이 WifiNetworkSpecifier로 내려간다).
     */
    private fun runP2pFlow(ctx: Context, connector: P2pConnector, info: WifiInfo?, earlyIp: String): Boolean {
        val ssid = info?.ssid.orEmpty()
        val bleName = GlassesManager.activeName.ifBlank { GlassesManager.savedName }
        val bleMac = GlassesManager.activeMac.ifBlank { GlassesManager.savedMac }

        stage = "connecting"
        statusText = "Wi-Fi Direct로 안경을 찾는 중…"
        appendLog("${stamp()} P2P: 안경 피어 검색 대기 (${P2P_PEER_TIMEOUT_MS / 1000}초) · 단서 SSID=${ssid.ifBlank { "-" }} 이름=${bleName.ifBlank { "-" }} MAC=${bleMac.ifBlank { "-" }}")
        var peer = connector.waitForPeer(ssid, bleName, bleMac, P2P_PEER_TIMEOUT_MS)
        if (peer == null && !cancelRequested) {
            // 첫 검색에 못 찾으면 안경 P2P를 한 번 재설정(0x41 02 01 0F)하고 검색을 다시 켠다. (전송 중에는 안 보낸다)
            appendLog("${stamp()} P2P: 피어를 못 찾음 — 안경 P2P 재설정(0x41 02 01 0F) 후 한 번 더 검색")
            try {
                GlassesManager.sendP2pReset(ctx)
            } catch (_: Exception) {
            }
            Thread.sleep(1_200L)
            connector.discover()
            peer = connector.waitForPeer(ssid, bleName, bleMac, P2P_PEER_RETRY_TIMEOUT_MS)
        }
        if (peer == null) {
            appendLog("${stamp()} P2P: 안경 피어를 찾지 못함")
            return false
        }
        appendLog("${stamp()} P2P: 안경 피어 선택 → ${peer.deviceName} / ${peer.deviceAddress} (status=${peer.status})")
        statusText = "Wi-Fi Direct 연결 중… (${peer.deviceName})"
        if (!connector.connect(peer, P2P_GROUP_TIMEOUT_MS)) return false

        // P2P 그룹 네트워크 찾기 — allNetworks에서, 없으면 requestNetwork로 한 번 더.
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivityManager = cm
        var net: Network? = null
        val deadline = System.currentTimeMillis() + 4_000L
        while (System.currentTimeMillis() < deadline && net == null) {
            net = findP2pNetwork(cm, earlyIp)
            if (net == null) Thread.sleep(300L)
        }
        if (net == null) net = requestP2pNetworkObject(cm, earlyIp, 4_000L)
        if (net == null) {
            appendLog("${stamp()} P2P: 그룹은 형성됐지만 P2P 네트워크를 찾지 못함")
            return false
        }
        val lp = try {
            cm.getLinkProperties(net)
        } catch (_: Exception) {
            null
        }
        appendLog("${stamp()} P2P 네트워크 선택: if=${lp?.interfaceName ?: "-"} addrs=${lp?.linkAddresses?.mapNotNull { it.address?.hostAddress } ?: emptyList<String>()}")

        // 안경 IP — BLE 0x73 0x08(또는 0x41 dataType 3) 알림 우선. 아직 안 왔으면 잠시 기다린다.
        var glassesIp = bleReportedIp.ifBlank { GlassesManager.wifiIp }.ifBlank { earlyIp }
        if (glassesIp.isBlank()) {
            statusText = "안경 IP 주소를 기다리는 중…"
            appendLog("${stamp()} P2P: 안경 IP 알림(0x73 08) 대기 (${P2P_IP_WAIT_MS / 1000}초)")
            val ipDeadline = System.currentTimeMillis() + P2P_IP_WAIT_MS
            while (System.currentTimeMillis() < ipDeadline && !cancelRequested) {
                glassesIp = bleReportedIp.ifBlank { GlassesManager.wifiIp }
                if (glassesIp.isNotBlank()) break
                Thread.sleep(200L)
            }
        }
        if (glassesIp.isBlank()) {
            appendLog("${stamp()} P2P: 안경 IP 알림이 ${P2P_IP_WAIT_MS / 1000}초 안에 오지 않음 — 기본 IP 후보로 시도")
        }

        activeNetwork = net
        p2pNetwork = net
        wifiConnected = true
        wifiNetworkName = ssid.ifBlank { "Wi-Fi Direct" }
        transportText = TRANSPORT_P2P
        val ips = buildIpCandidates(cm, net, glassesIp)
        baseIps = ips
        appendLog("${stamp()} P2P 연결됨: SSID=${ssid.ifBlank { "-" }} · 안경 IP=${glassesIp.ifBlank { "미수신" }} · 시도 IP ${ips.joinToString(", ")}")

        stage = "listing"
        statusText = "안경에서 파일 목록을 받아오는 중…"
        val found = fetchFileList(ips, heycyanFirst = true)
        if (cancelRequested) return true
        if (found == null) {
            appendLog("${stamp()} P2P: 파일 목록을 받지 못함")
            return false
        }
        val parsed = found.first
        val endpoint = found.second
        files = parsed
        filesVersion++
        listPath = endpoint
        statusText = "파일 ${parsed.size}개를 찾았어요 — 받을 파일을 골라 주세요"
        stage = "ready"
        busy = false
        appendLog("${stamp()} 목록 ${parsed.size}개 (경로 $endpoint · $TRANSPORT_P2P)")
        return true
    }

    private fun isVerifiedP2pLink(cm: ConnectivityManager, network: Network, hintIps: List<String>): Boolean {
        val caps = cm.getNetworkCapabilities(network) ?: return false
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
        @Suppress("DEPRECATION")
        val lp = cm.getLinkProperties(network) ?: return false
        val iface = lp.interfaceName.orEmpty()
        val addrs = lp.linkAddresses.mapNotNull { it.address?.hostAddress }
        val hints = hintIps.filter { it.isNotBlank() && isPrivateIp(it) }
            .map { it.substringBeforeLast('.') + "." }
            .distinct()
        return iface.contains("p2p", ignoreCase = true) ||
            iface.contains("wfd", ignoreCase = true) ||
            addrs.any { it.startsWith("192.168.49.") } ||
            hints.any { h -> addrs.any { it.startsWith(h) } }
    }

    @Suppress("DEPRECATION")
    private fun findP2pNetwork(cm: ConnectivityManager, glassesIp: String): Network? {
        return try {
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (isVerifiedP2pLink(cm, net, listOf(glassesIp, bleReportedIp, GlassesManager.wifiIp))) return net
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** allNetworks에 P2P 네트워크가 안 보일 때: 인터넷 없는 Wi-Fi 네트워크를 잠깐 요청해 P2P 그룹을 잡는다. */
    private fun requestP2pNetworkObject(cm: ConnectivityManager, glassesIp: String, timeoutMs: Long): Network? {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val latch = CountDownLatch(1)
        val found = arrayOfNulls<Network>(1)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (found[0] == null && isVerifiedP2pLink(cm, network, listOf(glassesIp, bleReportedIp, GlassesManager.wifiIp))) {
                    found[0] = network
                    latch.countDown()
                }
            }
        }
        return try {
            cm.requestNetwork(request, cb)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (latch.await(200, TimeUnit.MILLISECONDS)) break
            }
            found[0]
        } catch (e: Exception) {
            appendLog("${stamp()} P2P: requestNetwork 실패(${e.javaClass.simpleName})")
            null
        } finally {
            try {
                cm.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
    }

    /** Wi-Fi Direct(P2P) 검색·연결·정리. WifiP2pManager 콜백은 메인 루퍼로 오고, 상태는 @Volatile로 공유한다. */
    private class P2pConnector(private val ctx: Context) {
        private val manager: WifiP2pManager? = try {
            ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        } catch (_: Exception) {
            null
        }
        private var channel: WifiP2pManager.Channel? = null
        private var receiver: BroadcastReceiver? = null

        @Volatile private var peers: List<WifiP2pDevice> = emptyList()
        @Volatile private var groupFormed: Boolean = false
        @Volatile private var lastGroupInfo: WifiP2pInfo? = null
        @Volatile private var lastPeersLogAt: Long = 0L

        fun start(): Boolean {
            val m = manager ?: run {
                appendLog("${stamp()} P2P: 이 기기에서 Wi-Fi Direct를 지원하지 않음")
                return false
            }
            channel = try {
                m.initialize(ctx.applicationContext, Looper.getMainLooper(), WifiP2pManager.ChannelListener {
                    appendLog("${stamp()} P2P: 채널 연결 끊김")
                })
            } catch (e: Exception) {
                appendLog("${stamp()} P2P: 채널 초기화 실패(${e.javaClass.simpleName})")
                null
            }
            if (channel == null) return false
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
                            appendLog("${stamp()} P2P 상태: ${if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED) "켜짐" else "꺼짐($state)"}")
                        }
                        WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestPeers()
                        WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> requestConnectionInfo()
                        WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                            val d = parseP2pDevice(intent)
                            if (d != null) appendLog("${stamp()} P2P 내 기기: ${d.deviceName} / ${d.deviceAddress}")
                        }
                    }
                }
            }
            receiver = r
            return try {
                ContextCompat.registerReceiver(ctx.applicationContext, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                true
            } catch (e: Exception) {
                appendLog("${stamp()} P2P: 수신기 등록 실패(${e.javaClass.simpleName})")
                receiver = null
                false
            }
        }

        @Suppress("DEPRECATION")
        private fun parseP2pDevice(intent: Intent): WifiP2pDevice? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE, WifiP2pDevice::class.java)
            } else {
                intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
            }
        } catch (_: Exception) {
            null
        }

        fun discover(): Boolean {
            val m = manager ?: return false
            val ch = channel ?: return false
            return try {
                m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        appendLog("${stamp()} P2P: 피어 검색 시작")
                    }

                    override fun onFailure(reason: Int) {
                        appendLog("${stamp()} P2P: 피어 검색 시작 실패(${p2pReason(reason)})")
                    }
                })
                true
            } catch (e: Exception) {
                appendLog("${stamp()} P2P: discoverPeers 오류(${e.javaClass.simpleName})")
                false
            }
        }

        fun requestPeers() {
            val m = manager ?: return
            val ch = channel ?: return
            try {
                m.requestPeers(ch) { list ->
                    peers = list?.deviceList?.toList().orEmpty()
                }
            } catch (_: Exception) {
            }
        }

        fun requestConnectionInfo() {
            val m = manager ?: return
            val ch = channel ?: return
            try {
                m.requestConnectionInfo(ch) { info ->
                    if (info != null) {
                        lastGroupInfo = info
                        if (info.groupFormed && !groupFormed) {
                            appendLog(
                                "${stamp()} P2P 연결 정보: groupFormed=true isGroupOwner=${info.isGroupOwner} " +
                                    "owner=${info.groupOwnerAddress?.hostAddress ?: "-"}"
                            )
                        }
                        groupFormed = info.groupFormed
                    }
                }
            } catch (_: Exception) {
            }
        }

        /** 피어 목록을 기다린다. 안경 이름과 점수가 가장 높은 AVAILABLE 피어를 돌려준다. */
        fun waitForPeer(ssid: String, bleName: String, bleMac: String, timeoutMs: Long): WifiP2pDevice? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (GlassesWifi.cancelRequested) return null
                requestPeers()
                Thread.sleep(300L)
                val list = peers
                if (list.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    if (now - lastPeersLogAt > 3_000L) {
                        lastPeersLogAt = now
                        appendLog("${stamp()} P2P 피어 ${list.size}개: " + list.joinToString(", ") { "${it.deviceName}/${it.deviceAddress}(status=${it.status})" })
                    }
                    val pick = pickPeer(list, ssid, bleName, bleMac)
                    if (pick != null) return pick
                }
            }
            return null
        }

        private fun scorePeer(peer: WifiP2pDevice, ssid: String, bleName: String, bleMac: String): Int {
            val name = peer.deviceName.orEmpty().uppercase()
            if (name.isBlank()) return -1
            val macNoColon = bleMac.replace(":", "").uppercase()
            val ssidMac = ssid.substringAfterLast('_', "").uppercase()
            var score = -1
            if (ssid.isNotBlank() && name == ssid.uppercase()) score = maxOf(score, 100)
            if (ssidMac.length == 12 && name.contains(ssidMac)) score = maxOf(score, 100)
            if (macNoColon.length >= 8 && name.contains(macNoColon)) score = maxOf(score, 100)
            if (macNoColon.length >= 4 && name.endsWith("_" + macNoColon.takeLast(4))) score = maxOf(score, 95)
            if (bleName.isNotBlank() &&
                (name == bleName.uppercase() || name.endsWith("_" + bleName.uppercase().takeLast(4)))
            ) score = maxOf(score, 90)
            if (name.contains("HEYCYAN") || name.contains("CYAN") || name.startsWith("O_") || name.startsWith("Q_")) {
                score = maxOf(score, 80)
            }
            if (name.contains("W630") || name.contains("GLASS") || name.startsWith("AIM")) {
                score = maxOf(score, 75)
            }
            if (Regex("[A-F0-9]{12}").containsMatchIn(name)) score = maxOf(score, 30)
            return score
        }

        private fun pickPeer(list: List<WifiP2pDevice>, ssid: String, bleName: String, bleMac: String): WifiP2pDevice? {
            val scored = list.map { it to scorePeer(it, ssid, bleName, bleMac) }.filter { it.second > 0 }
            if (scored.isEmpty()) return null
            val best = scored.maxOf { it.second }
            val top = scored.filter { it.second >= best }.map { it.first }
            // 약한 이름(16진수만)이 여럿이면 엉뚱한 기기에 붙지 않게 기다린다.
            if (best < 70 && (top.size > 1 || list.size > 1)) return null
            return top.firstOrNull { it.status == WifiP2pDevice.AVAILABLE } ?: top.firstOrNull()
        }

        @Suppress("DEPRECATION")
        fun connect(peer: WifiP2pDevice, timeoutMs: Long): Boolean {
            val m = manager ?: return false
            val ch = channel ?: return false
            val sent = try {
                val config = WifiP2pConfig().apply {
                    deviceAddress = peer.deviceAddress
                    wps.setup = WpsInfo.PBC
                }
                m.connect(ch, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        appendLog("${stamp()} P2P: 연결 요청 전송 성공 (${peer.deviceName} / ${peer.deviceAddress})")
                    }

                    override fun onFailure(reason: Int) {
                        appendLog("${stamp()} P2P: 연결 요청 실패(${p2pReason(reason)})")
                    }
                })
                true
            } catch (e: Exception) {
                appendLog("${stamp()} P2P: connect 오류(${e.javaClass.simpleName} ${e.message ?: ""})")
                false
            }
            if (!sent) return false
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (GlassesWifi.cancelRequested) return false
                requestConnectionInfo()
                if (groupFormed) {
                    val info = lastGroupInfo
                    appendLog(
                        "${stamp()} P2P: 그룹 형성됨 (isGroupOwner=${info?.isGroupOwner} " +
                            "owner=${info?.groupOwnerAddress?.hostAddress ?: "-"})"
                    )
                    return true
                }
                Thread.sleep(300L)
            }
            appendLog("${stamp()} P2P: ${timeoutMs / 1000}초 안에 그룹이 형성되지 않음")
            return false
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
                    m.removeGroup(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            appendLog("${stamp()} P2P: 그룹 해제 완료")
                        }

                        override fun onFailure(reason: Int) {
                            // 그룹이 없을 때도 실패로 온다 — 기록만.
                            appendLog("${stamp()} P2P: 그룹 해제 결과(${p2pReason(reason)})")
                        }
                    })
                } catch (_: Exception) {
                }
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

        private fun p2pReason(reason: Int): String = when (reason) {
            WifiP2pManager.ERROR -> "ERROR"
            WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED"
            WifiP2pManager.BUSY -> "BUSY"
            WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS"
            else -> "$reason"
        }
    }

    // ---------------- 1-c) BLE Wi-Fi 정보(SSID·비번·IP) 요청 ----------------

    private fun requestWifiInfoViaBle(ctx: Context): WifiInfo? {
        var primary = GlassesManager.family
        if (primary.isBlank() || primary == GlassesManager.FAMILY_UNKNOWN) primary = GlassesManager.FAMILY_HEYCYAN
        val alternate = if (primary == GlassesManager.FAMILY_EYEVUE) GlassesManager.FAMILY_HEYCYAN else GlassesManager.FAMILY_EYEVUE
        for (fam in listOf(primary, alternate)) {
            if (cancelRequested) return null
            if (!GlassesManager.hasChannelForFamily(fam)) {
                appendLog("${stamp()} Wi-Fi 요청($fam): 명령 채널 없음 — 건너뜀")
                continue
            }
            if (fam != primary) GlassesManager.clearWifiInfo()
            if (!GlassesManager.requestWifiTransferFamily(ctx, fam)) {
                appendLog("${stamp()} Wi-Fi 요청($fam): 전송하지 못함")
                continue
            }
            appendLog("${stamp()} BLE Wi-Fi 요청 전송: $fam (${GlassesManager.lastTxHex})")
            val latch = CountDownLatch(1)
            val holder = arrayOfNulls<String>(3)
            val prevCallback = GlassesManager.onWifiInfo
            GlassesManager.onWifiInfo = { ssid, pass, ip ->
                holder[0] = ssid
                holder[1] = pass
                holder[2] = ip
                latch.countDown()
            }
            try {
                var waited = 0L
                while (waited < WIFI_INFO_WAIT_MS) {
                    if (cancelRequested) return null
                    if (latch.await(200, TimeUnit.MILLISECONDS)) break
                    waited += 200
                }
                // HeyCyan은 SSID 응답 뒤 IP 응답(dataType 3)이 따로 올 수 있어 잠시 더 받는다.
                if (latch.count == 0L) Thread.sleep(500)
            } finally {
                GlassesManager.onWifiInfo = prevCallback
            }
            val ssid = GlassesManager.wifiSsid.ifBlank { holder[0] ?: "" }
            val pass = GlassesManager.wifiPass.ifBlank { holder[1] ?: "" }
            val ip = GlassesManager.wifiIp.ifBlank { holder[2] ?: "" }
            if (ssid.isNotBlank()) return WifiInfo(ssid, pass, ip)
            appendLog("${stamp()} Wi-Fi 요청($fam) SSID 응답 없음 (${WIFI_INFO_WAIT_MS / 1000}초)")
        }
        return null
    }

    // ---------------- 2) 안경 Wi-Fi 연결 (WifiNetworkSpecifier + 재시도) ----------------

    private fun connectToWifiWithRetry(ctx: Context, ssid: String, pass: String): Network? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        // 안경 AP가 뜰 시간을 2초 주고 시작한다.
        appendLog("${stamp()} WifiNetworkSpecifier: 안경 AP 준비 2초 대기 후 연결 시도 (SSID=$ssid)")
        Thread.sleep(2_000L)
        var net = connectToWifi(ctx, ssid, pass)
        if (net == null && !cancelRequested) {
            appendLog("${stamp()} WifiNetworkSpecifier 실패 — 2초 뒤 한 번 더 시도")
            Thread.sleep(2_000L)
            net = connectToWifi(ctx, ssid, pass)
        }
        return net
    }

    private fun connectToWifi(ctx: Context, ssid: String, pass: String): Network? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivityManager = cm
        val specifier = try {
            val b = WifiNetworkSpecifier.Builder().setSsid(ssid)
            if (pass.isNotBlank()) b.setWpa2Passphrase(pass)
            b.build()
        } catch (e: Exception) {
            appendLog("${stamp()} WifiNetworkSpecifier 생성 실패: ${e.javaClass.simpleName} ${e.message ?: ""}")
            return null
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val latch = CountDownLatch(1)
        val result = arrayOfNulls<Network>(1)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                result[0] = network
                latch.countDown()
            }

            override fun onUnavailable() {
                latch.countDown()
            }

            override fun onLost(network: Network) {
                if (activeNetwork === network) {
                    wifiConnected = false
                    appendLog("${stamp()} 안경 Wi-Fi 연결이 끊겼어요")
                }
            }
        }
        networkCallback = cb
        try {
            cm.requestNetwork(request, cb, REQUEST_TIMEOUT_MS.toInt())
        } catch (e: SecurityException) {
            appendLog("${stamp()} Wi-Fi 권한이 필요해요 (${e.javaClass.simpleName} ${e.message ?: ""})")
            networkCallback = null
            return null
        } catch (e: Exception) {
            appendLog("${stamp()} requestNetwork 실패: ${e.javaClass.simpleName} ${e.message ?: ""}")
            networkCallback = null
            return null
        }
        val deadline = System.currentTimeMillis() + REQUEST_TIMEOUT_MS + 5_000L
        while (System.currentTimeMillis() < deadline) {
            if (cancelRequested) return null
            if (latch.await(200, TimeUnit.MILLISECONDS)) break
        }
        val net = result[0]
        if (net == null) {
            appendLog("${stamp()} WifiNetworkSpecifier 연결 실패 또는 시간 초과 (SSID=$ssid)")
            try {
                cm.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
            networkCallback = null
            return null
        }
        return net
    }

    private fun buildIpCandidates(cm: ConnectivityManager, network: Network?, ipFromBle: String): List<String> {
        val out = LinkedHashSet<String>()
        // 1순위: 안경이 BLE(0x73 0x08 / 0x41 dataType 3)로 알려 준 IP.
        if (ipFromBle.isNotBlank()) out.add(ipFromBle)
        if (GlassesManager.wifiIp.isNotBlank()) out.add(GlassesManager.wifiIp)
        // 휴대폰 자신의 인터페이스 주소(P2P 그룹 소유자 192.168.49.1 포함)는 안경 주소가 아니므로 제외한다.
        val ownIps = HashSet<String>()
        try {
            @Suppress("DEPRECATION")
            for (net in cm.allNetworks) {
                val lp = cm.getLinkProperties(net) ?: continue
                lp.linkAddresses.forEach { a -> a.address?.hostAddress?.let { ownIps.add(it) } }
            }
        } catch (_: Exception) {
        }
        if (network != null) {
            try {
                val lp = cm.getLinkProperties(network)
                lp?.routes?.forEach { r ->
                    if (r.isDefaultRoute) r.gateway?.hostAddress?.let { out.add(it) }
                }
                lp?.dnsServers?.forEach { it.hostAddress?.let { h -> if (isPrivateIp(h)) out.add(h) } }
            } catch (_: Exception) {
            }
        }
        // 연구 노트에 기록된 계열별 기본 IP 후보(안경 IP 알림을 못 받았을 때만 쓰임)
        out.add("192.168.169.1") // EyeVue AP 표준
        out.add("192.168.49.207") // HeyCyan P2P 사례
        out.add("192.168.6.1") // DPVR G6 핫스팟 사례
        out.add("192.168.1.254") // EyeVue 라이브 사례
        return out.filter { isPrivateIp(it) && it !in ownIps }.distinct()
    }

    fun isPrivateIp(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        return nums[0] == 10 ||
            (nums[0] == 192 && nums[1] == 168) ||
            (nums[0] == 172 && nums[1] in 16..31) ||
            (nums[0] == 169 && nums[1] == 254)
    }

    // ---------------- 3) 파일 목록 ----------------

    private fun fetchFileList(ips: List<String>, heycyanFirst: Boolean): Pair<List<GlassesFile>, String>? {
        val paths = if (heycyanFirst) {
            listOf("/files/media.config", "/?custom=1&cmd=3015", "/app/getfilelist")
        } else {
            listOf("/?custom=1&cmd=3015", "/app/getfilelist", "/files/media.config")
        }
        for (path in paths) {
            for (ip in ips) {
                if (cancelRequested) return null
                val url = "http://$ip$path"
                val res = httpGetText(url)
                if (res == null) {
                    continue // httpGetText가 실패 사유를 로그에 남긴다.
                }
                appendLog("${stamp()} GET $url → HTTP ${res.code} (${res.body.length}자)")
                if (res.code !in 200..299) continue
                val parsed = when {
                    path == "/?custom=1&cmd=3015" -> parseXmlList(res.body)
                    path == "/app/getfilelist" -> parseJsonList(res.body)
                    else -> parsePlainList(res.body)
                }
                if (parsed.isNotEmpty()) return parsed to "http://$ip$path"
                appendLog("${stamp()} 응답은 왔지만 파일이 없음: ${res.body.take(100).replace("\n", " ")}")
            }
        }
        return null
    }

    /** EyeVue 일반: XML <File><NAME>…</NAME><SIZE>…</SIZE><TIMECODE>…</TIMECODE></File> */
    private fun parseXmlList(body: String): List<GlassesFile> {
        val out = ArrayList<GlassesFile>()
        val src = "cmd3015"
        val blockRegex = Regex("<File[^>]*>(.*?)</File>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val blocks = blockRegex.findAll(body).map { it.groupValues[1] }.toList()
        if (blocks.isNotEmpty()) {
            for (b in blocks) {
                val name = tagValue(b, "NAME").ifBlank { tagValue(b, "Name") }
                if (name.isBlank()) continue
                val size = tagValue(b, "SIZE").toLongOrNull() ?: 0L
                val time = tagValue(b, "TIMECODE").ifBlank { tagValue(b, "TIME") }
                out.add(toGlassesFile(name, size, time, src))
            }
            return out
        }
        // <File> 껍데기 없이 <NAME>만 나열되는 경우
        val nameRegex = Regex("<NAME>(.*?)</NAME>", RegexOption.IGNORE_CASE)
        val names = nameRegex.findAll(body).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()
        if (names.isEmpty()) return out
        val sizes = Regex("<SIZE>(.*?)</SIZE>", RegexOption.IGNORE_CASE).findAll(body).map { it.groupValues[1].trim().toLongOrNull() ?: 0L }.toList()
        val times = Regex("<TIMECODE>(.*?)</TIMECODE>", RegexOption.IGNORE_CASE).findAll(body).map { it.groupValues[1].trim() }.toList()
        for (i in names.indices) {
            out.add(toGlassesFile(names[i], sizes.getOrElse(i) { 0L }, times.getOrElse(i) { "" }, src))
        }
        return out
    }

    private fun tagValue(block: String, tag: String): String =
        Regex("<$tag>(.*?)</$tag>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(block)?.groupValues?.get(1)?.trim().orEmpty()

    /** EyeVue T-시리즈: JSON info[].files[] (name, size, createtimestr) */
    private fun parseJsonList(body: String): List<GlassesFile> {
        val out = ArrayList<GlassesFile>()
        try {
            val root = JSONObject(body)
            collectJsonFiles(root, out)
        } catch (_: Exception) {
            try {
                val arr = JSONArray(body)
                for (i in 0 until arr.length()) collectJsonFilesValue(arr.opt(i), out)
            } catch (_: Exception) {
                return out
            }
        }
        return out
    }

    private fun collectJsonFiles(obj: JSONObject, out: MutableList<GlassesFile>) {
        // info[] 배열 안의 files[] 또는 바로 files[] 를 찾는다
        val info = obj.optJSONArray("info")
        if (info != null) {
            for (i in 0 until info.length()) collectJsonFilesValue(info.opt(i), out)
        }
        val objInfo = obj.optJSONObject("info")
        if (objInfo != null) collectJsonFilesValue(objInfo, out)
        val files = obj.optJSONArray("files")
        if (files != null) collectJsonFilesValue(files, out)
    }

    private fun collectJsonFilesValue(v: Any?, out: MutableList<GlassesFile>) {
        when (v) {
            is JSONArray -> {
                for (i in 0 until v.length()) {
                    val item = v.opt(i)
                    if (item is JSONObject) {
                        val name = item.optString("name", "").ifBlank { item.optString("filename", "") }
                        if (name.isNotBlank()) {
                            val size = item.optString("size", "0").toLongOrNull() ?: item.optLong("size", 0L)
                            val time = item.optString("createtimestr", "").ifBlank { item.optString("time", "") }
                            out.add(toGlassesFile(name, size, time, "getfilelist"))
                        } else {
                            collectJsonFiles(item, out)
                        }
                    }
                }
            }
            is JSONObject -> collectJsonFiles(v, out)
        }
    }

    /** HeyCyan: /files/media.config — 한 줄에 파일명 하나 */
    private fun parsePlainList(body: String): List<GlassesFile> {
        val out = ArrayList<GlassesFile>()
        for (raw in body.lineSequence()) {
            val line = raw.trim().trim('\u0000')
            if (line.isEmpty()) continue
            if (line.startsWith("#") || line.startsWith("[") || line.startsWith("{") || line.contains("=")) continue
            if (line.equals("media.config", ignoreCase = true)) continue
            val name = line.substringBefore(",").trim()
            if (name.isEmpty() || name.length > 200) continue
            out.add(toGlassesFile(name, 0L, "", "media.config"))
        }
        return out
    }

    private fun toGlassesFile(name: String, size: Long, timeRaw: String, source: String): GlassesFile {
        val cleanName = name.replace("\\", "/").trim().trimStart('/')
        return GlassesFile(
            name = cleanName,
            size = size,
            timeText = formatTimeText(timeRaw),
            isVideo = isVideoName(cleanName),
            source = source
        )
    }

    private fun isVideoName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("mp4", "mov", "avi", "mkv", "3gp", "webm", "m4v", "ts", "flv")
    }

    private fun formatTimeText(raw: String): String {
        if (raw.isBlank()) return "-"
        val digits = raw.trim()
        if (digits.all { it.isDigit() } && digits.length in 9..13) {
            val ms = if (digits.length >= 12) digits.toLong() else digits.toLong() * 1000L
            return try {
                SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA).format(Date(ms))
            } catch (_: Exception) {
                raw
            }
        }
        return raw
    }

    // ---------------- HTTP 공통 (P2P 네트워크 전용 연결 + User-Agent) ----------------

    /**
     * HTTP 연결을 연다.
     *  · P2P/안경 네트워크(activeNetwork)가 있으면 그 네트워크에만 묶인 연결을 쓴다(Network.openConnection).
     *    → 프로세스 전체 라우팅을 바꾸지 않아 Gemini Live(호출어) WebSocket이 끊기지 않는다.
     *  · forceProcessBind=true면 URL.openConnection()을 쓴다(호출 쪽이 잠깐 bindProcessToNetwork를 걸어 둔 상태).
     *  · User-Agent: okhttp/4.9.2 필수 — 없으면 안경 /files/media.config가 400을 돌려준다.
     */
    private fun openHttp(url: String, forceProcessBind: Boolean): HttpURLConnection {
        val net = if (forceProcessBind) null else activeNetwork
        val raw = if (net != null) net.openConnection(URL(url)) else URL(url).openConnection()
        return (raw as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Connection", "close")
        }
    }

    private fun doHttpGet(url: String, forceProcessBind: Boolean): HttpText? {
        var conn: HttpURLConnection? = null
        lastHttpConnectError = false
        return try {
            conn = openHttp(url, forceProcessBind)
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            HttpText(code, String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            lastHttpConnectError = true
            appendLog("${stamp()} HTTP 오류 $url → ${e.javaClass.simpleName}${e.message?.let { ": ${it.take(60)}" } ?: ""}")
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun httpGetText(url: String): HttpText? {
        if (transportText == TRANSPORT_P2P && p2pNetwork != null) {
            // 1차: P2P 네트워크에만 묶인 연결.
            val viaNet = doHttpGet(url, forceProcessBind = false)
            if (viaNet != null) return viaNet
            // 연결 예외면 잠깐 프로세스를 P2P 네트워크에 묶어 한 번 더(삼성 멀티네트워크 대비).
            val cm = connectivityManager
            if (lastHttpConnectError && cm != null) {
                val bound = try {
                    cm.bindProcessToNetwork(p2pNetwork)
                } catch (_: Exception) {
                    false
                }
                appendLog("${stamp()} P2P 라우팅 재시도: bindProcessToNetwork=$bound")
                try {
                    val viaBind = doHttpGet(url, forceProcessBind = true)
                    if (viaBind != null) return viaBind
                } finally {
                    try {
                        cm.bindProcessToNetwork(null)
                    } catch (_: Exception) {
                    }
                }
            }
            appendLog("${stamp()} GET $url → 연결 실패")
            return null
        }
        val res = doHttpGet(url, forceProcessBind = false)
        if (res == null) appendLog("${stamp()} GET $url → 연결 실패")
        return res
    }

    // ---------------- 4) 다운로드 ----------------

    /** 선택한 파일들을 받아 저장한다. 끝나면 Wi-Fi를 해지하고 원래 네트워크로 복귀. */
    fun downloadFiles(context: Context, list: List<GlassesFile>) {
        if (stage == "downloading" || list.isEmpty()) return
        if (activeNetwork == null) {
            downloadText = "안경 Wi-Fi 연결이 끊겨 있어 다시 가져와 주세요"
            return
        }
        val ctx = context.applicationContext
        appContext = ctx
        cancelRequested = false
        stage = "downloading"
        busy = true
        downloadText = "다운로드 준비 중…"
        downloadThread = Thread({ doDownload(ctx, list) }, "pikra-wifi-download").apply { start() }
    }

    private fun doDownload(ctx: Context, list: List<GlassesFile>) {
        var ok = 0
        val failed = ArrayList<String>()
        var totalBytes = 0L
        val total = list.size
        try {
            for ((idx, f) in list.withIndex()) {
                if (cancelRequested) break
                downloadText = "다운로드 ${idx + 1}/$total · ${f.name.substringAfterLast('/')}"
                val bytes = downloadOne(ctx, f)
                if (bytes != null) {
                    ok++
                    totalBytes += bytes
                    appendLog("${stamp()} 저장 완료: ${f.name} (${bytes}B → ${if (f.isVideo) "Movies" else "Pictures"}/자비스 안경)")
                } else {
                    failed.add(f.name)
                }
            }
        } catch (e: Exception) {
            appendLog("${stamp()} 다운로드 예외: ${e.javaClass.simpleName} ${e.message ?: ""}")
        } finally {
            if (cancelRequested) {
                downloadText = "다운로드를 중지했어요 (저장 $ok/${total}개)"
            } else {
                downloadText = buildString {
                    append("저장 완료: $ok/${total}개")
                    if (totalBytes > 0) append(" (${formatSize(totalBytes)})")
                    if (failed.isNotEmpty()) append(" · 실패 ${failed.size}개: ${failed.joinToString(", ") { it.substringAfterLast('/') }.take(80)}")
                }
            }
            selectedDownloadedText = if (ok > 0) "Pictures/자비스 안경 · Movies/자비스 안경에 저장했어요" else ""
            stage = "done"
            busy = false
            // 다 받으면 Wi-Fi 연결 해지하고 폰 원래 네트워크로 복귀
            releaseNetwork()
        }
    }

    private fun downloadOne(ctx: Context, f: GlassesFile): Long? {
        val paths = downloadPathCandidates(f)
        for (ip in baseIps) {
            for (path in paths) {
                if (cancelRequested) return null
                val url = buildUrl(ip, path)
                val saved = tryDownloadOnce(ctx, f, url, forceProcessBind = false)
                if (saved != null) return saved
                if (cancelRequested) return null
                // P2P에서 연결 단계 예외였을 때만 잠깐 프로세스 바인딩으로 한 번 더 시도
                if (transportText == TRANSPORT_P2P && lastHttpConnectError && p2pNetwork != null && connectivityManager != null) {
                    val cm = connectivityManager!!
                    val bound = try {
                        cm.bindProcessToNetwork(p2pNetwork)
                    } catch (_: Exception) {
                        false
                    }
                    appendLog("${stamp()} P2P 프로세스 바인딩 재시도(bind=$bound): $url")
                    val retrySaved = try {
                        tryDownloadOnce(ctx, f, url, forceProcessBind = true)
                    } finally {
                        try {
                            cm.bindProcessToNetwork(null)
                        } catch (_: Exception) {
                        }
                    }
                    if (retrySaved != null) return retrySaved
                }
            }
        }
        return null
    }

    private fun tryDownloadOnce(ctx: Context, f: GlassesFile, url: String, forceProcessBind: Boolean): Long? {
        var conn: HttpURLConnection? = null
        lastHttpConnectError = false
        return try {
            conn = openHttp(url, forceProcessBind)
            val code = conn.responseCode
            if (code !in 200..299) {
                appendLog("${stamp()} GET $url → HTTP $code")
                return null
            }
            saveStreamToGallery(ctx, f, conn.inputStream)
        } catch (e: Exception) {
            lastHttpConnectError = true
            appendLog("${stamp()} GET $url → ${e.javaClass.simpleName}${e.message?.let { ": ${it.take(50)}" } ?: ""}")
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun downloadPathCandidates(f: GlassesFile): List<String> {
        val n = f.name.trimStart('/')
        val list = ArrayList<String>()
        when (f.source) {
            "cmd3015" -> {
                if (n.startsWith("DCIM/", ignoreCase = true)) list.add("/$n")
                else list.add("/DCIM/100HUNTI/$n")
                list.add("/$n")
            }
            "media.config" -> {
                list.add("/files/$n")
                list.add("/$n")
            }
            else -> {
                list.add("/$n")
                list.add("/DCIM/100HUNTI/$n")
                list.add("/files/$n")
            }
        }
        return list.distinct()
    }

    private fun buildUrl(ip: String, path: String): String {
        val enc = path.split("/").joinToString("/") { seg ->
            if (seg.isEmpty()) "" else Uri.encode(seg)
        }
        return "http://$ip" + (if (enc.startsWith("/")) enc else "/$enc")
    }

    private fun mimeOf(f: GlassesFile): String {
        val ext = f.name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "mkv" -> "video/x-matroska"
            "3gp" -> "video/3gpp"
            "webm" -> "video/webm"
            else -> if (f.isVideo) "video/mp4" else "image/jpeg"
        }
    }

    private fun galleryDisplayName(f: GlassesFile): String =
        f.name.substringAfterLast('/').ifBlank { "media_${System.currentTimeMillis()}" }

    private fun saveStreamToGallery(ctx: Context, f: GlassesFile, input: InputStream): Long? {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = if (f.isVideo) {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val relative = (if (f.isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/자비스 안경"
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, galleryDisplayName(f))
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(f))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(collection, values) ?: run {
                    appendLog("${stamp()} MediaStore 등록 실패: ${f.name}")
                    return null
                }
                try {
                    var total = 0L
                    val out = ctx.contentResolver.openOutputStream(uri) ?: throw java.io.IOException("출력 스트림 없음")
                    out.use { o ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            total += n
                        }
                        o.flush()
                    }
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    ctx.contentResolver.update(uri, done, null, null)
                    return total
                } catch (e: Exception) {
                    try {
                        ctx.contentResolver.delete(uri, null, null)
                    } catch (_: Exception) {
                    }
                    appendLog("${stamp()} 저장 실패 ${f.name}: ${e.javaClass.simpleName} ${e.message ?: ""}")
                    return null
                }
            } else {
                // Android 9 이하: 앱 전용 외부 폴더에 저장(권한 불필요)
                val base = ctx.getExternalFilesDir(if (f.isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) ?: ctx.filesDir
                val dir = File(base, "자비스 안경").apply { mkdirs() }
                val file = File(dir, galleryDisplayName(f))
                var total = 0L
                FileOutputStream(file).use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        total += n
                    }
                }
                return total
            }
        } catch (e: Exception) {
            appendLog("${stamp()} 저장 실패 ${f.name}: ${e.javaClass.simpleName} ${e.message ?: ""}")
            return null
        } finally {
            try {
                input.close()
            } catch (_: Exception) {
            }
        }
    }

    fun formatSize(bytes: Long): String = when {
        bytes <= 0L -> "-"
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1fKB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.US, "%.2fGB", bytes / (1024.0 * 1024 * 1024))
    }
}
