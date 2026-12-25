package dev.frontconsole.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DoorWatchLightingTest {
    private val day = FaceLighting.DAY
    private val night = FaceLighting.NIGHT

    @Test fun usesTheInitialMidpointThenSeparateSwitchThresholds() {
        val selector = DoorWatchLighting()
        assertEquals(night, selector.select(59.0))
        assertEquals(night, selector.select(69.9))
        assertEquals(night, selector.select(Double.NaN))
        assertEquals(night, selector.select(Double.POSITIVE_INFINITY))
        assertEquals(day, selector.select(70.0))
        assertEquals(day, selector.select(50.1))
        assertEquals(day, selector.select(-1.0))
        assertEquals(night, selector.select(50.0))
        assertEquals(night, selector.select(60.0))
        assertEquals(day, DoorWatchLighting().select(60.0))
    }

    @Test fun registrationRequiresTheRequestedLightingWithoutHysteresis() {
        for (luma in listOf(2.0, 20.0, 50.0)) {
            assertTrue(DoorWatchLighting.allowsRegistration(night, luma))
            assertFalse(DoorWatchLighting.allowsRegistration(day, luma))
        }
        for (luma in listOf(70.0, 120.0, 240.0)) {
            assertTrue(DoorWatchLighting.allowsRegistration(day, luma))
            assertFalse(DoorWatchLighting.allowsRegistration(night, luma))
        }
        for (luma in listOf(0.0, 1.9, 51.0, 60.0, 69.9, 241.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertFalse(DoorWatchLighting.allowsRegistration(night, luma))
            assertFalse(DoorWatchLighting.allowsRegistration(day, luma))
        }
    }

    private fun sample(x: Float, y: Float) = DoorWatchFaceTemplate.from(
        FloatArray(DoorWatchFaceTemplate.DIMENSIONS).also { it[0] = x; it[1] = y }
    )

    private val owner = sample(1f, 0f)
    private val shifted = sample(3f, 4f)
    private val other = sample(0f, 1f)

    private fun profile(front: DoorWatchFaceTemplate, left: DoorWatchFaceTemplate = front,
                        right: DoorWatchFaceTemplate = front): DoorWatchFaceProfile {
        val session = DoorWatchFaceProfile.Enrollment()
        repeat(5) { session.add(front, 0.0) }
        repeat(3) { session.add(left, -0.18) }
        repeat(2) { session.add(right, 0.18) }
        return DoorWatchFaceProfile.decode(requireNotNull(session.add(right, 0.18)).encode())
    }

    @Test fun choosesOneProfileAndUsesOriginalOnlyWhenThatProfileIsMissing() {
        val original = DoorWatchFaceProfile.decode(owner.encode())
        val bright = profile(owner)
        val dim = profile(shifted)
        val both = FaceProfiles(original, day = bright, night = dim)
        assertSame(bright, both.select(day))
        assertSame(dim, both.select(night))
        assertSame(original, FaceProfiles(original, day = bright).select(night))
        assertSame(original, FaceProfiles(original, night = dim).select(day))
        // The original would match this input, but the selected profile must reject it.
        val daylightOnly = sample(3f, -4f)
        assertTrue(original.matches(daylightOnly, 0.0))
        assertFalse(both.select(night).matches(daylightOnly, 0.0))
    }

    @Test fun additionsStayAnchoredToOriginalV1OrV2EvenAfterAValidAddition() {
        val valid = profile(shifted)
        val impostor = profile(other)
        // These synthetic descriptors would drift if we chained additions.
        assertTrue(owner.matches(shifted))
        assertTrue(shifted.matches(other))
        assertFalse(owner.matches(other))
        for (original in listOf(DoorWatchFaceProfile.decode(owner.encode()), profile(owner, shifted, shifted))) {
            val profiles = FaceProfiles(original, night = valid)
            assertTrue(profiles.acceptsAddition(valid))
            assertFalse(profiles.acceptsAddition(impostor))
            assertFalse(profiles.acceptsAddition(profile(shifted, other, shifted)))
            assertFalse(profiles.acceptsAddition(profile(shifted, shifted, other)))
            assertFalse(profiles.acceptsAddition(profile(sample(49f, 87f))))
        }
    }

    @Test fun eachSideMustAlsoMatchItsCorrespondingOriginalPoseWhenAvailable() {
        val original = profile(owner, shifted, owner)
        val incompatible = profile(owner, sample(3f, -4f), owner)
        assertTrue(FaceProfiles(original).acceptsAddition(original))
        assertFalse(FaceProfiles(original).acceptsAddition(incompatible))
    }
}
