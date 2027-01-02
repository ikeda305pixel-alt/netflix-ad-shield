package com.antigravity.netflixadshield

import com.antigravity.netflixadshield.core.AccessibilityWindowCandidate
import com.antigravity.netflixadshield.core.AdCountdownParser
import com.antigravity.netflixadshield.core.MatchReason
import com.antigravity.netflixadshield.core.MediaSessionAdSignalEvaluator
import com.antigravity.netflixadshield.core.MediaSessionSnapshot
import com.antigravity.netflixadshield.core.NetflixWindowMode
import com.antigravity.netflixadshield.core.PipWindowClassifier
import com.antigravity.netflixadshield.core.ShieldEventBuffer
import com.antigravity.netflixadshield.core.WindowRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PipSupportTest {

    private val netflix = "com.netflix.mediaclient"
    private val chrome = "com.android.chrome"

    @Test
    fun classifiesFullscreenNetflixWindow() {
        val state = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(netflix, isInPipMode = false, bounds = WindowRect(0, 0, 1080, 2400))
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.FULLSCREEN, state.mode)
        assertEquals(WindowRect(0, 0, 1080, 2400), state.bounds)
    }

    @Test
    fun classifiesExplicitPipWindowAndPrefersItOverFullscreen() {
        val pipRect = WindowRect(520, 1500, 1040, 1800)
        val state = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(chrome, isInPipMode = false, bounds = WindowRect(0, 0, 1080, 2400)),
                AccessibilityWindowCandidate(netflix, isInPipMode = false, bounds = WindowRect(0, 0, 1080, 2400)),
                AccessibilityWindowCandidate(netflix, isInPipMode = true, bounds = pipRect)
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.PIP, state.mode)
        assertEquals(pipRect, state.bounds)
    }

    @Test
    fun classifiesSmallNetflixWindowAsPipEvenWithoutExplicitFlag() {
        val smallRect = WindowRect(40, 1600, 560, 1900)
        val state = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(chrome, isInPipMode = false, bounds = WindowRect(0, 0, 1080, 2400)),
                AccessibilityWindowCandidate(netflix, isInPipMode = false, bounds = smallRect)
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.PIP, state.mode)
        assertEquals(smallRect, state.bounds)
    }

    @Test
    fun tracksPipWindowDragAndResizeAndClampsOffscreenEdges() {
        val draggedOffEdge = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(netflix, isInPipMode = true, bounds = WindowRect(-50, 1200, 480, 1500))
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.PIP, draggedOffEdge.mode)
        assertEquals(WindowRect(0, 1200, 480, 1500), draggedOffEdge.bounds)

        val resized = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(netflix, isInPipMode = true, bounds = WindowRect(300, 1700, 1120, 2450))
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.PIP, resized.mode)
        assertEquals(WindowRect(300, 1700, 1080, 2400), resized.bounds)
    }

    @Test
    fun returnsNoneWhenNoValidNetflixWindowExists() {
        val state = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(chrome, isInPipMode = false, bounds = WindowRect(0, 0, 1080, 2400)),
                AccessibilityWindowCandidate(netflix, isInPipMode = true, bounds = WindowRect(100, 100, 100, 200))
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.NONE, state.mode)
        assertNull(state.bounds)
    }

    @Test
    fun mediaSessionEvaluatorDetectsAdMetadataAndShortNonSeekableClips() {
        val evaluator = MediaSessionAdSignalEvaluator()

        val adMeta = evaluator.evaluate(
            MediaSessionSnapshot(
                packageName = netflix,
                isPlayingOrBuffering = true,
                canSeek = true,
                durationMs = 0L,
                title = "2本中1本目の広告を再生中です。残り20秒です",
                subtitle = null,
                notificationText = null
            )
        )
        assertTrue(adMeta.hasActiveNetflixPlayback)
        assertTrue(adMeta.isAdDetected)
        assertEquals(MatchReason.BADGE_TEXT, adMeta.reason)
        assertFalse(adMeta.indicatesContentResumed)

        val shortNonSeekable = evaluator.evaluate(
            MediaSessionSnapshot(
                packageName = netflix,
                isPlayingOrBuffering = true,
                canSeek = false,
                durationMs = 30_000L,
                title = "Sponsor",
                subtitle = null,
                notificationText = null
            )
        )
        assertTrue(shortNonSeekable.hasActiveNetflixPlayback)
        assertTrue(shortNonSeekable.isAdDetected)
        assertFalse(shortNonSeekable.indicatesContentResumed)
        assertEquals("MediaSession広告検知 (30秒)", shortNonSeekable.matchedSignal)
    }

    @Test
    fun mediaSessionEvaluatorIdentifiesContentResumeAndIgnoresOtherApps() {
        val evaluator = MediaSessionAdSignalEvaluator()

        val content = evaluator.evaluate(
            MediaSessionSnapshot(
                packageName = netflix,
                isPlayingOrBuffering = true,
                canSeek = true,
                durationMs = 2_400_000L,
                title = "Stranger Things",
                subtitle = "S4 E1",
                notificationText = "Stranger Things"
            )
        )
        assertTrue(content.hasActiveNetflixPlayback)
        assertFalse(content.isAdDetected)
        assertTrue(content.indicatesContentResumed)

        val otherApp = evaluator.evaluate(
            MediaSessionSnapshot(
                packageName = "com.spotify.music",
                isPlayingOrBuffering = true,
                canSeek = false,
                durationMs = 30_000L,
                title = "Ad",
                subtitle = null,
                notificationText = null
            )
        )
        assertFalse(otherApp.hasActiveNetflixPlayback)
        assertFalse(otherApp.isAdDetected)
        assertFalse(otherApp.indicatesContentResumed)
    }

    @Test
    fun parsesJapaneseEnglishAndClockAdCountdowns() {
        assertEquals(23_000L, AdCountdownParser.parseRemainingMs("2本中1本目の広告を再生中です。残り23秒です"))
        assertEquals(25_000L, AdCountdownParser.parseRemainingMs("残り 25 秒"))
        assertEquals(25_000L, AdCountdownParser.parseRemainingMs("25秒残り"))
        assertEquals(70_000L, AdCountdownParser.parseRemainingMs("残り1分10秒です"))
        assertEquals(15_000L, AdCountdownParser.parseRemainingMs("Playing ad 1 of 2. 15 seconds remaining"))
        assertEquals(25_000L, AdCountdownParser.parseRemainingMs("25s left"))
        assertEquals(75_000L, AdCountdownParser.parseRemainingMs("1m 15s remaining"))
        assertEquals(30_000L, AdCountdownParser.parseRemainingMs("広告・0:30"))
        assertEquals(25_000L, AdCountdownParser.parseRemainingMs("0:25"))
        assertEquals(90_000L, AdCountdownParser.parseRemainingMs("残り120秒です"))
        assertNull(AdCountdownParser.parseRemainingMs("広告 1/2"))
        assertNull(AdCountdownParser.parseRemainingMs("Stranger Things 42:15"))
        assertNull(AdCountdownParser.parseRemainingMs(null))
    }

    @Test
    fun shieldEventBufferRetainsLatestFiveEntriesNewestFirstAndClears() {
        val buf = ShieldEventBuffer(maxEntries = 5)
        assertEquals("EMPTY", buf.format("EMPTY"))

        for (i in 1..7) {
            buf.record("EVT_$i", "d$i", timestampLabel = "12:00:0$i")
        }

        val snap = buf.snapshot()
        assertEquals(5, snap.size)
        assertEquals("12:00:07 EVT_7(d7)", snap[0])
        assertEquals("12:00:03 EVT_3(d3)", snap[4])

        buf.clear()
        assertTrue(buf.snapshot().isEmpty())
        assertEquals("EMPTY", buf.format("EMPTY"))
    }

    @Test
    fun detectsPipWindowByIsInPipModeFlagRegardlessOfPackageOrTitle() {
        val pipRect = WindowRect(500, 1500, 1040, 1820)
        val state = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(
                    packageName = "com.google.android.apps.nexuslauncher",
                    isInPipMode = false,
                    bounds = WindowRect(0, 0, 1080, 2400)
                ),
                AccessibilityWindowCandidate(
                    packageName = "com.android.systemui",
                    isInPipMode = true,
                    bounds = pipRect,
                    title = null,
                    windowType = PipWindowClassifier.TYPE_SYSTEM_COMPAT
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.PIP, state.mode)
        assertEquals(pipRect, state.bounds)
    }

    @Test
    fun detectsPipWindowByJapaneseOrEnglishPipTitleAndIgnoresFullscreenTitle() {
        val pipRect = WindowRect(480, 1520, 1040, 1840)

        val jpPip = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(
                    packageName = "com.android.systemui",
                    isInPipMode = false,
                    bounds = pipRect,
                    title = "ピクチャー イン ピクチャー"
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.PIP, jpPip.mode)
        assertEquals(pipRect, jpPip.bounds)

        val enPip = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(
                    packageName = null,
                    isInPipMode = false,
                    bounds = pipRect,
                    title = "Picture-in-picture"
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.PIP, enPip.mode)
        assertEquals(pipRect, enPip.bounds)

        val shortPip = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(
                    packageName = null,
                    isInPipMode = false,
                    bounds = pipRect,
                    title = "PiP window"
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.PIP, shortPip.mode)
        assertEquals(pipRect, shortPip.bounds)

        // Fullscreen Chrome tab mentioning PiP must NOT trigger
        val fullscreenChrome = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(
                    packageName = chrome,
                    isInPipMode = false,
                    bounds = WindowRect(0, 0, 1080, 2400),
                    title = "Picture-in-picture guide"
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.NONE, fullscreenChrome.mode)
        assertNull(fullscreenChrome.bounds)
    }

    @Test
    fun detectsFloatingSmallRectFallbackOnlyWhenAllowedAndIgnoresSelfOverlayAndIme() {
        val floatingRect = WindowRect(420, 1480, 1020, 1820) // 600x340 = 204,000 (~7.8% of 1080x2400)
        val candidates = listOf(
            // Self black mask overlay must be excluded
            AccessibilityWindowCandidate(
                packageName = PipWindowClassifier.DEFAULT_SELF_PACKAGE,
                isInPipMode = false,
                bounds = WindowRect(400, 1400, 1040, 1900),
                windowType = PipWindowClassifier.TYPE_APPLICATION_COMPAT
            ),
            // Any accessibility overlay must be excluded
            AccessibilityWindowCandidate(
                packageName = null,
                isInPipMode = false,
                bounds = WindowRect(300, 1200, 900, 1700),
                windowType = PipWindowClassifier.TYPE_ACCESSIBILITY_OVERLAY_COMPAT
            ),
            // IME keyboard must be excluded
            AccessibilityWindowCandidate(
                packageName = "com.google.android.inputmethod.latin",
                isInPipMode = false,
                bounds = WindowRect(0, 1600, 1080, 2400),
                windowType = PipWindowClassifier.TYPE_INPUT_METHOD_COMPAT
            ),
            // Too small (< 150px) must be excluded
            AccessibilityWindowCandidate(
                packageName = "com.android.systemui",
                isInPipMode = false,
                bounds = WindowRect(0, 0, 1080, 90),
                windowType = PipWindowClassifier.TYPE_SYSTEM_COMPAT
            ),
            // Fullscreen launcher (> 55%) must be excluded
            AccessibilityWindowCandidate(
                packageName = "com.google.android.apps.nexuslauncher",
                isInPipMode = false,
                bounds = WindowRect(0, 0, 1080, 2400),
                windowType = PipWindowClassifier.TYPE_APPLICATION_COMPAT
            ),
            // Valid floating candidate
            AccessibilityWindowCandidate(
                packageName = "com.android.systemui",
                isInPipMode = false,
                bounds = floatingRect,
                windowType = PipWindowClassifier.TYPE_APPLICATION_COMPAT
            )
        )

        // Disabled fallback -> NONE
        val disabled = PipWindowClassifier.classify(
            candidates = candidates,
            screenWidth = 1080,
            screenHeight = 2400,
            allowFloatingFallback = false
        )
        assertEquals(NetflixWindowMode.NONE, disabled.mode)

        // Enabled fallback -> picks the valid floating rectangle
        val enabled = PipWindowClassifier.classify(
            candidates = candidates,
            screenWidth = 1080,
            screenHeight = 2400,
            allowFloatingFallback = true
        )
        assertEquals(NetflixWindowMode.PIP, enabled.mode)
        assertEquals(floatingRect, enabled.bounds)
    }

    @Test
    fun summarizesWindowsIntoCompactSingleLine() {
        val summary = PipWindowClassifier.summarizeWindows(
            candidates = listOf(
                AccessibilityWindowCandidate(
                    packageName = "com.google.android.apps.nexuslauncher",
                    isInPipMode = false,
                    bounds = WindowRect(0, 0, 1080, 2400),
                    title = "Home",
                    windowType = PipWindowClassifier.TYPE_APPLICATION_COMPAT
                ),
                AccessibilityWindowCandidate(
                    packageName = null,
                    isInPipMode = true,
                    bounds = WindowRect(500, 1500, 1040, 1820),
                    title = "ピクチャー イン ピクチャー",
                    windowType = PipWindowClassifier.TYPE_SYSTEM_COMPAT
                )
            ),
            maxLength = 120
        )
        assertTrue(summary.contains("nexuslauncher/Home/t1/p0[0,0-1080,2400]"))
        assertTrue(summary.contains("null/ピクチャー イン ピクチャー/t3/p1[500,1500-1040,1820]"))
        assertTrue(summary.length <= 120)
    }

    @Test
    fun detectsNullPackageVideoPlayerTitleAsFullscreenOrPip() {
        val pipRect = WindowRect(520, 1500, 1040, 1800)
        val jpPip = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(
                    packageName = "com.google.android.apps.nexuslauncher",
                    isInPipMode = false,
                    bounds = WindowRect(0, 0, 1080, 2400),
                    title = "ホーム"
                ),
                AccessibilityWindowCandidate(
                    packageName = null,
                    isInPipMode = false,
                    bounds = pipRect,
                    title = "ビデオプレーヤー"
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.PIP, jpPip.mode)
        assertEquals(pipRect, jpPip.bounds)

        val enPip = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(
                    packageName = null,
                    isInPipMode = false,
                    bounds = pipRect,
                    title = "Video player"
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(NetflixWindowMode.PIP, enPip.mode)
        assertEquals(pipRect, enPip.bounds)

        val fullscreen = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(
                    packageName = null,
                    isInPipMode = false,
                    bounds = WindowRect(11, 4, 2391, 1075),
                    title = "ビデオプレーヤー"
                )
            ),
            screenWidth = 2400,
            screenHeight = 1080
        )
        assertEquals(NetflixWindowMode.FULLSCREEN, fullscreen.mode)
        assertEquals(WindowRect(11, 4, 2391, 1075), fullscreen.bounds)
    }

    @Test
    fun preventsMisclampingLandscapeFullscreenWindowsDuringLandscapeToPortraitRotation() {
        // Exact real-device Pixel 7a log from v1.4.2 when rotating 2400x1080 -> 1080x2400:
        val rotatingCandidates = listOf(
            AccessibilityWindowCandidate(
                packageName = PipWindowClassifier.DEFAULT_SELF_PACKAGE,
                isInPipMode = false,
                bounds = WindowRect(0, 0, 2400, 1080),
                title = null,
                windowType = PipWindowClassifier.TYPE_ACCESSIBILITY_OVERLAY_COMPAT
            ),
            AccessibilityWindowCandidate(
                packageName = "com.android.systemui",
                isInPipMode = false,
                bounds = WindowRect(0, 0, 2400, 74),
                title = null,
                windowType = PipWindowClassifier.TYPE_SYSTEM_COMPAT
            ),
            AccessibilityWindowCandidate(
                packageName = null,
                isInPipMode = false,
                bounds = WindowRect(11, 4, 2391, 1075),
                title = "ビデオプレーヤー",
                windowType = PipWindowClassifier.TYPE_APPLICATION_COMPAT
            ),
            AccessibilityWindowCandidate(
                packageName = "com.google.android.apps.nexuslauncher",
                isInPipMode = false,
                bounds = WindowRect(0, 0, 2400, 1080),
                title = "ホーム",
                windowType = PipWindowClassifier.TYPE_APPLICATION_COMPAT
            )
        )

        // Must NOT misclamp to PIP(0,0,1080,1080)
        val duringRotation = PipWindowClassifier.classify(
            candidates = rotatingCandidates,
            screenWidth = 1080,
            screenHeight = 2400,
            allowFloatingFallback = true
        )
        assertEquals(NetflixWindowMode.FULLSCREEN, duringRotation.mode)
        assertEquals(WindowRect(11, 4, 2391, 1075), duringRotation.bounds)

        // Once rotation completes and PiP settles into a portrait small window -> switch cleanly to PIP
        val settledPipRect = WindowRect(500, 1500, 1040, 1820)
        val settled = PipWindowClassifier.classify(
            candidates = listOf(
                AccessibilityWindowCandidate(
                    packageName = "com.google.android.apps.nexuslauncher",
                    isInPipMode = false,
                    bounds = WindowRect(0, 0, 1080, 2400),
                    title = "ホーム",
                    windowType = PipWindowClassifier.TYPE_APPLICATION_COMPAT
                ),
                AccessibilityWindowCandidate(
                    packageName = null,
                    isInPipMode = false,
                    bounds = settledPipRect,
                    title = "ビデオプレーヤー",
                    windowType = PipWindowClassifier.TYPE_APPLICATION_COMPAT
                )
            ),
            screenWidth = 1080,
            screenHeight = 2400,
            allowFloatingFallback = true
        )
        assertEquals(NetflixWindowMode.PIP, settled.mode)
        assertEquals(settledPipRect, settled.bounds)
    }
}
