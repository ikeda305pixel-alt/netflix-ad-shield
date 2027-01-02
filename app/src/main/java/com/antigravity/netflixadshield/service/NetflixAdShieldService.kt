package com.antigravity.netflixadshield.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.antigravity.netflixadshield.core.AccessibilityWindowCandidate
import com.antigravity.netflixadshield.core.AdDetectionEngine
import com.antigravity.netflixadshield.core.AdDetectionResult
import com.antigravity.netflixadshield.core.AdEndTransitionRunner
import com.antigravity.netflixadshield.core.AdShieldStateMachine
import com.antigravity.netflixadshield.core.MediaSessionAdSignalEvaluator
import com.antigravity.netflixadshield.core.NetflixWindowMode
import com.antigravity.netflixadshield.core.NetflixWindowState
import com.antigravity.netflixadshield.core.PipWindowClassifier
import com.antigravity.netflixadshield.core.ShieldAction
import com.antigravity.netflixadshield.core.ShieldEventLog
import com.antigravity.netflixadshield.core.UiNodeSnapshot
import com.antigravity.netflixadshield.core.WindowRect
import com.antigravity.netflixadshield.data.DiagnosticLogStore
import com.antigravity.netflixadshield.data.ShieldPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * AccessibilityService that observes ONLY Netflix (com.netflix.mediaclient) UI nodes
 * (both fullscreen and PiP windows) to detect ad playback, mute media volume, display
 * either a fullscreen black cover or pinpoint PiP black mask, and auto-pause on ad end.
 */
class NetflixAdShieldService : AccessibilityService() {

    private lateinit var prefs: ShieldPreferences
    private lateinit var logStore: DiagnosticLogStore
    private lateinit var volumeController: VolumeController
    private lateinit var overlayManager: OverlayCoverManager

    private val detectionEngine = AdDetectionEngine()
    private val mediaSignalEvaluator = MediaSessionAdSignalEvaluator()
    private val stateMachine = AdShieldStateMachine()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val endTransitionRunner = AdEndTransitionRunner(
        scope = serviceScope,
        unmuteDelayMs = AUTO_PAUSE_UNMUTE_DELAY_MS
    )

