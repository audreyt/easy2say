package org.audreyt.v2s.android.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import java.nio.LongBuffer
import org.audreyt.v2s.android.core.WhisperBackend
import org.audreyt.v2s.android.core.WhisperGreedyLoop
import org.audreyt.v2s.android.core.WhisperMel
import org.audreyt.v2s.android.core.WhisperStepBackend

/**
 * ONNX Runtime Whisper backend for Breeze-ASR-26 weights (see
 * `docs/android-taigi-weights.md` for the export recipe).
 *
 * Expected graphs:
 * - encoder: `mel` float32 [1, 80, 3000] → `encoder_out` float32 [1, 1500, 1280]
 * - decoder: `tokens` int64 [1, T] + `encoder_out` + 32 layers of past
 *   key/value [1, 20, P, 64] → `logits` [1, T, 51865] + 32 layers of
 *   present key/value.
 *
 * Past/present tensor names are matched tolerantly (layer index + key/value
 * role), so both optimum-style (`past_key_values.0.key`) and short-style
 * (`past_key_0`) exports work. Decoding is greedy via [WhisperGreedyLoop].
 *
 * Single-threaded; one instance per transcription worker.
 */
class OrtWhisperBackend private constructor(
    private val encoder: OrtSession,
    private val decoder: OrtSession,
    private val pastKeyInputs: List<String>,
    private val pastValueInputs: List<String>,
    private val presentKeyOutputs: List<String>,
    private val presentValueOutputs: List<String>,
    private val logitsOutput: String,
) : WhisperBackend {
    companion object {
        const val N_MELS = 80
        const val N_FRAMES = 3000
        const val ENCODER_STATES = 1500
        const val D_MODEL = 1280
        const val DECODER_LAYERS = 32
        const val DECODER_HEADS = 20
        const val HEAD_DIM = 64
        const val VOCAB_SIZE = 51_865

        fun create(encoderBytes: ByteArray, decoderBytes: ByteArray): OrtWhisperBackend {
            val env = OrtEnvironment.getEnvironment()
            val encoder = env.createSession(encoderBytes, OrtSession.SessionOptions())
            val decoder = try {
                env.createSession(decoderBytes, OrtSession.SessionOptions())
            } catch (error: Exception) {
                encoder.close()
                throw error
            }
            try {
                require("mel" in encoder.inputNames) {
                    "encoder inputs must contain 'mel': ${encoder.inputNames}"
                }
                require("encoder_out" in encoder.outputNames) {
                    "encoder outputs must contain 'encoder_out': ${encoder.outputNames}"
                }
                require("tokens" in decoder.inputNames) {
                    "decoder inputs must contain 'tokens': ${decoder.inputNames}"
                }
                require("encoder_out" in decoder.inputNames) {
                    "decoder inputs must contain 'encoder_out': ${decoder.inputNames}"
                }
                val pastKeys = matchLayered(decoder.inputNames, "past", "key")
                val pastValues = matchLayered(decoder.inputNames, "past", "value")
                val presentKeys = matchLayered(decoder.outputNames, "present", "key")
                val presentValues = matchLayered(decoder.outputNames, "present", "value")
                val logits = decoder.outputNames.firstOrNull { it.contains("logit") }
                    ?: error("decoder outputs must contain logits: ${decoder.outputNames}")
                return OrtWhisperBackend(
                    encoder, decoder, pastKeys, pastValues,
                    presentKeys, presentValues, logits,
                )
            } catch (error: Exception) {
                encoder.close()
                decoder.close()
                throw error
            }
        }

        /**
         * Matches one tensor per decoder layer by role: the name must carry
         * [family] ("past"/"present"), [role] ("key"/"value"), and the layer
         * index as standalone tokens. Token (not substring) matching keeps
         * `past_key_values.0.key` from matching the value role.
         */
        fun matchLayered(names: Set<String>, family: String, role: String): List<String> {
            return (0 until DECODER_LAYERS).map { layer ->
                names.firstOrNull { name ->
                    val tokens = name.lowercase().split('.', '_', '/', '-', ':')
                    family in tokens && role in tokens && layer.toString() in tokens
                } ?: error("missing $family/$role tensor for layer $layer in $names")
            }
        }
    }

    private var closed = false

    override fun transcribeMel(mel: Array<FloatArray>): IntArray {
        check(!closed) { "OrtWhisperBackend is closed" }
        require(mel.size == N_MELS && mel.all { it.size == N_FRAMES }) {
            "mel must be [80][3000], got [${mel.size}][${mel.firstOrNull()?.size}]"
        }
        val encoderOut = runEncoder(mel)
        var past: Array<FloatArray>? = null // 64 arrays: layer-major k/v pairs
        val loop = WhisperGreedyLoop(backend = WhisperStepBackend { tokens ->
            val (logits, present) = runDecoderStep(tokens, encoderOut, past)
            past = present
            logits
        })
        return loop.decode()
    }

    fun close() {
        if (closed) return
        closed = true
        encoder.close()
        decoder.close()
    }

    private fun runEncoder(mel: Array<FloatArray>): FloatArray {
        val flat = FloatArray(N_MELS * N_FRAMES)
        for (m in 0 until N_MELS) mel[m].copyInto(flat, m * N_FRAMES)
        val env = OrtEnvironment.getEnvironment()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(flat), longArrayOf(1, 80, 3000)).use { input ->
            encoder.run(mapOf("mel" to input)).use { result ->
                val tensor = result.get("encoder_out").get() as OnnxTensor
                val info = tensor.info
                require(info.shape.contentEquals(longArrayOf(1, ENCODER_STATES.toLong(), D_MODEL.toLong()))) {
                    "unexpected encoder_out shape: ${info.shape.toList()}"
                }
                val out = FloatArray(ENCODER_STATES * D_MODEL)
                tensor.floatBuffer.get(out)
                return out
            }
        }
    }

    private fun runDecoderStep(
        tokens: IntArray,
        encoderOut: FloatArray,
        past: Array<FloatArray>?,
    ): Pair<FloatArray, Array<FloatArray>> {
        val env = OrtEnvironment.getEnvironment()
        val pastLength = if (past == null) 0 else past[0].size / (DECODER_HEADS * HEAD_DIM)
        // Cached decoding: only positions past the cache are fed.
        val fresh = tokens.drop(pastLength).toIntArray()
        require(fresh.isNotEmpty()) { "past overruns the token sequence" }
        val feeds = LinkedHashMap<String, OnnxTensor>()
        try {
            feeds["tokens"] = OnnxTensor.createTensor(
                env,
                LongBuffer.wrap(fresh.map(Int::toLong).toLongArray()),
                longArrayOf(1, fresh.size.toLong()),
            )
            feeds["encoder_out"] = OnnxTensor.createTensor(
                env, FloatBuffer.wrap(encoderOut),
                longArrayOf(1, ENCODER_STATES.toLong(), D_MODEL.toLong()),
            )
            for (layer in 0 until DECODER_LAYERS) {
                val length = pastLength * DECODER_HEADS * HEAD_DIM
                val key = past?.get(layer * 2) ?: FloatArray(length)
                val value = past?.get(layer * 2 + 1) ?: FloatArray(length)
                feeds[pastKeyInputs[layer]] = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(key),
                    longArrayOf(1, DECODER_HEADS.toLong(), pastLength.toLong(), HEAD_DIM.toLong()),
                )
                feeds[pastValueInputs[layer]] = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(value),
                    longArrayOf(1, DECODER_HEADS.toLong(), pastLength.toLong(), HEAD_DIM.toLong()),
                )
            }
            decoder.run(feeds).use { result ->
                val logitsTensor = result.get(logitsOutput).get() as OnnxTensor
                val vocabSize = logitsTensor.info.shape.last().toInt()
                require(vocabSize == VOCAB_SIZE) {
                    "unexpected vocab size $vocabSize (expected $VOCAB_SIZE)"
                }
                val steps = fresh.size
                val all = FloatArray(steps * vocabSize)
                logitsTensor.floatBuffer.get(all)
                val last = all.copyOfRange((steps - 1) * vocabSize, steps * vocabSize)
                val present = Array(DECODER_LAYERS * 2) { FloatArray(0) }
                for (layer in 0 until DECODER_LAYERS) {
                    for ((slot, name) in listOf(
                        layer * 2 to presentKeyOutputs[layer],
                        layer * 2 + 1 to presentValueOutputs[layer],
                    )) {
                        val tensor = result.get(name).get() as OnnxTensor
                        val size = tensor.info.shape.reduce(Long::times).toInt()
                        val array = FloatArray(size)
                        tensor.floatBuffer.get(array)
                        present[slot] = array
                    }
                }
                return last to present
            }
        } finally {
            feeds.values.forEach(OnnxTensor::close)
        }
    }
}
