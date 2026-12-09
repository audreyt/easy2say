package org.audreyt.v2s.android.core

import java.util.Locale

/**
 * Sentence-boundary rules shared by the composer and the island splitter.
 * Port of the engine-used subset of Swift `SentenceBoundaryHeuristics`
 * (`sentenceRanges`, which needs NSString sentence enumeration, is not
 * part of the caption engine and is intentionally omitted).
 */
object SentenceBoundaryHeuristics {
    private enum class TrailingPeriodRole {
        TERMINAL, NON_TERMINAL, ABSENT
    }

    private val JOINERS = setOf('"', '\'', '“', '”', '‘', '’', '(', '[', '{')

    private val TITLE_ABBREVIATIONS = setOf(
        "adm.", "brig.", "capt.", "cmdr.", "col.", "dr.", "gen.", "gov.", "hon.", "jr.", "lt.",
        "maj.", "mr.", "mrs.", "ms.", "pres.", "prof.", "rep.", "rev.", "sec.", "sen.", "sgt.", "sr."
    )

    fun endsWithLikelySentenceTerminator(text: String, followedBy: String? = null): Boolean {
        val trimmed = text.trimWhitespaceAndNewlines()
        val last = trimmed.lastOrNull() ?: return false
        if (last == '!' || last == '?' || last == '。' || last == '！' ||
            last == '？' || last == ';' || last == '；'
        ) {
            return true
        }
        if (last != '.') return false
        return trailingPeriodRole(trimmed, followedBy) == TrailingPeriodRole.TERMINAL
    }

    fun endsWithLikelyNonTerminalAbbreviation(text: String, followedBy: String? = null): Boolean =
        trailingPeriodRole(text, followedBy) == TrailingPeriodRole.NON_TERMINAL

    private fun trailingPeriodRole(text: String, followedBy: String?): TrailingPeriodRole {
        val trimmed = text.trimWhitespaceAndNewlines()
        if (!trimmed.endsWith(".")) return TrailingPeriodRole.ABSENT

        val token = trailingToken(trimmed)
        if (isSingleUppercaseInitial(token)) {
            val next = followedBy ?: return TrailingPeriodRole.NON_TERMINAL
            return if (nextTextStartsUppercaseWord(next)) {
                TrailingPeriodRole.NON_TERMINAL
            } else {
                TrailingPeriodRole.TERMINAL
            }
        }
        if (isLikelyNameTitle(token)) {
            val next = followedBy ?: return TrailingPeriodRole.NON_TERMINAL
            return if (nextTextStartsUppercaseWord(next)) {
                TrailingPeriodRole.NON_TERMINAL
            } else {
                TrailingPeriodRole.TERMINAL
            }
        }
        if (isMultiInitialAbbreviation(token)) {
            val next = followedBy ?: return TrailingPeriodRole.TERMINAL
            return if (nextTextStartsWordLike(next)) {
                TrailingPeriodRole.NON_TERMINAL
            } else {
                TrailingPeriodRole.TERMINAL
            }
        }
        return TrailingPeriodRole.TERMINAL
    }

    private fun trailingToken(text: String): String {
        val raw = text.splitOnWhitespace().lastOrNull() ?: return text
        return raw.trim { it in JOINERS }
    }

    private fun isSingleUppercaseInitial(token: String): Boolean {
        val cleaned = token.trim { it in JOINERS }
        if (GraphemeString.of(cleaned).length != 2 || !cleaned.endsWith(".")) return false
        val first = cleaned.codePoints().toArray().firstOrNull() ?: return false
        return CharSets.isUppercaseLetter(first)
    }

    private fun isLikelyNameTitle(token: String): Boolean =
        TITLE_ABBREVIATIONS.contains(token.lowercase(Locale.ROOT))

    private fun isMultiInitialAbbreviation(token: String): Boolean {
        val scalars = token.trim { it in JOINERS }.codePoints().toArray()
        if (scalars.size < 4 || scalars.size % 2 != 0) return false
        var periods = 0
        for ((index, scalar) in scalars.withIndex()) {
            if (index % 2 == 0) {
                if (!CharSets.isUppercaseLetter(scalar)) return false
            } else {
                if (scalar != '.'.code) return false
                periods += 1
            }
        }
        return periods >= 2
    }

    private fun nextTextStartsUppercaseWord(text: String): Boolean {
        val leading = firstSignificantScalar(text) ?: return false
        return CharSets.isUppercaseLetter(leading)
    }

    private fun nextTextStartsWordLike(text: String): Boolean {
        val leading = firstSignificantScalar(text) ?: return false
        return CharSets.isAlphanumeric(leading)
    }

    private fun firstSignificantScalar(text: String): Int? {
        for (scalar in text.codePoints().toArray()) {
            if (CharSets.isWhitespaceOrNewline(scalar)) continue
            if (scalar <= 0xFFFF && scalar.toChar() in JOINERS) continue
            return scalar
        }
        return null
    }
}
