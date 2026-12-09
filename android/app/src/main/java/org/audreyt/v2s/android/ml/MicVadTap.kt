package org.audreyt.v2s.android.ml

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean
import org.audreyt.v2s.android.core.VADEdge
import org.audreyt.v2s.android.core.VadFraming
import kotlin.concurrent.thread

/**
 * Microphone tap feeding [SileroVadEngine] on its own thread.
 *
 * Android's `SpeechRecognizer` exposes no audio tap, so VAD runs on a
 * parallel `AudioRecord` (16 kHz mono). This normally coexists with the
 * recognizer's own capture; when the mic is unavailable the tap reports
 * failure and the activity falls back to recognizer speech-bounds edges.
 *
 * Requires `RECORD_AUDIO` (already granted for speech recognition).
 * All engine calls happen on the tap thread.
 */
class MicVadTap(
    private val engine: SileroVadEngine,
    private val onEdge: (VADEdge) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var recorder: AudioRecord? = null

    /** Starts capture; false when the mic could not be opened (use fallback). */
    fun start(): Boolean {
        if (running.getAndSet(true)) return true
        val record = openRecorder()
        if (record == null) {
            running.set(false)
            onError("Microphone tap unavailable (in use or blocked); VAD falls back to recognizer bounds.")
            return false
        }
        recorder = record
        worker = thread(name = "v2s-mic-vad", isDaemon = true) { loop(record) }
        return true
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            recorder?.stop()
        } catch (_: IllegalStateException) {
            // Already stopped; release below is the definitive cleanup.
        }
        worker?.join(2000)
        worker = null
        recorder?.release()
        recorder = null
    }

    val isRunning: Boolean get() = running.get()

    private fun openRecorder(): AudioRecord? {
        val sampleRate = VadFraming.SAMPLE_RATE_HZ
        val channel = AudioFormat.CHANNEL_IN_MONO
        // Prefer float samples; fall back to 16-bit PCM with conversion.
        for (encoding in listOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)) {
            val minBytes = try {
                AudioRecord.getMinBufferSize(sampleRate, channel, encoding)
            } catch (_: IllegalArgumentException) {
                continue
            }
            if (minBytes <= 0) continue
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    channel,
                    encoding,
                    // ~1 s buffer: recommender minimums are small and the VAD
                    // tolerates latency far better than overruns.
                    maxOf(minBytes, sampleRate * 4),
                )
            } catch (_: IllegalArgumentException) {
                continue
            } catch (_: UnsupportedOperationException) {
                continue
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                continue
            }
            return record
        }
        return null
    }

    private fun loop(record: AudioRecord) {
        val floatMode = record.audioFormat == AudioFormat.ENCODING_PCM_FLOAT
        val framesPerRead = 1024
        val floatBuffer = FloatArray(framesPerRead)
        val shortBuffer = ShortArray(framesPerRead)
        val converted = FloatArray(framesPerRead)
        try {
            record.startRecording()
        } catch (error: IllegalStateException) {
            onError("Microphone tap failed to start (${error.message}); VAD falls back to recognizer bounds.")
            running.set(false)
            return
        }
        var announced = false
        while (running.get()) {
            val read = if (floatMode) {
                record.read(floatBuffer, 0, framesPerRead, AudioRecord.READ_BLOCKING)
            } else {
                record.read(shortBuffer, 0, framesPerRead, AudioRecord.READ_BLOCKING)
            }
            if (read < 0) {
                if (read == AudioRecord.ERROR_INVALID_OPERATION) {
                    onError("Microphone tap lost the recorder; VAD falls back to recognizer bounds.")
                    running.set(false)
                    return
                }
                continue
            }
            if (read == 0) continue
            if (!announced) {
                announced = true
                onStarted()
            }
            val signal = if (floatMode) {
                engine.process(floatBuffer, read)
            } else {
                for (i in 0 until read) converted[i] = shortBuffer[i] / 32768f
                engine.process(converted, read)
            }
            if (signal.didOnset) onEdge(VADEdge.ONSET)
            if (signal.didOffset) onEdge(VADEdge.OFFSET)
        }
    }

    /** First successful audio read; default no-op, override for status UI. */
    var onStarted: () -> Unit = {}
}
