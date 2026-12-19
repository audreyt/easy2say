package org.audreyt.v2s.android.core

/**
 * Rolling state of one recognizer lane: analyzer finals plus the current
 * volatile hypothesis. Displayed text is `finals` concatenated in audio order
 * followed by the volatile tail; the lane never edits either.
 * Port of Swift `CaptionLaneState`.
 */
class CaptionLaneState {
    data class FinalizedSegment(
        val rangeStartMs: Int,
        val rangeDurationMs: Int,
        val text: String,
        val runs: List<AnalyzerRun> = emptyList(),
        val speakerIndex: Int? = null,
    ) {
        val rangeEndMs: Int get() = rangeStartMs + rangeDurationMs
    }

    val finals: MutableList<FinalizedSegment> = mutableListOf()
    var volatileText: String = ""
        private set
    var volatileRangeStartMs: Int? = null
        private set
    var finalizedThroughMs: Int = 0
        private set

    /**
     * `audioFedMs` at which each character of `text` first appeared,
     * parallel to the grapheme clusters of `text`.
     */
    val arrivalMs: MutableList<Int> = mutableListOf()
    private var previousCharacters: List<String> = emptyList()

    /** Finals in audio order followed by the volatile tail, raw. */
    val text: String get() = finals.joinToString("") { it.text } + volatileText

    /** Character count of the finals part of `text`. */
    val finalCharacterCount: Int get() = finals.sumOf { GraphemeString.of(it.text).length }

    fun apply(event: AnalyzerResultEvent) {
        if (event.isFinal) {
            val segment = FinalizedSegment(
                rangeStartMs = event.rangeStartMs,
                rangeDurationMs = event.rangeDurationMs,
                text = event.text,
                runs = event.runs,
                speakerIndex = event.speakerIndex,
            )
            val index = finals.indexOfFirst { it.rangeStartMs == event.rangeStartMs }
            if (index >= 0) {
                finals[index] = segment
            } else {
                finals.add(segment)
                finals.sortBy { it.rangeStartMs }
            }
            val volatileStart = volatileRangeStartMs
            if (volatileStart != null && volatileStart < segment.rangeEndMs) {
                volatileText = ""
                volatileRangeStartMs = null
            }
            finalizedThroughMs = maxOf(
                finalizedThroughMs,
                event.finalizationMs ?: segment.rangeEndMs,
            )
        } else {
            // A volatile behind the finalization frontier is stale.
            if (event.rangeStartMs < finalizedThroughMs - 50) return
            volatileText = event.text
            volatileRangeStartMs = event.rangeStartMs
        }
        stampArrivals(event.audioFedMs)
    }

    fun discardVolatile() {
        if (volatileRangeStartMs == null) return
        volatileText = ""
        volatileRangeStartMs = null
        stampArrivals(0)
    }

    /** Mean of the non-null run confidences of one final, null when unannotated. */
    fun meanConfidenceOfFinal(index: Int): Double? {
        var total = 0.0
        var count = 0
        for (run in finals[index].runs) {
            val confidence = run.confidence
            if (confidence != null) {
                total += confidence
                count += 1
            }
        }
        return if (count > 0) total / count else null
    }

    /**
     * Removes the first `count` finals and their characters/arrival stamps
     * from the lane. Later finals, the volatile tail, and
     * `finalizedThroughMs` are untouched; used by core freezing so a long
     * session does not recompose an ever-growing transcript.
     */
    fun dropLeadingFinals(count: Int) {
        val dropped = minOf(count, finals.size)
        if (dropped <= 0) return
        val characters = finals.take(dropped).sumOf { GraphemeString.of(it.text).length }
        finals.subList(0, dropped).clear()
        arrivalMs.subList(0, minOf(characters, arrivalMs.size)).clear()
        val previous = previousCharacters.toMutableList()
        previous.subList(0, minOf(characters, previous.size)).clear()
        previousCharacters = previous
    }

    /**
     * Characters that survived the last apply keep their arrival stamp;
     * everything after the common prefix is stamped with this event's
     * `audioFedMs`. Volatile is append-only, so only the tail re-stamps.
     */
    private fun stampArrivals(audioFedMs: Int) {
        val newCharacters = GraphemeString.of(text).chars
        var common = 0
        while (common < previousCharacters.size &&
            common < newCharacters.size &&
            previousCharacters[common] == newCharacters[common]
        ) {
            common += 1
        }
        arrivalMs.subList(common, arrivalMs.size).clear()
        while (arrivalMs.size < newCharacters.size) {
            arrivalMs.add(audioFedMs)
        }
        previousCharacters = newCharacters
    }
}
