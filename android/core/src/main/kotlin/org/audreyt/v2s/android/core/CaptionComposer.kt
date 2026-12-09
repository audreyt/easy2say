// allow: SIZE_OK - one deterministic script/timing composition algorithm ported as a unit from Swift.
package org.audreyt.v2s.android.core

/**
 * One display row: a sentence (or sentence fragment) with its settled prefix
 * and the audio time its latest character arrived.
 */
data class ComposedRow(
    /** 0-based position in the session's row sequence. */
    val ordinal: Int,
    /** Heard language of this row. */
    val languageID: String,
    /** Text after trimming and speech corrections. */
    val text: String,
    /** Characters of `text` considered settled. */
    val stableLength: Int,
    /** Ends with a sentence terminator. */
    val isTerminated: Boolean,
    /** Entirely inside finalized recognizer text. */
    val isFinal: Boolean,
    /** Latest arrival stamp of the row's characters (audio ms). */
    val lastArrivalMs: Int,
    val speakerIndex: Int?,
    /**
     * Character range this row covers in the primary lane's text. For
     * secondary-routed English rows this is the Latin span they replace.
     */
    val primaryRange: CharRange,
)

data class ComposerConfig(
    val primaryLanguageID: String,
    val secondaryLanguageID: String = "",
    /** Speech corrections applied to each row text with its languageID. */
    val correct: (String, String) -> String = { text, _ -> text },
)

/**
 * Pure: lane states → sentence rows. No state is kept between calls; a
 * recomposition of unchanged inputs yields identical output.
 * Port of Swift `CaptionComposer`.
 */
object CaptionComposer {
    fun compose(
        primary: CaptionLaneState,
        secondary: CaptionLaneState?,
        config: ComposerConfig,
    ): List<ComposedRow> {
        val rows: List<Row> = if (secondary != null && config.secondaryLanguageID.isNotEmpty()) {
            dualRows(primary, secondary, config)
        } else {
            val material = LaneMaterial(primary)
            rowsFrom(
                material,
                CharRange(0, GraphemeString.of(primary.text).length),
                config.primaryLanguageID,
                isFinalGate = true,
                extraBoundaries = material.finalEnds,
            )
        }
        return rows.mapIndexed { index, row ->
            val text = config.correct(row.text, row.languageID)
            var stableLength = row.stableLength
            if (index == rows.size - 1 && !row.isFinal) {
                stableLength = liveStableLengthOf(text)
            }
            stableLength = minOf(stableLength, GraphemeString.of(text).length)
            ComposedRow(
                ordinal = index,
                languageID = row.languageID,
                text = text,
                stableLength = stableLength,
                isTerminated = row.isTerminated,
                isFinal = row.isFinal,
                lastArrivalMs = row.lastArrivalMs,
                speakerIndex = row.speakerIndex,
                primaryRange = row.primaryRange,
            )
        }
    }

    // MARK: - Row construction

    /** A row before corrections and the last-row stable rule are applied. */
    private data class Row(
        val languageID: String,
        val text: String,
        val stableLength: Int,
        val isTerminated: Boolean,
        val isFinal: Boolean,
        val lastArrivalMs: Int,
        val speakerIndex: Int?,
        val primaryRange: CharRange,
    )

