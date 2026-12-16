package com.jarvis.companion

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 안경 탐색기 — 세션 상태·패킷 링 버퍼.
 * 패킷은 100ms 단위로 묶어 StateFlow에 반영한다(Compose recomposition 부담 완화).
 */
object GlassesExplorerStore {

    private const val MAX_ENTRIES = 20000

    private val _state = MutableStateFlow(ExplorerState())
    val state: StateFlow<ExplorerState> = _state.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val buffer = ArrayList<LogEntry>()
    private var nextId = 1L
    private var connectStartElapsed = 0L
    private var flushScheduled = false
    private var droppedTotal = 0

    private val flushRunnable = Runnable {
        synchronized(lock) {
            flushScheduled = false
            val copy = ArrayList<LogEntry>(buffer)
            _state.value = _state.value.copy(entries = copy, dropCount = droppedTotal)
        }
    }

    private fun update(transform: (ExplorerState) -> ExplorerState) {
        synchronized(lock) {
            _state.value = transform(_state.value)
        }
    }

    private fun scheduleFlushLocked() {
        if (!flushScheduled) {
            flushScheduled = true
            mainHandler.postDelayed(flushRunnable, 100)
        }
    }

    private fun trimLocked() {
        if (buffer.size <= MAX_ENTRIES) return
        var toDrop = buffer.size - MAX_ENTRIES
        val it = buffer.iterator()
        while (it.hasNext() && toDrop > 0) {
            val e = it.next()
            if (e.direction != LogDirection.MARKER) {
                it.remove()
                toDrop--
            }
        }
        while (toDrop > 0 && buffer.isNotEmpty()) {
            buffer.removeAt(0)
            toDrop--
        }
    }

    private fun appendLocked(entry: LogEntry) {
        buffer.add(entry)
        trimLocked()
        scheduleFlushLocked()
    }

    private fun nowRel(): Long =
        if (connectStartElapsed == 0L) 0L else (SystemClock.elapsedRealtime() - connectStartElapsed).coerceAtLeast(0L)

    private fun idLocked(): Long = nextId++

