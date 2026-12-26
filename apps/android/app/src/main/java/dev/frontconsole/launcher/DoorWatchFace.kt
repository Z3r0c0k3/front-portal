package dev.frontconsole.launcher

import android.content.Context
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.FaceDetectorYN
import org.opencv.objdetect.FaceRecognizerSF
import java.io.File

internal object DoorWatchFaceStore {
    private fun secret(context: Context, edge: Boolean, light: FaceLighting? = null): DeviceSecret {
        if (!edge && light == null) return DeviceSecret(context, "doorwatch-face.bin", "front.doorwatch.face.v1")
        val engine = if (edge) "edgeface" else "sface"
        val id = light?.name?.lowercase() ?: "original"
        return DeviceSecret(context, "doorwatch-$engine-$id.bin", "front.doorwatch.$engine.$id.v1")
    }
    fun registered(context: Context, edge: Boolean = false) = secret(context, edge).exists
    fun additions(context: Context, edge: Boolean = false) =
        FaceLighting.entries.filter { secret(context, edge, it).exists }.toSet()
    fun delete(context: Context, edge: Boolean) {
        for (light in additions(context, edge)) secret(context, edge, light).clear()
        if (registered(context, edge)) secret(context, edge).clear()
    }

    fun load(context: Context, pack: DoorWatchModelPack? = null): FaceProfiles {
        val space = pack?.space ?: FaceSpace()
        val original = DoorWatchFaceProfile.decode(checkNotNull(secret(context, pack != null).read()), space)
        fun read(light: FaceLighting) = runCatching {
            secret(context, pack != null, light).read()?.let { DoorWatchFaceProfile.decode(it, space) }
                ?.takeIf { original.acceptsViews(it) }
        }.getOrNull()
        return FaceProfiles(original, read(FaceLighting.DAY), read(FaceLighting.NIGHT))
    }

    fun save(context: Context, profile: DoorWatchFaceProfile, light: FaceLighting?, pack: DoorWatchModelPack?) {
        val encoded = profile.encode()
        DoorWatchFaceProfile.decode(encoded, pack?.space ?: FaceSpace())
        if (light == null) {
            check(!registered(context, pack != null))
        } else {
            check(load(context, pack).acceptsAddition(profile))
        }
        secret(context, pack != null, light).save(encoded)
    }
}

@Composable
internal fun DoorWatchFaceCapture(
    enabled: Boolean,
    enrolling: Boolean,
    addition: FaceLighting?,
    pack: DoorWatchModelPack?,
    comparing: Boolean,
    onSample: (FaceObservation) -> Unit,
    onEnrolled: () -> Unit
) {
    if (!enabled) return
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val sample by rememberUpdatedState(onSample)
    val enrolled by rememberUpdatedState(onEnrolled)
    val trial by rememberUpdatedState(comparing)
    LaunchedEffect(owner, enrolling, addition, pack) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            fun pause(message: String) = sample(FaceObservation(message, SystemClock.elapsedRealtime()))
            pause("카메라 준비 중")
            while (isActive) {
                try {
                    captureFaces(context, owner, enrolling, addition, pack, { trial }) { sample(it) }
                    if (enrolling) enrolled()
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (_: LinkageError) {
                    pause("이 기기에서 얼굴 인식 엔진을 실행할 수 없습니다.")
                    break
                } catch (_: Exception) {
                    pause("얼굴 분석이 중단되어 다시 연결합니다. 카메라 권한과 얼굴 등록을 확인해 주세요.")
                    delay(2_000L)
                }
            }
        }
    }
}

// Reuse the two native networks across lifecycle changes. They must not run concurrently.
private val faceWorker = Dispatchers.Default.limitedParallelism(1)
private var networks: FaceNetworks? = null
private var alternate: DoorWatchEdgeFace? = null

internal suspend fun checkFacePack(pack: DoorWatchModelPack) = withContext(faceWorker) {
    check(OpenCVLoader.initLocal())
    DoorWatchEdgeFace(pack).validate()
}

internal suspend fun forgetFacePack() = withContext(faceWorker) { alternate = null }