    /** Lane text exploded into per-character arrays so segments can be sliced. */
    private class LaneMaterial(
        val characters: List<String>,
        arrivals: List<Int>,
        /** Chapters backed by finals form the prefix [0, finalCount). */
        val finalCount: Int,
        finalIndexOfChar: List<Int>,
        val finals: List<CaptionLaneState.FinalizedSegment>,
    ) {
        val arrivals: List<Int>
        /** Character index → index into `finals`, -1 for volatile characters. */
        val finalIndexOfChar: List<Int>

        init {
            val padded = arrivals.toMutableList()
            while (padded.size < characters.size) {
                padded.add(arrivals.lastOrNull() ?: 0)
            }
            val indexMap = finalIndexOfChar.toMutableList()
            while (indexMap.size < characters.size) {
                indexMap.add(-1)
            }
            this.arrivals = padded
            this.finalIndexOfChar = indexMap
        }

        constructor(lane: CaptionLaneState) : this(
            characters = GraphemeString.of(lane.text).chars,
            arrivals = lane.arrivalMs,
            finalCount = lane.finalCharacterCount,
            finalIndexOfChar = buildMap(lane),
            finals = lane.finals.toList(),
        )

        /**
         * Cumulative character ends of the finals, ascending — the row
         * boundaries the analyzer itself committed to.
         */
        val finalEnds: List<Int>
            get() {
                val ends = ArrayList<Int>()
                var offset = 0
                for (final in finals) {
                    offset += GraphemeString.of(final.text).length
                    ends.add(offset)
                }
                return ends
            }

        val isEmpty: Boolean get() = characters.isEmpty()

        companion object {
            private fun buildMap(lane: CaptionLaneState): List<Int> {
                val count = GraphemeString.of(lane.text).length
                val map = MutableList(count) { -1 }
                var offset = 0
                for ((index, final) in lane.finals.withIndex()) {
                    val end = minOf(offset + GraphemeString.of(final.text).length, count)
                    for (position in offset until end) {
                        map[position] = index
                    }
                    offset += GraphemeString.of(final.text).length
                }
                return map
            }
        }
    }

    /**
     * Splits `material[range]` into sentence fragments, merges whitespace- or
     * punctuation-only fragments into their neighbours, and builds one row
     * per fragment. `isFinalGate` additionally requires the row to sit inside
     * finalized source characters.
     */
    private fun rowsFrom(
        material: LaneMaterial,
        range: CharRange,
        languageID: String,
        isFinalGate: Boolean,
        extraBoundaries: List<Int> = emptyList(),
    ): List<Row> {
        // A boundary position always ends a row, even mid-sentence.
        val fragments = ArrayList<CharRange>()
        for (piece in splitRange(range, extraBoundaries)) {
            fragments.addAll(sentenceFragments(material.characters, piece))
        }
        val merged = mergeNonLexicalFragments(fragments, material.characters)
        return merged.mapNotNull { fragment ->
            val display = trimmedRange(fragment, material.characters) ?: return@mapNotNull null
            val text = material.characters.subList(display.start, display.end).joinToString("")
            val firstFinal = material.finalIndexOfChar[display.start]
            Row(
                languageID = languageID,
                text = text,
                stableLength = GraphemeString.of(text).length,
                isTerminated = isTerminated(material.characters, display),
                isFinal = isFinalGate && fragment.end <= material.finalCount,
                lastArrivalMs = material.arrivals.subList(display.start, display.end).maxOrNull() ?: 0,
                speakerIndex = if (firstFinal >= 0) material.finals[firstFinal].speakerIndex else null,
                primaryRange = fragment,
            )
        }
    }

    /** Splits `range` at each boundary strictly inside it. */
    private fun splitRange(range: CharRange, boundaries: List<Int>): List<CharRange> {
        val pieces = ArrayList<CharRange>()
        var start = range.start
        for (boundary in boundaries) {
            if (boundary > start && boundary < range.end) {
                pieces.add(CharRange(start, boundary))
                start = boundary
            }
        }
        pieces.add(CharRange(start, range.end))
        return pieces
    }

    // MARK: - Sentence splitting

    private fun sentenceFragments(characters: List<String>, range: CharRange): List<CharRange> {
        val fragments = ArrayList<CharRange>()
        var start = range.start
        var index = range.start
        while (index < range.end) {
            if (terminates(characters, index, range)) {
                fragments.add(CharRange(start, index + 1))
                start = index + 1
            }
            index += 1
        }
        if (start < range.end) {
            fragments.add(CharRange(start, range.end))
        }
        return fragments
    }

    /**
     * True when `characters[index]` ends a sentence. `.` terminates only when
     * not part of "..." and not a known non-terminal abbreviation; CJK
     * terminators terminate immediately.
     */
    private fun terminates(characters: List<String>, index: Int, range: CharRange): Boolean {
        when (characters[index]) {
            "。", "！", "？", "!", "?" -> return true
            "." -> {
                if (index > range.start && characters[index - 1] == ".") return false
                val next = index + 1
                if (!(next >= range.end || characters[next].isWhitespaceGrapheme())) return false
                val preceding = characters.subList(range.start, index + 1).takeLast(64).joinToString("")
                val following = if (next < range.end) {
                    characters.subList(next, range.end).take(64).joinToString("")
                } else {
                    null
                }
                return !SentenceBoundaryHeuristics.endsWithLikelyNonTerminalAbbreviation(
                    preceding, following
                )
            }
            else -> return false
        }
    }

