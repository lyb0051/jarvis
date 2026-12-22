package com.jarvis.pikra

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque

/**
 * '피크라' 호출로 pickle://call 을 쏜 직후([PikraState.isPendingActive])에만 동작하는
 * 접근성 서비스. 피클 앱 화면에서 '통화 시작' 버튼을 찾으면 바로 한 번 눌러 준다.
 * 호출 건당 클릭은 1회뿐이고, 20초가 지나면 스스로 아무것도 하지 않는다.
 */
class PikraAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var polling = false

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
        PikraNotify.ensureChannels(this)
    }

    override fun onDestroy() {
        handler.removeCallbacks(pollRunnable)
        polling = false
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!PikraState.isPendingActive()) return
        val pkg = event.packageName?.toString()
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

    private fun scanOnce() {
        if (!PikraState.isPendingActive()) return
        val root = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        } ?: return
        if (!PikraState.isAllowedPackage(root.packageName?.toString())) return
        val hit = findStartCallButton(root) ?: return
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
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val EXACT_BUTTON_LABELS = setOf(
            "통화시작", "통화시작하기", "통화연결", "전화걸기", "통화걸기"
        )
    }
}
