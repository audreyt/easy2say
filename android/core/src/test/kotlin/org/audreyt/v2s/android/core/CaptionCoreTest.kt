package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionCoreTest {
    private fun config(translates: Boolean = true) = CaptionSessionConfig(
        sessionID = 1,
        primaryLanguageID = "en",
        targetLanguageID = "zh-Hant",
        translates = translates,
    )

    private fun event(
        text: String,
        isFinal: Boolean = false,
        rangeStartMs: Int = 0,
        rangeDurationMs: Int = 0,
        finalizationMs: Int? = null,
        audioFedMs: Int = 1000,
        languageID: String = "en",
    ) = AnalyzerResultEvent(
        lane = CaptionLaneID(1, languageID),
        isFinal = isFinal,
        rangeStartMs = rangeStartMs,
        rangeDurationMs = rangeDurationMs,
        finalizationMs = finalizationMs,
        text = text,
        audioFedMs = audioFedMs,
    )

    private fun translateRequests(effects: List<CaptionEffect>): List<CaptionTranslationRequest> =
        effects.mapNotNull { (it as? CaptionEffect.Translate)?.request }

    @Test
    fun liveRowRequestsDraftTranslation() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config()), nowMs = 0.0)
        val effects = core.apply(CaptionInput.Result(1, event("hello world")), nowMs = 1000.0)
        val rows = core.document.rows
        assertEquals(1, rows.size)
        assertEquals("hello world", rows[0].text)
        assertFalse(rows[0].isSealed)
        val requests = translateRequests(effects)
        assertEquals(1, requests.size)
        assertTrue(requests[0].isDraft)
        assertEquals("hello world", requests[0].text)
        assertEquals("zh-Hant", requests[0].targetLanguageID)
    }

    @Test
    fun finalRowSealsAndRequestsFinalOnce() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config()), nowMs = 0.0)
        val effects = core.apply(
            CaptionInput.Result(
                1,
                event("Hello world.", isFinal = true, rangeStartMs = 0, rangeDurationMs = 900, audioFedMs = 900)
            ),
            nowMs = 1000.0,
        )
        val row = core.document.rows.single()
        assertTrue(row.isFinal)
        assertTrue(row.isSealed)
        val requests = translateRequests(effects)
        assertEquals(1, requests.size)
        assertFalse(requests[0].isDraft)

        // Completion populates the row and caches; no further requests.
        val second = core.apply(
            CaptionInput.TranslationCompleted(requests[0].id, "你好，世界。"),
            nowMs = 1100.0,
        )
        assertTrue(translateRequests(second).isEmpty())
        val updated = core.document.rows.single()
        assertEquals("你好，世界。", updated.translation)
        assertFalse(updated.translationIsDraft)
    }

    @Test
    fun draftCompletionShowsAsDraftThenFinalReplaces() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config()), nowMs = 0.0)
        val effects = core.apply(CaptionInput.Result(1, event("hello world")), nowMs = 1000.0)
        val draft = translateRequests(effects).single()
        core.apply(CaptionInput.TranslationCompleted(draft.id, "哈囉"), nowMs = 1100.0)
        val live = core.document.rows.single()
        assertEquals("哈囉", live.translation)
        assertTrue(live.translationIsDraft)

        val finals = core.apply(
            CaptionInput.Result(
                1,
                event(
                    "hello world.",
                    isFinal = true,
                    rangeStartMs = 0,
                    rangeDurationMs = 900,
                    audioFedMs = 1200,
                )
            ),
            nowMs = 1300.0,
        )
        val final = translateRequests(finals).single()
        assertFalse(final.isDraft)
        core.apply(CaptionInput.TranslationCompleted(final.id, "哈囉，世界。"), nowMs = 1400.0)
        val done = core.document.rows.single()
        assertEquals("哈囉，世界。", done.translation)
        assertFalse(done.translationIsDraft)
    }

    @Test
    fun draftSpacingGatesRepeatRequests() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config()), nowMs = 0.0)
        val first = core.apply(CaptionInput.Result(1, event("hello world")), nowMs = 1000.0)
        assertEquals(1, translateRequests(first).size)
        // Draft still in flight: no second request.
        val second = core.apply(CaptionInput.Result(1, event("hello world again")), nowMs = 1200.0)
        assertTrue(translateRequests(second).isEmpty())
        // After completion but inside the spacing window: still gated, with a wake.
        core.apply(CaptionInput.TranslationCompleted(1, "x"), nowMs = 1300.0)
        val third = core.apply(CaptionInput.Result(1, event("hello world again please")), nowMs = 1500.0)
        assertTrue(translateRequests(third).isEmpty())
        assertEquals(2000.0, core.nextWakeMs!!, 1e-9)
        // Past the window: a new draft goes out.
        val fourth = core.apply(CaptionInput.Result(1, event("hello world again please sir")), nowMs = 2100.0)
        assertEquals(1, translateRequests(fourth).size)
    }

    @Test
    fun idleSealFiresOnTick() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config()), nowMs = 0.0)
        core.apply(CaptionInput.Result(1, event("hello world")), nowMs = 1000.0)
        assertEquals(2500.0, core.nextWakeMs!!, 1e-9)
        assertFalse(core.document.rows.single().isSealed)
        core.apply(CaptionInput.Tick, nowMs = 2600.0)
        assertTrue(core.document.rows.single().isSealed)
    }

    @Test
    fun vadOffsetSealsTerminatedRow() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config()), nowMs = 0.0)
        core.apply(CaptionInput.Result(1, event("hello.", audioFedMs = 1000)), nowMs = 1000.0)
        // Unterminated VAD window: not yet sealed.
        assertFalse(core.document.rows.single().isSealed)
        core.apply(CaptionInput.Vad(1, VADEdge.OFFSET, audioMs = 1000), nowMs = 1100.0)
        val effects = core.apply(CaptionInput.Tick, nowMs = 1700.0)
        assertTrue(core.document.rows.single().isSealed)
        // The sealed row requests its final translation.
        assertEquals(1, translateRequests(effects).filter { !it.isDraft }.size)
    }

    @Test
    fun failedFinalRetriesOnce() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config()), nowMs = 0.0)
        val effects = core.apply(
            CaptionInput.Result(
                1,
                event("Hi.", isFinal = true, rangeStartMs = 0, rangeDurationMs = 100, audioFedMs = 100)
            ),
            nowMs = 1000.0,
        )
        val id = translateRequests(effects).single().id
        core.apply(CaptionInput.TranslationCompleted(id, null), nowMs = 1100.0)
        val retry = core.apply(CaptionInput.Tick, nowMs = 3200.0)
        assertEquals(1, translateRequests(retry).size)
        core.apply(CaptionInput.TranslationCompleted(translateRequests(retry).single().id, null), nowMs = 3300.0)
        val exhausted = core.apply(CaptionInput.Tick, nowMs = 6000.0)
        assertTrue(translateRequests(exhausted).isEmpty())
    }

    @Test
    fun unknownLaneIsIgnored() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config()), nowMs = 0.0)
        core.apply(CaptionInput.Result(1, event("bonjour", languageID = "fr")), nowMs = 1000.0)
        assertTrue(core.document.rows.isEmpty())
    }

    @Test
    fun sessionStoppedSealsAndFinalizes() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config()), nowMs = 0.0)
        core.apply(CaptionInput.Result(1, event("trailing words")), nowMs = 1000.0)
        core.apply(CaptionInput.SessionStopped(1), nowMs = 1100.0)
        val row = core.document.rows.single()
        assertTrue(row.isSealed)
        assertTrue(row.isFinal)
    }

    @Test
    fun resetClearsEverything() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config()), nowMs = 0.0)
        core.apply(CaptionInput.Result(1, event("hello world")), nowMs = 1000.0)
        val revision = core.document.revision
        val effects = core.apply(CaptionInput.Reset, nowMs = 1100.0)
        assertTrue(effects.isEmpty())
        assertTrue(core.document.rows.isEmpty())
        assertEquals(revision + 1, core.document.revision)
    }

    @Test
    fun rowCapDropsOldest() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config(translates = false)), nowMs = 0.0)
        // 401 single-word finals; freezing keeps the recompose cheap.
        for (i in 0 until 401) {
            core.apply(
                CaptionInput.Result(
                    1,
                    event(
                        "w$i. ",
                        isFinal = true,
                        rangeStartMs = i * 100,
                        rangeDurationMs = 100,
                        audioFedMs = i * 100 + 100,
                    )
                ),
                nowMs = 1000.0 + i,
            )
        }
        assertEquals(400, core.document.rows.size)
        // The surviving rows keep ascending ordinals.
        val ordinals = core.document.rows.map { it.id.ordinal }
        assertEquals(ordinals.sorted(), ordinals)
        assertEquals(1, ordinals.first())
    }

    @Test
    fun freezingKeepsLaneShort() {
        val core = CaptionCore()
        core.apply(CaptionInput.SessionStarted(config(translates = false)), nowMs = 0.0)
        for (i in 0 until 10) {
            core.apply(
                CaptionInput.Result(
                    1,
                    event(
                        "Sentence number $i here. ",
                        isFinal = true,
                        rangeStartMs = i * 1000,
                        rangeDurationMs = 900,
                        audioFedMs = i * 1000 + 900,
                    )
                ),
                nowMs = 1000.0 + i * 1000,
            )
        }
        val counts = core.laneCharacterCounts(1)!!
        // Frozen prefix dropped: the lane holds only a live tail.
        assertTrue(counts.first < "Sentence number 0 here. ".repeat(10).length)
        assertEquals(10, core.document.rows.size)
    }
}
