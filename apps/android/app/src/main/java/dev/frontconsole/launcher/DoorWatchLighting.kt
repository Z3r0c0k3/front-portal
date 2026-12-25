package dev.frontconsole.launcher

internal enum class FaceLighting { DAY, NIGHT }

/** One selector per camera session. Measure the aligned face before correcting exposure. */
internal class DoorWatchLighting {
    private var current: FaceLighting? = null

    fun select(luma: Double): FaceLighting {
        if (luma !in 0.0..255.0) return current ?: FaceLighting.DAY
        val selected = when {
            luma <= NIGHT_MAX -> FaceLighting.NIGHT
            luma >= DAY_MIN -> FaceLighting.DAY
            else -> current ?: if (luma < (NIGHT_MAX + DAY_MIN) / 2) FaceLighting.NIGHT else FaceLighting.DAY
        }
        current = selected
        return selected
    }

    companion object {
        private const val NIGHT_MAX = 50.0
        private const val DAY_MIN = 70.0

        // Enrollment also requires the camera pipeline's contrast and crop
        // checks. The transition band cannot establish either lighting profile.
        fun allowsRegistration(light: FaceLighting, luma: Double): Boolean = when (light) {
            FaceLighting.DAY -> luma in DAY_MIN..240.0
            FaceLighting.NIGHT -> luma in 2.0..NIGHT_MAX
        }
    }
}

internal class FaceProfiles(
    val original: DoorWatchFaceProfile,
    val day: DoorWatchFaceProfile? = null,
    val night: DoorWatchFaceProfile? = null
) {
    // Select once, before comparison. A rejected match never gets another try.
    fun select(light: FaceLighting): DoorWatchFaceProfile = when (light) {
        FaceLighting.DAY -> day ?: original
        FaceLighting.NIGHT -> night ?: original
    }

    // Never chain trust through an added or replaced lighting profile.
    fun acceptsAddition(candidate: DoorWatchFaceProfile): Boolean = original.acceptsViews(candidate)
}
