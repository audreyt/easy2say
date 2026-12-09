package org.audreyt.v2s.android.ml

import android.content.Context
import java.io.File

/**
 * Sortformer diarization provisioning (user-provisioned weights, same
 * pattern as Taigi). Expected files are defined by
 * `docs/android-diarization.md`; until the export recipe lands, only the
 * status surface exists — the engine never waits on it.
 */
object SortformerProvisioning {
    const val WEIGHTS_DIR = "diarization"
    const val MANIFEST_FILE = "diarization_manifest.json"

    sealed interface Status {
        data class Ready(val files: List<String>) : Status
        data class Missing(val detail: String) : Status
        data class Corrupt(val detail: String) : Status
    }

    fun status(context: Context): Status {
        val dir = File(context.filesDir, WEIGHTS_DIR)
        val manifest = File(dir, MANIFEST_FILE)
        if (!manifest.isFile) {
            return Status.Missing(
                "Diarization weights are not installed (see docs/android-diarization.md). " +
                    "Captions continue without speaker labels."
            )
        }
        val manifestJson = manifest.readText(Charsets.UTF_8)
        val entryPattern = Regex("\"([^\"]+)\"\\s*:\\s*\"([0-9a-fA-F]{64})\"")
        val names = entryPattern.findAll(manifestJson.substringAfter("\"files\""))
            .map { it.groupValues[1] }.toList()
        val files = names.associateWith { File(dir, it).let { file -> if (file.isFile) file.readBytes() else null } }
        if (files.values.any { it == null }) {
            return Status.Missing("diarization manifest lists files not present in $WEIGHTS_DIR/")
        }
        @Suppress("UNCHECKED_CAST")
        val failures = ModelProvisioning.verifyManifest(manifestJson, files as Map<String, ByteArray>)
        if (failures.isNotEmpty()) {
            return Status.Corrupt("diarization integrity failed for ${failures.joinToString()}")
        }
        return Status.Ready(names)
    }
}
