package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DualCaptionReplayTest {
    private class Replay(translates: Boolean = false) {
        val core = CaptionCore()
        val rows get() = core.document.rows
        private var cursor = 0

        init {
            val config = CaptionSessionConfig(1, "zh-Hant", "en", "en", translates)
            core.apply(CaptionInput.SessionStarted(config), 0.0)
        }

        fun send(language: String, text: String, end: Int, final: Boolean = true, confidence: Double = 0.9):
            List<CaptionTranslationRequest> {
            val result = AnalyzerResultEvent(
                CaptionLaneID(1, language), final, cursor, if (final) end - cursor else 0,
                text = text, audioFedMs = end, runs = listOf(AnalyzerRun(text, confidence = confidence)),
            )
            if (final) cursor = end
            return core.apply(CaptionInput.Result(1, result), end.toDouble())
                .mapNotNull { (it as? CaptionEffect.Translate)?.request }
        }
    }

    private fun switchLanguages(end: Int) {
        val replay = Replay(translates = true)
        val first = replay.send("en", "Good morning.", 1000).single()
        val second = replay.send("zh-TW", "你好。", 3000).single()
        val prefix = replay.rows
        val last = replay.send("zh-TW", "Welcome back.", end)
        assertEquals(prefix, replay.rows.take(2))
        assertEquals(listOf("Good morning.", "你好。", "Welcome back."), replay.rows.map { it.text })
        assertEquals(listOf(0, 1, 2), replay.rows.map { it.id.ordinal })
        assertTrue(replay.rows.all { it.isFinal && it.isSealed })
        for ((request, text) in listOf(last.single() to "歡迎回來。", first to "早安。", second to "Hello.")) {
            replay.core.apply(CaptionInput.TranslationCompleted(request.id, text), end + 1.0)
        }
        assertEquals(listOf("早安。", "Hello.", "歡迎回來。"), replay.rows.map { it.translation })
        println("t=$end ${replay.rows}")
    }

    @Test fun nearbyLatinDoesNotReusePastEnglish() = switchLanguages(4500)
    @Test fun laterLatinDoesNotErasePastEnglish() = switchLanguages(15000)

    @Test
    fun repeatedEnglishFinalsKeepTheirOwnBoundedHistory() {
        val replay = Replay()
        for (i in 1..401) replay.send("en", "Again.", i * 100)
        assertEquals((1..400).toList(), replay.rows.map { it.id.ordinal })
        assertTrue(replay.rows.all { it.text == "Again." && it.isSealed })
        assertTrue(replay.core.laneCharacterCounts(1)!!.second <= 2 * "Again.".length)
    }

    @Test
    fun mandarinInterimDoesNotAcquireGhostEnglish() {
        val replay = Replay()
        replay.send("zh-TW", "今天", 100, final = false)
        replay.send("en", "Jin tian", 120, final = false)
        assertEquals(listOf("今天"), replay.rows.map { it.text })
        replay.send("en", "Jin tian.", 180, confidence = 0.2)
        replay.send("zh-TW", "今天。", 200)
        assertEquals(listOf("今天。"), replay.rows.map { it.text })
    }

    @Test
    fun staleEnglishDraftCannotTranslateMandarin() {
        val replay = Replay(translates = true)
        val draft = replay.send("en", "A long enough hypothesis", 100, final = false).single()
        replay.send("zh-TW", "今天。", 200)
        replay.core.apply(CaptionInput.TranslationCompleted(draft.id, "錯誤"), 300.0)
        assertEquals(listOf("今天。"), replay.rows.map { it.text })
        assertEquals("", replay.rows.single().translation)
    }
}
