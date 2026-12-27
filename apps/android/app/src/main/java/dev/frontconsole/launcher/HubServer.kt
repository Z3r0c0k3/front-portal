package dev.frontconsole.launcher

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.Timer
import java.util.concurrent.Semaphore
import kotlin.concurrent.schedule
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/** Shared LAN listeners. The service owns their lifetime, the launcher observes them. */
class HubServer(private val repo: ConsoleRepository, private val context: Context) {
    internal val portal = PortalHub()
    private var timer: Timer? = null
    @Volatile private var session = 0L
    private var tlsServer: SSLServerSocket? = null
    private var certServer: ServerSocket? = null
    private val random = SecureRandom()
    private val requestSlots = Semaphore(16)
    internal val pairing = HubPairing(android.os.SystemClock::elapsedRealtime) { random.nextInt(1_000_000) }
    var fingerprint: String = ""; private set
    private val state = MutableStateFlow(HubStatus.STARTING)
    internal val status = state.asStateFlow()
    private val _lastSync = MutableStateFlow<Pair<String, Long>?>(null)
    val lastSync = _lastSync.asStateFlow()

    internal fun restricted() {
        if (state.value != HubStatus.ONLINE) state.value = HubStatus.RESTRICTED
    }

    internal suspend fun serve() {
        state.value = HubStatus.STARTING
        try {
            keepHubOnline {
                val listening = start()
                if (listening) status.first { it != HubStatus.ONLINE }
                listening
            }
        } finally {
            stop()
        }
    }

