package org.audreyt.v2s.android.core

import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale

/**
 * End-exclusive character range, mirroring Swift's `Range<String.Index>`
 * lowered to grapheme-cluster indices: [start, end).
 */
data class CharRange(val start: Int, val end: Int) {
    val isEmpty: Boolean get() = end <= start
    val count: Int get() = maxOf(0, end - start)
    /** Last valid index, like Swift's `range.last`. Caller must check non-empty. */
    val last: Int get() = end - 1
}

/**
 * Grapheme-cluster view of a string: indices match Swift `Array(text)`
 * indices (extended grapheme clusters via UAX #29, same as Swift's
 * `Character`). The engine indexes arrivals, stable lengths, and row
 * ranges in these units.
 *
 * Known divergence: emoji ZWJ sequences, modifiers, and regional-indicator
 * pairs join per the platform `BreakIterator` (the JVM's rules predate the
 * GB10–GB13 emoji rules; Android's ICU joins them). This is irrelevant for
 * the engine — ASR transcripts contain no emoji — and indexing stays
 * self-consistent under any segmentation, since every index derives from
 * this same view.
 */
class GraphemeString private constructor(
    val text: String,
    /** Clusters in order; `chars[i]` is the i-th Swift `Character`. */
    val chars: List<String>,
) {
    val length: Int get() = chars.size

    operator fun get(index: Int): String = chars[index]

    /** Joins `chars[start..<end]` back into text. */
    fun sliceText(range: CharRange): String = sliceText(range.start, range.end)

    fun sliceText(start: Int, end: Int): String {
        if (start >= end) return ""
        return chars.subList(start.coerceAtLeast(0), end.coerceAtMost(chars.size)).joinToString("")
    }

    /** Unicode scalar (code point) array, like Swift's `text.unicodeScalars`. */
    fun codePoints(): IntArray = text.codePoints().toArray()

    companion object {
        private val EMPTY = GraphemeString("", emptyList())

        fun of(text: String): GraphemeString {
            if (text.isEmpty()) return EMPTY
            val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
            iterator.setText(text)
            val chars = ArrayList<String>()
            var start = iterator.first()
            var end = iterator.next()
            while (end != BreakIterator.DONE) {
                chars.add(text.substring(start, end))
                start = end
                end = iterator.next()
            }
            return GraphemeString(text, chars)
        }
    }
}

/** Grapheme-cluster count, like Swift's `text.count`. */
fun String.graphemeCount(): Int = GraphemeString.of(this).length

/**
 * Foundation `CharacterSet` equivalents used by the caption engine, matched
 * on Unicode scalar values (general categories / explicit lists).
 */
object CharSets {
    fun isLetter(codePoint: Int): Boolean = Character.isLetter(codePoint)

    fun isDecimalDigit(codePoint: Int): Boolean =
        Character.getType(codePoint) == Character.DECIMAL_DIGIT_NUMBER.toInt()

    fun isAlphanumeric(codePoint: Int): Boolean =
        isLetter(codePoint) || isDecimalDigit(codePoint)

    fun isUppercaseLetter(codePoint: Int): Boolean =
        Character.getType(codePoint) == Character.UPPERCASE_LETTER.toInt()

    /** Foundation's `whitespacesAndNewlines` set, enumerated explicitly. */
    fun isWhitespaceOrNewline(codePoint: Int): Boolean = when (codePoint) {
        0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0x85, 0xA0, 0x1680,
        0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006, 0x2007,
        0x2008, 0x2009, 0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
        else -> false
    }

    fun isPunctuation(codePoint: Int): Boolean = when (Character.getType(codePoint).toInt()) {
        Character.CONNECTOR_PUNCTUATION.toInt(),
        Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(),
        Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
        Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt() -> true
        else -> false
    }

    fun isSymbol(codePoint: Int): Boolean = when (Character.getType(codePoint).toInt()) {
        Character.MATH_SYMBOL.toInt(),
        Character.CURRENCY_SYMBOL.toInt(),
        Character.MODIFIER_SYMBOL.toInt(),
        Character.OTHER_SYMBOL.toInt() -> true
        else -> false
    }
}

/** Like Swift's `Character.isWhitespace` for a single grapheme cluster. */
fun String.isWhitespaceGrapheme(): Boolean {
    if (isEmpty()) return false
    val codePoints = codePoints().toArray()
    if (codePoints.isEmpty()) return false
    return codePoints.all(CharSets::isWhitespaceOrNewline)
}

private val MARK_REGEX = Regex("\\p{Mn}+")

/**
 * Swift `folding(options: [.caseInsensitive, .diacriticInsensitive])`
 * equivalent: NFD, strip combining marks, full-casefold extras, lowercase.
 *
 * The NFD+lowercase mapping was verified against Swift for ø/æ/ß/ł/ö/Ø/İ/σς;
 * ß→ss and ς→σ need explicit handling (Java's lowercase keeps them).
 */
fun foldCaseAndDiacritics(text: String): String {
    val stripped = Normalizer.normalize(text, Normalizer.Form.NFD).replace(MARK_REGEX, "")
    val folded = stripped
        .replace("ß", "ss")
        .replace("ẞ", "ss")
        .replace("ς", "σ")
    return folded.lowercase(Locale.ROOT)
}

fun String.trimWhitespaceAndNewlines(): String =
    trim { codePoint -> CharSets.isWhitespaceOrNewline(codePoint.code) }

/** Splits on whitespace like Swift's `split(whereSeparator:)`, omitting empties. */
fun String.splitOnWhitespace(): List<String> {
    val result = ArrayList<String>()
    var tokenStart = -1
    for (index in indices) {
        // Whitespace checks are BMP-only, so UTF-16 iteration is safe here:
        // surrogates never match and stay inside their token.
        if (CharSets.isWhitespaceOrNewline(this[index].code)) {
            if (tokenStart >= 0) {
                result.add(substring(tokenStart, index))
                tokenStart = -1
            }
        } else if (tokenStart < 0) {
            tokenStart = index
        }
    }
    if (tokenStart >= 0) result.add(substring(tokenStart, length))
    return result
}
