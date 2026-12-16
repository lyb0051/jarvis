package com.jarvis.companion

import android.Manifest
import android.annotation.TargetApi
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * 안경 탐색기 — Wi-Fi AP 감지·연결·사설망 HTTP 경로 탐색.
 * 사설 IP(192.168/10/172.16-31)로만 요청한다.
 */
object GlassesWifiProbe {

    private val PROBE_PATHS = listOf(
        "/",
        "/index.html",
        "/DCIM/",
        "/DCIM/100HUNTI/",
        "/files/media.config",
        "/files/",
        "/app/getfilelist",
        "/?custom=1&cmd=3015",
        "/manifest.json",
        "/cgi-bin/"
    )

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var boundNetwork: Network? = null

    private data class RawResponse(val result: HttpProbeResult, val body: String)

    fun hasPermission(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun requiredWifiPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    fun hasWifiPermissions(context: Context): Boolean {
        return requiredWifiPermissions().all { hasPermission(context, it) }
    }

    private fun ipv4ToString(ip: Int): String {
        return if (ip == 0) "" else "${ip and 0xFF}.${(ip shr 8) and 0xFF}.${(ip shr 16) and 0xFF}.${(ip shr 24) and 0xFF}"
    }

    fun refreshPhoneWifiInfo(context: Context) {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val info = wm?.connectionInfo
            var ssid = info?.ssid?.trim('"') ?: ""
            if (ssid == "<unknown ssid>") ssid = ""
            val ip = ipv4ToString(info?.ipAddress ?: 0)
            GlassesExplorerStore.setWifiPhoneInfo(ssid, ip)
        } catch (e: Exception) {
            GlassesExplorerStore.setWifiPhoneInfo("", "")
        }
    }

    fun scanAps(context: Context): List<WifiApInfo> {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return emptyList()
        if (!wm.isWifiEnabled) return emptyList()
        try {
            @Suppress("DEPRECATION")
            wm.startScan()
        } catch (e: SecurityException) {
            // 권한 없음 — 아래 scanResults 도 실패하면 빈 목록
        } catch (e: Exception) {
            // ignore
        }
        val results = try {
            wm.scanResults
        } catch (e: SecurityException) {
            emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        return results
            .filter { !it.SSID.isNullOrBlank() }
            .groupBy { it.SSID }
            .map { (ssid, list) ->
                val best = list.maxByOrNull { it.level } ?: list[0]
                WifiApInfo(ssid ?: "", best.level, best.capabilities ?: "")
            }
            .sortedByDescending { it.rssi }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    fun connect(context: Context, ssid: String, password: String) {
        val name = ssid.trim()
        if (name.isEmpty()) {
            GlassesExplorerStore.setWifiStatus("SSID를 입력해 주세요")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            GlassesExplorerStore.setWifiStatus("Wi-Fi 직접 연결은 Android 10 이상에서 지원해요")
            return
        }
        if (!hasWifiPermissions(context)) {
            GlassesExplorerStore.setWifiStatus("Wi-Fi 권한(근처 Wi-Fi 기기·위치)이 필요해요")
            return
        }
        disconnect(context, silent = true)
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        connectivityManager = cm
        val builder = WifiNetworkSpecifier.Builder().setSsid(name)
        if (password.isNotEmpty()) builder.setWpa2Passphrase(password)
        val specifier = builder.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                boundNetwork = network
                try {
                    cm.bindProcessToNetwork(network)
                } catch (e: Exception) {
                    // ignore
                }
                GlassesExplorerStore.setWifiConnected(true, name)
                GlassesExplorerStore.setWifiStatus("Wi-Fi 연결됨: $name")
                refreshPhoneWifiInfo(context)
            }

            override fun onUnavailable() {
                GlassesExplorerStore.setWifiConnected(false, name)
                GlassesExplorerStore.setWifiStatus("Wi-Fi 연결 실패/취소: $name")
            }

            override fun onLost(network: Network) {
                if (boundNetwork == network) {
                    boundNetwork = null
                    try {
                        cm.bindProcessToNetwork(null)
                    } catch (e: Exception) {
                        // ignore
                    }
                    GlassesExplorerStore.setWifiConnected(false, name)
                    GlassesExplorerStore.setWifiStatus("Wi-Fi 연결 끊김: $name")
                }
            }
        }
        networkCallback = callback
        try {
            cm.requestNetwork(request, callback, Handler(Looper.getMainLooper()), 30000)
            GlassesExplorerStore.setWifiStatus("시스템 Wi-Fi 연결 승인 대화상자를 확인해 주세요: $name")
        } catch (e: Exception) {
            GlassesExplorerStore.setWifiStatus("Wi-Fi 연결 요청 실패: ${e.message}")
        }
    }

