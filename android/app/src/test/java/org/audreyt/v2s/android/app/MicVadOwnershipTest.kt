package org.audreyt.v2s.android.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicVadOwnershipTest {
    private var active = true
    private val ownership = MicVadOwnership { active }

    @Test
    fun completionAfterStopDisposesTapAndEngineOnce() {
        val startup = ownership.begin()
        val tap = FakeTap()
        active = false
        ownership.stop()

        val adopted = startup.handoff(tap::dispose)
        ownership.stop()

        assertFalse("Stopped run must not adopt a tap", adopted)
        assertEquals("Stopped run must stop its tap and close its engine once", listOf("stop", "close"), tap.cleanup)
    }

    @Test
    fun oldCompletionIsRejectedWhileReplacementIsStillLoading() {
        val a = ownership.begin()
        ownership.stop()
        val b = ownership.begin()
        val tapA = FakeTap()
        val tapB = FakeTap()

        val adoptedA = a.handoff(tapA::dispose)
        val adoptedB = b.handoff(tapB::dispose)
        ownership.stop()

        assertFalse("A must not become owner while B is loading", adoptedA)
        assertTrue("B must be able to complete after A is rejected", adoptedB)
        assertEquals(listOf("stop", "close"), tapA.cleanup)
        assertEquals(listOf("stop", "close"), tapB.cleanup)
    }

    @Test
    fun oldCompletionCannotReplaceOwnedTap() {
        val a = ownership.begin()
        val tapA = FakeTap()
        ownership.stop()
        val b = ownership.begin()
        val tapB = FakeTap()
        assertTrue(b.handoff(tapB::dispose))

        a.handoff(tapA::dispose)
        val cleanupBeforeStop = tapB.cleanup.toList()
        ownership.stop()
        ownership.stop()

        assertEquals("A must not overwrite B's cleanup slot", listOf("stop", "close"), tapB.cleanup)
        assertEquals("B must stay live until stopped", emptyList<String>(), cleanupBeforeStop)
        assertEquals("Stale A must be disposed exactly once", listOf("stop", "close"), tapA.cleanup)
    }

    @Test
    fun queuedEdgeFromOldTapIsNotDeliveredToReplacement() {
        val a = ownership.begin()
        assertTrue(a.handoff(FakeTap()::dispose))
        val delivered = mutableListOf<String>()
        val queuedEdge = { a.deliver { delivered += "A edge" } }
        ownership.stop()
        val b = ownership.begin()
        assertTrue(b.handoff(FakeTap()::dispose))

        queuedEdge()
        b.deliver { delivered += "B edge" }

        assertEquals("Only the current tap's edge may reach the caption driver", listOf("B edge"), delivered)
    }

    @Test
    fun queuedStatusAndErrorFromOldStartupAreNotDelivered() {
        val a = ownership.begin()
        val delivered = mutableListOf<String>()
        val queuedSource = { a.deliver { delivered += "A source" } }
        val queuedError = { a.deliver { delivered += "A error" } }
        ownership.stop()
        val b = ownership.begin()

        queuedSource()
        queuedError()
        b.deliver { delivered += "B error" }

        assertEquals("Only the current run may report a source or fallback", listOf("B error"), delivered)
    }

    @Test
    fun destroyDuringLoadRejectsCompletionEvenWithActiveStatus() {
        val startup = ownership.begin()
        val tap = FakeTap()
        // onDestroy uses the same teardown and does not clear the activity's active flag.
        ownership.stop()

        val adopted = startup.handoff(tap::dispose)

        assertFalse("Destroy must invalidate startup without an inactive status", adopted)
        assertEquals("Destroy must release late resources", listOf("stop", "close"), tap.cleanup)
    }

    @Test
    fun currentStartupCanDeliverCallbacksAndOnlyDisposesWhenStopped() {
        val startup = ownership.begin()
        val tap = FakeTap()
        val delivered = mutableListOf<String>()

        assertTrue("Current startup must be accepted", startup.handoff(tap::dispose))
        startup.deliver { delivered += "started" }
        assertEquals(listOf("started"), delivered)
        assertEquals("A current tap must stay live until stopped", emptyList<String>(), tap.cleanup)

        ownership.stop()
        ownership.stop()
        assertEquals("Repeated stop must not dispose the current tap twice", listOf("stop", "close"), tap.cleanup)
    }

    private class FakeTap {
        val cleanup = mutableListOf<String>()

        fun dispose() {
            cleanup += "stop"
            cleanup += "close"
        }
    }
}