private suspend fun captureFaces(
    context: Context,
    owner: LifecycleOwner,
    enrolling: Boolean,
    addition: FaceLighting?,
    pack: DoorWatchModelPack?,
    comparing: () -> Boolean,
    sample: (FaceObservation) -> Unit
) {
    val profiles = if (enrolling && addition == null) null
        else withContext(Dispatchers.IO) { DoorWatchFaceStore.load(context, pack) }
    val base = if (pack == null) null else withContext(Dispatchers.IO) { DoorWatchFaceStore.load(context) }
    val edge = pack?.let { selected ->
        withContext(faceWorker) {
            check(OpenCVLoader.initLocal())
            alternate?.takeIf { it.pack === selected } ?: DoorWatchEdgeFace(selected).also { alternate = it }
        }
    }
    val anchor = base?.original?.takeIf { enrolling && addition == null }
    val selector = DoorWatchLighting()
    var enrollment = DoorWatchFaceProfile.Enrollment()
    val engine = withContext(faceWorker) {
        networks ?: FaceNetworks(context).also { networks = it }
    }
    val provider = ProcessCameraProvider.awaitInstance(context)
    val cameras = provider.availableCameraInfos
    // Some kiosks expose their only built-in lens as back-facing or external.
    val lens = cameras.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_FRONT } ?: cameras.first()
    val resolution = ResolutionStrategy(android.util.Size(640, 480),
        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
    val analysis = ImageAnalysis.Builder()
        .setResolutionSelector(ResolutionSelector.Builder().setResolutionStrategy(resolution).build())
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .build()
    val results = Channel<AnalyzedFrame>(Channel.CONFLATED)
    var nextFrame = 0L
    var exposure: DoorWatchExposure? = null
    var failures = 0
    try {
        analysis.setAnalyzer(faceWorker.asExecutor()) { image ->
            try {
                val now = SystemClock.elapsedRealtime()
                if (now >= nextFrame) {
                    nextFrame = now + 400
                    var light = Double.NaN
                    var benchmark: Boolean? = null
                    var referenceFace = false
                    var elapsed: Long? = null
                    val reading = try {
                        val active = engine.read(image, enrolling, edge, anchor) { light = it }
                        if (base != null && !enrolling && comparing()) {
                            elapsed = SystemClock.elapsedRealtime() - now
                            val reference = engine.read(image, false, null, null) {}
                            benchmark = reference.matches(base.original)
                            referenceFace = reference.face != null
                        }
                        active
                    } catch (_: Exception) {
                        null
                    }
                    results.trySend(AnalyzedFrame(now, reading, light, benchmark, elapsed, referenceFace))
                }
            } finally {
                image.close()
            }
        }
        val camera = provider.bindToLifecycle(owner, lens.cameraSelector, analysis)
        exposure = DoorWatchExposure(camera)
        while (true) {
            // A stalled CameraX session needs to be unbound and rebound.
            val (capturedAt, reading, light, benchmark, elapsed, referenceFace) = withTimeoutOrNull(3_000L) { results.receive() }
                ?: error("Camera frame timeout")
            if (reading == null) {
                enrollment.interrupt()
                sample(FaceObservation("영상 분석 오류 · 경계 상태 유지 중", capturedAt))
                if (++failures >= 3) error("Repeated analysis failure")
                continue
            }
            failures = 0
            if (light.isFinite()) exposure.observe(light, capturedAt)
            fun hint(text: String) = sample(FaceObservation(text, capturedAt, luma = reading.luma))
            when {
                reading.unavailable -> {
                    enrollment.interrupt()
                    hint(reading.message)
                }
                !enrolling -> {
                    val available = checkNotNull(profiles)
                    val lighting = reading.face?.let { selector.select(reading.luma) }
                    val profile = lighting?.let { available.select(it) } ?: available.original
                    val baseline = reading.matches(available.original)
                    val present = if (profile === available.original) baseline else reading.matches(profile)
                    val message = when {
                        reading.face == null -> reading.message
                        present == true -> "등록된 얼굴 확인"
                        else -> "본인 확인 중 · 카메라 쪽을 바라봐 주세요."
                    }
                    sample(FaceObservation(message, capturedAt, present, baseline, reading.turn,
                        lighting.takeIf { profile !== available.original }, reading.luma, benchmark, elapsed,
                        referenceFace, pack?.space?.packId))
                }
                reading.face == null -> {
                    enrollment.interrupt()
                    hint(reading.message)
                }
                addition != null && !DoorWatchLighting.allowsRegistration(addition, reading.luma) -> {
                    enrollment.interrupt()
                    hint(if (addition == FaceLighting.DAY) "주간 등록 · 얼굴에 빛을 조금 더 비춰 주세요."
                        else "야간 등록 · 조명을 조금 낮춘 뒤 카메라를 바라봐 주세요.")
                }
                else -> {
                    val template = enrollment.add(reading.face, reading.turn)
                    if (template != null) {
                        if (addition != null && profiles?.acceptsAddition(template) != true) {
                            enrollment = DoorWatchFaceProfile.Enrollment()
                            hint("기존 얼굴과 일치하지 않아 저장하지 않았습니다. 정면부터 다시 시도하세요.")
                            continue
                        }
                        withContext(Dispatchers.IO) { DoorWatchFaceStore.save(context, template, addition, pack) }
                        return
                    }
                    hint(enrollment.message)
                }
            }
        }
    } finally {
        exposure?.close()
        analysis.clearAnalyzer()
        provider.unbind(analysis)
        results.cancel()
    }
}

