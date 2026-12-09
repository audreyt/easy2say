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
     * Breaks `text` into end-exclusive grapheme ranges fitting `width` when
     * possible, advancing at least one grapheme per line. Ranges partition the
     * text (joined, they equal `text`); empty text yields no ranges.
     */
    fun breakLines(text: String, width: Double): List<CharRange>
}

private const val KINSOKU_NO_START = "、。，．：；！？·‧・ー々」』】〕〗〙〛〉》）］｝”’"
private const val KINSOKU_NO_END = "「『【〔〖〘〚〈《（［｛“‘"

/**
 * Picks the nearest legal wrap at or before [fittedEnd], which must already
 * advance past [start]. If none fits, keep [fittedEnd] to make progress.
 */
fun kinsokuBreakEnd(chars: List<String>, start: Int, fittedEnd: Int): Int {
    if (fittedEnd == chars.size) return fittedEnd
    // The marks are BMP characters: check the base of each adjacent grapheme
    // without splitting it from any combining marks.
    for (end in fittedEnd downTo (start + 1)) {
        if (chars[end - 1][0] !in KINSOKU_NO_END && chars[end][0] !in KINSOKU_NO_START) return end
    }
    return fittedEnd
}

/** Deterministic stub: every line holds at most [charsPerLine] graphemes. */
class FixedWidthFontMetrics(
    val charsPerLine: Int,
    override val lineHeight: Double,
    override val key: String = "fixed-$charsPerLine-$lineHeight",
) : CaptionFontMetrics {
    override fun breakLines(text: String, width: Double): List<CharRange> {
        val chars = GraphemeString.of(text).chars
        val count = chars.size
        if (count == 0) return emptyList()
        if (width <= 0 || charsPerLine <= 0) return listOf(CharRange(0, count))
        val ranges = ArrayList<CharRange>()
        var start = 0
        while (start < count) {
            val end = kinsokuBreakEnd(chars, start, minOf(start + charsPerLine, count))
            ranges.add(CharRange(start, end))
            start = end
        }
        return ranges
    }
}
