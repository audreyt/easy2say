package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionComposerTest {
    private val config = ComposerConfig(primaryLanguageID = "en")

    private fun lane(vararg events: AnalyzerResultEvent): CaptionLaneState {
        val lane = CaptionLaneState()
        events.forEach(lane::apply)
        return lane
    }

    private fun event(
        text: String,
        isFinal: Boolean = false,
        rangeStartMs: Int = 0,
        rangeDurationMs: Int = 0,
        finalizationMs: Int? = null,
        audioFedMs: Int = 1000,
        runs: List<AnalyzerRun> = emptyList(),
        languageID: String = "en",
    ) = AnalyzerResultEvent(
        lane = CaptionLaneID(1, languageID),
        isFinal = isFinal,
        rangeStartMs = rangeStartMs,
        rangeDurationMs = rangeDurationMs,
        finalizationMs = finalizationMs,
        text = text,
        runs = runs,
        audioFedMs = audioFedMs,
    )

    @Test
    fun volatileFormsOneLiveRow() {
        val rows = CaptionComposer.compose(lane(event("hello world")), null, config)
        assertEquals(1, rows.size)
        assertEquals("hello world", rows[0].text)
        assertFalse(rows[0].isFinal)
        assertFalse(rows[0].isTerminated)
        // Settled prefix ends before the trailing partial token.
        assertEquals(5, rows[0].stableLength)
    }

    @Test
    fun finalBoundariesSplitRows() {
        val rows = CaptionComposer.compose(
            lane(
                event("One. ", isFinal = true, rangeStartMs = 0, rangeDurationMs = 500),
                event("Two.", isFinal = true, rangeStartMs = 500, rangeDurationMs = 500),
            ),
            null,
            config,
        )
        assertEquals(listOf("One.", "Two."), rows.map { it.text })
        assertTrue(rows.all { it.isFinal })
        assertTrue(rows.all { it.isTerminated })
    }

    @Test
    fun abbreviationsDoNotSplit() {
        val rows = CaptionComposer.compose(
            lane(event("Mr. Smith went home", audioFedMs = 1000)),
            null,
            config,
        )
        assertEquals(1, rows.size)
        assertEquals("Mr. Smith went home", rows[0].text)
    }

    @Test
    fun cjkLiveRowKeepsAllButLastCharStable() {
        val rows = CaptionComposer.compose(
            lane(event("你好世界", audioFedMs = 1000)),
            null,
            ComposerConfig(primaryLanguageID = "zh-Hant"),
        )
        assertEquals(1, rows.size)
        assertEquals(3, rows[0].stableLength)
    }

    @Test
    fun punctuationOnlyFragmentsMerge() {
        val rows = CaptionComposer.compose(
            lane(event("Hello. ...", audioFedMs = 1000)),
            null,
            config,
        )
        assertEquals(1, rows.size)
        assertEquals("Hello. ...", rows[0].text)
    }

    @Test
    fun ellipsisDoesNotSplit() {
        val rows = CaptionComposer.compose(
            lane(event("...Hello", audioFedMs = 1000)),
            null,
            config,
        )
        assertEquals(1, rows.size)
        assertEquals("...Hello", rows[0].text)
    }

    @Test
    fun dualLaneReplacesLatinSpanWithSecondaryEnglish() {
        val primary = lane(
            // Han … long Latin span … Han.
            event("今天我們來 thoroughly test the new feature 好嗎", audioFedMs = 500)
        )
        val secondary = lane(
            event(
                "Today we thoroughly test the new feature.",
                isFinal = true,
                rangeStartMs = 100,
                rangeDurationMs = 400,
                audioFedMs = 500,
                runs = listOf(
                    AnalyzerRun("Today we thoroughly ", startMs = 100, durationMs = 200, confidence = 0.9),
                    AnalyzerRun("test the new feature.", startMs = 300, durationMs = 200, confidence = 0.9),
                ),
                languageID = "en",
            )
        )
        val rows = CaptionComposer.compose(
            primary, secondary,
            ComposerConfig(primaryLanguageID = "zh-Hant", secondaryLanguageID = "en"),
        )
        val english = rows.filter { it.languageID == "en" }
        assertEquals(1, english.size)
        assertEquals("Today we thoroughly test the new feature.", english[0].text)
        assertTrue(rows.any { it.languageID == "zh-Hant" })
    }

    @Test
    fun dualLaneFallsBackToPrimaryLatinWithoutCoverage() {
        val primary = lane(event("今天我們來 thoroughly test the feature", audioFedMs = 500))
        val rows = CaptionComposer.compose(
            primary, CaptionLaneState(),
            ComposerConfig(primaryLanguageID = "zh-Hant", secondaryLanguageID = "en"),
        )
        // No secondary coverage: the Latin span keeps primary text with the
        // secondary language ID.
        assertTrue(rows.any { it.languageID == "en" && "thoroughly" in it.text })
    }

    @Test
    fun dualLaneKeepsEnglishOnlyFinalWithoutPrimaryLatin() {
        val secondary = lane(
            event(
                "The secondary lane survives.",
                isFinal = true,
                rangeStartMs = 100,
                rangeDurationMs = 400,
                audioFedMs = 500,
                runs = listOf(AnalyzerRun("The secondary lane survives.", confidence = 0.9)),
                languageID = "en",
            )
        )
        val rows = CaptionComposer.compose(
            CaptionLaneState(), secondary,
            ComposerConfig(primaryLanguageID = "zh-Hant", secondaryLanguageID = "en"),
        )
        assertEquals(listOf("The secondary lane survives."), rows.map { it.text })
        assertTrue(rows.single().isFinal)
    }

    @Test
    fun dualLaneShowsEnglishOnlyVolatileWithoutPrimaryLatin() {
        val secondary = lane(event("English still arriving", audioFedMs = 500))
        val rows = CaptionComposer.compose(
            CaptionLaneState(), secondary,
            ComposerConfig(primaryLanguageID = "zh-Hant", secondaryLanguageID = "en"),
        )
        assertEquals(listOf("English still arriving"), rows.map { it.text })
        assertFalse(rows.single().isFinal)
    }

    @Test
    fun shortInlineLatinStaysInHanRow() {
        val primary = lane(event("我們來做一個 demo 好嗎", audioFedMs = 500))
        val rows = CaptionComposer.compose(
            primary, CaptionLaneState(),
            ComposerConfig(primaryLanguageID = "zh-Hant", secondaryLanguageID = "en"),
        )
        assertTrue(rows.none { it.languageID == "en" })
    }
}
