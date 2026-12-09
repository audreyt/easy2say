package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VadHysteresisTest {
    @Test
    fun onsetNeedsThreeSpeechFrames() {
        val hysteresis = VadHysteresis()
        assertFalse(hysteresis.apply(0.9f).didOnset)
        assertFalse(hysteresis.apply(0.9f).didOnset)
        val third = hysteresis.apply(0.9f)
        assertTrue(third.didOnset)
        assertTrue(hysteresis.isSpeaking)
    }

    @Test
    fun offsetNeedsEightSilenceFrames() {
        val hysteresis = VadHysteresis()
        repeat(3) { hysteresis.apply(0.9f) }
        repeat(7) { assertFalse(hysteresis.apply(0.0f).didOffset) }
        val eighth = hysteresis.apply(0.0f)
        assertTrue(eighth.didOffset)
        assertFalse(hysteresis.isSpeaking)
    }

    @Test
    fun deadbandHoldsCurrentState() {
        val hysteresis = VadHysteresis()
        // 0.4 is between the 0.35 offset and 0.5 onset thresholds.
        repeat(10) { hysteresis.apply(0.4f) }
        assertFalse(hysteresis.isSpeaking)
        repeat(3) { hysteresis.apply(0.9f) }
        repeat(10) { hysteresis.apply(0.4f) }
        assertTrue(hysteresis.isSpeaking)
    }

    @Test
    fun resetClears() {
        val hysteresis = VadHysteresis()
        repeat(3) { hysteresis.apply(0.9f) }
        hysteresis.reset()
        assertFalse(hysteresis.isSpeaking)
        assertFalse(hysteresis.apply(0.0f).didOffset)
    }
}
