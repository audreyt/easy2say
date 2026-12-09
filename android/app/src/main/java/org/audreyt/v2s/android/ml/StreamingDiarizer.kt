package org.audreyt.v2s.android.ml

/**
 * Streaming speaker diarization behind the caption engine. Implementations
 * feed 16 kHz mono audio (every buffer, in order — the timeline is indexed
 * by samples fed) and attribute capture-time ranges to stable display
 * indices (0 = first speaker heard).
 *
 * The Sortformer ONNX backend is future work (see
 * `docs/android-diarization.md`); the engine row/badge path and the
 * driver attribution hook are already wired and tested.
 */
interface StreamingDiarizer {
    /** Starts or restarts the timeline at zero. */
    fun start()

    /** Feeds one mono buffer (16 kHz unless stated otherwise). */
    fun append(samples: FloatArray, sampleRateHz: Int = 16_000)

    /** Display index for [startMs, endMs), or null when unattributed. */
    fun dominantSpeakerIndex(startMs: Int, endMs: Int): Int?

    /** Releases buffers and the model session. */
    fun stop()
}
