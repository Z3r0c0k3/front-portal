package dev.frontconsole.launcher

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FigureTest {
    @Test fun localHourSelectsTheExpectedGreeting() {
        val hours = listOf(6, 5, 3, 3, 3, 4)
        val expected = Daypart.entries.flatMapIndexed { i, pose -> List(hours[i]) { pose } }
        assertEquals(expected, (0..23).map(Daypart::at))
        assertEquals(6, Daypart.entries.map { it.line }.distinct().size)
        assertEquals("편안한 밤 보내세요", Daypart.at(20).line)
        assertEquals(Daypart.DAWN, Daypart.at(0))
        assertEquals(Figure.ELLEN, FigureModel().kind)
        assertEquals(6, Daypart.entries.map { it.greeting(Figure.ELLEN) }.distinct().size)
    }

    @Test fun packagedFiguresHaveOrderedDaypartsAndOnlyEllenHasTouchReactions() {
        val dayparts = Daypart.entries.map { it.name.lowercase() }
        val reactions = listOf("hello", "curious", "surprise", "cheer")
        for (kind in Figure.entries.filterNot { it == Figure.CUSTOM }) {
            val data = File("src/main/assets/figures/${kind.name.lowercase()}.glb").readBytes()
            val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x46546C67, buffer.int)
            assertEquals(2, buffer.int)
            assertEquals(data.size, buffer.int)
            val size = buffer.int
            assertEquals(0x4E4F534A, buffer.int)
            val doc = JSONObject(String(data, 20, size, Charsets.UTF_8))
            buffer.position(20 + size)
            assertEquals(data.size - size - 28, buffer.int)
            assertEquals(0x004E4942, buffer.int)
            val binary = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
            val resources = doc.getJSONArray("buffers")
            assertEquals(1, resources.length())
            assertFalse(resources.getJSONObject(0).has("uri"))
            val clips = doc.getJSONArray("animations")
            val expected = if (kind == Figure.ELLEN) dayparts + reactions else dayparts
            assertEquals(kind.name, expected, (0 until clips.length()).map { clips.getJSONObject(it).getString("name") })
            if (kind == Figure.ELLEN) {
                val skin = doc.getJSONArray("skins").getJSONObject(0)
                assertTrue(skin.getJSONArray("joints").length() in 1..256)
                checkDress(doc, binary)
                checkLining(doc, binary)
            }
            for ((index, name) in expected.withIndex()) {
                val clip = clips.getJSONObject(index)
                val channels = clip.getJSONArray("channels")
                val targets = (0 until channels.length()).map {
                    val target = channels.getJSONObject(it).getJSONObject("target")
                    target.getInt("node") to target.getString("path")
                }
                assertTrue("$kind/$name", targets.map { it.first }.distinct().size > 3)
                if (kind == Figure.ELLEN) {
                    // The supplied rig uses these nodes for the head, left/right hands, tail and blink.
                    for (node in listOf(13, 87, 141, 217)) {
                        assertTrue("$name missing rotation for node $node", (node to "rotation") in targets)
                    }
                    assertTrue("$name missing blink", (269 to "weights") in targets)
                    assertFalse("$name overrides head proportions", (13 to "scale") in targets)
                    if (index >= dayparts.size) {
                        assertEquals("$name duration in seconds", 3.2f, duration(doc, binary, clip), 0.0001f)
                    }
                }
            }
        }
    }

    private fun checkDress(doc: JSONObject, binary: ByteBuffer) {
        val head = doc.getJSONArray("nodes").getJSONObject(13).getJSONArray("scale")
        val scale = head.getDouble(0)
        assertTrue(scale > 0.0 && scale < 1.0)
        for (axis in 1..2) assertEquals(scale, head.getDouble(axis), 1e-6)

        val mesh = doc.getJSONArray("meshes").getJSONObject(4)
        val dress = mesh.getJSONArray("primitives").getJSONObject(0)
        val material = doc.getJSONArray("materials").getJSONObject(dress.getInt("material"))
        assertEquals("OPAQUE", material.optString("alphaMode", "OPAQUE"))
        val ao = material.getJSONObject("occlusionTexture")
        val roughness = material.getJSONObject("pbrMetallicRoughness").getJSONObject("metallicRoughnessTexture")
        assertEquals(1, ao.getInt("texCoord"))
        assertEquals(1, roughness.getInt("texCoord"))
        assertEquals(ao.getInt("index"), roughness.getInt("index"))

        val attrs = dress.getJSONObject("attributes")
        val accessors = doc.getJSONArray("accessors")
        val count = accessors.getJSONObject(attrs.getInt("POSITION")).getInt("count")
        val uv = accessors.getJSONObject(attrs.getInt("TEXCOORD_1"))
        assertTrue(uv.getBoolean("normalized"))
        assertEquals(count, uv.getInt("count"))
        val colors = accessors.getJSONObject(attrs.getInt("COLOR_0"))
        assertEquals("VEC4", colors.getString("type"))
        assertEquals(5121, colors.getInt("componentType"))
        assertTrue(colors.getBoolean("normalized"))
        assertEquals(count, colors.getInt("count"))
        val view = doc.getJSONArray("bufferViews").getJSONObject(colors.getInt("bufferView"))
        val start = view.optInt("byteOffset") + colors.optInt("byteOffset")
        val stride = view.optInt("byteStride", 4)
        repeat(count) { assertEquals(255, binary.get(start + it*stride + 3).toInt() and 255) }
    }

    private fun checkLining(doc: JSONObject, binary: ByteBuffer) {
        val nodes = doc.getJSONArray("nodes")
        val lining = (0 until nodes.length()).map { nodes.getJSONObject(it) }
            .single { it.optString("name") == "Lining" }
        val palette = doc.getJSONArray("skins").getJSONObject(lining.getInt("skin")).getJSONArray("joints")
        val mesh = doc.getJSONArray("meshes").getJSONObject(lining.getInt("mesh"))
        val cloth = mesh.getJSONArray("primitives").getJSONObject(0)
        val fabric = doc.getJSONArray("materials").getJSONObject(cloth.getInt("material"))
        assertTrue(fabric.getBoolean("doubleSided"))
        assertEquals("OPAQUE", fabric.optString("alphaMode", "OPAQUE"))

        val attributes = cloth.getJSONObject("attributes")
        fun accessor(key: String) = doc.getJSONArray("accessors").getJSONObject(attributes.getInt(key))
        val count = accessor("POSITION").getInt("count")
        fun packed(key: String, component: Int): ByteBuffer {
            val a = accessor(key)
            assertEquals("VEC4", a.getString("type"))
            assertEquals(component, a.getInt("componentType"))
            assertEquals(count, a.getInt("count"))
            val view = doc.getJSONArray("bufferViews").getJSONObject(a.getInt("bufferView"))
            assertFalse(view.has("byteStride"))
            val data = binary.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            data.position(view.optInt("byteOffset") + a.optInt("byteOffset"))
            return data
        }
        val joints = packed("JOINTS_0", 5123)
        val weights = packed("WEIGHTS_0", 5126)
        val active = mutableSetOf<Int>()
        repeat(count) {
            var total = 0f
            repeat(4) {
                val joint = palette.getInt(joints.short.toInt() and 0xffff)
                val weight = weights.float
                assertTrue(weight in 0f..1f)
                if (weight > 0f) active.add(joint)
                total += weight
            }
            assertEquals(1f, total, 1e-5f)
        }
        // The centre follows the pelvis, the rim follows all eight skirt chains.
        assertTrue(8 in active)
        for (chain in listOf(162, 167, 172, 177, 182, 187, 192, 213)) {
            assertTrue("Missing skirt chain $chain", active.any { it in chain..chain+3 })
        }
    }

    private fun duration(doc: JSONObject, binary: ByteBuffer, clip: JSONObject): Float {
        val channels = clip.getJSONArray("channels")
        val samplers = clip.getJSONArray("samplers")
        val timelines = (0 until channels.length()).map {
            samplers.getJSONObject(channels.getJSONObject(it).getInt("sampler")).getInt("input")
        }.distinct()
        return timelines.maxOf { input ->
            val accessor = doc.getJSONArray("accessors").getJSONObject(input)
            assertEquals("SCALAR", accessor.getString("type"))
            assertEquals(5126, accessor.getInt("componentType"))
            val view = doc.getJSONArray("bufferViews").getJSONObject(accessor.getInt("bufferView"))
            val start = view.optInt("byteOffset") + accessor.optInt("byteOffset")
            val last = start + (accessor.getInt("count") - 1) * view.optInt("byteStride", 4)
            binary.getFloat(last)
        }
    }
}
