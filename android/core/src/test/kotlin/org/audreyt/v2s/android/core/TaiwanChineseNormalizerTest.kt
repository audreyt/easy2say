package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Test

class TaiwanChineseNormalizerTest {
    private val phrases: String by lazy { TestAssets.readText("taigi/TWPhrases.txt") }

    @Test
    fun realTableFixesTaiwanTerms() {
        // Identity converter: inputs are already Traditional (the ICU
        // Hans→Hant step is covered by scriptConverterRunsFirst).
        val normalizer = TaiwanChineseNormalizer(phrases) { it }
        assertEquals("網路", normalizer.normalize("網絡"))
        assertEquals("即時", normalizer.normalize("實時"))
        assertEquals("超音波檢查", normalizer.normalize("B超檢查"))
        // Untouched text passes through.
        assertEquals("你好世界", normalizer.normalize("你好世界"))
    }

    @Test
    fun firstTargetWinsAndNeverCascades() {
        val normalizer = TaiwanChineseNormalizer(phrases) { it }
        // 異亮氨酸 has two targets; the first (s2twp preferred) wins.
        assertEquals("異白胺酸", normalizer.normalize("異亮氨酸"))
        // A replacement that is itself a source is not re-scanned.
        assertEquals("網路", normalizer.normalize("網絡"))
    }

    @Test
    fun longestMatchWinsOverPrefix() {
        val table = "abc\tABC\nab\tAB\n"
        val normalizer = TaiwanChineseNormalizer(table) { it }
        assertEquals("ABC", normalizer.normalize("abc"))
        assertEquals("ABd", normalizer.normalize("abd"))
    }

    @Test
    fun scriptConverterRunsFirst() {
        val table = "軟體\t軟體\n"
        var converted = ""
        val normalizer = TaiwanChineseNormalizer(table) {
            converted = it
            it.replace("软件", "軟體")
        }
        assertEquals("軟體", normalizer.normalize("软件"))
        assertEquals("软件", converted)
    }

    @Test
    fun commentsAndMalformedLinesAreSkipped() {
        val table = "# comment\n\nno-tab-here\nok\tOK\n"
        val normalizer = TaiwanChineseNormalizer(table) { it }
        assertEquals("OK", normalizer.normalize("ok"))
        assertEquals("no-tab-here", normalizer.normalize("no-tab-here"))
    }
}
