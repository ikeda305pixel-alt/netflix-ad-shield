package com.antigravity.netflixadshield

import com.antigravity.netflixadshield.core.WatchdogDecision
import com.antigravity.netflixadshield.core.WatchdogDecisionEngine
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchdogDecisionEngineTest {

    private val netflix = "com.netflix.mediaclient"
    private val paypay = "jp.ne.paypay.android.app"
    private val launcher = "com.google.android.apps.nexuslauncher"
    private val quickSearchBox = "com.google.android.googlequicksearchbox"
    private val chrome = "com.android.chrome"
    private val line = "jp.naver.line.android"
    private val systemUi = "com.android.systemui"

    @Test
    fun staysDisabledBeforeNetflixEverStarts() {
        val engine = WatchdogDecisionEngine()
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(null))
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(launcher))
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(chrome))
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(systemUi))
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(quickSearchBox))
    }

    @Test
    fun enablesImmediatelyWhenNetflixEntersForeground() {
        val engine = WatchdogDecisionEngine()
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
        assertEquals("WATCHDOG_ON(netflix)", engine.lastReason)
    }

    @Test
    fun latchesEnabledAcrossHomeQuickSearchChromeLineSystemUiAndNullAfterNetflixStarts() {
        val engine = WatchdogDecisionEngine()
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix, nowMs = 1_000L))

        // Transitioning to launcher / quicksearchbox / Chrome / LINE even with hasActiveNetflixPipOrSession=false
        // must STAY ENABLED (latch retention) so Pixel 7a PiP is never torn down.
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(launcher, hasActiveNetflixPipOrSession = false, nowMs = 2_000L)
        )
        assertEquals("WATCHDOG_LATCH(launcher)", engine.lastReason)

        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(quickSearchBox, hasActiveNetflixPipOrSession = false, nowMs = 5_000L)
        )
        assertEquals("WATCHDOG_LATCH(googlequicksearchbox)", engine.lastReason)

        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(chrome, hasActiveNetflixPipOrSession = false, nowMs = 15_000L)
        )
        assertEquals("WATCHDOG_LATCH(chrome)", engine.lastReason)

        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(line, hasActiveNetflixPipOrSession = false, nowMs = 30_000L)
        )
        assertEquals("WATCHDOG_LATCH(android)", engine.lastReason)

        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(systemUi, hasActiveNetflixPipOrSession = false, nowMs = 45_000L)
        )
        assertEquals("WATCHDOG_LATCH(systemui)", engine.lastReason)

        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(null, hasActiveNetflixPipOrSession = false, nowMs = 60_000L)
        )
    }

    @Test
    fun disablesImmediatelyAt0msOnPayPayAndBanksEvenWhileLatchedWithPipAndAdActive() {
        val engine = WatchdogDecisionEngine()
        val blockedApps = listOf(
            paypay,
            "jp.co.rakuten.pay",
            "com.nttdocomo.android.dpayment",
            "jp.co.smbc.direct",
            "jp.co.bk.mufg.direct.android"
        )

        for (blocked in blockedApps) {
            assertEquals(
                WatchdogDecision.ENABLE,
                engine.onForegroundPackageSampled(netflix, nowMs = 1_000L, isAdActive = true)
            )
            // Move to launcher (latched)
            assertEquals(
                WatchdogDecision.ENABLE,
                engine.onForegroundPackageSampled(launcher, hasActiveNetflixPipOrSession = false, nowMs = 2_000L, isAdActive = true)
            )
            // Blocked payment/finance app MUST turn OFF immediately (0ms)
            assertEquals(
                "Must disable immediately for $blocked even while latched with active PiP & ad",
                WatchdogDecision.DISABLE,
                engine.onForegroundPackageSampled(
                    blocked,
                    hasActiveNetflixPipOrSession = true,
                    nowMs = 2_100L,
                    isAdActive = true
                )
            )
            // Staying inside blocked app (no new resume event) must stay DISABLED
            assertEquals(
                "Must stay disabled while remaining inside $blocked",
                WatchdogDecision.DISABLE,
                engine.onForegroundPackageSampled(null, hasActiveNetflixPipOrSession = true, nowMs = 3_600L)
            )
            // SystemUI briefly over blocked app must also stay DISABLED
            assertEquals(
                WatchdogDecision.DISABLE,
                engine.onForegroundPackageSampled(systemUi, hasActiveNetflixPipOrSession = true, nowMs = 5_100L)
            )
        }
    }

    @Test
    fun clearsLatchOnScreenOffUntilNetflixOrPipResumes() {
        val engine = WatchdogDecisionEngine()
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix, nowMs = 1_000L))
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(launcher, nowMs = 2_000L))

        assertEquals(WatchdogDecision.DISABLE, engine.onScreenOff())
        assertEquals("WATCHDOG_OFF(screen_off)", engine.lastReason)

        // After screen-on, stays DISABLED on null / launcher until Netflix actually resumes
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(null, nowMs = 10_000L))
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(launcher, nowMs = 11_500L))
        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix, nowMs = 13_000L))
    }

    @Test
    fun leavingPayPayStaysDisabledWithoutPipAndReEnablesWhenPipIsActive() {
        val engine = WatchdogDecisionEngine()

        assertEquals(WatchdogDecision.ENABLE, engine.onForegroundPackageSampled(netflix))
        assertEquals(WatchdogDecision.DISABLE, engine.onForegroundPackageSampled(paypay, hasActiveNetflixPipOrSession = true))

        // Leave PayPay to Chrome with NO PiP/session -> stays DISABLED because latch was cleared by PayPay
        assertEquals(
            WatchdogDecision.DISABLE,
            engine.onForegroundPackageSampled(chrome, hasActiveNetflixPipOrSession = false)
        )

        // Leave PayPay to Chrome WITH active PiP/session -> re-enables and latches ON
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(chrome, hasActiveNetflixPipOrSession = true)
        )
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(launcher, hasActiveNetflixPipOrSession = false)
        )
    }

    @Test
    fun latchesOnWhenIsAdActiveEvenOnChrome() {
        val engine = WatchdogDecisionEngine()
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(chrome, hasActiveNetflixPipOrSession = false, nowMs = 5_000L, isAdActive = true)
        )
        assertEquals(
            WatchdogDecision.ENABLE,
            engine.onForegroundPackageSampled(launcher, hasActiveNetflixPipOrSession = false, nowMs = 20_000L, isAdActive = false)
        )
    }
}
