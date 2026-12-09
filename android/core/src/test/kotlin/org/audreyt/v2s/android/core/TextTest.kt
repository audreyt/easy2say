package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextTest {
    @Test
    fun graphemeCountMatchesSwiftCharacterSemantics() {
        assertEquals(0, "".graphemeCount())
        assertEquals(5, "hello".graphemeCount())
        assertEquals(2, "你好".graphemeCount())
        // Precomposed + decomposed forms are one cluster each.
        assertEquals(1, "é".graphemeCount())
        assertEquals(1, "é".graphemeCount())
        // Single astral-plane characters are one cluster each.
        assertEquals(1, "😀".graphemeCount())
        // Emoji sequence joining follows the platform BreakIterator (the JVM
        // splits ZWJ/flag sequences; Android's ICU joins them). ASR text has
        // no emoji, so the engine never depends on this.
        assertEquals(5, "👨‍👩‍👧".graphemeCount())
        assertEquals(2, "🇹🇼".graphemeCount())
    }

    @Test
    fun sliceRoundTrips() {
        val text = "aé😀b"
        val g = GraphemeString.of(text)
        assertEquals(4, g.length)
        assertEquals("é😀", g.sliceText(CharRange(1, 3)))
        assertEquals(text, g.sliceText(CharRange(0, 4)))
        assertEquals("", g.sliceText(CharRange(2, 2)))
    }

    @Test
    fun whitespaceChecks() {
        assertTrue(" ".isWhitespaceGrapheme())
        assertTrue("\n".isWhitespaceGrapheme())
        assertTrue("\u00A0".isWhitespaceGrapheme())
        assertFalse("a".isWhitespaceGrapheme())
        assertFalse("。".isWhitespaceGrapheme())
    }

    @Test
    fun charsetChecks() {
        assertTrue(CharSets.isLetter('a'.code))
        assertTrue(CharSets.isLetter('中'.code))
        assertFalse(CharSets.isLetter('5'.code))
        assertTrue(CharSets.isDecimalDigit('5'.code))
        assertTrue(CharSets.isAlphanumeric('é'.code))
        assertFalse(CharSets.isAlphanumeric('，'.code))
        assertTrue(CharSets.isUppercaseLetter('J'.code))
        assertFalse(CharSets.isUppercaseLetter('j'.code))
        assertTrue(CharSets.isPunctuation('，'.code))
        assertTrue(CharSets.isPunctuation('.'.code))
        assertTrue(CharSets.isSymbol('＋'.code))
    }

    @Test
    fun foldingMatchesSwift() {
        // Verified against Swift's folding([.caseInsensitive, .diacriticInsensitive]).
        assertEquals("o", foldCaseAndDiacritics("ö"))
        assertEquals("o", foldCaseAndDiacritics("Ö"))
        assertEquals("ø", foldCaseAndDiacritics("ø"))
        assertEquals("æ", foldCaseAndDiacritics("æ"))
        assertEquals("ss", foldCaseAndDiacritics("ß"))
        assertEquals("ł", foldCaseAndDiacritics("ł"))
        assertEquals("i", foldCaseAndDiacritics("İ"))
        assertEquals("σσ", foldCaseAndDiacritics("σς"))
        assertEquals("hello", foldCaseAndDiacritics("Héllo"))
    }

    @Test
    fun splitOnWhitespaceOmitsEmpties() {
        assertEquals(listOf("a", "b"), "  a  b ".splitOnWhitespace())
        assertEquals(emptyList<String>(), "   ".splitOnWhitespace())
        assertEquals(listOf("a"), "a".splitOnWhitespace())
    }
}
