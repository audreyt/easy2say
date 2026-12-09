package org.audreyt.v2s.android.core

/**
 * Speaker attribution for diarized captions: Sortformer output slots map to
 * stable display indices in order of first appearance, and caption ranges
 * resolve to their dominant speaker by segment overlap. Port of the pure
 * logic in Swift `LiveDiarizationEngine`.
 */
class SpeakerAttribution {
    companion object {
        /** Minimum overlap (seconds) before a speaker is considered. */
        const val MINIMUM_ATTRIBUTION_OVERLAP_SECONDS = 0.1
    }

    /** One speaker's speech interval on the capture-time axis. */
    data class SpeakerSegment(
        /** Model output slot, not the display index. */
        val slot: Int,
        val startSeconds: Double,
        val endSeconds: Double,
        val isTentative: Boolean,
    )

    private val slotDisplayOrder = mutableMapOf<Int, Int>()
    private var nextDisplayIndex = 0

    /** Display index (0 = first speaker heard) for a slot, assigning on sight. */
    fun displayIndexForSlot(slot: Int): Int =
        slotDisplayOrder.getOrPut(slot) { nextDisplayIndex++ }

    /**
     * Dominant speaker for a capture-time range as a display index. Prefers
     * finalized segments, falls back to tentative ones. Null when no segment
     * overlaps the range by at least [MINIMUM_ATTRIBUTION_OVERLAP_SECONDS].
     */
    fun dominantSpeakerIndex(
        segments: List<SpeakerSegment>,
        startSeconds: Double,
        endSeconds: Double,
    ): Int? {
        if (endSeconds <= startSeconds) return null
        val slot = dominantSlot(segments, startSeconds, endSeconds, tentative = false)
            ?: dominantSlot(segments, startSeconds, endSeconds, tentative = true)
            ?: return null
        return displayIndexForSlot(slot)
    }

    fun reset() {
        slotDisplayOrder.clear()
        nextDisplayIndex = 0
    }

    private fun dominantSlot(
        segments: List<SpeakerSegment>,
        startSeconds: Double,
        endSeconds: Double,
        tentative: Boolean,
    ): Int? {
        val overlapBySlot = mutableMapOf<Int, Double>()
        for (segment in segments) {
            if (segment.isTentative != tentative) continue
            val overlap = minOf(endSeconds, segment.endSeconds) - maxOf(startSeconds, segment.startSeconds)
            if (overlap >= MINIMUM_ATTRIBUTION_OVERLAP_SECONDS) {
                overlapBySlot[segment.slot] = (overlapBySlot[segment.slot] ?: 0.0) + overlap
            }
        }
        // Deterministic tie-break: the smaller slot wins.
        return overlapBySlot.entries
            .maxWithOrNull(compareBy({ it.value }, { -it.key }))
            ?.key
    }
}
