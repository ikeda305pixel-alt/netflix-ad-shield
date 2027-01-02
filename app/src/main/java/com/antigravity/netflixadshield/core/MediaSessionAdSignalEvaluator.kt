package com.antigravity.netflixadshield.core

/**
 * Parses remaining ad duration (in ms) from Japanese/English Accessibility or badge strings.
 */
object AdCountdownParser {

    private const val MIN_REMAINING_MS = 1_000L
    private const val MAX_REMAINING_MS = 90_000L

    private val JP_MIN_SEC_REGEX = Regex("""残り\s*(\d+)\s*分\s*(\d+)\s*秒""")
    private val JP_SEC_REGEX = Regex("""残り\s*(\d+)\s*秒""")
    private val JP_SEC_SUFFIX_REGEX = Regex("""(\d+)\s*秒\s*残り""")
    private val EN_MIN_SEC_REGEX = Regex(
        """(\d+)\s*(?:m|min(?:utes?)?)\s*(\d+)\s*(?:s|sec(?:onds?)?)\s*(?:remaining|left)""",
        RegexOption.IGNORE_CASE
    )
    private val EN_SEC_REGEX = Regex(
        """(\d+)\s*(?:seconds?|secs?|s)\s*(?:remaining|left)""",
        RegexOption.IGNORE_CASE
    )
    private val CLOCK_MM_SS_REGEX = Regex("""(?<!\d)(\d{1,2}):(\d{2})(?!\d)""")
    private val STANDALONE_CLOCK_REGEX = Regex("""^\s*(\d{1,2}):(\d{2})\s*$""")
    private const val MAX_STANDALONE_CLOCK_SECONDS = 300L

    fun parseRemainingMs(signal: String?): Long? {
        if (signal.isNullOrBlank()) return null

        JP_MIN_SEC_REGEX.find(signal)?.let { m ->
            val min = m.groupValues[1].toLongOrNull() ?: return null
            val sec = m.groupValues[2].toLongOrNull() ?: return null
            return clampMs((min * 60L + sec) * 1000L)
        }

        JP_SEC_REGEX.find(signal)?.let { m ->
            val sec = m.groupValues[1].toLongOrNull() ?: return null
            return clampMs(sec * 1000L)
        }

        JP_SEC_SUFFIX_REGEX.find(signal)?.let { m ->
            val sec = m.groupValues[1].toLongOrNull() ?: return null
            return clampMs(sec * 1000L)
        }

        EN_MIN_SEC_REGEX.find(signal)?.let { m ->
            val min = m.groupValues[1].toLongOrNull() ?: return null
            val sec = m.groupValues[2].toLongOrNull() ?: return null
            return clampMs((min * 60L + sec) * 1000L)
        }

        EN_SEC_REGEX.find(signal)?.let { m ->
            val sec = m.groupValues[1].toLongOrNull() ?: return null
            return clampMs(sec * 1000L)
        }

        STANDALONE_CLOCK_REGEX.matchEntire(signal)?.let { m ->
            val min = m.groupValues[1].toLongOrNull() ?: return null
            val sec = m.groupValues[2].toLongOrNull() ?: return null
            val totalSec = min * 60L + sec
            if (totalSec in 1L..MAX_STANDALONE_CLOCK_SECONDS) {
                return clampMs(totalSec * 1000L)
            }
            return null
        }

        val lower = signal.lowercase()
        val hasAdHint = lower.contains("広告") ||
            lower.contains("ad") ||
            lower.contains("残り") ||
            lower.contains("cm") ||
            lower.contains("remaining") ||
            lower.contains("left")
        if (hasAdHint) {
            CLOCK_MM_SS_REGEX.find(signal)?.let { m ->
                val min = m.groupValues[1].toLongOrNull() ?: return null
                val sec = m.groupValues[2].toLongOrNull() ?: return null
                return clampMs((min * 60L + sec) * 1000L)
            }
        }

        return null
    }

