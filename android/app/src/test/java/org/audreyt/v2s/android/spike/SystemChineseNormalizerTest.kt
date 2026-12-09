package org.audreyt.v2s.android.spike

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class SystemChineseNormalizerTest {
    private val normalizer = SystemChineseNormalizer(
        toTraditional = { it.replace("打印机", "打印機") },
        toSimplified = { it.replace("打印機", "打印机") },
        loadTaiwanPhrases = { File("src/main/assets/taigi/TWPhrases.txt").readText() },
    )

    @Test
    fun taiwanTargetLocalizesAfterScriptConversion() {
        assertEquals("印表機", normalizer.normalize("打印机", "zh-TW"))
    }

    @Test
    fun explicitTaiwanTraditionalTargetLocalizesAlreadyTraditionalWording() {
        assertEquals("網路", normalizer.normalize("網絡", "zh-Hant-TW"))
    }

    @Test
    fun preservesAlreadyTaiwanWording() {
        assertEquals("使用網路印表機", normalizer.normalize("使用網路印表機", "zh-TW"))
    }

    @Test
    fun preservesNonChineseTargetText() {
        assertEquals("Printer: 打印機", normalizer.normalize("Printer: 打印機", "en-US"))
    }

    @Test
    fun simplifiedTargetKeepsScriptConversionWithoutTaiwanWording() {
        assertEquals("打印机", normalizer.normalize("打印機", "zh-CN"))
    }

    @Test
    fun explicitSimplifiedScriptTakesPrecedenceOverTaiwanRegion() {
        assertEquals("打印机", normalizer.normalize("打印機", "zh-Hans-TW"))
    }

    @Test
    fun hongKongTargetKeepsScriptConversionWithoutTaiwanWording() {
        assertEquals("打印機", normalizer.normalize("打印机", "zh-Hant-HK"))
    }
}
