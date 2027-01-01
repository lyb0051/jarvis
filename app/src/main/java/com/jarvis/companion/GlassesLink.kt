package com.jarvis.companion

import android.Manifest
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.util.UUID

/**
 * 0.5.2 자비스가 상시 붙어 있는 안경 BLE 연결 (HeyCyan 계열 + EyeVue 계열).
 *
 *  · 절전 대기 중에도 이 연결(BLE)만은 살려 둔다 — 안경의 '헤이사이언'·뒤쪽 버튼(0x59 스트림)을 받으려면 필요하다.
 *  · 마지막으로 한 번이라도 연결했던 안경(안경 탐색기에서 연결한 기기 포함)을 기억하고 자동으로 다시 붙는다.
 *  · 끊기면 2→5→10→20→30초 간격으로 다시 붙고, HeyCyan이면 25초마다 하트비트(0x45)를 보낸다.
 *  · 0x59(GPT_UPLOAD) 프레임의 페이로드(6바이트 헤더 뒤 = N×40바이트 Opus 패킷)를 [onAudioPayload]로 넘긴다.
 *  · 진단은 JarvisService.appendDiary("[안경] ...")로 쌓인다(앱의 기억·대화 기록 보기에서 그대로 보임).
 */
object GlassesLink {

    private const val PREFS = "jarvis_glasses_link"
    private const val KEY_MAC = "mac"
    private const val KEY_NAME = "name"
    private const val KEY_AUTO = "auto"

    private const val UUID_HC_SERVICE = "de5bf728-d711-4e47-af26-65e3012a5dc7"
    private const val UUID_HC_WRITE = "de5bf72a-d711-4e47-af26-65e3012a5dc7"
    private const val UUID_HC_NOTIFY = "de5bf729-d711-4e47-af26-65e3012a5dc7"
    private const val UUID_EV_SERVICE = "0000aa12-0000-1000-8000-00805f9b34fb"
    private const val UUID_EV_WRITE = "0000aa13-0000-1000-8000-00805f9b34fb"
    private const val UUID_EV_NOTIFY = "0000aa14-0000-1000-8000-00805f9b34fb"
    private const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    const val FAMILY_HEYCYAN = "heycyan"
    const val FAMILY_EYEVUE = "eyevue"
    const val FAMILY_UNKNOWN = "unknown"

