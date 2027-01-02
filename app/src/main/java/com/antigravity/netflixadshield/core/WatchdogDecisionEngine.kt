package com.antigravity.netflixadshield.core

enum class WatchdogDecision {
    ENABLE,
    DISABLE
}

/**
 * Pure Kotlin state machine for PayPay-safe dynamic Accessibility toggling with PiP support.
 * Priority rules:
 * 1) Blocked payment/finance/government apps (PayPay, Rakuten Pay, dPay, banks, etc.) ALWAYS
 *    force DISABLE immediately with zero delay, even if Netflix PiP or playback is active.
 * 2) When staying on a blocked app (no new resume events), remain DISABLED even with active PiP.
 * 3) While Netflix is foreground OR a Netflix PiP/playback session is active on a non-blocked
 *    app or launcher, keep Accessibility ENABLED.
 * 4) When no Netflix PiP/session is active, keep existing SystemUI single-tick grace and
 *    immediate DISABLE on other apps or screen off.
 */
class WatchdogDecisionEngine(
    private val netflixPackage: String = DEFAULT_NETFLIX_PACKAGE,
    private val systemUiPackage: String = DEFAULT_SYSTEM_UI_PACKAGE,
    private val systemUiGraceTicks: Int = 1,
    private val blockedPackages: Set<String> = DEFAULT_BLOCKED_PACKAGES,
    private val pipTransitionGraceMs: Long = DEFAULT_PIP_TRANSITION_GRACE_MS
) {
    private var lastEffectivePackage: String? = null
    private var isExpectedEnabled: Boolean = false
    private var consecutiveSystemUiTicks: Int = 0
    private var pipGraceUntilMs: Long = 0L
    private var wasNetflixOrAdActive: Boolean = false
    private var graceExhaustedForAd: Boolean = false

    var lastReason: String = "INIT"
        private set

    fun isBlockedPackage(packageName: String?): Boolean {
        return packageName != null && blockedPackages.contains(packageName)
    }

    fun onForegroundPackageSampled(
        latestResumedPackage: String?,
        hasActiveNetflixPipOrSession: Boolean = false,
        nowMs: Long = 0L,
        isAdActive: Boolean = false
    ): WatchdogDecision {
        // Priority 1: Blocked payment/finance apps ALWAYS turn Accessibility OFF immediately (0ms)
        if (isBlockedPackage(latestResumedPackage)) {
            consecutiveSystemUiTicks = 0
            pipGraceUntilMs = 0L
            wasNetflixOrAdActive = false
            graceExhaustedForAd = false
            lastEffectivePackage = latestResumedPackage
            isExpectedEnabled = false
            lastReason = "WATCHDOG_OFF(${shortPkg(latestResumedPackage)})"
            return WatchdogDecision.DISABLE
        }

        // Priority 2: No new foreground transition in the recent lookback window
        if (latestResumedPackage == null) {
            if (isBlockedPackage(lastEffectivePackage)) {
                pipGraceUntilMs = 0L
                wasNetflixOrAdActive = false
                graceExhaustedForAd = false
                isExpectedEnabled = false
                lastReason = "WATCHDOG_OFF(${shortPkg(lastEffectivePackage)})"
                return WatchdogDecision.DISABLE
            }
            if (hasActiveNetflixPipOrSession) {
                pipGraceUntilMs = 0L
                wasNetflixOrAdActive = true
                graceExhaustedForAd = false
                isExpectedEnabled = true
                lastReason = "WATCHDOG_ON(pip)"
                return WatchdogDecision.ENABLE
            }
            if (isExpectedEnabled && lastEffectivePackage == netflixPackage) {
                wasNetflixOrAdActive = true
                lastReason = "WATCHDOG_ON(netflix)"
                return WatchdogDecision.ENABLE
            }
            if (nowMs > 0L && pipGraceUntilMs > nowMs) {
                isExpectedEnabled = true
                lastReason = "WATCHDOG_GRACE(${shortPkg(lastEffectivePackage)})"
                return WatchdogDecision.ENABLE
            }
            pipGraceUntilMs = 0L
            wasNetflixOrAdActive = false
            isExpectedEnabled = false
            lastReason = "WATCHDOG_OFF(${shortPkg(lastEffectivePackage)})"
            return WatchdogDecision.DISABLE
        }

        // Priority 3: Netflix itself is foreground
        if (latestResumedPackage == netflixPackage) {
            lastEffectivePackage = netflixPackage
            consecutiveSystemUiTicks = 0
            pipGraceUntilMs = 0L
            wasNetflixOrAdActive = true
            graceExhaustedForAd = false
            isExpectedEnabled = true
            lastReason = "WATCHDOG_ON(netflix)"
            return WatchdogDecision.ENABLE
        }

        // Priority 4: SystemUI (volume bar, notification shade, etc.)
        if (latestResumedPackage == systemUiPackage) {
            if (isBlockedPackage(lastEffectivePackage)) {
                pipGraceUntilMs = 0L
                isExpectedEnabled = false
                lastReason = "WATCHDOG_OFF(${shortPkg(lastEffectivePackage)})"
                return WatchdogDecision.DISABLE
            }
            if (hasActiveNetflixPipOrSession) {
                consecutiveSystemUiTicks = 0
                pipGraceUntilMs = 0L
                wasNetflixOrAdActive = true
                graceExhaustedForAd = false
                isExpectedEnabled = true
                lastReason = "WATCHDOG_ON(pip_systemui)"
                return WatchdogDecision.ENABLE
            }
            if (nowMs > 0L && pipGraceUntilMs > nowMs) {
                isExpectedEnabled = true
                lastReason = "WATCHDOG_GRACE(systemui)"
                return WatchdogDecision.ENABLE
            }
            if (isExpectedEnabled && consecutiveSystemUiTicks < systemUiGraceTicks) {
                consecutiveSystemUiTicks++
                lastReason = "WATCHDOG_GRACE(systemui)"
                return WatchdogDecision.ENABLE
            }
            consecutiveSystemUiTicks = 0
            pipGraceUntilMs = 0L
            wasNetflixOrAdActive = false
            lastEffectivePackage = systemUiPackage
            isExpectedEnabled = false
            lastReason = "WATCHDOG_OFF(systemui)"
            return WatchdogDecision.DISABLE
        }

        // Priority 5: Any non-blocked app or launcher
        consecutiveSystemUiTicks = 0
        val eligibleForGrace = (
            isExpectedEnabled && (lastEffectivePackage == netflixPackage || wasNetflixOrAdActive || isAdActive)
            ) || (isAdActive && !graceExhaustedForAd)
        lastEffectivePackage = latestResumedPackage

        if (hasActiveNetflixPipOrSession) {
            pipGraceUntilMs = 0L
            wasNetflixOrAdActive = true
            graceExhaustedForAd = false
            isExpectedEnabled = true
            lastReason = "WATCHDOG_ON(pip_${shortPkg(latestResumedPackage)})"
            return WatchdogDecision.ENABLE
        }

        if (nowMs > 0L && pipTransitionGraceMs > 0L) {
            if (pipGraceUntilMs > 0L) {
                return if (nowMs < pipGraceUntilMs) {
                    isExpectedEnabled = true
                    lastReason = "WATCHDOG_GRACE(${shortPkg(latestResumedPackage)})"
                    WatchdogDecision.ENABLE
                } else {
                    pipGraceUntilMs = 0L
                    wasNetflixOrAdActive = false
                    graceExhaustedForAd = isAdActive
                    isExpectedEnabled = false
                    lastReason = "WATCHDOG_OFF(${shortPkg(latestResumedPackage)})"
                    WatchdogDecision.DISABLE
                }
            }
            if (eligibleForGrace) {
                pipGraceUntilMs = nowMs + pipTransitionGraceMs
                wasNetflixOrAdActive = false
                isExpectedEnabled = true
                lastReason = "WATCHDOG_GRACE(${shortPkg(latestResumedPackage)})"
                return WatchdogDecision.ENABLE
            }
            if (!isAdActive) {
                graceExhaustedForAd = false
            }
        }

        pipGraceUntilMs = 0L
        wasNetflixOrAdActive = false
        isExpectedEnabled = false
        lastReason = "WATCHDOG_OFF(${shortPkg(latestResumedPackage)})"
        return WatchdogDecision.DISABLE
    }

    fun onScreenOff(): WatchdogDecision {
        consecutiveSystemUiTicks = 0
        pipGraceUntilMs = 0L
        wasNetflixOrAdActive = false
        graceExhaustedForAd = false
        lastEffectivePackage = null
        isExpectedEnabled = false
        lastReason = "WATCHDOG_OFF(screen_off)"
        return WatchdogDecision.DISABLE
    }

    private fun shortPkg(pkg: String?): String {
        if (pkg.isNullOrBlank()) return "none"
        val lower = pkg.lowercase()
        return when {
            lower.contains("paypay") -> "paypay"
            lower.contains("launcher") -> "launcher"
            else -> pkg.substringAfterLast('.')
        }
    }

    companion object {
        const val DEFAULT_NETFLIX_PACKAGE = "com.netflix.mediaclient"
        const val DEFAULT_SYSTEM_UI_PACKAGE = "com.android.systemui"
        const val DEFAULT_PIP_TRANSITION_GRACE_MS = 3_000L

        val DEFAULT_BLOCKED_PACKAGES: Set<String> = setOf(
            "jp.ne.paypay.android.app",
            "jp.co.rakuten.pay",
            "com.nttdocomo.android.dpayment",
            "jp.auone.wallet",
            "com.mercariapp.mercari",
            "jp.co.aeon.android.aeonwallet",
            "jp.co.aeon.android.aeonpay",
            "jp.co.family.familymart.famipay",
            "jp.co.sej.app",
            "com.google.android.apps.walletnfcrel",
            "com.felicanetworks.mfm.main",
            "com.mobilesuica.msb.android",
            "jp.co.pasmo.android",
            "jp.co.smbc.direct",
            "jp.co.smbc.vpass",
            "jp.co.smbc_card.vpass",
            "jp.co.bk.mufg.direct.android",
            "jp.co.mufg.bk.smartotp",
            "jp.co.mizuhobank.mb",
            "jp.co.rakuten_bank.rakutenbank",
            "jp.co.rakuten_card.app",
            "jp.co.netbk",
            "jp.co.japannetbank.app",
            "jp.co.paypaybank.app",
            "jp.co.yuchobank.passbook",
            "jp.co.japanpost.bank.passbook",
            "jp.co.sonybank.wallet",
            "jp.co.sbisec.kabu",
            "jp.co.rakuten_sec.ispeed",
            "jp.go.digital.mynaportal"
        )
    }
}
