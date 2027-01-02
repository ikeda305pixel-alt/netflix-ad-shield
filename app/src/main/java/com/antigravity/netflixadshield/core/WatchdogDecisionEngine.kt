package com.antigravity.netflixadshield.core

enum class WatchdogDecision {
    ENABLE,
    DISABLE
}

/**
 * Pure Kotlin state machine for PayPay-safe dynamic Accessibility toggling with PiP support.
 * Priority rules:
 * 1) Blocked payment/finance/government apps (PayPay, Rakuten Pay, dPay, banks, etc.) ALWAYS
 *    force DISABLE immediately with zero delay (0ms), even if latched or Netflix PiP/ad is active.
 * 2) Screen off (onScreenOff) ALWAYS forces DISABLE immediately and clears the latch.
 * 3) Once enabled by Netflix (or active PiP/session), STAY latched ENABLED across non-blocked
 *    apps and launchers (nexuslauncher, googlequicksearchbox, Chrome, LINE, SystemUI, etc.) so
 *    PiP on Pixel 7a is never dropped by Watchdog tearing down the AccessibilityService.
 */
class WatchdogDecisionEngine(
    private val netflixPackage: String = DEFAULT_NETFLIX_PACKAGE,
    private val systemUiPackage: String = DEFAULT_SYSTEM_UI_PACKAGE,
    @Suppress("UNUSED_PARAMETER")
    private val systemUiGraceTicks: Int = 1,
    private val blockedPackages: Set<String> = DEFAULT_BLOCKED_PACKAGES,
    @Suppress("UNUSED_PARAMETER")
    private val pipTransitionGraceMs: Long = DEFAULT_PIP_TRANSITION_GRACE_MS
) {
    private var lastEffectivePackage: String? = null
    private var isLatchedEnabled: Boolean = false

    var lastReason: String = "INIT"
        private set

    fun isBlockedPackage(packageName: String?): Boolean {
        return packageName != null && blockedPackages.contains(packageName)
    }

    fun onForegroundPackageSampled(
        latestResumedPackage: String?,
        hasActiveNetflixPipOrSession: Boolean = false,
        @Suppress("UNUSED_PARAMETER")
        nowMs: Long = 0L,
        isAdActive: Boolean = false
    ): WatchdogDecision {
        // Priority 1: Blocked payment/finance apps ALWAYS turn Accessibility OFF immediately (0ms)
        if (isBlockedPackage(latestResumedPackage)) {
            isLatchedEnabled = false
            lastEffectivePackage = latestResumedPackage
            lastReason = "WATCHDOG_OFF(${shortPkg(latestResumedPackage)})"
            return WatchdogDecision.DISABLE
        }

        // Priority 2: No new foreground transition in the recent lookback window
        if (latestResumedPackage == null) {
            if (isBlockedPackage(lastEffectivePackage)) {
                isLatchedEnabled = false
                lastReason = "WATCHDOG_OFF(${shortPkg(lastEffectivePackage)})"
                return WatchdogDecision.DISABLE
            }
            if (hasActiveNetflixPipOrSession) {
                isLatchedEnabled = true
                lastReason = "WATCHDOG_ON(pip)"
                return WatchdogDecision.ENABLE
            }
            if (isLatchedEnabled || isAdActive) {
                isLatchedEnabled = true
                lastReason = "WATCHDOG_LATCH(${shortPkg(lastEffectivePackage)})"
                return WatchdogDecision.ENABLE
            }
            lastReason = "WATCHDOG_OFF(${shortPkg(lastEffectivePackage)})"
            return WatchdogDecision.DISABLE
        }

        // Priority 3: Netflix itself is foreground -> latch ON
        if (latestResumedPackage == netflixPackage) {
            lastEffectivePackage = netflixPackage
            isLatchedEnabled = true
            lastReason = "WATCHDOG_ON(netflix)"
            return WatchdogDecision.ENABLE
        }

        // Priority 4: SystemUI (volume bar, notification shade, etc.)
        if (latestResumedPackage == systemUiPackage) {
            if (isBlockedPackage(lastEffectivePackage)) {
                isLatchedEnabled = false
                lastReason = "WATCHDOG_OFF(${shortPkg(lastEffectivePackage)})"
                return WatchdogDecision.DISABLE
            }
            if (hasActiveNetflixPipOrSession || isLatchedEnabled || isAdActive) {
                isLatchedEnabled = true
                lastReason = "WATCHDOG_LATCH(systemui)"
                return WatchdogDecision.ENABLE
            }
            lastReason = "WATCHDOG_OFF(systemui)"
            return WatchdogDecision.DISABLE
        }

        // Priority 5: Any non-blocked app or launcher (nexuslauncher, googlequicksearchbox, Chrome, LINE, etc.)
        lastEffectivePackage = latestResumedPackage

        if (hasActiveNetflixPipOrSession) {
            isLatchedEnabled = true
            lastReason = "WATCHDOG_ON(pip_${shortPkg(latestResumedPackage)})"
            return WatchdogDecision.ENABLE
        }

        if (isLatchedEnabled || isAdActive) {
            isLatchedEnabled = true
            lastReason = "WATCHDOG_LATCH(${shortPkg(latestResumedPackage)})"
            return WatchdogDecision.ENABLE
        }

        lastReason = "WATCHDOG_OFF(${shortPkg(latestResumedPackage)})"
        return WatchdogDecision.DISABLE
    }

    fun onScreenOff(): WatchdogDecision {
        isLatchedEnabled = false
        lastEffectivePackage = null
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
