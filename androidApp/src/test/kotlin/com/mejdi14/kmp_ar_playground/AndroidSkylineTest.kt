package com.mejdi14.kmp_ar_playground

import com.google.ar.core.Pose
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.hypot
import kotlin.test.*
import kotlinx.serialization.json.*

class AndroidSkylineTest {
    @Test
    fun imageFallbackRemembersTheGlassOverride() {
        val state = AndroidNightSphereState()
        assertFalse(state.snapshot.value.depthSupported)
        assertFalse(state.snapshot.value.automaticOcclusion)
        state.setDepthSupported(true)
        assertEquals(false, state.snapshot.value.automaticOcclusion)
        state.setAutomaticOcclusion(true)
        assertEquals(true, state.snapshot.value.automaticOcclusion)
        state.setDepthSupported(false)
        assertFalse(state.snapshot.value.depthSupported)
        assertTrue(state.snapshot.value.automaticOcclusion)
        state.setAutomaticOcclusion(false)
        assertEquals(false, state.snapshot.value.automaticOcclusion)
        state.setDepthSupported(true)
        assertEquals(false, state.snapshot.value.automaticOcclusion)
    }

    @Test
    fun rendersBetweenCameraCapturesWithoutAddingScanEvidence() {
        for ((refresh, expected) in listOf(60 to 60, 90 to 45, 120 to 60)) {
            val cadence = DisplayCadence()
            val clock = FrameClock()
            var draws = 0
            var captures = 0
            for (i in 0 until refresh) {
                val now = 1_000_000_000L + i * 1_000_000_000L / refresh
                if (!cadence.due(now)) continue
                assertTrue(clock.accept(1L + i * 30 / refresh, now))
                if (clock.fresh) captures++
                draws++
            }
            assertEquals(expected, draws)
            assertEquals(30, captures)
            assertFalse(clock.accept(30, clock.receivedNs + FRAME_TIMEOUT_NS + 1))
            assertFalse(clock.fresh)
        }
    }

    @Test
    fun repeatedImageExpiresAndResumeNeedsNewTimestamp() {
        val time = FrameClock()
        assertFalse(time.accept(0, 1))
        assertTrue(time.accept(2000, 2))
        assertEquals(0f, time.visibility(true))
        assertFalse(time.accept(1999, 3))
        assertTrue(time.accept(2000, 4))
        assertEquals(2L, time.receivedNs)
        assertFalse(time.accept(2000, FRAME_TIMEOUT_NS + 3))
        time.invalidate()
        assertFalse(time.accept(2000, FRAME_TIMEOUT_NS + 4))
        assertTrue(time.accept(2010, 300_000_000))
        assertTrue(time.accept(2020, 410_000_000))
        assertEquals(0f, time.visibility(true))
        assertTrue(time.accept(2030, 520_000_000))
        assertEquals(0.5f, time.visibility(true))
        assertEquals(0f, time.visibility(false))
        assertEquals(0f, time.visibility(true))
    }

    @Test
    fun refreshedAnchorAndCameraRemainInOneLocalFrame() {
        val scene = AndroidSkyline()
        val portrait = ArViewport(1, 1080, 1920)
        scene.projection[0] = 2f
        scene.projection[5] = 1.125f
        scene.projection[11] = -1f
        val eye = Pose.makeTranslation(0.3f, 0f, 0f)
        val delta = Pose.makeTranslation(-4f, 2f, 6f).compose(Pose.makeRotation(0f, 0.6f, 0f, 0.8f))
        val a = scene.calibrate(eye, Pose.IDENTITY, portrait)!!
        val b = scene.calibrate(delta.compose(eye), delta, portrait)!!
        val edge = a.pointAt(1079.0, 1919.0, 500.0)!!
        assertEquals(1079.0, b.project(edge)!!.xPixels, 0.001)
        assertEquals(1919.0, b.project(edge)!!.yPixels, 0.001)
        assertNull(scene.calibrate(Pose.makeRotation(1f, 1f, 1f, 1f), delta, portrait))
        assertNull(scene.calibrate(eye, Pose.makeTranslation(Float.NaN, 0f, 0f), portrait))
        scene.projection[8] = Float.NaN
        assertNull(scene.calibrate(eye, delta, portrait))
    }

