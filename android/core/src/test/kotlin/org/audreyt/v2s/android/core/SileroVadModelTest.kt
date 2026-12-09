package org.audreyt.v2s.android.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Validates the real exported Silero VAD model
 * (`app/src/main/assets/silero_vad.onnx`, written by
 * `scripts/export_silero_vad_onnx.py`) through the same ORT Java API the app
 * uses on device: integrity, I/O contract, finite speech probability,
 * determinism, and recurrent statefulness.
 */
class SileroVadModelTest {
    private fun modelFile(): File {
        val candidates = listOf(
            File("../app/src/main/assets/silero_vad.onnx"),
            File("android/app/src/main/assets/silero_vad.onnx"),
            File("/Users/au/w/easy2say/android/app/src/main/assets/silero_vad.onnx"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("silero_vad.onnx not found; run scripts/export_silero_vad_onnx.py")
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun modelIntegrityMatchesSidecar() {
        val model = modelFile()
        val expected = File(model.path + ".sha256").readText().trim().split(Regex("\\s+")).first()
        assertEquals(expected, sha256Hex(model))
    }

    @Test
    fun inferenceContractHolds() {
        val modelBytes = modelFile().readBytes()
        OrtEnvironment.getEnvironment().use { env ->
            OrtSession.SessionOptions().use { options ->
                env.createSession(modelBytes, options).use { session ->
                    assertEquals(setOf("audio", "recurrent_state"), session.inputNames)
                    assertEquals(setOf("probability", "state_out"), session.outputNames)

                    val audio = FloatArray(VadFraming.INPUT_SAMPLES)
                    val zeroState = FloatArray(VadFraming.STATE_SIZE)

                    fun run(audioInput: FloatArray, state: FloatArray): Pair<Float, FloatArray> {
                        OnnxTensor.createTensor(
                            env, FloatBuffer.wrap(audioInput),
                            longArrayOf(1, VadFraming.INPUT_SAMPLES.toLong()),
                        ).use { audioTensor ->
                            OnnxTensor.createTensor(
                                env, FloatBuffer.wrap(state),
                                longArrayOf(
                                    VadFraming.STATE_LAYERS.toLong(), 1,
                                    VadFraming.STATE_WIDTH.toLong(),
                                ),
                            ).use { stateTensor ->
                                session.run(
                                    mapOf("audio" to audioTensor, "recurrent_state" to stateTensor)
                                ).use { result ->
                                    val probability = (result.get("probability").get() as OnnxTensor)
                                        .floatBuffer.get(0)
                                    val outState = FloatArray(VadFraming.STATE_SIZE)
                                    (result.get("state_out").get() as OnnxTensor)
                                        .floatBuffer.get(outState)
                                    return probability to outState
                                }
                            }
                        }
                    }

                    // Silence: finite probability in [0, 1].
                    val (silenceProb, silenceState) = run(audio, zeroState)
                    assertTrue(silenceProb.isFinite())
                    assertTrue(silenceProb in 0f..1f)

                    // Determinism: identical inputs give identical outputs.
                    val (repeatProb, repeatState) = run(audio, zeroState)
                    assertEquals(silenceProb, repeatProb)
                    assertTrue(silenceState.contentEquals(repeatState))

                    // Statefulness: carrying state forward changes the output.
                    val (_, carriedState) = run(audio, silenceState)
                    val maxDiff = carriedState.indices.maxOf {
                        kotlin.math.abs(carriedState[it] - silenceState[it])
                    }
                    assertTrue("recurrent state did not evolve: maxDiff=$maxDiff", maxDiff > 1e-9f)

                    // Speech-like energy (voiced harmonic stack) stays finite.
                    val voiced = FloatArray(VadFraming.INPUT_SAMPLES) { i ->
                        val t = i / VadFraming.SAMPLE_RATE_HZ.toFloat()
                        0.3f * kotlin.math.sin(2 * Math.PI.toFloat() * 140f * t) +
                            0.15f * kotlin.math.sin(2 * Math.PI.toFloat() * 280f * t)
                    }
                    val (voicedProb, _) = run(voiced, zeroState)
                    assertTrue(voicedProb.isFinite())
                    assertTrue(voicedProb in 0f..1f)
                }
            }
        }
    }
}
