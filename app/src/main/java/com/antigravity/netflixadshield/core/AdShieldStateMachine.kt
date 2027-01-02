package com.antigravity.netflixadshield.core

enum class DeactivateReason {
    AD_ENDED,
    TIMEOUT_FAILSAFE,
    MANUAL_DISMISS,
    APP_LEFT,
    SCREEN_OFF,
    SERVICE_DISABLED
}

enum class ShieldPhase {
    CONTENT,
    AD_PLAYING
}

sealed class ShieldAction {
    data class Activate(val signal: String?) : ShieldAction()
    data class Keep(val elapsedMs: Long, val signal: String?) : ShieldAction()
    data class Deactivate(
        val reason: DeactivateReason,
        val shouldAutoPause: Boolean = false
    ) : ShieldAction()
    data object NoOp : ShieldAction()
}

/**
 * Deterministic finite state machine managing ad-shield activation, end-debounce,
 * one-shot auto-pause on AD_PLAYING -> CONTENT transition, failsafe maximum timeout,
 * manual 1-tap override cooldown, and immediate cleanup.
 */
class AdShieldStateMachine(
    private var endDebounceMs: Long = 1800L,
    private var maxShieldMs: Long = 90_000L,
    private var manualCooldownMs: Long = 15_000L,
    private var timeoutCooldownMs: Long = 10_000L,
    private var autoPauseOnAdEnd: Boolean = true,
    private var pipNoCountdownFallbackMs: Long = 30_000L
) {
    private var active: Boolean = false
    private var startedAtMs: Long = 0L
    private var lastDetectedAtMs: Long = 0L
    private var lastSignal: String? = null
    private var cooldownUntilMs: Long = 0L
    private var estimatedAdEndAtMs: Long = 0L
    private var pipFallbackArmed: Boolean = false
    private var loggedMediaResumedIgnoredInPip: Boolean = false

    var lastEventNote: String? = null
        private set

    fun updateThresholds(
        endDebounceMs: Long,
        maxShieldMs: Long,
        autoPauseOnAdEnd: Boolean = this.autoPauseOnAdEnd
    ) {
        this.endDebounceMs = endDebounceMs.coerceAtLeast(300L)
        this.maxShieldMs = maxShieldMs.coerceAtLeast(10_000L)
        this.autoPauseOnAdEnd = autoPauseOnAdEnd
    }

    fun setAutoPauseOnAdEnd(enabled: Boolean) {
        this.autoPauseOnAdEnd = enabled
    }

    fun isActive(): Boolean = active

    fun currentPhase(): ShieldPhase = if (active) ShieldPhase.AD_PLAYING else ShieldPhase.CONTENT

    fun onScan(
        nowMs: Long,
        isNetflixForeground: Boolean,
        detection: AdDetectionResult,
        isPipMode: Boolean = false,
        mediaIndicatesContentResumed: Boolean = false
    ): ShieldAction {
        lastEventNote = null

        if (!isNetflixForeground) {
            return if (active) {
                resetActive()
                ShieldAction.Deactivate(DeactivateReason.APP_LEFT, shouldAutoPause = false)
            } else {
                ShieldAction.NoOp
            }
        }

        if (active) {
            val elapsed = (nowMs - startedAtMs).coerceAtLeast(0L)
            if (elapsed >= maxShieldMs) {
                resetActive()
                cooldownUntilMs = nowMs + timeoutCooldownMs
                return ShieldAction.Deactivate(DeactivateReason.TIMEOUT_FAILSAFE, shouldAutoPause = false)
            }

            if (detection.isAdDetected) {
                lastDetectedAtMs = nowMs
                loggedMediaResumedIgnoredInPip = false
                if (detection.matchedSignal != null) {
                    lastSignal = detection.matchedSignal
                }
                AdCountdownParser.parseRemainingMs(detection.matchedSignal)?.let { remainingMs ->
                    estimatedAdEndAtMs = nowMs + remainingMs
                    pipFallbackArmed = false
                }
                return ShieldAction.Keep(elapsed, lastSignal)
            }

            if (isPipMode) {
                // During PiP, Netflix may report stale content MediaSession metadata (seekable / long duration)
                // and hide Accessibility ad badge nodes. Ignore mediaIndicatesContentResumed until the countdown
                // or 30s fallback hold expires.
                if (estimatedAdEndAtMs == 0L && !pipFallbackArmed && pipNoCountdownFallbackMs > 0L) {
                    estimatedAdEndAtMs = nowMs + pipNoCountdownFallbackMs
                    pipFallbackArmed = true
                    lastEventNote = "COUNTDOWN_NONE_FALLBACK_${pipNoCountdownFallbackMs / 1000L}S"
                }
                if (estimatedAdEndAtMs > nowMs) {
                    if (mediaIndicatesContentResumed && !loggedMediaResumedIgnoredInPip && lastEventNote == null) {
                        loggedMediaResumedIgnoredInPip = true
                        lastEventNote = "MEDIA_RESUMED_IGNORED_IN_PIP"
                    }
                    lastDetectedAtMs = nowMs
                    val remainingSec = ((estimatedAdEndAtMs - nowMs + 999L) / 1000L).coerceAtLeast(1L)
                    return ShieldAction.Keep(elapsed, "PiP広告ミュート中 (残り約${remainingSec}秒)")
                }
            } else {
                loggedMediaResumedIgnoredInPip = false
            }

            val missingForMs = (nowMs - lastDetectedAtMs).coerceAtLeast(0L)
            return if (missingForMs >= endDebounceMs) {
                if (isPipMode && lastEventNote == null && estimatedAdEndAtMs == 0L) {
                    lastEventNote = "COUNTDOWN_NONE_DEBOUNCE_END"
                }
                resetActive()
                ShieldAction.Deactivate(
                    reason = DeactivateReason.AD_ENDED,
                    shouldAutoPause = autoPauseOnAdEnd
                )
            } else {
                ShieldAction.Keep(elapsed, lastSignal)
            }
        }

        // Currently IDLE (CONTENT)
        if (nowMs < cooldownUntilMs) {
            return ShieldAction.NoOp
        }

        if (detection.isAdDetected) {
            active = true
            startedAtMs = nowMs
            lastDetectedAtMs = nowMs
            lastSignal = detection.matchedSignal
            estimatedAdEndAtMs = AdCountdownParser.parseRemainingMs(detection.matchedSignal)
                ?.let { remainingMs -> nowMs + remainingMs }
                ?: 0L
            pipFallbackArmed = false
            loggedMediaResumedIgnoredInPip = false
            return ShieldAction.Activate(lastSignal)
        }

        return ShieldAction.NoOp
    }

    fun onManualDismiss(nowMs: Long): ShieldAction {
        cooldownUntilMs = nowMs + manualCooldownMs
        return if (active) {
            resetActive()
            ShieldAction.Deactivate(DeactivateReason.MANUAL_DISMISS)
        } else {
            ShieldAction.NoOp
        }
    }

    fun onScreenOff(): ShieldAction {
        return if (active) {
            resetActive()
            ShieldAction.Deactivate(DeactivateReason.SCREEN_OFF)
        } else {
            ShieldAction.NoOp
        }
    }

    fun onServiceDisabled(): ShieldAction {
        return if (active) {
            resetActive()
            ShieldAction.Deactivate(DeactivateReason.SERVICE_DISABLED)
        } else {
            ShieldAction.NoOp
        }
    }

    private fun resetActive() {
        active = false
        startedAtMs = 0L
        lastDetectedAtMs = 0L
        lastSignal = null
        estimatedAdEndAtMs = 0L
        pipFallbackArmed = false
        loggedMediaResumedIgnoredInPip = false
    }
}
