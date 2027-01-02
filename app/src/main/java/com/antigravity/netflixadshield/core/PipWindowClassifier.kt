package com.antigravity.netflixadshield.core

data class WindowRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()

    fun isValid(): Boolean = width > 0 && height > 0

    fun clampTo(screenWidth: Int, screenHeight: Int): WindowRect {
        if (screenWidth <= 0 || screenHeight <= 0) return this
        val clampedLeft = left.coerceIn(0, screenWidth)
        val clampedRight = right.coerceIn(0, screenWidth)
        val clampedTop = top.coerceIn(0, screenHeight)
        val clampedBottom = bottom.coerceIn(0, screenHeight)
        return WindowRect(clampedLeft, clampedTop, clampedRight, clampedBottom)
    }
}

enum class NetflixWindowMode {
    NONE,
    FULLSCREEN,
    PIP
}

data class AccessibilityWindowCandidate(
    val packageName: String?,
    val isInPipMode: Boolean,
    val bounds: WindowRect,
    val title: String? = null,
    val windowType: Int = PipWindowClassifier.TYPE_APPLICATION_COMPAT
)

data class NetflixWindowState(
    val mode: NetflixWindowMode,
    val bounds: WindowRect?
)

/**
 * Classifies visible Accessibility windows for Netflix into NONE, FULLSCREEN, or PIP,
 * returning clamped screen bounds for pinpoint PiP black-mask overlay positioning.
 *
 * Detection tiers (after excluding self overlay, IME, and invalid bounds):
 * 1) Direct package match (com.netflix.mediaclient)
 * 2) Any window with isInPictureInPictureMode == true
 * 3) Small window (< 72% screen area) whose title matches Japanese/English PiP labels or "Netflix"
 * 4) When allowFloatingFallback == true (immediately after active ad leaves fullscreen),
 *    a floating small rectangle (area 5%..55%, width & height >= 150px), preferring application type.
 */
object PipWindowClassifier {

    const val TYPE_APPLICATION_COMPAT = 1
    const val TYPE_INPUT_METHOD_COMPAT = 2
    const val TYPE_SYSTEM_COMPAT = 3
    const val TYPE_ACCESSIBILITY_OVERLAY_COMPAT = 4
    const val DEFAULT_SELF_PACKAGE = "com.antigravity.netflixadshield"

    private const val PIP_AREA_RATIO_THRESHOLD = 0.72
    private const val FLOATING_MIN_EDGE_PX = 150
    private const val FLOATING_MIN_AREA_RATIO = 0.05
    private const val FLOATING_MAX_AREA_RATIO = 0.55

    private val PIP_TITLE_REGEX = Regex(
        """(?i)(?:ピクチャー\s*イン\s*ピクチャー|picture[\s-]in[\s-]picture|\bpip\b)"""
    )

    fun classify(
        candidates: List<AccessibilityWindowCandidate>,
        screenWidth: Int,
        screenHeight: Int,
        netflixPackage: String = WatchdogDecisionEngine.DEFAULT_NETFLIX_PACKAGE,
        allowFloatingFallback: Boolean = false,
        selfPackage: String = DEFAULT_SELF_PACKAGE
    ): NetflixWindowState {
        val screenArea = if (screenWidth > 0 && screenHeight > 0) {
            screenWidth.toLong() * screenHeight.toLong()
        } else {
            0L
        }

        val filtered = candidates.mapNotNull { candidate ->
            if (candidate.packageName == selfPackage) return@mapNotNull null
            if (candidate.windowType == TYPE_ACCESSIBILITY_OVERLAY_COMPAT) return@mapNotNull null
            if (candidate.windowType == TYPE_INPUT_METHOD_COMPAT) return@mapNotNull null
            val clamped = candidate.bounds.clampTo(screenWidth, screenHeight)
            if (!clamped.isValid()) return@mapNotNull null
            candidate to clamped
        }

        if (filtered.isEmpty()) {
            return NetflixWindowState(NetflixWindowMode.NONE, null)
        }

        // Tier 1: Direct Netflix package match
        val directNetflix = filtered.filter { it.first.packageName == netflixPackage }
        if (directNetflix.isNotEmpty()) {
            val (chosen, clampedBounds) = directNetflix.firstOrNull { it.first.isInPipMode }
                ?: directNetflix.maxBy { it.second.area }
            val isSmallWindow = screenArea > 0L &&
                (clampedBounds.area.toDouble() / screenArea.toDouble()) < PIP_AREA_RATIO_THRESHOLD
            val mode = if (chosen.isInPipMode || isSmallWindow) {
                NetflixWindowMode.PIP
            } else {
                NetflixWindowMode.FULLSCREEN
            }
            return NetflixWindowState(mode, clampedBounds)
        }

        // Tier 2: Explicit isInPictureInPictureMode flag regardless of package/title
        val explicitPip = filtered.filter { it.first.isInPipMode }
        if (explicitPip.isNotEmpty()) {
            val chosen = explicitPip.firstOrNull { titleMatchesNetflixOrPip(it.first.title) }
                ?: explicitPip.maxBy { it.second.area }
            return NetflixWindowState(NetflixWindowMode.PIP, chosen.second)
        }

        // Tier 3: Title matches Japanese/English PiP label or "Netflix" (small window only)
        val titledPip = filtered.filter { (candidate, clamped) ->
            val ratio = if (screenArea > 0L) clamped.area.toDouble() / screenArea.toDouble() else 0.0
            ratio < PIP_AREA_RATIO_THRESHOLD && titleMatchesNetflixOrPip(candidate.title)
        }
        if (titledPip.isNotEmpty()) {
            val chosen = titledPip.maxBy { it.second.area }
            return NetflixWindowState(NetflixWindowMode.PIP, chosen.second)
        }

        // Tier 4: Floating small rectangle fallback immediately after active fullscreen ad
        if (allowFloatingFallback && screenArea > 0L) {
            val floating = filtered.filter { (_, clamped) ->
                val ratio = clamped.area.toDouble() / screenArea.toDouble()
                clamped.width >= FLOATING_MIN_EDGE_PX &&
                    clamped.height >= FLOATING_MIN_EDGE_PX &&
                    ratio in FLOATING_MIN_AREA_RATIO..FLOATING_MAX_AREA_RATIO
            }
            if (floating.isNotEmpty()) {
                val appTyped = floating.filter { it.first.windowType == TYPE_APPLICATION_COMPAT }
                val chosen = (if (appTyped.isNotEmpty()) appTyped else floating).maxBy { it.second.area }
                return NetflixWindowState(NetflixWindowMode.PIP, chosen.second)
            }
        }

        return NetflixWindowState(NetflixWindowMode.NONE, null)
    }

    fun titleMatchesNetflixOrPip(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        return title.contains("netflix", ignoreCase = true) || PIP_TITLE_REGEX.containsMatchIn(title)
    }

    fun summarizeWindows(
        candidates: List<AccessibilityWindowCandidate>,
        maxLength: Int = 260
    ): String {
        if (candidates.isEmpty()) return "none"
        val joined = candidates.joinToString("; ") { c ->
            val pkg = c.packageName?.substringAfterLast('.') ?: "null"
            val title = c.title?.replace("\n", " ")?.take(20) ?: "-"
            val b = c.bounds
            "$pkg/$title/t${c.windowType}/p${if (c.isInPipMode) 1 else 0}[${b.left},${b.top}-${b.right},${b.bottom}]"
        }
        return if (joined.length <= maxLength) joined else joined.take(maxLength - 1) + "…"
    }
}
