package com.jarvis.companion

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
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
 * 안경 탐색기 — BLE 스캔·연결·GATT 작업 큐.
 * Android는 한 번에 하나의 GATT 작업만 허용하므로 모든 요청을 직렬 큐로 실행한다.
 */
object GlassesBleManager {

    private const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
    private const val SCAN_DURATION_MS = 10_000L
    private const val OP_TIMEOUT_MS = 5_000L
    private const val CONNECT_TIMEOUT_MS = 12_000L

    private var appContext: Context? = null
    private var bleThread: HandlerThread? = null
    private var handler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var gatt: BluetoothGatt? = null
    private var currentDevice: BluetoothDevice? = null
    private var everConnectedForCurrent = false

    @Volatile
    private var scanActive = false

    private sealed class GattOp {
        object Discover : GattOp()
        object NegotiateMtu : GattOp()
        data class ReadChar(val charUuid: String) : GattOp()
        data class WriteChar(
            val charUuid: String,
            val bytes: ByteArray,
            val writeType: Int,
            val label: String? = null,
            val note: String? = null
        ) : GattOp()
        data class SubscribeChar(val charUuid: String, val indicate: Boolean) : GattOp()
    }

    private val opQueue = ArrayDeque<GattOp>()
    private var currentOp: GattOp? = null
    private var currentWriteLogId: Long? = null

    private val opTimeout = Runnable {
        val op = currentOp
        if (op != null) {
            GlassesExplorerStore.addSystem("GATT 작업 시간 초과: ${opName(op)}")
            currentWriteLogId = null
            currentOp = null
            handler?.post { startNext() }
        }
    }

    private val scanStopRunnable = Runnable { stopScanInternal() }