    /**
     * A fragment with no letter or digit attaches to the previous row; a
     * leading one attaches forward. Rows never start punctuation-only.
     */
    private fun mergeNonLexicalFragments(
        fragments: List<CharRange>,
        characters: List<String>,
    ): List<CharRange> {
        val merged = ArrayList<CharRange>()
        var pendingLead: CharRange? = null
        for (fragment in fragments) {
            if (hasLexicalContent(characters.subList(fragment.start, fragment.end))) {
                val start = pendingLead?.start ?: fragment.start
                pendingLead = null
                merged.add(CharRange(start, fragment.end))
            } else if (merged.isNotEmpty()) {
                merged[merged.size - 1] = CharRange(merged[merged.size - 1].start, fragment.end)
            } else {
                pendingLead = fragment
            }
        }
        return merged
    }

    private fun hasLexicalContent(characters: List<String>): Boolean {
        return characters.any { character ->
            character.codePoints().toArray().any {
                CharSets.isLetter(it) || CharSets.isDecimalDigit(it)
            }
        }
    }

    private fun trimmedRange(range: CharRange, characters: List<String>): CharRange? {
        var lower = range.start
        var upper = range.end
        while (lower < upper && characters[lower].isWhitespaceGrapheme()) lower += 1
        while (upper > lower && characters[upper - 1].isWhitespaceGrapheme()) upper -= 1
        return if (lower < upper) CharRange(lower, upper) else null
    }

    private fun isTerminated(characters: List<String>, range: CharRange): Boolean {
        if (range.isEmpty) return false
        val last = range.last
        when (characters[last]) {
            "。", "！", "？", "!", "?" -> return true
            "." -> {
                if (!(range.start == last || characters[last - 1] != ".")) return false
                return !SentenceBoundaryHeuristics.endsWithLikelyNonTerminalAbbreviation(
                    characters.subList(range.start, last + 1).takeLast(64).joinToString(""),
                    null,
                )
            }
            else -> return false
        }
    }

    /**
     * The live row's settled prefix: for Latin text everything before the
     * trailing partial token, for CJK everything but the final character.
     */
    private fun liveStableLengthOf(text: String): Int {
        val characters = GraphemeString.of(text).chars
        if (characters.isEmpty()) return 0
        if (text.codePoints().toArray().any(LanguageIdentity::isCJKScalar)) {
            return characters.size - 1
        }
        val whitespace = characters.indexOfLast { it.isWhitespaceGrapheme() }
        if (whitespace >= 0) return whitespace
        return 0
    }

    // MARK: - Dual lane

    private enum class Script {
        HAN, LATIN, NEUTRAL
    }

    private data class ScriptSegment(var range: CharRange, var isLatin: Boolean)

