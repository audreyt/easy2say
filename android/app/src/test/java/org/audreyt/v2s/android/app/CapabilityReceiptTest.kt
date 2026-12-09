package org.audreyt.v2s.android.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityReceiptTest {
    private fun inputs() = CapabilityReceipt.Inputs(
        device = CapabilityReceipt.Device("Google", "Pixel 8", "google/shiba/1", 34),
        speechReport = "INSTALLED: en-US\nSUPPORTED: zh-TW",
        translationReport = "zh-Hant->en: available",
        ortAvailable = true,
        ortDetail = "ok",
        sileroModelSha256 = "abc123",
        taigiTextAssetsSha256 = mapOf("vocab.json" to "v1", "merges.txt" to "m1"),
        taigiWeights = "missing",
        diarizationWeights = "missing",
    )

    @Test
    fun buildsValidShapedJson() {
        val json = CapabilityReceipt.build(inputs(), nowMillis = 1_700_000_000_000L)
        assertTrue(json.contains("\"schema\": \"v2s-capability-receipt/1\""))
        assertTrue(json.contains("\"captured_at_millis\": 1700000000000"))
        assertTrue(json.contains("\"manufacturer\": \"Google\""))
        assertTrue(json.contains("\"sdk\": 34"))
        // Sorted asset fields with correct comma placement.
        val mergesLine = json.lines().first { it.contains("text_asset_merges.txt") }
        val vocabLine = json.lines().first { it.contains("text_asset_vocab.json") }
        assertTrue(mergesLine.trimEnd().endsWith(","))
        assertTrue(vocabLine.trimEnd().endsWith(","))
        assertTrue(json.lines().first { it.contains("\"weights\": \"missing\"") }.trimEnd().endsWith("\"missing\""))
        assertTrue(json.trimEnd().endsWith("}"))
    }

    @Test
    fun escapesControlCharacters() {
        val json = CapabilityReceipt.build(
            inputs().copy(speechReport = "a\"b\\c\nd\te" + "\u0001" + "f"),
            nowMillis = 0L,
        )
        val speechLine = json.lines().first { it.contains("\"speech\"") }
        assertEquals("  \"speech\": \"a\\\"b\\\\c\\nd\\te\\u0001f\",", speechLine)
    }

    @Test
    fun missingModelRendersMissing() {
        val json = CapabilityReceipt.build(inputs().copy(sileroModelSha256 = null))
        assertTrue(json.contains("\"silero_model_sha256\": \"missing\""))
    }
}