    // Listeners bind to all interfaces. Resolve the displayed address even when
    // Wi-Fi comes up later than the service or the LAN changes during pairing.
    internal fun currentAddress(): String = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces()).asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses).asSequence() }
            .filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }?.hostAddress
    }.getOrNull() ?: "네트워크 연결 확인 필요"

    @Synchronized private fun start(): Boolean {
        if (state.value == HubStatus.ONLINE) return true
        return try {
            val (keyStore, cert) = HubIdentity.loadOrCreate(context)
            fingerprint = MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString(":") { "%02X".format(it) }
            val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, HubIdentity.password) }
            val ssl = SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, random) }
            tlsServer = ssl.serverSocketFactory.createServerSocket(8443) as SSLServerSocket
            val tls = checkNotNull(tlsServer).apply {
                enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
                enabledCipherSuites = supportedCipherSuites.filter {
                    it.contains("_ECDHE_ECDSA_") || it.startsWith("TLS_AES_") || it.startsWith("TLS_CHACHA20_")
                }.toTypedArray()
            }
            certServer = ServerSocket(8444)
            timer = Timer("portal-expiry", true).apply { schedule(1000, 1000) { portal.expire() } }
            val certificates = checkNotNull(certServer)
            Thread({ acceptLoop(tls) { socket -> handleTls(socket, tls) } }, "front-hub-tls").apply { isDaemon = true }.start()
            Thread({ acceptLoop(certificates) { socket -> handleCertificate(socket, cert) } }, "front-hub-cert").apply { isDaemon = true }.start()
            state.value = HubStatus.ONLINE
            true
        } catch (_: Exception) { stop(); false }
    }

    @Synchronized private fun stop() {
        session++
        timer?.cancel()
        timer = null
        portal.reset()
        _lastSync.value = null
        runCatching { tlsServer?.close() }
        runCatching { certServer?.close() }
        tlsServer = null
        certServer = null
        pairing.clear()
        state.value = HubStatus.RETRYING
    }
    @Synchronized fun forgetDevice(id: String) {
        session++
        portal.forget(id)
    }

    private fun acceptLoop(server: ServerSocket, action: (Socket) -> Unit) {
        try {
            while (!server.isClosed) {
                val socket = server.accept()
                if (!requestSlots.tryAcquire()) {
                    runCatching { socket.close() }
                    continue
                }
                Thread({
                    try {
                        socket.use { it.soTimeout = 10_000; action(it) }
                    } catch (_: Exception) {
                        // A disconnected peer must not terminate the always-on hub.
                    } finally {
                        requestSlots.release()
                    }
                }, "front-hub-request").apply { isDaemon = true }.start()
            }
        } catch (_: java.io.IOException) {
            // A closed listener also wakes accept() during normal shutdown.
        } finally {
            synchronized(this) {
                // Never let an old accept thread stop a replacement session.
                if (server === tlsServer || server === certServer) stop()
            }
        }
    }

    private data class HttpRequest(val path: String, val method: String, val body: String)
    private fun readRequest(socket: Socket): HttpRequest? {
        val input = socket.getInputStream().buffered()
        val bytes = ByteArrayOutputStream()
        var suffix = 0
        while (bytes.size() < 16_384) {
            val b = input.read()
            if (b < 0) return null
            bytes.write(b)
            suffix = (suffix shl 8) or b
            if (suffix == 0x0d0a0d0a) break
        }
        if (bytes.size() >= 16_384) return null
        val header = bytes.toString(StandardCharsets.US_ASCII.name())
        val line = header.lineSequence().firstOrNull()?.split(' ') ?: return null
        if (line.size < 2) return null
        val length = Regex("(?im)^Content-Length: *(\\d+) *$").find(header)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        if (length !in 0..1_048_576) return null
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(body, offset, length - offset)
            if (count < 0) return null
            offset += count
        }
        return HttpRequest(line[1], line[0], String(body, StandardCharsets.UTF_8))
    }

    private fun respond(socket: Socket, code: Int, body: String, contentType: String = "application/json") {
        val data = body.toByteArray(StandardCharsets.UTF_8)
        val status = if (code == 200) "OK" else "Error"
        socket.getOutputStream().write("HTTP/1.1 $code $status\r\nContent-Type: $contentType\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        socket.getOutputStream().write(data)
        socket.getOutputStream().flush()
    }

    private fun handleCertificate(socket: Socket, certificate: X509Certificate) {
        val request = readRequest(socket) ?: return
        if (request.method != "GET" || request.path != "/certificate") { respond(socket, 404, "{}"); return }
        val encoded = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(certificate.encoded)
        respond(socket, 200, "-----BEGIN CERTIFICATE-----\n$encoded\n-----END CERTIFICATE-----\n", "application/x-pem-file")
    }

    private fun handleTls(socket: Socket, server: SSLServerSocket) {
        val epoch = session
        val request = readRequest(socket) ?: return
        if (request.method != "POST") { respond(socket, 405, "{}"); return }
        try {
            val json = JSONObject(request.body)
            when (request.path) {
                "/pair" -> {
                    val deviceId = json.getString("device_id")
                    val code = json.getString("code")
                    synchronized(this) {
                        if (server !== tlsServer || deviceId.length !in 1..128 || !pairing.consume(code)) {
                            throw PortalError(403)
                        }
                    }
                    val tokenBytes = ByteArray(32).also(random::nextBytes)
                    val token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
                    runBlocking { repo.dao.putDevice(PairedDeviceEntity(deviceId, sha256(token))) }
                    forgetDevice(deviceId)
                    respond(socket, 200, JSONObject().put("token", token).toString())
                }
                "/sync", "/control/poll", "/clip/begin", "/clip/put", "/clip/commit", "/clip/get", "/clip/clear" -> {
                    if (json.getInt("version") != 1) { respond(socket, 409, "{}"); return }
                    val device = runBlocking { repo.dao.device(json.getString("device_id")) }
                    if (device == null || device.revoked || !MessageDigest.isEqual(device.tokenHash.toByteArray(), sha256(json.getString("token")).toByteArray())) {
                        respond(socket, 403, "{}"); return
                    }
                    if (request.path == "/sync") {
                        respond(socket, 200, runBlocking { exchange(json).toString() })
                        _lastSync.value = device.deviceId to android.os.SystemClock.elapsedRealtime()
                    } else {
                        val result = synchronized(this) {
                            if (epoch != session || server !== tlsServer) throw PortalError(403)
                            portal.route(device.deviceId, request.path, json)
                        }
                        respond(socket, 200, result.toString())
                    }
                }
                else -> respond(socket, 404, "{}")
            }
        } catch (error: PortalError) { respond(socket, error.status, "{}") }
        catch (_: Exception) { respond(socket, 400, "{}") }
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private suspend fun exchange(request: JSONObject): JSONObject = repo.database.withTransaction {
        val changes = request.optJSONArray("changes") ?: JSONArray()
        if (changes.length() > 100) throw IllegalArgumentException("too many changes")
        val acknowledged = JSONArray()
        repeat(changes.length()) { index ->
            val change = changes.getJSONObject(index)
            val cid = change.getString("change_id")
            acknowledged.put(cid)
            if (repo.dao.seenChange(cid)) return@repeat
            val id = change.getString("id")
            val current = repo.dao.note(id)
            val base = change.getLong("base_revision")
            val stale = (current?.revision ?: 0) != base
            val deleted = change.getBoolean("deleted")
            if (!stale || !deleted) {
                val note = NoteEntity(
                    id = if (stale) UUID.randomUUID().toString() else id,
                    body = change.getString("body"), pinned = change.getBoolean("pinned"),
                    checklist = change.getBoolean("checklist"),
                    revision = if (stale) 1 else (current?.revision ?: 0) + 1,
                    changeId = cid, deleted = deleted, conflictOf = if (stale) id else null)
                repo.dao.putNote(note)
                repo.dao.addEvent(HubEventEntity(noteJson = note.toProtocolJson().toString()))
            }
            repo.dao.markChange(AppliedChangeEntity(cid))
        }
        val since = request.getLong("since")
        val events = repo.dao.eventsAfter(since)
        val jsonEvents = JSONArray()
        events.forEach { jsonEvents.put(JSONObject().put("sequence", it.sequence).put("note", JSONObject(it.noteJson))) }
        JSONObject().put("version", 1).put("acknowledged", acknowledged).put("events", jsonEvents)
            .put("cursor", events.lastOrNull()?.sequence ?: since)
    }
}
