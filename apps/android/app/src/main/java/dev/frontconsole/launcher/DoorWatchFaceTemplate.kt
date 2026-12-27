package dev.frontconsole.launcher

import java.nio.ByteBuffer
import java.util.Base64
import kotlin.math.sqrt

/** A pack's fingerprint binds its models and calibrated cutoffs to its own descriptors. */
internal data class FaceSpace(val packId: String? = null, val threshold: Float = 0.50f) {
    init {
        require(if (packId == null) threshold == 0.50f else
            packId.matches(Regex("[0-9a-f]{64}")) && threshold in 0.01f..0.99f)
    }
    val size get() = if (packId == null) DoorWatchFaceTemplate.DIMENSIONS else 512
    val prefix get() = if (packId == null) "sface-2021dec" else "edgeface-xs-06-$packId"
}

/** Never put a descriptor in UI or network state. */
internal class DoorWatchFaceTemplate private constructor(private val vector: FloatArray, val space: FaceSpace) {
    fun matches(other: DoorWatchFaceTemplate): Boolean {
        if (space != other.space) return false
        var cosine = 0f
        for (i in vector.indices) cosine += vector[i] * other.vector[i]
        return cosine >= space.threshold
    }

    fun encode(): String {
        val buffer = ByteBuffer.allocate(space.size * Float.SIZE_BYTES)
        buffer.asFloatBuffer().put(vector)
        return space.prefix + "-v1:" + Base64.getEncoder().encodeToString(buffer.array())
    }

    companion object {
        const val DIMENSIONS = 128
        fun from(raw: FloatArray, space: FaceSpace = FaceSpace()): DoorWatchFaceTemplate {
            require(raw.size == space.size)
            val norm = sqrt(raw.sumOf { it.toDouble() * it })
            require(norm > 0 && norm.isFinite())
            return DoorWatchFaceTemplate(FloatArray(space.size) { (raw[it] / norm).toFloat() }, space)
        }

        fun decode(encoded: String, space: FaceSpace = FaceSpace()): DoorWatchFaceTemplate {
            val prefix = space.prefix + "-v1:"
            require(encoded.startsWith(prefix))
            val bytes = Base64.getDecoder().decode(encoded.removePrefix(prefix))
            require(bytes.size == space.size * Float.SIZE_BYTES)
            val raw = FloatArray(space.size)
            ByteBuffer.wrap(bytes).asFloatBuffer().get(raw)
            return from(raw, space)
        }
    }

    class Enrollment(private val required: Int = REQUIRED) {
        private val samples = mutableListOf<DoorWatchFaceTemplate>()
        val count get() = samples.size

        fun add(sample: DoorWatchFaceTemplate?): DoorWatchFaceTemplate? {
            if (sample == null || samples.any { !it.matches(sample) }) {
                samples.clear()
                return null
            }
            samples += sample
            if (count < required) return null
            val sum = FloatArray(sample.space.size)
            for (item in samples) for (i in sum.indices) sum[i] += item.vector[i]
            samples.clear()
            return from(sum, sample.space)
        }

        companion object {
            const val REQUIRED = 5
        }
    }
}
