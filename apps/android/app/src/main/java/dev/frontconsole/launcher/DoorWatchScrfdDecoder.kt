package dev.frontconsole.launcher

/**
 * Raw SCRFD KPS output contract for 640px inputs. Both 500M and 2.5G have
 * two anchors per cell and three strides. Output names/order vary by export.
 * Format reference: https://github.com/deepinsight/insightface/blob/master/python-package/insightface/model_zoo/scrfd.py
 */
internal class DoorWatchScrfdDecoder(private val threshold: Float) {
    companion object {
        const val SIDE = 640
        const val OUTPUTS = 9
        private const val NMS = 0.4f
        private val strides = intArrayOf(8, 16, 32)
    }

    init { require(threshold > 0f && threshold <= 1f) }

    // Match the upper-left placement and height-based rescale of InsightFace.
    class Geometry(val width: Int, val height: Int) {
        init { require(width > 0 && height > 0) }
        private val longest = maxOf(width, height)
        val scaledWidth = (width.toLong() * SIDE / longest).toInt().coerceAtLeast(1)
        val scaledHeight = (height.toLong() * SIDE / longest).toInt().coerceAtLeast(1)
        val inverseScale = height.toFloat() / scaledHeight
    }

    // Validate the shape before allocating. Comparing total sizes alone would
    // confuse the 12800 scores at stride 8 with the 3200 boxes at stride 16.
    class Tensor(val shape: IntArray) {
        init {
            require(shape.size in 2..4 && (0 until shape.size - 2).all { shape[it] == 1 })
        }
        private val n = shape[shape.size - 2]
        val rows = if (n == 1) shape.last() else n
        val columns = if (n == 1) 1 else shape.last()
        init {
            require(rows == 12800 || rows == 3200 || rows == 800)
            require(columns == 1 || columns == 4 || columns == 10)
        }
        val values = FloatArray(rows * columns)
    }

    fun decode(input: Geometry, outputs: List<Tensor>): List<FloatArray> {
        require(outputs.size == OUTPUTS)
        val candidates = ArrayList<FloatArray>()
        for (stride in strides) {
            val grid = SIDE / stride
            val count = 2 * grid * grid
            fun data(columns: Int) = requireNotNull(outputs.singleOrNull {
                it.rows == count && it.columns == columns
            }).values
            val scores = data(1)
            val distances = data(4)
            val points = data(10)
            val step = stride * input.inverseScale
            for (index in scores.indices) {
                val score = scores[index]
                require(score in 0f..1f)
                if (score < threshold) continue
                val cell = index / 2
                val x = cell % grid
                val y = cell / grid
                val box = index * 4
                val x1 = (x - distances[box]) * step
                val y1 = (y - distances[box + 1]) * step
                val x2 = (x + distances[box + 2]) * step
                val y2 = (y + distances[box + 3]) * step
                require(x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite())
                if (x2 <= x1 || y2 <= y1 || x2 <= 0f || y2 <= 0f ||
                    x1 >= input.width || y1 >= input.height) continue

                // YuNet rows use width/height and absolute, interleaved landmarks.
                // Do not clamp landmarks at a frame edge before SFace alignment.
                val face = FloatArray(15)
                face[0] = x1
                face[1] = y1
                face[2] = x2 - x1
                face[3] = y2 - y1
                for (j in 0 until 10 step 2) {
                    face[4 + j] = (x + points[index * 10 + j]) * step
                    face[5 + j] = (y + points[index * 10 + j + 1]) * step
                }
                face[14] = score
                require(face.all { it.isFinite() })
                candidates += face
            }
        }
        candidates.sortByDescending { it[14] }
        val kept = ArrayList<FloatArray>()
        for (face in candidates) {
            if (kept.none { overlaps(face, it) }) kept += face
        }
        return kept
    }

    private fun overlaps(a: FloatArray, b: FloatArray): Boolean {
        // The reference NMS uses inclusive pixel bounds, across all strides.
        val w = minOf(a[0] + a[2], b[0] + b[2]) - maxOf(a[0], b[0]) + 1f
        val h = minOf(a[1] + a[3], b[1] + b[3]) - maxOf(a[1], b[1]) + 1f
        if (w <= 0f || h <= 0f) return false
        val intersection = w * h
        val union = (a[2] + 1f) * (a[3] + 1f) + (b[2] + 1f) * (b[3] + 1f) - intersection
        return intersection > NMS * union
    }
}
