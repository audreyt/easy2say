package org.audreyt.v2s.android.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Wall-clock source for [CaptionPipeline] so tests can drive virtual time. */
class CaptionPipelineClock(
    /** Milliseconds on an arbitrary, monotonic timeline. */
    val nowMs: () -> Double,
    /** Suspend until the timeline reaches `target`. */
    val sleepUntil: suspend (Double) -> Unit,
) {
    companion object {
        fun system(): CaptionPipelineClock {
            fun now(): Double = System.nanoTime() / 1_000_000.0
            return CaptionPipelineClock(
                nowMs = ::now,
                sleepUntil = { until ->
                    val remaining = until - now()
                    if (remaining > 0) delay(remaining.toLong())
                },
            )
        }
    }
}

/**
 * Drives [CaptionCore] on [scope]: applies inputs, runs translation effects
 * as coroutines, arms a single wake job for `nextWakeMs`, and publishes the
 * document only when its revision changes. Port of Swift `CaptionPipeline`.
 *
 * All [handle] calls must happen on [scope]'s dispatcher (main thread in the
 * app, the test dispatcher under `runTest`); translation completions re-enter
 * through [scope] automatically.
 */
class CaptionPipeline(
    private val scope: CoroutineScope,
    correct: (String, String) -> String = { text, _ -> text },
    private val translate: suspend (CaptionTranslationRequest) -> String?,
    private val clock: CaptionPipelineClock = CaptionPipelineClock.system(),
) {
    private val core = CaptionCore(correct)

    var onDocumentChange: ((CaptionDocument) -> Unit)? = null

    private val _documentFlow = MutableStateFlow(CaptionDocument(emptyList(), 0))
    val documentFlow: StateFlow<CaptionDocument> = _documentFlow

    var document: CaptionDocument = _documentFlow.value
        private set

    private var wakeJob: Job? = null
    private var wakeTargetMs: Double? = null
    private val translationJobs: MutableMap<Int, Job> = mutableMapOf()

    /** Pending 30 ms coalescing flush; null while nothing is owed. */
    private var flushJob: Job? = null

    companion object {
        const val PUBLISH_COALESCE_MS: Double = 30.0
    }

    /**
     * Inputs apply to the core immediately (effects run now); the document
     * publishes at most once per 30 ms — an ASR burst's intermediate states
     * never reach the screen.
     */
    fun handle(input: CaptionInput) {
        if (input is CaptionInput.Reset) {
            wakeJob?.cancel()
            wakeJob = null
            wakeTargetMs = null
            for (job in translationJobs.values) job.cancel()
            translationJobs.clear()
        }

        val effects = core.apply(input, clock.nowMs())
        for (effect in effects) {
            if (effect is CaptionEffect.Translate) startTranslation(effect.request)
        }
        armWake()

        if (input is CaptionInput.Reset || input is CaptionInput.SessionStopped) {
            publishNow()
        } else if (core.document.revision != document.revision && flushJob == null) {
            armFlush(deadline = clock.nowMs() + PUBLISH_COALESCE_MS)
        }
    }

    private fun startTranslation(request: CaptionTranslationRequest) {
        val job = scope.launch {
            val text = translate(request)
            if (!isActive) return@launch
            translationJobs.remove(request.id)
            handle(CaptionInput.TranslationCompleted(request.id, text))
        }
        translationJobs[request.id] = job
    }

    /** Re-arms the wake job only when the target changed — never two pending. */
    private fun armWake() {
        val target = core.nextWakeMs
        if (target == wakeTargetMs) return
        wakeJob?.cancel()
        wakeTargetMs = target
        if (target == null) {
            wakeJob = null
            return
        }
        wakeJob = scope.launch {
            clock.sleepUntil(target)
            if (!isActive) return@launch
            if (wakeTargetMs == target) {
                wakeJob = null
                wakeTargetMs = null
            }
            handle(CaptionInput.Tick)
        }
    }

    /**
     * One pending flush at a time; its deadline is the first unflushed
     * change's +30 ms window.
     */
    private fun armFlush(deadline: Double) {
        flushJob = scope.launch {
            clock.sleepUntil(deadline)
            if (!isActive) return@launch
            flushJob = null
            publish()
        }
    }

    /** [CaptionInput.Reset] and [CaptionInput.SessionStopped] flush everything owed immediately. */
    private fun publishNow() {
        flushJob?.cancel()
        flushJob = null
        publish()
    }

    private fun publish() {
        val current = core.document
        if (current.revision == document.revision) return
        document = current
        _documentFlow.value = current
        onDocumentChange?.invoke(current)
    }
}
