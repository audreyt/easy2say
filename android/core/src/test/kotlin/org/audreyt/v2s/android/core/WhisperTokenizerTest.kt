package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Test

class WhisperTokenizerTest {
    private val tokenizer: WhisperTokenizer by lazy {
        WhisperTokenizer.load(
            TestAssets.readText("taigi/vocab.json"),
            TestAssets.readText("taigi/merges.txt"),
            TestAssets.readText("taigi/added_tokens.json"),
        )
    }

    @Test
    fun taigiSotSequenceMatchesReference() {
        assertEquals(listOf(50258, 50260, 50359, 50363), WhisperTokenizer.taigiSotSequence())
        // Cross-checked against whisper_tokenizer_golden.json's reference SOT.
        val golden = TestAssets::class.java.getResourceAsStream("/whisper_tokenizer_golden.json")
            ?.bufferedReader(Charsets.UTF_8)?.readText()
            ?: error("golden fixture missing")
        val sot = golden.substringAfter("\"sot_sequence_zh_transcribe\": [")
            .substringBefore("]")
            .split(",").map { it.trim().toInt() }
        assertEquals(sot, WhisperTokenizer.taigiSotSequence())
    }

    @Test
    fun goldenEncodingsMatchReferenceExactly() {
        val golden = TestAssets::class.java.getResourceAsStream("/whisper_tokenizer_golden.json")
            ?.bufferedReader(Charsets.UTF_8)?.readText()
            ?: error("golden fixture missing")
        var cases = 0
        var cursor = 0
        while (true) {
            val textKey = golden.indexOf("\"text\": \"", cursor)
            if (textKey < 0) break
            var i = textKey + "\"text\": \"".length
            val text = StringBuilder()
            while (golden[i] != '"') {
                if (golden[i] == '\\') {
                    i++
                    when (golden[i]) {
                        '"' -> text.append('"')
                        '\\' -> text.append('\\')
                        'u' -> {
                            text.append(golden.substring(i + 1, i + 5).toInt(16).toChar())
                            i += 4
                        }
                        else -> error("unexpected escape in golden text")
                    }
                    i++
                } else {
                    text.append(golden[i++])
                }
            }
            val idsKey = golden.indexOf("\"ids\": [", i)
            val idsEnd = golden.indexOf("]", idsKey)
            val expected = golden.substring(idsKey + "\"ids\": [".length, idsEnd)
                .split(",").map { it.trim().toInt() }
            val plain = text.toString()
            assertEquals("encoding drift for $plain", expected, tokenizer.encode(plain))
            assertEquals("round-trip failed for $plain", plain, tokenizer.decode(expected))
            cases++
            cursor = idsEnd
        }
        assertEquals("golden case count changed", 7, cases)
    }

    @Test
    fun decodeSkipsSpecialTokens() {
        val ids = listOf(50258, 50260, 50359, 50363) + tokenizer.encode("你好") + listOf(50257)
        assertEquals("你好", tokenizer.decode(ids))
    }

    @Test
    fun specialTokenSet() {
        assertEquals(true, tokenizer.isSpecial(50257))
        assertEquals(true, tokenizer.isSpecial(50260))
        assertEquals(true, tokenizer.isSpecial(50364))
        assertEquals(false, tokenizer.isSpecial(tokenizer.encode("Hi").first()))
    }
}
