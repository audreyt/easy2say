package org.audreyt.v2s.android.app

import android.graphics.Paint
import android.graphics.Typeface
import org.audreyt.v2s.android.core.CaptionFontMetrics
import org.audreyt.v2s.android.core.CharRange
import org.audreyt.v2s.android.core.GraphemeString
import org.audreyt.v2s.android.core.kinsokuBreakEnd

/**
 * [CaptionFontMetrics] over an Android [Paint]: measure the longest grapheme
 * prefix fitting `width`, then backtrack for kinsoku. Ranges partition the text,
 * so joined lines equal the source — as on Apple platforms.
 */
class PaintFontMetrics(
    private val paint: Paint,
    override val key: String,
) : CaptionFontMetrics {
    override val lineHeight: Double
        get() {
            val metrics = paint.fontMetrics
            return (-metrics.ascent + metrics.descent + metrics.leading).toDouble()
        }

    constructor(
        textSizePx: Float,
        typeface: Typeface = Typeface.DEFAULT,
        key: String = "paint-$textSizePx-${typeface.hashCode()}",
    ) : this(
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = textSizePx
            this.typeface = typeface
        },
        key,
    )

    override fun breakLines(text: String, width: Double): List<CharRange> {
        val chars = GraphemeString.of(text).chars
        if (chars.isEmpty()) return emptyList()
        if (width <= 0) return listOf(CharRange(0, chars.size))
        // UTF-16 offsets of each cluster start, plus the sentinel end.
        val offsets = IntArray(chars.size + 1)
        for (i in chars.indices) {
            offsets[i + 1] = offsets[i] + chars[i].length
        }
        val ranges = ArrayList<CharRange>()
        var start = 0
        while (start < chars.size) {
            // Binary-search the longest fitting prefix; advance by at least
            // one cluster even when it is wider than the available width.
            var low = start + 1
            var high = chars.size
            var best = start + 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                val measured = paint.measureText(text, offsets[start], offsets[mid])
                if (measured <= width) {
                    best = mid
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            val end = kinsokuBreakEnd(chars, start, best)
            ranges.add(CharRange(start, end))
            start = end
        }
        return ranges
    }
}
