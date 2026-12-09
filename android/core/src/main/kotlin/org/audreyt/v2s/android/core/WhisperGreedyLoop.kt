package org.audreyt.v2s.android.core

/**
 * One greedy-decoding step: full token sequence in (SOT prompt + tokens
 * generated so far), logits for the last position out. Backends manage
 * their own KV cache behind this interface; the loop stays pure and
 * device-independent.
 */
fun interface WhisperStepBackend {
    /** Logits over the vocabulary for the position after `tokens`. */
    fun stepLogits(tokens: IntArray): FloatArray
}

/**
 * Whisper greedy decoding (temperature 0, no fallbacks), mirroring the
 * iOS Taigi path: SOT prompt, argmax, stop at EOT or the length cap.
 * Timestamp tokens are never filtered here — decoding skips specials,
 * exactly like `skipSpecialTokens: true` on iOS.
 */
class WhisperGreedyLoop(
    private val backend: WhisperStepBackend,
    private val maxNewTokens: Int = MAX_NEW_TOKENS,
) {
    companion object {
        /** Whisper `max_target_positions` (large-v2). */
        const val MAX_NEW_TOKENS = 448
    }

    /** Generated token IDs, excluding the SOT prompt and the stopping EOT. */
    fun decode(): IntArray {
        val tokens = WhisperTokenizer.taigiSotSequence().toMutableList()
        val generated = ArrayList<Int>()
        while (generated.size < maxNewTokens) {
            val logits = backend.stepLogits(tokens.toIntArray())
            require(logits.isNotEmpty()) { "backend returned empty logits" }
            var best = 0
            for (i in 1 until logits.size) {
                if (logits[i] > logits[best]) best = i
            }
            if (best == WhisperTokenizer.EOT_ID) break
            tokens.add(best)
            generated.add(best)
        }
        return generated.toIntArray()
    }
}
