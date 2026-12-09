package org.audreyt.v2s.android.core

import org.audreyt.v2s.android.core.SpeakerAttribution.SpeakerSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeakerAttributionTest {
    @Test
    fun dominantSlotByOverlap() {
        val attribution = SpeakerAttribution()
        val segments = listOf(
            SpeakerSegment(slot = 2, startSeconds = 0.0, endSeconds = 2.0, isTentative = false),
            SpeakerSegment(slot = 0, startSeconds = 1.5, endSeconds = 4.0, isTentative = false),
        )
        // Range 1.0–2.0: slot 2 overlaps 1.0 s, slot 0 overlaps 0.5 s.
        assertEquals(0, attribution.dominantSpeakerIndex(segments, 1.0, 2.0))
        // Display indices assign in order of first appearance (slot 2 first).
        assertEquals(0, attribution.displayIndexForSlot(2))
        assertEquals(1, attribution.displayIndexForSlot(0))
    }

    @Test
    fun prefersFinalizedOverTentative() {
        val attribution = SpeakerAttribution()
        val segments = listOf(
            SpeakerSegment(slot = 0, startSeconds = 0.0, endSeconds = 5.0, isTentative = true),
            SpeakerSegment(slot = 1, startSeconds = 1.0, endSeconds = 1.5, isTentative = false),
        )
        assertEquals(0, attribution.dominantSpeakerIndex(segments, 1.0, 1.4))
        assertEquals(0, attribution.displayIndexForSlot(1))
        assertEquals(1, attribution.displayIndexForSlot(0))
    }

    @Test
    fun tentativeFallbackAndMinOverlapGate() {
        val attribution = SpeakerAttribution()
        val tentative = listOf(
            SpeakerSegment(slot = 3, startSeconds = 0.0, endSeconds = 5.0, isTentative = true),
        )
        assertEquals(0, attribution.dominantSpeakerIndex(tentative, 1.0, 2.0))
        // 0.05 s overlap is below the 0.1 s gate.
        assertNull(attribution.dominantSpeakerIndex(tentative, 1.0, 1.05))
        assertNull(attribution.dominantSpeakerIndex(emptyList(), 0.0, 1.0))
        assertNull(attribution.dominantSpeakerIndex(tentative, 2.0, 2.0))
    }

    @Test
    fun tieBreakPicksSmallerSlot() {
        val attribution = SpeakerAttribution()
        val segments = listOf(
            SpeakerSegment(slot = 1, startSeconds = 0.0, endSeconds = 1.0, isTentative = false),
            SpeakerSegment(slot = 0, startSeconds = 0.0, endSeconds = 1.0, isTentative = false),
        )
        attribution.dominantSpeakerIndex(segments, 0.0, 1.0)
        assertEquals(0, attribution.displayIndexForSlot(0))
    }

    @Test
    fun resetClearsOrder() {
        val attribution = SpeakerAttribution()
        assertEquals(0, attribution.displayIndexForSlot(5))
        attribution.reset()
        assertEquals(0, attribution.displayIndexForSlot(7))
    }
}