    private fun dualRows(
        primary: CaptionLaneState,
        secondary: CaptionLaneState,
        config: ComposerConfig,
    ): List<Row> {
        val material = LaneMaterial(primary)
        val segments = scriptSegmentsOf(material.characters).toMutableList()
        mergeShortLatinSegments(segments, material.characters)

        // boundary_i: min arrival of the first non-Latin segment after a Latin
        // script segment — the audio point where the heard lane switched back.
        var lastLatinSegment = -1
        val boundaryAfter = mutableMapOf<Int, Int>()
        for ((index, segment) in segments.withIndex()) {
            if (!segment.isLatin) continue
            lastLatinSegment = index
            var boundary = Int.MAX_VALUE
            for (later in segments.subList(index + 1, segments.size)) {
                if (!later.isLatin) {
                    boundary = material.arrivals.subList(later.range.start, later.range.end)
                        .minOrNull() ?: Int.MAX_VALUE
                    break
                }
            }
            boundaryAfter[index] = boundary
        }

        // Each final-end-split subRange is one Latin unit L_i, in primary order.
        val unitFirstArrival = ArrayList<Int>()
        val unitNextBoundary = ArrayList<Int>()
        val unitPreviousBoundary = ArrayList<Int>()
        var previousLatinSegment = -1
        for ((index, segment) in segments.withIndex()) {
            if (!segment.isLatin) continue
            for (subRange in splitRange(segment.range, material.finalEnds)) {
                unitFirstArrival.add(
                    material.arrivals.subList(subRange.start, subRange.end).minOrNull() ?: 0
                )
                unitNextBoundary.add(boundaryAfter[index] ?: Int.MAX_VALUE)
                // boundary_{i-1}: the Han boundary after the previous Latin
                // script segment; units inside one script segment share it.
                unitPreviousBoundary.add(
                    if (previousLatinSegment >= 0) {
                        boundaryAfter[previousLatinSegment] ?: Int.MAX_VALUE
                    } else {
                        Int.MAX_VALUE
                    }
                )
            }
            previousLatinSegment = index
        }

        // Exclusive, greedy, in-order assignment of English islands.
        val islands = englishIslands(secondary)
        if (unitFirstArrival.isEmpty()) {
            val standalone = rowsFrom(
                material,
                CharRange(0, material.characters.size),
                config.primaryLanguageID,
                isFinalGate = true,
                extraBoundaries = material.finalEnds,
            ).toMutableList()
            val english = englishMaterial(
                islands,
                includeVolatile = secondary.volatileRangeStartMs != null,
                secondary = secondary,
            )
            if (!english.isEmpty) {
                standalone += rowsFrom(
                    english,
                    CharRange(0, english.characters.size),
                    config.secondaryLanguageID,
                    isFinalGate = true,
                ).map { it.copy(primaryRange = CharRange(0, 0)) }
            }
            return standalone.sortedBy { it.lastArrivalMs }
        }
        val assigned: MutableList<MutableList<SecondaryIsland>> =
            MutableList(unitFirstArrival.size) { mutableListOf() }
        for (island in islands) {
            for (unit in unitFirstArrival.indices) {
                val nextBoundary = unitNextBoundary[unit]
                val previousBoundary = unitPreviousBoundary[unit]
                val eligible = (nextBoundary == Int.MAX_VALUE ||
                    island.endMs <= nextBoundary + 300) &&
                    island.startMs >= unitFirstArrival[unit] - 8_000 &&
                    (unit == 0 ||
                        (previousBoundary != Int.MAX_VALUE &&
                            island.startMs >= previousBoundary - 1_500))
                if (eligible) {
                    assigned[unit].add(island)
                    break
                }
            }
        }

        // The secondary volatile joins only the last Latin unit, and only when
        // the last Latin segment is also the primary's last segment.
        var volatileUnit: Int? = null
        val volatileStart = secondary.volatileRangeStartMs
        if (volatileStart != null &&
            unitFirstArrival.isNotEmpty() &&
            lastLatinSegment == segments.size - 1
        ) {
            val last = unitFirstArrival.size - 1
            if (last == 0 || volatileStart >= unitPreviousBoundary[last] - 1_500) {
                volatileUnit = last
            }
        }

        val rows = ArrayList<Row>()
        var unit = 0
        for (segment in segments) {
            if (!segment.isLatin) {
                rows.addAll(
                    rowsFrom(
                        material,
                        segment.range,
                        config.primaryLanguageID,
                        isFinalGate = true,
                        extraBoundaries = material.finalEnds,
                    )
                )
                continue
            }

            // A primary final boundary splits a Latin segment too.
            for (subRange in splitRange(segment.range, material.finalEnds)) {
                val english = englishMaterial(
                    assigned[unit],
                    includeVolatile = volatileUnit == unit,
                    secondary = secondary,
                )
                val primaryFinalizedPastSegment = subRange.end <= material.finalCount
                if (english.isEmpty || english.characters.joinToString("").trimWhitespaceAndNewlines().isEmpty()) {
                    // No usable English coverage: keep the primary lane's Latin text.
                    rows.addAll(rowsFrom(material, subRange, config.secondaryLanguageID, isFinalGate = true))
                } else {
                    // An English row is final only when its text came wholly from
                    // secondary finals and the primary finalized past the segment.
                    val segmentRows = rowsFrom(
                        english,
                        CharRange(0, english.characters.size),
                        config.secondaryLanguageID,
                        isFinalGate = primaryFinalizedPastSegment,
                    ).map { it.copy(primaryRange = subRange) }
                    rows.addAll(segmentRows)
                }
                unit += 1
            }
        }
        return rows
    }

