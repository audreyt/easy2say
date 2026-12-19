package org.audreyt.v2s.android.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DualLaneSupervisorTest {
    private class RecordingListener : DualLaneSupervisor.Listener {
        var dualCount = 0
        val fallbacks = ArrayList<String>()
        override fun onDualReady() {
            dualCount++
        }
        override fun onSingleFallback(reason: String) {
            fallbacks.add(reason)
        }
    }

    @Test
    fun dualWhenBothReadyEitherOrder() {
        for (secondaryFirst in listOf(false, true)) {
            val listener = RecordingListener()
            val supervisor = DualLaneSupervisor(listener)
            if (secondaryFirst) supervisor.onSecondaryReady() else supervisor.onPrimaryReady()
            assertEquals(DualLaneSupervisor.State.PROBING, supervisor.state)
            if (secondaryFirst) supervisor.onPrimaryReady() else supervisor.onSecondaryReady()
            assertEquals(DualLaneSupervisor.State.DUAL, supervisor.state)
            assertEquals(1, listener.dualCount)
            assertTrue(listener.fallbacks.isEmpty())
        }
    }

    @Test
    fun secondaryFailureFallsBack() {
        val listener = RecordingListener()
        val supervisor = DualLaneSupervisor(listener)
        supervisor.onPrimaryReady()
        supervisor.onSecondaryFailed("no model")
        assertEquals(DualLaneSupervisor.State.SINGLE, supervisor.state)
        assertEquals(1, listener.fallbacks.size)
        assertTrue(listener.fallbacks.single().contains("no model"))
        assertEquals(listener.fallbacks.single(), supervisor.fallbackReason)
    }

    @Test
    fun timeoutFallsBackWhileProbingOnly() {
        val listener = RecordingListener()
        val probing = DualLaneSupervisor(listener)
        probing.onPrimaryReady()
        probing.onSecondaryTimeout()
        assertEquals(DualLaneSupervisor.State.SINGLE, probing.state)

        val engaged = DualLaneSupervisor(listener)
        engaged.onPrimaryReady()
        engaged.onSecondaryReady()
        engaged.onSecondaryTimeout()
        assertEquals(DualLaneSupervisor.State.DUAL, engaged.state)
    }

    @Test
    fun singleIsSticky() {
        val listener = RecordingListener()
        val supervisor = DualLaneSupervisor(listener)
        supervisor.onSecondaryFailed("down")
        supervisor.onPrimaryReady()
        supervisor.onSecondaryReady()
        assertEquals(DualLaneSupervisor.State.SINGLE, supervisor.state)
        assertEquals(1, listener.fallbacks.size)
        assertEquals(0, listener.dualCount)
    }

    @Test
    fun midSessionSecondaryFailureDemotes() {
        val listener = RecordingListener()
        val supervisor = DualLaneSupervisor(listener)
        supervisor.onPrimaryReady()
        supervisor.onSecondaryReady()
        supervisor.onSecondaryFailed("language unavailable")
        assertEquals(DualLaneSupervisor.State.SINGLE, supervisor.state)
        assertEquals(1, listener.fallbacks.size)
    }

    @Test
    fun primaryContentionAfterDualDemotes() {
        val listener = RecordingListener()
        val supervisor = DualLaneSupervisor(listener)
        supervisor.onPrimaryReady()
        supervisor.onSecondaryReady()
        supervisor.onPrimaryBusy()
        assertEquals(DualLaneSupervisor.State.SINGLE, supervisor.state)
        assertTrue(listener.fallbacks.single().contains("share the microphone"))
    }

    @Test
    fun primaryContentionWhileProbingKeepsWaiting() {
        val listener = RecordingListener()
        val supervisor = DualLaneSupervisor(listener)
        supervisor.onPrimaryBusy()
        assertEquals(DualLaneSupervisor.State.PROBING, supervisor.state)
        assertTrue(listener.fallbacks.isEmpty())
    }

    @Test
    fun secondaryBusyRetriesOnlyWhileProbing() {
        val listener = RecordingListener()
        val supervisor = DualLaneSupervisor(listener)
        supervisor.onPrimaryReady()
        supervisor.onSecondaryBusy()
        assertTrue(listener.fallbacks.isEmpty())
        supervisor.onSecondaryReady()
        supervisor.onSecondaryBusy()
        supervisor.onSecondaryReady()
        supervisor.onSecondaryTimeout()
        assertEquals(DualLaneSupervisor.State.SINGLE, supervisor.state)
        assertEquals(1, listener.fallbacks.size)
    }

    @Test
    fun startsProbingWithNoReason() {
        val supervisor = DualLaneSupervisor(RecordingListener())
        assertEquals(DualLaneSupervisor.State.PROBING, supervisor.state)
        assertNull(supervisor.fallbackReason)
    }
}
