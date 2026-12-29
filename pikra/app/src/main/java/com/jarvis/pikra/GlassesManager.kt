package com.jarvis.pikra

import android.Manifest
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 피크라의 스마트 안경 BLE 연결 관리 (HeyCyan 계열 + EyeVue 계열 후보 모두 지원).
 *
 * 목적: 동반 앱 대신 피크라가 안경에 BLE로 붙어 있는다.
 * 안경 설명서: "앱에 연결되지 않은 상태가 3분 지속되면 자동으로 꺼진다" → BLE 연결을 유지해 자동 꺼짐이 막히는지 실기 확인.
 *
 * - 연결은 PikraService(포그라운드 서비스) 수명 동안 유지되고, Activity를 닫아도 끊기지 않는다.
 * - 끊기면 2→5→10→20→30초 간격으로 자동 재연결한다.
 * - 두 계열 후보를 모두 시도한다:
 *     · HeyCyan: de5bf728 / write de5bf72a / notify de5bf729. 프레임 [BC][cmd][len LE16][crc LE16][payload].
 *     · EyeVue: aa12 / write aa13 / notify aa14. 프레임 [AB 55][len BE16][cmd][payload][crc].
 *   GATT 서비스 탐색에서 어느 쪽이 보이는지로 계열을 고르고, 보이지 않으면 명령 채널이 있을 때 두 계열 프레임을 차례로 시도한다.
 * - 배터리: HeyCyan 0x42 프레임 / EyeVue 0x17·0x53 응답, 표준 0x2A19 읽기.
 * - 사진/동영상/삭제 명령: 음성 명령·피클 채팅 신호(pikra:photo 등)에서 호출된다.
 * - Wi-Fi 전송: BLE로 Wi-Fi 정보를 요청(HeyCyan 0x41 모드 04 / EyeVue 0x39 AP)하고 응답(SSID·비번·IP)을 GlassesWifi에 넘긴다.
 * - 음량(0x51) 제어는 페이로드 형식이 연구 노트에서 확인되지 않아 넣지 않았다.
 */
object GlassesManager {

    private const val PREFS = "pikra_glasses"
    private const val KEY_MAC = "auto_mac"
    private const val KEY_NAME = "auto_name"
    private const val KEY_AUTO = "auto_connect"
    private const val KEY_LAST_ACTION = "last_action"
    private const val KEY_LAST_ACTION_AT = "last_action_at"

