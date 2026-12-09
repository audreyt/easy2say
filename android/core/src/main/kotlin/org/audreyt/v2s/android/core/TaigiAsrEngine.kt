package org.audreyt.v2s.android.core

/**
 * Full-inference backend behind [TaigiAsrEngine]: mel spectrogram in,
 * generated token IDs out (SOT/EOT excluded). On device this is an ONNX
 * Runtime encoder/decoder pair (see `OrtWhisperBackend`); tests script it.
 */
fun interface WhisperBackend {
    /** mel: [80][frames≤3000]; returns generated token IDs. */
    fun transcribeMel(mel: Array<FloatArray>): IntArray
}

sealed interface TaigiError {
    /** Fixed 30 s window (one Whisper context); longer audio must be split. */
    data class AudioTooLong(val samples: Int) : TaigiError
    data object EmptyAudio : TaigiError
    data object EmptyTranscript : TaigiError
    data class InferenceFailed(val message: String) : TaigiError
}

class TaigiException(val error: TaigiError) : Exception(error.toString())

/**
 * Taigi speech → Mandarin-character transcription, mirroring iOS
 * `TaigiASREngine`: mel frontend → backend → BPE decode → whitespace
 * cleanup → Taiwan normalization. The model deliberately emits Mandarin
 * Chinese characters, NOT native Taibun — the UI must label it
 * 台語（華文轉寫）.
 *
 * Blocking by design; callers run it off the main thread.
 */
class TaigiAsrEngine(
    private val backend: WhisperBackend,
    private val tokenizer: WhisperTokenizer,
    private val normalizer: TaiwanChineseNormalizer,
) {
    fun transcribe(audio: FloatArray): String {
        if (audio.isEmpty()) throw TaigiException(TaigiError.EmptyAudio)
        if (audio.size > WhisperMel.N_SAMPLES) {
            throw TaigiException(TaigiError.AudioTooLong(audio.size))
        }
        val mel = WhisperMel.logMelSpectrogram(audio)
        val ids = try {
            backend.transcribeMel(mel)
        } catch (error: Exception) {
            throw TaigiException(TaigiError.InferenceFailed(error.message ?: "unknown"))
        }
        val text = tokenizer.decode(ids.toList())
            .replace("\n", " ")
            .trimWhitespaceAndNewlines()
        if (text.isEmpty()) throw TaigiException(TaigiError.EmptyTranscript)
        return normalizer.normalize(text)
    }
}
