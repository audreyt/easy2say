package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptionLaneStateTest {
    private fun event(
        text: String,
        isFinal: Boolean = false,
        rangeStartMs: Int = 0,
        rangeDurationMs: Int = 0,
        finalizationMs: Int? = null,
        audioFedMs: Int = 1000,
        runs: List<AnalyzerRun> = emptyList(),
    ) = AnalyzerResultEvent(
        lane = CaptionLaneID(1, "en"),
        isFinal = isFinal,
        rangeStartMs = rangeStartMs,
        rangeDurationMs = rangeDurationMs,
        finalizationMs = finalizationMs,
        text = text,
        runs = runs,
        audioFedMs = audioFedMs,
    )

    @Test
    fun volatileReplacesAndFinalsAccumulateInAudioOrder() {
        val lane = CaptionLaneState()
        lane.apply(event("hello"))
        assertEquals("hello", lane.text)
        lane.apply(event("hello world"))
        assertEquals("hello world", lane.text)
        lane.apply(event("hello world. ", isFinal = true, rangeStartMs = 0, rangeDurationMs = 900))
        lane.apply(event("Second.", isFinal = true, rangeStartMs = 900, rangeDurationMs = 400))
        assertEquals("hello world. Second.", lane.text)
        assertEquals(2, lane.finals.size)
    }

    @Test
    fun finalClearsOverlappingVolatile() {
        val lane = CaptionLaneState()
        lane.apply(event("partial", rangeStartMs = 500))
        lane.apply(
            event("done. ", isFinal = true, rangeStartMs = 0, rangeDurationMs = 900, audioFedMs = 900)
        )
        assertEquals("done. ", lane.text)
        assertNull(lane.volatileRangeStartMs)
    }

    @Test
    fun staleVolatileIsDropped() {
        val lane = CaptionLaneState()
        lane.apply(
            event("done. ", isFinal = true, rangeStartMs = 0, rangeDurationMs = 900, audioFedMs = 900)
        )
        // Behind the finalization frontier: ignored.
        lane.apply(event("stale", rangeStartMs = 0, audioFedMs = 950))
        assertEquals("done. ", lane.text)
    }

    @Test
    fun arrivalsStampOnlyNewTail() {
        val lane = CaptionLaneState()
        lane.apply(event("ab", audioFedMs = 100))
        lane.apply(event("abc", audioFedMs = 200))
        assertEquals(listOf(100, 100, 200), lane.arrivalMs)
    }

    @Test
    fun dropLeadingFinalsForgetsCharacters() {
        val lane = CaptionLaneState()
        lane.apply(event("one. ", isFinal = true, rangeStartMs = 0, rangeDurationMs = 100, audioFedMs = 100))
        lane.apply(event("two. ", isFinal = true, rangeStartMs = 100, rangeDurationMs = 100, audioFedMs = 200))
        lane.dropLeadingFinals(1)
        assertEquals("two. ", lane.text)
        assertEquals(1, lane.finals.size)
        assertEquals(GraphemeString.of("two. ").length, lane.arrivalMs.size)
    }

    @Test
    fun meanConfidence() {
        val lane = CaptionLaneState()
        lane.apply(
            event(
                "hi",
                isFinal = true,
                runs = listOf(
                    AnalyzerRun("h", confidence = 0.5),
                    AnalyzerRun("i", confidence = 0.9),
                    AnalyzerRun("!", confidence = null),
                ),
            )
        )
        assertEquals(0.7, lane.meanConfidenceOfFinal(0)!!, 1e-9)
    }
}
