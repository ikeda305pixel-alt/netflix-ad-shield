package com.antigravity.netflixadshield.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coordinates cover dismissal, media pause dispatch, delayed volume restoration,
 * and cancellation when a new ad starts or the service tears down.
 */
class AdEndTransitionRunner(
    private val scope: CoroutineScope,
    private val unmuteDelayMs: Long = 200L,
    private val delayFn: suspend (Long) -> Unit = { delay(it) }
) {
    private var pendingRestoreJob: Job? = null

    fun cancelPending() {
        pendingRestoreJob?.cancel()
        pendingRestoreJob = null
    }

    fun cancelAndRestoreImmediately(onRestoreVolume: () -> Unit) {
        cancelPending()
        onRestoreVolume()
    }

    fun runDeactivate(
        action: ShieldAction.Deactivate,
        vibrateOnAdEnd: Boolean,
        onHideCover: () -> Unit,
        onDispatchMediaPause: () -> Unit,
        onRestoreVolume: () -> Unit,
        onVibrate: () -> Unit
    ) {
        cancelPending()
        onHideCover()

        if (action.shouldAutoPause) {
            onDispatchMediaPause()
            pendingRestoreJob = scope.launch {
                delayFn(unmuteDelayMs)
                pendingRestoreJob = null
                onRestoreVolume()
                if (action.reason == DeactivateReason.AD_ENDED && vibrateOnAdEnd) {
                    onVibrate()
                }
            }
        } else {
            onRestoreVolume()
            if (action.reason == DeactivateReason.AD_ENDED && vibrateOnAdEnd) {
                onVibrate()
            }
        }
    }
}
