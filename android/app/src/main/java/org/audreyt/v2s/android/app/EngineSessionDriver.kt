package org.audreyt.v2s.android.app

import org.audreyt.v2s.android.core.AnalyzerResultEvent
import org.audreyt.v2s.android.core.CaptionInput
import org.audreyt.v2s.android.core.CaptionLaneID
import org.audreyt.v2s.android.core.CaptionPaneConfig
import org.audreyt.v2s.android.core.CaptionSessionConfig
import org.audreyt.v2s.android.core.CaptionTiming
import org.audreyt.v2s.android.core.VADEdge
import org.audreyt.v2s.android.core.AnalyzerRun
import org.audreyt.v2s.android.spike.ConversationLane
import org.audreyt.v2s.android.spike.SpikeConfig
import org.audreyt.v2s.android.spike.SpikeMode
import org.audreyt.v2s.android.spike.SpokenResult

/**
 * Adapts Android `SpeechRecognizer` callbacks into engine [CaptionInput]s.
 *
 * Session mapping (mirrors the iOS drivers):
 * - Caption mode: one session, with an optional secondary English recognizer.
 * - Conversation mode: one caption session per side (Android *has* spoken
 *   language detection, so — unlike iOS — no dual transcribers are needed).
 *   Session A hears the primary language and targets the secondary; session B
 *   is the reverse. Panes then resolve so each half reads one language.
 *
 * Android's recognizer reports no word timing, so audio ranges are
 * synthesized from a monotonic session clock: each final consumes
 * [cursorMs, now]. Ranges only order utterances; the approximation is
 * documented, not hidden.
 */