    private var pollJob: Job? = null
    private var isNetflixForeground: Boolean = false
    private var currentWindowState: NetflixWindowState = NetflixWindowState(NetflixWindowMode.NONE, null)
    private var lastValidPipBounds: WindowRect? = null
    private var missingWindowSinceMs: Long = 0L
    private var pipBoundsNullSinceMs: Long = 0L
    private var previousWindowMode: NetflixWindowMode = NetflixWindowMode.NONE
    private var hasLoggedWindowDumpForCurrentTransition: Boolean = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                isNetflixForeground = false
                resetWindowFlags()
                stopPolling()
                overlayManager.hideDiagnosticPill()
                applyAction(stateMachine.onScreenOff(), currentWindowState)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = ShieldPreferences(this)
        logStore = DiagnosticLogStore(this)
        volumeController = VolumeController(this)
        overlayManager = OverlayCoverManager(this, useAccessibilityOverlay = true)
        ContextCompat.registerReceiver(
            this,
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isServiceRunning = true
        activeInstance = this

        // When enabled dynamically by NetflixWatchdogService while Netflix is already visible
        // (fullscreen or PiP), begin scanning immediately without waiting for the next event.
        val (state, root) = inspectNetflixWindow()
        if (state.mode != NetflixWindowMode.NONE && (root != null || state.mode == NetflixWindowMode.PIP)) {
            isNetflixForeground = true
            onNetflixEntered()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // Track PiP drag/resize/dismiss transitions immediately via TYPE_WINDOWS_CHANGED
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            val (state, _) = inspectNetflixWindow()
            if (state.mode == NetflixWindowMode.NONE) {
                if (isNetflixForeground && !handleMissingWindowDuringActiveAd(SystemClock.elapsedRealtime())) {
                    onNetflixLeft()
                }
            } else {
                if (!isNetflixForeground) {
                    isNetflixForeground = true
                    onNetflixEntered()
                } else {
                    updateDiagnosticPillVisibility()
                    if (state.mode == NetflixWindowMode.PIP && stateMachine.isActive() && prefs.screenCoverEnabled) {
                        val effectiveBounds = resolveEffectivePipBounds(state.bounds, SystemClock.elapsedRealtime())
                        overlayManager.showOrUpdateCover(
                            mode = NetflixWindowMode.PIP,
                            pipBounds = effectiveBounds,
                            elapsedMs = 0L,
                            signal = null,
                            onForceDismiss = {
                                val dismissAction = stateMachine.onManualDismiss(SystemClock.elapsedRealtime())
                                applyAction(dismissAction, state)
                            }
                        )
                    }
                }
            }
            return
        }

        val pkg = event.packageName?.toString() ?: return

        // Ignore our own overlay windows so showing the cover never triggers "APP_LEFT"
        if (pkg == applicationContext.packageName || pkg == SYSTEM_UI_PACKAGE) {
            return
        }

        if (pkg != NETFLIX_PACKAGE) {
            val (state, _) = inspectNetflixWindow()
            if (state.mode == NetflixWindowMode.NONE) {
                if (isNetflixForeground && !handleMissingWindowDuringActiveAd(SystemClock.elapsedRealtime())) {
                    onNetflixLeft()
                }
            } else {
                // Netflix PiP window is still visible on top of Home or a non-blocked app.
                // Keep monitoring and tracking its bounds instead of tearing down.
                if (!isNetflixForeground) {
                    isNetflixForeground = true
                    onNetflixEntered()
                } else {
                    updateDiagnosticPillVisibility()
                    if (state.mode == NetflixWindowMode.PIP && stateMachine.isActive() && prefs.screenCoverEnabled) {
                        val effectiveBounds = resolveEffectivePipBounds(state.bounds, SystemClock.elapsedRealtime())
                        overlayManager.showOrUpdateCover(
                            mode = NetflixWindowMode.PIP,
                            pipBounds = effectiveBounds,
                            elapsedMs = 0L,
                            signal = null,
                            onForceDismiss = {
                                val dismissAction = stateMachine.onManualDismiss(SystemClock.elapsedRealtime())
                                applyAction(dismissAction, state)
                            }
                        )
                    }
                }
            }
            return
        }

        if (!isNetflixForeground) {
            isNetflixForeground = true
            onNetflixEntered()
        }
        if (prefs.isMasterEnabled) {
            scanNetflixWindow(trigger = "event")
        }
    }

