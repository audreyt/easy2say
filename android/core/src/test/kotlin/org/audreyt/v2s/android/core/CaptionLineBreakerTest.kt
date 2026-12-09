package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptionLineBreakerTest {
    private fun lines(text: String, capacity: Int): List<String> {
        val source = GraphemeString.of(text)
        val metrics = FixedWidthFontMetrics(charsPerLine = capacity, lineHeight = 20.0)
        return metrics.breakLines(text, capacity.toDouble()).map(source::sliceText)
    }

    @Test
    fun closingMarksStayOffWrappedLineStarts() {
        for (mark in "，、。．：；！？·‧・ー々」』】〕〗〙〛〉》）］｝”’") {
            assertEquals("closing mark $mark", listOf("甲", "乙$mark", "丙"), lines("甲乙${mark}丙", 2))
        }
    }

    @Test
    fun consecutiveClosingMarksMoveWithTheirAnchor() {
        assertEquals(listOf("甲", "乙。」", "丙"), lines("甲乙。」丙", 3))
    }

    @Test
    fun openingMarksStayOffWrappedLineEnds() {
        for (mark in "「『【〔〖〘〚〈《（［｛“‘") {
            assertEquals("opening mark $mark", listOf("甲", "${mark}乙"), lines("甲${mark}乙", 2))
        }
    }

    @Test
    fun mixedLatinAndCjkRetainsSourceSpacingWhenBacktracking() {
        val source = "甲A 乙， B"
        val wrapped = lines(source, 4)

        assertEquals(source, wrapped.joinToString(""))
        assertEquals(listOf("甲A ", "乙， B"), wrapped)
    }

    @Test
    fun adjustedLinesPartitionTheExactSourceAtGraphemeBoundaries() {
        val source = "甲e\u0301，𠀀「乙」"
        val wrapped = lines(source, 3)

        assertEquals(source, wrapped.joinToString(""))
        assertEquals(listOf("甲e\u0301，", "𠀀", "「乙」"), wrapped)
    }

    @Test
    fun makesGraphemeProgressWhenNoLegalBoundaryFits() {
        val source = "甲「e\u0301」"

        assertEquals(listOf("甲", "「", "e\u0301", "」"), lines(source, 1))
        assertEquals("prefer a legal boundary when one fits", listOf("甲", "「e\u0301」"), lines(source, 3))
    }
}
