package org.audreyt.v2s.android.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CaptionPipelineTest {
    private fun config() = CaptionSessionConfig(
        sessionID = 1,
        primaryLanguageID = "en",
        targetLanguageID = "zh-Hant",
        translates = true,
    )

    private fun event(text: String, audioFedMs: Int = 1000) = AnalyzerResultEvent(
        lane = CaptionLaneID(1, "en"),
        isFinal = false,
        rangeStartMs = 0,
        rangeDurationMs = 0,
        text = text,
        audioFedMs = audioFedMs,
    )

    @Test
    fun burstCoalescesToOnePublish() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        try {
            var now = 1000.0
            val clock = CaptionPipelineClock(
                nowMs = { now },
                sleepUntil = { target -> delay((target - now).toLong().coerceAtLeast(0)) },
            )
            val pipeline = CaptionPipeline(scope, translate = { null }, clock = clock)
            var publishes = 0
            pipeline.onDocumentChange = { publishes += 1 }

            pipeline.handle(CaptionInput.SessionStarted(config()))
            pipeline.handle(CaptionInput.Result(1, event("hello")))
            pipeline.handle(CaptionInput.Result(1, event("hello world")))
            pipeline.handle(CaptionInput.Result(1, event("hello world again")))
            scope.runCurrent()
            assertEquals(0, publishes)

            // First change's +30 ms window: one publish for the whole burst.
            now += 30.0
            scope.advanceTimeBy(30)
            scope.runCurrent()
            assertEquals(1, publishes)
            assertEquals("hello world again", pipeline.document.rows.single().text)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun translationEffectCompletesIntoRow() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        try {
            var now = 1000.0
            val clock = CaptionPipelineClock(
                nowMs = { now },
                sleepUntil = { target -> delay((target - now).toLong().coerceAtLeast(0)) },
            )
            val seen = ArrayList<CaptionTranslationRequest>()
            val pipeline = CaptionPipeline(
                scope,
                translate = { request ->
                    seen.add(request)
                    if (request.isDraft) "草稿" else "定稿"
                },
                clock = clock,
            )
            pipeline.handle(CaptionInput.SessionStarted(config()))
            pipeline.handle(CaptionInput.Result(1, event("hello world")))
            scope.runCurrent()
            assertEquals(1, seen.size)
            assertTrue(seen.single().isDraft)

            now += 30.0
            scope.advanceTimeBy(30)
            scope.runCurrent()
            val row = pipeline.document.rows.single()
            assertEquals("草稿", row.translation)
            assertTrue(row.translationIsDraft)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun wakeFiresTickAndSealsIdleRow() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        try {
            var now = 1000.0
            val clock = CaptionPipelineClock(
                nowMs = { now },
                sleepUntil = { target -> delay((target - now).toLong().coerceAtLeast(0)) },
            )
            val pipeline = CaptionPipeline(scope, translate = { null }, clock = clock)
            pipeline.handle(CaptionInput.SessionStarted(config()))
            pipeline.handle(CaptionInput.Result(1, event("hello world")))
            scope.runCurrent()

            // Idle seal at +1500 ms, then the 30 ms publish window.
            now += 1500.0
            scope.advanceTimeBy(1500)
            scope.runCurrent()
            now += 30.0
            scope.advanceTimeBy(30)
            scope.runCurrent()
            assertTrue(pipeline.document.rows.single().isSealed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun freshStartCannotRepublishThePreviousTranscriptOrItsTranslation() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        try {
            val pipeline = CaptionPipeline(scope, translate = {
                delay(100)
                "translated ${it.text}"
            })
            pipeline.handle(CaptionInput.SessionStarted(config()))
            pipeline.handle(CaptionInput.Result(1, event("old words").copy(isFinal = true)))
            pipeline.handle(CaptionInput.SessionStopped(1))
            scope.runCurrent()
            assertEquals("old words", pipeline.document.rows.single().text)
            pipeline.handle(CaptionInput.Reset)
            pipeline.handle(CaptionInput.SessionStarted(config().copy(sessionID = 2)))
            val fresh = event("new words").copy(lane = CaptionLaneID(2, "en"), isFinal = true)
            pipeline.handle(CaptionInput.Result(2, fresh))
            scope.advanceTimeBy(200)
            val row = pipeline.document.rows.single()
            assertEquals("new words", row.text)
            assertEquals("translated new words", row.translation)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun resetPublishesImmediately() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        try {
            var now = 1000.0
            val clock = CaptionPipelineClock(
                nowMs = { now },
                sleepUntil = { target -> delay((target - now).toLong().coerceAtLeast(0)) },
            )
            val pipeline = CaptionPipeline(scope, translate = { null }, clock = clock)
            var publishes = 0
            pipeline.onDocumentChange = { publishes += 1 }
            pipeline.handle(CaptionInput.SessionStarted(config()))
            pipeline.handle(CaptionInput.Result(1, event("hello world")))
            now += 30.0
            scope.advanceTimeBy(30)
            scope.runCurrent()
            assertEquals(1, publishes)

            pipeline.handle(CaptionInput.Reset)
            assertEquals(2, publishes)
            assertTrue(pipeline.document.rows.isEmpty())
        } finally {
            scope.cancel()
        }
    }
}
