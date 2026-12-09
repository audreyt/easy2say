package org.audreyt.v2s.android.core

import java.io.File

/** Resolves provisioned Android assets + fixtures from JVM unit tests. */
object TestAssets {
    private fun resolve(relative: String): File {
        val candidates = listOf(
            File("../app/src/main/assets/$relative"),
            File("android/app/src/main/assets/$relative"),
            File("/Users/au/w/easy2say/android/app/src/main/assets/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("$relative not found; run the provisioning script")
    }

    fun readText(relative: String): String = resolve(relative).readText(Charsets.UTF_8)

    fun readBytes(relative: String): ByteArray = resolve(relative).readBytes()
}
