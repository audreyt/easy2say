package org.audreyt.v2s.android.core

/**
 * Line-breaking source of truth for the viewport. On Apple platforms this is
 * CoreText; on Android the app injects a `Paint`-based implementation while
 * tests use [FixedWidthFontMetrics]. Either way the viewport projects these
 * ranges and views draw them verbatim.
 */
interface CaptionFontMetrics {
    /** Stable identity so layout-cache keys stay comparable. */
    val key: String
    val lineHeight: Double

    /**
     * Breaks `text` into end-exclusive grapheme ranges of at most `width`.
     * Ranges partition the text (joined, they equal `text`); empty text
     * yields no ranges.
     */
    fun breakLines(text: String, width: Double): List<CharRange>
}

/** Deterministic stub: every line holds at most [charsPerLine] graphemes. */
class FixedWidthFontMetrics(
    val charsPerLine: Int,
    override val lineHeight: Double,
    override val key: String = "fixed-$charsPerLine-$lineHeight",
) : CaptionFontMetrics {
    override fun breakLines(text: String, width: Double): List<CharRange> {
        val count = GraphemeString.of(text).length
        if (count == 0) return emptyList()
        if (width <= 0 || charsPerLine <= 0) return listOf(CharRange(0, count))
        val ranges = ArrayList<CharRange>()
        var start = 0
        while (start < count) {
            val end = minOf(start + charsPerLine, count)
            ranges.add(CharRange(start, end))
            start = end
        }
        return ranges
    }
}
