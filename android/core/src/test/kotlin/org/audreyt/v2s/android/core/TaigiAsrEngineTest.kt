package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TaigiAsrEngineTest {
    private val tokenizer: WhisperTokenizer by lazy {
        WhisperTokenizer.load(
            TestAssets.readText("taigi/vocab.json"),
            TestAssets.readText("taigi/merges.txt"),
            TestAssets.readText("taigi/added_tokens.json"),
        )
    }
    private val normalizer: TaiwanChineseNormalizer by lazy {
        TaiwanChineseNormalizer(TestAssets.readText("taigi/TWPhrases.txt")) { it }
    }

    /** Scripted backend: emits [script] then EOT, capturing its inputs. */
    private class ScriptedBackend(
        private val script: IntArray,
        private val vocabSize: Int = 51_865,
    ) : WhisperStepBackend {
        val seenPrompts = ArrayList<IntArray>()
        var melFrames = 0
        var position = 0

        override fun stepLogits(tokens: IntArray): FloatArray {
            if (position == 0) seenPrompts.add(tokens.copyOf())
            val next = if (position < script.size) script[position] else WhisperTokenizer.EOT_ID
            position++
            return FloatArray(vocabSize).also { it[next] = 1f }
        }
    }

    @Test
    fun loopAssemblesSotAndStopsAtEot() {
        val hello = tokenizer.encode("你好").toIntArray()
        val backend = ScriptedBackend(hello)
        val ids = WhisperGreedyLoop(backend).decode()
        assertEquals(WhisperTokenizer.taigiSotSequence(), backend.seenPrompts.single().toList())
        assertEquals(hello.toList(), ids.toList())
    }

    @Test
    fun loopRespectsMaxLength() {
        val backend = ScriptedBackend(IntArray(1000) { 220 }) // never emits EOT
        val ids = WhisperGreedyLoop(backend, maxNewTokens = 10).decode()
        assertEquals(10, ids.size)
    }

    @Test
    fun engineCleansAndNormalizes() {
        // Mel shape is asserted inside the backend: the pipeline passes the
        // frontend output straight through.
        fun scriptedBackend(text: String) = WhisperBackend { mel ->
            assertEquals(80, mel.size)
            tokenizer.encode(text).toIntArray()
        }
        // Taiwan terms (identity converter: input already Traditional).
        assertEquals(
            "使用網路 即時更新",
            TaigiAsrEngine(scriptedBackend("使用網絡 實時更新"), tokenizer, normalizer)
                .transcribe(FloatArray(1000)),
        )
        // Newline → space cleanup.
        assertEquals(
            "ab cd",
            TaigiAsrEngine(scriptedBackend("ab\ncd"), tokenizer, normalizer)
                .transcribe(FloatArray(1000)),
        )
    }

    @Test
    fun engineRejectsEmptyAndLongAudio() {
        val backend = WhisperBackend { intArrayOf() }
        val engine = TaigiAsrEngine(backend, tokenizer, normalizer)
        try {
            engine.transcribe(FloatArray(0))
            fail("expected EmptyAudio")
        } catch (error: TaigiException) {
            assertEquals(TaigiError.EmptyAudio, error.error)
        }
        try {
            engine.transcribe(FloatArray(WhisperMel.N_SAMPLES + 1))
            fail("expected AudioTooLong")
        } catch (error: TaigiException) {
            assertTrue(error.error is TaigiError.AudioTooLong)
        }
    }

    @Test
    fun engineRejectsEmptyTranscript() {
        val backend = WhisperBackend { intArrayOf() }
        val engine = TaigiAsrEngine(backend, tokenizer, normalizer)
        try {
            engine.transcribe(FloatArray(1000))
            fail("expected EmptyTranscript")
        } catch (error: TaigiException) {
            assertEquals(TaigiError.EmptyTranscript, error.error)
        }
    }

    @Test
    fun backendFailureMapsToInferenceFailed() {
        val backend = WhisperBackend { throw IllegalStateException("ort exploded") }
        val engine = TaigiAsrEngine(backend, tokenizer, normalizer)
        try {
            engine.transcribe(FloatArray(1000))
            fail("expected InferenceFailed")
        } catch (error: TaigiException) {
            val failure = error.error as TaigiError.InferenceFailed
            assertEquals("ort exploded", failure.message)
        }
    }
}
