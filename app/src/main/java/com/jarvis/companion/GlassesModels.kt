package com.jarvis.companion

import android.bluetooth.BluetoothGattCharacteristic

/** 안경 탐색기 — 데이터 모델 (0.3.9) */

enum class LogDirection { RX, TX, SYS, MARKER }

data class GlassesDevice(
    val name: String?,
    val mac: String,
    val rssi: Int,
    val lastSeenMs: Long,
    val bondState: Int = 0,
    val advertisedServiceUuids: List<String> = emptyList()
)

data class GattCharInfo(
    val serviceUuid: String,
    val uuid: String,
    val shortUuid: String,
    val properties: Int,
    val propertyLabels: List<String>,
    val descriptors: List<String>,
    val lastValueHex: String? = null,
    val subscribed: Boolean = false,
    val blocked: Boolean = false
) {
    val readable: Boolean
        get() = (properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0
    val writable: Boolean
        get() = (properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
    val supportsNotify: Boolean
        get() = (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
    val supportsIndicate: Boolean
        get() = (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
    val subscribable: Boolean
        get() = !blocked && (supportsNotify || supportsIndicate)
}

data class GattServiceInfo(
    val serviceUuid: String,
    val shortUuid: String,
    val label: String,
    val characteristics: List<GattCharInfo>
)

sealed interface LogEntry {
    val id: Long
    val tRelMs: Long
    val absEpochMs: Long
    val direction: LogDirection
}

data class PacketEntry(
    override val id: Long,
    override val tRelMs: Long,
    override val absEpochMs: Long,
    override val direction: LogDirection,
    val charShortUuid: String,
    val charFullUuid: String,
    val hex: String,
    val byteCount: Int,
    val label: String? = null,
    val note: String? = null,
    val writeStatus: Int? = null,
    val repeatCount: Int = 1,
    val firstTMs: Long = tRelMs,
    val lastTMs: Long = tRelMs
) : LogEntry

data class MarkerEntry(
    override val id: Long,
    override val tRelMs: Long,
    override val absEpochMs: Long,
    val title: String,
    val note: String? = null
) : LogEntry {
    override val direction: LogDirection
        get() = LogDirection.MARKER
}

data class PresetCommand(
    val id: String,
    val name: String,
    val family: String,
    val charUuid: String,
    val hex: String,
    val writeType: Int,
    val description: String,
    val unverified: Boolean = true
)

data class WifiApInfo(
    val ssid: String,
    val rssi: Int,
    val capabilities: String
)

data class HttpProbeResult(
    val url: String,
    val status: Int,
    val contentType: String,
    val length: Int,
    val preview: String,
    val elapsedMs: Long,
    val error: String? = null
)

data class RemoteFileInfo(
    val name: String,
    val size: Long,
    val timecode: String,
    val url: String
)

data class ExplorerState(
    val scanning: Boolean = false,
    val devices: List<GlassesDevice> = emptyList(),
    val connected: GlassesDevice? = null,
    val connectionState: String = "DISCONNECTED",
    val statusMessage: String = "",
    val mtu: Int = 23,
    val services: List<GattServiceInfo> = emptyList(),
    val entries: List<LogEntry> = emptyList(),
    val isRecording: Boolean = true,
    val isFollowing: Boolean = true,
    val dropCount: Int = 0,
    val familyGuess: String? = null,
    val sessionId: String = "",
    val connectStartEpochMs: Long = 0L,
    val deviceName: String = "",
    val deviceMac: String = "",
    val bondState: Int = 0,
    val apList: List<WifiApInfo> = emptyList(),
    val wifiStatus: String = "",
    val wifiConnected: Boolean = false,
    val wifiSsid: String = "",
    val wifiPhoneSsid: String = "",
    val wifiPhoneIp: String = "",
    val probeResults: List<HttpProbeResult> = emptyList(),
    val remoteFiles: List<RemoteFileInfo> = emptyList(),
    val lastSavedPath: String = "",
    val busy: Boolean = false
)