    /**
     * Maximal script runs; neutral characters stay inside the open segment,
     * so a run of them between scripts belongs to the preceding segment.
     */
    private fun scriptSegmentsOf(characters: List<String>): List<ScriptSegment> {
        val segments = ArrayList<ScriptSegment>()
        var openScript: Script? = null
        var segmentStart = 0
        for (index in characters.indices) {
            val script = classify(characters[index])
            if (script == Script.NEUTRAL) continue
            if (script == openScript) continue
            val open = openScript
            if (open != null) {
                segments.add(ScriptSegment(CharRange(segmentStart, index), open == Script.LATIN))
            }
            openScript = script
            segmentStart = index
        }
        val open = openScript
        if (open != null && segmentStart < characters.size) {
            segments.add(ScriptSegment(CharRange(segmentStart, characters.size), open == Script.LATIN))
        }
        return segments
    }

    private fun classify(character: String): Script {
        for (scalar in character.codePoints().toArray()) {
            if (LanguageIdentity.isCJKScalar(scalar)) return Script.HAN
            if (LanguageIdentity.isLatinScalar(scalar)) return Script.LATIN
        }
        return Script.NEUTRAL
    }

    /**
     * A Latin span counts as its own segment when it has at least two Latin
     * words or eight Latin letters; shorter spans merge into the surrounding
     * Han segment so inline words like "demo" stay in a zh row.
     */
    private fun qualifiesAsLatin(characters: List<String>): Boolean {
        var words = 0
        var letters = 0
        var inWord = false
        for (character in characters) {
            val latin = character.codePoints().toArray().any(LanguageIdentity::isLatinScalar)
            if (latin) {
                letters += 1
                inWord = true
            } else if (inWord) {
                words += 1
                inWord = false
            }
        }
        if (inWord) words += 1
        return words >= 2 || letters >= 8
    }

    private fun mergeShortLatinSegments(
        segments: MutableList<ScriptSegment>,
        characters: List<String>,
    ) {
        var index = 0
        while (index < segments.size) {
            val segment = segments[index]
            if (!(segment.isLatin &&
                    !qualifiesAsLatin(characters.subList(segment.range.start, segment.range.end)) &&
                    segments.size > 1)
            ) {
                index += 1
                continue
            }
            val hasPrevious = index > 0
            val hasNext = index + 1 < segments.size
            if (hasPrevious && hasNext &&
                !segments[index - 1].isLatin && !segments[index + 1].isLatin
            ) {
                segments[index - 1].range = CharRange(
                    segments[index - 1].range.start, segments[index + 1].range.end
                )
                segments.subList(index, index + 2).clear()
            } else if (hasPrevious) {
                segments[index - 1].range = CharRange(
                    segments[index - 1].range.start, segment.range.end
                )
                segments[index - 1].isLatin = false
                segments.removeAt(index)
            } else if (hasNext) {
                segments[index + 1].range = CharRange(
                    segment.range.start, segments[index + 1].range.end
                )
                segments.removeAt(index)
            } else {
                index += 1
            }
        }
    }

    /**
     * One confident Latin sentence inside a secondary final — the
     * analyzer's own run boundaries, so a mixed pinyin+English final
     * contributes only its English sentences.
     */
    private data class SecondaryIsland(
        val finalIndex: Int,
        /** Character range inside the final's text. */
        val charRange: CharRange,
        val startMs: Int,
        val endMs: Int,
    )

    /** Every assignment-eligible island from the secondary lane's finals, in start order. */
    private fun englishIslands(secondary: CaptionLaneState): List<SecondaryIsland> {
        val islands = ArrayList<SecondaryIsland>()
        for ((index, final) in secondary.finals.withIndex()) {
            islands.addAll(islandsInFinal(final, index, secondary))
        }
        return islands.sortedBy { it.startMs }
    }

