package com.mejdi14.kmp_ar_playground

import com.google.ar.core.Pose
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.*

class AndroidMaterialTest {
    private val scene = AndroidSkyline()
    private val state = AndroidNightSphereState()
    private val origin = WorldPoint.create(0.0, 0.0, 0.0)!!
    private fun tap(x: Double, y: Double) = SpherePlacement(
        origin, WorldPoint.create((x - 960) / 2.4, (540 - y) / 2.4, -500.0)!!, PlacementParameters.DEFAULT,
    )

    init {
        scene.projection.apply {
            this[0] = 2400f / 1920
            this[5] = 2400f / 1080
            this[10] = (FAR_METERS + NEAR_METERS) / (NEAR_METERS - FAR_METERS)
            this[11] = -1f
            this[14] = 2 * FAR_METERS * NEAR_METERS / (NEAR_METERS - FAR_METERS)
        }
        assertNotNull(scene.calibrate(Pose.IDENTITY, Pose.IDENTITY, ArViewport(0, 1920, 1080)))
        state.update {
            updateTracking(TrackingStatus.TRACKING)
            beginAiming()
            place(tap(960.0, 540.0))
            lock()
            style = NightSphereStyle.LIGHT_SHOW
            settings = NightSphereSettings.create(.35, .65, false)!!
            setRecipient(SpillSurface.FACADE, SpillRegion.create(origin, tap(620.0, 600.0).center, 13.0, 6.0))
            setRecipient(SpillSurface.PAVEMENT, SpillRegion.create(origin, tap(960.0, 820.0).center, 23.0, 6.0))
        }
    }

    private fun render(t: Double) = scene.prepare(state.snapshot.value, t, 1f)

    @Test
    fun frameCoherentPauseInterruptionRestartAndReducedMotion() {
        render(1.0)
        render(29.0)
        assertEquals(1f, scene.animation.streaks)
        state.setPaused(true)
        render(33.0)
        scene.animation.pause()
        render(52.0)
        assertEquals(28.0, scene.animation.elapsedSeconds)
        state.setPaused(false)
        render(55.0)
        render(56.0)
        assertEquals(29.0, scene.animation.elapsedSeconds)
        scene.animation.pause()
        render(67.0)
        assertEquals(29.0, scene.animation.elapsedSeconds)
        state.reduceMotion(true)
        render(67.0)
        assertEquals(0f, scene.animation.streaks)
        state.restart()
        render(71.0)
        assertEquals(0f, scene.animation.emission)
        state.guides(roof = true, selected = 1)
        state.update { setRoofline(roofline.marked(0, tap(720.0, 620.0))!!) }
        assertTrue(state.snapshot.value.canUndoRoofline && state.snapshot.value.roofGuide)
        state.update { undoRoofline() }
        assertEquals(0, state.snapshot.value.roofline.count)
        state.guides(spill = SpillSurface.FACADE)
        render(72.0)
        assertEquals(1f, scene.wall.response[3])
        assertEquals(0f, scene.road.response[3])
    }

    @Test
    fun exportOpticalChecksInputs() {
        val out = File(System.getProperty("skyline.replayDir") ?: "build/skyline-replay").apply { mkdirs() }
        fun floats(name: String, data: FloatArray) {
            val buffer = ByteBuffer.allocate(data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            buffer.asFloatBuffer().put(data)
            out.resolve(name).writeBytes(buffer.array())
        }
        out.resolve("reduce.vert").writeText(NightShaders.QUAD)
        out.resolve("reduce.frag").writeText(NightShaders.REDUCE)
        out.resolve("composite.vert").writeText(NightShaders.QUAD)
        out.resolve("composite.frag").writeText(NightShaders.composite(File(System.getProperty("skyline.scanShader")).readText()))
        out.resolve("roof.vert").writeText(NightShaders.ROOF_VERTEX)
        out.resolve("roof.frag").writeText(NightShaders.ROOF)
        floats("seeds", formSeeds())
        val camera = scene.calibrate(Pose.IDENTITY, Pose.IDENTITY, ArViewport(0, 1920, 1080))!!
        val scan = SkylineScan()
        val image = ByteArray(160 * 160) { if (it / 160 < 90) 5 else if (it % 7 < 3) 120 else 48 }
        fun step(seconds: Double) = scan.advance(camera, seconds, false, image)
        step(0.0)
        floats("scan-wave", step(2.1).uniforms)
        step(4.6)
        val sites = step(5.7)
        floats("scan-sites", sites.uniforms)
        val chosen = scan.choose(sites, sites.uniforms[12].toDouble(), sites.uniforms[13].toDouble(), 6.0)!!
        floats("scan-grow", step(7.3).uniforms)
        floats("scan-reveal", step(8.5).uniforms)
        val view = AndroidSkyline()
        scene.projection.copyInto(view.projection)
        view.calibrate(Pose.IDENTITY, Pose.IDENTITY, ArViewport(0, 1920, 1080))
        val picked = state.snapshot.value.copy(placement = chosen, style = NightSphereStyle.BLUE_CHARACTER,
            facade = null, pavement = null)
        view.prepare(picked, 0.0, 1f)
        view.prepare(picked, .7, 1f)
        floats("scan.clip", view.clip)
        floats("show-picked", view.uniforms + view.face)
        val times = listOf(0.0, 0.7, 1.55, 3.4, 9.5, 11.0, 13.5, 19.0, 25.0, 26.75, 28.0, 29.5,
            31.0, 35.0, 39.0, 43.0, 50.0, 54.0, 56.5, 59.0, 59.99, 60.0, 60.7)
        out.resolve("samples").writeText(times.joinToString("\n") { "show-$it" })
        for (t in times) {
            render(t)
            floats("show-$t", scene.uniforms + scene.face)
        }
        floats("wall", scene.wall.inverse + scene.wall.response)
        floats("footprint", scene.footprint.inverse)
        floats("road", scene.road.inverse + scene.road.response)
        floats("optical.clip", scene.clip)
        floats("roof.clip", scene.viewProjection)
        state.update {
            setRecipient(SpillSurface.PAVEMENT, SpillRegion.create(origin, tap(960.0, 682.0).center, 24.0, 6.0))
        }
        render(60.7)
        floats("driveway", scene.road.inverse + scene.road.response)
        for (y in listOf(600.5, 330.0)) {
            state.update {
                val line = Roofline.EMPTY.adjusted(50.0)!!.marked(0, tap(-200.0, y))!!
                assertTrue(setRoofline(line.marked(1, tap(2150.0, y))!!))
            }
            render(60.7)
            floats("roof-$y", scene.corners.copyOf(8))
        }
    }
}
