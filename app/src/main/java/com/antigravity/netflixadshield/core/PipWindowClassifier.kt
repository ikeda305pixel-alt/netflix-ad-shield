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
    val bounds: WindowRect
)

data class NetflixWindowState(
    val mode: NetflixWindowMode,
    val bounds: WindowRect?
)

/**
 * Classifies visible Accessibility windows for Netflix into NONE, FULLSCREEN, or PIP,
 * returning clamped screen bounds for pinpoint PiP black-mask overlay positioning.
 */
object PipWindowClassifier {

    private const val PIP_AREA_RATIO_THRESHOLD = 0.72

    fun classify(
        candidates: List<AccessibilityWindowCandidate>,
        screenWidth: Int,
        screenHeight: Int,
        netflixPackage: String = WatchdogDecisionEngine.DEFAULT_NETFLIX_PACKAGE
    ): NetflixWindowState {
        val validNetflix = candidates.mapNotNull { candidate ->
            if (candidate.packageName != netflixPackage) return@mapNotNull null
            val clamped = candidate.bounds.clampTo(screenWidth, screenHeight)
            if (!clamped.isValid()) return@mapNotNull null
            candidate to clamped
        }

        if (validNetflix.isEmpty()) {
            return NetflixWindowState(NetflixWindowMode.NONE, null)
        }

        val (chosen, clampedBounds) = validNetflix.firstOrNull { it.first.isInPipMode }
            ?: validNetflix.maxBy { it.second.area }

        val screenArea = screenWidth.toLong() * screenHeight.toLong()
        val isSmallWindow = screenWidth > 0 && screenHeight > 0 && screenArea > 0L &&
            (clampedBounds.area.toDouble() / screenArea.toDouble()) < PIP_AREA_RATIO_THRESHOLD

        val mode = if (chosen.isInPipMode || isSmallWindow) {
            NetflixWindowMode.PIP
        } else {
            NetflixWindowMode.FULLSCREEN
        }

        return NetflixWindowState(mode, clampedBounds)
    }
}
