package com.jarvis.pikra

import android.app.AlertDialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 안경 탭 — 안경 BLE 연결·배터리, 안경에 들어 있는 사진·동영상 가져오기(Wi-Fi)·선택 다운로드,
 * 안경 데이터 삭제(확인 창 + 시험용 표시), 명령·응답 로그.
 */
class GlassesTab(private val activity: MainActivity) : PikraTab {

    private val ui = activity.ui
    private lateinit var stateBadge: TextView
    private lateinit var stateTitle: TextView
    private lateinit var stateDetail: TextView
    private lateinit var batteryView: TextView
    private lateinit var findButton: TextView
    private lateinit var reconnectButton: TextView
    private lateinit var disconnectButton: TextView
    private lateinit var batteryButton: TextView
    private lateinit var devicesCard: LinearLayout
    private lateinit var devicesContainer: LinearLayout
    private lateinit var mediaStatus: TextView
    private lateinit var fetchButton: TextView
    private lateinit var cancelButton: TextView
    private lateinit var filesContainer: LinearLayout
    private lateinit var filesEmpty: TextView
    private lateinit var selectionRow: LinearLayout
    private lateinit var downloadSelectedButton: TextView
    private lateinit var downloadAllButton: TextView
    private lateinit var downloadText: TextView
    private lateinit var deleteHint: TextView
    private lateinit var logView: TextView

    private var renderedVersion = -1
    private var renderedDevicesSignature = ""
    private val selected = LinkedHashSet<String>()
    private var lastDeleteFrame = ""

    override val view: View by lazy { build() }

