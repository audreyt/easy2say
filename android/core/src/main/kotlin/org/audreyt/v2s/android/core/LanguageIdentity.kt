package org.audreyt.v2s.android.core

/**
 * Stable language identity for lane routing and script classification.
 * Port of Swift `LanguageIdentity` (CaptionLanguagePolicy.swift).
 */
object LanguageIdentity {
    fun canonicalLanguageID(raw: String): String {
        val trimmed = raw.trimWhitespaceAndNewlines()
        if (trimmed.isEmpty()) return trimmed
        val parts = trimmed.replace('_', '-').split('-')
        val language = parts.firstOrNull()?.lowercase() ?: return trimmed

        if (language == "zh" || language == "zho" || language == "cmn") {
            val rest = parts.drop(1).map { it.lowercase() }
            if (rest.any { it == "hant" || it == "tw" || it == "hk" || it == "mo" }) {
                return "zh-Hant"
            }
            if (rest.any { it == "hans" || it == "cn" || it == "sg" }) {
                return "zh-Hans"
            }
            return "zh-Hant"
        }
        if (language == "en") return "en"
        return language
    }

    fun areEquivalent(lhs: String, rhs: String): Boolean =
        canonicalLanguageID(lhs) == canonicalLanguageID(rhs)

    fun isTraditionalChinese(languageID: String): Boolean =
        canonicalLanguageID(languageID) == "zh-Hant"

    fun isEnglish(languageID: String): Boolean =
        canonicalLanguageID(languageID) == "en"

    fun isLatinScalar(scalar: Int): Boolean =
        (scalar in 0x0041..0x005A) ||
            (scalar in 0x0061..0x007A) ||
            (scalar in 0x00C0..0x024F) ||
            (scalar in 0x1E00..0x1EFF)

    fun isHanScalar(scalar: Int): Boolean =
        (scalar in 0x4E00..0x9FFF) ||
            (scalar in 0x3400..0x4DBF) ||
            (scalar in 0x20000..0x2A6DF) ||
            (scalar in 0x2A700..0x2B73F) ||
            (scalar in 0x2B740..0x2B81F) ||
            (scalar in 0x2B820..0x2CEAF) ||
            (scalar in 0xF900..0xFAFF) ||
            (scalar in 0x2F800..0x2FA1F)

    fun isCJKScalar(scalar: Int): Boolean =
        isHanScalar(scalar) ||
            (scalar in 0x3040..0x309F) ||
            (scalar in 0x30A0..0x30FF) ||
            (scalar in 0xAC00..0xD7AF)
}
