package org.audreyt.v2s.android.ml

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import org.audreyt.v2s.android.core.TaigiAsrEngine
import org.audreyt.v2s.android.core.TaigiException
import org.audreyt.v2s.android.core.VadFraming
import kotlin.concurrent.thread

/**
 * Taigi capture: VAD-gated 16 kHz mic segments → [TaigiAsrEngine] →
 * transcripts. Replaces the `SpeechRecognizer` path in `nan` mode (system
 * speech services don't cover Taigi); Silero VAD runs inline on the same
 * buffers, so no second tap is needed.
 *
 * Capture and transcription run on separate threads: VAD-gated segments
 * queue while a previous window still decodes. Callbacks fire on worker
 * threads; the activity posts them to the UI.
 */
class TaigiCaptureSession(
    private val vadEngine: SileroVadEngine,
    private val asrEngine: TaigiAsrEngine,
    private val onTranscript: (text: String, startMs: Int, endMs: Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    companion object {
        /** Segments shorter than this are dropped as noise. */
        const val MIN_SEGMENT_MS = 800
        /** Segments cap here (well under the 30 s engine window). */
        const val MAX_SEGMENT_MS = 20_000
        /** Trailing silence tolerated before a segment closes. */
        const val HANGOVER_MS = 400
    }

    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var transcribeThread: Thread? = null
    private var recorder: AudioRecord? = null
    private val queue = LinkedBlockingQueue<Segment>()
    private var fedSamples = 0L

    private data class Segment(val audio: FloatArray, val startMs: Int, val endMs: Int)
    private val POISON = Segment(FloatArray(0), -1, -1)

    /** Starts capture; false when the mic could not be opened. */
    fun start(): Boolean {
        if (running.getAndSet(true)) return true
        queue.clear()
        fedSamples = 0
        val record = openRecorder()
        if (record == null) {
            running.set(false)
            onError("Microphone unavailable for Taigi capture.")
            return false
        }
        recorder = record
        transcribeThread = thread(name = "v2s-taigi-decode", isDaemon = true) { transcribeLoop() }
        captureThread = thread(name = "v2s-taigi-capture", isDaemon = true) { captureLoop(record) }
        return true
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            recorder?.stop()
        } catch (_: IllegalStateException) {
            // Already stopped; release below is the definitive cleanup.
        }
        captureThread?.join(2000)
        queue.offer(POISON)
        transcribeThread?.join(5000)
        captureThread = null
        transcribeThread = null
        recorder?.release()
        recorder = null
    }

    val isRunning: Boolean get() = running.get()

    private fun openRecorder(): AudioRecord? {
        val sampleRate = VadFraming.SAMPLE_RATE_HZ
        for (encoding in listOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)) {
            val minBytes = try {
                AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, encoding)
            } catch (_: IllegalArgumentException) {
                continue
            }
            if (minBytes <= 0) continue
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate, AudioFormat.CHANNEL_IN_MONO, encoding,
                    maxOf(minBytes, sampleRate * 4),
                )
            } catch (_: IllegalArgumentException) {
                continue
            } catch (_: UnsupportedOperationException) {
                continue
            } catch (_: SecurityException) {
                return null
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                continue
            }
            return record
        }
        return null
    }

    private fun captureLoop(record: AudioRecord) {
        val floatMode = record.audioFormat == AudioFormat.ENCODING_PCM_FLOAT
        val framesPerRead = 1024
        val floatBuffer = FloatArray(framesPerRead)
        val shortBuffer = ShortArray(framesPerRead)
        val converted = FloatArray(framesPerRead)
        try {
            record.startRecording()
        } catch (error: IllegalStateException) {
            onError("Taigi capture failed to start (${error.message}).")
            running.set(false)
            return
        }
        val segment = ArrayList<Float>()
        var segmentStartMs = 0
        var silenceMs = 0
        var inSpeech = false
        while (running.get()) {
            val read = if (floatMode) {
                record.read(floatBuffer, 0, framesPerRead, AudioRecord.READ_BLOCKING)
            } else {
                record.read(shortBuffer, 0, framesPerRead, AudioRecord.READ_BLOCKING)
            }
            if (read == AudioRecord.ERROR_INVALID_OPERATION) {
                onError("Taigi capture lost the recorder.")
                running.set(false)
                return
            }
            if (read <= 0) continue
            val samples: FloatArray
            if (floatMode) {
                samples = floatBuffer
            } else {
                for (i in 0 until read) converted[i] = shortBuffer[i] / 32768f
                samples = converted
            }
            val startMs = (fedSamples * 1000 / VadFraming.SAMPLE_RATE_HZ).toInt()
            fedSamples += read
            val signal = vadEngine.process(samples, read)
            val readMs = read * 1000 / VadFraming.SAMPLE_RATE_HZ
            if (!inSpeech && signal.didOnset) {
                inSpeech = true
                segmentStartMs = startMs
                silenceMs = 0
            }
            if (inSpeech) {
                for (i in 0 until read) segment.add(samples[i])
                if (!signal.isSpeech) silenceMs += readMs else silenceMs = 0
                val lengthMs = (fedSamples * 1000 / VadFraming.SAMPLE_RATE_HZ).toInt() - segmentStartMs
                if ((!signal.isSpeech && silenceMs >= HANGOVER_MS) || lengthMs >= MAX_SEGMENT_MS) {
                    inSpeech = false
                    if (lengthMs >= MIN_SEGMENT_MS) {
                        queue.offer(Segment(segment.toFloatArray(), segmentStartMs,
                            (fedSamples * 1000 / VadFraming.SAMPLE_RATE_HZ).toInt()))
                    }
                    segment.clear()
                }
            }
        }
        // Flush a trailing open segment on stop.
        if (segment.isNotEmpty()) {
            val lengthMs = (fedSamples * 1000 / VadFraming.SAMPLE_RATE_HZ).toInt() - segmentStartMs
            if (lengthMs >= MIN_SEGMENT_MS) {
                queue.offer(Segment(segment.toFloatArray(), segmentStartMs,
                    (fedSamples * 1000 / VadFraming.SAMPLE_RATE_HZ).toInt()))
            }
        }
    }

    private fun transcribeLoop() {
        while (true) {
            val segment = queue.take()
            if (segment === POISON) return
            try {
                val text = asrEngine.transcribe(segment.audio)
                onTranscript(text, segment.startMs, segment.endMs)
            } catch (error: TaigiException) {
                // Empty transcripts on noise segments are routine; surface
                // only real failures.
                if (error.error !is org.audreyt.v2s.android.core.TaigiError.EmptyTranscript) {
                    onError("Taigi transcription failed: ${error.error}")
                }
            } catch (error: Exception) {
                onError("Taigi transcription failed (${error.message}).")
            }
        }
    }
}
