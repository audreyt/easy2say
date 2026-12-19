package org.audreyt.v2s.android.core

/**
 * Deterministic reducer: recognizer events in, `CaptionDocument` +
 * translation-request effects out. Sealing and translation are recomputed on
 * every input; `nextWakeMs` tells the driver when [CaptionInput.Tick] is next
 * needed. Port of Swift `CaptionCore`.
 */
class CaptionCore(
    correct: (String, String) -> String = { text, _ -> text },
) {
    private val correct: (String, String) -> String = correct

    var document: CaptionDocument = CaptionDocument(emptyList(), 0)
        private set

    companion object {
        /** Row cap: oldest rows are dropped beyond this. */
        private const val ROW_LIMIT = 400

        /** The offset must land at or after `lastArrivalMs - VAD_SEAL_AUDIO_SLACK_MS`. */
        private const val VAD_SEAL_AUDIO_SLACK_MS = 1_200

        /** A failed final translation may be retried once after this delay. */
        private const val FINAL_RETRY_MS = 2_000.0
        private const val CACHE_LIMIT = 512
    }

    private class SessionState(val config: CaptionSessionConfig) {
        val primary: CaptionLaneState = CaptionLaneState()
        val secondary: CaptionLaneState? =
            if (config.secondaryLanguageID.isEmpty()) null else CaptionLaneState()

        /**
         * Rows that met the freeze bar: their lane text was dropped, so they
         * never recompose or re-evaluate — they keep their IDs as displayed.
         */
        val frozenRows: MutableList<CaptionRow> = mutableListOf()

        /**
         * Absolute ordinal for composed index 0: every composed position
         * below it has been frozen or dropped, so row IDs stay stable.
         */
        var composedBase: Int = 0

        /** Live rows are only created at absolute ordinals ≥ this floor. */
        var displayFloor: Int = 0
        var rows: MutableList<CaptionRow> = mutableListOf()

        /** Keyed by absolute row ordinal. */
        val runtimes: MutableMap<Int, RowRuntime> = mutableMapOf()
        var pendingOffsetAudioMs: Int? = null
        var pendingOffsetWallMs: Double? = null
        var stopped: Boolean = false
        var primarySpeaking = false
    }

    /** Mutable per-row bookkeeping that must not affect `document` equality. */
    private class RowRuntime {
        var text: String = ""
        var isTerminated: Boolean = false
        var lastArrivalMs: Int = 0

        /** The row's primary-lane character range (freeze checks). */
        var primaryCharStart: Int = 0
        var primaryCharEnd: Int = 0
        var textChangedWallMs: Double = 0.0
        var lastDraftText: String = ""
        var lastDraftWallMs: Double? = null
        var draftRequestID: Int? = null
        var lastArrivedTranslation: String = ""
    }

    private data class TranslationKey(val text: String, val from: String, val to: String)

    private data class RequestRecord(
        val rowID: CaptionRowID,
        val key: TranslationKey,
        val isDraft: Boolean,
    )

    private val sessions: MutableMap<Int, SessionState> = mutableMapOf()
    private var nextRequestID: Int = 1
    private val requests: MutableMap<Int, RequestRecord> = mutableMapOf()
    private val cache: MutableMap<TranslationKey, String> = mutableMapOf()

    /** LRU order, oldest first. */
    private val cacheOrder: MutableList<TranslationKey> = mutableListOf()
    private val finalRequested: MutableSet<TranslationKey> = mutableSetOf()
    private val finalFailedAt: MutableMap<TranslationKey, Double> = mutableMapOf()
    private val finalRetried: MutableSet<TranslationKey> = mutableSetOf()
    private var wake: Double? = null

    val nextWakeMs: Double? get() = wake

    fun apply(input: CaptionInput, nowMs: Double): List<CaptionEffect> {
        when (input) {
            is CaptionInput.SessionStarted -> {
                sessions[input.config.sessionID] = SessionState(input.config)
            }
            is CaptionInput.Result -> {
                val session = sessions[input.sessionID] ?: return postlude(nowMs)
                if (session.stopped) return postlude(nowMs)
                val language = LanguageIdentity.canonicalLanguageID(input.event.lane.languageID)
                if (LanguageIdentity.areEquivalent(language, session.config.primaryLanguageID)) {
                    session.primary.apply(input.event)
                    if (input.event.isFinal) session.primarySpeaking = false
                } else if (session.secondary != null &&
                    LanguageIdentity.areEquivalent(language, session.config.secondaryLanguageID)
                ) {
                    session.secondary.apply(input.event)
                    // An onset can precede the first Mandarin hypothesis.
                    if (session.primarySpeaking && session.primary.text.isEmpty()) return postlude(nowMs)
                } else {
                    return postlude(nowMs)
                }
                composeTurn(session, nowMs)
            }
            is CaptionInput.LaneAbandoned -> {
                val session = sessions[input.lane.sessionID] ?: return postlude(nowMs)
                val secondary = session.secondary ?: return postlude(nowMs)
                if (session.stopped) return postlude(nowMs)
                if (LanguageIdentity.areEquivalent(input.lane.languageID, session.config.primaryLanguageID)) {
                    session.primarySpeaking = false
                    session.primary.discardVolatile()
                } else if (LanguageIdentity.areEquivalent(input.lane.languageID, session.config.secondaryLanguageID)) {
                    secondary.discardVolatile()
                }
                composeTurn(session, nowMs)
            }
            is CaptionInput.Vad -> {
                val session = sessions[input.sessionID]
                if (session != null) {
                    when (input.edge) {
                        VADEdge.OFFSET -> {
                            session.pendingOffsetAudioMs = input.audioMs
                            session.pendingOffsetWallMs = nowMs
                        }
                        VADEdge.ONSET -> {
                            session.primarySpeaking = true
                            session.pendingOffsetAudioMs = null
                            session.pendingOffsetWallMs = null
                        }
                    }
                }
            }
            is CaptionInput.TranslationCompleted -> {
                completeTranslation(input.requestID, input.text, nowMs)
            }
            CaptionInput.Tick -> {}
            is CaptionInput.SessionStopped -> {
                val session = sessions[input.sessionID]
                if (session != null) {
                    session.stopped = true
                    // Recompose so every row is marked final as well as sealed.
                    recompose(input.sessionID, nowMs)
                }
            }
            CaptionInput.Reset -> {
                sessions.clear()
                requests.clear()
                cache.clear()
                cacheOrder.clear()
                finalRequested.clear()
                finalFailedAt.clear()
                finalRetried.clear()
                nextRequestID = 1
                wake = null
                if (document.rows.isNotEmpty()) {
                    document = CaptionDocument(emptyList(), document.revision + 1)
                }
                return emptyList()
            }
        }
        return postlude(nowMs)
    }

    private fun postlude(nowMs: Double): List<CaptionEffect> {
        val effects = evaluate(nowMs)
        rebuildDocument()
        return effects
    }

    // MARK: - Recomposition

    // The Android driver orders turns with a shared cursor. A secondary
    // final can supply an English span until the primary settles or misses.
    private fun composeTurn(session: SessionState, nowMs: Double) {
        val secondary = session.secondary
        val commitTurn = secondary != null && (session.primary.finals.isNotEmpty() ||
            (!session.primarySpeaking && session.primary.text.isEmpty() && secondary.finals.isNotEmpty()))
        if (commitTurn) secondary?.discardVolatile()
        recompose(session.config.sessionID, nowMs)
        if (!commitTurn) return
        session.composedBase = session.rows.lastOrNull()?.id?.ordinal?.plus(1) ?: session.displayFloor
        session.primary.dropLeadingFinals(session.primary.finals.size)
        secondary?.dropLeadingFinals(secondary.finals.size)
        session.pendingOffsetAudioMs = null
        session.pendingOffsetWallMs = null
    }

    private fun recompose(sessionID: Int, nowMs: Double) {
        val session = sessions[sessionID] ?: return
        val composed = CaptionComposer.compose(
            primary = session.primary,
            secondary = session.secondary,
            config = ComposerConfig(
                primaryLanguageID = session.config.primaryLanguageID,
                secondaryLanguageID = session.config.secondaryLanguageID,
                correct = correct,
            ),
        )
        val rows = ArrayList<CaptionRow>()
        val runtimes = mutableMapOf<Int, RowRuntime>()
        // Keep the committed prefix addressable for delayed translations.
        // Only the live tail is recomposed; rebuildDocument caps both.
        if (session.secondary != null) {
            for (row in session.rows) {
                if (row.id.ordinal >= session.composedBase) break
                rows.add(row)
                runtimes[row.id.ordinal] = session.runtimes.getValue(row.id.ordinal)
            }
        }
        for (row in composed) {
            val absoluteOrdinal = session.composedBase + row.ordinal
            if (absoluteOrdinal < session.displayFloor) continue
            val existing = session.rows.firstOrNull { it.id.ordinal == absoluteOrdinal }
                ?.takeIf { it.languageID == row.languageID }
            val runtime = existing?.let { session.runtimes[absoluteOrdinal] } ?: RowRuntime()
            if (runtime.text != row.text) {
                runtime.textChangedWallMs = nowMs
            }
            runtime.text = row.text
            runtime.isTerminated = row.isTerminated
            runtime.lastArrivalMs = row.lastArrivalMs
            runtime.primaryCharStart = row.primaryRange.start
            runtime.primaryCharEnd = row.primaryRange.end
            if (existing != null) {
                rows.add(
                    existing.copy(
                        languageID = row.languageID,
                        text = row.text,
                        stableLength = row.stableLength,
                        isFinal = row.isFinal || session.stopped,
                        speakerIndex = row.speakerIndex,
                        targetLanguageID = translationTarget(row.languageID, session.config),
                    )
                )
            } else {
                rows.add(
                    CaptionRow(
                        id = CaptionRowID(sessionID, absoluteOrdinal),
                        languageID = row.languageID,
                        targetLanguageID = translationTarget(row.languageID, session.config),
                        text = row.text,
                        stableLength = row.stableLength,
                        isSealed = false,
                        isFinal = row.isFinal || session.stopped,
                        translation = "",
                        translationIsDraft = false,
                        speakerIndex = row.speakerIndex,
                        createdMs = nowMs,
                    )
                )
            }
            runtimes[absoluteOrdinal] = runtime
        }
        session.rows = rows
        session.runtimes.clear()
        session.runtimes.putAll(runtimes)
    }

    private fun translationTarget(heardLanguageID: String, config: CaptionSessionConfig): String {
        if (!config.translates) return ""
        if (config.secondaryLanguageID.isNotEmpty() &&
            LanguageIdentity.isEnglish(heardLanguageID) &&
            LanguageIdentity.areEquivalent(heardLanguageID, config.secondaryLanguageID)
        ) {
            // Dual lane: English rows translate into the other lane's language.
            return config.primaryLanguageID
        }
        return config.targetLanguageID
    }

    // MARK: - Completion

    private fun completeTranslation(requestID: Int, text: String?, nowMs: Double) {
        val record = requests.remove(requestID) ?: return
        val session = sessions[record.rowID.sessionID]
        val current = session?.rows?.firstOrNull { it.id == record.rowID }
        val runtime = session?.runtimes?.get(record.rowID.ordinal)
        if (record.isDraft && runtime?.draftRequestID == requestID) {
            runtime.draftRequestID = null
        }
        if (text != null) {
            // Only final translations enter the cache; drafts populate the
            // row's lastArrivedTranslation (a final for the same text is still
            // requested once the row seals).
            if (!record.isDraft) {
                cacheInsert(record.key, text)
            }
            // A provisional ordinal may have switched languages or text.
            if (runtime != null && current?.languageID == record.key.from &&
                current.text == record.key.text && current.targetLanguageID == record.key.to
            ) {
                runtime.lastArrivedTranslation = text
            }
        } else if (!record.isDraft) {
            finalFailedAt[record.key] = nowMs
        }
    }

    // MARK: - Evaluation

    /**
     * Recomputes sealing, translation display, and pending requests for every
     * session. Returns the effects this evaluation emits; also refreshes
     * `nextWakeMs` with the earliest pending timer.
     */
    private fun evaluate(nowMs: Double): List<CaptionEffect> {
        val effects = ArrayList<CaptionEffect>()
        var nextWake: Double? = null
        fun schedule(deadline: Double) {
            if (deadline > nowMs && deadline < (nextWake ?: Double.POSITIVE_INFINITY)) {
                nextWake = deadline
            }
        }

        for (sessionID in sessions.keys.sorted()) {
            val session = sessions[sessionID] ?: continue
            val lastIndex = session.rows.size - 1
            for (index in session.rows.indices) {
                var row = session.rows[index]
                val runtime = session.runtimes[row.id.ordinal] ?: RowRuntime()

                var sealed = session.stopped || index < lastIndex || row.isFinal
                if (!sealed) {
                    if (runtime.isTerminated) {
                        val offsetAudioMs = session.pendingOffsetAudioMs
                        val offsetWallMs = session.pendingOffsetWallMs
                        if (offsetAudioMs != null && offsetWallMs != null &&
                            offsetAudioMs >= runtime.lastArrivalMs - VAD_SEAL_AUDIO_SLACK_MS
                        ) {
                            if (nowMs - offsetWallMs >= session.config.timing.vadSealMs) {
                                sealed = true
                            } else {
                                schedule(offsetWallMs + session.config.timing.vadSealMs)
                            }
                        }
                    }
                    if (!sealed) {
                        if (nowMs - runtime.textChangedWallMs >= session.config.timing.idleSealMs) {
                            sealed = true
                        } else {
                            schedule(runtime.textChangedWallMs + session.config.timing.idleSealMs)
                        }
                    }
                }
                row = row.copy(isSealed = sealed)

                val target = row.targetLanguageID
                if (session.config.translates &&
                    target.isNotEmpty() &&
                    !LanguageIdentity.areEquivalent(row.languageID, target)
                ) {
                    val key = TranslationKey(row.text, row.languageID, target)
                    val cached = cacheLookup(key)
                    if (cached != null) {
                        row = row.copy(translation = cached, translationIsDraft = false)
                    } else if (runtime.lastArrivedTranslation.isNotEmpty()) {
                        row = row.copy(
                            translation = runtime.lastArrivedTranslation,
                            translationIsDraft = true,
                        )
                    } else if (row.text.isEmpty()) {
                        row = row.copy(translation = "")
                    }

                    if (sealed) {
                        if (!cache.containsKey(key) && !inflightFinal(key)) {
                            val failedAt = finalFailedAt[key]
                            if (failedAt != null) {
                                if (!finalRetried.contains(key)) {
                                    if (nowMs - failedAt >= FINAL_RETRY_MS) {
                                        effects.add(emitTranslation(row, key, isDraft = false))
                                        finalRetried.add(key)
                                    } else {
                                        schedule(failedAt + FINAL_RETRY_MS)
                                    }
                                }
                            } else if (!finalRequested.contains(key)) {
                                effects.add(emitTranslation(row, key, isDraft = false))
                                finalRequested.add(key)
                            }
                        }
                    } else if (session.config.timing.showsDraftTranslations &&
                        row.text != runtime.lastDraftText &&
                        runtime.draftRequestID == null
                    ) {
                        val lastDraft = runtime.lastDraftWallMs
                        if (lastDraft != null && nowMs - lastDraft < session.config.timing.draftSpacingMs) {
                            schedule(lastDraft + session.config.timing.draftSpacingMs)
                        } else if (runtime.lastDraftWallMs != null || hasDraftableContent(row.text)) {
                            val effect = emitTranslation(row, key, isDraft = true)
                            effects.add(effect)
                            runtime.lastDraftText = row.text
                            runtime.lastDraftWallMs = nowMs
                            runtime.draftRequestID = effect.request.id
                        }
                    }
                }

                session.rows[index] = row
                session.runtimes[row.id.ordinal] = runtime
            }
            if (session.secondary == null) freezeEligibleRows(session)
        }
        wake = nextWake
        return effects
    }

    /**
     * Freezes the longest eligible prefix of primary finals: every row lying
     * entirely within them is final, sealed, translation-complete, and not
     * among the last two rows. Frozen rows keep their IDs forever; the lane
     * forgets their characters so recompose stays O(live text).
     */
    private fun freezeEligibleRows(session: SessionState) {
        val rowCount = session.rows.size
        if (rowCount <= 2) return
        var cumulativeCharacters = 0
        var freezeFinals = 0
        var cutoffEnd = 0
        for ((index, final) in session.primary.finals.withIndex()) {
            cumulativeCharacters += GraphemeString.of(final.text).length
            var usable = true
            var hardBlocked = false
            for ((rowIndex, row) in session.rows.withIndex()) {
                val runtime = session.runtimes[row.id.ordinal]
                val rowEnd = runtime?.primaryCharEnd ?: Int.MAX_VALUE
                val rowStart = runtime?.primaryCharStart ?: 0
                if (rowEnd <= cumulativeCharacters) {
                    // Entirely inside the candidate prefix: must qualify.
                    val translated = !needsTranslation(row, session.config) ||
                        cache.containsKey(
                            TranslationKey(row.text, row.languageID, row.targetLanguageID)
                        )
                    if (!row.isFinal || !row.isSealed || !translated || rowIndex > rowCount - 3) {
                        usable = false
                        hardBlocked = true // larger prefixes cover it too
                        break
                    }
                } else if (rowStart < cumulativeCharacters) {
                    // Straddles the boundary — freezing here would erase its
                    // leading characters. A larger prefix may subsume it.
                    usable = false
                }
            }
            if (usable) {
                freezeFinals = index + 1
                cutoffEnd = cumulativeCharacters
            }
            if (hardBlocked) break
        }
        if (freezeFinals <= 0) return
        // Covered rows are a leading prefix of session.rows.
        val frozenCount = session.rows.takeWhile {
            (session.runtimes[it.id.ordinal]?.primaryCharEnd ?: Int.MAX_VALUE) <= cutoffEnd
        }.size
        val frozen = ArrayList(session.rows.subList(0, frozenCount))
        session.rows.subList(0, frozenCount).clear()
        for (row in frozen) {
            session.runtimes.remove(row.id.ordinal)
        }
        session.frozenRows.addAll(frozen)
        // Composed index 0 now maps past the last frozen row's ordinal.
        session.composedBase = (frozen.lastOrNull()?.id?.ordinal ?: (session.composedBase - 1)) + 1
        session.primary.dropLeadingFinals(freezeFinals)
    }

    private fun needsTranslation(row: CaptionRow, config: CaptionSessionConfig): Boolean =
        config.translates &&
            row.targetLanguageID.isNotEmpty() &&
            !LanguageIdentity.areEquivalent(row.languageID, row.targetLanguageID)

    /**
     * The first draft of a row needs a minimum of content; later drafts only
     * the spacing gate. CJK counts characters, Latin needs one complete word.
     */
    private fun hasDraftableContent(text: String): Boolean {
        var cjk = 0
        var word = false
        var completeWord = false
        for (scalar in text.codePoints().toArray()) {
            if (LanguageIdentity.isCJKScalar(scalar)) {
                cjk += 1
                if (word) completeWord = true
                word = false
            } else if (CharSets.isAlphanumeric(scalar)) {
                word = true
            } else if (word) {
                completeWord = true
                word = false
            }
        }
        return cjk >= 2 || completeWord
    }

    private fun emitTranslation(row: CaptionRow, key: TranslationKey, isDraft: Boolean): CaptionEffect.Translate {
        val request = CaptionTranslationRequest(
            id = nextRequestID,
            rowID = row.id,
            text = row.text,
            sourceLanguageID = key.from,
            targetLanguageID = key.to,
            isDraft = isDraft,
        )
        nextRequestID += 1
        requests[request.id] = RequestRecord(row.id, key, isDraft)
        return CaptionEffect.Translate(request)
    }

    private fun inflightFinal(key: TranslationKey): Boolean =
        requests.values.any { it.key == key && !it.isDraft }

    private fun cacheLookup(key: TranslationKey): String? = cache[key]

    private fun cacheInsert(key: TranslationKey, translation: String) {
        if (!cache.containsKey(key)) {
            cacheOrder.add(key)
        } else {
            cacheOrder.removeAll { it == key }
            cacheOrder.add(key)
        }
        cache[key] = translation
        while (cacheOrder.size > CACHE_LIMIT) {
            val oldest = cacheOrder.removeAt(0)
            cache.remove(oldest)
        }
    }

    // MARK: - Document

    /**
     * All rows (frozen + live) across sessions in document order:
     * first-appearance time, then session, then ordinal.
     */
    private fun allRows(): List<CaptionRow> {
        val rows = ArrayList<CaptionRow>()
        for (session in sessions.values) {
            rows.addAll(session.frozenRows)
            rows.addAll(session.rows)
        }
        rows.sortWith(compareBy({ it.createdMs }, { it.id.sessionID }, { it.id.ordinal }))
        return rows
    }

    private fun rebuildDocument() {
        val rows = allRows().toMutableList()
        // Enforce the row cap by dropping the oldest rows first.
        while (rows.size > ROW_LIMIT) {
            val dropped = rows.removeAt(0)
            val session = sessions[dropped.id.sessionID] ?: continue
            val frozenIndex = session.frozenRows.indexOfFirst { it.id == dropped.id }
            if (frozenIndex >= 0) session.frozenRows.removeAt(frozenIndex)
            val liveIndex = session.rows.indexOfFirst { it.id == dropped.id }
            if (liveIndex >= 0) {
                session.rows.removeAt(liveIndex)
                session.displayFloor = maxOf(session.displayFloor, dropped.id.ordinal + 1)
            }
            session.runtimes.remove(dropped.id.ordinal)
        }
        if (rows != document.rows) {
            document = CaptionDocument(rows, document.revision + 1)
        }
    }

    /** Testing aid: characters currently retained in a session's lanes. */
    fun laneCharacterCounts(sessionID: Int): Pair<Int, Int>? {
        val session = sessions[sessionID] ?: return null
        return Pair(
            GraphemeString.of(session.primary.text).length,
            session.secondary?.let { GraphemeString.of(it.text).length } ?: 0,
        )
    }
}