    /** 0.6.1: CONNECTING에서 12초 넘게 아무 응답이 없으면 멈춘 것으로 보고 정리한다(다른 앱이 안경을 잡은 경우 등). */
    private val connectTimeout = Runnable {
        try {
            if (GlassesExplorerStore.state.value.connectionState == "CONNECTING") {
                val msg = "연결 시간 초과 — 피크라 등 다른 앱이 안경을 잡고 있는지 확인하고 다시 눌러 주세요"
                GlassesExplorerStore.addSystem("연결 시간 초과(12초) — 연결을 정리하고 다시 시도할 수 있게 함")
                GlassesExplorerStore.markDisconnected(msg)
                opQueue.clear()
                handler?.removeCallbacks(opTimeout)
                currentOp = null
                currentWriteLogId = null
                val g = gatt
                gatt = null
                everConnectedForCurrent = false
                try {
                    g?.disconnect()
                } catch (_: Exception) {
                }
                try {
                    g?.close()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
            ensureHandler()
        }
    }

    @Synchronized
    private fun ensureHandler(): Handler {
        handler?.let { return it }
        val t = HandlerThread("glasses-ble")
        t.start()
        bleThread = t
        val h = Handler(t.looper)
        handler = h
        return h
    }

    private fun adapter(): BluetoothAdapter? {
        val ctx = appContext ?: return null
        val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return bm?.adapter
    }

    fun hasPermission(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun hasBlePermissions(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasPermission(context, Manifest.permission.BLUETOOTH_SCAN) &&
                hasPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    fun requiredBlePermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    fun isBluetoothEnabled(context: Context): Boolean {
        init(context)
        return try {
            adapter()?.isEnabled == true
        } catch (e: SecurityException) {
            false
        }
    }

    // ---------------- 스캔 ----------------

    private val scanSettings: ScanSettings by lazy {
        ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handleScanResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (r in results) handleScanResult(r)
        }

        override fun onScanFailed(errorCode: Int) {
            scanActive = false
            GlassesExplorerStore.setScanning(false)
            GlassesExplorerStore.setStatusMessage("스캔 실패 (errorCode=$errorCode)")
        }
    }

    private fun handleScanResult(result: ScanResult) {
        val device = result.device ?: return
        val mac = try {
            device.address
        } catch (e: SecurityException) {
            return
        }
        var name: String? = result.scanRecord?.deviceName
        if (name.isNullOrBlank()) {
            name = try {
                device.name
            } catch (e: SecurityException) {
                null
            }
        }
        val existing = GlassesExplorerStore.state.value.devices.find { it.mac == mac }
        val mergedName = name?.takeIf { it.isNotBlank() } ?: existing?.name
        val uuids = result.scanRecord?.serviceUuids?.map { it.uuid.toString().lowercase() } ?: emptyList()
        val bond = try {
            device.bondState
        } catch (e: SecurityException) {
            0
        }
        GlassesExplorerStore.upsertDevice(
            GlassesDevice(
                name = mergedName,
                mac = mac,
                rssi = result.rssi,
                lastSeenMs = SystemClock.elapsedRealtime(),
                bondState = bond,
                advertisedServiceUuids = uuids
            )
        )
    }

    fun startScan(context: Context) {
        init(context)
        val app = appContext ?: return
        if (!hasBlePermissions(app)) {
            GlassesExplorerStore.setStatusMessage("블루투스 권한이 필요해요")
            return
        }
        val ad = adapter()
        if (ad == null) {
            GlassesExplorerStore.setStatusMessage("이 기기는 Bluetooth LE를 지원하지 않아요")
            return
        }
        if (!ad.isEnabled) {
            GlassesExplorerStore.setStatusMessage("Bluetooth가 꺼져 있어요. 설정에서 켜 주세요.")
            return
        }
        try {
            val scanner = ad.bluetoothLeScanner
            if (scanner == null) {
                GlassesExplorerStore.setStatusMessage("BLE 스캐너를 열 수 없어요")
                return
            }
            GlassesExplorerStore.clearDevices()
            scanner.startScan(null, scanSettings, scanCallback)
            scanActive = true
            GlassesExplorerStore.setScanning(true)
            GlassesExplorerStore.setStatusMessage("스캔 중… (10초 후 자동 중지)")
            mainHandler.removeCallbacks(scanStopRunnable)
            mainHandler.postDelayed(scanStopRunnable, SCAN_DURATION_MS)
        } catch (e: SecurityException) {
            GlassesExplorerStore.setStatusMessage("블루투스 권한이 필요해요")
        } catch (e: Exception) {
            GlassesExplorerStore.setStatusMessage("스캔 시작 실패: ${e.message}")
        }
    }

    fun stopScan() {
        stopScanInternal()
    }

    private fun stopScanInternal() {
        mainHandler.removeCallbacks(scanStopRunnable)
        if (!scanActive) return
        scanActive = false
        try {
            adapter()?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            // ignore
        }
        GlassesExplorerStore.setScanning(false)
    }

    // ---------------- 연결 ----------------

    fun connectToMac(mac: String) {
        val h = ensureHandler()
        h.post {
            stopScanInternal()
            val ad = adapter()
            val device = try {
                ad?.getRemoteDevice(mac)
            } catch (e: Exception) {
                null
            }
            if (device == null) {
                GlassesExplorerStore.setStatusMessage("기기를 찾을 수 없어요: $mac")
                return@post
            }
            connectInternal(device)
        }
    }

    private fun connectInternal(device: BluetoothDevice) {
        val ctx = appContext ?: return
        opQueue.clear()
        handler?.removeCallbacks(opTimeout)
        handler?.removeCallbacks(connectTimeout)
        currentOp = null
        currentWriteLogId = null
        everConnectedForCurrent = false
        try {
            gatt?.close()
        } catch (e: Exception) {
            // ignore
        }
        gatt = null
        currentDevice = device
        GlassesExplorerStore.setConnectionState("CONNECTING", "연결 중…")
        try {
            gatt = device.connectGatt(ctx, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) {
                GlassesExplorerStore.setConnectionState("DISCONNECTED", "연결 시작 실패")
            } else {
                handler?.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
            }
        } catch (e: SecurityException) {
            GlassesExplorerStore.setConnectionState("DISCONNECTED", "블루투스 권한이 필요해요")
        } catch (e: Exception) {
            GlassesExplorerStore.setConnectionState("DISCONNECTED", "연결 실패: ${e.message}")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            val h = ensureHandler()
            h.post {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    handler?.removeCallbacks(connectTimeout)
                    gatt = g
                    if (gatt != null) {
                        val dev = currentDevice ?: g.device
                        if (dev != null) {
                            everConnectedForCurrent = true
                            val mac = try {
                                dev.address
                            } catch (e: SecurityException) {
                                ""
                            }
                            val devName = try {
                                dev.name
                            } catch (e: SecurityException) {
                                null
                            }
                            val bond = try {
                                dev.bondState
                            } catch (e: SecurityException) {
                                0
                            }
                            val known = GlassesExplorerStore.state.value.devices.find { it.mac == mac }
                            val info = GlassesDevice(
                                name = devName ?: known?.name,
                                mac = mac,
                                rssi = known?.rssi ?: 0,
                                lastSeenMs = SystemClock.elapsedRealtime(),
                                bondState = bond,
                                advertisedServiceUuids = known?.advertisedServiceUuids ?: emptyList()
                            )
                            GlassesExplorerStore.startSession(info)
                            // 0.5.2: 안경 탐색기에서 연결한 안경을 기억해 자비스 절전 대기·'같이 보자'가 자동으로 다시 붙게 한다.
                            // 0.6.1: 탐색기가 연결 중일 때는 GlassesLink가 중복 connectGatt를 날리지 않도록 fromExplorer=true로 알린다.
                            try {
                                appContext?.let { GlassesLink.noteKnownDevice(it, info.mac, info.name, fromExplorer = true) }
                            } catch (_: Exception) {
                            }
                            GlassesExplorerStore.setConnectionState("CONNECTED", "연결됨 · 서비스 찾는 중…")
                            opQueue.clear()
                            handler?.removeCallbacks(opTimeout)
                            currentOp = null
                            enqueueOp(GattOp.Discover)
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    handler?.removeCallbacks(connectTimeout)
                    val ctx = appContext
                    if (everConnectedForCurrent) {
                        GlassesExplorerStore.addSystem("연결 해제 (status=$status)")
                    }
                    GlassesExplorerStore.markDisconnected(
                        if (status == BluetoothGatt.GATT_SUCCESS) "연결 해제됨" else "연결 끊김 (status=$status)"
                    )
                    opQueue.clear()
                    handler?.removeCallbacks(opTimeout)
                    currentOp = null
                    currentWriteLogId = null
                    try {
                        g.close()
                    } catch (e: Exception) {
                        // ignore
                    }
                    if (gatt === g) gatt = null
                    everConnectedForCurrent = false
                    if (ctx != null) {
                        // 상태만 갱신. 별도 정리 작업 없음.
                    }
                } else if (status != BluetoothGatt.GATT_SUCCESS) {
                    GlassesExplorerStore.setStatusMessage("연결 상태 status=$status state=$newState")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val h = ensureHandler()
            h.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    GlassesExplorerStore.addSystem("서비스 탐색 실패 (status=$status)")
                } else {
                    val services = g.services.orEmpty().map { svc ->
                        val svcUuid = svc.uuid.toString().lowercase()
                        val chars = svc.characteristics.orEmpty().map { c ->
                            val charUuid = c.uuid.toString().lowercase()
                            GattCharInfo(
                                serviceUuid = svcUuid,
                                uuid = charUuid,
                                shortUuid = GlassesProtocols.shortUuid(charUuid),
                                properties = c.properties,
                                propertyLabels = GlassesProtocols.propertyLabels(c.properties),
                                descriptors = c.descriptors.orEmpty().map { it.uuid.toString().lowercase() },
                                blocked = GlassesProtocols.isOtaBlocked(svcUuid, charUuid)
                            )
                        }
                        GattServiceInfo(
                            serviceUuid = svcUuid,
                            shortUuid = GlassesProtocols.shortUuid(svcUuid),
                            label = GlassesProtocols.serviceLabel(svcUuid),
                            characteristics = chars
                        )
                    }
                    val family = GlassesProtocols.detectFamily(services)
                    GlassesExplorerStore.setServices(services, family)
                    val charCount = services.sumOf { it.characteristics.size }
                    GlassesExplorerStore.addSystem(
                        "서비스 ${services.size}개 · 캐릭터리스틱 ${charCount}개 · 계열 추정: ${GlassesProtocols.familyLabel(family)}"
                    )
                }
                if (currentOp is GattOp.Discover) completeCurrent()
                enqueueOp(GattOp.NegotiateMtu)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            val h = ensureHandler()
            h.post {
                GlassesExplorerStore.setMtu(mtu)
                GlassesExplorerStore.addSystem("MTU: $mtu (status=$status)")
                if (currentOp is GattOp.NegotiateMtu) completeCurrent()
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleCharacteristicChanged(characteristic, value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: ByteArray(0)
            handleCharacteristicChanged(characteristic, value)
        }

        private fun handleCharacteristicChanged(c: BluetoothGattCharacteristic, value: ByteArray) {
            GlassesExplorerStore.addPacket(LogDirection.RX, c.uuid.toString(), value)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            handleCharacteristicRead(characteristic, value, status)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: ByteArray(0)
            handleCharacteristicRead(characteristic, value, status)
        }

        private fun handleCharacteristicRead(c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            val uuid = c.uuid.toString().lowercase()
            if (status == BluetoothGatt.GATT_SUCCESS) {
                GlassesExplorerStore.updateCharValue(uuid, GlassesProtocols.toHex(value))
                GlassesExplorerStore.addPacket(LogDirection.RX, uuid, value, label = "READ")
            } else {
                GlassesExplorerStore.addSystem("읽기 실패 (status=$status): ${GlassesProtocols.shortUuid(uuid)}")
            }
            val h = ensureHandler()
            h.post {
                val op = currentOp
                if (op is GattOp.ReadChar && op.charUuid.equals(uuid, true)) completeCurrent()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            val h = ensureHandler()
            h.post {
                val op = currentOp
                val uuid = characteristic.uuid.toString().lowercase()
                if (op is GattOp.WriteChar && op.charUuid.equals(uuid, true)) {
                    GlassesExplorerStore.updateWriteStatus(currentWriteLogId, status)
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        GlassesExplorerStore.addSystem("쓰기 실패 (status=$status): ${GlassesProtocols.shortUuid(uuid)}")
                    }
                    currentWriteLogId = null
                    completeCurrent()
                } else {
                    GlassesExplorerStore.updateWriteStatus(currentWriteLogId, status)
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val h = ensureHandler()
            h.post {
                val op = currentOp
                if (op is GattOp.SubscribeChar) {
                    val ok = status == BluetoothGatt.GATT_SUCCESS
                    GlassesExplorerStore.setCharSubscribed(op.charUuid, ok)
                    val short = GlassesProtocols.shortUuid(op.charUuid)
                    if (ok) {
                        GlassesExplorerStore.addSystem("구독 설정됨: $short (${if (op.indicate) "INDICATE" else "NOTIFY"})")
                    } else {
                        GlassesExplorerStore.addSystem("구독 실패 (status=$status): $short")
                    }
                    completeCurrent()
                }
            }
        }
    }

    // ---------------- GATT 큐 ----------------

    private fun opName(op: GattOp): String = when (op) {
        is GattOp.Discover -> "서비스 탐색"
        is GattOp.NegotiateMtu -> "MTU 협상"
        is GattOp.ReadChar -> "읽기 ${GlassesProtocols.shortUuid(op.charUuid)}"
        is GattOp.WriteChar -> "쓰기 ${GlassesProtocols.shortUuid(op.charUuid)}"
        is GattOp.SubscribeChar -> "구독 ${GlassesProtocols.shortUuid(op.charUuid)}"
    }

    private fun enqueueOp(op: GattOp) {
        enqueueOps(listOf(op))
    }

    private fun enqueueOps(ops: List<GattOp>) {
        if (ops.isEmpty()) return
        val h = ensureHandler()
        h.post {
            for (op in ops) opQueue.addLast(op)
            startNext()
        }
    }

    private fun startNext() {
        if (currentOp != null) return
        val op = opQueue.removeFirstOrNull() ?: return
        val g = gatt
        val h = ensureHandler()
        if (g == null) {
            GlassesExplorerStore.addSystem("GATT 연결이 없어 작업을 건너뜀: ${opName(op)}")
            handler?.post { startNext() }
            return
        }
        currentOp = op
        h.removeCallbacks(opTimeout)
        val timeoutMs = if (op is GattOp.WriteChar &&
            op.writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        ) 1500L else OP_TIMEOUT_MS
        h.postDelayed(opTimeout, timeoutMs)
        val started = executeOp(g, op)
        if (!started) {
            GlassesExplorerStore.addSystem("GATT 작업 시작 실패: ${opName(op)}")
            completeCurrent()
        }
    }

    private fun completeCurrent() {
        val h = ensureHandler()
        h.removeCallbacks(opTimeout)
        currentOp = null
        h.post { startNext() }
    }

    private fun findChar(g: BluetoothGatt, uuid: String): BluetoothGattCharacteristic? {
        for (s in g.services.orEmpty()) {
            for (c in s.characteristics.orEmpty()) {
                if (c.uuid.toString().equals(uuid, true)) return c
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun writeCompat(
        g: BluetoothGatt,
        c: BluetoothGattCharacteristic,
        bytes: ByteArray,
        writeType: Int
    ): Boolean {
        c.writeType = writeType
        c.value = bytes
        return g.writeCharacteristic(c)
    }

    @Suppress("DEPRECATION")
    private fun subscribeCompat(g: BluetoothGatt, c: BluetoothGattCharacteristic, indicate: Boolean): Boolean {
        if (!g.setCharacteristicNotification(c, true)) return false
        val cccd = c.getDescriptor(UUID.fromString(CCCD_UUID))
        if (cccd == null) {
            GlassesExplorerStore.addSystem("CCCD(0x2902) 없음: ${GlassesProtocols.shortUuid(c.uuid.toString())}")
            return false
        }
        cccd.value = if (indicate) byteArrayOf(0x02, 0x00) else byteArrayOf(0x01, 0x00)
        return g.writeDescriptor(cccd)
    }

    private fun executeOp(g: BluetoothGatt, op: GattOp): Boolean = when (op) {
        is GattOp.Discover -> g.discoverServices()
        is GattOp.NegotiateMtu -> g.requestMtu(517)
        is GattOp.ReadChar -> {
            val c = findChar(g, op.charUuid)
            if (c == null) {
                GlassesExplorerStore.addSystem("읽기 대상 없음: ${GlassesProtocols.shortUuid(op.charUuid)}")
                false
            } else {
                g.readCharacteristic(c)
            }
        }
        is GattOp.WriteChar -> {
            val c = findChar(g, op.charUuid)
            if (c == null) {
                GlassesExplorerStore.addSystem("쓰기 대상 없음: ${GlassesProtocols.shortUuid(op.charUuid)}")
                false
            } else {
                val id = GlassesExplorerStore.addPacket(
                    LogDirection.TX,
                    c.uuid.toString(),
                    op.bytes,
                    label = op.label,
                    note = op.note
                )
                currentWriteLogId = id
                val ok = writeCompat(g, c, op.bytes, op.writeType)
                if (!ok) {
                    GlassesExplorerStore.updateWriteStatus(id, -1)
                    GlassesExplorerStore.addSystem(
                        "쓰기 요청 시작 실패: ${GlassesProtocols.shortUuid(op.charUuid)}"
                    )
                }
                ok
            }
        }
        is GattOp.SubscribeChar -> {
            val c = findChar(g, op.charUuid)
            if (c == null) {
                GlassesExplorerStore.addSystem("구독 대상 없음: ${GlassesProtocols.shortUuid(op.charUuid)}")
                false
            } else {
                subscribeCompat(g, c, op.indicate)
            }
        }
    }

    // ---------------- 공개 조작 ----------------

    fun requestMtu() {
        enqueueOp(GattOp.NegotiateMtu)
    }

    fun readChar(uuid: String) {
        enqueueOp(GattOp.ReadChar(uuid))
    }

    fun readAll() {
        val chars = GlassesExplorerStore.state.value.services
            .flatMap { it.characteristics }
            .filter { it.readable && !it.blocked }
        if (chars.isEmpty()) {
            GlassesExplorerStore.addSystem("읽을 수 있는 캐릭터리스틱이 없어요")
            return
        }
        enqueueOps(chars.map { GattOp.ReadChar(it.uuid) })
        GlassesExplorerStore.addSystem("전체 읽기 요청: ${chars.size}개")
    }

    fun subscribeChar(uuid: String) {
        val c = GlassesExplorerStore.state.value.services
            .flatMap { it.characteristics }
            .find { it.uuid.equals(uuid, true) } ?: return
        if (!c.subscribable) {
            GlassesExplorerStore.addSystem("구독할 수 없는 캐릭터리스틱: ${c.shortUuid}")
            return
        }
        val indicate = c.supportsIndicate && !c.supportsNotify
        enqueueOp(GattOp.SubscribeChar(c.uuid, indicate))
    }

    fun subscribeAll() {
        val chars = GlassesExplorerStore.state.value.services
            .flatMap { it.characteristics }
            .filter { it.subscribable }
        if (chars.isEmpty()) {
            GlassesExplorerStore.addSystem("구독할 notify/indicate 캐릭터리스틱이 없어요")
            return
        }
        enqueueOps(chars.map { GattOp.SubscribeChar(it.uuid, it.supportsIndicate && !it.supportsNotify) })
        GlassesExplorerStore.addSystem("전체 구독 요청: ${chars.size}개")
    }

    fun writeHex(
        charUuid: String,
        bytes: ByteArray,
        writeType: Int,
        label: String? = null,
        note: String? = null
    ) {
        enqueueOp(GattOp.WriteChar(charUuid, bytes, writeType, label, note))
    }

    fun createBond() {
        val h = ensureHandler()
        h.post {
            val dev = currentDevice ?: return@post
            try {
                val ok = dev.createBond()
                GlassesExplorerStore.addSystem(if (ok) "본딩(페어링) 요청함" else "본딩 요청을 시작하지 못했어요")
            } catch (e: SecurityException) {
                GlassesExplorerStore.addSystem("본딩 실패: 블루투스 권한 필요")
            } catch (e: Exception) {
                GlassesExplorerStore.addSystem("본딩 실패: ${e.message}")
            }
        }
    }

    fun refreshBondState() {
        val dev = currentDevice ?: return
        try {
            GlassesExplorerStore.setBondState(dev.bondState)
        } catch (e: SecurityException) {
            // ignore
        }
    }

    fun disconnect() {
        val h = ensureHandler()
        h.post {
            stopScanInternal()
            handler?.removeCallbacks(connectTimeout)
            val g = gatt
            if (g == null) {
                GlassesExplorerStore.markDisconnected("연결 해제됨")
            } else {
                try {
                    g.disconnect()
                } catch (e: Exception) {
                    GlassesExplorerStore.markDisconnected("연결 해제됨")
                    try {
                        g.close()
                    } catch (ignored: Exception) {
                    }
                    if (gatt === g) gatt = null
                }
            }
        }
    }
}
