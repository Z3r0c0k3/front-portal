package dev.frontconsole.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DoorWatchMetricsTest {
    private val metrics = DoorWatchMetrics()
    private val result get() = requireNotNull(metrics.trial.value)

    @Test fun dualInferenceTimesAreOnlyComputedOnCompletedPairs() {
        metrics.start(true, 0)
        metrics.record(true, true, 70, 100, true, 40)
        metrics.record(false, true, 80, 500, true, 55)
        metrics.record(null, null, 80, 900)
        assertEquals(2, result.timedPairs)
        assertEquals(95L, result.activeMs)
        assertEquals(55L, result.referenceMs)
    }

    @Test fun noFaceCountsAgainstOwnerButCannotCountAsAnImpostorRejection() {
        metrics.start(owner = false, now = 100)
        metrics.record(false, false, 50, 400, hasFace = false)
        assertEquals(0, result.compared)
        metrics.finish()
        metrics.start(owner = true, now = 500)
        metrics.record(false, false, 50, 800, hasFace = false)
        assertEquals(1, result.compared)
        assertEquals(1, result.enhancedErrors)
    }

    @Test fun trialsDemarcateLiveDecisionsEvenWhenStoppedOrTimedOut() {
        var boundaries = 0
        val recorder = DoorWatchMetrics { boundaries++ }
        recorder.start(true, 0)
        recorder.stop()
        recorder.stop()
        assertEquals(2, boundaries)
        recorder.start(false, 50)
        recorder.record(null, null, 0, 50 + DoorWatchMetrics.DURATION_MS)
        assertEquals(4, boundaries)
        recorder.start(true, 25_000)
        repeat(DoorWatchMetrics.MAX_FRAMES) { recorder.record(true, true, 0, 25_000L + it) }
        assertEquals(6, boundaries)
    }

    @Test fun noMeasurementBeforeStartOrAfterManagementCloses() {
        metrics.record(false, true, 30, 400)
        assertNull(metrics.trial.value)
        metrics.start(owner = true, now = 500)
        metrics.record(false, false, 60, 900)
        assertTrue(metrics.running)
        metrics.stop()
        metrics.record(true, true, 40, 1_300)
        assertFalse(metrics.running)
        assertNull(metrics.trial.value)
    }

    @Test fun ownerRejectsCountOnlyOnPairedFramesAndLatencyIncludesHeldFrames() {
        metrics.start(owner = true, now = 0)
        metrics.record(false, true, 60, 400)
        metrics.record(false, false, 40, 800)
        metrics.record(null, false, 100, 1_200)
        metrics.record(false, null, 80, 1_600)
        assertEquals(4, result.frames)
        assertEquals(2, result.compared)
        assertEquals(2, result.baselineErrors)
        assertEquals(1, result.enhancedErrors)
        assertEquals(70L, result.meanMs)
        assertEquals(100L, result.peakMs)
    }

    @Test fun otherPersonAcceptsAndNewTrialsCannotShareResults() {
        metrics.start(owner = false, now = 0)
        metrics.record(true, false, 80, 400)
        metrics.start(owner = true, now = 600)
        metrics.record(false, false, 50, 800)
        metrics.finish()
        metrics.record(true, true, 50, 1_200)
        assertFalse(metrics.running)
        assertFalse(result.owner)
        assertEquals(2, result.compared)
        assertEquals(1, result.baselineErrors)
        assertEquals(0, result.enhancedErrors)
        metrics.start(owner = true, now = 1_300)
        assertEquals(0, result.frames)
        assertEquals(0, result.baselineErrors)
        assertNull(result.meanMs)
        metrics.stop()
        assertNull(metrics.trial.value)
    }

    @Test fun preTrialStaleDuplicateAndOutOfOrderCapturesAreIgnored() {
        metrics.start(owner = true, now = 1_000)
        metrics.record(false, false, 200, 1_100)
        metrics.record(false, false, -1, 1_200)
        metrics.record(true, true, 80, 1_400)
        metrics.record(false, false, 120, 1_440)
        metrics.record(false, false, 200, 1_460)
        metrics.record(false, false, 2_001, 3_600)
        assertEquals(1, result.frames)
        assertEquals(0, result.baselineErrors)
        assertEquals(80L, result.peakMs)
    }

    @Test fun bothTimeAndFrameCapsEndTrialsEvenWithoutUsableDecisions() {
        metrics.start(owner = true, now = 200)
        metrics.record(true, true, 80, 200 + DoorWatchMetrics.DURATION_MS)
        assertFalse(metrics.running)
        assertEquals(0, result.frames)
        metrics.start(owner = false, now = 30_000)
        repeat(DoorWatchMetrics.MAX_FRAMES + 2) {
            metrics.record(null, null, 50, 30_100L + 400L * it)
        }
        assertFalse(metrics.running)
        assertEquals(DoorWatchMetrics.MAX_FRAMES, result.frames)
        assertEquals(0, result.compared)
        metrics.stop()
        assertNull(metrics.trial.value)
    }
}
