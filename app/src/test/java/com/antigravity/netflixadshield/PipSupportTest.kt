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
}
