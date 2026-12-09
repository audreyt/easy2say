package org.audreyt.v2s.android.core

/**
 * The two display panes. [ORIGINAL] is the configured input-language pane
 * (zh-Hant in dual lane); [TRANSLATED] is the target pane.
 */
enum class CaptionPane {
    ORIGINAL, TRANSLATED
}

data class CaptionPaneText(val text: String, val stableLength: Int, val isDraft: Boolean)

data class CaptionPaneConfig(
    /** Configured input language (zh-Hant in a zh+en dual-lane session). */
    val originalLanguageID: String,
    val showsOriginal: Boolean,
    val showsTranslated: Boolean,
)

/** Which text goes in which pane for each row. Port of Swift `CaptionPaneProjection`. */
object CaptionPaneProjection {
    fun paneTexts(row: CaptionRow, config: CaptionPaneConfig): Map<CaptionPane, CaptionPaneText> {
        val heardIsOriginal = LanguageIdentity.areEquivalent(
            row.languageID, config.originalLanguageID
        )
        val noTranslation = row.targetLanguageID.isEmpty() ||
            LanguageIdentity.areEquivalent(row.languageID, row.targetLanguageID)

        val original: CaptionPaneText
        val translated: CaptionPaneText
        if (heardIsOriginal) {
            original = CaptionPaneText(row.text, row.stableLength, isDraft = false)
            translated = translatedText(row)
        } else {
            // Dual lane: the heard English row reads as the translated lane.
            translated = CaptionPaneText(row.text, row.stableLength, isDraft = false)
            original = translatedText(row)
        }
        var resolvedOriginal = original
        var resolvedTranslated = translated
        // No translation configured: the other pane mirrors the heard text.
        if (noTranslation) {
            val mirror = CaptionPaneText(row.text, row.stableLength, isDraft = false)
            if (heardIsOriginal) {
                resolvedTranslated = mirror
            } else {
                resolvedOriginal = mirror
            }
        }

        val result = mutableMapOf<CaptionPane, CaptionPaneText>()
        if (config.showsOriginal) {
            result[CaptionPane.ORIGINAL] = resolvedOriginal
        }
        if (config.showsTranslated) {
            var pane = resolvedTranslated
            // Translated-only mode falls back to the row's own text while the
            // translation is empty.
            if (!config.showsOriginal && pane.text.isEmpty()) {
                pane = CaptionPaneText(row.text, row.stableLength, isDraft = false)
            }
            result[CaptionPane.TRANSLATED] = pane
        }
        return result
    }

    private fun translatedText(row: CaptionRow): CaptionPaneText =
        CaptionPaneText(
            text = row.translation,
            stableLength = if (row.translationIsDraft) 0 else GraphemeString.of(row.translation).length,
            isDraft = row.translationIsDraft,
        )

    /** If both panes would show the same words, keep only the leading pane. */
    fun suppressingDuplicatePanes(
        texts: Map<CaptionPane, CaptionPaneText>,
        leadingPane: CaptionPane,
    ): Map<CaptionPane, CaptionPaneText> {
        val original = texts[CaptionPane.ORIGINAL]
        val translated = texts[CaptionPane.TRANSLATED]
        val leading = texts[leadingPane]
        if (original == null || translated == null || leading == null ||
            !lexicallyEqual(original.text, translated.text)
        ) {
            return texts
        }
        return mapOf(leadingPane to leading)
    }

    /**
     * Letters-and-digits, case/diacritic-folded comparison — the same notion
     * of equality the screen oracle uses.
     */
    private fun lexicallyEqual(lhs: String, rhs: String): Boolean {
        fun key(text: String): List<Int> =
            foldCaseAndDiacritics(text).codePoints().toArray()
                .filter { CharSets.isLetter(it) || CharSets.isDecimalDigit(it) }
        return key(lhs) == key(rhs)
    }
}
