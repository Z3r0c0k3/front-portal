package dev.frontconsole.launcher

import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.dnn.Dnn
import org.opencv.imgproc.Imgproc

/** One instance per serialized face worker. All inputs are upright BGR images. */
internal class DoorWatchScrfd(path: String, val threshold: Float) {
    private val decoder = DoorWatchScrfdDecoder(threshold)
    private val net = Dnn.readNetFromONNX(path)
    private val names = net.unconnectedOutLayersNames
    // Reuse the nine float buffers (~1 MiB) between camera frames.
    private val storage = arrayOfNulls<DoorWatchScrfdDecoder.Tensor>(DoorWatchScrfdDecoder.OUTPUTS)

    init {
        require(!net.empty() && names.size == storage.size)
        net.setPreferableBackend(Dnn.DNN_BACKEND_OPENCV)
        net.setPreferableTarget(Dnn.DNN_TARGET_CPU)
    }

    fun detect(frame: Mat, faces: Mat) {
        require(frame !== faces)
        faces.release()
        require(frame.dims() == 2 && frame.type() == CvType.CV_8UC3)
        val geometry = DoorWatchScrfdDecoder.Geometry(frame.cols(), frame.rows())
        val outputs = ArrayList<Mat>(names.size)
        val blob = inputBlob(frame, geometry)
        try {
            net.setInput(blob)
            net.forward(outputs, names)
            check(outputs.size == storage.size)
            val tensors = outputs.mapIndexed { index, output ->
                check(output.type() == CvType.CV_32F)
                val shape = IntArray(output.dims()) { output.size(it) }
                val tensor = storage[index]?.takeIf { it.shape.contentEquals(shape) }
                    ?: DoorWatchScrfdDecoder.Tensor(shape).also { storage[index] = it }
                // OpenCV's nd-index get() returns bytes, even for float arrays.
                val copied = output.get(IntArray(shape.size), tensor.values)
                check(copied == tensor.values.size * Float.SIZE_BYTES)
                tensor
            }
            val rows = decoder.decode(geometry, tensors)
            if (rows.isEmpty()) return
            faces.create(rows.size, 15, CvType.CV_32F)
            rows.forEachIndexed { i, row ->
                check(faces.put(i, 0, row) == row.size * Float.SIZE_BYTES)
            }
        } finally {
            outputs.forEach { it.release() }
            blob.release()
        }
    }

    private fun inputBlob(frame: Mat, geometry: DoorWatchScrfdDecoder.Geometry): Mat {
        val side = DoorWatchScrfdDecoder.SIDE
        val padded = Mat(side, side, CvType.CV_8UC3, Scalar.all(0.0))
        try {
            val image = padded.submat(0, geometry.scaledHeight, 0, geometry.scaledWidth)
            try {
                if (frame.size() == image.size()) frame.copyTo(image)
                else Imgproc.resize(frame, image, image.size())
            } finally {
                image.release()
            }
            return Dnn.blobFromImage(padded, 1.0 / 128.0, padded.size(), Scalar.all(127.5),
                true, false, CvType.CV_32F)
        } finally {
            padded.release()
        }
    }
}
