package org.audreyt.v2s.android.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceBoundaryHeuristicsTest {
    @Test
    fun strongTerminators() {
        assertTrue(SentenceBoundaryHeuristics.endsWithLikelySentenceTerminator("Hello!"))
        assertTrue(SentenceBoundaryHeuristics.endsWithLikelySentenceTerminator("真的嗎？"))
        assertTrue(SentenceBoundaryHeuristics.endsWithLikelySentenceTerminator("結束。"))
        assertFalse(SentenceBoundaryHeuristics.endsWithLikelySentenceTerminator("Hello"))
        assertFalse(SentenceBoundaryHeuristics.endsWithLikelySentenceTerminator(""))
    }

    @Test
    fun plainPeriodIsTerminal() {
        assertTrue(SentenceBoundaryHeuristics.endsWithLikelySentenceTerminator("Hello world."))
        assertTrue(
            SentenceBoundaryHeuristics.endsWithLikelySentenceTerminator("Hello world.", "Next one")
        )
    }

    @Test
    fun titleAbbreviationsAreNonTerminalBeforeNames() {
        assertTrue(
            SentenceBoundaryHeuristics.endsWithLikelyNonTerminalAbbreviation("Mr.", "Smith arrived")
        )
        assertTrue(
            SentenceBoundaryHeuristics.endsWithLikelyNonTerminalAbbreviation("Dr.", "Chen said so")
        )
        // Before a lowercase continuation the period is terminal.
        assertFalse(
            SentenceBoundaryHeuristics.endsWithLikelyNonTerminalAbbreviation("Mr.", "went home")
        )
    }

    @Test
    fun initials() {
        assertTrue(
            SentenceBoundaryHeuristics.endsWithLikelyNonTerminalAbbreviation("J.", "Smith")
        )
        assertFalse(
            SentenceBoundaryHeuristics.endsWithLikelyNonTerminalAbbreviation("J.", "went")
        )
    }

    @Test
    fun multiInitials() {
        assertTrue(
            SentenceBoundaryHeuristics.endsWithLikelyNonTerminalAbbreviation("U.S.A.", "wins")
        )
        // With no following text a multi-initial period is terminal.
        assertFalse(SentenceBoundaryHeuristics.endsWithLikelyNonTerminalAbbreviation("U.S.A."))
    }
}
