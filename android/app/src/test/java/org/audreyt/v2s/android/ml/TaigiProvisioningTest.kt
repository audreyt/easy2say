package org.audreyt.v2s.android.ml

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaigiProvisioningTest {
    private fun assetFile(name: String): File {
        val candidates = listOf(
            File("src/main/assets/taigi/$name"),
            File("app/src/main/assets/taigi/$name"),
            File("/Users/au/w/easy2say/android/app/src/main/assets/taigi/$name"),
        )
        return candidates.firstOrNull { it.isFile } ?: error("asset $name not found")
    }

    @Test
    fun provisionedManifestVerifies() {
        val manifest = assetFile("manifest.json").readText(Charsets.UTF_8)
        val files = listOf("vocab.json", "merges.txt", "added_tokens.json", "TWPhrases.txt")
            .associateWith { assetFile(it).readBytes() }
        assertTrue(TaigiProvisioning.verifyManifest(manifest, files).isEmpty())
    }

    @Test
    fun tamperedFileFails() {
        val manifest = assetFile("manifest.json").readText(Charsets.UTF_8)
        val files = listOf("vocab.json", "merges.txt", "added_tokens.json", "TWPhrases.txt")
            .associateWith { assetFile(it).readBytes() }
            .toMutableMap()
        files["merges.txt"] = "tampered".toByteArray()
        assertEquals(listOf("merges.txt"), TaigiProvisioning.verifyManifest(manifest, files))
    }

    @Test
    fun emptyManifestFailsLoudly() {
        assertEquals(
            listOf("<manifest has no file entries>"),
            TaigiProvisioning.verifyManifest("{}", emptyMap()),
        )
    }
}