    private fun clampMs(rawMs: Long): Long = rawMs.coerceIn(MIN_REMAINING_MS, MAX_REMAINING_MS)
}

data class MediaSessionSnapshot(
    val packageName: String,
    val isPlayingOrBuffering: Boolean,
    val canSeek: Boolean,
    val durationMs: Long,
    val title: String?,
    val subtitle: String?,
    val notificationText: String?
)

data class MediaSessionAdAssessment(
    val hasActiveNetflixPlayback: Boolean,
    val isAdDetected: Boolean,
    val reason: MatchReason,
    val matchedSignal: String?,
    val indicatesContentResumed: Boolean
)

/**
 * Pure Kotlin evaluator for auxiliary Netflix MediaSession and Notification signals
 * used during PiP when Accessibility UI nodes may be hidden or minimal.
 */
class MediaSessionAdSignalEvaluator {

    companion object {
        private const val MAX_TEXT_LENGTH = 64
        private const val MIN_AD_DURATION_MS = 5_000L
        private const val MAX_AD_DURATION_MS = 90_000L
        private const val MIN_CONTENT_DURATION_MS = 180_000L

        private val JP_AD_SHORT_REGEX = Regex("""^広告(?:[\s・•·:\-].*)?$""")
        private val EN_AD_SHORT_REGEX = Regex("""^ads?(?:[\s・•·:\-].*)?$""", RegexOption.IGNORE_CASE)
    }

    fun evaluate(snapshot: MediaSessionSnapshot?): MediaSessionAdAssessment {
        if (snapshot == null || snapshot.packageName != WatchdogDecisionEngine.DEFAULT_NETFLIX_PACKAGE) {
            return MediaSessionAdAssessment(
                hasActiveNetflixPlayback = false,
                isAdDetected = false,
                reason = MatchReason.NONE,
                matchedSignal = null,
                indicatesContentResumed = false
            )
        }

        val textCandidates = listOfNotNull(
            snapshot.title?.trim()?.takeIf { it.isNotEmpty() },
            snapshot.subtitle?.trim()?.takeIf { it.isNotEmpty() },
            snapshot.notificationText?.trim()?.takeIf { it.isNotEmpty() }
        )

        val matchedText = textCandidates.firstOrNull { isAdText(it) }
        val isAdByMetadata = matchedText != null
        val isAdByShortNonSeekable = !isAdByMetadata &&
            snapshot.isPlayingOrBuffering &&
            !snapshot.canSeek &&
            snapshot.durationMs in MIN_AD_DURATION_MS..MAX_AD_DURATION_MS

        val isAdDetected = isAdByMetadata || isAdByShortNonSeekable
        val signal = when {
            isAdByMetadata -> matchedText
            isAdByShortNonSeekable -> "MediaSession広告検知 (${snapshot.durationMs / 1000L}秒)"
            else -> null
        }

        val indicatesContentResumed = !isAdDetected &&
            snapshot.isPlayingOrBuffering &&
            snapshot.canSeek &&
            snapshot.durationMs >= MIN_CONTENT_DURATION_MS

        return MediaSessionAdAssessment(
            hasActiveNetflixPlayback = snapshot.isPlayingOrBuffering,
            isAdDetected = isAdDetected,
            reason = if (isAdDetected) MatchReason.BADGE_TEXT else MatchReason.NONE,
            matchedSignal = signal,
            indicatesContentResumed = indicatesContentResumed
        )
    }

    private fun isAdText(raw: String): Boolean {
        val normalized = raw.replace(Regex("\\s+"), " ")
        if (normalized.length > MAX_TEXT_LENGTH) return false
        val lower = normalized.lowercase()
        return normalized.contains("広告を再生中") ||
            JP_AD_SHORT_REGEX.matches(normalized) ||
            lower.contains("playing ad") ||
            lower.contains("advertisement") ||
            EN_AD_SHORT_REGEX.matches(normalized)
    }
}
