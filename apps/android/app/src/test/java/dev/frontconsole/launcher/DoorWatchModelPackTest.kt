package dev.frontconsole.launcher

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DoorWatchModelPackTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root

    // Same synthetic weights as tools/doorwatch-eval/pack/test_create_pack.py.
    // Their expected hashes were calculated independently with Python hashlib.
    private val edge = "synthetic recognizer".toByteArray()
    private val scrfd = "synthetic detector".toByteArray()
    private val note = "EdgeFace-XS-GAMMA 0.6 · CC BY-NC-SA 4.0 · ONNX\n합성 테스트 고지문"

    private fun files(detector: String = "yunet", cosine: Double = 0.6): Map<String, ByteArray> {
        val meta = JSONObject()
            .put("format", 1)
            .put("detector", detector)
            .put("recognizer", "edgeface-xs-0.6")
            .put("cosine", cosine)
            .put("confidence", if (detector == "yunet") 0.8 else 0.63)
            .put("edgeface_sha256", "deaeb782e6bc56df87735260ea4aed2d9d396c551708cdce163fa5750467af88")
        val extra = detector != "yunet"
        if (extra) meta.put("scrfd_sha256", "d6ac325ae8cbd65cfc3ed5dcece751777946b7233222f380c2da5febdb0d9491")
        return buildMap {
            put("manifest.json", meta.toString().toByteArray())
            put("edgeface-xs.onnx", edge)
            if (extra) put("scrfd.onnx", scrfd)
            put("NOTICE.txt", (if (extra) "$note\nInsightFace SCRFD · 합성 고지문" else note).toByteArray())
        }
    }

    private fun zip(files: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in files) {
                zip.putNextEntry(ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = bytes.size.toLong()
                    crc = CRC32().apply { update(bytes) }.value
                })
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sha(bytes: ByteArray) =
        BigInteger(1, MessageDigest.getInstance("SHA-256").digest(bytes)).toString(16).padStart(64, '0')

    private fun stage(bytes: ByteArray) = DoorWatchModelPack.stage(root, bytes.inputStream())

    private fun reject(bytes: ByteArray) {
        assertThrows(Exception::class.java) { stage(bytes) }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun yunetStageIsPrivateUntilInstallAndSurvivesReloadWithoutOverwrite() {
        val fixture = files()
        val bytes = zip(fixture)
        val staged = stage(bytes)
        assertNull(DoorWatchModelPack.load(root))
        assertEquals("yunet", staged.detector)
        assertEquals(0.8f, staged.confidence, 0f)
        assertEquals(note, staged.notice)
        assertNull(staged.detectorFile)
        assertEquals(sha(bytes), staged.checksum)
        assertEquals(FaceSpace(sha(fixture.getValue("manifest.json")), 0.6f), staged.space)
        assertArrayEquals(edge, staged.recognizerFile.readBytes())

        val installed = DoorWatchModelPack.install(root, staged)
        assertFalse(staged.directory.exists())
        assertThrows(IllegalArgumentException::class.java) { stage(zip(files("scrfd-500m-kps"))) }
        assertThrows(IllegalArgumentException::class.java) { DoorWatchModelPack.install(root, staged) }
        DoorWatchModelPack.discard(root)
        val loaded = requireNotNull(DoorWatchModelPack.load(root))
        assertEquals(installed.directory, loaded.directory)
        assertEquals(staged.space, loaded.space)
        assertEquals(staged.checksum, loaded.checksum)
        assertArrayEquals(edge, loaded.recognizerFile.readBytes())
        DoorWatchModelPack.uninstall(root)
        assertNull(DoorWatchModelPack.load(root))
    }

    @Test fun bothScrfdVariantsKeepTheirDetectorAndRejectTamperingOnReload() {
        for (detector in listOf("scrfd-500m-kps", "scrfd-2.5g-kps")) {
            val staged = stage(zip(files(detector)))
            val installed = DoorWatchModelPack.install(root, staged)
            val loaded = requireNotNull(DoorWatchModelPack.load(root))
            assertEquals(detector, loaded.detector)
            assertEquals(0.63f, loaded.confidence, 0f)
            assertArrayEquals(scrfd, requireNotNull(loaded.detectorFile).readBytes())
            requireNotNull(installed.detectorFile).writeText("changed")
            assertThrows(IllegalArgumentException::class.java) { DoorWatchModelPack.load(root) }
            DoorWatchModelPack.uninstall(root)
        }
    }

    @Test fun staleApprovalCannotInstallAReplacementOrModifiedWeight() {
        val first = stage(zip(files()))
        val second = stage(zip(files() + ("NOTICE.txt" to "$note\n수정".toByteArray())))
        assertEquals(first.space, second.space)
        assertNotEquals(first.checksum, second.checksum)
        assertThrows(IllegalArgumentException::class.java) { DoorWatchModelPack.install(root, first) }
        second.recognizerFile.writeText("changed")
        assertThrows(IllegalArgumentException::class.java) { DoorWatchModelPack.install(root, second) }
        DoorWatchModelPack.discard(root)
        assertFalse(second.directory.exists())
        assertNull(DoorWatchModelPack.load(root))
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun malformedNestedOrUnexpectedContentsLeaveNoExtractedFiles() {
        reject("not a ZIP".toByteArray())
        for (name in listOf("../escaped", "..\\escaped", "sub/file", "archive.sha256")) {
            reject(zip(files() + (name to edge)))
        }
        reject(zip(files() - "NOTICE.txt"))
        reject(zip(files() + ("NOTICE.txt" to "missing license".toByteArray())))
        reject(zip(files() + ("NOTICE.txt" to note.toByteArray().copyOf(16_385))))
        reject(zip(files() + ("manifest.json" to ByteArray(4097))))
        reject(zip(files() + ("edgeface-xs.onnx" to byteArrayOf())))
        reject(zip(files() + ("edgeface-xs.onnx" to scrfd)))
        reject(zip(files() + ("scrfd.onnx" to scrfd)))
        reject(zip(files("scrfd-500m-kps") - "scrfd.onnx"))
        reject(zip(files("scrfd-2.5g-kps") + ("scrfd.onnx" to edge)))
    }

    @Test fun manifestVersionNamesHashesAndCutoffsAreBoundToTheChosenModels() {
        val original = files()
        for ((key, value) in listOf(
            "format" to 2, "recognizer" to "sface", "detector" to "unsupported",
            "edgeface_sha256" to "0".repeat(64), "scrfd_sha256" to "0".repeat(64),
            "cosine" to 0, "cosine" to 1, "confidence" to 0.7
        )) {
            val meta = JSONObject(original.getValue("manifest.json").decodeToString()).put(key, value)
            reject(zip(original + ("manifest.json" to meta.toString().toByteArray())))
        }
        val detector = files("scrfd-500m-kps")
        val meta = JSONObject(detector.getValue("manifest.json").decodeToString()).put("confidence", 1)
        reject(zip(detector + ("manifest.json" to meta.toString().toByteArray())))
    }

    private fun vector(space: FaceSpace, x: Float = 1f, y: Float = 0f) =
        DoorWatchFaceTemplate.from(FloatArray(space.size).also { it[0] = x; it[it.lastIndex] = y }, space)

    private fun enroll(face: DoorWatchFaceTemplate): DoorWatchFaceProfile {
        val session = DoorWatchFaceProfile.Enrollment()
        repeat(5) { assertNull(session.add(face, 0.0)) }
        repeat(3) { assertNull(session.add(face, -0.20)) }
        repeat(2) { assertNull(session.add(face, 0.20)) }
        return requireNotNull(session.add(face, 0.20))
    }

    @Test fun original128AndPack512RegistrationsRemainReadableOnlyInTheirOwnSpace() {
        val base = FaceSpace()
        val pack = stage(zip(files())).space
        assertEquals(128, base.size)
        assertEquals(512, pack.size)
        val old = vector(base)
        val new = vector(pack)
        assertTrue(old.matches(vector(base, 2f, 3f)))
        assertFalse(new.matches(vector(pack, 2f, 3f)))
        assertTrue(old.encode().startsWith("sface-2021dec-v1:"))
        assertTrue(DoorWatchFaceProfile.decode(old.encode()).matches(old, 0.0))
        assertTrue(DoorWatchFaceProfile.decode(new.encode(), pack).matches(new, 0.0))
        assertFalse(new.matches(old))
        assertFalse(old.matches(new))
        assertThrows(IllegalArgumentException::class.java) { DoorWatchFaceTemplate.decode(old.encode(), pack) }
        assertThrows(IllegalArgumentException::class.java) { DoorWatchFaceTemplate.decode(new.encode()) }
        assertThrows(IllegalArgumentException::class.java) { DoorWatchFaceTemplate.from(FloatArray(128) { 1f }, pack) }
        assertThrows(IllegalArgumentException::class.java) { DoorWatchFaceTemplate.from(FloatArray(512) { 1f }) }

        val legacy = enroll(old).encode()
        val upgraded = enroll(new).encode()
        assertTrue(legacy.startsWith("sface-2021dec-v2:"))
        val first = DoorWatchFaceProfile.decode(legacy)
        val second = DoorWatchFaceProfile.decode(upgraded, pack)
        assertTrue(first.matches(old, -0.20))
        assertTrue(second.matches(new, 0.20))
        assertFalse(first.acceptsViews(second))
        assertFalse(second.acceptsViews(first))
        assertThrows(IllegalArgumentException::class.java) { DoorWatchFaceProfile.decode(legacy, pack) }
        assertThrows(IllegalArgumentException::class.java) { DoorWatchFaceProfile.decode(upgraded) }
    }

    @Test fun calibratedThresholdIsInclusiveAndEvenEqualSizePacksCannotShareDescriptors() {
        val first = stage(zip(files(cosine = 0.60))).space
        val second = stage(zip(files(cosine = 0.61))).space
        assertNotEquals(first.packId, second.packId)
        assertTrue(vector(first).matches(vector(first, 3f, 4f)))
        assertFalse(vector(second).matches(vector(second, 3f, 4f)))
        assertFalse(vector(first).matches(vector(second)))
        val encoded = enroll(vector(first)).encode()
        assertThrows(IllegalArgumentException::class.java) { DoorWatchFaceProfile.decode(encoded, second) }
        assertThrows(IllegalArgumentException::class.java) { FaceSpace(threshold = 0.61f) }
        assertThrows(IllegalArgumentException::class.java) { FaceSpace("bad", 0.6f) }
        assertThrows(IllegalArgumentException::class.java) { FaceSpace(first.packId, Float.NaN) }
    }
}