    override fun onInterrupt() {
        cleanupEverything()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isServiceRunning = false
        if (activeInstance === this) {
            activeInstance = null
        }
        cleanupEverything()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isServiceRunning = false
        if (activeInstance === this) {
            activeInstance = null
        }
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (_: Exception) {
            // Not registered
        }
        cleanupEverything()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun onNetflixEntered() {
        updateDiagnosticPillVisibility()
        if (prefs.isMasterEnabled || prefs.diagnosticModeEnabled) {
            startPolling()
        }
        if (prefs.isMasterEnabled) {
            scanNetflixWindow(trigger = "enter")
        }
    }

    private fun onNetflixLeft() {
        isNetflixForeground = false
        resetWindowFlags()
        stopPolling()
        if (::overlayManager.isInitialized) {
            overlayManager.hideAll()
        }
        applyAction(
            stateMachine.onScan(
                nowMs = SystemClock.elapsedRealtime(),
                isNetflixForeground = false,
                detection = detectionEngine.evaluate(emptyList())
            ),
            currentWindowState
        )
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = serviceScope.launch {
            while (isActive && isNetflixForeground) {
                val intervalMs = if (stateMachine.isActive()) {
                    ACTIVE_AD_POLL_INTERVAL_MS
                } else {
                    POLL_INTERVAL_MS
                }
                delay(intervalMs)

                val (state, _) = inspectNetflixWindow()
                if (state.mode == NetflixWindowMode.NONE) {
                    if (!handleMissingWindowDuringActiveAd(SystemClock.elapsedRealtime())) {
                        onNetflixLeft()
                        break
                    }
                    continue
                }
                updateDiagnosticPillVisibility()
                if (prefs.isMasterEnabled) {
                    scanNetflixWindow(trigger = "poll")
                } else if (stateMachine.isActive()) {
                    applyAction(stateMachine.onServiceDisabled(), state)
                }
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun handleMissingWindowDuringActiveAd(nowMs: Long): Boolean {
        if (!stateMachine.isActive()) {
            missingWindowSinceMs = 0L
            return false
        }
        if (missingWindowSinceMs == 0L) {
            missingWindowSinceMs = nowMs
            hasActiveNetflixWindow = true
            ShieldEventLog.record("PIP_WINDOW_GRACE", "hold_1500ms")
            return true
        }
        val elapsedMissing = (nowMs - missingWindowSinceMs).coerceAtLeast(0L)
        return if (elapsedMissing < PIP_MISSING_WINDOW_GRACE_MS) {
            hasActiveNetflixWindow = true
            true
        } else {
            missingWindowSinceMs = 0L
            false
        }
    }

    private fun resolveEffectivePipBounds(currentBounds: WindowRect?, nowMs: Long): WindowRect? {
        if (currentBounds != null && currentBounds.isValid()) {
            lastValidPipBounds = currentBounds
            pipBoundsNullSinceMs = 0L
            return currentBounds
        }
        if (pipBoundsNullSinceMs == 0L) {
            pipBoundsNullSinceMs = nowMs
            ShieldEventLog.record("PIP_BOUNDS_NULL", "grace_500ms")
        }
        val elapsedNull = (nowMs - pipBoundsNullSinceMs).coerceAtLeast(0L)
        return if (elapsedNull <= PIP_BOUNDS_NULL_GRACE_MS) {
            lastValidPipBounds
        } else {
            lastValidPipBounds
        }
    }

    private fun updateDiagnosticPillVisibility() {
        if (currentWindowState.mode == NetflixWindowMode.FULLSCREEN && prefs.diagnosticModeEnabled) {
            overlayManager.showDiagnosticPill {
                captureDiagnosticSnapshotManually()
            }
        } else {
            overlayManager.hideDiagnosticPill()
        }
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val current = wm.currentWindowMetrics.bounds
                if (current.width() > 0 && current.height() > 0) {
                    current.width() to current.height()
                } else {
                    val maxBounds = wm.maximumWindowMetrics.bounds
                    maxBounds.width() to maxBounds.height()
                }
            } else {
                val dm = resources.displayMetrics
                dm.widthPixels to dm.heightPixels
            }
        } catch (_: Exception) {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun inspectNetflixWindow(): Pair<NetflixWindowState, AccessibilityNodeInfo?> {
        val (screenW, screenH) = getScreenDimensions()
        val rect = Rect()
        val allCandidates = mutableListOf<AccessibilityWindowCandidate>()
        val rootsByCandidate = mutableListOf<AccessibilityNodeInfo?>()

        val windowList = try {
            windows
        } catch (_: Exception) {
            null
        }

        if (windowList != null) {
            for (win in windowList) {
                val root = win.root
                val isPip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    win.isInPictureInPictureMode
                } else {
                    false
                }
                val pkg = root?.packageName?.toString()
                val title = win.title?.toString()
                val compatType = when (win.type) {
                    android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION ->
                        PipWindowClassifier.TYPE_APPLICATION_COMPAT
                    android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD ->
                        PipWindowClassifier.TYPE_INPUT_METHOD_COMPAT
                    android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM ->
                        PipWindowClassifier.TYPE_SYSTEM_COMPAT
                    android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ->
                        PipWindowClassifier.TYPE_ACCESSIBILITY_OVERLAY_COMPAT
                    else -> win.type
                }
                win.getBoundsInScreen(rect)
                val wr = WindowRect(rect.left, rect.top, rect.right, rect.bottom)
                allCandidates.add(
                    AccessibilityWindowCandidate(
                        packageName = pkg,
                        isInPipMode = isPip,
                        bounds = wr,
                        title = title,
                        windowType = compatType
                    )
                )
                rootsByCandidate.add(root)
            }
        }

        if (allCandidates.isEmpty()) {
            val active = rootInActiveWindow
            if (active?.packageName?.toString() == NETFLIX_PACKAGE) {
                active.getBoundsInScreen(rect)
                val wr = WindowRect(rect.left, rect.top, rect.right, rect.bottom)
                allCandidates.add(
                    AccessibilityWindowCandidate(
                        packageName = NETFLIX_PACKAGE,
                        isInPipMode = false,
                        bounds = wr,
                        title = null,
                        windowType = PipWindowClassifier.TYPE_APPLICATION_COMPAT
                    )
                )
                rootsByCandidate.add(active)
            }
        }

        val (effW, effH) = PipWindowClassifier.resolveEffectiveScreenDimensions(
            candidates = allCandidates,
            screenWidth = screenW,
            screenHeight = screenH,
            selfPackage = applicationContext.packageName
        )

        val state = PipWindowClassifier.classify(
            candidates = allCandidates,
            screenWidth = screenW,
            screenHeight = screenH,
            netflixPackage = NETFLIX_PACKAGE,
            allowFloatingFallback = stateMachine.isActive(),
            selfPackage = applicationContext.packageName
        )

        var matchedRoot: AccessibilityNodeInfo? = null
        if (state.mode != NetflixWindowMode.NONE && state.bounds != null) {
            val targetBounds = state.bounds
            // Prefer a root whose clamped bounds match the selected window (Netflix package first)
            for (i in allCandidates.indices) {
                val c = allCandidates[i]
                if (c.packageName == NETFLIX_PACKAGE && c.bounds.clampTo(effW, effH) == targetBounds) {
                    matchedRoot = rootsByCandidate[i]
                    if (matchedRoot != null) break
                }
            }
            if (matchedRoot == null) {
                for (i in allCandidates.indices) {
                    val c = allCandidates[i]
                    if (c.packageName != applicationContext.packageName &&
                        c.windowType != PipWindowClassifier.TYPE_ACCESSIBILITY_OVERLAY_COMPAT &&
                        c.bounds.clampTo(effW, effH) == targetBounds
                    ) {
                        matchedRoot = rootsByCandidate[i]
                        if (matchedRoot != null) break
                    }
                }
            }
        }

        // Record single-line debug window dump on FULLSCREEN -> PIP (or NONE while ad active) transition
        val isLeavingFullscreen = previousWindowMode == NetflixWindowMode.FULLSCREEN &&
            (state.mode == NetflixWindowMode.PIP || (state.mode == NetflixWindowMode.NONE && stateMachine.isActive()))
        if (isLeavingFullscreen && !hasLoggedWindowDumpForCurrentTransition) {
            hasLoggedWindowDumpForCurrentTransition = true
            ShieldEventLog.record("WIN_DUMP", PipWindowClassifier.summarizeWindows(allCandidates))
        } else if (state.mode == NetflixWindowMode.FULLSCREEN) {
            hasLoggedWindowDumpForCurrentTransition = false
        }
        previousWindowMode = state.mode

        currentWindowState = state
        hasActiveNetflixWindow = (state.mode != NetflixWindowMode.NONE)
        isInPipMode = (state.mode == NetflixWindowMode.PIP)
        if (state.mode != NetflixWindowMode.NONE) {
            missingWindowSinceMs = 0L
        }
        if (state.mode == NetflixWindowMode.PIP && state.bounds != null && state.bounds.isValid()) {
            lastValidPipBounds = state.bounds
            pipBoundsNullSinceMs = 0L
        } else if (state.mode == NetflixWindowMode.FULLSCREEN) {
            pipBoundsNullSinceMs = 0L
        }
        return state to matchedRoot
    }

    private fun scanNetflixWindow(trigger: String) {
        val nowMs = SystemClock.elapsedRealtime()
        val (windowState, root) = inspectNetflixWindow()
        if (windowState.mode == NetflixWindowMode.NONE) {
            if (isNetflixForeground && !handleMissingWindowDuringActiveAd(nowMs)) {
                onNetflixLeft()
            }
            return
        }
        if (windowState.mode == NetflixWindowMode.FULLSCREEN && root == null) {
            // During landscape->portrait rotation or fullscreen->PiP shrink, the player window
            // may momentarily appear as null/ビデオプレーヤー with root==null. Hold fullscreen cover
            // and wait for the next 200ms tick instead of prematurely running the 1800ms debounce.
            if (stateMachine.isActive()) {
                return
            }
            if (isNetflixForeground && !handleMissingWindowDuringActiveAd(nowMs)) {
                onNetflixLeft()
            }
            return
        }

        stateMachine.updateThresholds(
            endDebounceMs = DEFAULT_END_DEBOUNCE_MS,
            maxShieldMs = prefs.maxShieldSeconds * 1000L,
            autoPauseOnAdEnd = prefs.autoPauseOnAdEndEnabled
        )

        val nodes = if (root != null) collectUiNodes(root) else emptyList()
        val uiDetection = detectionEngine.evaluate(nodes, prefs.toRuleConfig())

        val mediaSnapshot = NetflixMediaSessionMonitor.queryNetflixMediaSnapshot(this)
        val mediaAssessment = mediaSignalEvaluator.evaluate(mediaSnapshot)

        val combinedDetection = if (uiDetection.isAdDetected) {
            uiDetection
        } else if (mediaAssessment.isAdDetected) {
            AdDetectionResult(true, mediaAssessment.reason, mediaAssessment.matchedSignal)
        } else {
            uiDetection
        }

        val action = stateMachine.onScan(
            nowMs = nowMs,
            isNetflixForeground = true,
            detection = combinedDetection,
            isPipMode = (windowState.mode == NetflixWindowMode.PIP),
            mediaIndicatesContentResumed = mediaAssessment.indicatesContentResumed
        )
        isAdActive = stateMachine.isActive()
        stateMachine.lastEventNote?.let { note ->
            ShieldEventLog.record(note)
        }

        if (action is ShieldAction.Activate && prefs.diagnosticModeEnabled) {
            serviceScope.launch(Dispatchers.IO) {
                logStore.appendSnapshot("auto_activate_${trigger}_${windowState.mode}", NETFLIX_PACKAGE, nodes, combinedDetection)
            }
        }

        val effectiveState = if (windowState.mode == NetflixWindowMode.PIP) {
            NetflixWindowState(NetflixWindowMode.PIP, resolveEffectivePipBounds(windowState.bounds, nowMs))
        } else {
            windowState
        }
        applyAction(action, effectiveState)
    }

    private fun captureDiagnosticSnapshotManually() {
        val (_, matchedRoot) = inspectNetflixWindow()
        val root = matchedRoot ?: rootInActiveWindow
        val pkg = root?.packageName?.toString() ?: "null"
        val nodes = if (root != null) collectUiNodes(root) else emptyList()
        val detection = detectionEngine.evaluate(nodes, prefs.toRuleConfig())
        serviceScope.launch(Dispatchers.IO) {
            logStore.appendSnapshot("manual_tap_${currentWindowState.mode}", pkg, nodes, detection)
        }
        Toast.makeText(
            this,
            "ログ保存完了 (${nodes.size}ノード / 広告判定=${detection.isAdDetected})",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun applyAction(action: ShieldAction, windowState: NetflixWindowState) {
        when (action) {
            is ShieldAction.Activate -> {
                isAdActive = true
                ShieldEventLog.record("AD_ACTIVATE", windowState.mode.name)
                endTransitionRunner.cancelPending()
                if (prefs.autoMuteEnabled) {
                    volumeController.mute()
                }
                if (prefs.screenCoverEnabled) {
                    overlayManager.showOrUpdateCover(
                        mode = windowState.mode,
                        pipBounds = windowState.bounds,
                        elapsedMs = 0L,
                        signal = action.signal,
                        onForceDismiss = {
                            val dismissAction = stateMachine.onManualDismiss(SystemClock.elapsedRealtime())
                            applyAction(dismissAction, currentWindowState)
                        }
                    )
                }
            }
            is ShieldAction.Keep -> {
                isAdActive = true
                if (prefs.screenCoverEnabled) {
                    overlayManager.showOrUpdateCover(
                        mode = windowState.mode,
                        pipBounds = windowState.bounds,
                        elapsedMs = action.elapsedMs,
                        signal = action.signal,
                        onForceDismiss = {
                            val dismissAction = stateMachine.onManualDismiss(SystemClock.elapsedRealtime())
                            applyAction(dismissAction, currentWindowState)
                        }
                    )
                }
            }
            is ShieldAction.Deactivate -> {
                isAdActive = false
                ShieldEventLog.record("SHIELD_DEACTIVATE", action.reason.name)
                endTransitionRunner.runDeactivate(
                    action = action,
                    vibrateOnAdEnd = prefs.vibrateOnEndEnabled,
                    onHideCover = { overlayManager.hideCover() },
                    onDispatchMediaPause = { volumeController.dispatchMediaPause() },
                    onRestoreVolume = { volumeController.restore() },
                    onVibrate = { volumeController.vibrateGentle() }
                )
            }
            ShieldAction.NoOp -> {
                isAdActive = stateMachine.isActive()
            }
        }
    }

    private fun collectUiNodes(root: AccessibilityNodeInfo): List<UiNodeSnapshot> {
        val result = ArrayList<UiNodeSnapshot>(64)
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        val rect = Rect()

        while (stack.isNotEmpty() && result.size < MAX_NODES_PER_SCAN) {
            val node = stack.removeLast()
            node.getBoundsInScreen(rect)
            val id = node.viewIdResourceName
            val cls = node.className?.toString()
            val text = node.text?.toString()
            val desc = node.contentDescription?.toString()

            if (!id.isNullOrBlank() || !text.isNullOrBlank() || !desc.isNullOrBlank()) {
                result.add(
                    UiNodeSnapshot(
                        viewId = id,
                        className = cls,
                        text = text,
                        contentDesc = desc,
                        boundsSummary = "[${rect.left},${rect.top}-${rect.right},${rect.bottom}]"
                    )
                )
            }

            val childCount = node.childCount
            for (i in childCount - 1 downTo 0) {
                val child = node.getChild(i)
                if (child != null) {
                    stack.add(child)
                }
            }
        }
        return result
    }

    private fun resetWindowFlags() {
        currentWindowState = NetflixWindowState(NetflixWindowMode.NONE, null)
        hasActiveNetflixWindow = false
        isInPipMode = false
        lastValidPipBounds = null
        missingWindowSinceMs = 0L
        pipBoundsNullSinceMs = 0L
        previousWindowMode = NetflixWindowMode.NONE
        hasLoggedWindowDumpForCurrentTransition = false
    }

    private fun cleanupEverything() {
        isNetflixForeground = false
        resetWindowFlags()
        stopPolling()
        applyAction(stateMachine.onServiceDisabled(), currentWindowState)
        isAdActive = stateMachine.isActive()
        if (::overlayManager.isInitialized) {
            overlayManager.hideAll()
        }
        if (::volumeController.isInitialized) {
            endTransitionRunner.cancelAndRestoreImmediately {
                volumeController.restore()
            }
        } else {
            endTransitionRunner.cancelPending()
        }
    }

    companion object {
        const val NETFLIX_PACKAGE = "com.netflix.mediaclient"
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val POLL_INTERVAL_MS = 600L
        private const val ACTIVE_AD_POLL_INTERVAL_MS = 200L
        private const val PIP_MISSING_WINDOW_GRACE_MS = 1_500L
        private const val PIP_BOUNDS_NULL_GRACE_MS = 500L
        private const val DEFAULT_END_DEBOUNCE_MS = 1800L
        private const val AUTO_PAUSE_UNMUTE_DELAY_MS = 200L
        private const val MAX_NODES_PER_SCAN = 250

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        @Volatile
        var hasActiveNetflixWindow: Boolean = false
            private set

        @Volatile
        var isInPipMode: Boolean = false
            private set

        @Volatile
        var isAdActive: Boolean = false
            private set

        @Volatile
        private var activeInstance: NetflixAdShieldService? = null

        fun dismissAllOverlaysImmediately() {
            val instance = activeInstance ?: return
            instance.serviceScope.launch(Dispatchers.Main.immediate) {
                instance.cleanupEverything()
            }
        }
    }
}
