package org.audreyt.v2s.android.core

/** Stable identity for one recognizer lane within a capture session. */
data class CaptionLaneID(val sessionID: Int, val languageID: String)

/** One attributed run of a recognizer result (word timing plus confidence). */
data class AnalyzerRun(
    val text: String,
    val startMs: Int? = null,
    val durationMs: Int? = null,
    val confidence: Double? = null,
)

/**
 * One recognizer result, backend-neutral. `text` is raw and untrimmed; the
 * analyzer's audio range decides which utterance it belongs to.
 */
data class AnalyzerResultEvent(
    val lane: CaptionLaneID,
    val isFinal: Boolean,
    val rangeStartMs: Int,
    val rangeDurationMs: Int,
    val finalizationMs: Int? = null,
    val text: String = "",
    val runs: List<AnalyzerRun> = emptyList(),
    /** Analyzer audio position when the result was observed. */
    val audioFedMs: Int = 0,
    /** Filled by the session for finals when diarization attributes it. */
    val speakerIndex: Int? = null,
) {
    val rangeEndMs: Int get() = rangeStartMs + rangeDurationMs
}

enum class VADEdge {
    ONSET, OFFSET
}

/**
 * What a live transcription session emits on its ordered presentation queue.
 * All timestamps are on the session audio clock: milliseconds of processed
 * audio since the session's first buffer.
 */
sealed interface CaptionSessionEvent {
    data class Result(val event: AnalyzerResultEvent) : CaptionSessionEvent
    data class Vad(val edge: VADEdge, val audioMs: Int) : CaptionSessionEvent
}