    private fun build(): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
            setPadding(ui.dp(20), ui.dp(28), ui.dp(20), ui.dp(28))
        }
        content.addView(ui.screenTitle("안경"))
        content.addView(ui.screenSubtitle("안경 연결과 안경 속 사진·동영상 관리"))

        // ---- 연결 카드 ----
        val connectCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(20))
            background = ui.rounded(ui.primaryWeak, 22f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ui.dp(20) }
        }
        stateBadge = TextView(activity).apply {
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(0, 0, 0, ui.dp(8))
        }
        stateTitle = TextView(activity).apply {
            textSize = 20f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(ui.textColor)
        }
        stateDetail = TextView(activity).apply {
            textSize = 13f
            setTextColor(ui.sub)
            setPadding(0, ui.dp(6), 0, ui.dp(2))
            setLineSpacing(ui.dp(3).toFloat(), 1f)
        }
        batteryView = TextView(activity).apply {
            textSize = 13f
            setTextColor(ui.sub)
            setPadding(0, 0, 0, ui.dp(14))
        }
        findButton = ui.primaryButton("안경 찾기 (10초)") { onFind() }
        val row1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, ui.dp(8), 0, 0)
        }
        reconnectButton = ui.secondaryButton("최근 안경 다시 연결") {
            activity.requestBlePermissions { GlassesManager.reconnectSaved(activity) }
        }.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) }
        row1.addView(reconnectButton)
        row1.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(ui.dp(8), 1) })
        disconnectButton = ui.secondaryButton("연결 끊기") { GlassesManager.disconnect() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row1.addView(disconnectButton)
        batteryButton = ui.smallButton("배터리 확인") { GlassesManager.requestBattery(activity) }
        connectCard.addView(stateBadge)
        connectCard.addView(stateTitle)
        connectCard.addView(stateDetail)
        connectCard.addView(batteryView)
        connectCard.addView(findButton)
        connectCard.addView(row1)
        connectCard.addView(ui.spacer(10))
        connectCard.addView(batteryButton)
        content.addView(connectCard)

        // ---- 찾은 기기 목록 ----
        devicesCard = ui.cardWithMargin(12)
        devicesCard.addView(ui.body("찾은 안경", 15f).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) })
        devicesContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        devicesCard.addView(devicesContainer)
        devicesCard.visibility = View.GONE
        content.addView(devicesCard)

        // ---- 사진·동영상 가져오기 ----
        content.addView(ui.sectionLabel("안경 사진·동영상"))
        val mediaCard = ui.card()
        mediaCard.addView(ui.body("안경에 들어 있는 사진과 동영상", 17f).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        mediaCard.addView(ui.hint("안경의 Wi-Fi로 목록을 받아 와요. 받은 파일은 Pictures/자비스 안경(사진), Movies/자비스 안경(동영상)에 저장돼요."))
        mediaStatus = TextView(activity).apply {
            textSize = 14f
            setTextColor(ui.sub)
            setPadding(0, ui.dp(12), 0, ui.dp(12))
            setLineSpacing(ui.dp(3).toFloat(), 1f)
        }
        mediaCard.addView(mediaStatus)
        fetchButton = ui.primaryButton("사진·동영상 가져오기") { onFetch() }
        mediaCard.addView(fetchButton)
        cancelButton = ui.secondaryButton("중지") { GlassesWifi.cancelAll(activity) }
        cancelButton.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = ui.dp(8) }
        cancelButton.visibility = View.GONE
        mediaCard.addView(cancelButton)

        filesEmpty = TextView(activity).apply {
            textSize = 13f
            setTextColor(ui.sub)
            setPadding(0, ui.dp(12), 0, 0)
            text = "아직 목록을 받아 오지 않았어요"
        }
        mediaCard.addView(filesEmpty)
        filesContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ui.dp(8), 0, 0)
        }
        mediaCard.addView(filesContainer)

        selectionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, ui.dp(10), 0, 0)
        }
        downloadSelectedButton = ui.primaryButton("선택한 파일 받기") { onDownloadSelected() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f)
        }
        downloadAllButton = ui.secondaryButton("전체") { onDownloadAll() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f)
        }
        selectionRow.addView(downloadSelectedButton)
        selectionRow.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(ui.dp(8), 1) })
        selectionRow.addView(downloadAllButton)
        selectionRow.visibility = View.GONE
        mediaCard.addView(selectionRow)

        downloadText = TextView(activity).apply {
            textSize = 13f
            setTextColor(ui.sub)
            setPadding(0, ui.dp(10), 0, 0)
            setLineSpacing(ui.dp(3).toFloat(), 1f)
        }
        mediaCard.addView(downloadText)
        content.addView(mediaCard)

        // ---- 안경 데이터 삭제 ----
        content.addView(ui.sectionLabel("안경 데이터 삭제"))
        val deleteCard = ui.card()
        val deleteTitleRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        deleteTitleRow.addView(ui.body("안경에서 사진·동영상 지우기", 17f).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        deleteTitleRow.addView(ui.badge("시험용 · 미검증", false))
        deleteCard.addView(deleteTitleRow)
        deleteHint = TextView(activity).apply {
            textSize = 13f
            setTextColor(ui.sub)
            setPadding(0, ui.dp(8), 0, ui.dp(12))
            setLineSpacing(ui.dp(3).toFloat(), 1f)
            text = "연구 노트 기준 삭제는 0x44 + 30 00(전송 완료 통지)로만 가능하고, 자동으로 보내면 안 돼요. " +
                "확인 창을 거쳐 한 번만 보내고, 보낸 프레임을 로그에 남겨요. 이 안경에서 실제로 지워지는지는 아직 확인 전이에요."
        }
        deleteCard.addView(deleteHint)
        deleteCard.addView(ui.dangerButton("안경 사진·동영상 삭제 (확인 필요)") { onDelete() })
        content.addView(deleteCard)

        // ---- 로그 ----
        content.addView(ui.sectionLabel("안경 명령 로그"))
        val logCard = ui.card()
        logView = TextView(activity).apply {
            textSize = 12f
            setTextColor(ui.sub)
            setLineSpacing(ui.dp(3).toFloat(), 1f)
        }
        logCard.addView(logView)
        logCard.addView(ui.spacer(10))
        logCard.addView(ui.smallButton("진단 로그 복사") { PikraDiag.copy(activity) })
        content.addView(logCard)

        content.addView(ui.spacer(24))
        return ScrollView(activity).apply {
            setBackgroundColor(ui.bg)
            isFillViewport = true
            addView(content)
        }
    }

    // ---------------- 동작 ----------------

    private fun onFind() {
        if (GlassesManager.scanning) {
            GlassesManager.stopScan()
            return
        }
        activity.requestBlePermissions { startScan() }
    }

    private fun startScan() {
        if (!GlassesManager.isBluetoothEnabled()) {
            activity.toast("Bluetooth를 먼저 켜 주세요")
            try {
                activity.startActivity(android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: Exception) {
            }
            return
        }
        GlassesManager.startScan(activity)
    }

    private fun onFetch() {
        if (!PikraPerms.hasWifiPermissions(activity)) {
            activity.requestWifiPermissions()
            return
        }
        if (GlassesManager.connectionState != "connected") {
            activity.toast("먼저 안경을 연결해 주세요")
            return
        }
        selected.clear()
        GlassesWifi.startFetch(activity)
    }

    private fun onDownloadSelected() {
        val list = GlassesWifi.files.filter { selected.contains(keyOf(it)) }
        if (list.isEmpty()) {
            activity.toast("받을 파일을 먼저 골라 주세요")
            return
        }
        GlassesWifi.downloadFiles(activity, list)
    }

    private fun onDownloadAll() {
        val list = GlassesWifi.files
        if (list.isEmpty()) return
        GlassesWifi.downloadFiles(activity, list)
    }

    private fun onDelete() {
        val message = "정말 안경에서 지울까요?\n\n" +
            "· 보낼 프레임(0x44 + 30 00)은 진단 로그에 남아요.\n" +
            "· 이 안경에서 실제로 지워지는지는 아직 확인되지 않았어요(시험용).\n" +
            "· 이미 폰으로 받아 둔 파일은 그대로 남아요."
        AlertDialog.Builder(activity)
            .setTitle("안경 데이터 삭제")
            .setMessage(message)
            .setPositiveButton("지우기") { _, _ ->
                val frame = GlassesManager.sendDeleteCommand(activity)
                lastDeleteFrame = frame ?: "전송 실패"
                activity.toast(if (frame != null) "삭제 명령을 보냈어요 (시험용·미검증)" else "삭제 명령을 보내지 못했어요")
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun keyOf(f: GlassesWifi.GlassesFile): String = "${f.name}|${f.size}"

    // ---------------- 갱신 ----------------

    override fun refresh() {
        if (!::stateTitle.isInitialized) return
        val connected = GlassesManager.connectionState == "connected"
        val scanning = GlassesManager.scanning
        stateBadge.text = when {
            connected -> "● 안경 연결됨"
            scanning -> "● 안경 찾는 중…"
            GlassesManager.connectionState == "connecting" -> "● 연결 중…"
            else -> "● 연결 안 됨"
        }
        stateBadge.setTextColor(if (connected) ui.ok else ui.sub)
        stateTitle.text = when {
            connected -> "안경이 연결돼 있어요"
            scanning -> "안경을 찾는 중이에요"
            GlassesManager.connectionState == "connecting" -> "안경에 연결하는 중이에요"
            else -> "안경이 연결되지 않았어요"
        }
        val name = GlassesManager.activeName.ifBlank { GlassesManager.savedName }
        val mac = GlassesManager.activeMac.ifBlank { GlassesManager.savedMac }
        stateDetail.text = buildString {
            append(GlassesManager.statusText)
            if (name.isNotBlank() || mac.isNotBlank()) {
                append("\n")
                append(name.ifBlank { "(이름 없음)" })
                if (mac.isNotBlank()) append(" · $mac")
            }
            if (GlassesManager.familyText.isNotBlank()) append("\n계열: ${GlassesManager.familyText}")
        }
        val bp = GlassesManager.batteryPercent
        batteryView.text = when {
            bp >= 0 -> "배터리 $bp%" + (if (GlassesManager.batteryCharging) " (충전 중)" else "")
            connected && GlassesManager.batteryRawHex.isNotBlank() -> "배터리 응답: ${GlassesManager.batteryRawHex}"
            connected -> "배터리: 아직 확인 전"
            else -> "배터리 —"
        }
        findButton.text = if (scanning) "찾는 중… (누르면 중지)" else "안경 찾기 (10초)"
        disconnectButton.isEnabled = connected || GlassesManager.autoConnect
        reconnectButton.isEnabled = GlassesManager.savedMac.isNotBlank() && !connected
        batteryButton.isEnabled = connected
        batteryButton.alpha = if (connected) 1f else 0.5f

        // 기기 목록
        val devices = GlassesManager.snapshotDevices()
        val signature = devices.joinToString("|") { "${it.mac}:${it.name}:${it.rssi / 10}" }
        if (signature != renderedDevicesSignature) {
            renderedDevicesSignature = signature
            devicesContainer.removeAllViews()
            for (d in devices.take(20)) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, ui.dp(8), 0, ui.dp(8))
                }
                val label = buildString {
                    append(if (d.name.isNotBlank()) d.name else "(이름 없음)")
                    if (d.heycyanAdvertised) append(" · HeyCyan")
                    if (d.eyevueAdvertised) append(" · EyeVue")
                    append("\n${d.mac} · ${d.rssi} dBm")
                }
                row.addView(TextView(activity).apply {
                    text = label
                    textSize = 13f
                    setTextColor(ui.textColor)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(ui.smallButton("연결") {
                    activity.requestBlePermissions {
                        if (!PikraState.isListening) {
                            try {
                                PikraService.start(activity)
                            } catch (_: Exception) {
                            }
                        }
                        GlassesManager.connect(activity, d.mac, d.name)
                    }
                })
                devicesContainer.addView(row)
            }
        }
        devicesCard.visibility = if (devices.isEmpty()) View.GONE else View.VISIBLE
        if (devices.isEmpty() && GlassesManager.scanMessage.isNotBlank()) {
            devicesCard.visibility = View.VISIBLE
        }

        // 미디어
        val busy = GlassesWifi.busy
        fetchButton.isEnabled = !busy
        fetchButton.alpha = if (busy) 0.5f else 1f
        fetchButton.text = when {
            GlassesWifi.stage == "requesting" -> "Wi-Fi 정보 요청 중…"
            GlassesWifi.stage == "connecting" -> "안경 Wi-Fi 연결 중…"
            GlassesWifi.stage == "listing" -> "파일 목록 받는 중…"
            GlassesWifi.stage == "downloading" -> "내려받는 중…"
            else -> "사진·동영상 가져오기"
        }
        cancelButton.visibility = if (busy || GlassesWifi.wifiConnected) View.VISIBLE else View.GONE
        val status = buildString {
            if (GlassesWifi.statusText.isNotBlank()) append(GlassesWifi.statusText)
            if (GlassesWifi.wifiConnected) {
                if (isNotEmpty()) append("\n")
                append("안경 Wi-Fi 연결됨 (${GlassesWifi.wifiNetworkName})")
            }
            if (GlassesWifi.listPath.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append("목록 경로: ${GlassesWifi.listPath}")
            }
            if (GlassesWifi.stage == "error" && GlassesWifi.lastError.contains("목록")) {
                if (isNotEmpty()) append("\n")
                append("이 안경에서는 아직 목록을 못 받아왔어요 — 진단 로그 복사로 시도한 경로를 확인해 주세요")
            }
            if (isEmpty()) append("안경을 연결한 뒤 '사진·동영상 가져오기'를 눌러 주세요")
        }
        mediaStatus.text = status

        if (renderedVersion != GlassesWifi.filesVersion) {
            renderedVersion = GlassesWifi.filesVersion
            selected.clear()
            rebuildFileList()
        }
        filesEmpty.visibility = if (GlassesWifi.files.isEmpty()) View.VISIBLE else View.GONE
        selectionRow.visibility = if (GlassesWifi.files.isEmpty()) View.GONE else View.VISIBLE
        downloadSelectedButton.text = "선택한 파일 받기 (${selected.size})"
        downloadSelectedButton.isEnabled = selected.isNotEmpty() && !busy
        downloadSelectedButton.alpha = if (selected.isNotEmpty() && !busy) 1f else 0.5f
        downloadAllButton.isEnabled = !busy
        downloadAllButton.alpha = if (busy) 0.5f else 1f
        downloadText.text = GlassesWifi.downloadText
        if (lastDeleteFrame.isNotBlank()) {
            deleteHint.text = "마지막 삭제 프레임: $lastDeleteFrame (시험용·미검증 · 로그에 기록됨)"
        }
        val logs = GlassesManager.logSnapshot()
        logView.text = if (logs.isEmpty()) "아직 기록이 없어요" else logs.takeLast(20).joinToString("\n")
    }

    private fun rebuildFileList() {
        filesContainer.removeAllViews()
        val list = GlassesWifi.files
        for ((idx, f) in list.withIndex()) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, ui.dp(6), 0, ui.dp(6))
            }
            val check = CheckBox(activity).apply {
                isChecked = selected.contains(keyOf(f))
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected.add(keyOf(f)) else selected.remove(keyOf(f))
                    downloadSelectedButton.text = "선택한 파일 받기 (${selected.size})"
                    downloadSelectedButton.isEnabled = selected.isNotEmpty()
                }
            }
            row.addView(check)
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(activity).apply {
                text = f.name.substringAfterLast('/')
                textSize = 14f
                setTextColor(ui.textColor)
                maxLines = 1
            })
            col.addView(TextView(activity).apply {
                text = "${if (f.isVideo) "동영상" else "사진"} · ${GlassesWifi.formatSize(f.size)} · ${f.timeText}"
                textSize = 12f
                setTextColor(ui.sub)
            })
            row.addView(col)
            row.addView(ui.badge(if (f.isVideo) "동영상" else "사진", true))
            filesContainer.addView(row)
            if (idx < list.size - 1) filesContainer.addView(ui.divider())
        }
    }
}
