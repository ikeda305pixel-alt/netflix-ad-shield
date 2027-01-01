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
        overlayManager = OverlayCoverManager(this)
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
        if (state.mode != NetflixWindowMode.NONE && root != null) {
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
                if (isNetflixForeground) {
                    onNetflixLeft()
                }
            } else {
                if (!isNetflixForeground) {
                    isNetflixForeground = true
                    onNetflixEntered()
                } else {
                    updateDiagnosticPillVisibility()
                    if (state.mode == NetflixWindowMode.PIP && stateMachine.isActive() && prefs.screenCoverEnabled) {
                        overlayManager.showOrUpdateCover(
                            mode = NetflixWindowMode.PIP,
                            pipBounds = state.bounds,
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
                if (isNetflixForeground) {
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
                        overlayManager.showOrUpdateCover(
                            mode = NetflixWindowMode.PIP,
                            pipBounds = state.bounds,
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
                val intervalMs = if (
                    stateMachine.isActive() && currentWindowState.mode == NetflixWindowMode.PIP
                ) {
                    PIP_ACTIVE_POLL_INTERVAL_MS
                } else {
                    POLL_INTERVAL_MS
                }
                delay(intervalMs)

                val (state, _) = inspectNetflixWindow()
                if (state.mode == NetflixWindowMode.NONE) {
                    onNetflixLeft()
                    break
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
                val bounds = wm.maximumWindowMetrics.bounds
                bounds.width() to bounds.height()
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
        val candidates = mutableListOf<AccessibilityWindowCandidate>()
        var matchedRoot: AccessibilityNodeInfo? = null
        var matchedIsPip = false
        var matchedArea = -1L

        val windowList = try {
            windows
        } catch (_: Exception) {
            null
        }

        if (windowList != null) {
            for (win in windowList) {
                val root = win.root ?: continue
                val pkg = root.packageName?.toString()
                if (pkg != NETFLIX_PACKAGE) continue

                win.getBoundsInScreen(rect)
                val isPip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    win.isInPictureInPictureMode
                } else {
                    false
                }
                val wr = WindowRect(rect.left, rect.top, rect.right, rect.bottom)
                candidates.add(AccessibilityWindowCandidate(pkg, isPip, wr))

                val clamped = wr.clampTo(screenW, screenH)
                if (clamped.isValid()) {
                    if (isPip && !matchedIsPip) {
                        matchedRoot = root
                        matchedIsPip = true
                        matchedArea = clamped.area
                    } else if (!matchedIsPip && clamped.area > matchedArea) {
                        matchedRoot = root
                        matchedArea = clamped.area
                    }
                }
            }
        }

        if (candidates.isEmpty()) {
            val active = rootInActiveWindow
            if (active?.packageName?.toString() == NETFLIX_PACKAGE) {
                active.getBoundsInScreen(rect)
                val wr = WindowRect(rect.left, rect.top, rect.right, rect.bottom)
                candidates.add(AccessibilityWindowCandidate(NETFLIX_PACKAGE, false, wr))
                matchedRoot = active
            }
        }

        val state = PipWindowClassifier.classify(candidates, screenW, screenH, NETFLIX_PACKAGE)
        currentWindowState = state
        hasActiveNetflixWindow = (state.mode != NetflixWindowMode.NONE)
        isInPipMode = (state.mode == NetflixWindowMode.PIP)
        return state to matchedRoot
    }

    private fun scanNetflixWindow(trigger: String) {
        val (windowState, root) = inspectNetflixWindow()
        if (windowState.mode == NetflixWindowMode.NONE || root == null) {
            if (isNetflixForeground) {
                onNetflixLeft()
            }
            return
        }

        stateMachine.updateThresholds(
            endDebounceMs = DEFAULT_END_DEBOUNCE_MS,
            maxShieldMs = prefs.maxShieldSeconds * 1000L,
            autoPauseOnAdEnd = prefs.autoPauseOnAdEndEnabled
        )

        val nodes = collectUiNodes(root)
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
            nowMs = SystemClock.elapsedRealtime(),
            isNetflixForeground = true,
            detection = combinedDetection,
            isPipMode = (windowState.mode == NetflixWindowMode.PIP),
            mediaIndicatesContentResumed = mediaAssessment.indicatesContentResumed
        )

        if (action is ShieldAction.Activate && prefs.diagnosticModeEnabled) {
            serviceScope.launch(Dispatchers.IO) {
                logStore.appendSnapshot("auto_activate_${trigger}_${windowState.mode}", NETFLIX_PACKAGE, nodes, combinedDetection)
            }
        }

        applyAction(action, windowState)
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
                endTransitionRunner.runDeactivate(
                    action = action,
                    vibrateOnAdEnd = prefs.vibrateOnEndEnabled,
                    onHideCover = { overlayManager.hideCover() },
                    onDispatchMediaPause = { volumeController.dispatchMediaPause() },
                    onRestoreVolume = { volumeController.restore() },
                    onVibrate = { volumeController.vibrateGentle() }
                )
            }
            ShieldAction.NoOp -> Unit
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
    }

    private fun cleanupEverything() {
        isNetflixForeground = false
        resetWindowFlags()
        stopPolling()
        applyAction(stateMachine.onServiceDisabled(), currentWindowState)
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
        private const val PIP_ACTIVE_POLL_INTERVAL_MS = 250L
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
        private var activeInstance: NetflixAdShieldService? = null

        fun dismissAllOverlaysImmediately() {
            val instance = activeInstance ?: return
            instance.serviceScope.launch(Dispatchers.Main.immediate) {
                instance.cleanupEverything()
            }
        }
    }
}
