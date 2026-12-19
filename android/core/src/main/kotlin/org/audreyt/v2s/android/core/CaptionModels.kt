package org.audreyt.v2s.android.core

/** Per-session pacing knobs, mapped from the user's subtitle mode. */
data class CaptionTiming(
    /** Minimum wall gap between draft translation requests on a live row. */
    val draftSpacingMs: Double = 1_000.0,
    /** Idle wall time without new characters after which the live row seals. */
    val idleSealMs: Double = 1_500.0,
    /** Wall time after a VAD offset before a terminated last row seals. */
    val vadSealMs: Double = 500.0,
    /** False disables draft translation requests entirely (finals only). */
    val showsDraftTranslations: Boolean = true,
)

data class CaptionSessionConfig(
    val sessionID: Int,
    val primaryLanguageID: String,
    val secondaryLanguageID: String = "",
    val targetLanguageID: String = "",
    val translates: Boolean = false,
    val timing: CaptionTiming = CaptionTiming(),
)

sealed interface CaptionInput {
    data class SessionStarted(val config: CaptionSessionConfig) : CaptionInput
    data class Result(val sessionID: Int, val event: AnalyzerResultEvent) : CaptionInput
    /** A dual recognizer finished a segment without a usable final. */
    data class LaneAbandoned(val lane: CaptionLaneID) : CaptionInput
    data class Vad(val sessionID: Int, val edge: VADEdge, val audioMs: Int) : CaptionInput
    data class TranslationCompleted(val requestID: Int, val text: String?) : CaptionInput
    data object Tick : CaptionInput
    data class SessionStopped(val sessionID: Int) : CaptionInput
    data object Reset : CaptionInput
}

data class CaptionRowID(val sessionID: Int, val ordinal: Int)

data class CaptionTranslationRequest(
    val id: Int,
    val rowID: CaptionRowID,
    val text: String,
    val sourceLanguageID: String,
    val targetLanguageID: String,
    val isDraft: Boolean,
)

sealed interface CaptionEffect {
    data class Translate(val request: CaptionTranslationRequest) : CaptionEffect
}

data class CaptionRow(
    val id: CaptionRowID,
    /** Heard language. */
    val languageID: String,
    /** Translation target ("" when the session does not translate). */
    val targetLanguageID: String,
    val text: String,
    val stableLength: Int,
    val isSealed: Boolean,
    val isFinal: Boolean,
    /** What to display ("" if none yet). */
    val translation: String,
    /**
     * True when `translation` was made for other text than `text` or came
     * from a draft request.
     */
    val translationIsDraft: Boolean,
    val speakerIndex: Int?,
    /** Wall time the row first appeared — document order key. */
    val createdMs: Double,
)

data class CaptionDocument(val rows: List<CaptionRow>, val revision: Int)