    fun disconnect(context: Context, silent: Boolean = false) {
        val cm = connectivityManager
            ?: (context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
        val cb = networkCallback
        if (cb != null && cm != null) {
            try {
                cm.unregisterNetworkCallback(cb)
            } catch (e: Exception) {
                // ignore
            }
        }
        networkCallback = null
        try {
            cm?.bindProcessToNetwork(null)
        } catch (e: Exception) {
            // ignore
        }
        boundNetwork = null
        if (!silent) {
            GlassesExplorerStore.setWifiConnected(false, "")
            GlassesExplorerStore.setWifiStatus("Wi-Fi 연결 해제됨")
        }
    }

    private fun isPrivateHost(host: String): Boolean {
        val parts = host.split(".")
        if (parts.size != 4) return false
        val nums = ArrayList<Int>()
        for (p in parts) {
            val n = p.toIntOrNull() ?: return false
            if (n !in 0..255) return false
            nums.add(n)
        }
        return nums[0] == 10 ||
            (nums[0] == 192 && nums[1] == 168) ||
            (nums[0] == 172 && nums[1] in 16..31)
    }

    fun normalizeBaseUrl(input: String): String? {
        var s = input.trim()
        if (s.isEmpty()) return null
        if (!s.startsWith("http://", true)) {
            if (s.startsWith("https://", true)) return null
            s = "http://$s"
        }
        val uri = try {
            URI(s)
        } catch (e: Exception) {
            return null
        }
        val host = uri.host ?: return null
        if (!isPrivateHost(host)) return null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "http://$host$port"
    }

    private fun readLimited(stream: InputStream?, max: Int): ByteArray {
        if (stream == null) return ByteArray(0)
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(1024)
        var total = 0
        try {
            while (total < max) {
                val n = stream.read(buf, 0, minOf(buf.size, max - total))
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
            }
        } catch (e: Exception) {
            // 부분만 읽음
        }
        return out.toByteArray()
    }

    private fun doGet(urlStr: String): RawResponse {
        val start = SystemClock.elapsedRealtime()
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            val net = boundNetwork
            val opened = if (net != null) net.openConnection(url) else url.openConnection()
            conn = opened as HttpURLConnection
            conn.connectTimeout = 2500
            conn.readTimeout = 2500
            conn.instanceFollowRedirects = false
            conn.requestMethod = "GET"
            conn.connect()
            val status = conn.responseCode
            val contentType = conn.contentType ?: ""
            val length = conn.contentLength
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val bytes = readLimited(stream, 4096)
            val body = String(bytes, Charsets.UTF_8)
            val preview = body.replace(Regex("\\s+"), " ").trim().take(200)
            RawResponse(
                HttpProbeResult(
                    url = urlStr,
                    status = status,
                    contentType = contentType,
                    length = length,
                    preview = preview,
                    elapsedMs = SystemClock.elapsedRealtime() - start,
                    error = null
                ),
                body
            )
        } catch (e: Exception) {
            RawResponse(
                HttpProbeResult(
                    url = urlStr,
                    status = 0,
                    contentType = "",
                    length = -1,
                    preview = "",
                    elapsedMs = SystemClock.elapsedRealtime() - start,
                    error = e.javaClass.simpleName + ": " + (e.message ?: "")
                ),
                ""
            )
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    private fun buildFileUrl(base: String, name: String, family: String?): String {
        val n = name.trim()
        return when {
            n.startsWith("http://") || n.startsWith("https://") -> n
            n.startsWith("/") -> base + n
            n.startsWith("DCIM/", ignoreCase = true) -> "$base/$n"
            family == "heycyan" -> "$base/files/$n"
            else -> "$base/DCIM/100HUNTI/$n"
        }
    }

    private fun tagValue(block: String, tag: String): String? {
        val m = Regex("<$tag>(.*?)</$tag>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(block)
        return m?.groupValues?.getOrNull(1)?.trim()
    }

    private fun parseFiles(path: String, base: String, body: String, family: String?): List<RemoteFileInfo> {
        val out = ArrayList<RemoteFileInfo>()
        if (body.isBlank()) return out
        val trimmed = body.trim()
        if (trimmed.contains("<File", ignoreCase = true)) {
            val blocks = Regex("<File>(.*?)</File>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .findAll(body)
            for (m in blocks) {
                val block = m.groupValues[1]
                val name = tagValue(block, "NAME") ?: continue
                val size = tagValue(block, "SIZE")?.toLongOrNull() ?: 0L
                val timecode = tagValue(block, "TIMECODE") ?: ""
                out.add(RemoteFileInfo(name, size, timecode, buildFileUrl(base, name, family)))
            }
        }
        if (trimmed.startsWith("{")) {
            try {
                val root = JSONObject(trimmed)
                val info = root.optJSONArray("info")
                if (info != null) {
                    for (i in 0 until info.length()) {
                        val item = info.optJSONObject(i) ?: continue
                        val files = item.optJSONArray("files") ?: continue
                        for (j in 0 until files.length()) {
                            val f = files.optJSONObject(j) ?: continue
                            val name = f.optString("name")
                            if (name.isBlank()) continue
                            out.add(
                                RemoteFileInfo(
                                    name = name,
                                    size = f.optLong("size", 0L),
                                    timecode = f.optString("createtimestr"),
                                    url = buildFileUrl(base, name, family)
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                // JSON 아님
            }
        }
        if (path.contains("media.config") && out.isEmpty() && !trimmed.startsWith("{") && !trimmed.contains("<File", ignoreCase = true)) {
            for (line in body.lines()) {
                val name = line.trim()
                if (name.isNotEmpty() && !name.contains("<")) {
                    out.add(RemoteFileInfo(name, 0L, "", buildFileUrl(base, name, family)))
                }
            }
        }
        return out
    }

    /** HTTP 경로 후보를 순차 GET. 결과는 스토어에 저장되고 로그에도 SYS 줄로 남는다. */
    fun probePaths(context: Context, baseInput: String, family: String?) {
        val base = normalizeBaseUrl(baseInput)
        if (base == null) {
            GlassesExplorerStore.setWifiStatus("사설 IP 주소만 입력할 수 있어요 (예: 192.168.169.1)")
            return
        }
        val results = ArrayList<HttpProbeResult>()
        val files = LinkedHashMap<String, RemoteFileInfo>()
        for (path in PROBE_PATHS) {
            val raw = doGet(base + path)
            results.add(raw.result)
            val r = raw.result
            if (r.status == 0) {
                GlassesExplorerStore.addSystem("HTTP GET ${r.url} → 오류: ${r.error}")
            } else {
                GlassesExplorerStore.addSystem(
                    "HTTP GET ${r.url} → ${r.status} · ${r.contentType} · ${r.length}B · ${r.elapsedMs}ms"
                )
                if (r.status in 200..299) {
                    for (f in parseFiles(path, base, raw.body, family)) {
                        if (!files.containsKey(f.url)) files[f.url] = f
                    }
                }
            }
            GlassesExplorerStore.setProbeResults(ArrayList(results))
        }
        GlassesExplorerStore.setRemoteFiles(ArrayList(files.values))
        val okCount = results.count { it.status in 200..299 }
        GlassesExplorerStore.setWifiStatus("HTTP 탐색 완료: 응답 $okCount/${results.size}개 경로, 파일 ${files.size}개")
    }

    fun downloadFile(context: Context, file: RemoteFileInfo): File? {
        val base = normalizeBaseUrl(file.url)
        if (base == null && !file.url.startsWith("http://")) {
            GlassesExplorerStore.setWifiStatus("사설 IP 주소가 아니어서 다운로드하지 않았어요")
            return null
        }
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(file.url)
            val host = url.host ?: ""
            if (!isPrivateHost(host)) {
                GlassesExplorerStore.setWifiStatus("사설 IP 주소가 아니어서 다운로드하지 않았어요")
                return null
            }
            val net = boundNetwork
            val opened = if (net != null) net.openConnection(url) else url.openConnection()
            conn = opened as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 10000
            conn.instanceFollowRedirects = false
            conn.requestMethod = "GET"
            conn.connect()
            val status = conn.responseCode
            if (status !in 200..299) {
                GlassesExplorerStore.addSystem("파일 다운로드 실패 HTTP $status: ${file.name}")
                return null
            }
            val dir = context.getExternalFilesDir("glasses_logs")?.let { File(it, "downloads") }
                ?: File(context.filesDir, "glasses_logs/downloads")
            if (!dir.exists()) dir.mkdirs()
            val safeName = file.name.substringAfterLast('/')
                .replace(Regex("[^A-Za-z0-9._가-힣-]"), "_")
                .ifBlank { "file_${System.currentTimeMillis()}" }
            val outFile = File(dir, safeName)
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                    }
                    output.flush()
                }
            }
            GlassesExplorerStore.setLastSavedPath(outFile.absolutePath)
            GlassesExplorerStore.addSystem("파일 저장: ${outFile.absolutePath} (${outFile.length()}B) ← ${file.url}")
            outFile
        } catch (e: Exception) {
            GlassesExplorerStore.addSystem("파일 다운로드 오류: ${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }
}
