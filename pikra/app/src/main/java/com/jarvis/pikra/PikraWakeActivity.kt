package com.jarvis.pikra

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 잠금 화면·화면 꺼짐 상태에서 호출어가 들렸을 때, 화면을 켜고 잠금 화면 위에 잠깐 떠서
 * pickle://call 을 여는 투명 액티비티(새 빌드).
 *
 * - showWhenLocked + turnScreenOn 이라 보안 잠금(PIN/지문) 위에도 표시되고 화면을 켠다.
 * - 이 액티비티가 화면에 보이는(포그라운드) 상태에서 피클 앱 인텐트를 쏘므로
 *   백그라운드 activity 시작 제한(BAL)에 막히지 않는다.
 * - 피클 앱 화면은 피클 앱이 잠금 화면 표시를 허용했을 때만 잠금 화면 위에 보인다.
 *   그렇지 않으면 잠금 화면 뒤에 뜨지만, 접근성 서비스가 모든 창을 훑어 '통화 시작' 버튼을 찾아 누른다.
 * - 화면이 켜져 있고 잠금이 풀려 있으면 투명하게 잠깐 떴다가 바로 사라진다.
 */
class PikraWakeActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private var launchedPickle = false
    private var launchedAt = 0L
    private var lockedDevice = false
    private var finishScheduled = false
    private var uiBuilt = false
    private var pendingAutoDismiss: Runnable? = null
    private var autoDismissTarget: String = ""
    private var keyguardDiagPrefix: String = ""

    // ---- 화면 켜짐 보강(2026-12-25 실기: 소리는 들리고 통화는 붙었지만 화면이 꺼진 채 남던 문제) ----
    /** 화면 꺼짐 호출 시 화면을 직접 깨우는 웨이크록(ACQUIRE_CAUSES_WAKEUP). */
    private var wakeLock: PowerManager.WakeLock? = null
    /** launch()가 넘긴 호출 직전 화면·잠금·권한 상태 한 줄(진단용). */
    private var wakeInfo: String = ""
    private var wakeStartedAt = 0L
    private var screenCheckDone = false
    private var screenRetryCount = 0
    private var autoDismissWaitStartAt = 0L

    /** setTurnScreenOn이 안 먹힌 기기에서도 화면이 켜졌는지 직접 확인하고 다시 시도한다. */
    private fun scheduleScreenCheck(delayMs: Long) {
        handler.postDelayed({
            if (isFinishing || screenCheckDone) return@postDelayed
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm?.isInteractive == true) {
                recordScreenOn()
                return@postDelayed
            }
            if (screenRetryCount < SCREEN_RETRY_MAX) {
                screenRetryCount++
                // turnScreenOn·창 플래그를 다시 적용하고 웨이크록을 다시 잡아 본다.
                showOverLockScreen()
                acquireWakeLock()
                scheduleScreenCheck(SCREEN_RETRY_INTERVAL_MS)
            } else {
                recordScreenOff()
            }
        }, delayMs)
    }

    private fun recordScreenOn() {
        if (screenCheckDone) return
        screenCheckDone = true
        val elapsed = System.currentTimeMillis() - wakeStartedAt
        val retry = if (screenRetryCount > 0) "·재시도 ${screenRetryCount}회" else ""
        PikraState.lastWakeStatus =
            "${formatTime(wakeStartedAt)} · 화면 켜짐 호출: $wakeInfo → 화면 켜짐(${elapsed}ms, 웨이크록=사용$retry)"
        PikraNotify.cancelWakeFullScreenIntent(this)
    }

    private fun recordScreenOff() {
        if (screenCheckDone) return
        screenCheckDone = true
        PikraState.lastWakeStatus =
            "${formatTime(wakeStartedAt)} · 화면 켜짐 호출: $wakeInfo → 화면 꺼짐 유지(재시도 ${screenRetryCount}회)"
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            var wl = wakeLock
            if (wl == null) {
                @Suppress("DEPRECATION")
                val flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE
                wl = pm.newWakeLock(flags, "pikra:wake")
                wl.setReferenceCounted(false)
                wakeLock = wl
            }
            wl.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private val autoDismissTimeout = Runnable {
        if (isFinishing) return@Runnable
        if (!launchedPickle && autoDismissTarget.isNotBlank()) {
            setKeyguardDiag("타임아웃")
            if (uiBuilt) statusView.text = "자동으로 넘기지 못했어요 — 아래 버튼으로 잠금을 풀어 주세요"
            launchPickleCall(autoDismissTarget)
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (isFinishing) return
            val now = System.currentTimeMillis()
            val clickAt = PikraState.lastClickAt(this@PikraWakeActivity)
            if (launchedAt > 0L && clickAt >= launchedAt) {
                if (uiBuilt) statusView.text = "피클 통화 시작 버튼을 눌렀어요 — 연결 중…"
                scheduleFinish(1_200L)
                return
            }
            if (now - launchedAt > WAKE_ACTIVITY_MAX_MS) {
                if (uiBuilt) statusView.text = "피클 화면을 찾지 못했어요 — 잠금을 풀고 피클 앱을 확인해 주세요"
                scheduleFinish(2_500L)
                return
            }
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wakeStartedAt = System.currentTimeMillis()
        wakeInfo = intent.getStringExtra(EXTRA_WAKE_INFO)?.takeIf { it.isNotBlank() } ?: "정보 없음"
        applyEdgeToEdge()
        showOverLockScreen()
        // setTurnScreenOn/FLAG_TURN_SCREEN_ON이 삼성 기기에서 안 먹히는 경우를 대비해
        // FULL/SCREEN_BRIGHT + ACQUIRE_CAUSES_WAKEUP 웨이크록으로 화면을 직접 깨운다.
        acquireWakeLock()
        scheduleScreenCheck(SCREEN_CHECK_FIRST_MS)
        handleWake(fromNewIntent = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!screenCheckDone) {
            showOverLockScreen()
            acquireWakeLock()
        }
        // 풀스크린 알림과 직접 시작이 겹쳐 두 번 들어와도 같은 호출은 한 번만 연다.
        handleWake(fromNewIntent = true)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        releaseWakeLock()
        super.onDestroy()
    }

    private fun handleWake(fromNewIntent: Boolean) {
        // 화면이 이미 켜져 있을 때만 풀스크린 알림을 바로 취소한다. 화면이 꺼져 있으면
        // 시스템이 풀스크린 인텐트로 화면을 켜 줄 수 있게 알림을 남겨 둔다(recordScreenOn에서 취소).
        val pmBefore = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pmBefore?.isInteractive == true) PikraNotify.cancelWakeFullScreenIntent(this)
        val targetPackage = intent.getStringExtra(EXTRA_TARGET_PACKAGE)?.takeIf { it.isNotBlank() }
            ?: PikraState.lastLaunchPkg(this).takeIf { it.isNotBlank() }
        if (targetPackage == null) {
            PikraState.recordUnavailable(this, "피클 앱을 찾지 못했어요")
            finish()
            return
        }

        // 풀스크린 알림을 눌러 늦게 열린 경우에도 자동 클릭 창(20초)이 살아 있게 다시 준비한다.
        // 2026-12-26: 이미 이 호출의 '통화 시작'을 눌렀다면(클릭 시각 >= 호출 시각) 다시 pending을 걸지 않는다.
        // (예전에는 늦게 온 onNewIntent가 클릭 뒤 pending을 다시 걸어 20초 동안 '통화 여는 중'으로 마이크를 막았다.)
        val existingLaunchAt = PikraState.lastLaunchAt(this)
        val clickedForLaunch = existingLaunchAt > 0L && PikraState.lastClickAt(this) >= existingLaunchAt
        var launchAt = existingLaunchAt
        if (existingLaunchAt <= 0L || (!PikraState.isPendingActive() && !clickedForLaunch)) {
            PikraState.beginPending(this, targetPackage)
            launchAt = PikraState.lastLaunchAt(this)
        }
        if (!PikraState.claimLaunchHandling(launchAt)) {
            // 이미 같은 호출을 처리했다 — 새 인스턴스가 중복으로 뜬 경우에만 닫는다.
            if (!fromNewIntent && launchedAt == 0L) finish()
            return
        }
        launchedAt = launchAt
        launchedPickle = false
        finishScheduled = false
        pendingAutoDismiss?.let { handler.removeCallbacks(it) }
        pendingAutoDismiss = null
        handler.removeCallbacks(autoDismissTimeout)
        handler.removeCallbacks(pollRunnable)
        autoDismissTarget = targetPackage

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val screenOn = pm?.isInteractive ?: true
        val keyguardLocked = km?.isKeyguardLocked ?: false
        val deviceLocked = km?.isDeviceLocked ?: false
        val keyguardSecure = km?.isKeyguardSecure ?: false
        lockedDevice = !screenOn || keyguardLocked

        // 실기 진단용: 웨이크 시점의 키가드 상태와 자동 해제 결과를 MainActivity [기록]에 남긴다.
        keyguardDiagPrefix = "${formatTime(System.currentTimeMillis())} · " +
            "keyguardLocked=$keyguardLocked deviceLocked=$deviceLocked keyguardSecure=$keyguardSecure"

        if (lockedDevice) {
            if (!uiBuilt) {
                val overlayRoot = buildOverlayUi()
                setContentView(overlayRoot)
                ViewCompat.requestApplyInsets(overlayRoot)
                uiBuilt = true
            } else {
                statusView.text = "피클 통화 여는 중…"
            }
            handler.post(pollRunnable)
        }

        if (keyguardLocked && !deviceLocked) {
            // 보안 잠금(지문/PIN)은 풀려 있고 스와이프 화면만 남은 상태('잠금 해제 유지'·신뢰할 수 있는 기기 등).
            // 사람이 스와이프하지 않아도 피클 화면이 뜨도록 잠금 해제를 자동으로 요청한다.
            setKeyguardDiag("시도")
            if (uiBuilt) statusView.text = "잠금 화면을 넘기는 중…"
            // 화면이 꺼져 있었다면 setTurnScreenOn이 반영되고 포커스를 잡을 틈을 조금 준다.
            val delayMs = if (screenOn) 50L else 150L
            // 화면이 실제로 켜질 때까지 잠금 해제 요청을 잠깐 미룬다(꺼진 화면에서 성공만 처리되는 것 방지).
            autoDismissWaitStartAt = System.currentTimeMillis()
            pendingAutoDismiss = autoDismissStarter
            handler.postDelayed(autoDismissStarter, delayMs)
        } else {
            // 보안 잠금(PIN/지문)이 진짜 걸려 있으면 자동으로 PIN 입력창을 띄우지 않는다(카드+버튼 유지).
            // 잠금이 없으면 기존과 같이 바로 피클 통화를 연다.
            setKeyguardDiag("건너뜀")
            launchPickleCall(targetPackage)
            if (!lockedDevice) {
                // 잠금이 풀려 있으면 화면을 어지럽히지 않고 바로 사라진다.
                handler.postDelayed({ finish() }, 250L)
            }
        }
    }

    /**
     * 스와이프 잠금 화면(보안 잠금은 이미 해제됨)을 자동으로 넘긴다.
     * - 화면이 아직 꺼져 있으면 조금 기다렸다가(최대 AUTO_DISMISS_SCREEN_WAIT_MS) 다시 시도한다.
     * - onDismissSucceeded: 즉시 피클 통화를 연다. finish()는 pollRunnable이 클릭 성공/타임아웃을 보고 정리한다.
     * - onDismissError / onDismissCancelled: 기존처럼 피클 통화 열기로 폴백하고 카드(버튼)를 유지한다.
     * - 1.8초 안에 콜백이 오지 않으면 타임아웃으로 한 번만 폴백한다.
     */
    private val autoDismissStarter = object : Runnable {
        override fun run() {
            if (isFinishing) return
            val targetPackage = autoDismissTarget
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm?.isInteractive == false &&
                System.currentTimeMillis() - autoDismissWaitStartAt < AUTO_DISMISS_SCREEN_WAIT_MS
            ) {
                // 화면이 아직 안 켜졌으면 플래그·웨이크록을 다시 적용하고 조금 뒤 다시 시도한다.
                showOverLockScreen()
                acquireWakeLock()
                handler.postDelayed(this, AUTO_DISMISS_SCREEN_POLL_MS)
                return
            }
            handler.postDelayed(autoDismissTimeout, AUTO_DISMISS_TIMEOUT_MS)
            try {
                km.requestDismissKeyguard(this@PikraWakeActivity, object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        pendingAutoDismiss?.let { handler.removeCallbacks(it) }
                        handler.removeCallbacks(autoDismissTimeout)
                        if (isFinishing) return
                        setKeyguardDiag("성공")
                        if (uiBuilt) statusView.text = "잠금 화면을 넘겼어요 — 피클 여는 중…"
                        launchPickleCall(targetPackage)
                    }

                    override fun onDismissError() = onAutoDismissFailed("오류")

                    override fun onDismissCancelled() = onAutoDismissFailed("취소")
                })
            } catch (_: Exception) {
                onAutoDismissFailed("오류")
            }
        }
    }

    private fun onAutoDismissFailed(result: String) {
        pendingAutoDismiss?.let { handler.removeCallbacks(it) }
        handler.removeCallbacks(autoDismissTimeout)
        if (isFinishing) return
        setKeyguardDiag(result)
        if (uiBuilt) statusView.text = "자동으로 넘기지 못했어요 — 아래 버튼으로 잠금을 풀어 주세요"
        launchPickleCall(autoDismissTarget)
    }

    private fun setKeyguardDiag(autoDismiss: String) {
        PikraState.lastKeyguardStatus = "$keyguardDiagPrefix autoDismiss=$autoDismiss"
    }

    private fun formatTime(epochMs: Long): String =
        SimpleDateFormat("M월 d일 HH:mm:ss", Locale.KOREA).format(Date(epochMs))

    /** 투명 오버레이도 Android 15+ edge-to-edge에 맞춰 바 뒤까지 그리고, 카드가 시스템 바에 가리지 않게 한다. */
    private fun applyEdgeToEdge() {
        try {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isNavigationBarContrastEnforced = false
                @Suppress("DEPRECATION") window.isStatusBarContrastEnforced = false
            }
            WindowInsetsControllerCompat(window, window.decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        } catch (_: Exception) {
        }
    }

    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        // Android 8.0(API 26) 보완 + 일부 제조사에서 turnScreenOn을 확실히 하기 위한 창 플래그.
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun buildOverlayUi(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        // 카드가 상태바·컷아웃·내비게이션 바 뒤로 파고들지 않도록 루트에 인셋 패딩을 준다.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 22f * resources.displayMetrics.density
                setColor(Color.parseColor("#E61B2330"))
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        card.addView(TextView(this).apply {
            text = "피크라"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFD79A"))
        })
        card.addView(TextView(this).apply {
            text = "피클 통화 여는 중…"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(6), 0, dp(4))
        })
        statusView = TextView(this).apply {
            text = "잠금 화면에서 자동으로 '통화 시작'을 눌러요\n잠금이 걸려 피클 화면이 안 보이면 아래 버튼으로 잠금을 풀어 주세요"
            textSize = 13f
            setTextColor(Color.parseColor("#C9D2E0"))
            gravity = Gravity.CENTER
        }
        card.addView(statusView)
        // 보안 잠금(PIN/지문)이면 피클 앱 화면이 잠금 화면 위로 뜨지 않을 수 있다.
        // 접근성으로 '통화 시작'을 못 누른 경우를 위해, 한 번 눌러 잠금을 풀고 피클 화면으로 갈 수 있는 버튼.
        card.addView(Button(this).apply {
            text = "잠금 풀고 피클 열기"
            textSize = 14f
            setOnClickListener { unlockAndShowPickle() }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(10)
            layoutParams = lp
        })
        root.addView(card)
        return root
    }

    /** 잠금을 풀면(지문/PIN 확인) 잠금 화면 뒤에 열려 있는 피클 화면이 보이도록 이 창을 닫는다. */
    private fun unlockAndShowPickle() {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km != null && km.isKeyguardLocked) {
            try {
                km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        handler.post { finish() }
                    }
                })
            } catch (_: Exception) {
                finish()
            }
        } else {
            finish()
        }
    }

    private fun launchPickleCall(targetPackage: String) {
        if (launchedPickle) return
        launchedPickle = true
        val pickleIntent = Intent(Intent.ACTION_VIEW, Uri.parse(PikraService.PICKLE_CALL_URI)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage(targetPackage)
        }
        try {
            startActivity(pickleIntent)
            // 화면이 잠겨 있어도 접근성 서비스가 모든 창(피클 창 포함)을 훑어 버튼을 누르도록 폴링을 깨운다.
            PikraAccessibilityService.kickPolling()
        } catch (e: Exception) {
            PikraState.recordUnavailable(this, "피클 통화 화면을 열지 못했어요 (${e.javaClass.simpleName})")
            PikraNotify.postAlert(
                this,
                "피클 통화 화면을 열지 못했어요. 피클 앱에서 pickle://call 링크를 열 수 있는지 확인해 주세요."
            )
            if (lockedDevice && uiBuilt) {
                statusView.text = "피클 통화 화면을 열지 못했어요"
                scheduleFinish(2_500L)
            } else if (!lockedDevice) {
                finish()
            }
        }
    }

    private fun scheduleFinish(delayMs: Long) {
        if (finishScheduled) return
        finishScheduled = true
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed({ finish() }, delayMs)
    }

    companion object {
        const val EXTRA_TARGET_PACKAGE = "target_package"
        const val EXTRA_WAKE_INFO = "wake_info"
        private const val POLL_INTERVAL_MS = 300L
        private const val WAKE_ACTIVITY_MAX_MS = 15_000L
        private const val AUTO_DISMISS_TIMEOUT_MS = 1_800L

        /** 화면 켜짐 확인·재시도 수치. */
        private const val SCREEN_CHECK_FIRST_MS = 120L
        private const val SCREEN_RETRY_INTERVAL_MS = 350L
        private const val SCREEN_RETRY_MAX = 4
        private const val WAKE_LOCK_TIMEOUT_MS = 12_000L
        private const val AUTO_DISMISS_SCREEN_WAIT_MS = 1_200L
        private const val AUTO_DISMISS_SCREEN_POLL_MS = 120L

        /**
         * 호출어를 들었을 때 잠금 화면·화면 꺼짐 여부에 따라 화면을 켜고 통화를 여는 진입점.
         * - 잠금/화면 꺼짐: 풀스크린 인텐트 알림(+ '다른 앱 위에 표시'가 있으면 직접 시작)으로 PikraWakeActivity를 띄운다.
         * - 화면 켜짐·잠금 해제: 바로 PikraWakeActivity를 띄운다(앱이 투명이라 화면 깜빡임 없음).
         */
        fun launch(context: Context, targetPackage: String) {
            val wakeIntent = Intent(context, PikraWakeActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
                putExtra(EXTRA_TARGET_PACKAGE, targetPackage)
            }
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val screenOff = pm?.isInteractive == false
            val keyguardLocked = km?.isKeyguardLocked ?: false
            val deviceLocked = km?.isDeviceLocked ?: false
            val locked = screenOff || keyguardLocked
            val overlayOk = canDrawOverlays(context)
            val fsiOk = PikraNotify.canUseFullScreenIntent(context)
            val info = "화면=${if (screenOff) "꺼짐" else "켜짐"}·" +
                (if (locked) "잠금" else "잠금 아님") +
                "(keyguardLocked=$keyguardLocked deviceLocked=$deviceLocked, 전체화면알림=${if (fsiOk) "허용" else "꺼짐"}, 다른앱위=${if (overlayOk) "허용" else "꺼짐"})"
            wakeIntent.putExtra(EXTRA_WAKE_INFO, info)
            val now = System.currentTimeMillis()
            val route = buildList {
                if (locked || !overlayOk) add("전체화면인텐트")
                if (!locked || overlayOk) add("직접시작")
            }.joinToString("+")
            PikraState.lastWakeStatus =
                "${PikraDiag.formatTime(now)} · 화면 켜짐 호출: $info → 경로=$route 시작"
            if (locked || !overlayOk) {
                PikraNotify.postWakeFullScreenIntent(context, wakeIntent)
            }
            if (!locked || overlayOk) {
                try {
                    context.startActivity(wakeIntent)
                } catch (_: Exception) {
                }
            }
            if (locked && !overlayOk && !PikraNotify.canUseFullScreenIntent(context)) {
                PikraState.recordUnavailable(
                    context,
                    "잠금 화면에서는 '다른 앱 위에 표시' 또는 '전체 화면 알림' 허용이 필요해요"
                )
                PikraNotify.postAlert(
                    context,
                    "잠금 화면에서 피클 통화를 열려면 '다른 앱 위에 표시'(또는 '전체 화면 알림')를 허용해 주세요"
                )
            }
        }

        private fun isScreenOffOrLocked(context: Context): Boolean {
            return try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                val screenOff = !pm.isInteractive
                val locked = km.isKeyguardLocked
                screenOff || locked
            } catch (_: Exception) {
                false
            }
        }

        private fun canDrawOverlays(context: Context): Boolean = try {
            Settings.canDrawOverlays(context)
        } catch (_: Exception) {
            false
        }
    }
}
