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
 * 1.5) packageName == null with Netflix video player title ("ビデオプレーヤー" / "Video player" / "Netflix")
 * 2) Any window with isInPictureInPictureMode == true
 * 3) Small window (< 72% screen area) whose title matches Japanese/English PiP labels or "Netflix"
 * 4) When allowFloatingFallback == true (immediately after active ad leaves fullscreen),
 *    a floating small rectangle (area 5%..55%, width & height >= 150px, raw ratio < 72%).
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
    private const val ROTATION_ORIENTATION_TOLERANCE_PX = 100

    private val PIP_TITLE_REGEX = Regex(
        """(?i)(?:ピクチャー\s*イン\s*ピクチャー|picture[\s-]in[\s-]picture|\bpip\b)"""
    )

    fun resolveEffectiveScreenDimensions(
        candidates: List<AccessibilityWindowCandidate>,
        screenWidth: Int,
        screenHeight: Int,
        selfPackage: String = DEFAULT_SELF_PACKAGE
    ): Pair<Int, Int> {
        if (screenWidth <= 0 || screenHeight <= 0 || screenWidth == screenHeight) {
            return screenWidth to screenHeight
        }
        val nonExcluded = candidates.filter { candidate ->
            candidate.packageName != selfPackage &&
                candidate.windowType != TYPE_ACCESSIBILITY_OVERLAY_COMPAT &&
                candidate.windowType != TYPE_INPUT_METHOD_COMPAT &&
                candidate.bounds.isValid()
        }
        if (nonExcluded.isEmpty()) return screenWidth to screenHeight

        val maxRight = nonExcluded.maxOf { it.bounds.right }
        val maxBottom = nonExcluded.maxOf { it.bounds.bottom }
        val tolerance = ROTATION_ORIENTATION_TOLERANCE_PX

        // Portrait reported (e.g. 1080x2400) while windows still lie in landscape coordinates (e.g. 2400x1080)
        if (screenWidth < screenHeight &&
            maxRight > screenWidth + tolerance &&
            maxRight <= screenHeight + tolerance &&
            maxBottom <= screenWidth + tolerance
        ) {
            return screenHeight to screenWidth
        }

        // Landscape reported (e.g. 2400x1080) while windows still lie in portrait coordinates (e.g. 1080x2400)
        if (screenWidth > screenHeight &&
            maxBottom > screenHeight + tolerance &&
            maxBottom <= screenWidth + tolerance &&
            maxRight <= screenHeight + tolerance
        ) {
            return screenHeight to screenWidth
        }

        return screenWidth to screenHeight
    }

    fun classify(
        candidates: List<AccessibilityWindowCandidate>,
        screenWidth: Int,
        screenHeight: Int,
        netflixPackage: String = WatchdogDecisionEngine.DEFAULT_NETFLIX_PACKAGE,
        allowFloatingFallback: Boolean = false,
        selfPackage: String = DEFAULT_SELF_PACKAGE
    ): NetflixWindowState {
        val (effW, effH) = resolveEffectiveScreenDimensions(
            candidates = candidates,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            selfPackage = selfPackage
        )
        val screenArea = if (effW > 0 && effH > 0) {
            effW.toLong() * effH.toLong()
        } else {
            0L
        }

        val filtered = candidates.mapNotNull { candidate ->
            if (candidate.packageName == selfPackage) return@mapNotNull null
            if (candidate.windowType == TYPE_ACCESSIBILITY_OVERLAY_COMPAT) return@mapNotNull null
            if (candidate.windowType == TYPE_INPUT_METHOD_COMPAT) return@mapNotNull null
            val clamped = candidate.bounds.clampTo(effW, effH)
            if (!clamped.isValid()) return@mapNotNull null
            candidate to clamped
        }

        if (filtered.isEmpty()) {
            return NetflixWindowState(NetflixWindowMode.NONE, null)
        }

        fun classifyMatchMode(chosen: AccessibilityWindowCandidate, clampedBounds: WindowRect): NetflixWindowMode {
            if (chosen.isInPipMode) return NetflixWindowMode.PIP
            if (screenArea <= 0L) return NetflixWindowMode.FULLSCREEN
            val clampedRatio = clampedBounds.area.toDouble() / screenArea.toDouble()
            val rawRatio = chosen.bounds.area.toDouble() / screenArea.toDouble()
            // Never treat a fullscreen frame (>= 72% raw or clamped) as PIP during rotation animations
            return if (clampedRatio < PIP_AREA_RATIO_THRESHOLD && rawRatio < PIP_AREA_RATIO_THRESHOLD) {
                NetflixWindowMode.PIP
            } else {
                NetflixWindowMode.FULLSCREEN
            }
        }

        // Tier 1: Direct Netflix package match
        val directNetflix = filtered.filter { it.first.packageName == netflixPackage }
        if (directNetflix.isNotEmpty()) {
            val (chosen, clampedBounds) = directNetflix.firstOrNull { it.first.isInPipMode }
                ?: directNetflix.maxBy { it.second.area }
            return NetflixWindowState(classifyMatchMode(chosen, clampedBounds), clampedBounds)
        }

        // Tier 1.5: Pixel 7a exposes Netflix player windows with packageName == null and title "ビデオプレーヤー" / "Video player"
        val nullPkgPlayer = filtered.filter { (candidate, _) ->
            candidate.packageName == null && isNetflixPlayerTitle(candidate.title)
        }
        if (nullPkgPlayer.isNotEmpty()) {
            val (chosen, clampedBounds) = nullPkgPlayer.firstOrNull { it.first.isInPipMode }
                ?: nullPkgPlayer.maxBy { it.second.area }
            return NetflixWindowState(classifyMatchMode(chosen, clampedBounds), clampedBounds)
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
            if (screenArea <= 0L) return@filter false
            val clampedRatio = clamped.area.toDouble() / screenArea.toDouble()
            val rawRatio = candidate.bounds.area.toDouble() / screenArea.toDouble()
            clampedRatio < PIP_AREA_RATIO_THRESHOLD &&
                rawRatio < PIP_AREA_RATIO_THRESHOLD &&
                titleMatchesNetflixOrPip(candidate.title)
        }
        if (titledPip.isNotEmpty()) {
            val chosen = titledPip.maxBy { it.second.area }
            return NetflixWindowState(NetflixWindowMode.PIP, chosen.second)
        }

        // Tier 4: Floating small rectangle fallback immediately after active fullscreen ad
        if (allowFloatingFallback && screenArea > 0L) {
            val floating = filtered.filter { (candidate, clamped) ->
                val clampedRatio = clamped.area.toDouble() / screenArea.toDouble()
                val rawRatio = candidate.bounds.area.toDouble() / screenArea.toDouble()
                clamped.width >= FLOATING_MIN_EDGE_PX &&
                    clamped.height >= FLOATING_MIN_EDGE_PX &&
                    clampedRatio in FLOATING_MIN_AREA_RATIO..FLOATING_MAX_AREA_RATIO &&
                    rawRatio < PIP_AREA_RATIO_THRESHOLD
            }
            if (floating.isNotEmpty()) {
                val appTyped = floating.filter { it.first.windowType == TYPE_APPLICATION_COMPAT }
                val chosen = (if (appTyped.isNotEmpty()) appTyped else floating).maxBy { it.second.area }
                return NetflixWindowState(NetflixWindowMode.PIP, chosen.second)
            }
        }

        return NetflixWindowState(NetflixWindowMode.NONE, null)
    }

    fun isNetflixPlayerTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        return title.contains("ビデオプレーヤー") ||
            title.contains("ビデオ プレーヤー") ||
            title.contains("video player", ignoreCase = true) ||
            title.contains("netflix", ignoreCase = true)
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