    fun startSession(device: GlassesDevice) {
        val now = System.currentTimeMillis()
        val sid = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.KOREA).format(Date(now))
        synchronized(lock) {
            buffer.clear()
            nextId = 1L
            droppedTotal = 0
            connectStartElapsed = SystemClock.elapsedRealtime()
            _state.value = _state.value.copy(
                connected = device,
                connectionState = "CONNECTED",
                statusMessage = "연결됨",
                mtu = 23,
                services = emptyList(),
                entries = emptyList(),
                isRecording = true,
                isFollowing = true,
                dropCount = 0,
                familyGuess = null,
                sessionId = sid,
                connectStartEpochMs = now,
                deviceName = device.name ?: "알 수 없는 기기",
                deviceMac = device.mac,
                bondState = device.bondState,
                probeResults = emptyList(),
                remoteFiles = emptyList(),
                lastSavedPath = ""
            )
            scheduleFlushLocked()
        }
        addSystem("연결 시작: ${device.name ?: "?"} (${device.mac}) · 세션 $sid")
    }

    fun endSession() {
        synchronized(lock) {
            buffer.clear()
            connectStartElapsed = 0L
            _state.value = _state.value.copy(
                connected = null,
                connectionState = "DISCONNECTED",
                services = emptyList(),
                entries = emptyList(),
                isRecording = false,
                familyGuess = null,
                sessionId = "",
                connectStartEpochMs = 0L,
                deviceName = "",
                deviceMac = "",
                mtu = 23,
                probeResults = emptyList(),
                remoteFiles = emptyList(),
                apList = emptyList()
            )
        }
    }

    fun addPacket(
        direction: LogDirection,
        charUuid: String,
        bytes: ByteArray,
        label: String? = null,
        note: String? = null,
        writeStatus: Int? = null
    ): Long? {
        val hex = GlassesProtocols.toHex(bytes)
        val full = charUuid.lowercase()
        return synchronized(lock) {
            if (!_state.value.isRecording) {
                droppedTotal++
                scheduleFlushLocked()
                null
            } else {
                val entry = PacketEntry(
                    id = idLocked(),
                    tRelMs = nowRel(),
                    absEpochMs = System.currentTimeMillis(),
                    direction = direction,
                    charShortUuid = GlassesProtocols.shortUuid(full),
                    charFullUuid = full,
                    hex = hex,
                    byteCount = bytes.size,
                    label = label,
                    note = note,
                    writeStatus = writeStatus
                )
                appendLocked(entry)
                entry.id
            }
        }
    }

    fun addSystem(message: String) {
        synchronized(lock) {
            appendLocked(
                PacketEntry(
                    id = idLocked(),
                    tRelMs = nowRel(),
                    absEpochMs = System.currentTimeMillis(),
                    direction = LogDirection.SYS,
                    charShortUuid = "SYS",
                    charFullUuid = "SYS",
                    hex = "",
                    byteCount = 0,
                    note = message
                )
            )
        }
    }

    fun addMarker(title: String, note: String? = null) {
        synchronized(lock) {
            appendLocked(
                MarkerEntry(
                    id = idLocked(),
                    tRelMs = nowRel(),
                    absEpochMs = System.currentTimeMillis(),
                    title = title,
                    note = note?.takeIf { it.isNotBlank() }
                )
            )
        }
    }

    fun updateLabel(id: Long, label: String?, note: String?) {
        synchronized(lock) {
            val idx = buffer.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val e = buffer[idx]
                if (e is PacketEntry) {
                    buffer[idx] = e.copy(
                        label = label?.takeIf { it.isNotBlank() },
                        note = note?.takeIf { it.isNotBlank() }
                    )
                    scheduleFlushLocked()
                }
            }
        }
    }

    fun updateWriteStatus(id: Long?, status: Int) {
        if (id == null) return
        synchronized(lock) {
            val idx = buffer.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val e = buffer[idx]
                if (e is PacketEntry) {
                    buffer[idx] = e.copy(writeStatus = status)
                    scheduleFlushLocked()
                }
            }
        }
    }

    fun setRecording(recording: Boolean) = update { it.copy(isRecording = recording) }
    fun setFollowing(following: Boolean) = update { it.copy(isFollowing = following) }
    fun setStatusMessage(message: String) = update { it.copy(statusMessage = message) }
    fun setBusy(busy: Boolean) = update { it.copy(busy = busy) }
    fun setScanning(scanning: Boolean) = update { it.copy(scanning = scanning) }

    fun upsertDevice(device: GlassesDevice) {
        update { s ->
            val idx = s.devices.indexOfFirst { it.mac == device.mac }
            val list = s.devices.toMutableList()
            if (idx >= 0) list[idx] = device else list.add(device)
            val priority = listOf("m89", "eyevue", "genimiro", "cyan", "m88", "m02", "a02s")
            val sorted = list.sortedWith(
                compareByDescending<GlassesDevice> { d ->
                    val n = (d.name ?: "").lowercase()
                    priority.any { n.contains(it) }
                }.thenByDescending { it.rssi }
            )
            s.copy(devices = sorted)
        }
    }

    fun clearDevices() = update { it.copy(devices = emptyList()) }

    fun setConnectionState(connectionState: String, message: String? = null) {
        update { s ->
            s.copy(
                connectionState = connectionState,
                statusMessage = message ?: s.statusMessage
            )
        }
    }

    fun setBondState(bondState: Int) = update { it.copy(bondState = bondState) }
    fun setMtu(mtu: Int) = update { it.copy(mtu = mtu) }

    fun markDisconnected(message: String) {
        update { s ->
            s.copy(
                connected = null,
                connectionState = "DISCONNECTED",
                statusMessage = message,
                isRecording = false
            )
        }
    }

    fun setServices(services: List<GattServiceInfo>, familyGuess: String?) {
        update { it.copy(services = services, familyGuess = familyGuess) }
    }

    fun updateCharValue(uuid: String, hex: String) {
        update { s ->
            s.copy(services = s.services.map { svc ->
                svc.copy(characteristics = svc.characteristics.map { c ->
                    if (c.uuid.equals(uuid, true)) c.copy(lastValueHex = hex) else c
                })
            })
        }
    }

    fun setCharSubscribed(uuid: String, subscribed: Boolean) {
        update { s ->
            s.copy(services = s.services.map { svc ->
                svc.copy(characteristics = svc.characteristics.map { c ->
                    if (c.uuid.equals(uuid, true)) c.copy(subscribed = subscribed) else c
                })
            })
        }
    }

    fun setApList(list: List<WifiApInfo>) = update { it.copy(apList = list) }
    fun setWifiStatus(status: String) = update { it.copy(wifiStatus = status) }
    fun setWifiConnected(connected: Boolean, ssid: String) {
        update { it.copy(wifiConnected = connected, wifiSsid = ssid) }
    }
    fun setWifiPhoneInfo(ssid: String, ip: String) {
        update { it.copy(wifiPhoneSsid = ssid, wifiPhoneIp = ip) }
    }
    fun setProbeResults(list: List<HttpProbeResult>) = update { it.copy(probeResults = list) }
    fun setRemoteFiles(list: List<RemoteFileInfo>) = update { it.copy(remoteFiles = list) }
    fun setLastSavedPath(path: String) = update { it.copy(lastSavedPath = path) }
}
