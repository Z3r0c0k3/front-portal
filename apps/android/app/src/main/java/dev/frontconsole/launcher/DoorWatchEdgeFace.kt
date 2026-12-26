package dev.frontconsole.launcher

import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.dnn.Dnn

/** Only used on the serialized face worker, after locally confirming the pack. */
internal class DoorWatchEdgeFace(val pack: DoorWatchModelPack) {
    val detector = pack.detectorFile?.let { DoorWatchScrfd(it.absolutePath, pack.confidence) }
    private val net = Dnn.readNetFromONNX(pack.recognizerFile.absolutePath).also {
        check(!it.empty() && it.unconnectedOutLayersNames.size == 1)
        it.setPreferableBackend(Dnn.DNN_BACKEND_OPENCV)
        it.setPreferableTarget(Dnn.DNN_TARGET_CPU)
    }

    fun recognize(crop: Mat): DoorWatchFaceTemplate {
        require(crop.type() == CvType.CV_8UC3 && crop.rows() == 112 && crop.cols() == 112)
        // OpenCV BGR -> RGB, normalize each channel to [-1, 1].
        val input = Dnn.blobFromImage(crop, 1.0 / 127.5, Size(112.0, 112.0), Scalar.all(127.5), true, false)
        try {
            net.setInput(input)
            val output = net.forward()
            try {
                val raw = FloatArray(pack.space.size)
                check(output.type() == CvType.CV_32F && output.total() == raw.size.toLong())
                check(output.get(IntArray(output.dims()), raw) == raw.size * Float.SIZE_BYTES)
                return DoorWatchFaceTemplate.from(raw, pack.space)
            } finally {
                output.release()
            }
        } finally {
            input.release()
        }
    }

    fun validate() {
        val image = Mat.zeros(480, 640, CvType.CV_8UC3)
        val crop = Mat.zeros(112, 112, CvType.CV_8UC3)
        val boxes = Mat()
        try {
            detector?.detect(image, boxes)
            recognize(crop)
        } finally {
            image.release()
            crop.release()
            boxes.release()
        }
    }
}