private data class AnalyzedFrame(val capturedAt: Long, val reading: FaceRead?, val light: Double,
    val benchmark: Boolean?, val elapsed: Long?, val referenceFace: Boolean)

private class FaceNetworks(context: Context) {
    init { check(OpenCVLoader.initLocal()) }

    private val detector = model(context, "face_detection_yunet_2023mar.onnx") {
        FaceDetectorYN.create(it, "", Size(640.0, 480.0), 0.8f)
    }
    private val recognizer = model(context, "face_recognition_sface_2021dec.onnx") {
        FaceRecognizerSF.create(it, "")
    }
    private val contrast = Imgproc.createCLAHE(1.8, Size(4.0, 4.0))

    private fun correctLight(source: Mat, output: Mat, luma: Double): Mat {
        val curve = DoorWatchFaceQuality.toneCurve(luma) ?: return source
        val lut = Mat(1, 256, CvType.CV_8U)
        try {
            lut.put(0, 0, curve)
            Core.LUT(source, lut, output)
            return output
        } finally {
            lut.release()
        }
    }

    // Work on luminance to preserve colour. The small aligned crop is
    // denoised before amplifying its shadows and local contrast.
    private fun liftShadows(source: Mat, output: Mat, light: Double, crop: Boolean) {
        val channels = Mat()
        val luminance = Mat()
        val lifted = Mat()
        val enhanced = Mat()
        try {
            Imgproc.cvtColor(source, channels, Imgproc.COLOR_BGR2YCrCb)
            Core.extractChannel(channels, luminance, 0)
            if (crop) Imgproc.GaussianBlur(luminance, luminance, Size(3.0, 3.0), 0.65)
            val corrected = correctLight(luminance, lifted, light)
            contrast.apply(corrected, enhanced)
            Core.addWeighted(corrected, 0.52, enhanced, 0.48, 0.0, luminance)
            Core.insertChannel(luminance, channels, 0)
            Imgproc.cvtColor(channels, output, Imgproc.COLOR_YCrCb2BGR)
        } finally {
            enhanced.release()
            lifted.release()
            luminance.release()
            channels.release()
        }
    }

    // OpenCV's file loader avoids materializing the 37 MiB network in the Java heap.
    private fun <T> model(context: Context, name: String, load: (String) -> T): T {
        val model = File.createTempFile("doorwatch-", ".onnx", context.cacheDir)
        try {
            context.assets.open("doorwatch/$name").use { input ->
                model.outputStream().use { input.copyTo(it) }
            }
            return load(model.absolutePath)
        } finally {
            model.delete()
        }
    }

