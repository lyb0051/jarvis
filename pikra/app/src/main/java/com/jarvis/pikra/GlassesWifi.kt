package com.jarvis.pikra

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.WpsInfo
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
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
        val source: String,
        /** 파일명(20261224232554043.jpg → 2026-12-24 23:25:54.043)에서 뽑은 촬영 시각(ms). 모르면 0. */
        val capturedAt: Long = 0L,
        /** photo / video / audio — 확장자 기준. opus 같은 녹음도 사진이 아니라 '소리'로 표시한다. */
        val kind: String = "photo"
    ) {
        val isAudio: Boolean get() = kind == "audio"
        val isPhoto: Boolean get() = kind == "photo"
        /** 짧은 촬영 일시 라벨 — 같은 해 "12/24 23:25", 다른 해 "25.12.24 23:25", 모르면 timeText 또는 "날짜 없음". */
        fun shortLabel(now: Long = System.currentTimeMillis()): String {
            if (capturedAt > 0L) {
                return try {
                    val cal = Calendar.getInstance().apply { timeInMillis = capturedAt }
                    val nowCal = Calendar.getInstance().apply { timeInMillis = now }
                    val md = SimpleDateFormat("M/d HH:mm", Locale.KOREA).format(Date(capturedAt))
                    if (cal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)) md
                    else SimpleDateFormat("yy.M.d HH:mm", Locale.KOREA).format(Date(capturedAt))
                } catch (_: Exception) {
                    "날짜 없음"
                }
            }
            val t = timeText.trim()
            return if (t.isBlank() || t == "-") "날짜 없음" else t
        }
        fun kindLabel(): String = when (kind) {
            "video" -> "동영상"
            "audio" -> "소리"
            else -> "사진"
        }
    }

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

    /** 최근 다운로드 결과(자동 동기화 결과 보고용). */
    @Volatile var lastDownloadOk: Int = 0
    @Volatile var lastDownloadTotal: Int = 0
    @Volatile var lastDownloadFailed: Int = 0
    /** 최근 다운로드에서 안경에 삭제 요청(0x39)한 파일 이름들 — 실제 삭제 확인에 쓴다. */
    @Volatile var lastDeletedNames: List<String> = emptyList()

    /** 마지막으로 목록을 갱신한 시각(ms). */
    @Volatile var lastFilesAt: Long = 0L

    /** 최근에 찍었거나 목록에서 본 최신 사진 파일명(파일명 캐시 — "방금 찍은 사진 삭제"가 Wi-Fi 없이도 사용). */
    @Volatile private var lastCapturedName: String = ""

    /** 지금 쓰는 연결 방식: "Wi-Fi Direct(P2P)" / "WifiNetworkSpecifier(안경 AP)" / "" */
    @Volatile var transportText: String = ""

    /** 목록 응답이 실제로 온 안경 IP — 다운로드는 이 IP로만 보낸다. */
    @Volatile private var verifiedIp: String = ""
    /** 마지막으로 받은 Wi-Fi 정보(재연결 때 SSID·비번을 다시 받지 못해도 쓸 수 있게). */
    @Volatile private var lastWifiInfo: WifiInfo? = null
    /** 진단 로그용: P2P 그룹·네트워크 상태 한 줄. */
    @Volatile var linkStateText: String = ""
    /** onLost로 P2P 네트워크가 사라진 것을 봤는지. */
    @Volatile private var p2pLost: Boolean = false
    @Volatile private var p2pMonitor: ConnectivityManager.NetworkCallback? = null

    // ---- 썸네일(앨범 격자) ----
    /** 썸네일 캐시 버전 — 바뀌면 화면이 격자를 다시 그린다. */
    @Volatile var thumbVersion: Int = 0
    @Volatile var thumbBusy: Boolean = false
    @Volatile var thumbText: String = ""
    private val thumbs = ConcurrentHashMap<String, Bitmap>()
    private val thumbFailures = ConcurrentHashMap<String, Boolean>()
    @Volatile private var thumbThread: Thread? = null

    private const val WIFI_INFO_WAIT_MS = 8_000L
    private const val REQUEST_TIMEOUT_MS = 25_000L
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 15_000

    /** 안경 HTTP 서버는 User-Agent가 없으면 /files/media.config에 400을 돌려준다(PCAP 확인). */
    private const val USER_AGENT = "okhttp/4.9.2"

    /** 썸네일용으로 받는 사진 원본 크기 상한(넘으면 건너뜀). */
    private const val MAX_THUMB_SOURCE_BYTES = 12L * 1024 * 1024

    /** P2P 피어 검색/그룹 형성 대기. */
    private const val P2P_PEER_TIMEOUT_MS = 14_000L
    private const val P2P_PEER_RETRY_TIMEOUT_MS = 12_000L
    private const val P2P_GROUP_TIMEOUT_MS = 20_000L
    private const val P2P_IP_WAIT_MS = 15_000L
    /** 다운로드 전 재연결 때는 조금 짧게 기다린다(이전에 한 번 붙었던 안경). */
    private const val P2P_RECONNECT_PEER_TIMEOUT_MS = 10_000L
    private const val P2P_RECONNECT_PEER_RETRY_TIMEOUT_MS = 8_000L

    private const val TRANSPORT_P2P = "Wi-Fi Direct(P2P)"
    private const val TRANSPORT_AP = "WifiNetworkSpecifier(안경 AP)"

    /** 목록만 받아 둔 뒤(ready) 아무 작업이 없을 때 P2P/안경 Wi-Fi를 자동 해제하는 시간(ms) — 배터리 보호. */
    private const val IDLE_RELEASE_MS = 60_000L

    /** 추측(게이트웨이·DNS·하드코딩) 후보 IP용 짧은 연결 타임아웃 — 안경이 아니면 빨리 포기한다(2026-12-26 22:30 실기). */
    private const val FALLBACK_CONNECT_TIMEOUT_MS = 1_200

    /** 안경 서버가 HTTP 500 등으로 응답했을 때 목록을 한 번 더 물어보기 전 대기(촬영 중 일시 상태 대비). */
    private const val LIST_RETRY_GAP_MS = 700L

    /** HeyCyan인데 P2P 그룹조차 못 만들었을 때 일반 AP(WifiNetworkSpecifier)를 짧게 한 번만 시도한다. */
    private const val AP_SHORT_TIMEOUT_MS = 8_000L

    /** 안경 Wi-Fi 작업 소유자 표시 — 사진 설명·삭제(PikraVision)와 자동 동기화(PikraAutoSync)가 겹치지 않게 한다. */
    @Volatile private var jobOwner: String? = null

    @Synchronized
    fun claimJob(owner: String): Boolean {
        if (jobOwner != null) return false
        jobOwner = owner
        return true
    }

    @Synchronized
    fun releaseJob(owner: String) {
        if (jobOwner == owner) jobOwner = null
    }

    private val idleHandler = Handler(Looper.getMainLooper())
    private val idleReleaseRunnable = Runnable {
        if (busy || stage == "downloading" || stage == "listing" || thumbBusy) return@Runnable
        appendLog("${stamp()} 60초 유휴 — Wi-Fi Direct(P2P) 연결 자동 해제")
        releaseNetwork()
        if (stage == "ready") statusText = "안경 Wi-Fi 연결을 정리했어요 — 받기를 누르면 다시 연결해요"
    }

    /** 목록을 받은 뒤 60초 동안 아무 작업이 없으면 연결을 해제한다. 새 작업이 시작되면 [cancelIdleRelease]. */
    private fun scheduleIdleRelease() {
        idleHandler.removeCallbacks(idleReleaseRunnable)
        idleHandler.postDelayed(idleReleaseRunnable, IDLE_RELEASE_MS)
    }

    private fun cancelIdleRelease() {
        idleHandler.removeCallbacks(idleReleaseRunnable)
    }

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
        cancelIdleRelease()
        cancelRequested = false
        files = emptyList()
        filesVersion++
        listPath = ""
        downloadText = ""
        selectedDownloadedText = ""
        lastError = ""
        bleReportedIp = ""
        transportText = ""
        verifiedIp = ""
        linkStateText = ""
        p2pLost = false
        thumbText = ""
        stage = "requesting"
        statusText = "안경 Wi-Fi 정보를 요청하는 중…"
        busy = true
        fetchThread = Thread({ doFetch(ctx) }, "pikra-wifi-fetch").apply { start() }
    }

    /** 진행 중인 가져오기/다운로드 중지 + Wi-Fi 해지. */
    fun cancelAll(context: Context? = null) {
        cancelRequested = true
        thumbBusy = false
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
        cancelIdleRelease()
        val cm = connectivityManager ?: appContext?.let {
            try {
                it.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            } catch (_: Exception) {
                null
            }
        }
        unregisterP2pMonitor(cm)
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
        verifiedIp = ""
        p2pLost = false
        linkStateText = "해지됨"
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
                lastWifiInfo = info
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
                // P2P 그룹·네트워크까지 붙었는지 — 아래 정리에서 지워지기 전에 기억한다.
                val p2pLinkWasUp = p2pNetwork != null || transportText == TRANSPORT_P2P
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
                verifiedIp = ""
                linkStateText = ""
                if (info == null) {
                    fail("안경 Wi-Fi에 연결하지 못했어요 (Wi-Fi Direct·일반 모두 실패)")
                    return
                }
                if (p2pLinkWasUp) {
                    // 2026-12-26 22:31 실기: P2P 그룹(안경 IP 192.168.49.28)은 붙어 HTTP 응답(500)까지 받았는데
                    // 목록만 실패하자 일반 AP(WifiNetworkSpecifier)로 내려가 2회×27초를 버리고 최종 실패했다.
                    // HeyCyan(W630)은 같은 SSID가 일반 AP로 잡히지 않아 이 경로가 성공한 적이 없다 — 바로 끝낸다.
                    appendLog("${stamp()} P2P 그룹은 잡혔지만 목록 실패 — WifiNetworkSpecifier(안경 AP) 경로는 건너뜀")
                    fail("안경 Wi-Fi 목록을 받지 못했어요 (P2P 연결됨 · 목록 실패)")
                    return
                }
            }

            // ---- 기존 경로: WifiNetworkSpecifier(안경 AP, EyeVue 등) + 준비 대기 + 재시도 ----
            //  · EyeVue(AP가 유일한 경로): 지금까지처럼 2회 × 25초(+5초 여유).
            //  · HeyCyan인데 P2P 연결 자체가 안 된 경우: 8초 한 번만(일반 AP가 없을 가능성이 커서 오래 기다리지 않는다).
            transportText = TRANSPORT_AP
            stage = "connecting"
            statusText = "안경 Wi-Fi에 연결하는 중… (${info!!.ssid})"
            val apAttempts = if (connector != null) 1 else 2
            val apTimeoutMs = if (connector != null) AP_SHORT_TIMEOUT_MS else REQUEST_TIMEOUT_MS
            val network = connectToWifiWithRetry(ctx, info.ssid, info.pass, apAttempts, apTimeoutMs)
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
            verifiedIp = endpoint.removePrefix("http://").substringBefore("/")
            if (verifiedIp.isNotBlank()) baseIps = listOf(verifiedIp) + baseIps.filter { it != verifiedIp }
            files = parsed
            filesVersion++
            listPath = endpoint
            statusText = "파일 ${parsed.size}개를 찾았어요 — 받을 파일을 골라 주세요"
            stage = "ready"
            busy = false
            appendLog("${stamp()} 목록 ${parsed.size}개 (경로 $endpoint · $TRANSPORT_AP · 안경 IP=${verifiedIp.ifBlank { "-" }})")
        } catch (e: Exception) {
            fail("가져오기 실패: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
        } finally {
            GlassesManager.onWifiIp = null
            if (stage != "ready" && stage != "downloading") {
                busy = false
                // 실패·취소·오류로 끝나면 P2P/안경 Wi-Fi를 즉시 해제한다(2026-12-26: 13:55에 연 P2P가 15:05까지 70분 켜져 있던 배터리 누수 수정).
                if (activeNetwork != null || p2pNetwork != null || p2pConnector != null || wifiConnected || networkCallback != null) {
                    appendLog("${stamp()} 가져오기 종료(성공 아님 · stage=$stage) — Wi-Fi 연결 즉시 해제")
                    releaseNetwork()
                }
            } else if (stage == "ready") {
                // 목록만 받아 둔 상태 — 60초 유휴 타이머로 자동 해제한다.
                scheduleIdleRelease()
            }
        }
    }

    // ---------------- 1-b) HeyCyan Wi-Fi Direct(P2P) 경로 ----------------

    /**
     * Wi-Fi Direct(P2P)로 안경 그룹에 붙어 파일 목록을 받는다.
     * 성공하면 files/status/stage를 채우고 true. 실패하면 false(호출 쪽이 WifiNetworkSpecifier로 내려간다).
     */
    private fun runP2pFlow(
        ctx: Context,
        connector: P2pConnector,
        info: WifiInfo?,
        earlyIp: String,
        forDownload: Boolean = false,
        peerTimeoutMs: Long = P2P_PEER_TIMEOUT_MS,
        peerRetryTimeoutMs: Long = P2P_PEER_RETRY_TIMEOUT_MS
    ): Boolean {
        val ssid = info?.ssid.orEmpty()
        val bleName = GlassesManager.activeName.ifBlank { GlassesManager.savedName }
        val bleMac = GlassesManager.activeMac.ifBlank { GlassesManager.savedMac }

        stage = "connecting"
        statusText = "Wi-Fi Direct로 안경을 찾는 중…"
        appendLog("${stamp()} P2P: 안경 피어 검색 대기 (${peerTimeoutMs / 1000}초) · 단서 SSID=${ssid.ifBlank { "-" }} 이름=${bleName.ifBlank { "-" }} MAC=${bleMac.ifBlank { "-" }}")
        var peer = connector.waitForPeer(ssid, bleName, bleMac, peerTimeoutMs)
        if (peer == null && !cancelRequested) {
            // 첫 검색에 못 찾으면 안경 P2P를 한 번 재설정(0x41 02 01 0F)하고 검색을 다시 켠다. (전송 중에는 안 보낸다)
            appendLog("${stamp()} P2P: 피어를 못 찾음 — 안경 P2P 재설정(0x41 02 01 0F) 후 한 번 더 검색")
            try {
                GlassesManager.sendP2pReset(ctx)
            } catch (_: Exception) {
            }
            Thread.sleep(1_200L)
            connector.discover()
            peer = connector.waitForPeer(ssid, bleName, bleMac, peerRetryTimeoutMs)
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
        val caps = try {
            cm.getNetworkCapabilities(net)
        } catch (_: Exception) {
            null
        }
        val transports = buildList {
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("WIFI")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
            if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true) add("INTERNET")
        }
        appendLog(
            "${stamp()} P2P 네트워크 선택: netId=$net if=${lp?.interfaceName ?: "-"} " +
                "addrs=${lp?.linkAddresses?.mapNotNull { it.address?.hostAddress } ?: emptyList<String>()} " +
                "caps=${transports.ifEmpty { listOf("없음") }} · 그룹형성=${connector.isGroupFormed()}"
        )
        linkStateText = "netId=$net · if=${lp?.interfaceName ?: "-"} · 그룹형성=${connector.isGroupFormed()}"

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
        p2pLost = false
        wifiNetworkName = ssid.ifBlank { "Wi-Fi Direct" }
        transportText = TRANSPORT_P2P
        val ips = buildIpCandidates(cm, net, glassesIp)
        baseIps = ips
        registerP2pMonitor(cm, net)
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
        verifiedIp = endpoint.removePrefix("http://").substringBefore("/")
        if (verifiedIp.isNotBlank()) {
            baseIps = listOf(verifiedIp) + baseIps.filter { it != verifiedIp }
            linkStateText = "netId=$net · if=${lp?.interfaceName ?: "-"} · 안경 IP=$verifiedIp · 그룹형성=${connector.isGroupFormed()}"
        }
        files = parsed
        filesVersion++
        listPath = endpoint
        statusText = "파일 ${parsed.size}개를 찾았어요 — 받을 파일을 골라 주세요"
        appendLog("${stamp()} 목록 ${parsed.size}개 (경로 $endpoint · $TRANSPORT_P2P · 안경 IP=${verifiedIp.ifBlank { "-" }})")
        if (!forDownload) {
            stage = "ready"
            busy = false
        }
        return true
    }

    // ---------------- 1-b-2) P2P 연결 상태 확인·재연결 (2026-12-26 실기: 목록 뒤 다운로드 시점에 netId 111 사라짐) ----------------

    /**
     * 2026-12-26 11:45 실기: `/files/media.config` 목록(42개)은 192.168.49.28로 성공했는데, 사용자가 파일을 고르는
     * 사이에 P2P 그룹(netId 111)이 사라져 다운로드의 모든 요청이 `Binding socket to network 111 failed: ENONET`이 됐다.
     * 그래서 다운로드·썸네일 전에 지금의 네트워크가 살아 있는지 확인하고(NetworkCapabilities/LinkProperties + 포트 80 TCP 확인),
     * 끊겼으면 그 시점에 BLE 전송 요청 → 피어 검색 → 그룹 → 0x73 08 IP → 목록 순서로 다시 연결한다.
     */
    private fun tcpProbe(net: Network, ip: String, port: Int, timeoutMs: Int): Boolean {
        if (ip.isBlank()) return false
        return try {
            val s = net.socketFactory.createSocket()
            try {
                s.connect(InetSocketAddress(ip, port), timeoutMs)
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

    /** 지금 P2P/안경 네트워크가 살아 있는지 — (살아 있음, 설명). 설명은 [Wi-Fi 로그]와 진단에 남는다. */
    private fun linkStatus(): Pair<Boolean, String> {
        val cm = connectivityManager
            ?: return false to "ConnectivityManager 없음"
        val net = p2pNetwork ?: activeNetwork ?: return false to "네트워크 없음(해지됨)"
        val caps = try {
            cm.getNetworkCapabilities(net)
        } catch (_: Exception) {
            null
        }
        @Suppress("DEPRECATION")
        val lp = try {
            cm.getLinkProperties(net)
        } catch (_: Exception) {
            null
        }
        val iface = lp?.interfaceName ?: "-"
        val addrs = lp?.linkAddresses?.mapNotNull { it.address?.hostAddress } ?: emptyList()
        if (caps == null || lp == null) {
            return false to "netId=$net 사라짐(ENONET 확인) · if=$iface · p2pLost=$p2pLost"
        }
        val ip = verifiedIp.ifBlank { baseIps.firstOrNull().orEmpty() }
        val probe = if (ip.isBlank()) false else tcpProbe(net, ip, 80, 1_500)
        return probe to "netId=$net · if=$iface addrs=$addrs · 그룹형성=${p2pConnector?.isGroupFormed() ?: "-"} · TCP $ip:80 ${if (probe) "응답" else "무응답"}"
    }

    private fun registerP2pMonitor(cm: ConnectivityManager, net: Network) {
        unregisterP2pMonitor(cm)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                if (network == p2pNetwork) {
                    p2pLost = true
                    wifiConnected = false
                    appendLog("${stamp()} P2P 네트워크 사라짐(netId=$network) — 받기를 누르면 그 시점에 다시 연결합니다")
                    linkStateText = "netId=$network 사라짐(onLost)"
                    if (stage == "ready") statusText = "안경 Wi-Fi 연결이 끊겼어요 — 받기를 누르면 다시 연결해요"
                }
            }
        }
        p2pMonitor = cb
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, cb)
        } catch (e: Exception) {
            appendLog("${stamp()} P2P 네트워크 감시 등록 실패: ${e.javaClass.simpleName}")
            p2pMonitor = null
        }
    }

    private fun unregisterP2pMonitor(cm: ConnectivityManager?) {
        val cb = p2pMonitor ?: return
        p2pMonitor = null
        try {
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    /**
     * 다운로드·썸네일 전에 호출: 연결이 살아 있으면 true, 끊겼으면 **그 시점에** 다시 연결한 뒤 true.
     * 실패하면 false(호출 쪽이 결과 문구를 채운다).
     */
    private fun ensureLinkBeforeTransfer(ctx: Context): Boolean {
        val (alive, detail) = linkStatus()
        appendLog("${stamp()} 전송 전 연결 확인: ${if (alive) "살아 있음" else "끊김"} · $detail")
        if (alive) return true
        appendLog("${stamp()} 안경 Wi-Fi가 끊겨 있어 이 시점에 다시 연결합니다 (방식=${transportText.ifBlank { "-" }})")
        return reconnectForTransfer(ctx)
    }

    private fun reconnectForTransfer(ctx: Context): Boolean {
        if (GlassesManager.connectionState != "connected") {
            appendLog("${stamp()} 재연결 불가: 안경 BLE가 연결돼 있지 않음")
            return false
        }
        statusText = "안경 Wi-Fi에 다시 연결하는 중…"
        // 죽은 연결 흔적 정리
        unregisterP2pMonitor(connectivityManager)
        val old = p2pConnector
        p2pConnector = null
        try {
            old?.stop()
        } catch (_: Exception) {
        }
        if (old != null) {
            // removeGroup 이 비동기라 새 검색을 시작하기 전에 잠깐 쉰다.
            try {
                Thread.sleep(500L)
            } catch (_: Exception) {
            }
        }
        p2pNetwork = null
        activeNetwork = null
        wifiConnected = false
        verifiedIp = ""
        baseIps = emptyList()
        p2pLost = false

        if (transportText == TRANSPORT_AP) {
            val info = lastWifiInfo
            if (info == null || info.ssid.isBlank()) {
                appendLog("${stamp()} 재연결 실패: 저장된 SSID 없음")
                return false
            }
            val net = connectToWifiWithRetry(ctx, info.ssid, info.pass)
            if (net == null) {
                appendLog("${stamp()} 재연결 실패: WifiNetworkSpecifier 연결 실패")
                return false
            }
            activeNetwork = net
            wifiConnected = true
            wifiNetworkName = info.ssid
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm
            try {
                cm.bindProcessToNetwork(net)
            } catch (_: Exception) {
            }
            val ips = buildIpCandidates(cm, net, info.ip.ifBlank { bleReportedIp })
            baseIps = ips
            val found = fetchFileList(ips, heycyanFirst = false)
            if (found == null) {
                appendLog("${stamp()} 재연결 실패: 다시 연결했지만 목록을 받지 못함")
                return false
            }
            verifiedIp = found.second.removePrefix("http://").substringBefore("/")
            files = found.first
            filesVersion++
            listPath = found.second
            linkStateText = "AP 재연결 · 안경 IP=$verifiedIp"
            appendLog("${stamp()} 재연결 성공(AP): 안경 IP=$verifiedIp · 파일 ${found.first.size}개")
            return true
        }

        // HeyCyan: BLE로 전송 모드를 다시 켜고 Wi-Fi Direct를 새로 맺는다.
        bleReportedIp = ""
        GlassesManager.clearWifiInfo()
        GlassesManager.onWifiIp = { ip ->
            bleReportedIp = ip
            appendLog("${stamp()} BLE 안경 IP 알림 수신(0x73 08): $ip")
        }
        try {
            val connector = P2pConnector(ctx)
            if (!connector.start()) {
                appendLog("${stamp()} 재연결 실패: P2P 채널을 열지 못함")
                return false
            }
            p2pConnector = connector
            connector.discover()
            val info = requestWifiInfoViaBle(ctx) ?: lastWifiInfo
            if (info == null) {
                appendLog("${stamp()} 재연결 실패: 안경 Wi-Fi 정보를 받지 못함")
                return false
            }
            lastWifiInfo = info
            val earlyIp = bleReportedIp.ifBlank { GlassesManager.wifiIp }.ifBlank { info.ip }
            val ok = runP2pFlow(
                ctx, connector, info, earlyIp,
                forDownload = true,
                peerTimeoutMs = P2P_RECONNECT_PEER_TIMEOUT_MS,
                peerRetryTimeoutMs = P2P_RECONNECT_PEER_RETRY_TIMEOUT_MS
            )
            if (cancelRequested) return true
            if (!ok) {
                appendLog("${stamp()} 재연결 실패: Wi-Fi Direct 연결/목록 실패")
                return false
            }
            appendLog("${stamp()} 재연결 성공(P2P): 안경 IP=$verifiedIp")
            return true
        } catch (e: Exception) {
            appendLog("${stamp()} 재연결 예외: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
            return false
        } finally {
            GlassesManager.onWifiIp = null
        }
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

        fun isGroupFormed(): Boolean = groupFormed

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

        /** removeGroup 이 BUSY 면 짧게 재시도해서 P2P 그룹을 확실히 닫는다(배터리 누수 방지). */
        private fun removeGroupWithRetry(m: WifiP2pManager, ch: WifiP2pManager.Channel, attempt: Int) {
            try {
                m.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        appendLog("${stamp()} P2P: 그룹 해제 완료")
                    }

                    override fun onFailure(reason: Int) {
                        if (reason == WifiP2pManager.BUSY && attempt < 3) {
                            appendLog("${stamp()} P2P: 그룹 해제 BUSY — ${300 * (attempt + 1)}ms 뒤 재시도(${attempt + 1}/3)")
                            Handler(Looper.getMainLooper()).postDelayed({
                                removeGroupWithRetry(m, ch, attempt + 1)
                            }, 300L * (attempt + 1))
                        } else {
                            // 그룹이 없을 때도 실패로 온다 — 기록만.
                            appendLog("${stamp()} P2P: 그룹 해제 결과(${p2pReason(reason)})")
                        }
                    }
                })
            } catch (_: Exception) {
            }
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

    private fun connectToWifiWithRetry(
        ctx: Context,
        ssid: String,
        pass: String,
        attempts: Int = 2,
        requestTimeoutMs: Long = REQUEST_TIMEOUT_MS
    ): Network? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val readyWaitMs = if (requestTimeoutMs >= REQUEST_TIMEOUT_MS) 2_000L else 1_000L
        // 안경 AP가 뜰 시간을 주고 시작한다.
        appendLog("${stamp()} WifiNetworkSpecifier: 안경 AP 준비 ${readyWaitMs / 1000}초 대기 후 연결 시도 (SSID=$ssid · 최대 ${requestTimeoutMs / 1000}초 × ${attempts}회)")
        Thread.sleep(readyWaitMs)
        var net = connectToWifi(ctx, ssid, pass, requestTimeoutMs)
        if (net == null && !cancelRequested && attempts > 1) {
            appendLog("${stamp()} WifiNetworkSpecifier 실패 — ${readyWaitMs / 1000}초 뒤 한 번 더 시도")
            Thread.sleep(readyWaitMs)
            net = connectToWifi(ctx, ssid, pass, requestTimeoutMs)
        }
        return net
    }

    private fun connectToWifi(
        ctx: Context,
        ssid: String,
        pass: String,
        requestTimeoutMs: Long = REQUEST_TIMEOUT_MS
    ): Network? {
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
            cm.requestNetwork(request, cb, requestTimeoutMs.toInt())
        } catch (e: SecurityException) {
            appendLog("${stamp()} Wi-Fi 권한이 필요해요 (${e.javaClass.simpleName} ${e.message ?: ""})")
            networkCallback = null
            return null
        } catch (e: Exception) {
            appendLog("${stamp()} requestNetwork 실패: ${e.javaClass.simpleName} ${e.message ?: ""}")
            networkCallback = null
            return null
        }
        val deadline = System.currentTimeMillis() + requestTimeoutMs + 5_000L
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

    /**
     * 파일 목록 조회.
     *  · 1순위는 [ips]의 첫 번째(안경이 BLE로 알려 준 IP — 없으면 첫 후보). 이 IP로 모든 경로를 정상 타임아웃으로 묻는다.
     *    이 IP가 HTTP 응답을 한 번이라도 주면 "안경 서버"로 확정하고 추측 후보 IP들은 두드리지 않는다.
     *  · 응답은 왔는데 목록이 없으면(HTTP 500 등 — 2026-12-26 22:31 실기: 촬영·통화 중 안경 서버가 500)
     *    [LIST_RETRY_GAP_MS] 뒤 그 IP로 한 번만 더 묻는다.
     *  · 첫 IP가 연결조차 안 될 때만 나머지 추측 IP를 [FALLBACK_CONNECT_TIMEOUT_MS]의 짧은 타임아웃으로 확인한다(첫 경로만).
     *    예전에는 5개 후보 × 3개 경로를 각각 5초 타임아웃 + bindProcessToNetwork 재시도로 훑어 13초를 썼다.
     */
    private fun fetchFileList(ips: List<String>, heycyanFirst: Boolean): Pair<List<GlassesFile>, String>? {
        if (ips.isEmpty()) return null
        val paths = if (heycyanFirst) {
            listOf("/files/media.config", "/?custom=1&cmd=3015", "/app/getfilelist")
        } else {
            listOf("/?custom=1&cmd=3015", "/app/getfilelist", "/files/media.config")
        }
        val primary = ips.first()
        val first = tryFetchListAt(primary, paths, CONNECT_TIMEOUT_MS, allowBindRetry = true)
        if (first.found != null) return first.found
        if (first.answered) {
            appendLog("${stamp()} 안경 서버($primary)가 응답했지만 목록이 없음 — ${LIST_RETRY_GAP_MS}ms 뒤 한 번 더")
            try {
                Thread.sleep(LIST_RETRY_GAP_MS)
            } catch (_: InterruptedException) {
            }
            val again = tryFetchListAt(primary, paths, CONNECT_TIMEOUT_MS, allowBindRetry = false)
            if (again.found != null) return again.found
            if (ips.size > 1) {
                appendLog("${stamp()} 목록 재시도도 없음 — 추측 IP ${ips.size - 1}개는 시도하지 않음")
            }
            return null
        }
        for (ip in ips.drop(1)) {
            if (cancelRequested) return null
            val quick = tryFetchListAt(ip, listOf(paths[0]), FALLBACK_CONNECT_TIMEOUT_MS, allowBindRetry = false)
            if (quick.found != null) return quick.found
            if (quick.answered) {
                // 이 IP가 안경 서버 — 나머지 경로도 이 IP로 확인한다.
                val rest = tryFetchListAt(ip, paths.drop(1), CONNECT_TIMEOUT_MS, allowBindRetry = false)
                if (rest.found != null) return rest.found
                return null
            }
        }
        return null
    }

    private class ListAttempt(val found: Pair<List<GlassesFile>, String>?, val answered: Boolean)

    /** 한 IP에 대해 경로들을 차례로 요청 — (목록 결과, HTTP 응답을 한 번이라도 받았는지). */
    private fun tryFetchListAt(
        ip: String,
        paths: List<String>,
        connectTimeoutMs: Int,
        allowBindRetry: Boolean
    ): ListAttempt {
        var answered = false
        for (path in paths) {
            if (cancelRequested) return ListAttempt(null, answered)
            val url = "http://$ip$path"
            val res = httpGetText(url, connectTimeoutMs, allowBindRetry)
            if (res == null) continue // httpGetText가 실패 사유를 로그에 남긴다.
            answered = true
            appendLog("${stamp()} GET $url → HTTP ${res.code} (${res.body.length}자)")
            if (res.code !in 200..299) continue
            val parsed = when {
                path == "/?custom=1&cmd=3015" -> parseXmlList(res.body)
                path == "/app/getfilelist" -> parseJsonList(res.body)
                else -> parsePlainList(res.body)
            }
            if (parsed.isNotEmpty()) return ListAttempt(sortNewestFirst(parsed) to url, true)
            appendLog("${stamp()} 응답은 왔지만 파일이 없음: ${res.body.take(100).replace("\n", " ")}")
        }
        return ListAttempt(null, answered)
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

    /** 최신 촬영 순 정렬 — 파일명 시각(capturedAt) 내림차순, 모르면 timeText·이름으로 내림차순. */
    private fun sortNewestFirst(list: List<GlassesFile>): List<GlassesFile> =
        list.sortedWith(
            compareByDescending<GlassesFile> { it.capturedAt }
                .thenByDescending { if (it.timeText == "-") "" else it.timeText }
                .thenByDescending { it.name }
        )

    private fun toGlassesFile(name: String, size: Long, timeRaw: String, source: String): GlassesFile {
        val cleanName = name.replace("\\", "/").trim().trimStart('/')
        val kind = kindOfName(cleanName)
        val capturedAt = parseCapturedAt(cleanName)
        return GlassesFile(
            name = cleanName,
            size = size,
            timeText = formatTimeText(timeRaw),
            isVideo = kind == "video",
            source = source,
            capturedAt = capturedAt,
            kind = kind
        )
    }

    /** 파일 종류: photo / video / audio. media.config에는 필터 없이 jpg·mp4·opus 녹음이 모두 들어온다. */
    private fun kindOfName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4", "mov", "avi", "mkv", "3gp", "webm", "m4v", "ts", "flv" -> "video"
            "opus", "ogg", "wav", "mp3", "aac", "m4a", "flac", "amr" -> "audio"
            else -> "photo"
        }
    }

    /**
     * 파일명에서 촬영 시각을 읽는다: 20261224232554043.jpg → 2026-12-24 23:25:54.043 (17자리),
     * 20261224232554.jpg → 14자리. 숫자 덩어리(20으로 시작하는 17/14자리)를 먼저 찾고, 없으면 0.
     */
    private fun parseCapturedAt(name: String): Long {
        val base = name.substringAfterLast('/').substringBeforeLast('.')
        val candidates = listOf(
            Regex("20\\d{15}") to "yyyyMMddHHmmssSSS",
            Regex("20\\d{12}") to "yyyyMMddHHmmss"
        )
        for ((re, pat) in candidates) {
            val m = re.find(base) ?: continue
            try {
                val sdf = SimpleDateFormat(pat, Locale.KOREA).apply { isLenient = false }
                val d = sdf.parse(m.value) ?: continue
                val year = m.value.take(4).toIntOrNull() ?: continue
                if (year in 2000..2099) return d.time
            } catch (_: Exception) {
            }
        }
        return 0L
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
    private fun openHttp(url: String, forceProcessBind: Boolean, connectTimeoutMs: Int = CONNECT_TIMEOUT_MS): HttpURLConnection {
        val net = if (forceProcessBind) null else activeNetwork
        val raw = if (net != null) net.openConnection(URL(url)) else URL(url).openConnection()
        return (raw as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Connection", "close")
        }
    }

    private fun doHttpGet(url: String, forceProcessBind: Boolean, connectTimeoutMs: Int = CONNECT_TIMEOUT_MS): HttpText? {
        var conn: HttpURLConnection? = null
        lastHttpConnectError = false
        return try {
            conn = openHttp(url, forceProcessBind, connectTimeoutMs)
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

    private fun httpGetText(
        url: String,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        allowBindRetry: Boolean = true
    ): HttpText? {
        if (transportText == TRANSPORT_P2P && p2pNetwork != null) {
            // 1차: P2P 네트워크에만 묶인 연결.
            val viaNet = doHttpGet(url, forceProcessBind = false, connectTimeoutMs = connectTimeoutMs)
            if (viaNet != null) return viaNet
            // 연결 예외면 잠깐 프로세스를 P2P 네트워크에 묶어 한 번 더(삼성 멀티네트워크 대비).
            // 추측 IP·짧은 타임아웃 시도에서는 하지 않는다(시간만 두 배).
            val cm = connectivityManager
            if (allowBindRetry && lastHttpConnectError && cm != null) {
                val bound = try {
                    cm.bindProcessToNetwork(p2pNetwork)
                } catch (_: Exception) {
                    false
                }
                appendLog("${stamp()} P2P 라우팅 재시도: bindProcessToNetwork=$bound")
                try {
                    val viaBind = doHttpGet(url, forceProcessBind = true, connectTimeoutMs = connectTimeoutMs)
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
        val res = doHttpGet(url, forceProcessBind = false, connectTimeoutMs = connectTimeoutMs)
        if (res == null) appendLog("${stamp()} GET $url → 연결 실패")
        return res
    }

    // ---------------- 4) 다운로드 ----------------

    /** 선택한 파일들을 받아 저장한다. 시작 전에 놓친 연결을 확인/재연결하고, 끝나면 Wi-Fi를 해지한다. */
    fun downloadFiles(context: Context, list: List<GlassesFile>) {
        if (stage == "downloading" || list.isEmpty()) return
        if (thumbBusy) {
            downloadText = "썸네일을 불러오는 중이에요 — 끝나면 받아 주세요"
            return
        }
        val ctx = context.applicationContext
        appContext = ctx
        cancelIdleRelease()
        cancelRequested = false
        stage = "downloading"
        busy = true
        lastDownloadOk = 0
        lastDownloadTotal = list.size
        lastDownloadFailed = 0
        lastDeletedNames = emptyList()
        downloadText = "다운로드 준비 중…"
        downloadThread = Thread({ doDownload(ctx, list) }, "pikra-wifi-download").apply { start() }
    }

    private fun saveFolderText(f: GlassesFile): String = when (f.kind) {
        "video" -> "Movies/자비스 안경"
        "audio" -> "Music/자비스 안경"
        else -> "Pictures/자비스 안경"
    }

    private fun doDownload(ctx: Context, list: List<GlassesFile>) {
        var ok = 0
        val failed = ArrayList<String>()
        var totalBytes = 0L
        val total = list.size
        var deleted = 0
        val deleteFailed = ArrayList<String>()
        val deletedNames = HashSet<String>()
        val deleteAfter = PikraState.isDeleteAfterDownloadEnabled(ctx)
        var aborted = false
        try {
            // 2026-12-26 실기: 목록 뒤 선택하는 사이에 P2P 그룹이 사라져 다운로드가 전부 ENONET으로 실패했다.
            // 그래서 다운로드를 시작하는 이 시점에 연결을 확인하고, 끊겼으면 다시 연결한 뒤 한 번에 받는다.
            if (!ensureLinkBeforeTransfer(ctx)) {
                aborted = true
                downloadText = "안경 Wi-Fi에 다시 연결하지 못해 내려받지 못했어요 — '사진·동영상 가져오기'를 다시 눌러 주세요"
                appendLog("${stamp()} 다운로드 중단: 다시 연결 실패")
                return
            }
            stage = "downloading"
            for ((idx, f) in list.withIndex()) {
                if (cancelRequested) break
                downloadText = "다운로드 ${idx + 1}/$total · ${f.shortLabel()}"
                val bytes = downloadOne(ctx, f)
                if (bytes != null) {
                    ok++
                    totalBytes += bytes
                    appendLog("${stamp()} 저장 완료: ${f.name} (${bytes}B → ${saveFolderText(f)})")
                    if (deleteAfter) {
                        // 폰 저장이 확인된 항목만 안경에서 지운다(실패·미완료는 절대 안 지운다).
                        val frame = GlassesManager.sendDeleteFileCommand(ctx, f.name)
                        if (frame != null) {
                            deleted++
                            deletedNames.add(f.name)
                            appendLog("${stamp()} 안경에서 삭제 요청: ${f.name} · 프레임 $frame")
                        } else {
                            deleteFailed.add(f.name)
                            appendLog("${stamp()} 안경 삭제 실패(전송 못 함): ${f.name}")
                        }
                    }
                } else {
                    failed.add(f.name)
                }
            }
        } catch (e: Exception) {
            appendLog("${stamp()} 다운로드 예외: ${e.javaClass.simpleName} ${e.message ?: ""}")
        } finally {
            if (aborted) {
                // downloadText는 위에서 설정
            } else if (cancelRequested) {
                downloadText = "다운로드를 중지했어요 (저장 $ok/${total}개)"
            } else {
                downloadText = buildString {
                    append("저장 완료: $ok/${total}개")
                    if (totalBytes > 0) append(" (${formatSize(totalBytes)})")
                    if (deleteAfter) append(" · 안경에서 삭제 ${deleted}개")
                    if (failed.isNotEmpty()) append(" · 실패 ${failed.size}개: ${failed.joinToString(", ") { it.substringAfterLast('/') }.take(60)}")
                    if (deleteFailed.isNotEmpty()) append(" · 삭제 실패 ${deleteFailed.size}개")
                }
            }
            if (deletedNames.isNotEmpty()) {
                // 안경에서 지우기 요청한 항목은 목록에서도 뺀다(다음에 가져오기 하면 안경 실제 목록을 다시 읽는다).
                files = files.filter { it.name !in deletedNames }
                filesVersion++
            }
            lastDownloadOk = ok
            lastDownloadTotal = total
            lastDownloadFailed = failed.size
            lastDeletedNames = deletedNames.toList()
            selectedDownloadedText = if (ok > 0) "Pictures/자비스 안경 · Movies/자비스 안경 · Music/자비스 안경에 저장했어요" else ""
            stage = "done"
            busy = false
            if (!aborted) statusText = "가져오기 끝 — 더 받으려면 '사진·동영상 가져오기'를 눌러 주세요"
            // 다 받으면 Wi-Fi 연결 해지하고 폰 원래 네트워크로 복귀
            releaseNetwork()
            // 수동 가져오기가 끝났다 — 미뤄 둔 매일 자동 가져오기(오늘 날짜)가 있으면 잠시 뒤 실행한다.
            if (!cancelRequested) {
                idleHandler.postDelayed({ PikraAutoSync.maybeRun(ctx, "가져오기 종료") }, 2_000L)
            }
        }
    }

    /**
     * 한 파일 다운로드. 안경 IP(verifiedIp)로만 보내고, 연결 단계 예외가 나면 그 자리에서 한 번 다시 연결해
     * 새 IP로 재시도한다. \n     * 예전처럼 후보 IP 5개를 5초 타임아웃으로 줄서서 돌지 않는다(2026-12-26 실기 35초 낭비 구간 제거).
     */
    private fun downloadOne(ctx: Context, f: GlassesFile): Long? {
        val paths = downloadPathCandidates(f)
        var linkRetries = 0
        while (true) {
            if (cancelRequested) return null
            val ip = verifiedIp.ifBlank { baseIps.firstOrNull().orEmpty() }
            if (ip.isBlank()) {
                appendLog("${stamp()} 다운로드 실패(${f.name}): 안경 IP 없음")
                return null
            }
            var connectFailed = false
            for (path in paths) {
                if (cancelRequested) return null
                val url = buildUrl(ip, path)
                val saved = tryDownloadOnce(ctx, f, url)
                if (saved != null) return saved
                if (lastHttpConnectError) {
                    connectFailed = true
                    break
                }
                // HTTP 오류(404 등)면 다음 경로 후보로 (예: /files/<name> → /<name>)
            }
            if (!connectFailed) return null
            if (linkRetries >= 1) {
                appendLog("${stamp()} 다운로드 실패(${f.name}): 연결 예외가 계속돼 중단")
                return null
            }
            linkRetries++
            appendLog("${stamp()} 다운로드 중 연결 예외 → 그 시점에 다시 연결 시도 (${f.shortLabel()})")
            if (!ensureLinkBeforeTransfer(ctx)) return null
            stage = "downloading"
        }
    }

    private fun tryDownloadOnce(ctx: Context, f: GlassesFile, url: String): Long? {
        var conn: HttpURLConnection? = null
        lastHttpConnectError = false
        return try {
            conn = openHttp(url, forceProcessBind = false)
            val code = conn.responseCode
            if (code !in 200..299) {
                appendLog("${stamp()} GET $url → HTTP $code")
                return null
            }
            val expected = conn.contentLengthLong
            val saved = saveStreamToGallery(ctx, f, conn.inputStream, expected)
            if (saved == null) {
                appendLog("${stamp()} 저장 확인 실패(불완전 의심): $url")
            }
            saved
        } catch (e: Exception) {
            lastHttpConnectError = true
            appendLog("${stamp()} GET $url → ${e.javaClass.simpleName}${e.message?.let { ": ${it.take(60)}" } ?: ""}")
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

    // ---------------- 작업용(자동 동기화 · "이거 뭐야?" · "방금 찍은 사진 삭제") 공개 도우미 ----------------

    /**
     * 현재 스래드에서 BLE Wi-Fi 요청 → 연결 → `/files/media.config` 목록 받기까지 끝낸다.
     * [PikraVision]·[PikraAutoSync] 처럼 작업 스래드에서 한 번에 처리할 때 쓴다. 호출한 쪽이 마지막에 releaseNetwork() 한다.
     */
    fun fetchListBlocking(context: Context, releaseAfter: Boolean = false): Boolean {
        val ctx = context.applicationContext
        appContext = ctx
        cancelIdleRelease()
        cancelRequested = false
        files = emptyList()
        filesVersion++
        listPath = ""
        downloadText = ""
        selectedDownloadedText = ""
        lastError = ""
        bleReportedIp = ""
        transportText = ""
        verifiedIp = ""
        linkStateText = ""
        p2pLost = false
        thumbText = ""
        stage = "requesting"
        statusText = "안경 Wi-Fi 정보를 요청하는 중…"
        busy = true
        try {
            doFetch(ctx)
        } catch (e: Exception) {
            appendLog("${stamp()} fetchListBlocking 예외: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
        } finally {
            if (stage != "ready" && stage != "downloading") busy = false
            if (stage == "ready") lastFilesAt = System.currentTimeMillis()
            if (releaseAfter) releaseNetwork()
        }
        return stage == "ready"
    }

    /** 이미 받아 둔 목록이 있으면 그 안에서, 없으면 캐시에서 최신 사진 파일명을 돌려준다. */
    fun latestPhotoName(): String {
        val newest = files.firstOrNull { it.isPhoto }?.name.orEmpty()
        if (newest.isNotBlank()) return newest
        return lastCapturedName
    }

    /** 지금 목록의 최신 사진(사진만). 없으면 null. */
    fun newestPhoto(): GlassesFile? = files.firstOrNull { it.isPhoto }

    /** 최신 사진 파일명 — 목록이 비어 있으면 캐시된 마지막 촬영 파일명. */
    fun newestPhotoName(): String = files.firstOrNull { it.isPhoto }?.name ?: lastCapturedName

    /** "이거 뭐야?"로 확인한(또는 방금 찍힌) 사진 파일명을 캐시해 둔다. */
    fun noteCapturedName(name: String) {
        val clean = name.replace("\\", "/").substringAfterLast('/').trim()
        if (clean.isNotBlank()) lastCapturedName = clean
    }

    /** 안경에서 지워진 파일을 현재 목록·캐시에서도 뺀다. */
    fun forgetName(name: String) {
        files = files.filter { it.name != name }
        filesVersion++
        if (lastCapturedName == name) lastCapturedName = files.firstOrNull { it.isPhoto }?.name.orEmpty()
    }

    /**
     * 연결이 살아 있으면 지금 IP로 목록만 다시 받고, 끊겼으면 처음부터 다시 연결해 목록을 받는다.
     * 삭제 검증(0x39 뒤 파일이 정말 사라졌는지) 같은 짧은 재조회용.
     */
    fun refreshListForTask(ctx: Context): Boolean {
        val (alive, detail) = linkStatus()
        if (alive) {
            val ips = (if (verifiedIp.isNotBlank()) listOf(verifiedIp) else emptyList()) +
                baseIps.filter { it != verifiedIp }
            if (ips.isNotEmpty()) {
                val found = fetchFileList(ips, heycyanFirst = transportText == TRANSPORT_P2P)
                if (found != null) {
                    files = found.first
                    filesVersion++
                    lastFilesAt = System.currentTimeMillis()
                    listPath = found.second
                    verifiedIp = found.second.removePrefix("http://").substringBefore("/")
                    stage = "ready"
                    appendLog("${stamp()} 목록 재조회 ${found.first.size}개 (연결 살아 있음 · $detail)")
                    return true
                }
                appendLog("${stamp()} 목록 재조회 실패(연결은 살아 있음) — 다시 연결 시도")
            }
        }
        return fetchListBlocking(ctx)
    }

    /** [downloadFiles]가 시작한 다운로드 스래드가 끝날 때까지 기다린다(자동 동기화·작업용). */
    fun waitDownload(timeoutMs: Long = 10 * 60_000L) {
        try {
            downloadThread?.join(timeoutMs)
        } catch (_: InterruptedException) {
        }
    }

    /**
     * 작업용으로 파일 원본 바이트만 받는다(갤러리에 저장하지 않음 — Gemini 분석용). 크기 상한 초과 시 null.
     * 자동 동기화의 다운로드(downloadOne)처럼 연결 예외가 나면 그 자리에서 한 번 다시 연결(ensureLinkBeforeTransfer)해
     * 새 IP로 재시도한다.
     */
    fun downloadFileBytesForTask(ctx: Context, f: GlassesFile, maxBytes: Int = 20 * 1024 * 1024): ByteArray? {
        var linkRetries = 0
        while (true) {
            val ip = verifiedIp.ifBlank { baseIps.firstOrNull().orEmpty() }
            if (ip.isBlank()) {
                appendLog("${stamp()} 파일 바이트 받기 실패: 안경 IP 없음")
                return null
            }
            var connectFailed = false
            for (path in downloadPathCandidates(f)) {
                var conn: HttpURLConnection? = null
                try {
                    conn = openHttp(buildUrl(ip, path), forceProcessBind = false)
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        appendLog("${stamp()} 작업용 파일 받기 HTTP $code: $path")
                        continue
                    }
                    val buf = java.io.ByteArrayOutputStream()
                    conn.inputStream.use { input ->
                        val tmp = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(tmp)
                            if (n <= 0) break
                            if (buf.size() + n > maxBytes) {
                                appendLog("${stamp()} 파일이 너무 큼(${buf.size() + n}B) — 건너뜀: ${f.name}")
                                return null
                            }
                            buf.write(tmp, 0, n)
                        }
                    }
                    val out = buf.toByteArray()
                    if (out.isEmpty()) continue
                    appendLog("${stamp()} 작업용 파일 받기 완료: ${f.name} (${out.size}B)")
                    return out
                } catch (e: Exception) {
                    connectFailed = true
                    appendLog("${stamp()} 작업용 파일 받기 오류(${f.name}): ${e.javaClass.simpleName}")
                } finally {
                    try {
                        conn?.disconnect()
                    } catch (_: Exception) {
                    }
                }
            }
            if (!connectFailed || linkRetries >= 1) return null
            linkRetries++
            appendLog("${stamp()} 작업용 사진 받기 중 연결 예외 → 그 시점에 다시 연결 시도")
            if (!ensureLinkBeforeTransfer(ctx)) return null
        }
    }

    /** 파일명에서 촬영 시각을 뽑는다(모르면 0) — "이거 뭐야"가 폰에 이미 가져온 사진에서 방금 찍은 사진을 고를 때 쓴다. */
    fun capturedAtOfName(name: String): Long = parseCapturedAt(name)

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
            "webp" -> "image/webp"
            "heic" -> "image/heic"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "mkv" -> "video/x-matroska"
            "3gp" -> "video/3gpp"
            "webm" -> "video/webm"
            "opus", "ogg" -> "audio/ogg"
            "wav" -> "audio/x-wav"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "flac" -> "audio/flac"
            "amr" -> "audio/amr"
            else -> when (f.kind) {
                "video" -> "video/mp4"
                "audio" -> "audio/ogg"
                else -> "image/jpeg"
            }
        }
    }

    private fun galleryDisplayName(f: GlassesFile): String =
        f.name.substringAfterLast('/').ifBlank { "media_${System.currentTimeMillis()}" }

    private fun saveStreamToGallery(ctx: Context, f: GlassesFile, input: InputStream, expectedLength: Long = -1L): Long? {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = when (f.kind) {
                    "video" -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    "audio" -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    else -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val dirName = when (f.kind) {
                    "video" -> Environment.DIRECTORY_MOVIES
                    "audio" -> Environment.DIRECTORY_MUSIC
                    else -> Environment.DIRECTORY_PICTURES
                }
                val relative = "$dirName/자비스 안경"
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
                    // 사진이면 받으면서 바로 썸네일용 원본을 앱 캐시에 복사해 둔다(저장이 끝나면 축소본으로 교체).
                    val thumbOut = newThumbSink(ctx, f)
                    var thumbWritten = 0L
                    val out = ctx.contentResolver.openOutputStream(uri) ?: throw java.io.IOException("출력 스트림 없음")
                    out.use { o ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            if (thumbOut != null && thumbWritten < MAX_THUMB_SOURCE_BYTES) {
                                try {
                                    thumbOut.write(buf, 0, n)
                                    thumbWritten += n
                                } catch (_: Exception) {
                                }
                            }
                            total += n
                        }
                        o.flush()
                    }
                    try {
                        thumbOut?.close()
                    } catch (_: Exception) {
                    }
                    // 저장 완료 확인: 0바이트거나 Content-Length와 다르면 실패로 보고 MediaStore에서 지운다.
                    if (total <= 0L || (expectedLength >= 0L && total != expectedLength)) {
                        appendLog("${stamp()} 저장 불완전 ${f.name}: ${total}B / ${if (expectedLength >= 0L) "${expectedLength}B" else "크기 모름"}")
                        try {
                            ctx.contentResolver.delete(uri, null, null)
                        } catch (_: Exception) {
                        }
                        try {
                            thumbFile(ctx, f.name).delete()
                        } catch (_: Exception) {
                        }
                        return null
                    }
                    if (f.isPhoto) makeThumbFromSource(ctx, f.name)
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    ctx.contentResolver.update(uri, done, null, null)
                    return total
                } catch (e: Exception) {
                    try {
                        ctx.contentResolver.delete(uri, null, null)
                    } catch (_: Exception) {
                    }
                    try {
                        thumbFile(ctx, f.name).delete()
                    } catch (_: Exception) {
                    }
                    appendLog("${stamp()} 저장 실패 ${f.name}: ${e.javaClass.simpleName} ${e.message ?: ""}")
                    return null
                }
            } else {
                // Android 9 이하: 앱 전용 외부 폴더에 저장(권한 불필요)
                val dirName = when (f.kind) {
                    "video" -> Environment.DIRECTORY_MOVIES
                    "audio" -> Environment.DIRECTORY_MUSIC
                    else -> Environment.DIRECTORY_PICTURES
                }
                val base = ctx.getExternalFilesDir(dirName) ?: ctx.filesDir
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
                if (total <= 0L || (expectedLength >= 0L && total != expectedLength)) {
                    try {
                        file.delete()
                    } catch (_: Exception) {
                    }
                    appendLog("${stamp()} 저장 불완전 ${f.name}: ${total}B")
                    return null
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

    // ---------------- 5) 썸네일(앨범 격자) ----------------

    private fun thumbDir(ctx: Context): File = File(ctx.cacheDir, "glasses-thumbs").apply { mkdirs() }

    private fun thumbFile(ctx: Context, name: String): File {
        val safe = name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(thumbDir(ctx), "$safe.thumb")
    }

    private fun newThumbSink(ctx: Context, f: GlassesFile): FileOutputStream? {
        if (!f.isPhoto) return null
        return try {
            FileOutputStream(thumbFile(ctx, f.name))
        } catch (_: Exception) {
            null
        }
    }

    /** 저장된 원본 캐시 파일을 긴 변 256px 썸네일로 줄여 캐시에 다시 쓴다. */
    private fun makeThumbFromSource(ctx: Context, name: String) {
        try {
            val f = thumbFile(ctx, name)
            if (!f.exists()) return
            val bmp = decodeSampled(f.absolutePath) ?: return
            cacheThumbnail(ctx, name, bmp)
            thumbVersion++
        } catch (_: Exception) {
        }
    }

    private fun decodeSampled(path: String): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / sample > 360) sample *= 2
        val dec = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        return scaleForThumb(dec)
    }

    private fun scaleForThumb(src: Bitmap): Bitmap {
        val maxSide = 256
        val scale = minOf(maxSide.toFloat() / src.width, maxSide.toFloat() / src.height)
        return if (scale < 1f) {
            Bitmap.createScaledBitmap(
                src,
                (src.width * scale).toInt().coerceAtLeast(1),
                (src.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else src
    }

    private fun cacheThumbnail(ctx: Context, name: String, bmp: Bitmap) {
        try {
            FileOutputStream(thumbFile(ctx, name)).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 82, out) }
        } catch (_: Exception) {
        }
        thumbs[name] = bmp
    }

    /** 캐시된 썸네일(메모리 → 앱 캐시 파일 순). 없으면 null. */
    fun thumbnailOf(ctx: Context, name: String): Bitmap? {
        thumbs[name]?.let { return it }
        if (thumbFailures.containsKey(name)) return null
        val f = thumbFile(ctx, name)
        if (!f.exists() || f.length() <= 0L) return null
        val bmp = try {
            BitmapFactory.decodeFile(f.absolutePath)
        } catch (_: Exception) {
            null
        }
        if (bmp != null) thumbs[name] = bmp
        return bmp
    }

    /** 썸네일이 아직 없는 사진 수 — '썸네일 불러오기' 버튼에 쓴다. */
    fun missingThumbCount(ctx: Context): Int = files.count { it.isPhoto && thumbnailOf(ctx, it.name) == null }

    /**
     * "썸네일 불러오기" — 사용자가 명시적으로 누를 때만 사진 파일을 받아 앱 캐시에 축소본(256px)만 저장한다.
     * HeyCyan에는 썸네일 전용 주소가 없어(/files/media.config·/files/<이름> 만 있음) 사진 원본을 받아야 한다.
     * 그래서 목록을 받을 때 자동으로 하지 않고, 사진(jpg/png 등)만·동영상·녹음은 받지 않는다.
     */
    fun loadThumbnails(context: Context) {
        if (thumbBusy || busy || stage == "downloading") return
        val ctx = context.applicationContext
        appContext = ctx
        val targets = files.filter { it.isPhoto && thumbnailOf(ctx, it.name) == null }
        if (targets.isEmpty()) {
            thumbText = if (files.any { it.isPhoto }) "썸네일 준비됨" else "썸네일을 만들 사진이 없어요"
            return
        }
        cancelRequested = false
        thumbBusy = true
        busy = true
        thumbText = "썸네일 불러오는 중… 0/${targets.size}"
        appendLog("${stamp()} 썸네일 불러오기 시작: 사진 ${targets.size}장 → 받아서 앱 캐시에 256px 축소본만 저장")
        thumbThread = Thread({ doLoadThumbnails(ctx, targets) }, "pikra-wifi-thumbs").apply { start() }
    }

    private fun doLoadThumbnails(ctx: Context, targets: List<GlassesFile>) {
        var done = 0
        var failed = 0
        try {
            if (!ensureLinkBeforeTransfer(ctx)) {
                thumbText = "안경 Wi-Fi에 다시 연결하지 못해 썸네일을 불러오지 못했어요"
                appendLog("${stamp()} 썸네일 중단: 다시 연결 실패")
                return
            }
            for ((idx, f) in targets.withIndex()) {
                if (cancelRequested || !thumbBusy) break
                if (idx > 0 && idx % 5 == 0) {
                    if (!ensureLinkBeforeTransfer(ctx)) {
                        appendLog("${stamp()} 썸네일 중단: 연결이 다시 끊김 (${idx}/${targets.size})")
                        break
                    }
                }
                thumbText = "썸네일 불러오는 중… ${idx + 1}/${targets.size}"
                val bmp = fetchThumbBitmap(ctx, f)
                if (bmp != null) {
                    cacheThumbnail(ctx, f.name, bmp)
                    done++
                    thumbVersion++
                } else {
                    failed++
                    thumbFailures[f.name] = true
                }
            }
            thumbText = buildString {
                append("썸네일 ${done}장 불러옴")
                if (failed > 0) append(" · 실패 ${failed}장")
            }
            appendLog("${stamp()} 썸네일 불러오기 끝: 성공 $done · 실패 $failed")
        } catch (e: Exception) {
            thumbText = "썸네일 불러오기 오류: ${e.javaClass.simpleName}"
            appendLog("${stamp()} 썸네일 오류: ${e.javaClass.simpleName} ${e.message ?: ""}")
        } finally {
            thumbBusy = false
            busy = false
        }
    }

    private fun fetchThumbBitmap(ctx: Context, f: GlassesFile): Bitmap? {
        val ip = verifiedIp.ifBlank { baseIps.firstOrNull().orEmpty() }
        if (ip.isBlank()) return null
        for (path in downloadPathCandidates(f)) {
            if (cancelRequested) return null
            val url = buildUrl(ip, path)
            var conn: HttpURLConnection? = null
            lastHttpConnectError = false
            try {
                conn = openHttp(url, forceProcessBind = false)
                val code = conn.responseCode
                if (code !in 200..299) continue
                val bytes = conn.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_THUMB_SOURCE_BYTES) return null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
                if (bytes.isEmpty()) return null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                var sample = 1
                val longest = maxOf(bounds.outWidth, bounds.outHeight)
                while (longest / sample > 360) sample *= 2
                val dec = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                    ?: return null
                return scaleForThumb(dec)
            } catch (e: Exception) {
                lastHttpConnectError = true
                appendLog("${stamp()} 썸네일 GET $url → ${e.javaClass.simpleName}${e.message?.let { ": ${it.take(40)}" } ?: ""}")
                return null
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    fun formatSize(bytes: Long): String = when {
        bytes <= 0L -> "-"
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1fKB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.US, "%.2fGB", bytes / (1024.0 * 1024 * 1024))
    }
}
