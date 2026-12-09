package org.audreyt.v2s.android.core

/** Framing contract shared by the Silero VAD integrations (Swift + Android). */
object VadFraming {
    const val SAMPLE_RATE_HZ = 16_000
    const val CONTEXT_SAMPLES = 64
    const val CHUNK_SAMPLES = 512
    const val INPUT_SAMPLES = CONTEXT_SAMPLES + CHUNK_SAMPLES
    const val STATE_LAYERS = 2
    const val STATE_WIDTH = 128
    const val STATE_SIZE = STATE_LAYERS * STATE_WIDTH
}

data class VadSpeechTransition(val didOnset: Boolean, val didOffset: Boolean)

/**
 * Onset/offset hysteresis over per-chunk speech probabilities.
 * Port of Swift `SileroVADHysteresis`; thresholds match the iOS engine.
 */
class VadHysteresis(
    private val speechOnsetThreshold: Float = 0.5f,
    private val speechOffsetThreshold: Float = 0.35f,
    private val minSpeechFrames: Int = 3,
    private val minSilenceFrames: Int = 8,
) {
    var isSpeaking: Boolean = false
        private set
    private var consecutiveSpeechFrames = 0
    private var consecutiveSilenceFrames = 0

    fun apply(probability: Float): VadSpeechTransition {
        val wasSpeaking = isSpeaking
        updateCounters(probability)
        if (!isSpeaking && consecutiveSpeechFrames >= minSpeechFrames) {
            isSpeaking = true
        } else if (isSpeaking && consecutiveSilenceFrames >= minSilenceFrames) {
            isSpeaking = false
        }
        return VadSpeechTransition(
            didOnset = !wasSpeaking && isSpeaking,
            didOffset = wasSpeaking && !isSpeaking,
        )
    }

    fun reset() {
        isSpeaking = false
        consecutiveSpeechFrames = 0
        consecutiveSilenceFrames = 0
    }

    private fun updateCounters(probability: Float) {
        if (probability >= speechOnsetThreshold) {
            consecutiveSpeechFrames += 1
            consecutiveSilenceFrames = 0
        } else if (probability < speechOffsetThreshold) {
            consecutiveSilenceFrames += 1
            consecutiveSpeechFrames = 0
        } else if (isSpeaking) {
            consecutiveSilenceFrames = 0
        } else {
            consecutiveSpeechFrames = 0
        }
    }
}
