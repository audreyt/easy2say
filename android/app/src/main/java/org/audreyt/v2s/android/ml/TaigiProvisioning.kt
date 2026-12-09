package org.audreyt.v2s.android.ml

import android.content.Context
import android.content.res.AssetManager
import java.io.File

/**
 * Taigi model provisioning. Small text assets (tokenizer + phrase table)
 * ship in the APK and are integrity-checked against their manifest at load;
 * the large ONNX weights are user-provisioned (see
 * `docs/android-taigi-weights.md`) and live in app files, never in the APK.
 */
object TaigiProvisioning {
    const val TEXT_ASSET_DIR = "taigi"
    const val WEIGHTS_DIR = "taigi"
    const val ENCODER_FILE = "encoder.onnx"
    const val DECODER_FILE = "decoder.onnx"
    const val WEIGHTS_MANIFEST_FILE = "weights_manifest.json"

    data class TextAssets(
        val vocabJson: String,
        val mergesTxt: String,
        val addedTokensJson: String,
        val phrasesTxt: String,
    )

    sealed interface WeightStatus {
        /** Weights verified and ready for [OrtWhisperBackend]. */
        data class Ready(val encoderBytes: Long, val decoderBytes: Long) : WeightStatus
        /** No weights provisioned; [detail] tells the user how. */
        data class Missing(val detail: String) : WeightStatus
        /** Files present but failed integrity (expected shas in the manifest). */
        data class Corrupt(val detail: String) : WeightStatus
    }

    /** Loads + integrity-checks the bundled text assets. */
    fun loadTextAssets(assets: AssetManager): TextAssets {
        fun read(name: String): String =
            assets.open("$TEXT_ASSET_DIR/$name").use { it.readBytes().toString(Charsets.UTF_8) }
        val manifest = read("manifest.json")
        val files = mapOf(
            "vocab.json" to read("vocab.json"),
            "merges.txt" to read("merges.txt"),
            "added_tokens.json" to read("added_tokens.json"),
            "TWPhrases.txt" to read("TWPhrases.txt"),
        )
        val failures = verifyManifest(manifest, files.mapValues { it.value.toByteArray(Charsets.UTF_8) })
        require(failures.isEmpty()) { "Taigi text assets failed integrity: $failures" }
        return TextAssets(files.getValue("vocab.json"), files.getValue("merges.txt"),
            files.getValue("added_tokens.json"), files.getValue("TWPhrases.txt"))
    }

    /**
     * Pure manifest check: `{"files": {name: sha256}}` against file bytes.
     * Returns the names that are missing or mismatched.
     */
    fun verifyManifest(manifestJson: String, files: Map<String, ByteArray>): List<String> =
        ModelProvisioning.verifyManifest(manifestJson, files)

    /** Weight status for [OrtWhisperBackend]; verifies shas when present. */
    fun weightStatus(context: Context): WeightStatus {
        val dir = File(context.filesDir, WEIGHTS_DIR)
        val encoder = File(dir, ENCODER_FILE)
        val decoder = File(dir, DECODER_FILE)
        val manifest = File(dir, WEIGHTS_MANIFEST_FILE)
        if (!encoder.isFile || !decoder.isFile || !manifest.isFile) {
            return WeightStatus.Missing(
                "Taigi weights are not installed. Export encoder.onnx + decoder.onnx " +
                    "per docs/android-taigi-weights.md and place them with " +
                    "weights_manifest.json in the app's taigi/ files directory."
            )
        }
        val failures = verifyManifest(
            manifest.readText(Charsets.UTF_8),
            mapOf(ENCODER_FILE to encoder.readBytes(), DECODER_FILE to decoder.readBytes()),
        )
        if (failures.isNotEmpty()) {
            return WeightStatus.Corrupt("weight integrity failed for ${failures.joinToString()}")
        }
        return WeightStatus.Ready(encoder.length(), decoder.length())
    }

    fun loadWeights(context: Context): Pair<ByteArray, ByteArray> {
        val dir = File(context.filesDir, WEIGHTS_DIR)
        return File(dir, ENCODER_FILE).readBytes() to File(dir, DECODER_FILE).readBytes()
    }
}
