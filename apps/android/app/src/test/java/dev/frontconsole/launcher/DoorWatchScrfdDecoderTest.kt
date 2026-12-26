package dev.frontconsole.launcher

import dev.frontconsole.launcher.DoorWatchScrfdDecoder.Geometry
import dev.frontconsole.launcher.DoorWatchScrfdDecoder.Tensor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Raw synthetic outputs only. No Android runtime, ONNX file or personal images. */
class DoorWatchScrfdDecoderTest {
    private val decoder = DoorWatchScrfdDecoder(0.60f)
    private val outputs = listOf(1, 4, 10).flatMap { columns ->
        listOf(12800, 3200, 800).map { rows ->
            Tensor(if (rows == 3200) intArrayOf(rows, columns) else intArrayOf(1, rows, columns))
        }
    }

    private fun detection(
        stride: Int, x: Int, y: Int, score: Float, anchor: Int = 0,
        box: FloatArray = floatArrayOf(1f, 1f, 1f, 1f)
    ) {
        val grid = 640 / stride
        val index = 2 * (y * grid + x) + anchor
        fun data(cols: Int) = outputs.single { it.rows == 2 * grid * grid && it.columns == cols }.values
        data(1)[index] = score
        box.copyInto(data(4), index * 4)
        floatArrayOf(-2f, -1f, 2f, -1f, 0f, 0f, -1.5f, 2f, 1.5f, 2f)
            .copyInto(data(10), index * 10)
    }

    @Test fun reorderedBatchedAndUnbatchedHeadsDecodeBothAnchorsIntoYuNetRows() {
        val input = Geometry(1280, 960)
        assertEquals(640, input.scaledWidth)
        assertEquals(480, input.scaledHeight)
        detection(8, 20, 15, 0.60f, anchor = 1, box = floatArrayOf(4f, 3f, 5f, 6f))
        detection(16, 25, 20, 0.85f)
        // The stride 8 score tensor and stride 16 box tensor both contain 12800 floats.
        val rows = decoder.decode(input, outputs.reversed())
        assertEquals(2, rows.size)
        assertEquals(0.85f, rows[0][14], 0f)
        assertEquals(768f, rows[0][0], 0f)
        assertArrayEquals(floatArrayOf(
            256f, 192f, 144f, 144f,
            288f, 224f, 352f, 224f, 320f, 240f, 296f, 272f, 344f, 272f, 0.60f
        ), rows[1], 0.0001f)
    }

    @Test fun crossStrideNmsPreservesHighestScoreAndOtherFaces() {
        detection(8, 20, 20, 0.72f, box = FloatArray(4) { 4f })
        detection(16, 10, 10, 0.80f, anchor = 1, box = FloatArray(4) { 2f })
        detection(32, 5, 5, 0.95f)
        detection(32, 11, 7, 0.91f)
        val rows = decoder.decode(Geometry(640, 480), outputs)
        assertEquals(listOf(0.95f, 0.91f), rows.map { it[14] })
        assertEquals(128f, rows[0][0], 0f)
        assertEquals(320f, rows[1][0], 0f)
    }

    @Test fun portraitUpscaleIsTopLeftAndIgnoresPaddingAndLowScores() {
        val input = Geometry(240, 320)
        assertEquals(480, input.scaledWidth)
        assertEquals(640, input.scaledHeight)
        assertTrue(decoder.decode(input, outputs).isEmpty())
        detection(32, 18, 8, 0.99f)
        detection(16, 3, 3, 0.599f)
        assertTrue(decoder.decode(input, outputs).isEmpty())
        detection(32, 6, 14, 0.91f)
        val only = decoder.decode(input, outputs).single()
        assertEquals(80f, only[0], 0f)
        assertEquals(208f, only[1], 0f)
        assertEquals(32f, only[2], 0f)
    }

    @Test fun rejectsMissingDuplicateOrMalformedHeadsAndBadInputs() {
        val input = Geometry(640, 480)
        for (shape in listOf(intArrayOf(12800), intArrayOf(2, 800, 10),
            intArrayOf(800, 2), intArrayOf(400, 10), intArrayOf(4, 3200))) {
            assertThrows(IllegalArgumentException::class.java) { Tensor(shape) }
        }
        assertThrows(IllegalArgumentException::class.java) { Geometry(0, 480) }
        assertThrows(IllegalArgumentException::class.java) { DoorWatchScrfdDecoder(Float.NaN) }
        assertThrows(IllegalArgumentException::class.java) { decoder.decode(input, outputs.drop(1)) }
        assertThrows(IllegalArgumentException::class.java) {
            decoder.decode(input, outputs.drop(1) + outputs.last())
        }
    }

    @Test fun corruptPredictionsFailInsteadOfReportingAnEmptyFrame() {
        val input = Geometry(640, 480)
        detection(8, 0, 0, Float.NaN)
        assertThrows(IllegalArgumentException::class.java) { decoder.decode(input, outputs) }
        detection(8, 0, 0, 0.90f, box = floatArrayOf(1f, 2f, Float.POSITIVE_INFINITY, 1f))
        assertThrows(IllegalArgumentException::class.java) { decoder.decode(input, outputs) }
        detection(8, 0, 0, 0.90f)
        outputs.single { it.rows == 12800 && it.columns == 10 }.values[5] = Float.NaN
        assertThrows(IllegalArgumentException::class.java) { decoder.decode(input, outputs) }
    }
}
