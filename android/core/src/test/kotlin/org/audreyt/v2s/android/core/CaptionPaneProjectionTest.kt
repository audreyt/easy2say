package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionPaneProjectionTest {
    private val config = CaptionPaneConfig(
        originalLanguageID = "zh-Hant",
        showsOriginal = true,
        showsTranslated = true,
    )

    private fun row(
        languageID: String = "zh-Hant",
        targetLanguageID: String = "en",
        text: String = "你好",
        stableLength: Int = 2,
        translation: String = "Hello",
        translationIsDraft: Boolean = false,
    ) = CaptionRow(
        id = CaptionRowID(1, 0),
        languageID = languageID,
        targetLanguageID = targetLanguageID,
        text = text,
        stableLength = stableLength,
        isSealed = true,
        isFinal = true,
        translation = translation,
        translationIsDraft = translationIsDraft,
        speakerIndex = null,
        createdMs = 0.0,
    )

    @Test
    fun heardOriginalSplitsAcrossPanes() {
        val panes = CaptionPaneProjection.paneTexts(row(), config)
        assertEquals("你好", panes[CaptionPane.ORIGINAL]!!.text)
        assertEquals("Hello", panes[CaptionPane.TRANSLATED]!!.text)
        assertFalse(panes[CaptionPane.TRANSLATED]!!.isDraft)
        assertEquals(5, panes[CaptionPane.TRANSLATED]!!.stableLength)
    }

    @Test
    fun heardEnglishReadsAsTranslatedLane() {
        val panes = CaptionPaneProjection.paneTexts(
            row(languageID = "en", targetLanguageID = "zh-Hant", text = "Hello", translation = "你好"),
            config,
        )
        assertEquals("你好", panes[CaptionPane.ORIGINAL]!!.text)
        assertEquals("Hello", panes[CaptionPane.TRANSLATED]!!.text)
    }

    @Test
    fun draftTranslationIsUnstable() {
        val panes = CaptionPaneProjection.paneTexts(
            row(translation = "Hel", translationIsDraft = true),
            config,
        )
        val translated = panes[CaptionPane.TRANSLATED]!!
        assertTrue(translated.isDraft)
        assertEquals(0, translated.stableLength)
    }

    @Test
    fun untranslatedSessionMirrorsHeardText() {
        val panes = CaptionPaneProjection.paneTexts(
            row(targetLanguageID = "", translation = ""),
            config,
        )
        assertEquals("你好", panes[CaptionPane.ORIGINAL]!!.text)
        assertEquals("你好", panes[CaptionPane.TRANSLATED]!!.text)
    }

    @Test
    fun translatedOnlyFallsBackToHeardText() {
        val panes = CaptionPaneProjection.paneTexts(
            row(translation = ""),
            config.copy(showsOriginal = false),
        )
        assertFalse(panes.containsKey(CaptionPane.ORIGINAL))
        assertEquals("你好", panes[CaptionPane.TRANSLATED]!!.text)
    }

    @Test
    fun duplicatePanesCollapseToLeading() {
        val texts = mapOf(
            CaptionPane.ORIGINAL to CaptionPaneText("Hello!", 6, false),
            CaptionPane.TRANSLATED to CaptionPaneText("hello", 5, false),
        )
        val collapsed = CaptionPaneProjection.suppressingDuplicatePanes(texts, CaptionPane.ORIGINAL)
        assertEquals(mapOf(CaptionPane.ORIGINAL to texts[CaptionPane.ORIGINAL]), collapsed)
    }

    @Test
    fun distinctPanesSurvive() {
        val texts = mapOf(
            CaptionPane.ORIGINAL to CaptionPaneText("你好", 2, false),
            CaptionPane.TRANSLATED to CaptionPaneText("Hello", 5, false),
        )
        assertEquals(texts, CaptionPaneProjection.suppressingDuplicatePanes(texts, CaptionPane.ORIGINAL))
    }
}