    /**
     * Split the final's runs into sentences — a run ending a sentence
     * (same terminator rules as the row splitter) closes it — and keep each
     * sentence containing Latin whose mean run confidence reaches 0.6.
     */
    private fun islandsInFinal(
        final: CaptionLaneState.FinalizedSegment,
        index: Int,
        secondary: CaptionLaneState,
    ): List<SecondaryIsland> {
        val runs = final.runs
        val hasTiming = runs.any { it.startMs != null }
        val hasConfidence = runs.any { it.confidence != null }
        if (runs.isEmpty() || !hasTiming || !hasConfidence) {
            // No run data to segment on: the whole final is one candidate.
            if ((secondary.meanConfidenceOfFinal(index) ?: 0.0) < 0.6) return emptyList()
            return listOf(
                SecondaryIsland(
                    finalIndex = index,
                    charRange = CharRange(0, GraphemeString.of(final.text).length),
                    startMs = final.rangeStartMs,
                    endMs = final.rangeEndMs,
                )
            )
        }

        val islands = ArrayList<SecondaryIsland>()
        var charOffset = 0
        var sentenceStart = 0
        var confidences = ArrayList<Double>()
        var timedStart: Int? = null
        var timedEnd: Int? = null

        fun closeSentence(end: Int) {
            try {
                if (end <= sentenceStart) return
                val characters = GraphemeString.of(final.text).chars.subList(sentenceStart, end)
                val hasLatin = characters.any {
                    it.codePoints().toArray().any(LanguageIdentity::isLatinScalar)
                }
                if (!hasLatin || confidences.isEmpty()) return
                val mean = confidences.sum() / confidences.size
                val start = timedStart
                val endMs = timedEnd
                if (!(mean >= 0.6 && start != null && endMs != null)) return
                islands.add(SecondaryIsland(index, CharRange(sentenceStart, end), start, endMs))
            } finally {
                sentenceStart = end
                confidences = ArrayList()
                timedStart = null
                timedEnd = null
            }
        }

        for ((runIndex, run) in runs.withIndex()) {
            run.confidence?.let { confidences.add(it) }
            run.startMs?.let { start ->
                if (timedStart == null) timedStart = start
                timedEnd = start + (run.durationMs ?: 0)
            }
            charOffset += GraphemeString.of(run.text).length
            val nextText = if (runIndex + 1 < runs.size) runs[runIndex + 1].text else null
            if (SentenceBoundaryHeuristics.endsWithLikelySentenceTerminator(run.text, nextText)) {
                closeSentence(charOffset)
            }
        }
        closeSentence(charOffset)
        return islands
    }

    /**
     * The secondary lane's text for one Latin unit: its assigned islands in
     * order plus the volatile tail when assigned.
     */
    private fun englishMaterial(
        islands: List<SecondaryIsland>,
        includeVolatile: Boolean,
        secondary: CaptionLaneState,
    ): LaneMaterial {
        val characters = ArrayList<String>()
        val arrivals = ArrayList<Int>()
        val finalIndexOfChar = ArrayList<Int>()
        var finalCount = 0
        var offset = 0
        val finalOffsets = ArrayList<Int>()
        for (final in secondary.finals) {
            finalOffsets.add(offset)
            offset += GraphemeString.of(final.text).length
        }
        for (island in islands) {
            val final = secondary.finals[island.finalIndex]
            val base = finalOffsets[island.finalIndex]
            val count = island.charRange.count
            characters.addAll(
                GraphemeString.of(final.text).chars.subList(island.charRange.start, island.charRange.end)
            )
            val arrivalStart = minOf(base + island.charRange.start, secondary.arrivalMs.size)
            val arrivalEnd = minOf(base + island.charRange.end, secondary.arrivalMs.size)
            arrivals.addAll(secondary.arrivalMs.subList(arrivalStart, arrivalEnd))
            repeat(count) { finalIndexOfChar.add(island.finalIndex) }
            finalCount += count
        }
        if (includeVolatile && secondary.volatileRangeStartMs != null) {
            val volatileCharacters = GraphemeString.of(secondary.volatileText).chars
            characters.addAll(volatileCharacters)
            val volatileOffset = secondary.finalCharacterCount
            arrivals.addAll(
                secondary.arrivalMs.subList(
                    volatileOffset,
                    minOf(volatileOffset + volatileCharacters.size, secondary.arrivalMs.size),
                )
            )
            repeat(volatileCharacters.size) { finalIndexOfChar.add(-1) }
        }
        return LaneMaterial(
            characters = characters,
            arrivals = arrivals,
            finalCount = finalCount,
            finalIndexOfChar = finalIndexOfChar,
            finals = secondary.finals.toList(),
        )
    }
}
