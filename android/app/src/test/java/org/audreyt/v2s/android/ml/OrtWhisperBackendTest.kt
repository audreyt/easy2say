package org.audreyt.v2s.android.ml

import org.junit.Assert.assertEquals
import org.junit.Test

class OrtWhisperBackendTest {
    @Test
    fun matchesOptimumStylePastPresentNames() {
        // optimum whisper export convention.
        val inputs = (0 until 32).flatMap { layer ->
            listOf(
                "past_key_values.$layer.key",
                "past_key_values.$layer.value",
            )
        }.toSet() + setOf("tokens", "encoder_out")
        val outputs = (0 until 32).flatMap { layer ->
            listOf(
                "present.$layer.key",
                "present.$layer.value",
            )
        }.toSet() + setOf("logits")
        assertEquals(
            (0 until 32).map { "past_key_values.$it.key" },
            OrtWhisperBackend.matchLayered(inputs, "past", "key"),
        )
        assertEquals(
            (0 until 32).map { "past_key_values.$it.value" },
            OrtWhisperBackend.matchLayered(inputs, "past", "value"),
        )
        assertEquals(
            (0 until 32).map { "present.$it.key" },
            OrtWhisperBackend.matchLayered(outputs, "present", "key"),
        )
        assertEquals(
            (0 until 32).map { "present.$it.value" },
            OrtWhisperBackend.matchLayered(outputs, "present", "value"),
        )
    }

    @Test
    fun matchesShortStyleNames() {
        val names = (0 until 32).flatMap { layer ->
            listOf("past_key_$layer", "past_value_$layer")
        }.toSet()
        assertEquals(
            (0 until 32).map { "past_key_$it" },
            OrtWhisperBackend.matchLayered(names, "past", "key"),
        )
    }

    @Test(expected = IllegalStateException::class)
    fun missingLayerFailsLoudly() {
        OrtWhisperBackend.matchLayered(setOf("past_key_0"), "past", "key")
    }
}
