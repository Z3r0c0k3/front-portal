package dev.frontconsole.launcher

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class PortalHubTest {
    private var now = 100L
    private val hub = PortalHub { now }
    private fun poll(id: String, enabled: Boolean = true, ack: String? = null) =
        hub.route(id, "/control/poll", JSONObject().put("platform", if (id == "a") "windows" else "macos")
            .put("name", "PC $id").put("media_enabled", enabled).put("ack_id", ack).put("ack_ok", true))

    private fun expectError(status: Int, block: () -> Unit) {
        assertEquals(status, assertThrows(PortalError::class.java) { block() }.status)
    }

    @Test fun commandsStayWithTargetUntilAcknowledged() {
        poll("a")
        poll("b")
        hub.select("b")
        hub.send("b", "mute")
        val first = poll("b").getJSONObject("command")
        assertEquals("mute", first.getString("action"))
        val id = first.getString("id")
        assertTrue(poll("a", ack = id).isNull("command"))
        assertEquals(id, poll("b").getJSONObject("command").getString("id"))
        assertTrue(poll("b", ack = id).isNull("command"))
        assertEquals("제어 완료", hub.state.value.feedback)
        expectError(400) { hub.send("b", "other") }
        hub.send("b", "previous")
        assertTrue(poll("b", enabled = false).isNull("command"))
        assertTrue(poll("b").isNull("command"))
    }

    @Test fun staleCommandsAreNeverReassigned() {
        poll("a")
        hub.send("a", "next")
        now += 8001
        assertTrue(poll("a").isNull("command"))
        now += 11_000
        poll("b")
        assertNull(hub.state.value.selected)
        hub.send("a", "volume_up")
        assertTrue(poll("b").isNull("command"))
        hub.select("b")
        hub.send("b", "play_pause")
        hub.select("a") // offline, cannot be selected
        assertFalse(poll("b").isNull("command"))
        hub.reset()
        assertEquals(PortalState(), hub.state.value)
        assertTrue(poll("b").isNull("command"))
    }

    private fun begin(vararg entries: Pair<String, Number>, kind: String = "files", owner: String = "a"): String {
        val files = JSONArray()
        entries.forEach { (name, size) -> files.put(JSONObject().put("name", name).put("size", size)) }
        return hub.route(owner, "/clip/begin", JSONObject().put("kind", kind).put("files", files)).getString("id")
    }

    private fun put(id: String, offset: Int, bytes: ByteArray, owner: String = "a") =
        hub.route(owner, "/clip/put", JSONObject().put("id", id).put("offset", offset)
            .put("data", Base64.getEncoder().encodeToString(bytes))).getInt("offset")
    private fun commit(id: String) = hub.route("a", "/clip/commit", JSONObject().put("id", id))
    private fun read(id: String, offset: Int) = Base64.getDecoder().decode(
        hub.route("b", "/clip/get", JSONObject().put("id", id).put("offset", offset)).getString("data"))

    @Test fun atomicPublicationAcrossFileAndPageBoundaries() {
        poll("a")
        val first = ByteArray(79) { it.toByte() }
        val second = ByteArray(512 * 1024) { (it % 251).toByte() }
        val id = begin("예시.bin" to first.size, "file 2.png" to second.size, "empty" to 0)
        expectError(404) { put(id, 0, first, "b") }
        expectError(409) { begin("busy" to 1, owner = "b") }
        assertEquals(first.size, put(id, 0, first))
        expectError(409) { put(id, 0, first) }
        expectError(409) { commit(id) }
        expectError(404) { read(id, 0) }
        assertTrue(poll("b").isNull("clip"))
        put(id, first.size, second)
        assertTrue(commit(id).getBoolean("ok"))
        val meta = poll("b").getJSONObject("clip")
        assertEquals("PC a", meta.getString("sender"))
        assertEquals(3, meta.getJSONArray("files").length())
        assertFalse(meta.has("data"))
        val page = read(id, 0)
        assertArrayEquals(first + second, page + read(id, page.size))
        val replacement = begin("text.txt" to 1, kind = "text")
        assertEquals(id, hub.state.value.clip!!.id)
        put(replacement, 0, byteArrayOf(32))
        commit(replacement)
        expectError(404) { read(id, 0) }
        expectError(404) { hub.clear(id) }
        hub.clear(replacement)
        assertNull(hub.state.value.clip)
    }

    @Test fun incompleteAndExpiredAndRevokedTransfersAreDiscarded() {
        val old = begin("text.txt" to 1, kind = "text")
        now += 91_000
        expectError(404) { put(old, 0, byteArrayOf(1)) }
        repeat(3) {
            val id = begin("image.png" to 5, kind = "image")
            put(id, 0, ByteArray(5))
            commit(id)
            when (it) {
                0 -> now += 900_000
                1 -> hub.forget("a")
                else -> hub.reset()
            }
            expectError(404) { read(id, 0) }
            assertTrue(poll("b").isNull("clip"))
        }
    }

    @Test fun rejectsMalformedMetadataAndOversizedPayloads() {
        listOf("../x", "x\\y", "x:", "COM2.txt", "nul", "tmp.", "ab\ncd", "a".repeat(201)).forEach {
            expectError(400) { begin(it to 1) }
        }
        expectError(400) { begin("a" to 1, "A" to 1) }
        expectError(400) { begin("a" to 1.7) }
        expectError(400) { begin("a" to 1, "b" to 2, kind = "image") }
        expectError(400) { begin(*Array(17) { "file-$it" to 1 }) }
        expectError(413) { begin("a" to 33_554_432, "b" to 1) }
        expectError(413) { begin("a" to Long.MAX_VALUE) }
        expectError(413) { begin("a" to 0) }
        val id = begin("a" to 33_554_432)
        expectError(413) { put(id, 0, ByteArray(524289)) }
    }
}
