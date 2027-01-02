package com.antigravity.netflixadshield

import com.antigravity.netflixadshield.core.AdDetectionResult
import com.antigravity.netflixadshield.core.AdEndTransitionRunner
import com.antigravity.netflixadshield.core.AdShieldStateMachine
import com.antigravity.netflixadshield.core.DeactivateReason
import com.antigravity.netflixadshield.core.MatchReason
import com.antigravity.netflixadshield.core.ShieldAction
import com.antigravity.netflixadshield.core.ShieldPhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdShieldStateMachineTest {

    private val adHit = AdDetectionResult(isAdDetected = true, reason = MatchReason.BADGE_TEXT, matchedSignal = "広告 1/2")
    private val noAd = AdDetectionResult(isAdDetected = false, reason = MatchReason.NONE, matchedSignal = null)

    @Test
    fun activatesOnAdAndDebouncesBeforeEnding() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, maxShieldMs = 90_000L, manualCooldownMs = 15_000L)

        // Start ad at t=1000
        val a1 = sm.onScan(nowMs = 1000L, isNetflixForeground = true, detection = adHit)
        assertTrue(a1 is ShieldAction.Activate)
        assertTrue(sm.isActive())

        // Brief miss at t=1600 (600ms < 1800ms) -> keep shield
        val a2 = sm.onScan(nowMs = 1600L, isNetflixForeground = true, detection = noAd)
        assertTrue(a2 is ShieldAction.Keep)
        assertTrue(sm.isActive())

        // Still missing at t=2800 (1800ms >= 1800ms) -> deactivate
        val a3 = sm.onScan(nowMs = 2800L, isNetflixForeground = true, detection = noAd)
        assertTrue(a3 is ShieldAction.Deactivate)
        assertEquals(DeactivateReason.AD_ENDED, (a3 as ShieldAction.Deactivate).reason)
        assertFalse(sm.isActive())
    }

    @Test
    fun resetsDebounceTimerWhenAdReappears() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, maxShieldMs = 90_000L, manualCooldownMs = 15_000L)

        sm.onScan(nowMs = 1000L, isNetflixForeground = true, detection = adHit)
        sm.onScan(nowMs = 2000L, isNetflixForeground = true, detection = noAd) // 1000ms miss
        val keep = sm.onScan(nowMs = 2500L, isNetflixForeground = true, detection = adHit) // ad back!
        assertTrue(keep is ShieldAction.Keep)

        val stillKeep = sm.onScan(nowMs = 3500L, isNetflixForeground = true, detection = noAd) // only 1000ms since 2500
        assertTrue(stillKeep is ShieldAction.Keep)
        assertTrue(sm.isActive())
    }

    @Test
    fun enforcesFailsafeMaxTimeoutAndCooldown() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, maxShieldMs = 60_000L, manualCooldownMs = 15_000L)

        sm.onScan(nowMs = 0L, isNetflixForeground = true, detection = adHit)
        val timeout = sm.onScan(nowMs = 60_000L, isNetflixForeground = true, detection = adHit)
        assertTrue(timeout is ShieldAction.Deactivate)
        assertEquals(DeactivateReason.TIMEOUT_FAILSAFE, (timeout as ShieldAction.Deactivate).reason)
        assertFalse(sm.isActive())

        // Immediately afterwards, must stay suppressed in cooldown
        val duringCooldown = sm.onScan(nowMs = 62_000L, isNetflixForeground = true, detection = adHit)
        assertTrue(duringCooldown is ShieldAction.NoOp)
    }

    @Test
    fun manualDismissDeactivatesAndRespectsCooldown() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, maxShieldMs = 90_000L, manualCooldownMs = 15_000L)

        sm.onScan(nowMs = 1000L, isNetflixForeground = true, detection = adHit)
        val dismissed = sm.onManualDismiss(nowMs = 5000L)
        assertTrue(dismissed is ShieldAction.Deactivate)
        assertEquals(DeactivateReason.MANUAL_DISMISS, (dismissed as ShieldAction.Deactivate).reason)
        assertFalse(sm.isActive())

        // Still in cooldown at t=19999
        assertTrue(sm.onScan(nowMs = 19_999L, isNetflixForeground = true, detection = adHit) is ShieldAction.NoOp)

        // Cooldown expired at t=20000 -> can activate again
        assertTrue(sm.onScan(nowMs = 20_000L, isNetflixForeground = true, detection = adHit) is ShieldAction.Activate)
    }

    @Test
    fun deactivatesImmediatelyOnAppLeaveOrScreenOff() {
        val sm = AdShieldStateMachine()
        sm.onScan(nowMs = 1000L, isNetflixForeground = true, detection = adHit)

        val left = sm.onScan(nowMs = 1500L, isNetflixForeground = false, detection = noAd)
        assertTrue(left is ShieldAction.Deactivate)
        assertEquals(DeactivateReason.APP_LEFT, (left as ShieldAction.Deactivate).reason)

        sm.onScan(nowMs = 3000L, isNetflixForeground = true, detection = adHit)
        val screenOff = sm.onScreenOff()
        assertTrue(screenOff is ShieldAction.Deactivate)
        assertEquals(DeactivateReason.SCREEN_OFF, (screenOff as ShieldAction.Deactivate).reason)
    }

    @Test
    fun ignoresSignalsWhenNetflixNotInForeground() {
        val sm = AdShieldStateMachine()
        val action = sm.onScan(nowMs = 1000L, isNetflixForeground = false, detection = adHit)
        assertTrue(action is ShieldAction.NoOp)
        assertFalse(sm.isActive())
    }

    @Test
    fun transitionsAdPlayingToContentWithAutoPauseAfterDebounce() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, autoPauseOnAdEnd = true)
        assertEquals(ShieldPhase.CONTENT, sm.currentPhase())

        val activate = sm.onScan(nowMs = 1000L, isNetflixForeground = true, detection = adHit)
        assertTrue(activate is ShieldAction.Activate)
        assertEquals(ShieldPhase.AD_PLAYING, sm.currentPhase())

        val pending = sm.onScan(nowMs = 2799L, isNetflixForeground = true, detection = noAd)
        assertTrue(pending is ShieldAction.Keep)
        assertEquals(ShieldPhase.AD_PLAYING, sm.currentPhase())

        val deactivate = sm.onScan(nowMs = 2800L, isNetflixForeground = true, detection = noAd)
        assertTrue(deactivate is ShieldAction.Deactivate)
        deactivate as ShieldAction.Deactivate
        assertEquals(DeactivateReason.AD_ENDED, deactivate.reason)
        assertTrue(deactivate.shouldAutoPause)
        assertEquals(ShieldPhase.CONTENT, sm.currentPhase())
    }

    @Test
    fun firesAutoPauseOnlyOnceAfterAdEndsEvenWhenPlaybackContinues() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, autoPauseOnAdEnd = true)

        sm.onScan(nowMs = 0L, isNetflixForeground = true, detection = adHit)
        val firstEnd = sm.onScan(nowMs = 1800L, isNetflixForeground = true, detection = noAd)
        assertTrue(firstEnd is ShieldAction.Deactivate)
        assertTrue((firstEnd as ShieldAction.Deactivate).shouldAutoPause)

        // Simulate user manually resuming content and continuing to watch with no ads
        val followUps = listOf(2400L, 4200L, 10_000L, 60_000L).map { t ->
            sm.onScan(nowMs = t, isNetflixForeground = true, detection = noAd)
        }
        assertTrue(followUps.all { it is ShieldAction.NoOp })
        assertEquals(ShieldPhase.CONTENT, sm.currentPhase())
    }

    @Test
    fun doesNotPauseDuringShortGapUnder1500msBetweenConsecutiveAds() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, autoPauseOnAdEnd = true)

        // Ad 1 plays until t=5000
        assertTrue(sm.onScan(nowMs = 1000L, isNetflixForeground = true, detection = adHit) is ShieldAction.Activate)
        assertTrue(sm.onScan(nowMs = 5000L, isNetflixForeground = true, detection = adHit) is ShieldAction.Keep)

        // Short 1400ms gap between ad 1 and ad 2 (must NOT deactivate or pause)
        assertTrue(sm.onScan(nowMs = 5600L, isNetflixForeground = true, detection = noAd) is ShieldAction.Keep)
        assertTrue(sm.onScan(nowMs = 6200L, isNetflixForeground = true, detection = noAd) is ShieldAction.Keep)
        assertTrue(sm.onScan(nowMs = 6400L, isNetflixForeground = true, detection = noAd) is ShieldAction.Keep)
        assertEquals(ShieldPhase.AD_PLAYING, sm.currentPhase())

        // Ad 2 starts at t=6450
        assertTrue(sm.onScan(nowMs = 6450L, isNetflixForeground = true, detection = adHit) is ShieldAction.Keep)
        assertEquals(ShieldPhase.AD_PLAYING, sm.currentPhase())

        // Ad 2 finishes; still keeps before 1800ms elapses
        assertTrue(sm.onScan(nowMs = 8249L, isNetflixForeground = true, detection = noAd) is ShieldAction.Keep)

        // Only after 1800ms continuous non-detection from ad 2 does it deactivate with auto-pause
        val end = sm.onScan(nowMs = 8250L, isNetflixForeground = true, detection = noAd)
        assertTrue(end is ShieldAction.Deactivate)
        end as ShieldAction.Deactivate
        assertEquals(DeactivateReason.AD_ENDED, end.reason)
        assertTrue(end.shouldAutoPause)
        assertEquals(ShieldPhase.CONTENT, sm.currentPhase())
    }

    @Test
    fun disablesAutoPauseWhenToggleIsOff() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, autoPauseOnAdEnd = false)

        sm.onScan(nowMs = 1000L, isNetflixForeground = true, detection = adHit)
        val endWhileOff = sm.onScan(nowMs = 2800L, isNetflixForeground = true, detection = noAd) as ShieldAction.Deactivate
        assertEquals(DeactivateReason.AD_ENDED, endWhileOff.reason)
        assertFalse(endWhileOff.shouldAutoPause)

        // Toggle back ON for next ad break via updateThresholds
        sm.updateThresholds(endDebounceMs = 1800L, maxShieldMs = 90_000L, autoPauseOnAdEnd = true)
        sm.onScan(nowMs = 10_000L, isNetflixForeground = true, detection = adHit)
        val endWhileOn = sm.onScan(nowMs = 11_800L, isNetflixForeground = true, detection = noAd) as ShieldAction.Deactivate
        assertEquals(DeactivateReason.AD_ENDED, endWhileOn.reason)
        assertTrue(endWhileOn.shouldAutoPause)

        // Toggle OFF mid-ad via updateThresholds
        sm.onScan(nowMs = 20_000L, isNetflixForeground = true, detection = adHit)
        sm.updateThresholds(endDebounceMs = 1800L, maxShieldMs = 90_000L, autoPauseOnAdEnd = false)
        val endAfterMidAdOff = sm.onScan(nowMs = 21_800L, isNetflixForeground = true, detection = noAd) as ShieldAction.Deactivate
        assertEquals(DeactivateReason.AD_ENDED, endAfterMidAdOff.reason)
        assertFalse(endAfterMidAdOff.shouldAutoPause)
    }

    @Test
    fun neverTriggersAutoPauseOnNonAdEndedDeactivations() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, maxShieldMs = 30_000L, manualCooldownMs = 5_000L, autoPauseOnAdEnd = true)

        sm.onScan(nowMs = 0L, isNetflixForeground = true, detection = adHit)
        val manual = sm.onManualDismiss(nowMs = 1000L) as ShieldAction.Deactivate
        assertEquals(DeactivateReason.MANUAL_DISMISS, manual.reason)
        assertFalse(manual.shouldAutoPause)

        sm.onScan(nowMs = 10_000L, isNetflixForeground = true, detection = adHit)
        val timeout = sm.onScan(nowMs = 40_000L, isNetflixForeground = true, detection = adHit) as ShieldAction.Deactivate
        assertEquals(DeactivateReason.TIMEOUT_FAILSAFE, timeout.reason)
        assertFalse(timeout.shouldAutoPause)

        sm.onScan(nowMs = 60_000L, isNetflixForeground = true, detection = adHit)
        val appLeft = sm.onScan(nowMs = 61_000L, isNetflixForeground = false, detection = noAd) as ShieldAction.Deactivate
        assertEquals(DeactivateReason.APP_LEFT, appLeft.reason)
        assertFalse(appLeft.shouldAutoPause)

        sm.onScan(nowMs = 70_000L, isNetflixForeground = true, detection = adHit)
        val screenOff = sm.onScreenOff() as ShieldAction.Deactivate
        assertEquals(DeactivateReason.SCREEN_OFF, screenOff.reason)
        assertFalse(screenOff.shouldAutoPause)

        sm.onScan(nowMs = 80_000L, isNetflixForeground = true, detection = adHit)
        val disabled = sm.onServiceDisabled() as ShieldAction.Deactivate
        assertEquals(DeactivateReason.SERVICE_DISABLED, disabled.reason)
        assertFalse(disabled.shouldAutoPause)
    }

    @Test
    fun executesPauseThen200msDelayThenRestoreInOrderWhenAutoPauseEnabled() = runBlocking {
        val events = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val runner = AdEndTransitionRunner(
            scope = this,
            unmuteDelayMs = 200L,
            delayFn = { ms ->
                events.add("delay:$ms")
                gate.await()
            }
        )

        runner.runDeactivate(
            action = ShieldAction.Deactivate(DeactivateReason.AD_ENDED, shouldAutoPause = true),
            vibrateOnAdEnd = true,
            onHideCover = { events.add("hideCover") },
            onDispatchMediaPause = { events.add("pause") },
            onRestoreVolume = { events.add("restore") },
            onVibrate = { events.add("vibrate") }
        )

        // Before coroutine advances past delay, restore/vibrate must NOT have run yet
        assertEquals(listOf("hideCover", "pause"), events)

        // Release delay gate and allow coroutine to complete
        gate.complete(Unit)
        kotlinx.coroutines.yield()
        assertEquals(listOf("hideCover", "pause", "delay:200", "restore", "vibrate"), events)
    }

    @Test
    fun skipsPauseAndRestoresImmediatelyWhenAutoPauseDisabled() = runBlocking {
        val events = mutableListOf<String>()
        val runner = AdEndTransitionRunner(
            scope = this,
            unmuteDelayMs = 200L,
            delayFn = { ms -> events.add("delay:$ms") }
        )

        runner.runDeactivate(
            action = ShieldAction.Deactivate(DeactivateReason.AD_ENDED, shouldAutoPause = false),
            vibrateOnAdEnd = true,
            onHideCover = { events.add("hideCover") },
            onDispatchMediaPause = { events.add("pause") },
            onRestoreVolume = { events.add("restore") },
            onVibrate = { events.add("vibrate") }
        )

        assertEquals(listOf("hideCover", "restore", "vibrate"), events)
    }

    @Test
    fun cancelsPendingRestoreIfNewAdStartsWithin200ms() = runBlocking {
        val events = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val runner = AdEndTransitionRunner(
            scope = this,
            unmuteDelayMs = 200L,
            delayFn = { ms ->
                events.add("delay:$ms")
                gate.await()
            }
        )

        runner.runDeactivate(
            action = ShieldAction.Deactivate(DeactivateReason.AD_ENDED, shouldAutoPause = true),
            vibrateOnAdEnd = true,
            onHideCover = { events.add("hideCover") },
            onDispatchMediaPause = { events.add("pause") },
            onRestoreVolume = { events.add("restore") },
            onVibrate = { events.add("vibrate") }
        )

        // Let the coroutine suspend inside delayFn
        kotlinx.coroutines.yield()
        assertEquals(listOf("hideCover", "pause", "delay:200"), events)

        // New ad activates before 200ms delay completes -> cancel pending restore
        runner.cancelPending()
        gate.complete(Unit)
        kotlinx.coroutines.yield()

        assertEquals(listOf("hideCover", "pause", "delay:200"), events)
    }

    @Test
    fun holdsAdStateAcrossPipTransitionUsingRemainingCountdownThenAutoPausesOnce() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, maxShieldMs = 90_000L, autoPauseOnAdEnd = true)
        val countdownHit = AdDetectionResult(
            isAdDetected = true,
            reason = MatchReason.RESOURCE_ID,
            matchedSignal = "2本中1本目の広告を再生中です。残り23秒です"
        )

        // Fullscreen ad detected at t=1000 (estimated end = 24_000)
        assertTrue(sm.onScan(nowMs = 1000L, isNetflixForeground = true, detection = countdownHit) is ShieldAction.Activate)
        assertEquals(ShieldPhase.AD_PLAYING, sm.currentPhase())

        // Transitions to PiP where Netflix hides ad badge nodes -> must KEEP shield active
        val pipHold1 = sm.onScan(nowMs = 5_000L, isNetflixForeground = true, detection = noAd, isPipMode = true)
        assertTrue(pipHold1 is ShieldAction.Keep)
        assertTrue((pipHold1 as ShieldAction.Keep).signal?.contains("残り約19秒") == true)

        val pipHold2 = sm.onScan(nowMs = 23_999L, isNetflixForeground = true, detection = noAd, isPipMode = true)
        assertTrue(pipHold2 is ShieldAction.Keep)

        // Countdown expires at t=24_000 (last held tick was t=23_999); debounce runs until +1800ms (t=25_799)
        assertTrue(sm.onScan(nowMs = 24_000L, isNetflixForeground = true, detection = noAd, isPipMode = true) is ShieldAction.Keep)
        assertTrue(sm.onScan(nowMs = 25_798L, isNetflixForeground = true, detection = noAd, isPipMode = true) is ShieldAction.Keep)

        // At t=25_799 (1800ms since last hold tick) -> AD_ENDED with one-shot auto-pause
        val end = sm.onScan(nowMs = 25_799L, isNetflixForeground = true, detection = noAd, isPipMode = true)
        assertTrue(end is ShieldAction.Deactivate)
        end as ShieldAction.Deactivate
        assertEquals(DeactivateReason.AD_ENDED, end.reason)
        assertTrue(end.shouldAutoPause)
        assertEquals(ShieldPhase.CONTENT, sm.currentPhase())

        // Follow-up scans never re-fire
        assertTrue(sm.onScan(nowMs = 30_000L, isNetflixForeground = true, detection = noAd, isPipMode = true) is ShieldAction.NoOp)
    }

    @Test
    fun ignoresMediaResumedInPipUntilCountdownHoldExpiresThenAutoPausesOnce() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, maxShieldMs = 90_000L, autoPauseOnAdEnd = true)
        val countdownHit = AdDetectionResult(
            isAdDetected = true,
            reason = MatchReason.RESOURCE_ID,
            matchedSignal = "2本中1本目の広告を再生中です。残り23秒です"
        )

        // Fullscreen ad detected at t=1000 (estimated end = 24_000)
        sm.onScan(nowMs = 1000L, isNetflixForeground = true, detection = countdownHit)

        // Immediately after entering PiP at t=2000, stale MediaSession content metadata must be IGNORED
        val ignored = sm.onScan(
            nowMs = 2_000L,
            isNetflixForeground = true,
            detection = noAd,
            isPipMode = true,
            mediaIndicatesContentResumed = true
        )
        assertTrue(ignored is ShieldAction.Keep)
        assertEquals("MEDIA_RESUMED_IGNORED_IN_PIP", sm.lastEventNote)

        // Must stay held past normal 1800ms debounce while countdown remains active
        val stillHeldAt5s = sm.onScan(
            nowMs = 5_000L,
            isNetflixForeground = true,
            detection = noAd,
            isPipMode = true,
            mediaIndicatesContentResumed = true
        )
        assertTrue(stillHeldAt5s is ShieldAction.Keep)
        assertEquals(null, sm.lastEventNote) // Logged only once per hold

        val stillHeldAt23999 = sm.onScan(
            nowMs = 23_999L,
            isNetflixForeground = true,
            detection = noAd,
            isPipMode = true,
            mediaIndicatesContentResumed = true
        )
        assertTrue(stillHeldAt23999 is ShieldAction.Keep)

        // After countdown expires at t=24_000 + 1800ms debounce from last held tick (23_999 + 1800 = 25_799)
        assertTrue(
            sm.onScan(
                nowMs = 25_798L,
                isNetflixForeground = true,
                detection = noAd,
                isPipMode = true,
                mediaIndicatesContentResumed = true
            ) is ShieldAction.Keep
        )
        val ended = sm.onScan(
            nowMs = 25_799L,
            isNetflixForeground = true,
            detection = noAd,
            isPipMode = true,
            mediaIndicatesContentResumed = true
        )
        assertTrue(ended is ShieldAction.Deactivate)
        assertEquals(DeactivateReason.AD_ENDED, (ended as ShieldAction.Deactivate).reason)
        assertTrue(ended.shouldAutoPause)
        assertEquals(ShieldPhase.CONTENT, sm.currentPhase())

        // One-shot guarantee
        assertTrue(
            sm.onScan(
                nowMs = 30_000L,
                isNetflixForeground = true,
                detection = noAd,
                isPipMode = true,
                mediaIndicatesContentResumed = true
            ) is ShieldAction.NoOp
        )
    }

    @Test
    fun deactivatesImmediatelyWithoutPauseWhenLeavingPipOrScreenOff() {
        val sm = AdShieldStateMachine(endDebounceMs = 1800L, autoPauseOnAdEnd = true)
        val countdownHit = AdDetectionResult(
            isAdDetected = true,
            reason = MatchReason.RESOURCE_ID,
            matchedSignal = "2本中1本目の広告を再生中です。残り20秒です"
        )

        sm.onScan(nowMs = 1000L, isNetflixForeground = true, detection = countdownHit, isPipMode = true)
        val left = sm.onScan(nowMs = 2000L, isNetflixForeground = false, detection = noAd, isPipMode = false)
        assertTrue(left is ShieldAction.Deactivate)
        assertEquals(DeactivateReason.APP_LEFT, (left as ShieldAction.Deactivate).reason)
        assertFalse(left.shouldAutoPause)

        sm.onScan(nowMs = 5000L, isNetflixForeground = true, detection = countdownHit, isPipMode = true)
        val screenOff = sm.onScreenOff()
        assertTrue(screenOff is ShieldAction.Deactivate)
        assertEquals(DeactivateReason.SCREEN_OFF, (screenOff as ShieldAction.Deactivate).reason)
        assertFalse(screenOff.shouldAutoPause)
    }

    @Test
    fun holdsAdWith30sFallbackWhenEnteringPipWithoutParsedCountdown() {
        val sm = AdShieldStateMachine(
            endDebounceMs = 1800L,
            maxShieldMs = 90_000L,
            autoPauseOnAdEnd = true,
            pipNoCountdownFallbackMs = 30_000L
        )
        // "広告 1/2" has no countdown duration
        assertTrue(sm.onScan(nowMs = 1_000L, isNetflixForeground = true, detection = adHit, isPipMode = false) is ShieldAction.Activate)
        assertEquals(ShieldPhase.AD_PLAYING, sm.currentPhase())

        // Transitions to PiP with no ad node at t=2_000 -> arms 30s fallback (until t=32_000)
        val firstPipHold = sm.onScan(nowMs = 2_000L, isNetflixForeground = true, detection = noAd, isPipMode = true)
        assertTrue(firstPipHold is ShieldAction.Keep)
        assertEquals("COUNTDOWN_NONE_FALLBACK_30S", sm.lastEventNote)

        // Past normal 1800ms debounce (t=4_000) -> MUST still hold!
        val holdAt4s = sm.onScan(nowMs = 4_000L, isNetflixForeground = true, detection = noAd, isPipMode = true)
        assertTrue(holdAt4s is ShieldAction.Keep)
        assertTrue((holdAt4s as ShieldAction.Keep).signal?.contains("残り約28秒") == true)

        // Still inside 30s fallback at t=31_999
        val holdAtEnd = sm.onScan(nowMs = 31_999L, isNetflixForeground = true, detection = noAd, isPipMode = true)
        assertTrue(holdAtEnd is ShieldAction.Keep)

        // Fallback expired at t=32_000; debounce runs 1800ms from last held tick (31_999 + 1800 = 33_799)
        assertTrue(sm.onScan(nowMs = 32_000L, isNetflixForeground = true, detection = noAd, isPipMode = true) is ShieldAction.Keep)
        assertTrue(sm.onScan(nowMs = 33_798L, isNetflixForeground = true, detection = noAd, isPipMode = true) is ShieldAction.Keep)

        val ended = sm.onScan(nowMs = 33_799L, isNetflixForeground = true, detection = noAd, isPipMode = true)
        assertTrue(ended is ShieldAction.Deactivate)
        ended as ShieldAction.Deactivate
        assertEquals(DeactivateReason.AD_ENDED, ended.reason)
        assertTrue(ended.shouldAutoPause)
        assertEquals(ShieldPhase.CONTENT, sm.currentPhase())
    }

    @Test
    fun ignoresMediaResumedDuringNoCountdownPipFallbackAndReleasesOnFullscreenEndAppLeftOrManual() {
        val sm = AdShieldStateMachine(
            endDebounceMs = 1800L,
            maxShieldMs = 90_000L,
            autoPauseOnAdEnd = true,
            pipNoCountdownFallbackMs = 30_000L
        )

        // Case 1: MediaSession content resume in PiP is IGNORED until 30s fallback expires
        sm.onScan(nowMs = 1_000L, isNetflixForeground = true, detection = adHit, isPipMode = false)
        val armTick = sm.onScan(
            nowMs = 2_000L,
            isNetflixForeground = true,
            detection = noAd,
            isPipMode = true,
            mediaIndicatesContentResumed = true
        )
        assertTrue(armTick is ShieldAction.Keep)
        assertEquals("COUNTDOWN_NONE_FALLBACK_30S", sm.lastEventNote)

        val ignoredTick = sm.onScan(
            nowMs = 3_000L,
            isNetflixForeground = true,
            detection = noAd,
            isPipMode = true,
            mediaIndicatesContentResumed = true
        )
        assertTrue(ignoredTick is ShieldAction.Keep)
        assertEquals("MEDIA_RESUMED_IGNORED_IN_PIP", sm.lastEventNote)

        // Still held at t=20_000 even with mediaIndicatesContentResumed=true
        assertTrue(
            sm.onScan(
                nowMs = 20_000L,
                isNetflixForeground = true,
                detection = noAd,
                isPipMode = true,
                mediaIndicatesContentResumed = true
            ) is ShieldAction.Keep
        )

        // Returning to FULLSCREEN with no ad node releases after 1800ms debounce
        assertTrue(
            sm.onScan(nowMs = 21_800L, isNetflixForeground = true, detection = noAd, isPipMode = false)
                is ShieldAction.Deactivate
        )

        // Case 2: PiP close (isNetflixForeground=false) releases immediately without auto-pause
        sm.onScan(nowMs = 30_000L, isNetflixForeground = true, detection = adHit, isPipMode = false)
        sm.onScan(nowMs = 31_000L, isNetflixForeground = true, detection = noAd, isPipMode = true)
        val appLeft = sm.onScan(nowMs = 31_500L, isNetflixForeground = false, detection = noAd, isPipMode = false)
        assertTrue(appLeft is ShieldAction.Deactivate)
        assertEquals(DeactivateReason.APP_LEFT, (appLeft as ShieldAction.Deactivate).reason)
        assertFalse(appLeft.shouldAutoPause)

        // Case 3: Manual dismiss releases immediately without auto-pause
        sm.onScan(nowMs = 40_000L, isNetflixForeground = true, detection = adHit, isPipMode = false)
        sm.onScan(nowMs = 41_000L, isNetflixForeground = true, detection = noAd, isPipMode = true)
        val manual = sm.onManualDismiss(nowMs = 41_500L)
        assertTrue(manual is ShieldAction.Deactivate)
        assertEquals(DeactivateReason.MANUAL_DISMISS, (manual as ShieldAction.Deactivate).reason)
        assertFalse(manual.shouldAutoPause)
    }
}
