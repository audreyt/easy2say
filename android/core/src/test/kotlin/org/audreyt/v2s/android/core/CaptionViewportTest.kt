package org.audreyt.v2s.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionViewportTest {
    private val metrics = FixedWidthFontMetrics(charsPerLine = 10, lineHeight = 20.0)

    private fun config(
        width: Double = 100.0,
        height: Double = 100.0,
        arrangement: CaptionViewportConfig.Arrangement =
            CaptionViewportConfig.Arrangement.Stacked(CaptionPane.ORIGINAL),
        anchoring: CaptionViewportConfig.Anchoring = CaptionViewportConfig.Anchoring.BOTTOM,
    ) = CaptionViewportConfig(
        width = width,
        height = height,
        arrangement = arrangement,
        anchoring = anchoring,
        panes = CaptionPaneConfig("zh-Hant", showsOriginal = true, showsTranslated = true),
        metrics = mapOf(CaptionPane.ORIGINAL to metrics, CaptionPane.TRANSLATED to metrics),
        showsSpeakerBadges = false,
        badgeHeight = 16.0,
    )

    private fun row(
        ordinal: Int,
        text: String = "你好世界",
        translation: String = "",
        targetLanguageID: String = "",
        speakerIndex: Int? = null,
        createdMs: Double = ordinal.toDouble(),
    ) = CaptionRow(
        id = CaptionRowID(1, ordinal),
        languageID = "zh-Hant",
        targetLanguageID = targetLanguageID,
        text = text,
        stableLength = GraphemeString.of(text).length,
        isSealed = true,
        isFinal = true,
        translation = translation,
        translationIsDraft = false,
        speakerIndex = speakerIndex,
        createdMs = createdMs,
    )

    private fun document(vararg rows: CaptionRow, revision: Int = 1) =
        CaptionDocument(rows.toList(), revision)

    @Test
    fun singlePaneEmitsOneLineAtBottom() {
        val viewport = CaptionViewport()
        // Untranslated: panes mirror, then collapse to the leading pane.
        val screen = viewport.update(document(row(0)), config())
        assertEquals(1, screen.lines.size)
        assertEquals("你好世界", screen.lines[0].text)
        assertEquals(0.0, screen.lines[0].x, 1e-9)
        assertEquals(80.0, screen.lines[0].y, 1e-9) // 100 - 20 pinned to bottom
        assertFalse(screen.hasContentAbove)
    }

    @Test
    fun reservationsSurviveShrinkingText() {
        val viewport = CaptionViewport()
        val cfg = config()
        val tall = viewport.update(document(row(0, text = "0123456789abcdefghij")), cfg)
        assertEquals(2, tall.lines.size)
        val shrunk = viewport.update(document(row(0, text = "hi"), revision = 2), cfg)
        // One line of text, but the surviving line keeps its reserved slot.
        assertEquals(1, shrunk.lines.size)
        assertEquals(tall.lines[0].y, shrunk.lines[0].y, 1e-9)
    }

    @Test
    fun contentOnlyMovesUp() {
        val viewport = CaptionViewport()
        val cfg = config(height = 40.0)
        var lastTop = Double.POSITIVE_INFINITY
        for (ordinal in 0 until 5) {
            val rows = (0..ordinal).map { row(it) }.toTypedArray()
            val screen = viewport.update(document(*rows, revision = ordinal + 1), cfg)
            assertTrue("content moved down at row $ordinal", screen.contentTop <= lastTop + 1e-9)
            lastTop = screen.contentTop
        }
        val final = viewport.update(
            document(*((0 until 5).map { row(it) }.toTypedArray()), revision = 6), cfg
        )
        assertTrue(final.hasContentAbove)
    }

    @Test
    fun scrollBackPinsAndResumeFollows() {
        val viewport = CaptionViewport()
        val cfg = config(height = 40.0)
        val rows = (0 until 4).map { row(it) }.toTypedArray()
        viewport.update(document(*rows, revision = 1), cfg)
        viewport.scrollBack(rows = 2)
        val pinned = viewport.update(document(*rows, revision = 1), cfg)
        // The 2nd most recent row sits at the bottom; newer rows scroll past.
        assertEquals(listOf(1, 2), pinned.lines.map { it.id.row.ordinal }.distinct())
        assertEquals(20.0, pinned.lines.last().y, 1e-9)
        viewport.scrollBack(rows = 0)
        val resumed = viewport.update(document(*rows, revision = 1), cfg)
        assertEquals(listOf(2, 3), resumed.lines.map { it.id.row.ordinal }.distinct())
    }

    @Test
    fun layoutChangeResetsReservations() {
        val viewport = CaptionViewport()
        viewport.update(document(row(0, text = "0123456789abcdefghij")), config())
        val shrunk = viewport.update(
            document(row(0, text = "hi"), revision = 2),
            config(width = 200.0),
        )
        // Fresh layout: no reservation, single line pinned to the bottom.
        assertEquals(80.0, shrunk.lines.single().y, 1e-9)
    }

    @Test
    fun columnsSplitInHalf() {
        val viewport = CaptionViewport()
        val screen = viewport.update(
            document(row(0, text = "你好", translation = "Hello", targetLanguageID = "en")),
            config(arrangement = CaptionViewportConfig.Arrangement.Columns(CaptionPane.ORIGINAL)),
        )
        assertEquals(2, screen.lines.size)
        val leading = screen.lines.first { it.id.pane == CaptionPane.ORIGINAL }
        val trailing = screen.lines.first { it.id.pane == CaptionPane.TRANSLATED }
        assertEquals(0.0, leading.x, 1e-9)
        assertEquals(38.0, leading.width, 1e-9) // (100 - 24) / 2
        assertEquals(62.0, trailing.x, 1e-9)
    }

    @Test
    fun badgesReserveHeightForever() {
        val viewport = CaptionViewport()
        val cfg = config().copy(showsSpeakerBadges = true)
        val withSpeakers = document(row(0, speakerIndex = 0), row(1, speakerIndex = 1))
        val first = viewport.update(withSpeakers, cfg)
        assertEquals(2, first.badges.size)
        val secondRowY = first.lines.first { it.id.row.ordinal == 1 }.y
        // Speakers leave: badges vanish but the reserved height pins row 1.
        val withoutSpeakers = document(
            row(0, speakerIndex = null), row(1, speakerIndex = null), revision = 2
        )
        val second = viewport.update(withoutSpeakers, cfg)
        assertTrue(second.badges.isEmpty())
        assertEquals(
            secondRowY,
            second.lines.first { it.id.row.ordinal == 1 }.y,
            1e-9,
        )
    }

    @Test
    fun emptyDocumentClears() {
        val viewport = CaptionViewport()
        viewport.update(document(row(0)), config())
        val cleared = viewport.update(CaptionDocument(emptyList(), 2), config())
        assertTrue(cleared.lines.isEmpty())
        assertEquals(0.0, cleared.contentTop, 1e-9)
        assertFalse(cleared.hasContentAbove)
    }
}
