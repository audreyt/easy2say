package org.audreyt.v2s.android.core

enum class CaptionFontWeight {
    REGULAR, MEDIUM, SEMIBOLD, BOLD
}

data class CaptionViewportConfig(
    var width: Double,
    var height: Double,
    var columnSpacing: Double = 24.0,
    var pairSpacing: Double = 4.0,
    var rowSpacing: Double = 10.0,
    var arrangement: Arrangement,
    var anchoring: Anchoring,
    var panes: CaptionPaneConfig,
    var metrics: Map<CaptionPane, CaptionFontMetrics>,
    var showsSpeakerBadges: Boolean,
    var badgeHeight: Double,
) {
    sealed interface Arrangement {
        data class Stacked(val leading: CaptionPane) : Arrangement
        data class Columns(val leading: CaptionPane) : Arrangement
    }

    enum class Anchoring {
        BOTTOM, TOP
    }

    val leadingPane: CaptionPane
        get() = when (val a = arrangement) {
            is Arrangement.Stacked -> a.leading
            is Arrangement.Columns -> a.leading
        }

    val trailingPane: CaptionPane
        get() = if (leadingPane == CaptionPane.ORIGINAL) CaptionPane.TRANSLATED else CaptionPane.ORIGINAL
}

data class CaptionScreenLine(
    val id: ID,
    val text: String,
    val stableCount: Int,
    val isDraft: Boolean,
    /** Column origin and column width (stacked: 0 / full width). */
    val x: Double,
    val width: Double,
    /** Top of the line in viewport coordinates. */
    val y: Double,
    val height: Double,
    /** First line of this pane in its row. */
    val startsRow: Boolean,
) {
    data class ID(val row: CaptionRowID, val pane: CaptionPane, val index: Int)
}

data class CaptionScreenBadge(val id: CaptionRowID, val speakerIndex: Int, val y: Double)

data class CaptionScreen(
    val lines: List<CaptionScreenLine>,
    val badges: List<CaptionScreenBadge>,
    val contentTop: Double,
    /**
     * True once scrolled content sits above the visible window — the top
     * fade should draw only then, so nothing dims an un-scrolled first row.
     */
    val hasContentAbove: Boolean = false,
)

/**
 * Projects a `CaptionDocument` into an absolutely-positioned
 * `CaptionScreen`: high-water line reservations mean content only ever
 * grows, and the only motion is upward scrolling.
 * Port of Swift `CaptionViewport`.
 */
class CaptionViewport {
    // MARK: State

    /**
     * A row's break results for the pane text last seen, plus its reserved
     * (high-water) geometry in absolute content coordinates.
     */
    private class RowState {
        val panes: MutableMap<CaptionPane, PaneLayout> = mutableMapOf()
        val reservedLines: MutableMap<CaptionPane, Int> = mutableMapOf()
        var badgeReserved: Boolean = false
        var top: Double = 0.0
        var height: Double = 0.0
    }

    private data class PaneLayout(val text: CaptionPaneText, val ranges: List<CharRange>)

    private val states: MutableMap<CaptionRowID, RowState> = mutableMapOf()
    private var top: Double = 0.0
    private var initialized: Boolean = false
    private var pinnedRows: Int = 0
    private var wasPinned: Boolean = false
    private var layoutKey: LayoutKey? = null

    /** Any change here re-derives all geometry from scratch. */
    private data class LayoutKey(
        val width: Double,
        val columnSpacing: Double,
        val pairSpacing: Double,
        val rowSpacing: Double,
        val arrangement: CaptionViewportConfig.Arrangement,
        val panes: CaptionPaneConfig,
        val metricsKeys: Map<CaptionPane, String>,
        val showsSpeakerBadges: Boolean,
        val badgeHeight: Double,
    )

    // MARK: Update

