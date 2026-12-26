package com.jarvis.pikra

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 두 가지 일을 하는 접근성 서비스.
 *
 * 1) '피크라' 호출로 pickle://call 을 쏜 직후([PikraState.isPendingActive])에만 피클 앱 화면에서
 *    '통화 시작' 버튼을 찾아 한 번 눌러 준다. 호출 건당 클릭은 1회뿐이고, 20초가 지나면 스스로 아무것도 하지 않는다.
 *    잠금 화면 상태에서는 피클 화면이 잠금 화면 뒤에 있을 수 있어, 활성 창뿐 아니라 접근 가능한 모든 창(windows)을 훑는다.
 *
 * 2) 피클 앱 알림으로 오는 기계용 신호(pikra:photo / pikra:video-start / pikra:video-stop)를 감지해
 *    안경에 사진/동영상 BLE 명령을 보낸다. 통화 중에는 피크라가 마이크를 못 쓰므로 이 경로가 통화 중 촬영의 다리 역할을 한다.
 *    (알림 본문을 읽으므로 accessibility_service_config.xml의 eventTypes에 typeNotificationStateChanged 가 필요하다.)
 *
 * 3) 통화 중 안경 뒤쪽 버튼(0x59)을 다시 누르면([PikraState.isEndCallPending]) 통화 중일 때만·요청 직후 3초 창 안에서만
 *    피클 화면 트리의 '통화 종료' 버튼을 찾아 누른다. 성공/실패/못 찾음과 후보 라벨을 진단 로그에 남긴다.
 */
class PikraAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var polling = false

    /** 통화 끊기 버튼 찾기 폴링 상태와, 못 찾았을 때 진단 로그에 남길 후보 라벨 모음. */
    private var endCallPolling = false
    private val endCallCandidates = LinkedHashSet<String>()

    /** 이번 끊기 창에서 찾은 종료 버튼 라벨(찾았는데 클릭이 계속 실패한 경우를 '못 찾음'과 구분해 기록). */
    private var endCallFoundLabel: String? = null

    /** 마지막으로 좌표 탭(dispatchGesture)을 보낸 시각 — 너무 자주 보내지 않게 간격을 둔다. */
    private var endCallLastGestureAt = 0L

    private val endCallRunnable = object : Runnable {
        override fun run() {
            if (!PikraState.isEndCallOpen()) {
                endCallPolling = false
                return
            }
            if (!PikraState.isEndCallPending()) {
                // 요청 후 창 안에서 못 끝냈다 — '버튼을 찾았지만 클릭 실패'와 '못 찾음'을 구분해 남긴다.
                endCallPolling = false
                val found = endCallFoundLabel
                if (found != null) {
                    PikraState.finishEndCall(
                        "통화 종료 버튼 클릭 실패",
                        found,
                        endCallCandidates.joinToString(" | ")
                    )
                } else {
                    PikraState.finishEndCall(
                        "통화 종료 버튼 못 찾음",
                        null,
                        endCallCandidates.joinToString(" | ")
                    )
                }
                endCallCandidates.clear()
                endCallFoundLabel = null
                return
            }
            scanEndCallOnce()
            if (PikraState.isEndCallPending()) {
                handler.postDelayed(this, POLL_INTERVAL_MS)
            } else {
                endCallPolling = false
            }
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!PikraState.isPendingActive()) {
                polling = false
                return
            }
            scanOnce()
            if (PikraState.isPendingActive()) {
                handler.postDelayed(this, POLL_INTERVAL_MS)
            } else {
                polling = false
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        PikraNotify.ensureChannels(this)
        GlassesManager.init(this)
        GlassesManager.appendLog(
            "${SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())} 접근성 서비스 연결됨 (알림 신호 수신 준비)"
        )
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        handler.removeCallbacks(pollRunnable)
        handler.removeCallbacks(endCallRunnable)
        polling = false
        endCallPolling = false
        endCallCandidates.clear()
        endCallFoundLabel = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // 피클 채팅 신호 알림 — 통화 중에도 이 경로로 안경 명령을 보낸다.
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            handleNotificationSignal(event)
            return
        }
        // 안경 버튼으로 통화 끊기를 요청한 직후: 피클 창 이벤트가 올 때마다 종료 버튼을 찾아 누른다.
        if (PikraState.isEndCallPending()) {
            val endPkg = event.packageName?.toString()
            if (endPkg == PikraState.OWN_PACKAGE) {
                ensureEndCallPolling()
            } else if (PikraState.isEndCallAllowedPackage(endPkg)) {
                scanEndCallOnce()
                ensureEndCallPolling()
            }
        }
        if (!PikraState.isPendingActive()) return
        val pkg = event.packageName?.toString()
        if (pkg == PikraState.OWN_PACKAGE) {
            // 피크라가 통화 화면을 열었거나 잠금 화면 안내 창이 떴다 — 창 이벤트가 잠잠해도 폴링을 시작한다.
            ensurePolling()
            return
        }
        if (!PikraState.isAllowedPackage(pkg)) return
        scanOnce()
        ensurePolling()
    }

    /** 창 이벤트가 잠잠해도 확인 창이 뜨는 즉시 누르도록 150ms마다 짧게 확인한다. */
    private fun ensurePolling() {
        if (polling) return
        polling = true
        handler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    /** 통화 종료 버튼 찾기 폴링 — 요청 창(3초)이 끝나면 스스로 멈춘다. */
    private fun ensureEndCallPolling() {
        if (endCallPolling) return
        endCallPolling = true
        handler.postDelayed(endCallRunnable, POLL_INTERVAL_MS)
    }

    // ---------------- 피클 채팅 신호(알림) → 안경 명령 ----------------

    /**
     * 피클 앱 알림의 제목·본문에서 기계용 신호 문구를 찾아 안경에 사진/동영상 명령을 보낸다.
     *  · pikra:photo → 사진 촬영
     *  · pikra:video-start → 동영상 녹화 시작
     *  · pikra:video-stop → 동영상 녹화 정지
     * 대소문자·공백은 무시한다. 알림 패키지가 피클(또는 피크라 자신)이 아니면 무시하고,
     * 같은 신호가 알림 갱신으로 연달아 와도 1.5초 안에는 한 번만 처리한다.
     */
    private fun handleNotificationSignal(event: AccessibilityEvent) {
        val texts = ArrayList<String>()
        try {
            for (t in event.text) {
                if (t != null) texts.add(t.toString())
            }
        } catch (_: Exception) {
        }
        try {
            val n = event.parcelableData as? Notification
            val ex = n?.extras
            if (ex != null) {
                for (key in NOTIFICATION_TEXT_KEYS) {
                    val v = ex.getCharSequence(key)?.toString()
                    if (!v.isNullOrBlank()) texts.add(v)
                }
            }
        } catch (_: Exception) {
        }
        if (texts.isEmpty()) return
        val pkg = event.packageName?.toString().orEmpty()
        val picklePkg0 = resolvePicklePackage() ?: PikraState.lastLaunchPkg(this).takeIf { it.isNotBlank() }
        val fromPickle = picklePkg0 == null || pkg == picklePkg0 || pkg == PikraState.OWN_PACKAGE

        // 1) 문자 발송 신호 — pikra:sms:<번호>|<내용>
        val sms = PikraSms.parse(texts)
        if (sms != null) {
            if (!fromPickle) {
                GlassesManager.appendLog("${nowText()} 문자 신호처럼 보이는 알림이지만 피클 알림이 아니어서 무시: $pkg")
                return
            }
            val now = System.currentTimeMillis()
            synchronized(signalLock) {
                if (SMS_TOKEN == lastSignalToken && now - lastSignalAt < SIGNAL_COOLDOWN_MS) return
                lastSignalToken = SMS_TOKEN
                lastSignalAt = now
            }
            GlassesManager.appendLog("${nowText(now)} 채팅 신호 수신: ${PikraSms.PREFIX}${sms.number} (알림 패키지=$pkg)")
            PikraSms.send(this, sms, "채팅 신호")
            return
        }

        // 2) 안경 사진·동영상 신호 — pikra:photo / pikra:video-start / pikra:video-stop
        val combined = texts.joinToString(" \n ")
        val compact = combined.lowercase().replace(WHITESPACE_REGEX, "")
        val hit = SIGNAL_TOKENS.firstOrNull { compact.contains(it.first) } ?: return
        if (!fromPickle) {
            GlassesManager.appendLog(
                "${nowText()} 신호처럼 보이는 알림이지만 피클 알림이 아니어서 무시: $pkg (${hit.first})"
            )
            return
        }
        val now = System.currentTimeMillis()
        synchronized(signalLock) {
            if (hit.first == lastSignalToken && now - lastSignalAt < SIGNAL_COOLDOWN_MS) return
            lastSignalToken = hit.first
            lastSignalAt = now
        }
        GlassesManager.appendLog(
            "${nowText(now)} 채팅 신호 수신: ${hit.first} (알림 패키지=$pkg)"
        )
        GlassesManager.runCommand(this, hit.second, "채팅 신호")
    }

    private fun nowText(ms: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(ms))

    /** pickle://call 을 처리할 수 있는 앱(피클)의 패키지 이름. */
    private fun resolvePicklePackage(): String? = try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("pickle://call"))
        val matches = packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        (matches.firstOrNull() ?: packageManager.queryIntentActivities(intent, 0).firstOrNull())
            ?.activityInfo?.packageName
    } catch (_: Exception) {
        null
    }

    private fun scanOnce() {
        if (!PikraState.isPendingActive()) return
        for (root in collectRoots()) {
            val pkg = try {
                root.packageName?.toString()
            } catch (_: Exception) {
                null
            }
            if (!PikraState.isAllowedPackage(pkg)) continue
            val hit = findStartCallButton(root) ?: continue
            if (!PikraState.tryClaimForClick()) return
            val clicked = try {
                hit.second.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Exception) {
                false
            }
            PikraState.markClicked(this, clicked, hit.first)
            PikraNotify.postAlert(
                this,
                if (clicked) "피클 통화 시작 버튼을 눌렀어요" else "통화 시작 버튼을 찾았지만 누르지 못했어요"
            )
            polling = false
            handler.removeCallbacks(pollRunnable)
            return
        }
    }

    /** 활성 창 + 접근 가능한 모든 창의 루트 노드(잠금 화면 뒤의 피클 창까지 포함). */
    private fun collectRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        try {
            rootInActiveWindow?.let { roots.add(it) }
        } catch (_: Exception) {
        }
        try {
            for (w in windows) {
                val r = try {
                    w.root
                } catch (_: Exception) {
                    null
                } ?: continue
                if (roots.none { it === r || it.equals(r) }) roots.add(r)
            }
        } catch (_: Exception) {
        }
        return roots
    }

    /** 화면 트리에서 '통화 시작' 버튼을 찾는다. 정확히 일치하는 쪽을 먼저 고른다. */
    private fun findStartCallButton(root: AccessibilityNodeInfo): Pair<String, AccessibilityNodeInfo>? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var partial: Pair<String, AccessibilityNodeInfo>? = null
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val (node, depth) = queue.removeFirst()
            visited++
            val labels = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            for (raw in labels) {
                val label = raw.trim()
                if (label.isEmpty()) continue
                val compact = label.replace(WHITESPACE_REGEX, "")
                if (compact in EXACT_BUTTON_LABELS) {
                    return label to findClickable(node)
                }
                if (partial == null && compact.contains("통화시작") && !compact.contains("취소")) {
                    partial = label to findClickable(node)
                }
            }
            if (depth < MAX_DEPTH) {
                for (i in 0 until node.childCount) {
                    val child = try {
                        node.getChild(i)
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    queue.add(child to (depth + 1))
                }
            }
        }
        return partial
    }

    // ---------------- 안경 버튼 재누름 → 통화 끊기 ----------------

    /**
     * 통화 중일 때만 호출된다. 피클 화면 트리에서 '통화 종료' 버튼을 찾아 한 번 누른다.
     *  · ACTION_CLICK이 한 번에 안 되면(노드 비활성·화면 전환 순간 등) 같은 창 안에서 계속 다시 시도한다.
     *    실패할 때마다 즉시 포기하지 않고 창(5초)이 끝날 때까지 폴링한다.
     *  · 클릭 성공 시에만 성공 기록과 종료음을 울리고, 창이 끝나면 찾은 라벨을 남겨 '클릭 실패'를 기록한다.
     */
    private fun scanEndCallOnce() {
        if (!PikraState.isEndCallPending()) return
        for (root in collectRoots()) {
            val pkg = try {
                root.packageName?.toString()
            } catch (_: Exception) {
                null
            }
            if (!PikraState.isEndCallAllowedPackage(pkg)) continue
            val hit = findEndCallButton(root, endCallCandidates) ?: continue
            endCallFoundLabel = hit.first
            val method = tryClickEndCallButton(hit.second)
            if (method != null) {
                val result = if (method == "좌표 탭") "통화 종료 버튼 좌표 탭 성공" else "통화 종료 버튼 클릭 성공"
                PikraState.finishEndCall(result, hit.first, null, success = true)
                // 통화 끊기 클릭 성공 — 종료음을 바로 울려 달라고 서비스에 알린다.
                // (뒤따라 오는 통화 종료 감지와 겹쳐도 PikraService의 중복 재생 가드가 한 번만 울리게 한다.)
                PikraState.requestEndTone("안경 버튼 끊기")
                endCallCandidates.clear()
                endCallFoundLabel = null
                endCallPolling = false
                handler.removeCallbacks(endCallRunnable)
            }
            // 실패하면 endCallRunnable 폴링이 창이 끝날 때까지 다시 시도한다.
            return
        }
    }

    /**
     * 종료 버튼 라벨 노드를 실제로 누른다. 성공하면 사용한 방법("클릭" 또는 "좌표 탭")을 돌려준다.
     *  1) 라벨 노드 자신 + 위로 최대 END_CALL_CLICK_MAX_UP(12) 깊이까지 조상을 새로고침하며 ACTION_CLICK 시도
     *     — 기존 findClickable은 isClickable && isEnabled인 조상이 5단계 안에 없으면 라벨 노드를 그대로 돌려줘
     *       performAction이 항상 false였다('통화 종료 버튼 클릭 실패 (종료)').
     *  2) 라벨 아래 자식 중 클릭 가능한 노드 시도(아이콘 버튼 등)
     *  3) 마지막으로 좌표 탭(dispatchGesture) — 화면 전환 순간에 노드 클릭이 막혀도 실제 버튼 좌표를 누른다.
     */
    private fun tryClickEndCallButton(node: AccessibilityNodeInfo): String? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        var clickableAncestor: AccessibilityNodeInfo? = null
        while (current != null && depth <= END_CALL_CLICK_MAX_UP) {
            val cur = current
            try {
                cur.refresh()
            } catch (_: Exception) {
            }
            if (clickableAncestor == null && cur.isClickable && cur.isVisibleToUser) {
                clickableAncestor = cur
            }
            try {
                if (cur.isEnabled && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "클릭"
            } catch (_: Exception) {
            }
            current = try {
                cur.parent
            } catch (_: Exception) {
                null
            }
            depth++
        }
        // 2) 라벨 아래 따로 클릭 가능한 자식이 있으면 시도한다.
        try {
            val q = ArrayDeque<AccessibilityNodeInfo>()
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { q.add(it) }
            }
            var visited = 0
            while (q.isNotEmpty() && visited < 30) {
                val n = q.removeFirst()
                visited++
                try {
                    n.refresh()
                    if (n.isClickable && n.isEnabled && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return "클릭"
                    }
                } catch (_: Exception) {
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { q.add(it) }
                }
            }
        } catch (_: Exception) {
        }
        // 3) 좌표 탭 — 너무 자주 보내지 않도록 간격을 둔다.
        val now = System.currentTimeMillis()
        if (now - endCallLastGestureAt >= END_CALL_GESTURE_INTERVAL_MS) {
            val target = clickableAncestor ?: node
            val rect = Rect()
            try {
                target.getBoundsInScreen(rect)
            } catch (_: Exception) {
                rect.setEmpty()
            }
            if (rect.width() > 0 && rect.height() > 0) {
                try {
                    val path = Path().apply {
                        moveTo(rect.exactCenterX(), rect.exactCenterY())
                    }
                    val gesture = GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(path, 0L, END_CALL_TAP_MS))
                        .build()
                    if (dispatchGesture(gesture, null, null)) {
                        endCallLastGestureAt = now
                        return "좌표 탭"
                    }
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    /**
     * 화면 트리에서 통화 종료 버튼을 찾는다. 정확 일치를 먼저 고르고, 부분 일치는 '통화'+'종료/끊' 조합·영문 end call/hang up 계열만.
     *  · '통화 시작' 계열 라벨은 절대 고르지 않는다.
     *  · 실패 진단을 위해 짧은 클릭 가능 노드 라벨을 candidates에 모아 둔다(최대 15개).
     */
    private fun findEndCallButton(
        root: AccessibilityNodeInfo,
        candidates: MutableSet<String>
    ): Pair<String, AccessibilityNodeInfo>? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var partial: Pair<String, AccessibilityNodeInfo>? = null
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES) {
            val (node, depth) = queue.removeFirst()
            visited++
            val labels = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            for (raw in labels) {
                val label = raw.trim()
                if (label.isEmpty()) continue
                val compact = label.replace(WHITESPACE_REGEX, "").lowercase(Locale.ROOT)
                if (compact.length <= MAX_CANDIDATE_LABEL_LEN && candidates.size < MAX_CANDIDATES &&
                    isClickableOrInsideClickable(node)
                ) {
                    candidates.add(label)
                }
                if (isStartCallLabel(compact)) continue
                if (compact in EXACT_END_CALL_LABELS) {
                    return label to findClickable(node)
                }
                if (partial == null && isPartialEndCallLabel(compact)) {
                    partial = label to findClickable(node)
                }
            }
            if (depth < MAX_DEPTH) {
                for (i in 0 until node.childCount) {
                    val child = try {
                        node.getChild(i)
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    queue.add(child to (depth + 1))
                }
            }
        }
        return partial
    }

    private fun isStartCallLabel(compact: String): Boolean =
        compact in EXACT_BUTTON_LABELS ||
            (compact.contains("통화") && compact.contains("시작")) ||
            compact.contains("startcall") || compact.contains("callstart")

    private fun isPartialEndCallLabel(compact: String): Boolean {
        if (compact.length > MAX_CANDIDATE_LABEL_LEN) return false
        if (compact.contains("통화") && (compact.contains("종료") || compact.contains("끊"))) return true
        if (compact.contains("endcall") || compact.contains("hangup")) return true
        return false
    }

    private fun isClickableOrInsideClickable(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 4) {
            if (current.isClickable) return true
            current = try {
                current.parent
            } catch (_: Exception) {
                null
            }
            depth++
        }
        return false
    }

    /** 버튼 글자가 눌리는 노드 자체가 아니면 위로 올라가며 클릭 가능한 부모를 찾는다. */
    private fun findClickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isClickable && current.isEnabled) return current
            current = current.parent
            depth++
        }
        return node
    }

    companion object {
        const val POLL_INTERVAL_MS = 150L
        private const val MAX_NODES = 400
        private const val MAX_DEPTH = 30

        /** 통화 끊기 버튼 클릭 보강 수치 — 조상 12단계까지 ACTION_CLICK 시도, 좌표 탭은 420ms 간격. */
        private const val END_CALL_CLICK_MAX_UP = 12
        private const val END_CALL_GESTURE_INTERVAL_MS = 420L
        private const val END_CALL_TAP_MS = 60L
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val EXACT_BUTTON_LABELS = setOf(
            "통화시작", "통화시작하기", "통화연결", "전화걸기", "통화걸기"
        )

        /** 공백 제거·소문자 변환 후 정확 일치로 고르는 통화 종료 버튼 라벨. */
        private val EXACT_END_CALL_LABELS = setOf(
            "통화종료", "통화종료하기", "통화끊기", "끊기", "종료", "종료하기",
            "endcall", "end", "hangup", "hangupcall"
        )

        private const val MAX_CANDIDATE_LABEL_LEN = 24
        private const val MAX_CANDIDATES = 15

        /** 피클 채팅 신호 문구(소문자·공백 제거 후 부분 일치) → 안경 명령. */
        private val SIGNAL_TOKENS = listOf(
            "pikra:video-start" to GlassesManager.GlassesCommand.VIDEO_START,
            "pikra:video-stop" to GlassesManager.GlassesCommand.VIDEO_STOP,
            "pikra:photo" to GlassesManager.GlassesCommand.PHOTO,
            "pikra:explain" to GlassesManager.GlassesCommand.EXPLAIN,
            "pikra:delete-last" to GlassesManager.GlassesCommand.DELETE_LAST
        )

        private val NOTIFICATION_TEXT_KEYS = arrayOf(
            Notification.EXTRA_TITLE,
            Notification.EXTRA_TEXT,
            Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_SUMMARY_TEXT,
            Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_INFO_TEXT
        )

        private const val SIGNAL_COOLDOWN_MS = 1_500L
        private const val SMS_TOKEN = "pikra:sms:"
        private val signalLock = Any()
        private var lastSignalToken: String = ""
        private var lastSignalAt: Long = 0L

        @Volatile
        private var instance: PikraAccessibilityService? = null

        /** 피크라가 통화 화면을 연 직후 호출 — 창 이벤트가 오지 않아도 즉시 버튼 찾기를 시작한다. */
        fun kickPolling() {
            val svc = instance ?: return
            svc.handler.post {
                if (!PikraState.isPendingActive()) return@post
                svc.scanOnce()
                if (PikraState.isPendingActive()) svc.ensurePolling()
            }
        }

        /**
         * 안경 버튼으로 통화 끊기를 요청한 직후 호출 — 접근성 서비스가 연결돼 있으면 바로 종료 버튼 찾기를 시작한다.
         * 연결돼 있지 않으면 false를 돌려 호출 쪽(PikraService)이 '접근성 서비스 연결 안 됨'으로 기록하게 한다.
         */
        fun kickEndCall(): Boolean {
            val svc = instance ?: return false
            svc.handler.post {
                if (!PikraState.isEndCallOpen()) return@post
                svc.endCallCandidates.clear()
                svc.endCallFoundLabel = null
                svc.endCallLastGestureAt = 0L
                svc.scanEndCallOnce()
                if (PikraState.isEndCallPending()) {
                    svc.ensureEndCallPolling()
                } else if (PikraState.isEndCallOpen()) {
                    val found = svc.endCallFoundLabel
                    if (found != null) {
                        PikraState.finishEndCall(
                            "통화 종료 버튼 클릭 실패",
                            found,
                            svc.endCallCandidates.joinToString(" | ")
                        )
                    } else {
                        PikraState.finishEndCall(
                            "통화 종료 버튼 못 찾음",
                            null,
                            svc.endCallCandidates.joinToString(" | ")
                        )
                    }
                    svc.endCallCandidates.clear()
                    svc.endCallFoundLabel = null
                }
            }
            return true
        }
    }
}
