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
import java.util.UUID

/**
 * 피크라의 스마트 안경(HeyCyan 계열) BLE 연결 관리.
 *
 * 목적: HeyCyan 동반 앱 대신 피크라가 안경에 BLE로 붙어 있는다.
 * 안경 설명서: "앱에 연결되지 않은 상태가 3분 지속되면 자동으로 꺼진다" → BLE 연결을 유지해 자동 꺼짐이 막히는지 실기 확인.
 *
 * - 연결은 PikraService(포그라운드 서비스) 수명 동안 유지되고, Activity를 닫아도 끊기지 않는다.
 * - 끊기면 2→5→10→20→30초 간격으로 자동 재연결한다.
 * - HeyCyan 명령 채널(de5bf728 / write de5bf72a / notify de5bf729)이 보이면:
 *     · notify(de5bf729) 구독, 배터리 조회(BC 42 00 00 FF FF) 전송, 응답 [percent, charging] 파싱
 *     · 20초마다 하트비트(BC 45 00 00 FF FF), 60초마다 배터리 재조회
 *   계열이 다르면 연결만 유지하고 상태·서비스 목록을 진단 로그에 남긴다.
 * - 음량(0x51) 제어는 페이로드 형식이 연구 노트에서 확인되지 않아 넣지 않았다.
 */
object GlassesManager {

    private const val PREFS = "pikra_glasses"
    private const val KEY_MAC = "auto_mac"
    private const val KEY_NAME = "auto_name"
    private const val KEY_AUTO = "auto_connect"

    private const val UUID_HC_SERVICE = "de5bf728-d711-4e47-af26-65e3012a5dc7"
    private const val UUID_HC_WRITE = "de5bf72a-d711-4e47-af26-65e3012a5dc7"
    private const val UUID_HC_NOTIFY = "de5bf729-d711-4e47-af26-65e3012a5dc7"
    private const val UUID_BATT_LEVEL = "00002a19-0000-1000-8000-00805f9b34fb"
    private const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    private const val SCAN_DURATION_MS = 10_000L
    private const val OP_TIMEOUT_MS = 4_000L
    private const val CONNECT_TIMEOUT_MS = 12_000L
    private const val SUPERVISE_INTERVAL_MS = 2_000L
    private const val HEARTBEAT_INTERVAL_MS = 20_000L
    private const val BATTERY_POLL_INTERVAL_MS = 60_000L
    private val RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L)

    /** HeyCyan 배터리 조회(0x42) 프레임. 응답 payload는 [percent, charging] 후보(연구 노트 A-2). */
    private val FRAME_BATTERY = byteArrayOf(0xBC.toByte(), 0x42, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte())

    /** HeyCyan 하트비트(0x45) 프레임. */
    private val FRAME_HEARTBEAT = byteArrayOf(0xBC.toByte(), 0x45, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte())

    data class FoundDevice(
        val name: String,
        val mac: String,
        val rssi: Int,
        val heycyanAdvertised: Boolean,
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

    /** 배터리 %(0~100). -1이면 아직 확인 전. */
    @Volatile var batteryPercent: Int = -1
    @Volatile var batteryCharging: Boolean = false

    /** 배터리 응답으로 받은 원문 hex(파싱 성공·실패와 무관하게 진단 로그용으로 남긴다). */
    @Volatile var batteryRawHex: String = ""
    @Volatile var batteryUpdatedAt: Long = 0L

    @Volatile var lastNotifyHex: String = ""
    @Volatile var lastNotifyAt: Long = 0L

    /**
     * 안경 뒤쪽 터치 키(0x59 GPT_UPLOAD 프레임) 콜백 — PikraService가 등록해 피클 통화를 연다.
     * 안경이 버튼을 누르면 0x59 스트림(40바이트 패킷)을 연달아 보내므로 첫 패킷에서만 부른다.
     */
    @Volatile var onGlassesButton: (() -> Unit)? = null

    /** 마지막으로 안경 버튼(0x59)을 감지한 시각(진단 로그용). */
    @Volatile var lastButtonAt: Long = 0L
    @Volatile var lastButtonHex: String = ""
    private var lastButtonDispatchAt: Long = 0L

    @Volatile var scanning: Boolean = false
    @Volatile var scanMessage: String = ""

    @Volatile var savedMac: String = ""
    @Volatile var savedName: String = ""
    @Volatile var autoConnect: Boolean = false

    private val foundDevices = ArrayList<FoundDevice>()

    fun snapshotDevices(): List<FoundDevice> = synchronized(foundDevices) {
        foundDevices.sortedWith(
            compareByDescending<FoundDevice> { it.heycyanAdvertised }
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
        val entry = FoundDevice(name.trim(), mac, result.rssi, hey, SystemClock.elapsedRealtime())
        synchronized(foundDevices) {
            val idx = foundDevices.indexOfFirst { it.mac == mac }
            if (idx >= 0) {
                val old = foundDevices[idx]
                foundDevices[idx] = entry.copy(
                    name = entry.name.ifBlank { old.name },
                    heycyanAdvertised = old.heycyanAdvertised || entry.heycyanAdvertised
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

    /** '배터리 확인' 버튼: 지금 연결돼 있으면 배터리 조회 프레임(0x42)을 보낸다. */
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
        enqueueOp(Op.Write(w, FRAME_BATTERY, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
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
            if (subscribed && now >= nextHeartbeatAt) {
                nextHeartbeatAt = now + HEARTBEAT_INTERVAL_MS
                val w = writeCharUuid
                if (w != null) enqueueOp(Op.Write(w, FRAME_HEARTBEAT, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
            }
            if (subscribed && now >= nextBatteryPollAt) {
                nextBatteryPollAt = now + BATTERY_POLL_INTERVAL_MS
                val w = writeCharUuid
                if (w != null) enqueueOp(Op.Write(w, FRAME_BATTERY, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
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
        serviceListText = ""
        familyText = ""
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
                familyText = when {
                    hasHc -> "HeyCyan(DE5BF728) 계열"
                    hasEyeVue -> "EyeVue(AA12) 계열 — HeyCyan 명령 채널 없음"
                    else -> "계열 미확인"
                }
                if (hasHc) {
                    writeCharUuid = findChar(g, UUID_HC_WRITE)?.uuid?.toString()?.lowercase()
                    notifyCharUuid = findChar(g, UUID_HC_NOTIFY)?.uuid?.toString()?.lowercase()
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
                        val w = writeCharUuid
                        if (w != null) {
                            enqueueOp(Op.Write(w, FRAME_BATTERY, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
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
            parseHeyCyanFrame(value, hex)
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
     * 그 밖의 응답·파싱 실패는 원문 hex만 진단 로그에 남긴다.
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
        }
    }

    /** 연결된 상태 문구 — 배터리 %가 받아졌으면 상태 줄에도 '배터리 46%'처럼 보여 준다. */
    private fun connectedStatusText(): String {
        val family = familyText.ifBlank { "연결 유지" }
        val bp = batteryPercent
        return if (bp >= 0) {
            "연결됨 ($family · 배터리 $bp%" + (if (batteryCharging) " 충전 중" else "") + ")"
        } else {
            "연결됨 ($family) · 배터리 확인 중…"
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

    private fun toHex(bytes: ByteArray): String {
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
