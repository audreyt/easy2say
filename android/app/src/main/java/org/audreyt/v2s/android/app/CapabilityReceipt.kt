package org.audreyt.v2s.android.app

/**
 * Capability receipt: a JSON snapshot of everything the app's on-device
 * behavior depends on, for OEM coverage tracking. The speech/translation
 * sections reuse the controllers' human-readable reports verbatim (they
 * already list installed/supported/pending models); the rest is structured.
 *
 * Pure assembly for JVM testability; the activity supplies the inputs and
 * writes the file.
 */
object CapabilityReceipt {
    data class Device(
        val manufacturer: String,
        val model: String,
        val fingerprint: String,
        val sdk: Int,
    )

    data class Inputs(
        val device: Device,
        val speechReport: String,
        val translationReport: String,
        val ortAvailable: Boolean,
        val ortDetail: String,
        val sileroModelSha256: String?,
        val taigiTextAssetsSha256: Map<String, String>,
        val taigiWeights: String,
        val diarizationWeights: String,
    )

    fun build(inputs: Inputs, nowMillis: Long = System.currentTimeMillis()): String {
        fun field(name: String, value: String) = "  \"$name\": \"${escape(value)}\""
        val lines = ArrayList<String>()
        lines.add("{")
        lines.add(field("schema", "v2s-capability-receipt/1") + ",")
        lines.add("  \"captured_at_millis\": $nowMillis,")
        lines.add("  \"device\": {")
        lines.add(field("manufacturer", inputs.device.manufacturer) + ",")
        lines.add(field("model", inputs.device.model) + ",")
        lines.add(field("fingerprint", inputs.device.fingerprint) + ",")
        lines.add("    \"sdk\": ${inputs.device.sdk}")
        lines.add("  },")
        lines.add(field("speech", inputs.speechReport) + ",")
        lines.add(field("translation", inputs.translationReport) + ",")
        lines.add("  \"vad\": {")
        lines.add("    \"ort_available\": ${inputs.ortAvailable},")
        lines.add(field("ort_detail", inputs.ortDetail) + ",")
        lines.add(field("silero_model_sha256", inputs.sileroModelSha256 ?: "missing"))
        lines.add("  },")
        lines.add("  \"taigi\": {")
        val taigiFields = inputs.taigiTextAssetsSha256.entries
            .sortedBy { it.key }
            .map { (name, sha) -> field("text_asset_$name", sha) } +
            field("weights", inputs.taigiWeights)
        taigiFields.forEachIndexed { index, entry ->
            lines.add(entry + if (index < taigiFields.size - 1) "," else "")
        }
        lines.add("  },")
        lines.add("  \"diarization\": {")
        lines.add(field("weights", inputs.diarizationWeights))
        lines.add("  }")
        lines.add("}")
        return lines.joinToString("\n")
    }

    private fun escape(value: String): String {
        val out = StringBuilder(value.length + 16)
        for (c in value) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
            }
        }
        return out.toString()
    }
}
