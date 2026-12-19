package org.audreyt.v2s.android.app

/**
 * Dual-lane (zh+en) supervision: dual captions engage only after BOTH
 * recognizers prove they listen; any secondary failure or startup timeout
 * degrades to single-lane for the rest of the session. Sticky by design —
 * flapping between one and two lanes would reshuffle the engine's rows.
 *
 * Pure state machine (no Android dependencies); the owning session feeds it
 * controller callbacks and a startup watchdog.
 */
class DualLaneSupervisor(private val listener: Listener) {
    interface Listener {
        fun onDualReady()
        fun onSingleFallback(reason: String)
    }

    enum class State { PROBING, DUAL, SINGLE }

    var state: State = State.PROBING
        private set
    var fallbackReason: String? = null
        private set

    private var primaryReady = false
    private var secondaryReady = false

    fun onPrimaryReady() {
        primaryReady = true
        decide()
    }

    fun onSecondaryReady() {
        secondaryReady = true
        decide()
    }

    /** Secondary terminal failure (model missing, language unavailable…). */
    fun onSecondaryFailed(message: String) {
        fallback("English lane unavailable ($message); single-lane captions.")
    }

    /** Once engaged, primary contention ends dual capture instead of retrying forever. */
    fun onPrimaryBusy() {
        if (state == State.DUAL) {
            fallback("Dual recognizers could not share the microphone; single-lane captions.")
        }
    }

    /** Initial contention is common during probing; a lost live lane must not stay advertised. */
    fun onSecondaryBusy() {
        if (state == State.DUAL) onSecondaryFailed("recognizer busy")
    }

    /** Watchdog: secondary never started listening (probing only). */
    fun onSecondaryTimeout() {
        if (state == State.PROBING) fallback("English lane did not start; single-lane captions.")
    }

    private fun decide() {
        if (state != State.PROBING) return
        if (primaryReady && secondaryReady) {
            state = State.DUAL
            listener.onDualReady()
        }
    }

    private fun fallback(reason: String) {
        if (state == State.SINGLE) return
        state = State.SINGLE
        fallbackReason = reason
        listener.onSingleFallback(reason)
    }
}
