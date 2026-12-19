package org.audreyt.v2s.android.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.audreyt.v2s.android.core.VADEdge
import org.audreyt.v2s.android.spike.LanguageDetection
import org.audreyt.v2s.android.spike.SpeechSpikeController
import org.audreyt.v2s.android.spike.SpeechSpikeEvents
import org.audreyt.v2s.android.spike.SpikeConfig
import org.audreyt.v2s.android.spike.SpikeMode
import org.audreyt.v2s.android.spike.SpokenResult

/**
 * Dual-lane zh→en caption capture: two on-device recognizers (zh primary,
 * en secondary) feeding one engine session's primary/secondary lanes, so
 * mixed speech routes by script (see the dual composer).
 *
 * Whether two recognizers can share the mic is OEM-dependent and validated
 * on hardware (see `docs/android-dual-lane-validation.md`); [DualLaneSupervisor]
 * degrades to single-lane whenever the English lane fails or never starts.
 * Primary events forward to [primaryEvents] unchanged, so single-lane
 * behavior is identical with or without the dual attempt.
 */
class DualSpeechSession(
    context: Context,
    private val primaryTag: String,
    private val secondaryTag: String,
    private val driver: EngineSessionDriver,
    private val primaryEvents: SpeechSpikeEvents,
    supervisorListener: DualLaneSupervisor.Listener,
    private val watchdogMillis: Long = SECONDARY_STARTUP_TIMEOUT_MILLIS,
) {
    companion object {
        const val SECONDARY_STARTUP_TIMEOUT_MILLIS = 15_000L
    }

    private val supervisor: DualLaneSupervisor = DualLaneSupervisor(object : DualLaneSupervisor.Listener {
        override fun onDualReady() = supervisorListener.onDualReady()
        override fun onSingleFallback(reason: String) {
            driver.disableSecondary()
            secondary.stop()
            supervisorListener.onSingleFallback(reason)
        }
    })
    private val primary: SpeechSpikeController = SpeechSpikeController(context, object : SpeechSpikeEvents by primaryEvents {
        override fun onRecognitionReady() {
            primaryEvents.onRecognitionReady()
            supervisor.onPrimaryReady()
        }
        override fun onRecognitionBusy() = supervisor.onPrimaryBusy()
        override fun onSegmentAbandoned() = driver.abandonPrimary()
        override fun onRecognitionFailed(message: String) {
            driver.stop()
            primaryEvents.onRecognitionFailed(message)
        }
    })
    private val secondary: SpeechSpikeController = SpeechSpikeController(context, object : SpeechSpikeEvents {
        override fun onStatus(message: String, active: Boolean) = Unit
        override fun onCapabilityReport(report: String) = Unit
        override fun onPartial(result: SpokenResult) {
            driver.onSecondaryPartial(result.text, result.confidence)
        }
        override fun onFinal(result: SpokenResult) {
            driver.onSecondaryFinal(result.text, result.confidence)
        }
        override fun onLanguageDetection(detection: LanguageDetection) = Unit
        override fun onSpeechEdge(edge: VADEdge) {
            if (edge == VADEdge.ONSET) driver.onSecondaryOnset()
        }
        override fun onSegmentAbandoned() = driver.abandonSecondary()
        override fun onRecognitionBusy() = supervisor.onSecondaryBusy()
        override fun onRecognitionReady() = supervisor.onSecondaryReady()
        override fun onRecognitionFailed(message: String) = supervisor.onSecondaryFailed(message)
    })
    private val handler = Handler(Looper.getMainLooper())
    private var watchdog: Runnable? = null

    val state: DualLaneSupervisor.State get() = supervisor.state

    fun start() {
        driver.startDualCaption(primaryTag, secondaryTag, targetLanguageID = secondaryTag)
        primary.start(SpikeConfig(SpikeMode.CAPTION, primaryTag, null))
        // Primary startup can synchronously fail and close this session.
        if (!driver.isStarted) return
        secondary.start(SpikeConfig(SpikeMode.CAPTION, secondaryTag, null))
        if (state != DualLaneSupervisor.State.PROBING) return
        val timeout = Runnable {
            watchdog = null
            supervisor.onSecondaryTimeout()
        }
        watchdog = timeout
        handler.postDelayed(timeout, watchdogMillis)
    }

    fun close() {
        watchdog?.let(handler::removeCallbacks)
        watchdog = null
        primary.close()
        secondary.close()
        driver.stop()
    }
}
