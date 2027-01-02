package com.antigravity.netflixadshield.service

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.antigravity.netflixadshield.R
import com.antigravity.netflixadshield.core.NetflixWindowMode
import com.antigravity.netflixadshield.core.ShieldEventLog
import com.antigravity.netflixadshield.core.WindowRect

/**
 * Manages:
 * 1) Full-screen pitch-black power-saving ad cover with centered "広告ミュート中" and 1-tap force-dismiss button.
 *    Uses FLAG_NOT_FOCUSABLE so Netflix continues playing the ad underneath without pausing.
 * 2) Pinpoint PiP black-mask overlay matching Netflix PiP window bounds exactly, tracking moves/resizes
 *    with FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE so underlying apps remain fully interactive.
 *    When constructed from AccessibilityService (useAccessibilityOverlay = true), uses
 *    TYPE_ACCESSIBILITY_OVERLAY directly on the service context so it renders ABOVE system PiP windows.
 * 3) Optional compact floating "ログ採取" pill at top-right when Diagnostic Mode is enabled (fullscreen only).
 */
class OverlayCoverManager(
    context: Context,
    private val useAccessibilityOverlay: Boolean = false
) {

    // CRITICAL: TYPE_ACCESSIBILITY_OVERLAY requires the AccessibilityService's own Context/WindowManager token.
    // Using applicationContext here causes BadTokenException.
    private val hostContext: Context = if (useAccessibilityOverlay) context else context.applicationContext
    private val themedContext = ContextThemeWrapper(hostContext, R.style.Theme_NetflixAdShield)
    private val windowManager = hostContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val fallbackAppContext: Context = context.applicationContext
    private val fallbackThemedContext = ContextThemeWrapper(fallbackAppContext, R.style.Theme_NetflixAdShield)
    private val fallbackWindowManager = fallbackAppContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var activeWindowManager: WindowManager = windowManager
    private var coverView: View? = null
    private var currentCoverParams: WindowManager.LayoutParams? = null
    private var currentCoverMode: NetflixWindowMode = NetflixWindowMode.NONE
    private var lastPipBounds: WindowRect? = null
    private var timerTextView: TextView? = null
    private var signalTextView: TextView? = null

    private var diagnosticPillView: View? = null
    private var diagnosticPillWindowManager: WindowManager = windowManager

    private val overlayWindowType: Int
        get() = if (useAccessibilityOverlay) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

    fun canDrawOverlays(): Boolean = useAccessibilityOverlay || Settings.canDrawOverlays(themedContext)

    fun showCover(signal: String?, onForceDismiss: () -> Unit) {
        showOrUpdateCover(
            mode = NetflixWindowMode.FULLSCREEN,
            pipBounds = null,
            elapsedMs = 0L,
            signal = signal,
            onForceDismiss = onForceDismiss
        )
    }

    fun showOrUpdateCover(
        mode: NetflixWindowMode,
        pipBounds: WindowRect?,
        elapsedMs: Long,
        signal: String?,
        onForceDismiss: () -> Unit
    ) {
        if (!canDrawOverlays() || mode == NetflixWindowMode.NONE) return
        if (mode == NetflixWindowMode.PIP && (pipBounds == null || !pipBounds.isValid())) {
            // Never fall back to a fullscreen black mask or tear down an existing PiP mask on transient null bounds
            return
        }

        if (coverView != null && currentCoverMode != mode) {
            hideCover()
        }

        when (mode) {
            NetflixWindowMode.FULLSCREEN -> {
                if (coverView == null) {
                    addFullscreenCover(signal, onForceDismiss)
                }
                updateCoverStatus(elapsedMs, signal)
            }
            NetflixWindowMode.PIP -> {
                val bounds = pipBounds ?: return
                if (coverView == null) {
                    addPipCover(bounds, elapsedMs)
                } else {
                    updateCoverStatus(elapsedMs, signal)
                    if (bounds != lastPipBounds) {
                        val view = coverView
                        val params = currentCoverParams
                        if (view != null && params != null) {
                            params.x = bounds.left
                            params.y = bounds.top
                            params.width = bounds.width
                            params.height = bounds.height
                            try {
                                val prev = lastPipBounds
                                activeWindowManager.updateViewLayout(view, params)
                                lastPipBounds = bounds
                                if (prev != null &&
                                    (kotlin.math.abs(prev.width - bounds.width) >= 80 ||
                                        kotlin.math.abs(prev.height - bounds.height) >= 80)
                                ) {
                                    ShieldEventLog.record(
                                        "PIP_MASK_SHOWN",
                                        "${bounds.left},${bounds.top},${bounds.width},${bounds.height}"
                                    )
                                }
                            } catch (_: Exception) {
                                // Best-effort update; next tick retries cleanly
                            }
                        }
                    }
                }
            }
            NetflixWindowMode.NONE -> Unit
        }
    }

    private fun addFullscreenCover(signal: String?, onForceDismiss: () -> Unit) {
        val buildView: (Context) -> Pair<LinearLayout, Pair<TextView, TextView>> = { ctx ->
            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.BLACK)
                setPadding(dp(32), dp(32), dp(32), dp(32))
                isClickable = true
            }

            val title = TextView(ctx).apply {
                text = ctx.getString(R.string.cover_title_muted)
                setTextColor(Color.parseColor("#B0B0B0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
            }

            val timer = TextView(ctx).apply {
                text = "00:00"
                setTextColor(Color.parseColor("#6E6E6E"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, dp(4))
            }

            val signalCaption = TextView(ctx).apply {
                text = formatSignal(signal)
                setTextColor(Color.parseColor("#8A8A8A"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, dp(28))
            }

            val dismissBg = GradientDrawable().apply {
                setColor(Color.parseColor("#1A1A1A"))
                setStroke(dp(1), Color.parseColor("#4D4D4D"))
                cornerRadius = dp(28).toFloat()
            }

            val dismissButton = Button(ctx).apply {
                text = ctx.getString(R.string.cover_force_dismiss)
                setTextColor(Color.parseColor("#D8D8D8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                background = dismissBg
                minWidth = dp(196)
                minHeight = dp(56)
                setPadding(dp(24), dp(14), dp(24), dp(14))
                isAllCaps = false
                setOnClickListener {
                    onForceDismiss()
                }
            }

            root.addView(title)
            root.addView(timer)
            root.addView(signalCaption)
            root.addView(dismissButton)
            root to (timer to signalCaption)
        }

        val createParams: (Int) -> WindowManager.LayoutParams = { winType ->
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                winType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.OPAQUE
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }

        try {
            val (root, texts) = buildView(themedContext)
            val params = createParams(overlayWindowType)
            windowManager.addView(root, params)
            activeWindowManager = windowManager
            coverView = root
            currentCoverParams = params
            currentCoverMode = NetflixWindowMode.FULLSCREEN
            lastPipBounds = null
            timerTextView = texts.first
            signalTextView = texts.second
        } catch (e: Exception) {
            ShieldEventLog.record("OVERLAY_ADD_ERR", e.javaClass.simpleName)
            if (useAccessibilityOverlay && Settings.canDrawOverlays(fallbackThemedContext)) {
                try {
                    val (root, texts) = buildView(fallbackThemedContext)
                    val params = createParams(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                    fallbackWindowManager.addView(root, params)
                    activeWindowManager = fallbackWindowManager
                    coverView = root
                    currentCoverParams = params
                    currentCoverMode = NetflixWindowMode.FULLSCREEN
                    lastPipBounds = null
                    timerTextView = texts.first
                    signalTextView = texts.second
                    return
                } catch (fallbackErr: Exception) {
                    ShieldEventLog.record("OVERLAY_ADD_ERR", "fb_${fallbackErr.javaClass.simpleName}")
                }
            }
            resetCoverRefs()
        }
    }

    private fun addPipCover(bounds: WindowRect, elapsedMs: Long) {
        val buildView: (Context) -> Pair<LinearLayout, TextView> = { ctx ->
            val bg = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = dp(10).toFloat()
            }

            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = bg
                setPadding(dp(6), dp(4), dp(6), dp(4))
            }

            val title = TextView(ctx).apply {
                text = ctx.getString(R.string.cover_title_muted)
                setTextColor(Color.parseColor("#9E9E9E"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
            }

            val timer = TextView(ctx).apply {
                text = formatTimer(elapsedMs)
                setTextColor(Color.parseColor("#666666"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                gravity = Gravity.CENTER
            }

            root.addView(title)
            root.addView(timer)
            root to timer
        }

        val createParams: (Int) -> WindowManager.LayoutParams = { winType ->
            WindowManager.LayoutParams(
                bounds.width,
                bounds.height,
                winType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = bounds.left
                y = bounds.top
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }

        try {
            val (root, timer) = buildView(themedContext)
            val params = createParams(overlayWindowType)
            windowManager.addView(root, params)
            activeWindowManager = windowManager
            coverView = root
            currentCoverParams = params
            currentCoverMode = NetflixWindowMode.PIP
            lastPipBounds = bounds
            timerTextView = timer
            signalTextView = null
            ShieldEventLog.record(
                "PIP_MASK_SHOWN",
                "${bounds.left},${bounds.top},${bounds.width},${bounds.height}"
            )
        } catch (e: Exception) {
            ShieldEventLog.record("OVERLAY_ADD_ERR", e.javaClass.simpleName)
            if (useAccessibilityOverlay && Settings.canDrawOverlays(fallbackThemedContext)) {
                try {
                    val (root, timer) = buildView(fallbackThemedContext)
                    val params = createParams(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                    fallbackWindowManager.addView(root, params)
                    activeWindowManager = fallbackWindowManager
                    coverView = root
                    currentCoverParams = params
                    currentCoverMode = NetflixWindowMode.PIP
                    lastPipBounds = bounds
                    timerTextView = timer
                    signalTextView = null
                    ShieldEventLog.record(
                        "PIP_MASK_SHOWN",
                        "fb_${bounds.left},${bounds.top},${bounds.width},${bounds.height}"
                    )
                    return
                } catch (fallbackErr: Exception) {
                    ShieldEventLog.record("OVERLAY_ADD_ERR", "fb_${fallbackErr.javaClass.simpleName}")
                }
            }
            resetCoverRefs()
        }
    }

    fun updateCoverStatus(elapsedMs: Long, signal: String?) {
        timerTextView?.text = formatTimer(elapsedMs)
        if (!signal.isNullOrBlank()) {
            signalTextView?.text = formatSignal(signal)
        }
    }

    fun hideCover() {
        val view = coverView ?: run {
            resetCoverRefs()
            return
        }
        val wm = activeWindowManager
        resetCoverRefs()
        removeViewSafelyImmediate(wm, view)
    }

    private fun resetCoverRefs() {
        coverView = null
        currentCoverParams = null
        currentCoverMode = NetflixWindowMode.NONE
        lastPipBounds = null
        timerTextView = null
        signalTextView = null
        activeWindowManager = windowManager
    }

    fun showDiagnosticPill(onCaptureClick: () -> Unit) {
        if (!canDrawOverlays()) return
        if (diagnosticPillView != null) return

        val buildPill: (Context) -> Button = { ctx ->
            val bg = GradientDrawable().apply {
                setColor(Color.parseColor("#CC1F2937"))
                setStroke(dp(1), Color.parseColor("#60A5FA"))
                cornerRadius = dp(24).toFloat()
            }

            Button(ctx).apply {
                text = ctx.getString(R.string.diag_pill_label)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                background = bg
                minHeight = dp(48)
                minWidth = dp(96)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                isAllCaps = false
                setOnClickListener { onCaptureClick() }
            }
        }

        val createParams: (Int) -> WindowManager.LayoutParams = { winType ->
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                winType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(12)
                y = dp(44)
            }
        }

        try {
            val pill = buildPill(themedContext)
            windowManager.addView(pill, createParams(overlayWindowType))
            diagnosticPillWindowManager = windowManager
            diagnosticPillView = pill
        } catch (_: Exception) {
            if (useAccessibilityOverlay && Settings.canDrawOverlays(fallbackThemedContext)) {
                try {
                    val pill = buildPill(fallbackThemedContext)
                    fallbackWindowManager.addView(pill, createParams(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY))
                    diagnosticPillWindowManager = fallbackWindowManager
                    diagnosticPillView = pill
                    return
                } catch (_: Exception) {
                    // Best-effort fallback
                }
            }
            diagnosticPillView = null
        }
    }

    fun hideDiagnosticPill() {
        val view = diagnosticPillView ?: return
        val wm = diagnosticPillWindowManager
        diagnosticPillView = null
        diagnosticPillWindowManager = windowManager
        removeViewSafelyImmediate(wm, view)
    }

    fun hideAll() {
        hideCover()
        hideDiagnosticPill()
    }

    private fun removeViewSafelyImmediate(wm: WindowManager, view: View) {
        try {
            wm.removeViewImmediate(view)
        } catch (_: IllegalArgumentException) {
            // View was already detached from WindowManager
        } catch (_: Exception) {
            try {
                if (view.isAttachedToWindow) {
                    wm.removeView(view)
                }
            } catch (_: Exception) {
                // Best-effort cleanup
            }
        }
    }

    private fun formatTimer(elapsedMs: Long): String {
        val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
        return String.format("%02d:%02d", totalSec / 60L, totalSec % 60L)
    }

    private fun formatSignal(signal: String?): String {
        return if (signal.isNullOrBlank()) "" else signal.take(48)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            themedContext.resources.displayMetrics
        ).toInt()
}
