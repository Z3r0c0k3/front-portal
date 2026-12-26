package dev.frontconsole.launcher

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Local, opt-in models. No network, no filenames chosen by an archive, no in-place updates. */
internal class DoorWatchModelPack private constructor(
    val directory: File,
    val detector: String,
    val space: FaceSpace,
    val confidence: Float,
    val notice: String,
    val checksum: String
) {
    val title get() = when (detector) {
        "yunet" -> "YuNet"
        "scrfd-500m-kps" -> "SCRFD-500M KPS"
        else -> "SCRFD-2.5G KPS"
    } + " + EdgeFace-XS"
    val recognizerFile get() = File(directory, EDGE)
    val detectorFile get() = if (detector == "yunet") null else File(directory, SCRFD)

    companion object {
        private const val EDGE = "edgeface-xs.onnx"
        private const val SCRFD = "scrfd.onnx"
        private const val META = "manifest.json"
        private const val NOTICE = "NOTICE.txt"
        private const val HASH = "archive.sha256"
        private const val MIB = 1024 * 1024
        private val limits = mapOf(META to 4096, NOTICE to 16384, EDGE to 16 * MIB, SCRFD to 16 * MIB)
        private val hashes = Regex("[a-f0-9]{64}")
        private fun installed(root: File) = File(root, "doorwatch-installed")
        private fun staging(root: File) = File(root, "doorwatch-pending")

        private fun copy(input: InputStream, output: OutputStream?, max: Int): String {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0
            val buf = ByteArray(65536)
            while (true) {
                val count = input.read(buf)
                if (count < 0) break
                size += count
                require(size <= max)
                output?.write(buf, 0, count)
                digest.update(buf, 0, count)
            }
            require(size > 0)
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private fun read(dir: File): DoorWatchModelPack {
            fun hash(name: String) = File(dir, name).inputStream().use { copy(it, null, limits.getValue(name)) }
            val id = hash(META)
            val json = JSONObject(File(dir, META).readText())
            require(json.get("format") == 1 && json.getString("recognizer") == "edgeface-xs-0.6")
            val detector = json.getString("detector")
            require(detector in setOf("yunet", "scrfd-500m-kps", "scrfd-2.5g-kps"))
            val confidence = json.getDouble("confidence").toFloat()
            require(confidence in 0.01f..0.99f)
            require(hash(EDGE) == json.getString("edgeface_sha256"))
            if (detector == "yunet") {
                require(confidence == 0.8f && !File(dir, SCRFD).exists() && !json.has("scrfd_sha256"))
            } else require(hash(SCRFD) == json.getString("scrfd_sha256"))
            require(File(dir, NOTICE).length() in 1L..16384L && File(dir, HASH).length() == 64L)
            val notice = File(dir, NOTICE).readText()
            require(notice.isNotBlank() && "CC BY-NC-SA" in notice)
            val checksum = File(dir, HASH).readText()
            require(hashes.matches(checksum))
            return DoorWatchModelPack(dir, detector, FaceSpace(id, json.getDouble("cosine").toFloat()),
                confidence, notice, checksum)
        }

        fun load(root: File) = installed(root).takeIf { it.exists() }?.let(::read)
        fun discard(root: File) = staging(root).deleteRecursively()
        fun uninstall(root: File) = installed(root).deleteRecursively()

        /** Inspect bounded, local data first. Running a native model requires separate confirmation. */
        fun stage(root: File, input: InputStream): DoorWatchModelPack {
            require(!installed(root).exists())
            val dest = staging(root)
            check(discard(root) && dest.mkdir())
            try {
                val zip = File(dest, "incoming.zip")
                val checksum = zip.outputStream().use { copy(input, it, 33 * MIB) }
                ZipFile(zip).use { file ->
                    require(file.size() in 3..4)
                    val seen = mutableSetOf<String>()
                    for (entry in file.entries()) {
                        val name = entry.name
                        val max = requireNotNull(limits[name])
                        require(seen.add(name) && entry.size in 1L..max.toLong())
                        file.getInputStream(entry).use { data ->
                            File(dest, name).outputStream().use { copy(data, it, max) }
                        }
                    }
                }
                check(zip.delete())
                File(dest, HASH).writeText(checksum)
                return read(dest)
            } catch (e: Exception) {
                discard(root)
                throw e
            }
        }

        fun install(root: File, candidate: DoorWatchModelPack): DoorWatchModelPack {
            val dest = installed(root)
            val src = staging(root)
            require(!dest.exists() && candidate.directory == src)
            val checked = read(src)
            require(checked.space == candidate.space && checked.checksum == candidate.checksum &&
                checked.notice == candidate.notice)
            check(src.renameTo(dest))
            return DoorWatchModelPack(dest, checked.detector, checked.space, checked.confidence,
                checked.notice, checked.checksum)
        }
    }
}
