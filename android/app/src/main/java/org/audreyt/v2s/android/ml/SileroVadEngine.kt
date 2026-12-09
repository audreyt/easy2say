package org.audreyt.v2s.android.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import org.audreyt.v2s.android.core.VadFraming
import org.audreyt.v2s.android.core.VadHysteresis

/**
 * Silero VAD v5 inference on 16 kHz mono Float32 audio, via ONNX Runtime.
 *
 * Same model and framing as iOS: the pinned JIT weights exported by
 * `scripts/export_silero_vad_onnx.py` (inputs `audio` [1, 576] + 64-sample
 * context, `recurrent_state` [2, 1, 128]; outputs `probability` [1, 1] +
 * `state_out`). Chunks accumulate 512 samples, hysteresis matches the Swift
 * engine (onset 0.5 / offset 0.35, 3 speech / 8 silence frames).
 *
 * Single-threaded: create, process, reset, and close must all happen on one
 * thread ([TaigiCaptureSession] owns that thread). Model bytes come from the caller so
 * provisioning (bundled asset today) stays out of the inference path.
 */
class SileroVadEngine private constructor(
    private val session: OrtSession,
) {
    data class VadSignal(
        val probability: Float,
        val isSpeech: Boolean,
        val didOnset: Boolean,
        val didOffset: Boolean,
    )

    private val recurrentState = FloatArray(VadFraming.STATE_SIZE)
    private val context = FloatArray(VadFraming.CONTEXT_SAMPLES)
    private val accumulation = ArrayList<Float>(VadFraming.CHUNK_SAMPLES * 2)
    private val hysteresis = VadHysteresis()
    private var closed = false

    /**
     * Feeds 16 kHz mono samples. Runs inference on each complete 512-sample
     * chunk and returns the aggregate signal (max probability, any edges).
     */
    fun process(samples: FloatArray, length: Int = samples.size): VadSignal {
        check(!closed) { "SileroVadEngine is closed" }
        for (i in 0 until length) accumulation.add(samples[i])
        var maxProbability = 0f
        var didOnset = false
        var didOffset = false
        val chunk = FloatArray(VadFraming.CHUNK_SAMPLES)
        while (accumulation.size >= VadFraming.CHUNK_SAMPLES) {
            for (i in chunk.indices) chunk[i] = accumulation[i]
            repeat(VadFraming.CHUNK_SAMPLES) { accumulation.removeAt(0) }
            val probability = try {
                infer(chunk)
            } catch (error: Exception) {
                // State cannot advance without a prediction: restart a
                // coherent stream rather than mixing stale state with audio.
                resetInferenceState()
                lastError = error
                0f
            }
            if (probability > maxProbability) maxProbability = probability
            val transition = hysteresis.apply(probability)
            if (transition.didOnset) didOnset = true
            if (transition.didOffset) didOffset = true
        }
        return VadSignal(maxProbability, hysteresis.isSpeaking, didOnset, didOffset)
    }

    /** Last inference failure, if any (state was reset; the stream continues). */
    var lastError: Exception? = null
        private set

    fun reset() {
        resetInferenceState()
        accumulation.clear()
        hysteresis.reset()
        lastError = null
    }

    fun close() {
        if (closed) return
        closed = true
        session.close()
    }

    private fun infer(chunk: FloatArray): Float {
        val audio = FloatArray(VadFraming.INPUT_SAMPLES)
        context.copyInto(audio, 0, 0, VadFraming.CONTEXT_SAMPLES)
        chunk.copyInto(audio, VadFraming.CONTEXT_SAMPLES, 0, VadFraming.CHUNK_SAMPLES)
        val env = OrtEnvironment.getEnvironment()
        OnnxTensor.createTensor(
            env, FloatBuffer.wrap(audio),
            longArrayOf(1, VadFraming.INPUT_SAMPLES.toLong()),
        ).use { audioTensor ->
            OnnxTensor.createTensor(
                env, FloatBuffer.wrap(recurrentState),
                longArrayOf(
                    VadFraming.STATE_LAYERS.toLong(), 1,
                    VadFraming.STATE_WIDTH.toLong(),
                ),
            ).use { stateTensor ->
                session.run(mapOf("audio" to audioTensor, "recurrent_state" to stateTensor))
                    .use { result ->
                        val probability = (result.get("probability").get() as OnnxTensor)
                            .floatBuffer.get(0)
                        (result.get("state_out").get() as OnnxTensor)
                            .floatBuffer.get(recurrentState)
                        chunk.copyInto(
                            context, 0,
                            VadFraming.CHUNK_SAMPLES - VadFraming.CONTEXT_SAMPLES,
                            VadFraming.CHUNK_SAMPLES,
                        )
                        return probability
                    }
            }
        }
    }

    private fun resetInferenceState() {
        recurrentState.fill(0f)
        context.fill(0f)
    }

    companion object {
        fun create(modelBytes: ByteArray): SileroVadEngine {
            val session = OrtEnvironment.getEnvironment().createSession(
                modelBytes, OrtSession.SessionOptions()
            )
            require(session.inputNames == setOf("audio", "recurrent_state")) {
                "Unexpected Silero VAD inputs: ${session.inputNames}"
            }
            require(session.outputNames == setOf("probability", "state_out")) {
                "Unexpected Silero VAD outputs: ${session.outputNames}"
            }
            return SileroVadEngine(session)
        }
    }
}
