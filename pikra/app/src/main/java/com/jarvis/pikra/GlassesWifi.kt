package com.jarvis.pikra

import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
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
 * 흐름(연구 노트 2.1/2.2의 Wi-Fi 절 그대로):
 *  1. BLE로 Wi-Fi 정보 요청 — HeyCyan 0x41 payload 02 01 04 / EyeVue 0x39 payload 30.
 *     응답(HeyCyan 0x41 SSID·비번·IP / EyeVue 0x25 SSID + 기본 비번·기본 IP)을 기다린다.
 *     한 계열에서 응답이 없으면 다른 계열 프레임도 시도한다(두 계열 후보 모두 시도).
 *  2. WifiNetworkSpecifier(Android 10+)로 안경 AP에 연결 → bindProcessToNetwork로 그 망에 묶는다.
 *  3. 파일 목록: /?custom=1&cmd=3015 → /app/getfilelist → /files/media.config 순서로 시도.
 *  4. 선택한 파일을 받아 MediaStore의 Pictures/자비스 안경(사진) · Movies/자비스 안경(동영상)에 저장.
 *  5. 다 받으면 Wi-Fi 연결을 해지하고 폰의 원래 네트워크로 복귀한다.
 *
 * 실기 미검증: W630(현재 연결되는 HeyCyan 계열)에서 Wi-Fi 전송 명령이 열리는지, 목록 경로 중 어느 것이 응답하는지는
 * 아직 확인 전이다. 시도한 경로와 응답은 모두 진단 로그에 남는다.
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

    private const val WIFI_INFO_WAIT_MS = 8_000L
    private const val REQUEST_TIMEOUT_MS = 25_000L
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 15_000

    private val logs = ArrayDeque<String>()

    fun appendLog(line: String) {
        synchronized(logs) {
            logs.addLast(line)
            while (logs.size > 80) logs.removeFirst()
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
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var baseIps: List<String> = emptyList()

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

    /** 안경 Wi-Fi 연결만 해지(폰 원래 네트워크로 복귀). */
    fun releaseNetwork() {
        val cm = connectivityManager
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
        if (activeNetwork != null || wifiConnected) {
            appendLog("${stamp()} 안경 Wi-Fi 연결 해지 — 폰 원래 네트워크로 복귀")
        }
        activeNetwork = null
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

    // ---------------- 1) BLE로 Wi-Fi 정보 요청 ----------------

    private fun doFetch(ctx: Context) {
        try {
            appendLog("${stamp()} 가져오기 시작 · 안경 계열: ${GlassesManager.familyText.ifBlank { "-" }} (${GlassesManager.family.ifBlank { "-" }})")
            val info = requestWifiInfoViaBle(ctx)
            if (cancelRequested) return
            if (info == null) {
                fail("안경에서 Wi-Fi 정보를 받지 못했어요 (무선 전송 명령 응답 없음)")
                return
            }
            appendLog("${stamp()} Wi-Fi 정보 수신: SSID=${info.ssid} · 비번 ${if (info.pass.isBlank()) "없음" else "받음"} · IP=${info.ip.ifBlank { "-" }}")
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                fail("이 Android 버전에서는 안경 Wi-Fi 자동 연결을 지원하지 않아요 (Android 10 이상 필요)")
                return
            }
            stage = "connecting"
            statusText = "안경 Wi-Fi에 연결하는 중… (${info.ssid})"
            val network = connectToWifi(ctx, info.ssid, info.pass)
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
            val ips = buildIpCandidates(cm, network, info.ip)
            baseIps = ips
            appendLog("${stamp()} Wi-Fi 연결됨: SSID=${info.ssid} · 시도 IP ${ips.joinToString(", ")}")

            stage = "listing"
            statusText = "안경에서 파일 목록을 받아오는 중…"
            val found = fetchFileList(ips)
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
            appendLog("${stamp()} 목록 ${parsed.size}개 (경로 $endpoint)")
        } catch (e: Exception) {
            fail("가져오기 실패: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
        } finally {
            if (stage != "ready" && stage != "downloading") busy = false
        }
    }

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
            GlassesManager.clearWifiInfo()
            if (!GlassesManager.requestWifiTransferFamily(ctx, fam)) {
                appendLog("${stamp()} Wi-Fi 요청($fam): 전송하지 못함")
                continue
            }
            appendLog("${stamp()} BLE Wi-Fi 요청 전송: $fam (${GlassesManager.lastTxHex})")
            val latch = CountDownLatch(1)
            val holder = arrayOfNulls<String>(3)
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
                GlassesManager.onWifiInfo = null
            }
            val ssid = GlassesManager.wifiSsid.ifBlank { holder[0] ?: "" }
            val pass = GlassesManager.wifiPass.ifBlank { holder[1] ?: "" }
            val ip = GlassesManager.wifiIp.ifBlank { holder[2] ?: "" }
            if (ssid.isNotBlank()) return WifiInfo(ssid, pass, ip)
            appendLog("${stamp()} Wi-Fi 요청($fam) 응답 없음 (${WIFI_INFO_WAIT_MS / 1000}초)")
        }
        return null
    }

    // ---------------- 2) 안경 Wi-Fi 연결 ----------------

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
            appendLog("${stamp()} Wi-Fi 연결 실패 또는 시스템 승인 시간 초과 (SSID=$ssid)")
            try {
                cm.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
            networkCallback = null
            return null
        }
        return net
    }

    private fun buildIpCandidates(cm: ConnectivityManager, network: Network, ipFromBle: String): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val lp = cm.getLinkProperties(network)
            lp?.routes?.forEach { r ->
                if (r.isDefaultRoute) r.gateway?.hostAddress?.let { out.add(it) }
            }
            lp?.dnsServers?.forEach { it.hostAddress?.let { h -> if (isPrivateIp(h)) out.add(h) } }
        } catch (_: Exception) {
        }
        if (ipFromBle.isNotBlank()) out.add(ipFromBle)
        // 연구 노트에 기록된 계열별 기본 IP 후보
        out.add("192.168.169.1") // EyeVue AP 표준
        out.add("192.168.49.207") // HeyCyan P2P 사례
        out.add("192.168.6.1") // DPVR G6 핫스팟 사례
        out.add("192.168.1.254") // EyeVue 라이브 사례
        return out.filter { isPrivateIp(it) }.distinct()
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

    private fun fetchFileList(ips: List<String>): Pair<List<GlassesFile>, String>? {
        val paths = listOf(
            "/?custom=1&cmd=3015",
            "/app/getfilelist",
            "/files/media.config"
        )
        for (path in paths) {
            for (ip in ips) {
                if (cancelRequested) return null
                val url = "http://$ip$path"
                val res = httpGetText(url)
                if (res == null) {
                    appendLog("${stamp()} GET $url → 연결 실패")
                    continue
                }
                appendLog("${stamp()} GET $url → HTTP ${res.code} (${res.body.length}자)")
                if (res.code !in 200..299) continue
                val parsed = when (path) {
                    "/?custom=1&cmd=3015" -> parseXmlList(res.body)
                    "/app/getfilelist" -> parseJsonList(res.body)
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

    // ---------------- HTTP 공통 ----------------

    private fun httpGetText(url: String): HttpText? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                useCaches = false
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            HttpText(code, String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            appendLog("${stamp()} HTTP 오류 $url → ${e.javaClass.simpleName}${e.message?.let { ": ${it.take(60)}" } ?: ""}")
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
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
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        requestMethod = "GET"
                        instanceFollowRedirects = true
                        useCaches = false
                    }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        appendLog("${stamp()} GET $url → HTTP $code")
                        continue
                    }
                    val saved = saveStreamToGallery(ctx, f, conn.inputStream)
                    if (saved != null && saved > 0) return saved
                } catch (e: Exception) {
                    appendLog("${stamp()} GET $url → ${e.javaClass.simpleName}${e.message?.let { ": ${it.take(50)}" } ?: ""}")
                } finally {
                    try {
                        conn?.disconnect()
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return null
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