class EngineSessionDriver(
    private val sink: (CaptionInput) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var primaryTag = ""
    private var secondaryTag = ""
    private var mode = SpikeMode.CAPTION
    private var sessionA = 0
    private var sessionB = 0
    private var nextSessionID = 1
    private var startMs = 0L
    private var cursorMs = 0
    private var started = false
    private var dualActive = false
    private enum class SecondaryTurn { IDLE, HEARING, ALREADY_COMMITTED }
    private var secondaryTurn = SecondaryTurn.IDLE

    val isStarted: Boolean get() = started

    /**
     * Speaker attribution for finals: (rangeStartMs, rangeEndMs) → display
     * index, or null when unattributed. The attributor must share the
     * driver's clock origin (session start); null disables speaker labels.
     */
    var speakerAttributor: ((startMs: Int, endMs: Int) -> Int?)? = null

    fun start(config: SpikeConfig, timing: CaptionTiming = CaptionTiming()) {
        stop()
        primaryTag = config.primaryLanguageTag
        secondaryTag = config.secondaryLanguageTag ?: config.primaryLanguageTag
        mode = config.mode
        dualActive = false
        sessionA = nextSessionID++
        sink(
            CaptionInput.SessionStarted(
                CaptionSessionConfig(
                    sessionID = sessionA,
                    primaryLanguageID = primaryTag,
                    targetLanguageID = secondaryTag,
                    translates = true,
                    timing = timing,
                )
            )
        )
        if (mode == SpikeMode.CONVERSATION) {
            sessionB = nextSessionID++
            sink(
                CaptionInput.SessionStarted(
                    CaptionSessionConfig(
                        sessionID = sessionB,
                        primaryLanguageID = secondaryTag,
                        targetLanguageID = primaryTag,
                        translates = true,
                        timing = timing,
                    )
                )
            )
        }
        startMs = nowMs()
        cursorMs = 0
        started = true
    }

    fun stop() {
        if (!started) return
        sink(CaptionInput.SessionStopped(sessionA))
        if (mode == SpikeMode.CONVERSATION) {
            sink(CaptionInput.SessionStopped(sessionB))
        }
        started = false
    }

    /**
     * Taigi session: Breeze-ASR-26 hears Taigi but emits Mandarin
     * characters, so the session hears `zh-Hant` (exactly like iOS) while
     * the UI labels the source 台語（華文轉寫）.
     */
    fun startTaigiSession(targetLanguageID: String, timing: CaptionTiming = CaptionTiming()) {
        stop()
        primaryTag = TAIGI_HEARD_LANGUAGE_ID
        secondaryTag = targetLanguageID
        mode = SpikeMode.CAPTION
        dualActive = false
        sessionA = nextSessionID++
        sink(
            CaptionInput.SessionStarted(
                CaptionSessionConfig(
                    sessionID = sessionA,
                    primaryLanguageID = primaryTag,
                    targetLanguageID = secondaryTag,
                    translates = true,
                    timing = timing,
                )
            )
        )
        startMs = nowMs()
        cursorMs = 0
        started = true
    }

    /** A transcribed Taigi segment lands as a final `zh-Hant` row. */
    fun onTaigiFinal(text: String) {
        if (!started || text.isBlank()) return
        emitFinal(sessionA, TAIGI_HEARD_LANGUAGE_ID, text, confidence = null)
    }

    /**
     * Dual-lane caption session (zh→en): the primary recognizer feeds the
     * primary lane via [onPartial]/[onFinal], the English recognizer feeds
     * the secondary lane below, and the dual composer routes by script.
     */
    fun startDualCaption(
        primary: String,
        secondary: String,
        targetLanguageID: String,
        timing: CaptionTiming = CaptionTiming(),
    ) {
        stop()
        primaryTag = primary
        secondaryTag = secondary
        mode = SpikeMode.CAPTION
        dualActive = true
        secondaryTurn = SecondaryTurn.IDLE
        sessionA = nextSessionID++
        sink(
            CaptionInput.SessionStarted(
                CaptionSessionConfig(
                    sessionID = sessionA,
                    primaryLanguageID = primaryTag,
                    secondaryLanguageID = secondaryTag,
                    targetLanguageID = targetLanguageID,
                    translates = true,
                    timing = timing,
                )
            )
        )
        startMs = nowMs()
        cursorMs = 0
        started = true
    }

    fun onSecondaryOnset() {
        if (started && dualActive) secondaryTurn = SecondaryTurn.HEARING
    }

    fun onSecondaryPartial(text: String, confidence: Float?) {
        if (!started || !dualActive) return
        if (secondaryTurn == SecondaryTurn.ALREADY_COMMITTED) return
        secondaryTurn = SecondaryTurn.HEARING
        if (confidence != null && confidence < 0.6f) return
        emitVolatile(sessionA, secondaryTag, text, confidence)
    }

    fun onSecondaryFinal(text: String, confidence: Float?) {
        if (!started || !dualActive) return
        val consumed = secondaryTurn == SecondaryTurn.ALREADY_COMMITTED
        secondaryTurn = SecondaryTurn.IDLE
        if (consumed) return
        emitFinal(sessionA, secondaryTag, text, confidence)
    }

    fun abandonPrimary() {
        if (started && dualActive) sink(CaptionInput.LaneAbandoned(CaptionLaneID(sessionA, primaryTag)))
    }

    fun abandonSecondary() {
        if (!started || !dualActive) return
        secondaryTurn = SecondaryTurn.IDLE
        sink(CaptionInput.LaneAbandoned(CaptionLaneID(sessionA, secondaryTag)))
    }

    fun disableSecondary() {
        abandonSecondary()
        dualActive = false
    }

    /** Pane config whose original half always reads the primary language. */
    fun paneConfig(showsOriginal: Boolean = true, showsTranslated: Boolean = true) =
        CaptionPaneConfig(
            originalLanguageID = primaryTag,
            showsOriginal = showsOriginal,
            showsTranslated = showsTranslated,
        )

    fun onPartial(result: SpokenResult) {
        val routed = route(result) ?: return
        emitVolatile(routed.sessionID, routed.languageTag, result.text, result.confidence)
    }

    private fun emitVolatile(sessionID: Int, languageTag: String, text: String, confidence: Float?) {
        sink(
            CaptionInput.Result(
                sessionID,
                AnalyzerResultEvent(
                    lane = CaptionLaneID(sessionID, languageTag),
                    isFinal = false,
                    rangeStartMs = cursorMs,
                    rangeDurationMs = 0,
                    text = text,
                    runs = confidence?.let { listOf(AnalyzerRun(text, confidence = it.toDouble())) }
                        .orEmpty(),
                    audioFedMs = audioNowMs(),
                ),
            )
        )
    }

    fun onFinal(result: SpokenResult) {
        val routed = route(result) ?: return
        // Both recognizers can cover the same segment. Consume the pending
        // secondary callback, never compare the words of successive turns.
        if (dualActive && secondaryTurn == SecondaryTurn.HEARING) {
            secondaryTurn = SecondaryTurn.ALREADY_COMMITTED
        }
        emitFinal(routed.sessionID, routed.languageTag, result.text, result.confidence)
    }

    private fun emitFinal(sessionID: Int, languageTag: String, text: String, confidence: Float?) {
        val observed = audioNowMs()
        // Ranges must advance: two finals inside one millisecond still order.
        val end = maxOf(observed, cursorMs + 1)
        val speakerIndex = try {
            speakerAttributor?.invoke(cursorMs, end)
        } catch (_: Exception) {
            null // Attribution must never break transcription.
        }
        sink(
            CaptionInput.Result(
                sessionID,
                AnalyzerResultEvent(
                    lane = CaptionLaneID(sessionID, languageTag),
                    isFinal = true,
                    rangeStartMs = cursorMs,
                    rangeDurationMs = end - cursorMs,
                    finalizationMs = end,
                    text = text,
                    runs = confidence?.let { listOf(AnalyzerRun(text, confidence = it.toDouble())) }
                        .orEmpty(),
                    audioFedMs = observed,
                    speakerIndex = speakerIndex,
                ),
            )
        )
        cursorMs = end
    }

    fun onSpeechEdge(edge: VADEdge) {
        if (!started) return
        val audioMs = audioNowMs()
        sink(CaptionInput.Vad(sessionA, edge, audioMs))
        if (mode == SpikeMode.CONVERSATION) {
            sink(CaptionInput.Vad(sessionB, edge, audioMs))
        }
    }

    private data class Routed(val sessionID: Int, val languageTag: String)

    private fun route(result: SpokenResult): Routed? {
        if (!started) return null
        if (mode == SpikeMode.CAPTION) {
            return Routed(sessionA, primaryTag)
        }
        return when (result.lane) {
            ConversationLane.PRIMARY -> Routed(sessionA, primaryTag)
            ConversationLane.SECONDARY -> Routed(sessionB, secondaryTag)
            // Low-confidence utterances are never guessed into either lane.
            ConversationLane.UNKNOWN -> null
        }
    }

    private fun audioNowMs(): Int = (nowMs() - startMs).toInt()

    companion object {
        /** Heard-language ID for Taigi sessions (Mandarin-character output). */
        const val TAIGI_HEARD_LANGUAGE_ID = "zh-Hant"
    }
}