    fun read(image: ImageProxy, enrolling: Boolean, edge: DoorWatchEdgeFace?,
             anchor: DoorWatchFaceProfile?, meter: (Double) -> Unit): FaceRead {
        val plane = image.planes[0]
        check(plane.pixelStride == 4 && plane.buffer.isDirect)
        val rgba = Mat(image.height, image.width, CvType.CV_8UC4, plane.buffer, plane.rowStride.toLong())
        val frame = Mat()
        val corrected = Mat()
        val gray = Mat()
        val mean = MatOfDouble()
        val deviation = MatOfDouble()
        val faces = Mat()
        val aligned = Mat()
        val feature = Mat()
        try {
            Imgproc.cvtColor(rgba, frame, Imgproc.COLOR_RGBA2BGR)
            when (image.imageInfo.rotationDegrees) {
                90 -> Core.rotate(frame, frame, Core.ROTATE_90_CLOCKWISE)
                180 -> Core.rotate(frame, frame, Core.ROTATE_180)
                270 -> Core.rotate(frame, frame, Core.ROTATE_90_COUNTERCLOCKWISE)
            }
            val scale = 640.0 / maxOf(frame.cols(), frame.rows())
            if (scale < 1.0) Imgproc.resize(frame, frame, Size(), scale, scale, Imgproc.INTER_AREA)
            Imgproc.cvtColor(frame, gray, Imgproc.COLOR_BGR2GRAY)
            val light = Core.mean(gray).`val`[0]
            meter(light)
            val scene = if (light < 65.0) {
                liftShadows(frame, corrected, light, crop = false)
                corrected
            } else correctLight(frame, corrected, light)
            if (edge?.detector != null) edge.detector.detect(scene, faces) else {
                detector.setInputSize(frame.size())
                detector.detect(scene, faces)
            }
            val count = if (faces.empty()) 0 else faces.rows()
            FaceRead.scene(count, light, enrolling)?.let { return it }
            val points = FloatArray(15)
            faces.get(0, 0, points)
            if (points[2] < (if (enrolling) 96f else 64f)) {
                return FaceRead("조금 더 가까이 와 주세요.")
            }
            val turn = DoorWatchFaceQuality.turn(points)
                ?: return FaceRead("얼굴을 카메라 쪽으로 조금 돌려 주세요.")
            // Crop the original, not the scene-corrected frame. A bright
            // background and a dark face need independent exposure correction.
            recognizer.alignCrop(frame, faces, aligned)
            Imgproc.cvtColor(aligned, gray, Imgproc.COLOR_BGR2GRAY)
            Core.meanStdDev(gray, mean, deviation)
            val cropLight = mean.toArray()[0]
            meter(minOf(light, cropLight))
            if (!DoorWatchFaceQuality.hasDetail(cropLight, deviation.toArray()[0])) {
                return FaceRead("얼굴의 윤곽이 보이지 않습니다. 카메라 쪽을 바라봐 주세요.")
            }
            val input = if (cropLight < 65.0) {
                liftShadows(aligned, corrected, cropLight, crop = true)
                corrected
            } else correctLight(aligned, corrected, cropLight)
            Imgproc.cvtColor(input, gray, Imgproc.COLOR_BGR2GRAY)
            Core.meanStdDev(gray, mean, deviation)
            if (!DoorWatchFaceQuality.usableCrop(mean.toArray()[0], deviation.toArray()[0])) {
                return FaceRead("얼굴이 선명하게 보이지 않습니다.")
            }
            fun sface(): DoorWatchFaceTemplate {
                recognizer.feature(input, feature)
                val raw = FloatArray(DoorWatchFaceTemplate.DIMENSIONS)
                check(feature.total() == raw.size.toLong())
                feature.get(0, 0, raw)
                return DoorWatchFaceTemplate.from(raw)
            }
            if (anchor != null && !anchor.matches(sface(), turn)) {
                return FaceRead("기존 SFace에서 본인 확인이 필요합니다. 각도를 조금 줄여 주세요.")
            }
            return FaceRead("", edge?.recognize(input) ?: sface(), turn, luma = cropLight)
        } finally {
            feature.release()
            aligned.release()
            faces.release()
            deviation.release()
            mean.release()
            gray.release()
            corrected.release()
            frame.release()
            rgba.release()
        }
    }
}
