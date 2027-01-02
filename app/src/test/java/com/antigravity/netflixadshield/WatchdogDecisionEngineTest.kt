package com.antigravity.netflixadshield

import com.antigravity.netflixadshield.core.WatchdogDecision
import com.antigravity.netflixadshield.core.WatchdogDecisionEngine
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchdogDecisionEngineTest {

    private val netflix = "com.netflix.mediaclient"
    private val paypay = "jp.ne.paypay.android.app"
    private val launcher = "com.google.android.apps.nexuslauncher"
    private val systemUi = "com.android.systemui"

    @Test
    fun enablesImmediatelyWhenNetflixEntersForeground() {
        val engine = WatchdogDecisionEngine()
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
    }

    @Test
    fun disablesImmediatelyWithoutDelayWhenSwitchingToPayPayOrLauncher() {
        val engine = WatchdogDecisionEngine()
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(paypay))

        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(launcher))
    }

    @Test
    fun retainsEnabledStateWhenNoNewEventOccursDuringLongNetflixPlayback() {
        val engine = WatchdogDecisionEngine()
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
        // Long episode playback: no new ACTIVITY_RESUMED in recent 10s window
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(null))
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(null))
    }

    @Test
    fun grantsOneTickGraceForTransientSystemUiThenDisablesIfPersistent() {
        val engine = WatchdogDecisionEngine(systemUiGraceTicks = 1)
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))

        // First tick of SystemUI (e.g. brief volume/overlay): keep enabled (1.5s grace)
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(systemUi))

        // Second consecutive tick still on SystemUI: turn OFF
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(systemUi))
    }

    @Test
    fun resetsSystemUiGraceWhenNetflixReturnsAndDisablesImmediatelyIfPayPayFollows() {
        val engine = WatchdogDecisionEngine(systemUiGraceTicks = 1)
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(systemUi))

        // Netflix returns -> grace resets
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(systemUi))

        // PayPay immediately follows SystemUI -> instant DISABLE
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(paypay))
    }

    @Test
    fun disablesAndResetsStateOnScreenOff() {
        val engine = WatchdogDecisionEngine()
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
        assertEquals(WatchdogDecision.DISABLE, engine.onScreenOff())

        // After screen-on with no new event yet, stays DISABLED until Netflix actually resumes
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(null))
    }

    @Test
    fun keepsEnabledOnHomeAndChromeWhileNetflixPipIsActive() {
        val engine = WatchdogDecisionEngine()
        val chrome = "com.android.chrome"

        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(launcher, hasActiveNetflixPipOrSession = true)
        )
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(chrome, hasActiveNetflixPipOrSession = true)
        )
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(null, hasActiveNetflixPipOrSession = true)
        )
    }

    @Test
    fun disablesImmediatelyOnPayPayAndBanksEvenWhenPipIsActive() {
        val engine = WatchdogDecisionEngine()
        val blockedApps = listOf(
            paypay,
            "jp.co.rakuten.pay",
            "com.nttdocomo.android.dpayment",
            "jp.co.smbc.direct",
            "jp.co.bk.mufg.direct.android"
        )

        for (blocked in blockedApps) {
            assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
            assertEquals(
                "Must disable immediately for $blocked even with active PiP",
                WatchdogDecision.DISABLE,
                engine.onForegroundPackageSampled(blocked, hasActiveNetflixPipOrSession = true)
            )
            // Staying inside blocked app (no new resume event) must stay DISABLED
            assertEquals(
                "Must stay disabled while remaining inside $blocked",
                WatchdogDecision.DISABLE,
                engine.onForegroundPackageSampled(null, hasActiveNetflixPipOrSession = true)
            )
            // SystemUI briefly over blocked app must also stay DISABLED
            assertEquals(
                WatchdogDecision.DISABLE,
                engine.onForegroundPackageSampled(systemUi, hasActiveNetflixPipOrSession = true)
            )
        }
    }

    @Test
    fun reEnablesAfterLeavingPayPayAndDisablesWhenPipCloses() {
        val engine = WatchdogDecisionEngine()
        val chrome = "com.android.chrome"

        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
        assertEquals(
            WatchdogDecision.DISABLE,
            engine.onForegroundPackageSampled(paypay, hasActiveNetflixPipOrSession = true)
        )
        // User leaves PayPay back to Chrome while PiP is still playing -> re-enable
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(chrome, hasActiveNetflixPipOrSession = true)
        )
        // PiP closes -> immediate disable
        assertEquals(
            WatchdogDecision.DISABLE,
            engine.onForegroundPackageSampled(null, hasActiveNetflixPipOrSession = false)
        )
    }

    @Test
    fun grants3000msPipGraceOnNonPaymentAppTransitionThenDisables() {
        val engine = WatchdogDecisionEngine(pipTransitionGraceMs = 3_000L)

        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(netflix, nowMs = 9_000L)
        )

        // Transition to launcher at t=10_000 before PiP window is established -> keep ON (grace)
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(launcher, hasActiveNetflixPipOrSession = false, nowMs = 10_000L)
        )
        assertEquals("WATCHDOG_GRACE(launcher)", engine.lastReason)

        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(launcher, hasActiveNetflixPipOrSession = false, nowMs = 11_500L)
        )
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(launcher, hasActiveNetflixPipOrSession = false, nowMs = 12_999L)
        )

        // Exactly 3,000ms elapsed without PiP -> DISABLE
        assertEquals(
            WatchdogDecision.DISABLE,
            engine.onForegroundPackageSampled(launcher, hasActiveNetflixPipOrSession = false, nowMs = 13_000L)
        )
        assertEquals("WATCHDOG_OFF(launcher)", engine.lastReason)
    }

    @Test
    fun staysEnabledWhenPipAppearsDuring3000msGraceWindow() {
        val engine = WatchdogDecisionEngine(pipTransitionGraceMs = 3_000L)
        val chrome = "com.android.chrome"

        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(netflix, nowMs = 9_000L)
        )
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(launcher, hasActiveNetflixPipOrSession = false, nowMs = 10_000L)
        )
        // PiP window becomes visible inside the 3s grace window
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(launcher, hasActiveNetflixPipOrSession = true, nowMs = 11_500L)
        )
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(chrome, hasActiveNetflixPipOrSession = true, nowMs = 20_000L)
        )
    }

    @Test
    fun disablesImmediatelyAt0msOnPayPayEvenDuringActiveAdAndGraceWindow() {
        val engine = WatchdogDecisionEngine(pipTransitionGraceMs = 3_000L)

        // Active ad transitions to launcher -> inside 3s grace
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(netflix, nowMs = 9_000L, isAdActive = true)
        )
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(
                launcher,
                hasActiveNetflixPipOrSession = false,
                nowMs = 10_000L,
                isAdActive = true
            )
        )
        assertEquals("WATCHDOG_GRACE(launcher)", engine.lastReason)

        // PayPay launches during grace with active ad & PiP -> MUST disable immediately (0ms)
        assertEquals(
            WatchdogDecision.DISABLE,
            engine.onForegroundPackageSampled(
                paypay,
                hasActiveNetflixPipOrSession = true,
                nowMs = 10_500L,
                isAdActive = true
            )
        )
        assertEquals("WATCHDOG_OFF(paypay)", engine.lastReason)

        // Direct Netflix -> PayPay with active ad -> MUST disable immediately (0ms)
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(netflix, nowMs = 19_000L, isAdActive = true)
        )
        assertEquals(
            WatchdogDecision.DISABLE,
            engine.onForegroundPackageSampled(
                paypay,
                hasActiveNetflixPipOrSession = false,
                nowMs = 20_000L,
                isAdActive = true
            )
        )
        assertEquals("WATCHDOG_OFF(paypay)", engine.lastReason)
    }

    @Test
    fun appliesGraceWhenAdIsActiveEvenIfTransitioningToChrome() {
        val engine = WatchdogDecisionEngine(pipTransitionGraceMs = 3_000L)
        val chrome = "com.android.chrome"

        // Even if Netflix wasn't sampled immediately prior, isAdActive=true grants a single 3s grace window
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(
                chrome,
                hasActiveNetflixPipOrSession = false,
                nowMs = 5_000L,
                isAdActive = true
            )
        )
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(
                chrome,
                hasActiveNetflixPipOrSession = false,
                nowMs = 7_999L,
                isAdActive = true
            )
        )
        // After grace expires without PiP, turns OFF and does not re-arm for the same ad
        assertEquals(
            WatchdogDecision.DISABLE,
            engine.onForegroundPackageSampled(
                chrome,
                hasActiveNetflixPipOrSession = false,
                nowMs = 8_000L,
                isAdActive = true
            )
        )
        assertEquals(
            WatchdogDecision.DISABLE,
            engine.onForegroundPackageSampled(
                chrome,
                hasActiveNetflixPipOrSession = false,
                nowMs = 9_500L,
                isAdActive = true
            )
        )
    }
}
