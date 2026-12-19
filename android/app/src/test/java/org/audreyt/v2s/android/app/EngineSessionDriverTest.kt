package org.audreyt.v2s.android.app

import org.audreyt.v2s.android.core.CaptionCore
import org.audreyt.v2s.android.core.CaptionInput
import org.audreyt.v2s.android.core.VADEdge
import org.audreyt.v2s.android.spike.ConversationLane
import org.audreyt.v2s.android.spike.SpikeConfig
import org.audreyt.v2s.android.spike.SpikeMode
import org.audreyt.v2s.android.spike.SpokenResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineSessionDriverTest {
    private fun spoken(
        text: String,
        lane: ConversationLane = ConversationLane.PRIMARY,
        confidence: Float? = 0.9f,
    ) = SpokenResult(text, confidence, detectedLanguageTag = null, lane = lane)

    @Test
    fun captionStartsOneSession() {
        val inputs = ArrayList<CaptionInput>()
        val driver = EngineSessionDriver(inputs::add, nowMs = { 10_000L })
        driver.start(SpikeConfig(SpikeMode.CAPTION, "en-US", "zh-TW"))
        assertTrue(driver.isStarted)
        val started = inputs.single() as CaptionInput.SessionStarted
        assertEquals("en-US", started.config.primaryLanguageID)
        assertEquals("zh-TW", started.config.targetLanguageID)
        assertTrue(started.config.translates)
    }

    @Test
    fun finalsConsumeMonotonicRanges() {
        val inputs = ArrayList<CaptionInput>()
        var now = 10_000L
        val driver = EngineSessionDriver(inputs::add, nowMs = { now })
        driver.start(SpikeConfig(SpikeMode.CAPTION, "en-US", "zh-TW"))
        driver.onPartial(spoken("hello"))
        now += 500
        driver.onFinal(spoken("hello world"))
        now += 700
        driver.onFinal(spoken("second segment"))

        val results = inputs.mapNotNull { (it as? CaptionInput.Result)?.event }
        assertEquals(3, results.size)
        assertFalse(results[0].isFinal)
        assertEquals(0, results[0].rangeStartMs)
        assertTrue(results[1].isFinal)
        assertEquals(0, results[1].rangeStartMs)
        assertEquals(500, results[1].rangeDurationMs)
        assertEquals(500, results[2].rangeStartMs)
        assertEquals(700, results[2].rangeDurationMs)
        // Confidence survives as a single run for island gating.
        assertEquals(0.9f.toDouble(), results[1].runs.single().confidence!!, 1e-12)
    }

    @Test
    fun sameMillisecondFinalsStillAdvance() {
        val inputs = ArrayList<CaptionInput>()
        val driver = EngineSessionDriver(inputs::add, nowMs = { 10_000L })
        driver.start(SpikeConfig(SpikeMode.CAPTION, "en-US", "zh-TW"))
        driver.onFinal(spoken("one"))
        driver.onFinal(spoken("two"))
        val results = inputs.mapNotNull { (it as? CaptionInput.Result)?.event }
        assertEquals(0, results[0].rangeStartMs)
        assertEquals(1, results[1].rangeStartMs)
    }

    @Test
    fun conversationRoutesByLaneAndDropsUnknown() {
        val inputs = ArrayList<CaptionInput>()
        val driver = EngineSessionDriver(inputs::add, nowMs = { 10_000L })
        driver.start(SpikeConfig(SpikeMode.CONVERSATION, "en-US", "zh-TW"))
        val sessions = inputs.mapNotNull { (it as? CaptionInput.SessionStarted)?.config }
        assertEquals(2, sessions.size)
        assertEquals("en-US", sessions[0].primaryLanguageID)
        assertEquals("zh-TW", sessions[0].targetLanguageID)
        assertEquals("zh-TW", sessions[1].primaryLanguageID)
        assertEquals("en-US", sessions[1].targetLanguageID)

        inputs.clear()
        driver.onFinal(spoken("hello", ConversationLane.PRIMARY))
        driver.onFinal(spoken("你好", ConversationLane.SECONDARY))
        driver.onFinal(spoken("???", ConversationLane.UNKNOWN))
        val results = inputs.mapNotNull { it as? CaptionInput.Result }
        assertEquals(2, results.size)
        assertEquals(sessions[0].sessionID, results[0].sessionID)
        assertEquals("en-US", results[0].event.lane.languageID)
        assertEquals(sessions[1].sessionID, results[1].sessionID)
        assertEquals("zh-TW", results[1].event.lane.languageID)
    }

    @Test
    fun vadReachesAllLiveSessions() {
        val inputs = ArrayList<CaptionInput>()
        val driver = EngineSessionDriver(inputs::add, nowMs = { 10_000L })
        driver.start(SpikeConfig(SpikeMode.CONVERSATION, "en-US", "zh-TW"))
        inputs.clear()
        driver.onSpeechEdge(VADEdge.OFFSET)
        val vads = inputs.mapNotNull { it as? CaptionInput.Vad }
        assertEquals(2, vads.size)
        assertTrue(vads.all { it.edge == VADEdge.OFFSET })
    }

    @Test
    fun taigiSessionHearsZhHant() {
        val inputs = ArrayList<CaptionInput>()
        val driver = EngineSessionDriver(inputs::add, nowMs = { 10_000L })
        driver.startTaigiSession("en-US")
        val started = inputs.single() as CaptionInput.SessionStarted
        assertEquals("zh-Hant", started.config.primaryLanguageID)
        assertEquals("en-US", started.config.targetLanguageID)
        assertTrue(started.config.translates)

        inputs.clear()
        driver.onTaigiFinal("你好")
        val result = inputs.single() as CaptionInput.Result
        assertEquals("zh-Hant", result.event.lane.languageID)
        assertEquals("你好", result.event.text)
        assertTrue(result.event.isFinal)

        // Blank transcripts never reach the engine.
        inputs.clear()
        driver.onTaigiFinal("   ")
        assertTrue(inputs.isEmpty())
    }

    @Test
    fun speakerAttributorFillsFinals() {
        val inputs = ArrayList<CaptionInput>()
        val driver = EngineSessionDriver(inputs::add, nowMs = { 10_000L })
        driver.speakerAttributor = { startMs, _ -> if (startMs < 500) 0 else 1 }
        driver.start(SpikeConfig(SpikeMode.CAPTION, "en-US", "zh-TW"))
        driver.onFinal(spoken("one"))
        val results = inputs.mapNotNull { (it as? CaptionInput.Result)?.event }
        assertEquals(0, results.single().speakerIndex)
    }

    @Test
    fun attributorFailureNeverBreaksTranscription() {
        val inputs = ArrayList<CaptionInput>()
        val driver = EngineSessionDriver(inputs::add, nowMs = { 10_000L })
        driver.speakerAttributor = { _, _ -> throw IllegalStateException("diarizer down") }
        driver.start(SpikeConfig(SpikeMode.CAPTION, "en-US", "zh-TW"))
        driver.onFinal(spoken("one"))
        val results = inputs.mapNotNull { (it as? CaptionInput.Result)?.event }
        assertEquals("one", results.single().text)
        assertNull(results.single().speakerIndex)
    }

    @Test
    fun dualCaptionRoutesBothLanes() {
        val inputs = ArrayList<CaptionInput>()
        val driver = EngineSessionDriver(inputs::add, nowMs = { 10_000L })
        driver.startDualCaption("zh-Hant", "en", "en")
        val started = inputs.single() as CaptionInput.SessionStarted
        assertEquals("zh-Hant", started.config.primaryLanguageID)
        assertEquals("en", started.config.secondaryLanguageID)
        assertEquals("en", started.config.targetLanguageID)

        inputs.clear()
        driver.onPartial(spoken("你好", ConversationLane.PRIMARY))
        driver.onSecondaryPartial("hello", 0.8f)
        driver.onSecondaryFinal("hello world", 0.9f)
        val results = inputs.mapNotNull { (it as? CaptionInput.Result)?.event }
        assertEquals(3, results.size)
        assertEquals("zh-Hant", results[0].lane.languageID)
        assertEquals("en", results[1].lane.languageID)
        assertEquals("en", results[2].lane.languageID)
        assertTrue(results[2].isFinal)
    }

    @Test
    fun dualFinalsBelongToOneTurnInEitherOrder() {
        for (primaryFirst in listOf(false, true)) {
            var clock = 1000L
            val core = CaptionCore()
            val driver = EngineSessionDriver({ core.apply(it, clock.toDouble()) }, { clock })
            driver.startDualCaption("zh-TW", "en-US", "en-US")
            driver.onPartial(spoken("Good morning"))
            driver.onSecondaryPartial("Good morning", 0.9f)
            clock += 500
            if (primaryFirst) driver.onFinal(spoken("Good morning."))
            clock += 100
            driver.onSecondaryFinal("Good morning.", 0.9f)
            if (!primaryFirst) driver.onFinal(spoken("Good morning."))
            assertEquals(listOf("Good morning."), core.document.rows.map { it.text })
            clock += 500
            // A real repeat in a fresh turn must not be deduplicated by text.
            driver.onSecondaryFinal("Good morning.", 0.9f)
            driver.stop()
            assertEquals(listOf("Good morning.", "Good morning."), core.document.rows.map { it.text })
            println("primaryFirst=$primaryFirst ${core.document.rows}")
        }
    }

    @Test
    fun secondaryNoiseCannotCreateMandarinEcho() {
        val core = CaptionCore()
        val driver = EngineSessionDriver({ core.apply(it, 100.0) }, { 100L })
        driver.startDualCaption("zh-TW", "en-US", "en-US")
        driver.onSecondaryPartial("noise", 0.1f)
        assertTrue(core.document.rows.isEmpty())
        driver.onPartial(spoken("早安"))
        driver.onSecondaryPartial("tsao an", null)
        driver.onFinal(spoken("早安。"))
        driver.onSecondaryFinal("So on.", 0.9f)
        assertEquals(listOf("早安。"), core.document.rows.map { it.text })
    }

    @Test
    fun interruptedSecondaryCannotLeakIntoFallbackOrRestart() {
        val core = CaptionCore()
        var clock = 0L
        val driver = EngineSessionDriver({ core.apply(it, clock.toDouble()) }, { clock })
        driver.startDualCaption("zh-TW", "en-US", "en-US")
        driver.onSecondaryPartial("not settled", 0.9f)
        assertEquals("not settled", core.document.rows.single().text)
        driver.disableSecondary()
        driver.onSecondaryFinal("too late", 0.9f)
        assertTrue(core.document.rows.isEmpty())
        driver.onFinal(spoken("繼續。"))
        driver.stop()
        driver.onSecondaryFinal("after stop", 0.9f)
        clock += 1000
        driver.startDualCaption("zh-TW", "en-US", "en-US")
        driver.onSecondaryFinal("New session.", 0.9f)
        assertEquals(listOf("繼續。", "New session."), core.document.rows.map { it.text })
        assertEquals(2, core.document.rows.map { it.id.sessionID }.distinct().size)
    }

    @Test
    fun primaryOnsetWaitsForTextOrMissBeforeCommittingSecondary() {
        for (miss in listOf(false, true)) {
            val core = CaptionCore()
            val driver = EngineSessionDriver({ core.apply(it, 100.0) }, { 100L })
            driver.startDualCaption("zh-TW", "en-US", "en-US")
            driver.onSpeechEdge(VADEdge.ONSET)
            driver.onSecondaryOnset()
            driver.onSecondaryFinal("Good morning.", 0.9f)
            assertTrue(core.document.rows.isEmpty())
            if (miss) driver.abandonPrimary() else driver.onFinal(spoken("早安。"))
            assertEquals(if (miss) "Good morning." else "早安。", core.document.rows.single().text)
            assertTrue(core.document.rows.single().isSealed)
        }
    }

    @Test
    fun secondaryResultsIgnoredWhenNotDual() {
        val inputs = ArrayList<CaptionInput>()
        val driver = EngineSessionDriver(inputs::add, nowMs = { 10_000L })
        driver.start(SpikeConfig(SpikeMode.CAPTION, "en-US", "zh-TW"))
        inputs.clear()
        driver.onSecondaryPartial("hello", 0.8f)
        driver.onSecondaryFinal("hello", 0.9f)
        assertTrue(inputs.isEmpty())
    }

    @Test
    fun stopClosesSessions() {
        val inputs = ArrayList<CaptionInput>()
        val driver = EngineSessionDriver(inputs::add, nowMs = { 10_000L })
        driver.start(SpikeConfig(SpikeMode.CAPTION, "en-US", "zh-TW"))
        inputs.clear()
        driver.stop()
        assertFalse(driver.isStarted)
        assertEquals(1, inputs.filterIsInstance<CaptionInput.SessionStopped>().size)
        // After stop, results are dropped.
        driver.onFinal(spoken("late"))
        assertEquals(1, inputs.size)
    }
}