    fun update(document: CaptionDocument, config: CaptionViewportConfig): CaptionScreen {
        val key = LayoutKey(
            width = config.width,
            columnSpacing = config.columnSpacing,
            pairSpacing = config.pairSpacing,
            rowSpacing = config.rowSpacing,
            arrangement = config.arrangement,
            panes = config.panes,
            metricsKeys = config.metrics.mapValues { it.value.key },
            showsSpeakerBadges = config.showsSpeakerBadges,
            badgeHeight = config.badgeHeight,
        )
        if (key != layoutKey || document.rows.isEmpty()) {
            reset()
            layoutKey = key
        }
        if (document.rows.isEmpty()) {
            return CaptionScreen(emptyList(), emptyList(), contentTop = 0.0, hasContentAbove = false)
        }

        val paneOrder = listOf(config.leadingPane, config.trailingPane)
        val columnWidth = columnsWidth(config)
        val isStacked = config.arrangement is CaptionViewportConfig.Arrangement.Stacked

        // 1. Block layout per row in document order.
        var previousSpeaker: Int? = null
        var contentBottom = 0.0
        for ((rowIndex, row) in document.rows.withIndex()) {
            val state = states.getOrPut(row.id) { RowState() }
            val texts = CaptionPaneProjection.suppressingDuplicatePanes(
                CaptionPaneProjection.paneTexts(row, config.panes),
                config.leadingPane,
            )

            for (pane in paneOrder) {
                val paneText = texts[pane] ?: continue
                val metrics = metricsFor(pane, config)
                val width = if (isStacked) config.width else columnWidth
                if (state.panes[pane]?.text != paneText) {
                    state.panes[pane] = PaneLayout(
                        text = paneText,
                        ranges = metrics.breakLines(paneText.text, width),
                    )
                }
                val lineCount = state.panes[pane]?.ranges?.size ?: 0
                if (lineCount > (state.reservedLines[pane] ?: 0)) {
                    state.reservedLines[pane] = lineCount
                }
            }

            // Badge: speaker index present and different from the row above;
            // once shown, the height is reserved forever.
            val wantsBadge = config.showsSpeakerBadges &&
                row.speakerIndex != null &&
                (rowIndex == 0 || row.speakerIndex != previousSpeaker)
            if (wantsBadge) state.badgeReserved = true

            // Block height from reserved line counts.
            val badgeArea = if (state.badgeReserved) config.badgeHeight + config.pairSpacing else 0.0
            val leadingPresent = panePresent(
                texts[config.leadingPane], state.reservedLines[config.leadingPane] ?: 0
            )
            val trailingPresent = panePresent(
                texts[config.trailingPane], state.reservedLines[config.trailingPane] ?: 0
            )
            val leadingHeight = paneHeight(
                state.reservedLines[config.leadingPane] ?: 0,
                metricsFor(config.leadingPane, config),
            )
            val trailingHeight = paneHeight(
                state.reservedLines[config.trailingPane] ?: 0,
                metricsFor(config.trailingPane, config),
            )
            val bodyHeight: Double = if (isStacked) {
                leadingHeight + (if (leadingPresent && trailingPresent) config.pairSpacing + trailingHeight else 0.0)
            } else {
                maxOf(leadingHeight, trailingHeight)
            }
            state.height = badgeArea + bodyHeight

            // Absolute content coordinate: the first remaining row keeps the
            // top it was assigned (dropped rows never renumber the rest).
            // (With reference semantics the carried-over top is already in
            // place for row 0; new rows start at 0 — same as Swift.)
            if (rowIndex != 0) {
                state.top = contentBottom + config.rowSpacing
            }
            contentBottom = state.top + state.height

            previousSpeaker = row.speakerIndex
        }

        // Forget rows that left the document (their geometry is unreachable).
        val liveIDs = document.rows.map { it.id }.toSet()
        states.keys.retainAll(liveIDs)

        val firstRowTop = states[document.rows[0].id]?.top ?: 0.0
        val firstRowHeight = states[document.rows[0].id]?.height ?: 0.0

        // 2. Viewport top.
        if (pinnedRows > 0) {
            val targetIndex = maxOf(0, document.rows.size - pinnedRows)
            val target = checkNotNull(states[document.rows[targetIndex].id])
            val desired = target.top + target.height - config.height
            val floor = firstRowTop + firstRowHeight - config.height
            top = maxOf(desired, floor)
            wasPinned = true
        } else {
            val followTop: Double = when (config.anchoring) {
                CaptionViewportConfig.Anchoring.BOTTOM -> contentBottom - config.height
                CaptionViewportConfig.Anchoring.TOP ->
                    maxOf(contentBottom - config.height, firstRowTop)
            }
            if (!initialized) {
                // First frame: bottom anchor pins the content bottom; top
                // anchor fills from the first row's top.
                top = if (config.anchoring == CaptionViewportConfig.Anchoring.TOP) firstRowTop else followTop
            } else if (wasPinned) {
                top = followTop // resume may move down only here
            } else {
                top = maxOf(top, followTop)
            }
            wasPinned = false
        }
        initialized = true

        // 3. Emit visible lines and badges.
        val lines = ArrayList<CaptionScreenLine>()
        val badges = ArrayList<CaptionScreenBadge>()
        for (row in document.rows) {
            val state = states[row.id] ?: continue
            val texts = CaptionPaneProjection.suppressingDuplicatePanes(
                CaptionPaneProjection.paneTexts(row, config.panes),
                config.leadingPane,
            )

            val badgeArea = if (state.badgeReserved) config.badgeHeight + config.pairSpacing else 0.0
            if (state.badgeReserved) {
                val speaker = row.speakerIndex
                if (speaker != null) {
                    val badgeY = state.top - top
                    if (badgeY + config.badgeHeight > 0 && badgeY < config.height) {
                        badges.add(CaptionScreenBadge(row.id, speaker, badgeY))
                    }
                }
            }

            // Pane origins within the block.
            val leadingReserved = state.reservedLines[config.leadingPane] ?: 0
            val leadingBlockHeight = paneHeight(
                leadingReserved, metricsFor(config.leadingPane, config)
            )
            val paneTops = mutableMapOf<CaptionPane, Double>()
            if (isStacked) {
                val leadingPresent = panePresent(texts[config.leadingPane], leadingReserved)
                val trailingPresent = panePresent(
                    texts[config.trailingPane],
                    state.reservedLines[config.trailingPane] ?: 0,
                )
                paneTops[config.leadingPane] = state.top + badgeArea
                paneTops[config.trailingPane] = state.top + badgeArea + leadingBlockHeight +
                    (if (leadingPresent && trailingPresent) config.pairSpacing else 0.0)
            } else {
                paneTops[config.leadingPane] = state.top + badgeArea
                paneTops[config.trailingPane] = state.top + badgeArea
            }

            for (pane in paneOrder) {
                val layout = state.panes[pane]
                val paneTop = paneTops[pane]
                if (layout == null || texts[pane] == null || paneTop == null) continue
                val metrics = metricsFor(pane, config)
                val x: Double
                val width: Double
                if (isStacked) {
                    x = 0.0
                    width = config.width
                } else {
                    width = columnWidth
                    x = if (pane == config.leadingPane) 0.0 else columnWidth + config.columnSpacing
                }

                var characterOffset = 0
                for ((lineIndex, range) in layout.ranges.withIndex()) {
                    val lineText = layout.text.text.let { GraphemeString.of(it).sliceText(range) }
                    val lineLength = GraphemeString.of(lineText).length
                    val lineY = paneTop + metrics.lineHeight * lineIndex
                    if (lineY + metrics.lineHeight > top && lineY < top + config.height) {
                        val stable = minOf(
                            maxOf(layout.text.stableLength - characterOffset, 0),
                            lineLength,
                        )
                        lines.add(
                            CaptionScreenLine(
                                id = CaptionScreenLine.ID(row.id, pane, lineIndex),
                                text = lineText,
                                stableCount = stable,
                                isDraft = layout.text.isDraft,
                                x = x,
                                width = width,
                                y = lineY - top,
                                height = metrics.lineHeight,
                                startsRow = lineIndex == 0,
                            )
                        )
                    }
                    characterOffset += lineLength
                }
            }
        }

        return CaptionScreen(
            lines = lines,
            badges = badges,
            contentTop = firstRowTop - top,
            hasContentAbove = top > firstRowTop + 0.5,
        )
    }

    /**
     * Pin the viewport so the `rows`-th most recent row sits at the bottom of
     * the viewport. `rows == 0` resumes following.
     */
    fun scrollBack(rows: Int) {
        pinnedRows = maxOf(0, rows)
    }

    // MARK: Helpers

    private fun reset() {
        states.clear()
        top = 0.0
        initialized = false
        pinnedRows = 0
        wasPinned = false
    }

    private fun columnsWidth(config: CaptionViewportConfig): Double =
        maxOf(0.0, (config.width - config.columnSpacing) / 2)

    private fun metricsFor(pane: CaptionPane, config: CaptionViewportConfig): CaptionFontMetrics =
        config.metrics[pane] ?: DEFAULT_METRICS

    private fun panePresent(text: CaptionPaneText?, reserved: Int): Boolean {
        if (text == null) return reserved > 0
        return text.text.isNotEmpty() || reserved > 0
    }

    private fun paneHeight(reserved: Int, metrics: CaptionFontMetrics): Double =
        reserved * metrics.lineHeight

    companion object {
        /** Fallback when a pane has no configured metrics (mirrors Swift's system-17 default). */
        val DEFAULT_METRICS: CaptionFontMetrics = FixedWidthFontMetrics(40, 20.0, key = "default")
    }
}