    private const val UUID_HC_SERVICE = "de5bf728-d711-4e47-af26-65e3012a5dc7"
    private const val UUID_HC_WRITE = "de5bf72a-d711-4e47-af26-65e3012a5dc7"
    private const val UUID_HC_NOTIFY = "de5bf729-d711-4e47-af26-65e3012a5dc7"
    private const val UUID_EV_SERVICE = "0000aa12-0000-1000-8000-00805f9b34fb"
    private const val UUID_EV_WRITE = "0000aa13-0000-1000-8000-00805f9b34fb"
    private const val UUID_EV_NOTIFY = "0000aa14-0000-1000-8000-00805f9b34fb"
    private const val UUID_BATT_LEVEL = "00002a19-0000-1000-8000-00805f9b34fb"
    private const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    private const val SCAN_DURATION_MS = 10_000L
    private const val OP_TIMEOUT_MS = 4_000L
    private const val CONNECT_TIMEOUT_MS = 12_000L
    private const val SUPERVISE_INTERVAL_MS = 2_000L
    private const val HEARTBEAT_INTERVAL_MS = 20_000L
    private const val BATTERY_POLL_INTERVAL_MS = 60_000L
    private val RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L)

    const val FAMILY_HEYCYAN = "heycyan"
    const val FAMILY_EYEVUE = "eyevue"
    const val FAMILY_UNKNOWN = "unknown"

    /** HeyCyan 배터리 조회(0x42) 프레임. 응답 payload는 [percent, charging] 후보(연구 노트 A-2). */
    private val FRAME_BATTERY = byteArrayOf(0xBC.toByte(), 0x42, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte())

    /** HeyCyan 하트비트(0x45) 프레임. */
    private val FRAME_HEARTBEAT = byteArrayOf(0xBC.toByte(), 0x45, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte())

    /** 안경에 보내는 명령 종류(음성·채팅 신호 공용). */
    enum class GlassesCommand(val label: String, val signal: String) {
        PHOTO("사진 찍는 중…", "pikra:photo"),
        VIDEO_START("동영상 찍는 중…", "pikra:video-start"),
        VIDEO_STOP("정지했어요", "pikra:video-stop"),
        /** "이거 뭐야?" — 안경으로 사진을 찍고 피크라 자체 Gemini로 설명해 안경 스피커로 읽어 준다. */
        EXPLAIN("사진 찍고 설명하는 중…", "pikra:explain"),
        /** "방금 찍은 사진 삭제" — 안경에서 방금 찍은 사진 1장을 지우고 결과를 말로 알린다. */
        DELETE_LAST("방금 찍은 사진 삭제 중…", "pikra:delete-last")
    }

    data class FoundDevice(
        val name: String,
        val mac: String,
        val rssi: Int,
        val heycyanAdvertised: Boolean,
        val eyevueAdvertised: Boolean,
        val lastSeenMs: Long
    )

    // ---- Activity·진단이 읽는 상태 (어느 스레드에서 써도 되게 @Volatile) ----

    @Volatile var serviceActive: Boolean = false

    /** "disconnected" / "connecting" / "connected" */
    @Volatile var connectionState: String = "disconnected"

    @Volatile var statusText: String = "안경 연결 안 됨 — '안경 찾기'를 눌러 주세요"

    @Volatile var activeName: String = ""
    @Volatile var activeMac: String = ""
    @Volatile var familyText: String = ""
    @Volatile var serviceListText: String = ""

    /** "heycyan" / "eyevue" / "unknown" / "" (아직 탐색 전) */
    @Volatile var family: String = ""

    /** 배터리 %(0~100). -1이면 아직 확인 전. */
    @Volatile var batteryPercent: Int = -1
    @Volatile var batteryCharging: Boolean = false

    /** 배터리 응답으로 받은 원문 hex(파싱 성공·실패와 무관하게 진단 로그용으로 남긴다). */
    @Volatile var batteryRawHex: String = ""
    @Volatile var batteryUpdatedAt: Long = 0L

    @Volatile var lastNotifyHex: String = ""
    @Volatile var lastNotifyAt: Long = 0L

    /** 마지막으로 보낸 명령 프레임(진단 로그용). */
    @Volatile var lastTxHex: String = ""
    @Volatile var lastTxName: String = ""
    @Volatile var lastTxAt: Long = 0L

    /** 마지막 안경 명령 결과 문구(화면 표시용: "동영상 찍는 중…", "정지했어요", 실패 안내 등). */
    @Volatile var lastActionText: String = ""
    @Volatile var lastActionAt: Long = 0L

    /** 음성으로 동영상 녹화를 시작한 뒤 '그만/정지' 단독 말을 정지로 받아 줄지 판단하는 플래그. */
    @Volatile var videoActive: Boolean = false

    /** BLE Wi-Fi 정보 응답(SSID/비번/IP) — GlassesWifi가 콜백을 걸고 기다린다. */
    @Volatile var onWifiInfo: ((ssid: String, pass: String, ip: String) -> Unit)? = null
    @Volatile var wifiSsid: String = ""
    @Volatile var wifiPass: String = ""
    @Volatile var wifiIp: String = ""

    /** 안경이 0x73 0x08 알림으로 알려 준 Wi-Fi IP 전용 콜백(이미 늦게 온 뒤에도 wifiIp에 남는다). */
    @Volatile var onWifiIp: ((ip: String) -> Unit)? = null
    @Volatile var lastWifiIpNotifyAt: Long = 0L
    /** 0x73 0x09 P2P/Wi-Fi 오류 코드 (255=0xFF는 흔한 잡음 — 중단하지 않음). */
    @Volatile var lastWifiErrorCode: Int = -1
    @Volatile var lastWifiErrorAt: Long = 0L

    /**
     * 안경 뒤쪽 터치 키(0x59 GPT_UPLOAD 프레임) 콜백 — PikraService가 등록해 피클 통화를 연다.
     * 안경이 버튼을 누르면 0x59 스트림(40바이트 패킷)을 연달아 보내므로 첫 패킷에서만 부른다.
     */
    @Volatile var onGlassesButton: (() -> Unit)? = null

    /**
     * 0x59(GPT_UPLOAD) 프레임의 페이로드(6바이트 헤더 뒤 = N x 40바이트 Opus 패킷) — 절전 대기 중
     * 안경 마이크 스트림에서 '사진 찍어' 같은 음성 명령을 알아듣는 데 쓴다. bleHandler 스레드에서 불리므로
     * 받는 쪽이 직접 동기화해야 한다. 예전(안경 버튼으로 통화 열기)을 쓰지 않을 때는 null.
     */
    @Volatile var onGlassesAudioFrame: ((payload: ByteArray) -> Unit)? = null

    /** 마지막으로 안경 버튼(0x59)을 감지한 시각(진단 로그용). */
    @Volatile var lastButtonAt: Long = 0L
    @Volatile var lastButtonHex: String = ""
    private var lastButtonDispatchAt: Long = 0L

    /** 마지막으로 안경 내장 음성 녹음 시작(0x73 03 01) / 종료(0x73 0A 01)를 본 시각(진단 로그용). */
    @Volatile var lastRecordingStartAt: Long = 0L
    @Volatile var lastRecordingStopAt: Long = 0L

    /** 안경 사진 촬영 완료 알림(0x73 01 계열)을 마지막으로 본 시각과 원문(진단 로그용). */
    @Volatile var lastPhotoEventAt: Long = 0L
    @Volatile var lastPhotoEventHex: String = ""

    /**
     * 마지막으로 받은 `0x73 0x12` 볼륨·모드 프레임의 값(진단 근거용).
     * 2026-12-29: 종료 차임이 `출력=블루투스(A2DP)(W630_3224)`로 나갔는데도 안경에서 안 들려,
     * 통화 직후 안경이 통화 모드(02)에 머물러 A2DP 미디어 소리를 내지 않는지 확인하려고 보관한다.
     */
    @Volatile var lastVolumeModeAt: Long = 0L
    @Volatile var lastVolumeMode: Int = -1
    @Volatile var lastMusicCur: Int = -1
    @Volatile var lastMusicMax: Int = -1
    @Volatile var lastCallCur: Int = -1
    @Volatile var lastCallMax: Int = -1
    @Volatile var lastSysCur: Int = -1
    @Volatile var lastSysMax: Int = -1
    @Volatile var lastVolumeModeHex: String = ""

    /** 안경 BLE 알림 구독이 끝나 실제로 연결된 순간 콜백 — 매일 자동 가져오기 트리거용. */
    @Volatile var onConnected: (() -> Unit)? = null

    @Volatile var scanning: Boolean = false
    @Volatile var scanMessage: String = ""

    @Volatile var savedMac: String = ""
    @Volatile var savedName: String = ""
    @Volatile var autoConnect: Boolean = false

    // ---- 짧은 진단 로그(안경 명령·응답) ----
    private val logLines = ArrayDeque<String>()
    private const val MAX_LOG_LINES = 60

    fun appendLog(line: String) {
        synchronized(logLines) {
            logLines.addLast(line)
            while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
        }
    }

    fun logSnapshot(): List<String> = synchronized(logLines) { logLines.toList() }

    private fun nowTime(ms: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(ms))

    private val foundDevices = ArrayList<FoundDevice>()

    fun snapshotDevices(): List<FoundDevice> = synchronized(foundDevices) {
        foundDevices.sortedWith(
            compareByDescending<FoundDevice> { it.heycyanAdvertised || it.eyevueAdvertised }
                .thenByDescending { it.name.isNotBlank() }
                .thenByDescending { it.rssi }
        )
    }

    // ---- 내부 ----

    private var appContext: Context? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var bleThread: HandlerThread? = null
    private var bleHandler: Handler? = null

    // 아래 GATT 상태는 bleHandler 스레드에서만 만진다.
    private var gatt: BluetoothGatt? = null

    @Volatile private var connected = false
    @Volatile private var connecting = false

    // 아래 제어 플래그는 main 스레드에서 만진다(일부는 ble 스레드가 읽으므로 @Volatile).
    @Volatile private var wantConnected = false
    private var supervising = false
    private var retryIndex = 0
    private var nextRetryAt = 0L
    private var nextHeartbeatAt = 0L
    private var nextBatteryPollAt = 0L
    @Volatile private var subscribed = false
    @Volatile private var writeCharUuid: String? = null
    @Volatile private var notifyCharUuid: String? = null
    @Volatile private var hcWriteCharUuid: String? = null
    @Volatile private var evWriteCharUuid: String? = null

    private sealed class Op {
        data class Write(val charUuid: String, val bytes: ByteArray, val writeType: Int) : Op()
        data class Read(val charUuid: String) : Op()
        data class Subscribe(val charUuid: String, val indicate: Boolean) : Op()
    }

    private val opQueue = ArrayDeque<Op>()
    private var opInFlight: Op? = null

    private val opTimeoutRunnable = Runnable {
        opInFlight = null
        startNextOp()
    }

    private val connectTimeoutRunnable = Runnable {
        val g = gatt ?: return@Runnable
        if (connecting) {
            connecting = false
            connected = false
            try {
                g.disconnect()
            } catch (_: Exception) {
            }
            try {
                g.close()
            } catch (_: Exception) {
            }
            gatt = null
            scheduleRetry("연결 시간 초과")
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
            ensureBleHandler()
            loadPrefs()
        }
    }

    private fun ensureBleHandler(): Handler {
        bleHandler?.let { return it }
        val t = HandlerThread("pikra-glasses")
        t.start()
        bleThread = t
        val h = Handler(t.looper)
        bleHandler = h
        return h
    }

    private fun loadPrefs() {
        val ctx = appContext ?: return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        savedMac = p.getString(KEY_MAC, "") ?: ""
        savedName = p.getString(KEY_NAME, "") ?: ""
        autoConnect = p.getBoolean(KEY_AUTO, false)
        if (savedMac.isNotBlank()) activeMac = savedMac
        if (savedName.isNotBlank()) activeName = savedName
        if (lastActionText.isBlank()) {
            lastActionText = p.getString(KEY_LAST_ACTION, "") ?: ""
            lastActionAt = p.getLong(KEY_LAST_ACTION_AT, 0L)
        }
    }

    private fun savePrefs(mac: String, name: String, auto: Boolean) {
        val ctx = appContext ?: return
        savedMac = mac
        savedName = name
        autoConnect = auto
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MAC, mac)
            .putString(KEY_NAME, name)
            .putBoolean(KEY_AUTO, auto)
            .apply()
    }

    private fun saveLastAction(text: String, at: Long) {
        val ctx = appContext ?: return
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_LAST_ACTION, text)
                .putLong(KEY_LAST_ACTION_AT, at)
                .apply()
        } catch (_: Exception) {
        }
    }

    private fun adapter() = try {
        val ctx = appContext ?: return null
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    } catch (_: Exception) {
        null
    }

    fun requiredBlePermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun hasBlePermissions(context: Context): Boolean {
        val perms = requiredBlePermissions()
        return perms.all {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun isBluetoothEnabled(): Boolean = try {
        adapter()?.isEnabled == true
    } catch (_: SecurityException) {
        false
    } catch (_: Exception) {
        false
    }

    fun isSupported(): Boolean = adapter() != null

    // ---------------- 프레임 빌더 (연구 노트의 형식만 사용) ----------------

    /** CRC16/MODBUS — 다항식 0xA001(반사), init 0xFFFF. 연구 노트 HeyCyan 예시(02 01 01 → 0x5010)와 일치. */
    fun crc16Modbus(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        return crc and 0xFFFF
    }

    /** HeyCyan 프레임: [0xBC][cmd][len_lo][len_hi][crc_lo][crc_hi][payload...]. payload 없으면 CRC=FF FF. */
    fun buildHeyCyanFrame(cmd: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(6 + payload.size)
        out[0] = 0xBC.toByte()
        out[1] = (cmd and 0xFF).toByte()
        out[2] = (payload.size and 0xFF).toByte()
        out[3] = ((payload.size ushr 8) and 0xFF).toByte()
        if (payload.isEmpty()) {
            out[4] = 0xFF.toByte()
            out[5] = 0xFF.toByte()
        } else {
            val crc = crc16Modbus(payload)
            out[4] = (crc and 0xFF).toByte()
            out[5] = ((crc ushr 8) and 0xFF).toByte()
        }
        System.arraycopy(payload, 0, out, 6, payload.size)
        return out
    }

    /** EyeVue 프레임: [AB 55][len_hi][len_lo][cmd][payload...][crc]. len = payload.size + 2, crc = (cmd + sum(payload)) & 0xFF. */
    fun buildEyeVueFrame(cmd: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 2
        val out = ByteArray(5 + payload.size + 1)
        out[0] = 0xAB.toByte()
        out[1] = 0x55
        out[2] = ((len ushr 8) and 0xFF).toByte()
        out[3] = (len and 0xFF).toByte()
        out[4] = (cmd and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 5, payload.size)
        var sum = cmd and 0xFF
        for (b in payload) sum += (b.toInt() and 0xFF)
        out[5 + payload.size] = (sum and 0xFF).toByte()
        return out
    }

    /** 명령 종류별 프레임 — HeyCyan은 0x41 모드 01/02/03(연구 노트 243행), EyeVue는 0x22/0x23/0x24. */
    fun frameFor(kind: GlassesCommand, fam: String): ByteArray? = when (fam) {
        FAMILY_HEYCYAN -> when (kind) {
            GlassesCommand.PHOTO -> buildHeyCyanFrame(0x41, byteArrayOf(0x02, 0x01, 0x01))
            GlassesCommand.VIDEO_START -> buildHeyCyanFrame(0x41, byteArrayOf(0x02, 0x01, 0x02))
            GlassesCommand.VIDEO_STOP -> buildHeyCyanFrame(0x41, byteArrayOf(0x02, 0x01, 0x03))
            GlassesCommand.EXPLAIN, GlassesCommand.DELETE_LAST -> null
        }
        FAMILY_EYEVUE -> when (kind) {
            GlassesCommand.PHOTO -> buildEyeVueFrame(0x22, byteArrayOf(0x31))
            GlassesCommand.VIDEO_START -> buildEyeVueFrame(0x23, byteArrayOf(0x00))
            GlassesCommand.VIDEO_STOP -> buildEyeVueFrame(0x24, byteArrayOf(0x00))
            GlassesCommand.EXPLAIN, GlassesCommand.DELETE_LAST -> null
        }
        else -> null
    }

    // ---------------- 스캔 ----------------

    private val scanSettings: ScanSettings by lazy {
        ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()
    }

    private val scanStopRunnable = Runnable { stopScan() }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handleScanResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (r in results) handleScanResult(r)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            scanMessage = "스캔 실패 (errorCode=$errorCode)"
            mainHandler.removeCallbacks(scanStopRunnable)
        }
    }

    private fun handleScanResult(result: ScanResult) {
        val device = result.device ?: return
        val mac = try {
            device.address
        } catch (_: SecurityException) {
            return
        }
        var name = result.scanRecord?.deviceName ?: ""
        if (name.isBlank()) {
            name = try {
                device.name ?: ""
            } catch (_: SecurityException) {
                ""
            }
        }
        val uuids = result.scanRecord?.serviceUuids?.map { it.uuid.toString().lowercase() } ?: emptyList()
        val hey = uuids.any { it.startsWith("de5bf728") || it.startsWith("de5bf729") || it.startsWith("de5bf72a") }
        val ev = uuids.any { it.startsWith("0000aa12") || it.startsWith("0000aa13") || it.startsWith("0000aa14") }
        val entry = FoundDevice(name.trim(), mac, result.rssi, hey, ev, SystemClock.elapsedRealtime())
        synchronized(foundDevices) {
            val idx = foundDevices.indexOfFirst { it.mac == mac }
            if (idx >= 0) {
                val old = foundDevices[idx]
                foundDevices[idx] = entry.copy(
                    name = entry.name.ifBlank { old.name },
                    heycyanAdvertised = old.heycyanAdvertised || entry.heycyanAdvertised,
                    eyevueAdvertised = old.eyevueAdvertised || entry.eyevueAdvertised
                )
            } else if (foundDevices.size < 60) {
                foundDevices.add(entry)
            }
        }
    }

    fun startScan(context: Context) {
        init(context)
        val app = appContext ?: return
        if (scanning) return
        if (!hasBlePermissions(app)) {
            scanMessage = "블루투스 권한이 필요해요"
            return
        }
        if (!isSupported()) {
            scanMessage = "이 기기는 Bluetooth LE를 지원하지 않아요"
            return
        }
        if (!isBluetoothEnabled()) {
            scanMessage = "Bluetooth가 꺼져 있어요. 설정에서 켜 주세요."
            return
        }
        val ad = adapter() ?: return
        synchronized(foundDevices) { foundDevices.clear() }
        scanMessage = "안경을 찾는 중… (10초)"
        try {
            val scanner = ad.bluetoothLeScanner
            if (scanner == null) {
                scanMessage = "BLE 스캐너를 열 수 없어요"
                return
            }
            scanner.startScan(null, scanSettings, scanCallback)
            scanning = true
            mainHandler.removeCallbacks(scanStopRunnable)
            mainHandler.postDelayed(scanStopRunnable, SCAN_DURATION_MS)
        } catch (_: SecurityException) {
            scanMessage = "블루투스 권한이 필요해요"
        } catch (e: Exception) {
            scanMessage = "스캔 시작 실패: ${e.javaClass.simpleName}"
        }
    }

    fun stopScan() {
        mainHandler.removeCallbacks(scanStopRunnable)
        if (!scanning) return
        scanning = false
        try {
            adapter()?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        if (scanMessage.startsWith("안경을 찾는 중")) {
            scanMessage = "찾기 끝 — 목록에서 안경을 골라 '연결'을 눌러 주세요"
        }
    }

    // ---------------- 연결 ----------------

    fun connect(context: Context, mac: String, name: String) {
        init(context)
        val app = appContext ?: return
        stopScan()
        savePrefs(mac, name, auto = true)
        activeMac = mac
        if (name.isNotBlank()) activeName = name
        if (!hasBlePermissions(app)) {
            statusText = "블루투스 권한이 필요해요"
            return
        }
        wantConnected = true
        retryIndex = 0
        nextRetryAt = 0L
        ensureSupervisor()
        bleHandler?.post {
            // 다른 안경에 붙어 있었거나 다시 연결하는 경우: 기존 연결을 정리하고 새로 연결한다.
            disconnectInternal("다시 연결 중…")
            connectInternal(mac)
        }
    }

    /** 저장된 마지막 안경에 다시 연결(스캔 없이). */
    fun reconnectSaved(context: Context) {
        init(context)
        if (savedMac.isBlank()) {
            statusText = "저장된 안경이 없어요 — 먼저 '안경 찾기'를 눌러 주세요"
            return
        }
        connect(context, savedMac, savedName)
    }

    fun disconnect() {
        wantConnected = false
        savePrefs(savedMac, savedName, auto = false)
        nextRetryAt = 0L
        supervising = false
        mainHandler.removeCallbacks(superviseRunnable)
        bleHandler?.post { disconnectInternal("연결 해제됨 (수동)") }
    }

    /** '배터리 확인' 버튼: 지금 연결돼 있으면 계열에 맞는 배터리 조회 프레임을 보낸다. */
    fun requestBattery(context: Context) {
        init(context)
        if (!connected) {
            statusText = "안경이 연결돼 있지 않아 배터리를 확인할 수 없어요"
            return
        }
        val w = writeCharUuid
        if (w == null) {
            statusText = "연결됨 (${familyText.ifBlank { "명령 채널 없음" }} · 배터리 항목 없음)"
            return
        }
        when (family) {
            FAMILY_EYEVUE -> sendFrameToChar(w, buildEyeVueFrame(0x17, byteArrayOf(0x00)), "배터리 조회(EyeVue)")
            else -> sendFrameToChar(w, FRAME_BATTERY, "배터리 조회(HeyCyan)")
        }
    }

    /** PikraService 시작 시: 감시 루프를 켜고, 자동 연결 설정이면 저장된 안경에 붙는다. */
    fun onServiceStarted(context: Context) {
        init(context)
        serviceActive = true
        ensureSupervisor()
        if (autoConnect && savedMac.isNotBlank() && hasBlePermissions(context)) {
            wantConnected = true
            retryIndex = 0
            nextRetryAt = 0L
        }
    }

    /** PikraService 종료 시: 연결을 닫되 '다음에 자동 연결' 설정·저장된 MAC은 유지. */
    fun onServiceStopped() {
        serviceActive = false
        wantConnected = false
        supervising = false
        mainHandler.removeCallbacks(superviseRunnable)
        nextRetryAt = 0L
        bleHandler?.post { disconnectInternal("피크라 대기 — 안경 연결 해제") }
    }

    private val superviseRunnable: Runnable = Runnable {
        superviseTick()
        if (supervising) mainHandler.postDelayed(superviseRunnable, SUPERVISE_INTERVAL_MS)
    }

    private fun ensureSupervisor() {
        if (supervising) return
        supervising = true
        mainHandler.removeCallbacks(superviseRunnable)
        mainHandler.post(superviseRunnable)
    }

    private fun superviseTick() {
        val ctx = appContext ?: return
        if (!serviceActive && !wantConnected) {
            supervising = false
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (wantConnected && !connected && !connecting && now >= nextRetryAt) {
            if (!hasBlePermissions(ctx)) {
                statusText = "블루투스 권한이 필요해요"
                nextRetryAt = now + 5_000L
            } else if (!isBluetoothEnabled()) {
                statusText = "Bluetooth가 꺼져 있어요 — 켜지면 자동 연결"
                nextRetryAt = now + 3_000L
            } else {
                val mac = activeMac.ifBlank { savedMac }
                if (mac.isNotBlank()) {
                    bleHandler?.post { connectInternal(mac) }
                }
            }
        }
        if (connected) {
            val fam = family
            if (subscribed && fam == FAMILY_HEYCYAN && now >= nextHeartbeatAt) {
                nextHeartbeatAt = now + HEARTBEAT_INTERVAL_MS
                val w = writeCharUuid
                if (w != null) enqueueOp(Op.Write(w, FRAME_HEARTBEAT, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
            }
            if (subscribed && now >= nextBatteryPollAt) {
                nextBatteryPollAt = now + BATTERY_POLL_INTERVAL_MS
                val w = writeCharUuid
                if (w != null) {
                    if (fam == FAMILY_EYEVUE) {
                        enqueueOp(Op.Write(w, buildEyeVueFrame(0x17, byteArrayOf(0x00)), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
                    } else {
                        enqueueOp(Op.Write(w, FRAME_BATTERY, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
                    }
                }
            }
        }
    }

    private fun connectInternal(mac: String) {
        val ctx = appContext ?: return
        if (connecting || connected) return
        connecting = true
        connectionState = "connecting"
        val label = activeName.ifBlank { savedName.ifBlank { mac } }
        statusText = "안경 연결 중… ($label)"
        opQueue.clear()
        opInFlight = null
        bleHandler?.removeCallbacks(opTimeoutRunnable)
        bleHandler?.removeCallbacks(connectTimeoutRunnable)
        try {
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        subscribed = false
        writeCharUuid = null
        notifyCharUuid = null
        hcWriteCharUuid = null
        evWriteCharUuid = null
        serviceListText = ""
        familyText = ""
        family = ""
        try {
            val device = adapter()?.getRemoteDevice(mac)
            if (device == null) {
                connecting = false
                scheduleRetry("기기를 찾을 수 없어요: $mac")
                return
            }
            val g = device.connectGatt(ctx, false, gattCallback, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
            if (g == null) {
                connecting = false
                scheduleRetry("연결을 시작하지 못했어요")
            } else {
                gatt = g
                bleHandler?.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
            }
        } catch (_: SecurityException) {
            connecting = false
            scheduleRetry("블루투스 권한이 필요해요")
        } catch (e: Exception) {
            connecting = false
            scheduleRetry("연결 실패: ${e.javaClass.simpleName}")
        }
    }

    private fun scheduleRetry(reason: String) {
        if (!wantConnected) {
            connectionState = "disconnected"
            statusText = reason
            return
        }
        val delay = RETRY_DELAYS_MS[retryIndex.coerceAtMost(RETRY_DELAYS_MS.size - 1)]
        retryIndex++
        nextRetryAt = SystemClock.elapsedRealtime() + delay
        connectionState = "disconnected"
        statusText = "$reason — ${delay / 1000}초 후 자동 재연결"
    }

    private fun disconnectInternal(reason: String) {
        bleHandler?.removeCallbacks(connectTimeoutRunnable)
        bleHandler?.removeCallbacks(opTimeoutRunnable)
        connecting = false
        connected = false
        subscribed = false
        writeCharUuid = null
        notifyCharUuid = null
        hcWriteCharUuid = null
        evWriteCharUuid = null
        videoActive = false
        opQueue.clear()
        opInFlight = null
        val g = gatt
        gatt = null
        if (g != null) {
            try {
                g.disconnect()
            } catch (_: Exception) {
            }
            try {
                g.close()
            } catch (_: Exception) {
            }
        }
        connectionState = "disconnected"
        statusText = reason
        batteryPercent = -1
        batteryCharging = false
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            bleHandler?.post {
                if (gatt !== g) {
                    try {
                        g.close()
                    } catch (_: Exception) {
                    }
                    return@post
                }
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    bleHandler?.removeCallbacks(connectTimeoutRunnable)
                    connecting = false
                    connected = true
                    retryIndex = 0
                    connectionState = "connected"
                    try {
                        val dev = g.device
                        val mac = try {
                            dev.address
                        } catch (_: SecurityException) {
                            activeMac
                        }
                        if (mac.isNotBlank()) activeMac = mac
                        val n = try {
                            dev.name
                        } catch (_: SecurityException) {
                            null
                        }
                        if (!n.isNullOrBlank()) {
                            activeName = n
                            savedName = n
                        }
                    } catch (_: Exception) {
                    }
                    statusText = "연결됨 · 서비스 확인 중…"
                    try {
                        g.discoverServices()
                    } catch (_: Exception) {
                        connected = false
                        scheduleRetry("서비스 탐색 실패")
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    connecting = false
                    connected = false
                    subscribed = false
                    writeCharUuid = null
                    notifyCharUuid = null
                    hcWriteCharUuid = null
                    evWriteCharUuid = null
                    videoActive = false
                    opQueue.clear()
                    opInFlight = null
                    bleHandler?.removeCallbacks(opTimeoutRunnable)
                    bleHandler?.removeCallbacks(connectTimeoutRunnable)
                    try {
                        g.close()
                    } catch (_: Exception) {
                    }
                    if (gatt === g) gatt = null
                    batteryPercent = -1
                    batteryCharging = false
                    scheduleRetry(
                        if (status == BluetoothGatt.GATT_SUCCESS) "안경 연결 끊김"
                        else "안경 연결 끊김 (status=$status)"
                    )
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            bleHandler?.post {
                if (gatt !== g) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    serviceListText = "서비스 탐색 실패 (status=$status)"
                    statusText = "연결됨 (서비스 탐색 실패 — 연결은 유지)"
                    return@post
                }
                val services = g.services.orEmpty()
                val shortList = services.map { shortUuid(it.uuid.toString()) }.distinct()
                serviceListText = shortList.joinToString(", ")
                val hasHc = services.any { it.uuid.toString().equals(UUID_HC_SERVICE, true) }
                val hasEyeVue = services.any { it.uuid.toString().lowercase().startsWith("0000aa12") }
                hcWriteCharUuid = if (hasHc) findChar(g, UUID_HC_WRITE)?.uuid?.toString()?.lowercase() else null
                evWriteCharUuid = if (hasEyeVue) findChar(g, UUID_EV_WRITE)?.uuid?.toString()?.lowercase() else null
                family = when {
                    hasHc -> FAMILY_HEYCYAN
                    hasEyeVue -> FAMILY_EYEVUE
                    else -> FAMILY_UNKNOWN
                }
                familyText = when {
                    hasHc && hasEyeVue -> "HeyCyan(DE5BF728)+EyeVue(AA12) 계열"
                    hasHc -> "HeyCyan(DE5BF728) 계열"
                    hasEyeVue -> "EyeVue(AA12) 계열"
                    else -> "계열 미확인"
                }
                appendLog("${nowTime()} GATT 서비스: $serviceListText · 계열: $familyText")
                if (hasHc) {
                    writeCharUuid = hcWriteCharUuid
                    notifyCharUuid = findChar(g, UUID_HC_NOTIFY)?.uuid?.toString()?.lowercase()
                } else if (hasEyeVue) {
                    writeCharUuid = evWriteCharUuid
                    notifyCharUuid = findChar(g, UUID_EV_NOTIFY)?.uuid?.toString()?.lowercase()
                }
                val battChar = findChar(g, UUID_BATT_LEVEL)
                if (battChar != null) {
                    enqueueOp(Op.Read(battChar.uuid.toString().lowercase()))
                }
                val notifyUuid = notifyCharUuid
                if (notifyUuid != null) {
                    statusText = "연결됨 ($familyText)"
                    enqueueOp(Op.Subscribe(notifyUuid, indicate = false))
                } else {
                    statusText = "연결됨 ($familyText · 명령 채널 없음, 연결 유지)"
                }
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleNotify(characteristic, value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: ByteArray(0)
            handleNotify(characteristic, value)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            handleRead(characteristic, value, status)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: ByteArray(0)
            handleRead(characteristic, value, status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            bleHandler?.post {
                if (gatt !== g) return@post
                if (opInFlight is Op.Write) completeOp()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            bleHandler?.post {
                if (gatt !== g) return@post
                val op = opInFlight
                if (op is Op.Subscribe) {
                    val ok = status == BluetoothGatt.GATT_SUCCESS
                    subscribed = ok
                    if (ok) {
                        statusText = "연결됨 ($familyText) · 배터리 확인 중…"
                        val now = SystemClock.elapsedRealtime()
                        nextHeartbeatAt = now + HEARTBEAT_INTERVAL_MS
                        nextBatteryPollAt = now + BATTERY_POLL_INTERVAL_MS
                        // 안경 BLE 연결이 완료됨 — 매일 자동 가져오기 트리거(날짜가 바뀌었거나 대기 플래그가 있으면 실행).
                        try {
                            val cb = onConnected
                            if (cb != null) mainHandler.post { cb() }
                            else appContext?.let { c -> PikraAutoSync.maybeRun(c, "안경 연결") }
                        } catch (_: Exception) {
                        }
                        val w = writeCharUuid
                        if (w != null) {
                            val frame = if (family == FAMILY_EYEVUE) {
                                buildEyeVueFrame(0x17, byteArrayOf(0x00))
                            } else {
                                FRAME_BATTERY
                            }
                            enqueueOp(Op.Write(w, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
                        }
                    } else {
                        statusText = "연결됨 ($familyText · 알림 구독 실패 status=$status)"
                    }
                    completeOp()
                }
            }
        }
    }

    private fun handleNotify(c: BluetoothGattCharacteristic, value: ByteArray) {
        val hex = toHex(value)
        lastNotifyHex = hex
        lastNotifyAt = System.currentTimeMillis()
        bleHandler?.post {
            if (value.isEmpty()) return@post
            val b0 = value[0].toInt() and 0xFF
            when {
                b0 == 0xBC -> parseHeyCyanFrame(value, hex)
                b0 == 0xAC && value.size >= 2 && (value[1].toInt() and 0xFF) == 0x55 -> parseEyeVueFrame(value, hex)
                else -> appendLog("${nowTime()} 알 수 없는 notify: ${hex.take(120)}")
            }
        }
    }

    private fun handleRead(c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        val uuid = c.uuid.toString().lowercase()
        val hex = toHex(value)
        bleHandler?.post {
            if (status == BluetoothGatt.GATT_SUCCESS && uuid.startsWith("00002a19") && value.isNotEmpty()) {
                val p = value[0].toInt() and 0xFF
                if (p in 0..100) {
                    batteryPercent = p
                    batteryCharging = false
                    batteryRawHex = "2A19: $hex"
                    batteryUpdatedAt = System.currentTimeMillis()
                    if (connected && subscribed) statusText = connectedStatusText()
                }
            }
            val op = opInFlight
            if (op is Op.Read && op.charUuid.equals(uuid, true)) completeOp()
        }
    }

    /**
     * HeyCyan notify 프레임 해석: [0xBC][cmd][len LE16][crc LE16][payload...]
     * 0x42 배터리 응답 payload [percent, charging] 후보(연구 노트 2.2) — 0~100 범위일 때만 % 표시,
     * 0x41 응답: payload [02][dataType][...] — dataType 1 = 모드/에러(Wi-Fi 전송이면 이어서 SSID/비번), 3 = IP 4바이트, 4 = 미디어 개수.
     */
    private fun parseHeyCyanFrame(value: ByteArray, hex: String) {
        if (value.size < 6) return
        if ((value[0].toInt() and 0xFF) != 0xBC) return
        val cmd = value[1].toInt() and 0xFF
        val len = (value[2].toInt() and 0xFF) or ((value[3].toInt() and 0xFF) shl 8)
        val payloadStart = 6
        val payloadEnd = minOf(value.size, payloadStart + len)
        val payload = if (payloadEnd > payloadStart) value.copyOfRange(payloadStart, payloadEnd) else ByteArray(0)
        if (cmd == 0x59) {
            // 안경 뒤쪽 터치 키: 안경 마이크 Opus 업로드 스트림(예: BC 59 28 00 <crc> ...).
            // 스트림이 연달아 여러 패킷으로 오므로 짧은 간격의 후속 패킷은 버튼으로 다시 세지 않는다.
            val now = System.currentTimeMillis()
            lastButtonAt = now
            lastButtonHex = hex
            // 절전 대기 중 안경 마이크 스트림 명령 인식용 — 헤더 뒤 Opus 패킷을 빠짐없이 넘긴다.
            try {
                onGlassesAudioFrame?.invoke(payload)
            } catch (_: Exception) {
            }
            if (now - lastButtonDispatchAt >= BUTTON_DEBOUNCE_MS) {
                lastButtonDispatchAt = now
                onGlassesButton?.invoke()
            }
            return
        }
        if (cmd == 0x42) {
            batteryRawHex = hex
            batteryUpdatedAt = System.currentTimeMillis()
            if (payload.isNotEmpty()) {
                val percent = payload[0].toInt() and 0xFF
                if (percent in 0..100) {
                    batteryPercent = percent
                    batteryCharging = payload.size >= 2 && (payload[1].toInt() and 0xFF) != 0
                    // 배터리 값이 들어오면 상태 줄의 '배터리 확인 중…'도 바로 바뀌게 한다.
                    if (connected && subscribed) statusText = connectedStatusText()
                }
            }
            return
        }
        if (cmd == 0x41) {
            appendLog("${nowTime()} 수신 0x41: ${hex.take(140)}")
            if (payload.size >= 2 && (payload[0].toInt() and 0xFF) == 0x02) {
                val dataType = payload[1].toInt() and 0xFF
                when (dataType) {
                    0x01 -> {
                        if (payload.size >= 4) {
                            val mode = payload[2].toInt() and 0xFF
                            val status = payload[3].toInt() and 0xFF
                            if (mode == 0x04 && status == 0x01 && payload.size >= 8) {
                                val ssidLen = (payload[4].toInt() and 0xFF) or ((payload[5].toInt() and 0xFF) shl 8)
                                val passLen = (payload[6].toInt() and 0xFF) or ((payload[7].toInt() and 0xFF) shl 8)
                                val ssidStart = 8
                                val passStart = ssidStart + ssidLen
                                if (ssidLen in 1..64 && passLen in 0..64 && payload.size >= passStart + passLen) {
                                    val ssid = String(payload, ssidStart, ssidLen, Charsets.UTF_8)
                                    val pass = String(payload, passStart, passLen, Charsets.UTF_8)
                                    wifiSsid = ssid
                                    wifiPass = pass
                                    appendLog("${nowTime()} Wi-Fi 정보(HeyCyan): SSID=$ssid · 비번 ${if (pass.isEmpty()) "없음" else "받음"}")
                                    onWifiInfo?.invoke(ssid, pass, wifiIp)
                                } else {
                                    appendLog("${nowTime()} 0x41 Wi-Fi 응답 길이 이상: $hex")
                                }
                            } else {
                                appendLog("${nowTime()} 0x41 모드 응답: mode=0x${"%02X".format(mode)} status=0x${"%02X".format(status)}")
                            }
                        }
                    }
                    0x03 -> {
                        if (payload.size >= 6) {
                            val ip = (2..5).joinToString(".") { (payload[it].toInt() and 0xFF).toString() }
                            wifiIp = ip
                            appendLog("${nowTime()} Wi-Fi IP(HeyCyan): $ip")
                            if (wifiSsid.isNotBlank()) onWifiInfo?.invoke(wifiSsid, wifiPass, wifiIp)
                        }
                    }
                    0x04 -> appendLog("${nowTime()} 미디어 개수 응답: ${hex.take(100)}")
                    else -> appendLog("${nowTime()} 0x41 응답 dataType=$dataType: ${hex.take(100)}")
                }
            }
            return
        }
        if (cmd == 0x73) {
            // 안경 이벤트·상태 프레임. 버튼(0x59)과 섞지 않는다.
            //  · BC 73 03 00 <crc2> 05 <배터리%> 00 : 배터리 1% 감소 알림 (버튼 아님)
            //  · BC 73 02 00 <crc2> 03 01 : 안경 내장 음성 녹음 시작 / 0A 01 : 종료
            //  · BC 73 0E 00 … : 14바이트 상태 프레임
            val tag = if (payload.size >= 2) " ${toHex(payload.take(2).toByteArray())}" else ""
            when {
                payload.size == 3 && (payload[0].toInt() and 0xFF) == 0x05 -> {
                    val percent = payload[1].toInt() and 0xFF
                    if (percent in 0..100) {
                        batteryPercent = percent
                        batteryRawHex = hex
                        batteryUpdatedAt = System.currentTimeMillis()
                        if (connected && subscribed) statusText = connectedStatusText()
                        appendLog("${nowTime()} 배터리 알림(0x73 05): $percent%")
                    } else {
                        appendLog("${nowTime()} 수신 0x73:$tag ${hex.take(120)}")
                    }
                }
                payload.size == 2 && (payload[0].toInt() and 0xFF) == 0x03 && (payload[1].toInt() and 0xFF) == 0x01 -> {
                    lastRecordingStartAt = System.currentTimeMillis()
                    appendLog("${nowTime()} 안경 내장 음성 녹음 시작(0x73 03 01) · ${hex.take(120)}")
                }
                payload.size == 2 && (payload[0].toInt() and 0xFF) == 0x0A && (payload[1].toInt() and 0xFF) == 0x01 -> {
                    lastRecordingStopAt = System.currentTimeMillis()
                    appendLog("${nowTime()} 안경 내장 음성 녹음 종료(0x73 0A 01)")
                }
                // 안경이 알려 주는 Wi-Fi Direct(P2P) IP — 프레임 바이트 7..10 = payload[1..4]
                payload.size >= 5 && (payload[0].toInt() and 0xFF) == 0x08 -> {
                    val ip = (1..4).joinToString(".") { (payload[it].toInt() and 0xFF).toString() }
                    if (ip != "0.0.0.0") {
                        wifiIp = ip
                        lastWifiIpNotifyAt = System.currentTimeMillis()
                        appendLog("${nowTime()} Wi-Fi IP 알림(0x73 08): $ip · ${hex.take(100)}")
                        onWifiIp?.invoke(ip)
                        if (wifiSsid.isNotBlank()) onWifiInfo?.invoke(wifiSsid, wifiPass, ip)
                    } else {
                        appendLog("${nowTime()} 수신 0x73 08(IP 0.0.0.0): ${hex.take(120)}")
                    }
                }
                // P2P/Wi-Fi 오류 알림 — 255(0xFF)는 공식 앱도 자주 보는 잡음(중단 안 함)
                payload.size >= 2 && (payload[0].toInt() and 0xFF) == 0x09 -> {
                    val code = payload[1].toInt() and 0xFF
                    lastWifiErrorCode = code
                    lastWifiErrorAt = System.currentTimeMillis()
                    appendLog(
                        "${nowTime()} P2P/Wi-Fi 오류 알림(0x73 09): $code" +
                            (if (code == 0xFF) " (255는 흔한 잡음 — 중단하지 않음)" else "") +
                            " · ${hex.take(120)}"
                    )
                }
                // 촬영 완료 알림(0x73 01 계열) — 15:12:42 `pikra:photo` 전송 뒤 2초 후(15:12:44)
                // `BC 73 08 00 63 C7 01 02 00 00 00 00 00 01`(payload 01 02 …) 프레임이 실제로 도착했다.
                payload.size >= 2 && (payload[0].toInt() and 0xFF) == 0x01 -> {
                    lastPhotoEventAt = System.currentTimeMillis()
                    lastPhotoEventHex = hex.take(120)
                    appendLog("${nowTime()} 촬영 완료 알림(0x73 01): ${hex.take(120)}")
                }
                // 볼륨·모드 알림(공식 앱 레이아웃: 음악 [2..4], 통화 [6..8], 시스템 [10..12], 모드 [13])
                payload.size >= 14 && (payload[0].toInt() and 0xFF) == 0x12 -> {
                    val musicCur = payload[4].toInt() and 0xFF
                    val musicMax = payload[3].toInt() and 0xFF
                    val callCur = payload[8].toInt() and 0xFF
                    val callMax = payload[7].toInt() and 0xFF
                    val sysCur = payload[12].toInt() and 0xFF
                    val sysMax = payload[11].toInt() and 0xFF
                    val mode = payload[13].toInt() and 0xFF
                    lastVolumeModeAt = System.currentTimeMillis()
                    lastVolumeMode = mode
                    lastMusicCur = musicCur
                    lastMusicMax = musicMax
                    lastCallCur = callCur
                    lastCallMax = callMax
                    lastSysCur = sysCur
                    lastSysMax = sysMax
                    lastVolumeModeHex = hex.take(120)
                    appendLog(
                        "${nowTime()} 수신 0x73 0x12: [음악=$musicCur/$musicMax 통화=$callCur/$callMax 시스템=$sysCur/$sysMax 모드=${"%02X".format(mode)}] ${hex.take(120)}"
                    )
                }
                else -> appendLog("${nowTime()} 수신 0x73:$tag ${hex.take(120)}")
            }
            return
        }
        appendLog("${nowTime()} 수신 0x${"%02X".format(cmd)}: ${hex.take(120)}")
    }

    /**
     * EyeVue notify 프레임 해석: [AC 55][len_hi][len_lo][cmd][payload...][crc]
     * 0x25 = Wi-Fi SSID 문자열, 0x53 = 배터리 [charging, percent], 0x17 = 배터리 [p0, p1, charging].
     */
    private fun parseEyeVueFrame(value: ByteArray, hex: String) {
        if (value.size < 6) return
        val cmd = value[4].toInt() and 0xFF
        val payload = if (value.size > 6) value.copyOfRange(5, value.size - 1) else ByteArray(0)
        appendLog("${nowTime()} 수신 EyeVue 0x${"%02X".format(cmd)}: ${hex.take(140)}")
        when (cmd) {
            0x25 -> {
                val ssid = String(payload, Charsets.UTF_8).trim { it <= ' ' || it == '\u0000' }
                if (ssid.isNotEmpty()) {
                    wifiSsid = ssid
                    if (wifiPass.isBlank()) wifiPass = "12345678" // 연구 노트: EyeVue E09 AP 기본 비번(하드코딩, 미검증)
                    if (wifiIp.isBlank()) wifiIp = "192.168.169.1"
                    appendLog("${nowTime()} Wi-Fi 정보(EyeVue): SSID=$ssid · IP=$wifiIp")
                    onWifiInfo?.invoke(wifiSsid, wifiPass, wifiIp)
                }
            }
            0x53 -> {
                if (payload.size >= 2) {
                    val charging = (payload[0].toInt() and 0xFF) == 1
                    val pct = payload[1].toInt() and 0xFF
                    if (pct in 0..100) applyEyeVueBattery(pct, charging, hex)
                }
            }
            0x17 -> {
                if (payload.size >= 3) {
                    val pct = (payload[0].toInt() and 0x0F) * 10 + (payload[1].toInt() and 0x0F)
                    val charging = (payload[2].toInt() and 0xFF) == 1
                    if (pct in 0..100) applyEyeVueBattery(pct, charging, hex)
                }
            }
        }
    }

    private fun applyEyeVueBattery(pct: Int, charging: Boolean, hex: String) {
        batteryPercent = pct
        batteryCharging = charging
        batteryRawHex = hex
        batteryUpdatedAt = System.currentTimeMillis()
        if (connected && subscribed) statusText = connectedStatusText()
    }

    /** 연결된 상태 문구 — 배터리 %가 받아졌으면 상태 줄에도 '배터리 46%'처럼 보여 준다. */
    private fun connectedStatusText(): String {
        val fam = familyText.ifBlank { "연결 유지" }
        val bp = batteryPercent
        return if (bp >= 0) {
            "연결됨 ($fam · 배터리 $bp%" + (if (batteryCharging) " 충전 중" else "") + ")"
        } else {
            "연결됨 ($fam) · 배터리 확인 중…"
        }
    }

    // ---------------- 명령 전송 (음성·채팅 신호) ----------------

    private fun sendFrameToChar(charUuid: String, frame: ByteArray, name: String) {
        val now = System.currentTimeMillis()
        lastTxHex = toHex(frame)
        lastTxName = name
        lastTxAt = now
        appendLog("${nowTime(now)} TX [$name] → $charUuid: ${lastTxHex}")
        enqueueOp(Op.Write(charUuid, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
    }

    /**
     * 안경에 사진/동영상 명령을 보낸다. 음성 명령(PikraService)과 피클 채팅 신호(PikraAccessibilityService)가 함께 쓴다.
     * 안경이 연결돼 있지 않으면 알림으로 알리고 false.
     */
    fun runCommand(context: Context, kind: GlassesCommand, source: String): Boolean {
        init(context)
        val now = System.currentTimeMillis()
        val w = writeCharUuid
        if (!connected || w == null) {
            val msg = "안경이 연결돼 있지 않아요"
            lastActionText = msg
            lastActionAt = now
            saveLastAction(msg, now)
            appendLog("${nowTime(now)} $source 명령 [${kind.signal}] 실패: $msg")
            PikraNotify.postAlert(context, msg)
            return false
        }
        val fam = family.ifBlank { FAMILY_HEYCYAN }
        // "이거 뭐야?"·"방금 찍은 사진 삭제" — 여러 단계(촬영 대기 → Wi-Fi 최신 사진 → Gemini → TTS / 0x39 삭제 → 재조회)를
        // PikraVision이 전담한다. BLE 프레임을 보내는 기존 명령과 달리 여기서는 흐름만 시작한다.
        if (kind == GlassesCommand.EXPLAIN || kind == GlassesCommand.DELETE_LAST) {
            lastActionText = kind.label
            lastActionAt = now
            saveLastAction(kind.label, now)
            appendLog("${nowTime(now)} $source 신호 수신: ${kind.signal} → ${kind.label}")
            if (kind == GlassesCommand.EXPLAIN) PikraVision.startExplain(context, source)
            else PikraVision.startDeleteLast(context, source)
            return true
        }
        val frame = frameFor(kind, fam)
        if (frame == null) {
            val msg = "안경 계열을 몰라 명령을 보낼 수 없어요"
            lastActionText = msg
            lastActionAt = now
            saveLastAction(msg, now)
            appendLog("${nowTime(now)} $source 명령 [${kind.signal}] 실패: $msg (family=$fam)")
            PikraNotify.postAlert(context, msg)
            return false
        }
        sendFrameToChar(w, frame, "${kind.label} ($source · ${kind.signal})")
        videoActive = when (kind) {
            GlassesCommand.VIDEO_START -> true
            GlassesCommand.VIDEO_STOP -> false
            GlassesCommand.PHOTO -> videoActive
            GlassesCommand.EXPLAIN, GlassesCommand.DELETE_LAST -> videoActive
        }
        lastActionText = kind.label
        lastActionAt = now
        saveLastAction(kind.label, now)
        appendLog("${nowTime(now)} $source 신호 수신: ${kind.signal} → ${kind.label} (${toHex(frame)})")
        try {
            val ctx = appContext
            if (ctx != null) {
                mainHandler.post {
                    try {
                        Toast.makeText(ctx, kind.label, Toast.LENGTH_SHORT).show()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (source == "채팅 신호") PikraNotify.postAlert(context, kind.label)
        return true
    }

    /**
     * Wi-Fi 정보 요청. 계열별로 다른 프레임을 쓰며, family를 지정해 두 계열을 차례로 시도할 수 있다.
     * HeyCyan: 0x41 payload 02 01 04 / EyeVue: 0x39 payload 30(AP 모드).
     */
    fun requestWifiTransferFamily(context: Context, fam: String): Boolean {
        init(context)
        if (!connected) return false
        val charUuid = when (fam) {
            FAMILY_EYEVUE -> evWriteCharUuid ?: writeCharUuid
            else -> hcWriteCharUuid ?: writeCharUuid
        } ?: return false
        val frame = when (fam) {
            FAMILY_EYEVUE -> buildEyeVueFrame(0x39, byteArrayOf(0x30))
            else -> buildHeyCyanFrame(0x41, byteArrayOf(0x02, 0x01, 0x04))
        }
        sendFrameToChar(charUuid, frame, "Wi-Fi 전송 요청($fam)")
        return true
    }

    /** 대안 계열로도 보낼 수 있는 명령 채널이 있는지(두 계열 후보를 모두 시도할 때 사용). */
    fun hasChannelForFamily(fam: String): Boolean = when (fam) {
        FAMILY_EYEVUE -> (evWriteCharUuid ?: writeCharUuid) != null
        else -> (hcWriteCharUuid ?: writeCharUuid) != null
    }

    /**
     * HeyCyan P2P 재설정(0x41 02 01 0F).
     * P2P 피어를 못 찾았을 때 한 번만 보내고, 전송 중(다운로드)에는 부르지 않는다.
     */
    fun sendP2pReset(context: Context): Boolean {
        init(context)
        if (!connected) return false
        val w = hcWriteCharUuid ?: writeCharUuid ?: return false
        sendFrameToChar(w, buildHeyCyanFrame(0x41, byteArrayOf(0x02, 0x01, 0x0F)), "P2P 재설정(HeyCyan)")
        return true
    }

    fun clearWifiInfo() {
        wifiSsid = ""
        wifiPass = ""
        wifiIp = ""
        lastWifiErrorCode = -1
    }

    /**
     * 마지막 `0x73 0x12` 볼륨·모드 값 한 줄(짧은 진단용). 예: "모드=02 · 음악=6/16 · 통화=7/16 · 시스템=8/16 (3초 전)"
     * 받은 적이 없으면 "(아직 없음)".
     */
    fun volumeModeShortText(now: Long = System.currentTimeMillis()): String {
        val at = lastVolumeModeAt
        if (at <= 0L) return "(아직 없음)"
        val mode = if (lastVolumeMode >= 0) "%02X".format(lastVolumeMode) else "??"
        val ago = ((now - at) / 1000L).coerceAtLeast(0L)
        return "모드=$mode · 음악=${lastMusicCur}/${lastMusicMax} · 통화=${lastCallCur}/${lastCallMax}" +
            " · 시스템=${lastSysCur}/${lastSysMax} (${ago}초 전)"
    }

    /** 진단 카드용 — 마지막 `0x73 0x12` 받은 시각과 값을 함께 보여 준다. */
    fun volumeModeDiagText(now: Long = System.currentTimeMillis()): String {
        val at = lastVolumeModeAt
        if (at <= 0L) return "(아직 없음)"
        val time = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(at))
        return "$time — ${volumeModeShortText(now)}"
    }

    /**
     * 사진 촬영 명령을 보낸 뒤 안경의 촬영 완료 알림(0x73 01 계열)을 기다린다.
     * [sinceAt] 이후에 도착한 알림만 인정한다. [timeoutMs] 안에 오지 않으면 false.
     */
    fun waitForPhotoCaptured(sinceAt: Long, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (lastPhotoEventAt >= sinceAt && lastPhotoEventAt > 0L) return true
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return lastPhotoEventAt >= sinceAt && lastPhotoEventAt > 0L
    }

    /**
     * 수동 '안경 사진·동영상 삭제' 버튼.
     * 2026-12-26 수정: HeyCyan에 EyeVue(E09)용 `BC 44 02 00 15 B0 30 00`(미검증)을 보내던 오적용을 고쳐,
     * HeyCyan에서 검증된 삭제 형식 `BC 39 <len> <crc16> 01 <파일명 UTF-8>`으로 바꿘다.
     *  · 0x39는 파일명이 필요하므로 목록의 최신 사진(또는 마지막으로 찍은/가져온 파일명) 1장을 지운다.
     *  · 파일명을 모르면 실패를 돌려준다(목록을 먼저 받게 안내). EyeVue는 기존 형식을 그대로 쓴다.
     */
    fun sendDeleteCommand(context: Context): String? {
        init(context)
        val now = System.currentTimeMillis()
        val w = writeCharUuid
        if (!connected || w == null) {
            val msg = "안경이 연결돼 있지 않아요"
            lastActionText = msg
            lastActionAt = now
            saveLastAction(msg, now)
            appendLog("${nowTime(now)} 삭제 명령 실패: $msg")
            PikraNotify.postAlert(context, msg)
            return null
        }
        val fam = family.ifBlank { FAMILY_HEYCYAN }
        if (fam == FAMILY_EYEVUE) {
            val frame = buildEyeVueFrame(0x44, byteArrayOf(0x30, 0x00))
            lastTxHex = toHex(frame)
            lastTxName = "삭제(EyeVue 0x44 · $fam)"
            lastTxAt = now
            appendLog("${nowTime(now)} 삭제 명령(EyeVue 0x44) 전송 프레임: ${lastTxHex}")
            enqueueOp(Op.Write(w, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
            val msg = "삭제 명령을 보냈어요"
            lastActionText = msg
            lastActionAt = now
            saveLastAction(msg, now)
            return lastTxHex
        }
        val name = GlassesWifi.latestPhotoName()
        if (name.isBlank()) {
            val msg = "삭제할 사진 이름을 알 수 없어요 — '사진·동영상 가져오기'로 목록을 먼저 받아 주세요"
            lastActionText = msg
            lastActionAt = now
            saveLastAction(msg, now)
            appendLog("${nowTime(now)} 수동 삭제 실패: 최신 사진 이름 없음")
            PikraNotify.postAlert(context, msg)
            return null
        }
        val frame = buildHeyCyanFrame(0x39, byteArrayOf(0x01) + name.toByteArray(Charsets.UTF_8))
        lastTxHex = toHex(frame)
        lastTxName = "수동 삭제(HeyCyan 0x39 · ${name.take(40)})"
        lastTxAt = now
        appendLog("${nowTime(now)} 수동 삭제 명령(HeyCyan 0x39) 전송: $name · ${lastTxHex}")
        enqueueOp(Op.Write(w, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
        val msg = "안경에서 최신 사진 1장 삭제를 요청했어요 ($name)"
        lastActionText = msg
        lastActionAt = now
        saveLastAction(msg, now)
        return lastTxHex
    }

    /**
     * 안경에서 파일 **하나** 삭제 — HeyCyan 벤더 SDK(glasses_sdk_20250723_v01.aar, FileHandle.executeFileDelete)와
     * 같은 프레임: `BC 39 <len> <crc16> 01 <파일명 UTF-8>` (payload = 0x01 + 이름).
     * 자동 삭제(가져오기 성공한 파일만)와 파일 지정 삭제가 이 경로를 쓴다. 반환값은 보낸 프레임 hex(실패 null).
     * 안경이 실제로 지웠는지 확인하는 응답은 아직 확인되지 않았다(시험용 기록).
     */
    fun sendDeleteFileCommand(context: Context, fileName: String): String? {
        init(context)
        val now = System.currentTimeMillis()
        val fam = family.ifBlank { FAMILY_HEYCYAN }
        val w = (if (fam == FAMILY_EYEVUE) (evWriteCharUuid ?: writeCharUuid) else (hcWriteCharUuid ?: writeCharUuid)) ?: writeCharUuid
        val clean = fileName.replace("\\", "/").substringAfterLast('/')
        if (!connected || w == null || clean.isBlank()) {
            appendLog("${nowTime(now)} 파일 삭제 명령 실패(BLE 끊김 또는 이름 없음): ${clean.ifBlank { fileName }}")
            return null
        }
        val frame = if (fam == FAMILY_EYEVUE) {
            buildEyeVueFrame(0x44, byteArrayOf(0x30, 0x00))
        } else {
            buildHeyCyanFrame(0x39, byteArrayOf(0x01) + clean.toByteArray(Charsets.UTF_8))
        }
        sendFrameToChar(w, frame, "파일 삭제(${clean.take(40)})")
        lastActionText = "안경에서 삭제 요청: $clean"
        lastActionAt = now
        appendLog("${nowTime(now)} 안경 파일 삭제 명령($fam, 0x39) 전송: $clean · ${toHex(frame)}")
        return toHex(frame)
    }

    /** Wi-Fi 전송 정지(HeyCyan 0x41 모드 09 / EyeVue는 문서상 정지 명령 없음 — 기록만). */
    fun stopWifiTransfer(context: Context): Boolean {
        init(context)
        if (!connected) return false
        val w = writeCharUuid ?: return false
        return if (family == FAMILY_EYEVUE) {
            appendLog("${nowTime()} Wi-Fi 전송 정지: EyeVue 계열은 문서상 정지 명령이 없어 보내지 않음")
            false
        } else {
            sendFrameToChar(w, buildHeyCyanFrame(0x41, byteArrayOf(0x02, 0x01, 0x09)), "Wi-Fi 전송 정지(HeyCyan)")
            true
        }
    }

    // ---------------- GATT 직렬 큐 (bleHandler 스레드) ----------------

    private fun enqueueOp(op: Op) {
        val h = bleHandler ?: return
        h.post {
            opQueue.addLast(op)
            startNextOp()
        }
    }

    private fun startNextOp() {
        if (opInFlight != null) return
        val op = opQueue.removeFirstOrNull() ?: return
        val g = gatt
        if (g == null || !connected) {
            opInFlight = null
            return
        }
        opInFlight = op
        bleHandler?.removeCallbacks(opTimeoutRunnable)
        bleHandler?.postDelayed(opTimeoutRunnable, OP_TIMEOUT_MS)
        val started = try {
            executeOp(g, op)
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
        if (!started) completeOp()
    }

    private fun completeOp() {
        bleHandler?.removeCallbacks(opTimeoutRunnable)
        opInFlight = null
        startNextOp()
    }

    private fun executeOp(g: BluetoothGatt, op: Op): Boolean {
        return when (op) {
            is Op.Write -> {
                val c = findChar(g, op.charUuid) ?: return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(c, op.bytes, op.writeType) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        c.writeType = op.writeType
                        c.value = op.bytes
                        g.writeCharacteristic(c)
                    }
                }
            }
            is Op.Read -> {
                val c = findChar(g, op.charUuid) ?: return false
                g.readCharacteristic(c)
            }
            is Op.Subscribe -> {
                val c = findChar(g, op.charUuid) ?: return false
                if (!g.setCharacteristicNotification(c, true)) return false
                val cccd = c.getDescriptor(UUID.fromString(CCCD_UUID)) ?: return false
                val bytes = if (op.indicate) byteArrayOf(0x02, 0x00) else byteArrayOf(0x01, 0x00)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, bytes) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        cccd.value = bytes
                        g.writeDescriptor(cccd)
                    }
                }
            }
        }
    }

    private fun findChar(g: BluetoothGatt, uuid: String): BluetoothGattCharacteristic? {
        for (s in g.services.orEmpty()) {
            for (c in s.characteristics.orEmpty()) {
                if (c.uuid.toString().equals(uuid, true)) return c
            }
        }
        return null
    }

    // ---------------- 유틸 ----------------

    private const val STANDARD_SUFFIX = "-0000-1000-8000-00805f9b34fb"

    private fun shortUuid(uuid: String): String {
        val u = uuid.lowercase()
        return if (u.endsWith(STANDARD_SUFFIX) && u.length >= 8) {
            if (u.startsWith("0000")) u.substring(4, 8) else u.substring(0, 8)
        } else {
            u.substringBefore("-").take(8)
        }
    }

    private const val BUTTON_DEBOUNCE_MS = 1_500L

    fun toHex(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(bytes.size * 3)
        for (i in bytes.indices) {
            if (i > 0) sb.append(' ')
            val v = bytes[i].toInt() and 0xFF
            sb.append("0123456789ABCDEF"[v ushr 4])
            sb.append("0123456789ABCDEF"[v and 0x0F])
        }
        return sb.toString()
    }
}