    @Test
    fun replayAndExportProductionInputs() {
        val fixture = File("../fixtures/skyline-replay.json").readText()
        val replay = Json.parseToJsonElement(fixture).jsonObject
        fun number(key: String) = replay.getValue(key).jsonPrimitive.float
        fun JsonObject.vector(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
        val w = number("width")
        val h = number("height")
        val viewport = ArViewport(0, w.toInt(), h.toInt())
        val scene = AndroidSkyline()
        with(scene.projection) {
            this[0] = 2 * number("fx") / w
            this[5] = 2 * number("fy") / h
            this[8] = 1 - 2 * number("cx") / w
            this[9] = 2 * number("cy") / h - 1
            this[10] = (FAR_METERS + NEAR_METERS) / (NEAR_METERS - FAR_METERS)
            this[11] = -1f
            this[14] = 2 * FAR_METERS * NEAR_METERS / (NEAR_METERS - FAR_METERS)
        }
        val out = File(System.getProperty("skyline.replayDir") ?: "build/skyline-replay").apply { mkdirs() }
        fun floats(name: String, data: FloatArray) {
            val buffer = ByteBuffer.allocate(data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            buffer.asFloatBuffer().put(data)
            out.resolve(name).writeBytes(buffer.array())
        }
        val mesh = SphereMesh()
        floats("points", mesh.points)
        val indices = ByteBuffer.allocate(mesh.indices.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        indices.asShortBuffer().put(mesh.indices)
        out.resolve("indices").writeBytes(indices.array())
        out.resolve("camera.vert").writeText(SkylineShaders.CAMERA_VERTEX)
        out.resolve("camera.frag").writeText(SkylineShaders.CAMERA_FRAGMENT)
        out.resolve("sphere.vert").writeText(SkylineShaders.SPHERE_VERTEX)
        val displays = File(checkNotNull(System.getProperty("skyline.shaders")), "Displays.h")
        out.resolve("sphere.frag").writeText(NightShaders.sphere(displays.readText()))
        val state = AndroidNightSphereState()
        var peak = 0.0
        var model: FloatArray? = null
        for (frame in replay.getValue("frames").jsonArray.map { it.jsonObject }) {
            val name = frame.getValue("name").jsonPrimitive.content
            val pose = Pose(frame.vector("position"), frame.vector("xyzw"))
            val camera = scene.calibrate(pose, Pose.IDENTITY, viewport)!!
            val now = (frame.getValue("seconds").jsonPrimitive.double * 1e9).toLong()
            if (name == "lock") {
                val tap = replay.vector("tap")
                state.trackedFrame(0, viewport, now)
                state.update { beginAiming() }
                state.submit(0, SubmittedCamera(camera, viewport, now, state.snapshot.value.alignmentRevision))
                // The replay compares fixed synthetic geometry, not where the app lets people place.
                val fixture = camera.place(tap[0].toDouble(), tap[1].toDouble(), PlacementParameters.DEFAULT)!!
                assertTrue(state.update { place(fixture) })
                assertTrue(state.update { lock() })
            }
            val placement = state.trackedFrame(0, viewport, now)!!.placement!!
            assertEquals(InteractionMode.LOCKED, state.snapshot.value.mode)
            assertEquals(number("diameterMeters"), placement.parameters.diameterMeters.toFloat())
            assertEquals(number("distanceMeters"), placement.parameters.distanceMeters.toFloat())
            scene.position(placement)
            if (model == null) model = scene.model.copyOf()
            assertContentEquals(model, scene.model)
            floats("$name.clip", scene.clip)
            floats("$name.view", scene.view)
            floats("model", scene.model)
            val center = camera.projectSphere(placement)?.center
            val clip = scene.clip
            if (frame["center"] == JsonNull) {
                assertNull(center)
                assertTrue(clip[15] < 0f)
            } else {
                val (x, y) = frame.vector("center")
                assertNotNull(center)
                assertTrue(clip[15] > 0f)
                val u = (1 + clip[12] / clip[15]) * w / 2
                val v = (1 - clip[13] / clip[15]) * h / 2
                peak = maxOf(peak, hypot((x - u).toDouble(), (y - v).toDouble()), hypot(x - center.xPixels, y - center.yPixels))
                assertTrue(peak <= 1, "$name center error $peak")
            }
        }
        out.resolve("center-error").writeText(peak.toString())
    }
}
