package org.audreyt.v2s.android.ml

/**
 * Shared helpers for user-provisioned model files (Taigi weights,
 * diarization weights): manifest integrity over sha256 file maps.
 */
object ModelProvisioning {
    /**
     * Pure manifest check: `{"files": {name: sha256}}` against file bytes.
     * Returns the names that are missing or mismatched.
     */
    fun verifyManifest(manifestJson: String, files: Map<String, ByteArray>): List<String> {
        val failures = ArrayList<String>()
        val filesBody = manifestJson.substringAfter("\"files\"")
        val entryPattern = Regex("\"([^\"]+)\"\\s*:\\s*\"([0-9a-fA-F]{64})\"")
        val expected = entryPattern.findAll(filesBody).associate { it.groupValues[1] to it.groupValues[2] }
        if (expected.isEmpty()) return listOf("<manifest has no file entries>")
        for ((name, sha) in expected) {
            val bytes = files[name]
            if (bytes == null || !sha256Hex(bytes).equals(sha, ignoreCase = true)) {
                failures.add(name)
            }
        }
        return failures
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
