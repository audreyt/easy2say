package org.audreyt.v2s.android.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * Whisper log-Mel frontend (80 bins, 16 kHz, 25 ms window / 10 ms hop),
 * matching HuggingFace `WhisperFeatureExtractor` sample-for-sample:
 * periodic Hann window, reflect-padded centered STFT, power spectrum,
 * Slaney mel filterbank, log10 floor 1e-10, (max − 8) clamp, (x + 4) / 4.
 * Validated against reference goldens in `WhisperMelTest`.
 *
 * Performance: a direct 400-point DFT per frame (~1 Gflop per 30 s window).
 * Correctness first — a streaming/NEON rewrite is the optimization path,
 * and these goldens pin its contract.
 */
object WhisperMel {
    const val SAMPLE_RATE_HZ = 16_000
    const val N_FFT = 400
    const val HOP_LENGTH = 160
    const val N_MELS = 80
    const val N_SAMPLES = 480_000
    const val N_FRAMES = 3000
    const val N_FREQ_BINS = N_FFT / 2 + 1

    /**
     * Log-mel spectrogram of one window: [mel][frame], 80 × ≤3000.
     * Audio longer than 30 s keeps its head; shorter audio is right-padded
     * with zeros (same convention as the reference extractor).
     */
    fun logMelSpectrogram(samples: FloatArray): Array<FloatArray> {
        val windowed = DoubleArray(N_SAMPLES) { if (it < samples.size) samples[it].toDouble() else 0.0 }
        val padded = reflectPad(windowed, N_FFT / 2)
        val frameCount = 1 + (padded.size - N_FFT) / HOP_LENGTH
        val frames = min(frameCount, N_FRAMES)
        val power = Array(frames) { DoubleArray(N_FREQ_BINS) }
        val frame = DoubleArray(N_FFT)
        for (f in 0 until frames) {
            val start = f * HOP_LENGTH
            for (n in 0 until N_FFT) frame[n] = padded[start + n] * hann(n)
            dftPower(frame, power[f])
        }
        val logMel = Array(N_MELS) { FloatArray(frames) }
        var globalMax = Double.NEGATIVE_INFINITY
        for (f in 0 until frames) {
            for (m in 0 until N_MELS) {
                var sum = 0.0
                val filter = melFilters[m]
                val spectrum = power[f]
                for (b in 0 until N_FREQ_BINS) sum += filter[b] * spectrum[b]
                val value = log10(max(sum, 1e-10))
                logMel[m][f] = value.toFloat()
                if (value > globalMax) globalMax = value
            }
        }
        val floor = globalMax - 8.0
        for (m in 0 until N_MELS) {
            for (f in 0 until frames) {
                logMel[m][f] = ((max(logMel[m][f].toDouble(), floor) + 4.0) / 4.0).toFloat()
            }
        }
        return logMel
    }

    /** Periodic Hann window: np.hanning(N_FFT + 1)[:-1]. */
    private fun hann(n: Int): Double = 0.5 - 0.5 * cos(2.0 * PI * n / N_FFT)

    /** NumPy 'reflect' padding (mirrored around the edge, edge excluded). */
    private fun reflectPad(input: DoubleArray, width: Int): DoubleArray {
        val out = DoubleArray(input.size + 2 * width)
        for (i in 0 until width) out[i] = input[width - i]
        input.copyInto(out, width)
        for (i in 0 until width) out[width + input.size + i] = input[input.size - 2 - i]
        return out
    }

    /** One-sided power spectrum of a windowed 400-sample frame. */
    private fun dftPower(frame: DoubleArray, out: DoubleArray) {
        for (k in 0 until N_FREQ_BINS) {
            var re = 0.0
            var im = 0.0
            val cosRow = dftCos[k]
            val sinRow = dftSin[k]
            for (n in 0 until N_FFT) {
                val x = frame[n]
                re += x * cosRow[n]
                im -= x * sinRow[n]
            }
            out[k] = re * re + im * im
        }
    }

    private val dftCos: Array<DoubleArray> by lazy {
        Array(N_FREQ_BINS) { k -> DoubleArray(N_FFT) { n -> cos(2.0 * PI * k * n / N_FFT) } }
    }

    private val dftSin: Array<DoubleArray> by lazy {
        Array(N_FREQ_BINS) { k -> DoubleArray(N_FFT) { n -> kotlin.math.sin(2.0 * PI * k * n / N_FFT) } }
    }

    /** Slaney mel filterbank, (mel, freqBin), with area normalization. */
    private val melFilters: Array<DoubleArray> by lazy {
        val minMel = hertzToMel(0.0)
        val maxMel = hertzToMel(SAMPLE_RATE_HZ / 2.0)
        val melFreqs = DoubleArray(N_MELS + 2) { minMel + (maxMel - minMel) * it / (N_MELS + 1) }
        val filterFreqs = DoubleArray(N_MELS + 2) { melToHertzFromMel(melFreqs[it]) }
        val fftFreqs = DoubleArray(N_FREQ_BINS) { SAMPLE_RATE_HZ / 2.0 * it / (N_FREQ_BINS - 1) }
        // Triangularize in Hz space (librosa/torchaudio convention).
        val filters = Array(N_MELS) { DoubleArray(N_FREQ_BINS) }
        for (m in 0 until N_MELS) {
            val left = filterFreqs[m]
            val center = filterFreqs[m + 1]
            val right = filterFreqs[m + 2]
            for (b in 0 until N_FREQ_BINS) {
                val hz = fftFreqs[b]
                val down = (right - hz) / (right - center)
                val up = (hz - left) / (center - left)
                filters[m][b] = max(0.0, min(down, up))
            }
        }
        // Slaney area normalization: constant energy per channel.
        for (m in 0 until N_MELS) {
            val enorm = 2.0 / (filterFreqs[m + 2] - filterFreqs[m])
            for (b in 0 until N_FREQ_BINS) filters[m][b] *= enorm
        }
        filters
    }

    private fun melToHertzFromMel(mel: Double): Double {
        val minLogHertz = 1000.0
        val minLogMel = 15.0
        val logstep = ln(6.4) / 27.0
        return if (mel >= minLogMel) {
            minLogHertz * kotlin.math.exp(logstep * (mel - minLogMel))
        } else {
            200.0 * mel / 3.0
        }
    }

    private fun hertzToMel(hz: Double): Double {
        val minLogHertz = 1000.0
        val minLogMel = 15.0
        val logstep = 27.0 / ln(6.4)
        return if (hz >= minLogHertz) {
            minLogMel + ln(hz / minLogHertz) * logstep
        } else {
            3.0 * hz / 200.0
        }
    }
}
