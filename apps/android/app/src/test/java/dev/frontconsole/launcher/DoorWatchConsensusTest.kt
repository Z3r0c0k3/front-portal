package dev.frontconsole.launcher

import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DoorWatchConsensusTest {
    private val votes = DoorWatchConsensus()
    private val day = FaceLighting.DAY
    private val night = FaceLighting.NIGHT

    @Test fun oneHitIsInsufficientAndOldHitsNeverExtendPresence() {
        assertEquals(false, votes.observe(true, 0, day))
        assertEquals(true, votes.observe(true, 200, day))
        assertEquals(false, votes.observe(false, 400, null))
        assertEquals(true, votes.observe(true, 600, day))
        assertEquals(false, votes.observe(false, 800, day))
        assertEquals(false, votes.observe(false, 1000, null))
        assertEquals(false, votes.observe(true, 1200, day))
    }

    @Test fun cameraAndLightingChangesRequireNewEvidence() {
        assertEquals(false, votes.observe(true, 0, day))
        assertEquals(false, votes.observe(true, 200, night))
        assertEquals(true, votes.observe(true, 400, night))
        assertNull(votes.observe(null, 600, null))
        assertEquals(false, votes.observe(true, 800, night))
        assertEquals(true, votes.observe(true, 2500, night))
        assertEquals(false, votes.observe(true, 4501, night))
        assertNull(votes.observe(true, 4501, night))
        assertEquals(false, votes.observe(true, 4700, night))
        votes.reset()
        assertEquals(false, votes.observe(true, 4900, night))
    }

    @Test fun originalFallbackCannotInheritOrLendVotes() {
        assertEquals(false, votes.observe(true, 0, day))
        assertEquals(false, votes.observe(true, 400, null))
        assertEquals(true, votes.observe(true, 800, null))
        assertEquals(false, votes.observe(true, 1200, day))
        assertEquals(true, votes.observe(true, 1600, day))
    }

    @Test fun missesFromTheFirstEmptyFrameAllowFiveSecondCountdown() {
        val timer = DoorWatchPresence()
        votes.observe(true, 0, day)
        assertEquals(true, votes.observe(true, 200, day))
        for (second in 0L..5L) {
            val at = 400L + second * 1000
            timer.sample(votes.observe(false, at, null), at, at)
            assertEquals((5 - second).toInt(), timer.acknowledge(timer.current(at) == false, at))
        }
    }

    @Test fun sFaceCosineThresholdIsUnchanged() {
        fun descriptor(cosine: Float) = DoorWatchFaceTemplate.from(FloatArray(128).apply {
            this[0] = cosine
            this[1] = sqrt(1f - cosine * cosine)
        })
        val owner = descriptor(1f)
        assertFalse(owner.matches(descriptor(0.499f)))
        assertTrue(owner.matches(descriptor(0.50f)))
        assertTrue(owner.matches(descriptor(0.501f)))
    }
}