    private const val SUPERVISE_INTERVAL_MS = 2_000L
    private const val OP_TIMEOUT_MS = 4_000L
    private const val CONNECT_TIMEOUT_MS = 12_000L
    private const val HEARTBEAT_INTERVAL_MS = 25_000L
    /** 0.6.4: 라이브(같이 보기) 중 0x45 [04 01] 하트비트 간격 — heycyan-ref LivePreviewManager 와 같다. */
    private const val LIVE_HEARTBEAT_INTERVAL_MS = 5_000L
    /** 0.6.5: 라이브 하트비트 단일 세션 최대 유지 시간(안전 상한). 93분 폭주 재발 방지. */
    private const val LIVE_HEARTBEAT_MAX_MS = 10 * 60_000L
    /** 0.6.5: Wi-Fi 칩 온도(0x73 0x0B, ℃) 경고·중단 임계. */
    private const val WIFI_TEMP_WARN_C = 55
    /** 0.6.6: GATT 쓰기 시작 실패 로그를 다시 남기는 최소 간격(첫 실패는 즉시, 이후 5분마다 1줄). */
    private const val GATT_WRITE_FAIL_LOG_INTERVAL_MS = 5 * 60_000L
    /** 0.6.5: 안경 마이크(0x59) 활성 중 0x45 [07 01] 하트비트 간격·최대 유지 시간. */
    private const val MIC_HEARTBEAT_INTERVAL_MS = 3_000L
    private const val MIC_HEARTBEAT_MAX_MS = 10 * 60_000L
    private val RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L)

    /** HeyCyan 대기 하트비트(0x45) 프레임(빈 페이로드). */
    private val FRAME_HEARTBEAT = byteArrayOf(0xBC.toByte(), 0x45, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte())

    /** 0.6.4: 라이브 하트비트 페이로드 [04 01] — Wi-Fi/라이브 모드(4) 유지용. */
    private val HEARTBEAT_PAYLOAD_LIVE = byteArrayOf(0x04, 0x01)
    /** 0.6.5: 안경 마이크 하트비트 페이로드 [07 01] — 0x59 마이크 스트림(약 12~13초에 끊김) 유지용. */
    private val HEARTBEAT_PAYLOAD_MIC = byteArrayOf(0x07, 0x01)
    /** 0.6.7: 안경 AI 대화 마이크(0x07) 공식 종료 명령 — heycyan-ref HeyCyanBleMicrophone.STOP (0x45 STOP = 02 01 0B, 0x41 로 전송). */
    private val CMD_STOP_AI_MIC = byteArrayOf(0x02, 0x01, 0x0B)

    // ---- 상태(어느 스레드에서 읽어도 되게 @Volatile) ----
    /** "disconnected" / "connecting" / "connected" */
    @Volatile var connectionState: String = "disconnected"
        private set
    @Volatile var subscribed: Boolean = false
        private set
    @Volatile var family: String = ""
        private set
    @Volatile var supportsHeyCyan: Boolean = false
        private set
    @Volatile var supportsEyeVue: Boolean = false
        private set
    @Volatile var deviceName: String = ""
        private set
    @Volatile var deviceMac: String = ""
        private set
    @Volatile var statusText: String = "안경 연결 안 됨"

    @Volatile var wifiIp: String = ""
        private set
    @Volatile var lastWifiIpAt: Long = 0L
    /** 0x41 응답에 SSID/비번이 실려 온 시각(핫스폿 라이브 등). */
    @Volatile var lastWifiSsidAt: Long = 0L
        private set
    @Volatile var wifiSsid: String = ""
        private set
    @Volatile var wifiPass: String = ""
        private set
    @Volatile var lastWifiErrorCode: Int = -1
        private set
    @Volatile var lastWifiErrorAt: Long = 0L
        private set

    /** 0.6.4: 마지막 0x41 dataType 1(모드) 응답 — mode(workType)와 status(errorCode). 0x01 = 수락. */
    @Volatile var lastControlMode: Int = -1
        private set
    @Volatile var lastControlStatus: Int = -1
        private set
    @Volatile var lastControlReplyAt: Long = 0L
        private set
    /** 0.6.6: 0x41 응답의 바이트 5(currentWork, 작업 중 코드). 없으면 -1. */
    @Volatile var lastControlCurrentWork: Int = -1
        private set
    /** 0.6.6: 0x41 dataType 1 응답이 하나 올 때마다 +1 — 새 응답이 왔는지 구분하는 용도. */
    @Volatile var controlReplySeq: Long = 0L
        private set
    /** 0.6.6: 마지막 0x41 dataType 1 응답의 원문 hex(14 01/14 02 응답 로그용). */
    @Volatile var lastControlReplyHex: String = ""
        private set
    /** 0.6.6: 0x8A 저배터리 응답이 온 시각(ms). 라이브 시작 중이면 이 시각으로 감지한다. */
    @Volatile var lowBatteryAt: Long = 0L
        private set

    /** 0.6.4: 라이브(같이 보기) 중 5초마다 0x45 [04 01] 하트비트를 보낼지. 0.6.5: 세션·상한 시간·온도 가드 추가. */
    private val liveHeartbeatLock = Any()
    @Volatile private var liveHeartbeatActive: Boolean = false
    private var liveHeartbeatSession: Int = 0
    private var liveHeartbeatStartedAt: Long = 0L
    private var nextLiveHeartbeatAt: Long = 0L
    private var liveHeartbeatCount: Int = 0

    /** 0.6.5: 안경 마이크(0x59) 활성 중 3초마다 0x45 [07 01] — 라이브 하트비트와 별개 타이머/상태. */
    private val micHeartbeatLock = Any()
    @Volatile private var micHeartbeatActive: Boolean = false
    private var micHeartbeatSession: Int = 0
    private var micHeartbeatStartedAt: Long = 0L
    private var nextMicHeartbeatAt: Long = 0L
    private var micHeartbeatCount: Int = 0
    /** 0.6.7: 영상(같이 보기) 중 안경 마이크(0x45 07 01) 재개 차단 로그 제한 시각. */
    @Volatile private var lastVideoMicBlockLogAt: Long = 0L

    /** 0.6.5: 0x73 0x0B 온도(℃). -1 = 아직 못 받음. */
    @Volatile var wifiTempC: Int = -1
        private set
    @Volatile var wifiTempAt: Long = 0L
        private set
    private var tempWarned: Boolean = false
    /** 0x73 0x0B(Wi-Fi 칩 온도, 3초마다) 원문 로그 제한 시각. */
    private var lastTempLogAt: Long = 0L
    /** 0x45(하트비트 응답) 수신 로그 제한 시각 — 마이크 하트비트 3초 응답으로 로그가 덮이지 않게. */
    private var lastHeartbeatRxLogAt: Long = 0L

    /** 0.6.5: 0xFD(썸네일) 프레임 원문 콜백 — ble 스레드에서 불린다. */
    @Volatile var onThumbnailFrame: ((frame: ByteArray) -> Unit)? = null
    private var thumbnailRxCount: Int = 0
    /** 0.6.5: 0x73 0x02(사진 찍힘) 알림 시각·횟수. */
    @Volatile var photoReadyAt: Long = 0L
        private set
    @Volatile var photoReadyCount: Int = 0
        private set

    private fun stamp(): String =
        java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.KOREA).format(java.util.Date())

    @Volatile var lastNotifyAt: Long = 0L
        private set
    @Volatile var lastNotifyHex: String = ""
        private set
    @Volatile var lastAudioFrameAt: Long = 0L
        private set
    @Volatile var lastAudioPayloadBytes: Int = 0
        private set

    @Volatile var lastTxLabel: String = ""
        private set
    @Volatile var lastTxHex: String = ""
        private set
    @Volatile var lastTxAt: Long = 0L
        private set

    /** 0x59 페이로드(6바이트 프레임 헤더 제거 후, N×40바이트 Opus 패킷). bleHandler 스레드에서 불린다. */
    @Volatile var onAudioPayload: ((payload: ByteArray) -> Unit)? = null

    /** 안경이 BLE로 붙어 명령 채널 구독까지 끝난 순간. */
    @Volatile var onConnected: (() -> Unit)? = null

    /** 연결이 끊긴 순간(재연결은 이 객체가 알아서 한다). */
    @Volatile var onDisconnected: (() -> Unit)? = null

    private var appContext: Context? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var bleThread: HandlerThread? = null
    private var bleHandler: Handler? = null

    // bleHandler 스레드에서만 만진다.
    private var gatt: BluetoothGatt? = null

    /** 0.6.6: GATT 쓰기 시작 실패 로그 쓰로틀 — 대기 하트비트(0x45) 실패가 80줄 넘게 쌓여 로그를 밀어내던 것 차단. */
    private var gattWriteFailStreak = 0
    private var gattWriteFailTotal = 0
    private var gattWriteFailSuppressed = 0
    private var gattWriteFailLastLogAt = 0L

    @Volatile private var connected = false
    @Volatile private var connecting = false

    @Volatile private var serviceActive = false
    @Volatile private var wantConnected = false
    private var supervising = false
    private var retryIndex = 0
    private var nextRetryAt = 0L
    private var nextHeartbeatAt = 0L
    private var connectedAtElapsed = 0L

    @Volatile private var hcWrite: String? = null
    @Volatile private var hcNotify: String? = null
    @Volatile private var evWrite: String? = null
    @Volatile private var evNotify: String? = null

    @Volatile var savedMac: String = ""
        private set
    @Volatile var savedName: String = ""
        private set

    private sealed class Op {
        data class Write(val charUuid: String, val bytes: ByteArray, val label: String = "") : Op()
        data class Subscribe(val charUuid: String, val indicate: Boolean) : Op()
    }

    private val opQueue = ArrayDeque<Op>()
    private var opInFlight: Op? = null

    private val opTimeoutRunnable = Runnable {
        val op = opInFlight
        if (op != null) {
            if (op is Op.Write) {
                append("[안경] GATT 쓰기 응답 시간 초과(${OP_TIMEOUT_MS / 1000}초): ${op.label.ifBlank { GlassesProtocols.toHex(op.bytes).take(40) }}")
            }
            opInFlight = null
            startNextOp()
        }
    }

    private val connectTimeoutRunnable = Runnable {
        if (connecting && !connected) {
            log("연결 시간 초과 (${CONNECT_TIMEOUT_MS / 1000}초)")
            bleHandler?.post { disconnectInternal("연결 시간 초과") }
        }
    }

    private fun log(msg: String) {
        JarvisService.appendDiary("[안경] $msg")
    }

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
            val sp = appContext!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            savedMac = sp.getString(KEY_MAC, "").orEmpty()
            savedName = sp.getString(KEY_NAME, "").orEmpty()
            bleThread = HandlerThread("jarvis-glasses-link").also { it.start() }
            bleHandler = Handler(bleThread!!.looper)
        }
    }

    fun hasBlePermissions(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun adapter(): android.bluetooth.BluetoothAdapter? {
        val ctx = appContext ?: return null
        return (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }

    fun isBluetoothEnabled(): Boolean = try {
        adapter()?.isEnabled == true
    } catch (_: Exception) {
        false
    }

    fun isConnected(): Boolean = connected && subscribed && (writeCharForFamily(null) != null)

    fun isBleConnected(): Boolean = connected

    private fun writeCharForFamily(fam: String?): String? = when (fam) {
        FAMILY_EYEVUE -> evWrite
        FAMILY_HEYCYAN -> hcWrite
        else -> hcWrite ?: evWrite
    }

    fun supports(fam: String): Boolean = when (fam) {
        FAMILY_HEYCYAN -> supportsHeyCyan
        FAMILY_EYEVUE -> supportsEyeVue
        else -> supportsHeyCyan || supportsEyeVue
    }

    private fun charsFor(fam: String): Pair<String?, String?> = when (fam) {
        FAMILY_EYEVUE -> evWrite to evNotify
        else -> hcWrite to hcNotify
    }

    /** 안경 탐색기 화면이 같은 안경을 연결/연결 중인지. 0.6.1: 이때는 중복 connectGatt를 하지 않고 양보한다. */
    private fun explorerBusy(): Boolean {
        val cs = try {
            GlassesExplorerStore.state.value.connectionState
        } catch (_: Exception) {
            ""
        }
        return cs == "CONNECTING" || cs == "CONNECTED"
    }

    /** 안경 탐색기에서 연결한 기기를 기억해 둔다(자비스 절전 대기·같이 보기가 자동으로 다시 붙도록). */
    fun noteKnownDevice(context: Context, mac: String, name: String?, fromExplorer: Boolean = false) {
        init(context)
        if (mac.isBlank()) return
        val cleanName = name.orEmpty().trim()
        val sp = appContext!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.edit().putString(KEY_MAC, mac).putString(KEY_NAME, cleanName).putBoolean(KEY_AUTO, true).apply()
        savedMac = mac
        if (cleanName.isNotBlank()) savedName = cleanName
        val yielding = fromExplorer || explorerBusy()
        log(
            "마지막 안경 저장: ${cleanName.ifBlank { "?" }} ($mac)" +
                if (yielding) " (안경 탐색기 연결 중 — 자동 연결은 탐색기가 끝난 뒤에)" else ""
        )
        if (yielding) {
            // 0.6.1: 안경 탐색기가 같은 안경을 붙잡고 있는 동안에는 중복 connectGatt를 날리지 않는다.
            // 0.6.4: 탐색기가 같은 안경의 BLE 연결을 가져가는 동안 GlassesLink의 GATT 클라이언트는 내려 둔다.
            //   (0.6.3 실기 19:15:21: 탐색기 연결이 끊긴 뒤에도 GlassesLink만 '연결됨'으로 남아
            //    0x41 명령이 전송은 되는데 응답이 한 줄도 오지 않았다 — 두 GATT 클라이언트 충돌로 본다.)
            //   탐색기가 끝나면 onExplorerClosed()가 새 GATT 연결을 맺는다.
            if (serviceActive) {
                wantConnected = true
                ensureSupervisor()
                bleHandler?.post { disconnectInternal("다시 연결 중…") }
                log("안경 탐색기에 BLE 연결을 넘김 — 탐색기가 끝나면 새로 연결")
            }
            return
        }
        if (serviceActive) {
            wantConnected = true
            retryIndex = 0
            nextRetryAt = 0L
            ensureSupervisor()
        }
    }

    /** 안경 탐색기 화면이 닫힐 때 호출 — 탐색기 GATT를 재사용하지 않고 자비스가 저장된 안경에 새로 붙는다. */
    fun onExplorerClosed() {
        if (!serviceActive) return
        wantConnected = true
        retryIndex = 0
        nextRetryAt = SystemClock.elapsedRealtime() + 1_500L
        // 0.6.4: 남아 있던 GlassesLink GATT가 있으면 내리고(상태만 '연결됨'으로 남는 것 방지) 잠시 뒤 새 GATT 연결을 맺는다.
        bleHandler?.post {
            if (connected || connecting || gatt != null) {
                disconnectInternal("다시 연결 중…")
            }
        }
        ensureSupervisor()
        log("안경 탐색기 종료 — 저장된 안경에 BLE 연결을 새로 맺습니다 (${savedName.ifBlank { savedMac }})")
    }

    fun onServiceStarted(context: Context) {
        init(context)
        serviceActive = true
        ensureSupervisor()
        if (savedMac.isNotBlank() && hasBlePermissions(context)) {
            wantConnected = true
            retryIndex = 0
            nextRetryAt = 0L
            deviceMac = savedMac
            deviceName = savedName
        } else if (savedMac.isBlank()) {
            log("저장된 안경이 없어요 — 안경 탐색기에서 한 번 연결해 주세요")
        } else {
            log("블루투스 권한이 없어 안경 자동 연결을 못 해요")
        }
    }

    fun onServiceStopped() {
        serviceActive = false
        wantConnected = false
        supervising = false
        setLiveHeartbeat(false, "서비스 종료")
        setMicHeartbeat(false, "서비스 종료")
        mainHandler.removeCallbacks(superviseRunnable)
        bleHandler?.post { disconnectInternal("자비스 종료 — 안경 연결 해제") }
    }

    /** 저장된 마지막 안경에 다시 붙는다(스캔 없이). */
    fun connectSaved(context: Context): Boolean {
        init(context)
        val mac = savedMac.ifBlank { deviceMac }
        if (mac.isBlank()) return false
        if (!hasBlePermissions(context) || !isBluetoothEnabled()) return false
        if (explorerBusy()) {
            // 안경 탐색기가 연결 중이면 지금 connectGatt를 겹쳐 보내지 않고, 탐색기가 끝난 뒤 슈퍼바이저가 잇는다.
            wantConnected = true
            ensureSupervisor()
            return true
        }
        wantConnected = true
        retryIndex = 0
        nextRetryAt = 0L
        deviceMac = mac
        if (deviceName.isBlank()) deviceName = savedName
        ensureSupervisor()
        bleHandler?.post {
            disconnectInternal("다시 연결 중…")
            connectInternal(mac)
        }
        return true
    }

    fun disconnect() {
        wantConnected = false
        nextRetryAt = 0L
        supervising = false
        mainHandler.removeCallbacks(superviseRunnable)
        bleHandler?.post { disconnectInternal("연결 해제 (수동)") }
    }

    private val superviseRunnable = object : Runnable {
        override fun run() {
            superviseTick()
            if (supervising) mainHandler.postDelayed(this, SUPERVISE_INTERVAL_MS)
        }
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
        if (explorerBusy()) {
            // 0.6.1: 안경 탐색기가 같은 안경을 연결/연결 중이면 양보한다(같은 안경에 connectGatt가 겹쳐 영영 CONNECTING에 갇히던 문제).
            statusText = "안경 탐색기가 연결 중 — 탐색기를 닫으면 이어서 연결해요"
            return
        }
        if (wantConnected && !connected && !connecting && now >= nextRetryAt) {
            if (!hasBlePermissions(ctx)) {
                statusText = "블루투스 권한이 필요해요"
                nextRetryAt = now + 10_000L
            } else if (!isBluetoothEnabled()) {
                statusText = "Bluetooth가 꺼져 있어요 — 켜지면 자동 연결"
                nextRetryAt = now + 5_000L
            } else {
                val mac = deviceMac.ifBlank { savedMac }
                if (mac.isNotBlank()) bleHandler?.post { connectInternal(mac) }
            }
        }
        if (connected && subscribed && family == FAMILY_HEYCYAN) {
            if (liveHeartbeatActive) {
                // 0.6.4: 라이브 중 5초마다 0x45 [04 01]. (0.6.3 까지는 빈 0x45 를 25초마다 보냈다.)
                // 0.6.5: 실제 라이브/사진 세션이 살아 있고, 상한 시간(10분)·온도(55℃) 안일 때만 보낸다.
                val temp = wifiTempC
                when {
                    !GlassesLivePreview.status.value.isActive ->
                        setLiveHeartbeat(false, "라이브 세션 비활성 — 자동 정지")
                    liveHeartbeatStartedAt > 0L && now - liveHeartbeatStartedAt >= LIVE_HEARTBEAT_MAX_MS ->
                        setLiveHeartbeat(false, "최대 유지 시간(${LIVE_HEARTBEAT_MAX_MS / 60_000}분) 초과 — 자동 정지")
                    temp >= WIFI_TEMP_WARN_C ->
                        setLiveHeartbeat(false, "Wi-Fi 칩 온도 ${temp}℃ — 고부하 중단")
                    now >= nextLiveHeartbeatAt -> {
                        nextLiveHeartbeatAt = now + LIVE_HEARTBEAT_INTERVAL_MS
                        val w = hcWrite ?: return
                        val frame = GlassesProtocols.heycyanFrame(0x45, HEARTBEAT_PAYLOAD_LIVE)
                        liveHeartbeatCount++
                        recordTx("라이브 하트비트(0x45 04 01)", frame)
                        if (liveHeartbeatCount == 1 || liveHeartbeatCount % 6 == 1) {
                            append("[안경] TX 0x45 라이브 하트비트 #$liveHeartbeatCount @${stamp()} · ${GlassesProtocols.toHex(frame)}")
                        }
                        enqueueOp(Op.Write(w, frame, "하트비트 0x45 04 01 #$liveHeartbeatCount"))
                    }
                }
            } else if (now >= nextHeartbeatAt) {
                nextHeartbeatAt = now + HEARTBEAT_INTERVAL_MS
                val w = hcWrite ?: return
                enqueueOp(Op.Write(w, FRAME_HEARTBEAT, "하트비트 0x45(대기)"))
            }
            // 0.6.5: 안경 마이크(0x59) 활성 중에만 3초마다 0x45 [07 01] — 별개 타이머.
            if (micHeartbeatActive) {
                when {
                    isVideoMicBlocked() ->
                        setMicHeartbeat(false, "영상(같이 보기) 중 — 자동 정지")
                    micHeartbeatStartedAt > 0L && now - micHeartbeatStartedAt >= MIC_HEARTBEAT_MAX_MS ->
                        setMicHeartbeat(false, "최대 유지 시간(${MIC_HEARTBEAT_MAX_MS / 60_000}분) 초과 — 자동 정지")
                    now >= nextMicHeartbeatAt -> {
                        val w = hcWrite ?: return
                        val frame = GlassesProtocols.heycyanFrame(0x45, HEARTBEAT_PAYLOAD_MIC)
                        micHeartbeatCount++
                        nextMicHeartbeatAt = now + MIC_HEARTBEAT_INTERVAL_MS
                        recordTx("마이크 하트비트(0x45 07 01)", frame)
                        if (micHeartbeatCount == 1 || micHeartbeatCount % 10 == 1) {
                            append("[안경] TX 0x45 마이크 하트비트 #$micHeartbeatCount @${stamp()} · ${GlassesProtocols.toHex(frame)}")
                        }
                        enqueueOp(Op.Write(w, frame, "하트비트 0x45 07 01 #$micHeartbeatCount"))
                    }
                }
            }
        }
    }

    /** 0.6.4: 라이브(같이 보기) 동안 5초마다 0x45 [04 01] 하트비트를 보낸다. 0.6.5: 사유 로그 + 상한/온도 가드. */
    fun setLiveHeartbeat(active: Boolean, reason: String = "") {
        synchronized(liveHeartbeatLock) {
            if (liveHeartbeatActive == active) return
            liveHeartbeatActive = active
            if (active) {
                liveHeartbeatSession++
                liveHeartbeatStartedAt = SystemClock.elapsedRealtime()
                liveHeartbeatCount = 0
                nextLiveHeartbeatAt = liveHeartbeatStartedAt + LIVE_HEARTBEAT_INTERVAL_MS
                log("라이브 하트비트 0x45 [04 01] 시작 — 5초마다 전송 (세션 #${liveHeartbeatSession} · 최대 ${LIVE_HEARTBEAT_MAX_MS / 60_000}분)")
            } else {
                nextLiveHeartbeatAt = 0L
                liveHeartbeatStartedAt = 0L
                val why = reason.ifBlank { "정지 요청" }
                log("라이브 하트비트 0x45 [04 01] 정지 — ${liveHeartbeatCount}회 전송 (사유: $why)")
            }
        }
    }

    fun isLiveHeartbeatActive(): Boolean = liveHeartbeatActive

    /**
     * 0.6.7: 영상(같이 보기) 연결·스트리밍 중인지 — 이 동안에는 안경 마이크(0x45 07 01 · 0x59 · 0x41 02 01 07)를 쓰지 않는다.
     * 0.6.6 실기(14:43:46~14:44:18)에서 라이브 시도 중에도 0x59로 안경 마이크가 다시 켜지고 0x45 [07 01] 하트비트가
     * 계속 나가 안경이 AI 대화 중(currentWork=0x07)에 묶여 0x09/0x14/0x15/0x06/0x01 이 모두 거절됐다.
     */
    fun isVideoMicBlocked(): Boolean = videoBleHold || GlassesLivePreview.isActive

    /** 0.6.5: 안경 마이크 활성 중 3초마다 0x45 [07 01] 하트비트를 보낸다(라이브 하트비트와 별개). 0.6.7: 영상 중 재개 차단. */
    fun setMicHeartbeat(active: Boolean, reason: String = "") {
        if (active && isVideoMicBlocked()) {
            // 0.6.7: 영상 중에는 0x45 [07 01] 하트비트를 절대 재개하지 않는다(무시하고 로그만).
            val now = SystemClock.elapsedRealtime()
            if (now - lastVideoMicBlockLogAt >= 5_000L) {
                lastVideoMicBlockLogAt = now
                log("마이크 하트비트 0x45 [07 01] 시작 무시 — 영상(같이 보기) 중 (사유: ${reason.ifBlank { "요청" }} · videoBleHold=$videoBleHold · 같이 보기=${GlassesLivePreview.isActive})")
            }
            return
        }
        synchronized(micHeartbeatLock) {
            if (micHeartbeatActive == active) return
            micHeartbeatActive = active
            if (active) {
                micHeartbeatSession++
                micHeartbeatStartedAt = SystemClock.elapsedRealtime()
                micHeartbeatCount = 0
                nextMicHeartbeatAt = micHeartbeatStartedAt + MIC_HEARTBEAT_INTERVAL_MS
                log("마이크 하트비트 0x45 [07 01] 시작 — 3초마다 전송 (세션 #${micHeartbeatSession} · 최대 ${MIC_HEARTBEAT_MAX_MS / 60_000}분)")
            } else {
                nextMicHeartbeatAt = 0L
                micHeartbeatStartedAt = 0L
                val why = reason.ifBlank { "정지 요청" }
                log("마이크 하트비트 0x45 [07 01] 정지 — ${micHeartbeatCount}회 전송 (사유: $why)")
            }
        }
    }

    fun isMicHeartbeatActive(): Boolean = micHeartbeatActive

    /**
     * 0.6.7: '같이 보자' 시작 전에 안경의 AI 대화 모드(currentWork=0x07)와 안경 마이크 스트림을 공식 종료한다.
     *  · 0x45 [07 01] 하트비트를 즉시 정지하고
     *  · 0x41 [02 01 0B](heycyan-ref HeyCyanBleMicrophone.STOP)를 보낸 뒤 최대 [waitMs] 동안 0x0B 응답을 확인해 로그로 남긴다.
     * 응답을 기다리며 잠깐 블록하므로 작업 스레드에서만 부른다.
     * @return 0x0B 응답의 status(0x01 수락 · 0x00 거부 · 0xFF 거절), 응답이 없으면 -1
     */
    fun stopAiMicForVideo(reason: String, waitMs: Long = 1_500L): Int {
        setMicHeartbeat(false, "안경 마이크 종료($reason)")
        if (!isConnected()) {
            log("HeyCyan: 0x07 해제(0x41 0B) 생략 — 안경 연결 없음 ($reason)")
            return -1
        }
        val seqBefore = controlReplySeq
        if (!sendHeyCyanControl(CMD_STOP_AI_MIC, "안경 마이크 종료(0x41 0B · $reason)", videoCommand = true)) {
            log("HeyCyan: 0x07 해제(0x41 0B) 전송 실패 — 안경 연결 없음 ($reason)")
            return -1
        }
        val startedAt = System.currentTimeMillis()
        var waited = 0L
        var status = -1
        var work = -1
        while (waited < waitMs) {
            if (controlReplySeq > seqBefore && lastControlMode == 0x0B) {
                status = lastControlStatus
                work = lastControlCurrentWork
                break
            }
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                break
            }
            waited = System.currentTimeMillis() - startedAt
        }
        if (status >= 0) {
            log("HeyCyan: 0x07 해제(0x41 0B) 결과 — status=0x${"%02X".format(status)}(${controlStatusText(status)}) ${currentWorkText(work)} (${waited}ms · $reason)")
        } else {
            log("HeyCyan: 0x07 해제(0x41 0B) 결과 — 응답 없음(${waited}ms · status 미확인) ($reason)")
        }
        return status
    }

    /** 0.6.5: Wi-Fi 칩 온도가 임계(55℃) 이상인지. 라이브 세션 시작 때 resetWifiTemp()로 초기화한다. */
    fun isWifiTempHigh(): Boolean = wifiTempC >= WIFI_TEMP_WARN_C

    fun resetWifiTemp() {
        wifiTempC = -1
        wifiTempAt = 0L
        tempWarned = false
    }

    /** 0.6.5: 마지막 0x41 응답 요약(종료 정리 로그용). 0.6.6: currentWork 한글 이름 포함. */
    fun lastControlSummary(): String =
        if (lastControlReplyAt <= 0L) "없음"
        else "mode=0x${"%02X".format(lastControlMode)} status=0x${"%02X".format(lastControlStatus)} ${currentWorkText(lastControlCurrentWork)} @${stamp()}"

    /**
     * 0.6.6: 0x41 응답 바이트 5(currentWork)의 뜻 — heycyan-ref HeyCyanSyncChecks.GlassesBusyWork 기준.
     * 0x01/0x06=카메라, 0x02=동영상 녹화, 0x04=전송 모드, 0x05=업데이트, 0x07=AI 대화, 0x08=녹음.
     */
    fun currentWorkLabel(code: Int): String = when (code) {
        0x01, 0x06 -> "카메라 작업 중"
        0x02 -> "동영상 녹화 중"
        0x04 -> "전송 모드"
        0x05 -> "업데이트 중"
        0x07 -> "AI 대화 중"
        0x08 -> "녹음 중"
        0xFF -> "없음/거절"
        -1 -> "없음"
        else -> "알 수 없음"
    }

    fun currentWorkText(code: Int): String =
        if (code < 0 || code > 0xFF) "currentWork=없음"
        else "currentWork=0x${"%02X".format(code)}(${currentWorkLabel(code)})"

    fun controlStatusText(st: Int): String = when (st) {
        0x01 -> "수락"
        0x00 -> "거부(작업 중)"
        0xFF -> "거절/무응답"
        else -> "기타"
    }

    fun resetThumbnailLogCount() {
        thumbnailRxCount = 0
    }

    private fun scheduleRetry(reason: String) {
        val delay = RETRY_DELAYS_MS[retryIndex.coerceAtMost(RETRY_DELAYS_MS.size - 1)]
        if (retryIndex < RETRY_DELAYS_MS.size - 1) retryIndex++
        nextRetryAt = SystemClock.elapsedRealtime() + delay
        statusText = "안경 연결 끊김 — ${delay / 1000}초 뒤 재시도 ($reason)"
    }

    private fun connectInternal(mac: String) {
        val ctx = appContext ?: return
        if (connecting || connected) return
        if (explorerBusy()) return
        connecting = true
        connectionState = "connecting"
        deviceMac = mac
        val label = deviceName.ifBlank { savedName.ifBlank { mac } }
        statusText = "안경 연결 중… ($label)"
        opQueue.clear()
        opInFlight = null
        bleHandler?.removeCallbacks(opTimeoutRunnable)
        bleHandler?.removeCallbacks(connectTimeoutRunnable)
        val device = try {
            adapter()?.getRemoteDevice(mac)
        } catch (_: Exception) {
            null
        }
        if (device == null) {
            connecting = false
            scheduleRetry("기기를 찾을 수 없음")
            return
        }
        try {
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        try {
            gatt = device.connectGatt(ctx, false, gattCallback, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
        } catch (_: Exception) {
            gatt = null
        }
        if (gatt == null) {
            connecting = false
            scheduleRetry("connectGatt 시작 실패")
            return
        }
        bleHandler?.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
    }

    private fun disconnectInternal(reason: String) {
        // 0.6.5: 연결이 끊기면 라이브·마이크 하트비트를 반드시 멈춘다(끊김 status=34 포함 모든 경로).
        setLiveHeartbeat(false, "BLE 연결 끊김($reason)")
        setMicHeartbeat(false, "BLE 연결 끊김($reason)")
        val g = gatt
        gatt = null
        bleHandler?.removeCallbacks(connectTimeoutRunnable)
        bleHandler?.removeCallbacks(opTimeoutRunnable)
        opQueue.clear()
        opInFlight = null
        connecting = false
        val hadAttempt = connecting || connected || subscribed
        val wasConnected = connected || subscribed
        connected = false
        connecting = false
        subscribed = false
        connectedAtElapsed = 0L
        // 0.6.6: 끊김 뒤 새 연결은 새 기준으로 — 실패 연속 수를 초기화한다(누적은 유지).
        gattWriteFailStreak = 0
        gattWriteFailSuppressed = 0
        gattWriteFailLastLogAt = 0L
        connectionState = "disconnected"
        hcWrite = null
        hcNotify = null
        evWrite = null
        evNotify = null
        supportsHeyCyan = false
        supportsEyeVue = false
        family = ""
        if (wasConnected) statusText = "안경 연결 끊김"
        try {
            g?.disconnect()
        } catch (_: Exception) {
        }
        try {
            g?.close()
        } catch (_: Exception) {
        }
        if (hadAttempt && serviceActive && wantConnected && reason != "다시 연결 중…") {
            scheduleRetry(reason)
        }
        if (wasConnected) {
            try {
                onDisconnected?.invoke()
            } catch (_: Exception) {
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            bleHandler?.post {
                if (gatt !== g) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    bleHandler?.removeCallbacks(connectTimeoutRunnable)
                    connected = true
                    connecting = false
                    connectedAtElapsed = SystemClock.elapsedRealtime()
                    connectionState = "connected"
                    statusText = "안경 연결됨 · 서비스 찾는 중…"
                    try {
                        g.discoverServices()
                    } catch (_: Exception) {
                        disconnectInternal("서비스 탐색 시작 실패")
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    val wasConnected = connected || subscribed
                    if (wasConnected) log("연결 끊김 (status=$status)")
                    disconnectInternal("연결 끊김(status=$status)")
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            bleHandler?.post {
                if (gatt !== g) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("서비스 탐색 실패 (status=$status)")
                    disconnectInternal("서비스 탐색 실패")
                    return@post
                }
                val services = g.services.orEmpty()
                var hw: String? = null
                var hn: String? = null
                var ew: String? = null
                var en: String? = null
                for (s in services) {
                    val su = s.uuid.toString().lowercase()
                    for (c in s.characteristics.orEmpty()) {
                        val cu = c.uuid.toString().lowercase()
                        if (su == UUID_HC_SERVICE) {
                            if (cu == UUID_HC_WRITE) hw = cu
                            if (cu == UUID_HC_NOTIFY) hn = cu
                        }
                        if (su == UUID_EV_SERVICE) {
                            if (cu == UUID_EV_WRITE) ew = cu
                            if (cu == UUID_EV_NOTIFY) en = cu
                        }
                    }
                }
                hcWrite = hw
                hcNotify = hn
                evWrite = ew
                evNotify = en
                supportsHeyCyan = hw != null && hn != null
                supportsEyeVue = ew != null && en != null
                family = when {
                    supportsHeyCyan && !supportsEyeVue -> FAMILY_HEYCYAN
                    supportsEyeVue && !supportsHeyCyan -> FAMILY_EYEVUE
                    supportsHeyCyan && supportsEyeVue -> FAMILY_HEYCYAN
                    else -> FAMILY_UNKNOWN
                }
                log(
                    "서비스 ${services.size}개 · 계열 ${GlassesProtocols.familyLabel(if (family == FAMILY_UNKNOWN) null else family)}" +
                        " · HeyCyan=$supportsHeyCyan EyeVue=$supportsEyeVue"
                )
                try {
                    g.requestMtu(517)
                } catch (_: Exception) {
                }
                opQueue.clear()
                opInFlight = null
                if (hn != null) enqueueOp(Op.Subscribe(hn, indicate = false))
                if (en != null) enqueueOp(Op.Subscribe(en, indicate = false))
                if (hn == null && en == null) {
                    // 알림 채널이 없으면 명령을 받을 수 없다.
                    log("알림(notify) 채널이 없어요 — 안경 계열을 알 수 없음")
                    disconnectInternal("notify 채널 없음")
                }
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleNotify(characteristic, value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            handleNotify(characteristic, characteristic.value ?: ByteArray(0))
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            bleHandler?.post {
                val op = opInFlight
                if (op is Op.Write && op.charUuid.equals(characteristic.uuid.toString(), true)) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        append("[안경] GATT 쓰기 실패(status=$status): ${op.label.ifBlank { GlassesProtocols.toHex(op.bytes).take(40) }}")
                    }
                    completeOp()
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            bleHandler?.post {
                val op = opInFlight
                if (op is Op.Subscribe) {
                    val ok = status == BluetoothGatt.GATT_SUCCESS
                    if (ok) {
                        subscribed = true
                        statusText = "안경 연결됨 (${GlassesProtocols.familyLabel(if (family == FAMILY_UNKNOWN) null else family)})"
                        log("명령 채널 구독 완료 (${if (op.indicate) "INDICATE" else "NOTIFY"}) — 안경 준비됨")
                        try {
                            onConnected?.invoke()
                        } catch (_: Exception) {
                        }
                    } else {
                        log("알림 구독 실패 (status=$status)")
                    }
                    completeOp()
                }
            }
        }
    }

    private fun handleNotify(c: BluetoothGattCharacteristic, value: ByteArray) {
        val hex = GlassesProtocols.toHex(value)
        lastNotifyHex = hex
        lastNotifyAt = System.currentTimeMillis()
        bleHandler?.post {
            if (value.isEmpty()) return@post
            val b0 = value[0].toInt() and 0xFF
            when {
                b0 == 0xBC -> parseHeyCyanFrame(value, hex)
                b0 == 0xAC && value.size >= 2 && (value[1].toInt() and 0xFF) == 0x55 -> parseEyeVueFrame(value, hex)
            }
        }
    }

    /** HeyCyan: [BC][cmd][len LE16][crc LE16][payload] */
    private fun parseHeyCyanFrame(value: ByteArray, hex: String) {
        if (value.size < 6) return
        val cmd = value[1].toInt() and 0xFF
        val len = (value[2].toInt() and 0xFF) or ((value[3].toInt() and 0xFF) shl 8)
        val payloadStart = 6
        val payloadEnd = minOf(value.size, payloadStart + len)
        val payload = if (payloadEnd > payloadStart) value.copyOfRange(payloadStart, payloadEnd) else ByteArray(0)
        when (cmd) {
            0x59 -> {
                lastAudioFrameAt = System.currentTimeMillis()
                lastAudioPayloadBytes = payload.size
                try {
                    onAudioPayload?.invoke(payload)
                } catch (_: Exception) {
                }
            }
            0xFD -> {
                // 0.6.5: BLE 썸네일(0xFD) — [BC FD len(2) crc(2) ?? total(2 LE) index(2 LE) data…]
                thumbnailRxCount++
                val total = if (value.size >= 11) u16le(value, 7) else -1
                val index = if (value.size >= 11) u16le(value, 9) else -1
                if (thumbnailRxCount <= 2 || thumbnailRxCount % 16 == 0) {
                    append("[안경] 수신 0xFD(썸네일) #$thumbnailRxCount len=${value.size} total=$total index=$index hex=${hex.take(72)}")
                }
                try {
                    onThumbnailFrame?.invoke(value)
                } catch (_: Exception) {
                }
            }
            0x41 -> {
                // 0.6.4: 0x41 수신 원문을 hex로 그대로 남긴다(다음 원인을 로그로 잡기 위해).
                append("[안경] 수신 0x41 @${stamp()} hex=${hex.take(300)}")
                // 0.6.6: 라이브 시작(0x14) 저배터리 응답 — heycyan-ref HeyCyanControlReply.isLowBattery: dataType 1, workType 0x8A.
                //  (payload[0] 이 0x89 인 펌웨어도 있어 payload[0] 값과 무관하게 payload[1]·payload[2] 로 판별)
                if (payload.size >= 3 && (payload[1].toInt() and 0xFF) == 0x01 && (payload[2].toInt() and 0xFF) == 0x8A) {
                    val nowLb = System.currentTimeMillis()
                    lowBatteryAt = nowLb
                    lastControlMode = 0x8A
                    lastControlStatus = if (payload.size >= 4) payload[3].toInt() and 0xFF else 0
                    lastControlCurrentWork = if (payload.size >= 5) payload[4].toInt() and 0xFF else -1
                    lastControlReplyHex = hex
                    lastControlReplyAt = nowLb
                    controlReplySeq++
                    append("[안경] 배터리 부족 응답(0x41 low battery 0x8A) @${stamp()} — 안경 배터리가 부족해 라이브 시작 불가")
                    return
                }
                if (payload.size >= 2 && (payload[0].toInt() and 0xFF) == 0x02) {
                    val dataType = payload[1].toInt() and 0xFF
                    when (dataType) {
                        0x01 -> {
                            if (payload.size >= 4) {
                                val mode = payload[2].toInt() and 0xFF
                                val st = payload[3].toInt() and 0xFF
                                lastControlMode = mode
                                lastControlStatus = st
                                lastControlCurrentWork = if (payload.size >= 5) payload[4].toInt() and 0xFF else -1
                                lastControlReplyHex = hex
                                lastControlReplyAt = System.currentTimeMillis()
                                controlReplySeq++
                                // heycyan-ref: 02 01 <workType> <errorCode> … — errorCode 1(0x01) = 수락.
                                val stText = controlStatusText(st)
                                // 0x04(전송 모드) · 0x14(라이브) 응답에 SSID/비번이 길이 앞에 붙어 오는 형식
                                //  (W630 실기 0x04: BC 41 22 00 C1 8C | 02 01 04 01 11 00 09 00 <SSID 17바이트> <비번 9바이트>)
                                //  02 01 <mode> <status> <ssidLen LE16> <passLen LE16> <ssid> <pass>
                                var parsedHotspot = false
                                if ((mode == 0x04 || mode == 0x14) && payload.size >= 8) {
                                    val ssidLen = (payload[4].toInt() and 0xFF) or ((payload[5].toInt() and 0xFF) shl 8)
                                    val passLen = (payload[6].toInt() and 0xFF) or ((payload[7].toInt() and 0xFF) shl 8)
                                    val ssidStart = 8
                                    val passStart = ssidStart + ssidLen
                                    if (ssidLen in 1..64 && passLen in 0..64 && payload.size >= passStart + passLen) {
                                        val ssid = String(payload, ssidStart, ssidLen, Charsets.UTF_8).trimEnd('\u0000')
                                        val pass = String(payload, passStart, passLen, Charsets.UTF_8).trimEnd('\u0000')
                                        if (ssid.isNotBlank()) {
                                            wifiSsid = ssid
                                            wifiPass = pass
                                            lastWifiSsidAt = System.currentTimeMillis()
                                            parsedHotspot = true
                                            append("[안경] Wi-Fi 정보(HeyCyan mode=0x${"%02X".format(mode)} status=0x${"%02X".format(st)}($stText)): SSID=$wifiSsid · 비번 ${if (wifiPass.isBlank()) "없음" else "받음"}")
                                        }
                                    }
                                }
                                if (!parsedHotspot) {
                                    append("[안경] 0x41 응답 mode=0x${"%02X".format(mode)} status=0x${"%02X".format(st)}($stText) ${currentWorkText(lastControlCurrentWork)}")
                                }
                            }
                        }
                        0x03 -> {
                            if (payload.size >= 6) {
                                val ip = (2..5).joinToString(".") { (payload[it].toInt() and 0xFF).toString() }
                                if (ip != "0.0.0.0") {
                                    wifiIp = ip
                                    lastWifiIpAt = System.currentTimeMillis()
                                    append("[안경] Wi-Fi IP(HeyCyan 0x41): $ip")
                                }
                            }
                        }
                        else -> append("[안경] 0x41 응답 dataType=$dataType: ${hex.take(80)}")
                    }
                }
            }
            0x42 -> { /* 배터리 응답 — 지금은 사용 안 함 */ }
            0x45 -> {
                // 0.6.4: 하트비트 응답 원문. 0.6.5: 마이크 하트비트(3초) 응답까지 매번 찍으면 로그가 덮여 5초에 한 번만.
                val rxNow = System.currentTimeMillis()
                if (payload.isEmpty() || rxNow - lastHeartbeatRxLogAt >= 5_000L) {
                    lastHeartbeatRxLogAt = rxNow
                    append("[안경] 수신 0x45 @${stamp()} hex=${hex.take(120)}")
                }
            }
            0x73 -> {
                val type = if (payload.isNotEmpty()) payload[0].toInt() and 0xFF else -1
                val notifyNow = System.currentTimeMillis()
                if (type == 0x0B) {
                    // 0x0B = Wi-Fi 칩 온도(3초마다). 그대로 다 찍으면 150줄 기록을 덮으므로 10초에 한 번만 원문을 남긴다.
                    // 0.6.5: 온도 임계(55℃) 감시 — 넘으면 경고 로그 + 라이브 하트비트 중단.
                    if (payload.size >= 2) {
                        val temp = payload[1].toInt() and 0xFF
                        wifiTempC = temp
                        wifiTempAt = notifyNow
                        if (temp >= WIFI_TEMP_WARN_C) {
                            if (!tempWarned) {
                                tempWarned = true
                                append("[안경] ⚠ Wi-Fi 칩 온도 ${temp}℃ — 높음(기준 ${WIFI_TEMP_WARN_C}℃) · 고부하 반복 재시도 중단")
                                if (liveHeartbeatActive) setLiveHeartbeat(false, "온도 ${temp}℃")
                            }
                        } else if (temp <= WIFI_TEMP_WARN_C - 3) {
                            tempWarned = false
                        }
                    }
                    if (notifyNow - lastTempLogAt >= 10_000L) {
                        lastTempLogAt = notifyNow
                        val tText = if (payload.size >= 2) " ${payload[1].toInt() and 0xFF}℃" else ""
                        append("[안경] 수신 0x73 0x0B(온도$tText) @${stamp()} hex=${hex.take(120)}")
                    }
                } else {
                    append("[안경] 수신 0x73${if (type >= 0) " 0x" + "%02X".format(type) else ""} @${stamp()} hex=${hex.take(140)}")
                }
                if (payload.size >= 5 && type == 0x08) {
                    val ip = (1..4).joinToString(".") { (payload[it].toInt() and 0xFF).toString() }
                    if (ip != "0.0.0.0") {
                        wifiIp = ip
                        lastWifiIpAt = System.currentTimeMillis()
                        append("[안경] Wi-Fi IP 알림(0x73 08): $ip")
                    }
                } else if (type == 0x02 && payload.size >= 1) {
                    // 0.6.5: 사진 찍힘 알림(0x73 0x02) — BLE 0xFD 썸네일 요청의 시작 신호.
                    photoReadyAt = System.currentTimeMillis()
                    photoReadyCount++
                    append("[안경] 사진 찍힘 알림(0x73 0x02) @${stamp()} hex=${hex.take(120)}")
                } else if (payload.size >= 2 && type == 0x09) {
                    lastWifiErrorCode = payload[1].toInt() and 0xFF
                    lastWifiErrorAt = System.currentTimeMillis()
                    append("[안경] P2P/Wi-Fi 오류 알림(0x73 09): ${lastWifiErrorCode}")
                }
            }
            else -> {
                // 알 수 없는 프레임은 마지막 notify 시각만 남긴다.
            }
        }
    }

    /** EyeVue: [AC 55][len BE16][cmd][payload][crc] */
    private fun parseEyeVueFrame(value: ByteArray, hex: String) {
        if (value.size < 6) return
        val len = ((value[2].toInt() and 0xFF) shl 8) or (value[3].toInt() and 0xFF)
        val cmd = value[4].toInt() and 0xFF
        val payloadEnd = minOf(value.size - 1, 5 + (len - 2).coerceAtLeast(0))
        val payload = if (payloadEnd > 5) value.copyOfRange(5, payloadEnd) else ByteArray(0)
        when (cmd) {
            0x25 -> {
                // CMD_RECEIVE_WIFI_INFO: Wi-Fi SSID 문자열
                val ssid = String(payload, Charsets.UTF_8).trim()
                if (ssid.isNotEmpty()) {
                    wifiSsid = ssid
                    append("[안경] Wi-Fi SSID 알림(EyeVue 0x25): $ssid")
                }
            }
            0x67 -> {
                val first = payload.firstOrNull()?.toInt()?.and(0xFF) ?: -1
                append("[안경] 0x67 라이브 응답: payload=${GlassesProtocols.toHex(payload).take(40)}" + if (first == 0) " (거부: 배터리 부족/카메라 사용 중)" else "")
            }
            0x39 -> append("[안경] 0x39 Wi-Fi 응답: ${GlassesProtocols.toHex(payload).take(40)}")
            0x53 -> append("[안경] 배터리 응답(0x53)")
            else -> {
                // 그 밖의 응답은 lastNotify만 남긴다.
            }
        }
    }

    private fun append(msg: String) = JarvisService.appendDiary(msg)

    private fun u16le(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    // ---- GATT 작업 큐 ----

    private fun enqueueOp(op: Op) {
        bleHandler?.post {
            opQueue.addLast(op)
            startNextOp()
        }
    }

    private fun startNextOp() {
        if (opInFlight != null) return
        val op = opQueue.removeFirstOrNull() ?: return
        val g = gatt
        if (g == null || !connected) {
            // 0.6.6: 연결·GATT 유효성 확인 — 연결이 없으면 쓰지 않고 버린다(실패 로그 폭주 방지).
            startNextOp()
            return
        }
        opInFlight = op
        bleHandler?.removeCallbacks(opTimeoutRunnable)
        bleHandler?.postDelayed(opTimeoutRunnable, OP_TIMEOUT_MS)
        val ok = when (op) {
            is Op.Write -> writeCompat(g, op.charUuid, op.bytes)
            is Op.Subscribe -> subscribeCompat(g, op.charUuid, op.indicate)
        }
        if (!ok) {
            if (op is Op.Write) {
                noteGattWriteStartFailure(op.label.ifBlank { GlassesProtocols.toHex(op.bytes).take(40) })
            }
            completeOp()
        } else if (op is Op.Write && gattWriteFailStreak > 0) {
            // 0.6.6: 복구 — 연속 실패 횟수와 숨긴 로그 줄 수를 한 줄로 요약.
            append("[안경] GATT 쓰기 복구 — 연속 ${gattWriteFailStreak}회 실패 뒤 다시 됨 (누적 실패 ${gattWriteFailTotal}회 · 요약 안 한 실패 ${gattWriteFailSuppressed}줄)")
            gattWriteFailStreak = 0
            gattWriteFailSuppressed = 0
            gattWriteFailLastLogAt = 0L
        }
    }

    /**
     * 0.6.6: GATT 쓰기 시작 실패(writeCharacteristic=false) 로그 쓰로틀.
     * 첫 실패만 자세히 기록하고, 이후 연속 실패는 5분마다(또는 복구 시) 누적 횟수 한 줄로만 남긴다.
     * 0.6.5 실기: 절전 대기 중 `하트비트 0x45(대기)` 실패가 1시간 반 동안 80줄 넘게 쌓여 150줄 기록을 밀어냈다.
     */
    private fun noteGattWriteStartFailure(label: String) {
        gattWriteFailStreak++
        gattWriteFailTotal++
        gattWriteFailSuppressed++
        val now = SystemClock.elapsedRealtime()
        val first = gattWriteFailStreak == 1
        val due = gattWriteFailLastLogAt == 0L || now - gattWriteFailLastLogAt >= GATT_WRITE_FAIL_LOG_INTERVAL_MS
        if (first || due) {
            gattWriteFailLastLogAt = now
            val extra = if (gattWriteFailStreak > 1) {
                " — 연속 ${gattWriteFailStreak}회 · 누적 ${gattWriteFailTotal}회 (이후 실패는 5분마다 1줄)"
            } else ""
            append("[안경] GATT 쓰기 시작 실패(writeCharacteristic=false): $label$extra")
            gattWriteFailSuppressed = 0
        }
    }

    private fun completeOp() {
        bleHandler?.removeCallbacks(opTimeoutRunnable)
        opInFlight = null
        startNextOp()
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
    private fun writeCompat(g: BluetoothGatt, charUuid: String, bytes: ByteArray): Boolean {
        val c = findChar(g, charUuid) ?: return false
        c.writeType = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        c.value = bytes
        return g.writeCharacteristic(c)
    }

    @Suppress("DEPRECATION")
    private fun subscribeCompat(g: BluetoothGatt, charUuid: String, indicate: Boolean): Boolean {
        val c = findChar(g, charUuid) ?: return false
        if (!g.setCharacteristicNotification(c, true)) return false
        val cccd = c.getDescriptor(UUID.fromString(CCCD_UUID)) ?: return false
        cccd.value = if (indicate) byteArrayOf(0x02, 0x00) else byteArrayOf(0x01, 0x00)
        return g.writeDescriptor(cccd)
    }

    // ---- 명령 보내기 ----

    /** 0.6.3: 영상 연결(피어 검색·P2P 재설정·핫스폿 시도) 중에는 다른 BLE 명령(안경 마이크 등)이 끼어들지 않게 막는 잠금. */
    @Volatile
    var videoBleHold: Boolean = false

    /**
     * HeyCyan 0x41(glassesControl) 프레임을 보낸다. payload 예: 02 01 14 01 (라이브 시작), 02 01 07 (마이크 스트림 시작).
     * [videoCommand]=true 는 영상 연결 자체가 보내는 명령(라이브 시작·정지·P2P 재설정·IP 폴).
     */
    fun sendHeyCyanControl(payload: ByteArray, label: String, videoCommand: Boolean = false, logTx: Boolean = true): Boolean {
        val w = hcWrite
        if (!isConnected() || w == null) {
            append("[안경] $label 전송 실패 — 안경 연결 없음")
            return false
        }
        if (videoBleHold && !videoCommand) {
            // 0.6.2 실기: 영상 피어 검색 도중 안경 마이크 0x41 02 01 07 이 끼어들었다. 영상 연결이 끝날 때까지 보류.
            val isMicStop = payload.size >= 3 && payload[2].toInt() == 0x0B
            if (!isMicStop) {
                append("[안경] $label 보류 — 영상 연결 중 BLE 명령 충돌 방지")
                return false
            }
        }
        val frame = GlassesProtocols.heycyanFrame(0x41, payload)
        recordTx(label, frame)
        if (logTx) {
            append("[안경] TX 0x41 [${GlassesProtocols.toHex(payload)}] ($label) @${stamp()}")
        }
        enqueueOp(Op.Write(w, frame, "0x41 $label"))
        return true
    }

    /**
     * 0.6.5: HeyCyan 임의 cmd 프레임(예: 0xFD 썸네일 패킷 요청)을 그대로 보낸다.
     * 다른 BLE 명령(0x41)과 같은 쓰기 큐를 쓰며, 영상 연결(피어 검색·P2P) 중에는 보내지 않는다.
     */
    fun sendHeyCyanFrame(cmd: Int, payload: ByteArray, label: String, logTx: Boolean = true, videoCommand: Boolean = false): Boolean {
        val w = hcWrite
        if (!isConnected() || w == null) return false
        if (videoBleHold && !videoCommand) return false
        val frame = GlassesProtocols.heycyanFrame(cmd, payload)
        recordTx(label, frame)
        if (logTx) {
            append("[안경] TX 0x${"%02X".format(cmd and 0xFF)} [${GlassesProtocols.toHex(payload)}] ($label) @${stamp()}")
        }
        enqueueOp(Op.Write(w, frame, "0x${"%02X".format(cmd and 0xFF)} $label"))
        return true
    }

    /** EyeVue 명령(cmd + payload) 프레임을 보낸다. 예: 0x57 00 (마이크 스트림 시작), 0x67 30 (라이브). */
    fun sendEyeVueCommand(cmd: Int, payload: ByteArray, label: String): Boolean {
        val w = evWrite
        if (!isConnected() || w == null) {
            append("[안경] $label 전송 실패 — 안경 연결 없음")
            return false
        }
        val frame = GlassesProtocols.eyevueFrame(cmd, payload)
        recordTx(label, frame)
        enqueueOp(Op.Write(w, frame, "EyeVue 0x${"%02X".format(cmd)} $label"))
        return true
    }

    private fun recordTx(label: String, frame: ByteArray) {
        lastTxLabel = label
        lastTxHex = GlassesProtocols.toHex(frame)
        lastTxAt = System.currentTimeMillis()
    }

    /** 라이브 시작 전에 지난 Wi-Fi 정보를 비운다(이번 시도에서 새로 받았는지 구분하려고). */
    fun clearWifiInfo() {
        wifiIp = ""
        wifiSsid = ""
        wifiPass = ""
        lastWifiIpAt = 0L
        lastWifiSsidAt = 0L
        lastWifiErrorCode = -1
        // 0.6.5: 이전 시도에서 남은 0x41/0x73 응답 시각도 비워 새 IP·SSID만 받도록 한다.
        lastControlMode = -1
        lastControlStatus = -1
        lastControlCurrentWork = -1
        lastControlReplyHex = ""
        lastControlReplyAt = 0L
        lastWifiErrorAt = 0L
        lastHeartbeatRxLogAt = 0L
    }

    fun familyLabel(): String = when (family) {
        FAMILY_HEYCYAN -> "HeyCyan 계열"
        FAMILY_EYEVUE -> "EyeVue 계열"
        else -> "계열 미확인"
    }

    /** 안경 연결 상태 한 줄(설정 화면 표시용). */
    fun statusSummary(): String = when {
        isConnected() -> "안경 연결됨 · ${deviceName.ifBlank { deviceMac }} · ${familyLabel()}"
        connectionState == "connecting" -> "안경 연결 중… (${deviceName.ifBlank { deviceMac }})"
        savedMac.isNotBlank() -> "안경 연결 대기 중 · 저장된 안경 ${savedName.ifBlank { savedMac }}"
        else -> "안경 연결 안 됨 (안경 탐색기에서 한 번 연결해 주세요)"
    }
}
