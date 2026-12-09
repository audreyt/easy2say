package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class WhisperMelTest {
    private val goldenJson: String by lazy {
        TestAssets::class.java.getResourceAsStream("/whisper_mel_golden.json")
            ?.bufferedReader(Charsets.UTF_8)?.readText()
            ?: error("golden fixture missing")
    }

    @Test
    fun shapeAndPaddingContract() {
        // 30 s of silence: full 80x3000, finite, normalized range.
        val mel = WhisperMel.logMelSpectrogram(FloatArray(WhisperMel.N_SAMPLES))
        assertEquals(80, mel.size)
        assertEquals(3000, mel[0].size)
        for (m in mel) for (v in m) {
            assertTrue(v.isFinite())
            // (x + 4) / 4 with x <= ~1.5 for silence.
            assertTrue("$v out of range", v >= -1.5f && v <= 2.0f)
        }
        // Short audio pads (no crash, same shape); long audio truncates.
        assertEquals(3000, WhisperMel.logMelSpectrogram(FloatArray(1000))[0].size)
        assertEquals(3000, WhisperMel.logMelSpectrogram(FloatArray(500_000))[0].size)
    }

    @Test
    fun matchesReferenceGolden() {
        val mel = WhisperMel.logMelSpectrogram(loadGoldenSignal())
        val golden = loadGoldenFrames()
        assertEquals(80, golden.size)
        assertEquals(120, golden[0].size)
        var maxDiff = 0.0
        for (m in 0 until 80) {
            for (f in 0 until 120) {
                val diff = abs(mel[m][f] - golden[m][f])
                if (diff > maxDiff) maxDiff = diff.toDouble()
            }
        }
        assertTrue("max mel diff $maxDiff exceeds tolerance", maxDiff < 2e-4)
    }

    private fun loadGoldenSignal(): FloatArray {
        // Flat array: scan to its matching close bracket (depth-aware so
        // later keys' digits never leak in).
        val body = goldenJson.substringAfter("\"signal\": [")
        var depth = 1
        var end = 0
        while (depth > 0) {
            when (body[end]) {
                '[' -> depth++
                ']' -> depth--
            }
            end++
        }
        val signal = parseNumberList(body.substring(0, end - 1)).toFloatArray()
        assertEquals(16_000, signal.size)
        return signal
    }

    private fun loadGoldenFrames(): Array<FloatArray> {
        val body = goldenJson.substringAfter("\"frames\": [").substringBeforeLast("]")
        val rows = ArrayList<FloatArray>()
        var depth = 0
        var current: MutableList<Float>? = null
        val number = StringBuilder()
        fun flush() {
            if (number.isNotEmpty()) {
                current!!.add(number.toString().toFloat())
                number.clear()
            }
        }
        for (c in body) {
            when (c) {
                '[' -> {
                    depth++
                    if (depth == 1) current = mutableListOf()
                }
                ']' -> {
                    flush()
                    if (depth == 1) rows.add(current!!.toFloatArray())
                    depth--
                }
                ',' -> flush()
                else -> if (!c.isWhitespace()) number.append(c)
            }
        }
        return rows.toTypedArray()
    }

    private fun parseNumberList(body: String): List<Float> {
        val values = ArrayList<Float>()
        val number = StringBuilder()
        fun flush() {
            if (number.isNotEmpty()) {
                values.add(number.toString().toFloat())
                number.clear()
            }
        }
        for (c in body) {
            when (c) {
                ',', '[', ']' -> flush()
                else -> if (!c.isWhitespace()) number.append(c)
            }
        }
        flush()
        return values
    }
}
