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
    fun nightMeterTracksCaptureTimeAndRejectsBadEstimates() {
        val meter = StreetNightMeter()
        meter.update(1, Float.NaN, 0)
        assertEquals(.25f, meter.night)
        meter.update(2, .1f, 0)
        assertEquals(1f, meter.night)
        meter.update(200_000_002, .65f, 0)
        val dusk = meter.night
        assertTrue(dusk > 0f && dusk < 1f)
        meter.update(200_000_002, 1f, 0)
        meter.update(100_000_001, 1f, 0)
        meter.update(250_000_002, Float.POSITIVE_INFINITY, 0)
        meter.update(300_000_002, -1f, 0)
        assertEquals(dusk, meter.night)
        meter.update(1_000_000_002, .65f, 0)
        assertEquals(0f, meter.night)
        meter.update(1_000_000_003, .1f, 1)
        assertEquals(1f, meter.night)
        meter.reset()
        assertEquals(.25f, meter.night)
    }

    @Test
    fun streetLightFollowsPowerAndOnlyReachesSphereScenes() {
        val initial = state.snapshot.value
        scene.prepare(initial, 0.0, 1f, 1f)
        assertEquals(0f, scene.streetPower)
        scene.prepare(initial, .24, 1f, 1f)
        assertEquals(.325f, scene.streetPower, 1e-5f)
        scene.prepare(initial, .7, 1f, 1f)
        assertEquals(1f, scene.streetNight) // both surfaces marked, no surveyed walls
        assertEquals(.65f, scene.streetPower)
        val figures = listOf(SkylineModel.UNIT01, SkylineModel.SHINJI).map { model ->
            val only = AndroidNightSphereState(model)
            only.update {
                updateTracking(TrackingStatus.TRACKING)
                beginAiming()
                place(tap(960.0, 540.0))
                lock()
            }
            only.snapshot.value
        }
        for (figure in figures) {
            scene.prepare(figure, .7, 1f, 1f)
            assertEquals(0f, scene.streetNight)
            assertEquals(0f, scene.streetPower)
            assertEquals(0f, scene.uniforms[31])
        }
        state.update { setRecipient(SpillSurface.PAVEMENT, null) }
        val ground = state.snapshot.value
        scene.prepare(ground, .7, 1f, .8f)
        assertEquals(.8f, scene.streetNight)
        assertEquals(.65f, scene.streetPower)
        assertTrue(scene.footprint.inverse.any { it != 0f })
        val off = NightSphereSettings.create(.35, 0.0, false)!!
        for (snapshot in figures + listOf(ground.copy(settings = off), ground.copy(streetLight = null))) {
            scene.prepare(snapshot, .7, 1f, 1f)
            assertEquals(0f, scene.streetNight)
            assertEquals(0f, scene.streetPower)
            assertTrue(scene.footprint.inverse.all { it == 0f })
        }
        scene.prepare(ground, .7, 0f, 1f)
        assertEquals(0f, scene.streetNight)
        scene.prepare(ground, .7, 1f, 0f)
        assertEquals(0f, scene.streetNight)
        state.restart()
        scene.prepare(state.snapshot.value, 1.0, 1f, 1f)
        assertEquals(0f, scene.streetNight)
        assertEquals(0f, scene.streetPower)
    }

    @Test
    fun exportMarkedReflectionsAndCheckMaterialChanges() {
        val initial = state.snapshot.value
        assertEquals(PavementFinish.DRY, initial.pavementFinish)
        assertFalse(initial.glassWalls)
        for (glass in listOf(false, true)) for (finish in PavementFinish.entries) {
            assertTrue(state.update { setMaterials(finish, glass) })
            val edited = state.snapshot.value
            assertEquals(finish, edited.pavementFinish)
            assertEquals(glass, edited.glassWalls)
            assertEquals(initial.playbackRevision, edited.playbackRevision)
        }
        assertEquals(0f, initial.streetLight!![3])
        state.update {
            val center = WorldPoint.create(0.0, 0.0, -620.0)!!
            setRecipient(SpillSurface.FACADE, SpillRegion.create(origin, center, 7.0, 5.0))
            setRecipient(SpillSurface.PAVEMENT, SpillRegion.create(origin, tap(960.0, 702.0).center, 8.0, 4.0))
        }
        val marked = state.snapshot.value
        scene.prepare(marked, 0.0, 1f, 1f)
        scene.prepare(marked, .7, 1f, 1f)
        assertEquals(1f, scene.streetNight)
        assertContentEquals(floatArrayOf(0f, 0f, 0f, 6f), marked.streetLight!!.copyOf(4))
        out.mkdirs()
        floats("marked-light", marked.streetLight)
        floats("marked-wall", scene.wall.inverse + scene.wall.response)
        floats("marked-road", scene.road.inverse + scene.road.response)
        state.update { setRecipient(SpillSurface.FACADE, null) }
        scene.prepare(state.snapshot.value, .7, 1f, 1f)
        assertEquals(1f, scene.streetNight) // marked wet pavement alone
        assertEquals(PavementFinish.WET, state.snapshot.value.pavementFinish)
    }

    @Test
    fun streetUsesTranslatedEyeAndUnturnedFootprintAfterRealignment() {
        val selection = SpherePlacement(origin, WorldPoint.create(300.0, 0.0, -400.0)!!, PlacementParameters.DEFAULT)
        val previous = state.snapshot.value.streetLight
        state.update {
            setRecipient(SpillSurface.PAVEMENT, null)
            assertTrue(realign(selection))
        }
        val snapshot = state.snapshot.value
        assertNotSame(previous, snapshot.streetLight)
        val moved = Pose.makeTranslation(.3f, .1f, 0f)
            .compose(Pose.makeRotation(0f, -.31622777f, 0f, .9486833f))
            .compose(Pose.makeRotation(0f, 0f, .14106736f, .99f))
        val camera = assertNotNull(scene.calibrate(moved, Pose.IDENTITY, ArViewport(0, 1920, 1080)))
        scene.prepare(snapshot, 0.0, 1f, 1f)
        // Local right is (.8, 0, .6) and front is (-.6, 0, .8). Project a fixed street point.
        val foot = WorldPoint.create(362.4, -80 * SphereProfile.CENTER_ABOVE_GROUND, -283.2)!!
        val pixel = assertNotNull(camera.project(foot))
        assertTrue(pixel.inViewport)
        val x = pixel.xPixels / 960 - 1
        val y = 1 - pixel.yPixels / 540
        val inverse = scene.footprint.inverse
        fun component(i: Int) = x * inverse[i] + y * inverse[i + 3] + inverse[i + 6]
        for (t in listOf(.7, 19.0, 28.0)) {
            scene.prepare(snapshot, t, 1f, 1f)
            assertEquals(.24f / 80, scene.uniforms[0], 1e-6f)
            assertEquals(.1f / 80, scene.uniforms[1], 1e-6f)
            assertEquals((500f - .18f) / 80, scene.uniforms[2], 1e-6f)
            assertEquals(1 / pixel.depthMeters, component(2), 1e-8)
            assertEquals(1.5, component(0) / component(2), 1e-5)
            assertEquals(.7, component(1) / component(2), 1e-5)
        }
    }

    @Test
    fun exportStreetReceiversAndCheckEdits() {
        state.update {
            setRecipient(SpillSurface.PAVEMENT, null)
            setRecipient(SpillSurface.FACADE, null)
        }
        // A saved survey with one 320 m wide wall 120 m behind the center.
        val base = SkylinePresetCodec.encode(state.update { capturePreset()!! })
        val wall = """{"ax":-160,"az":-620,"bx":160,"bz":-620,"bottom":-33.488,"height":113.488}"""
        val preset = assertNotNull(SkylinePresetCodec.decode(base.dropLast(1) + ""","walls":[$wall]}"""))
        assertTrue(state.update { restorePreset(preset, tap(960.0, 540.0)) })
        val snapshot = state.snapshot.value
        val street = assertNotNull(snapshot.streetLight)
        assertEquals(68, street.size)
        assertContentEquals(floatArrayOf(1f, 1f, 1f, 0f, -2f, -1.5f, 2f, -1.5f), street.copyOf(8))
        scene.prepare(snapshot, 0.0, 1f, 1f)
        scene.prepare(snapshot, .7, 1f, 1f)
        assertEquals(1f, scene.streetNight)
        assertEquals(0f, scene.uniforms[31]) // no manual patches
        assertTrue(scene.footprint.inverse.any { it != 0f })
        out.mkdirs()
        floats("street-light", street)
        floats("street-eye", scene.uniforms.copyOf(3) + scene.streetNight)
        floats("street-tint", scene.uniforms.copyOfRange(28, 32))
        floats("street-footprint", scene.footprint.inverse)

        assertTrue(state.update { beginAdjusting() })
        val resized = snapshot.placement!!.adjusted(PlacementParameters.create(500.0, 80.0, 0.0)!!)!!
        assertTrue(state.update { updatePlacement(resized) })
        assertEquals(-3f, state.snapshot.value.streetLight!![5])
        assertEquals(-1.5f, street[5])
        state.cancelEdit()
        assertContentEquals(street, state.snapshot.value.streetLight)
        assertTrue(state.update { markRecipient(SpillSurface.FACADE, tap(960.0, 540.0)) })
        assertContentEquals(floatArrayOf(1f, 1f, 0f), state.snapshot.value.streetLight!!.copyOf(3))
        state.update {
            setRecipient(SpillSurface.FACADE, null)
            markRecipient(SpillSurface.PAVEMENT, tap(960.0, 540.0))
        }
        assertContentEquals(floatArrayOf(0f, 1f, 1f), state.snapshot.value.streetLight!!.copyOf(3))
        scene.prepare(state.snapshot.value, 1.0, 1f, 1f)
        assertEquals(1f, scene.streetNight)
    }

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

    private val out = File(System.getProperty("skyline.replayDir") ?: "build/skyline-replay")

    private fun floats(name: String, data: FloatArray) {
        val buffer = ByteBuffer.allocate(data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().put(data)
        out.resolve(name).writeBytes(buffer.array())
    }

    @Test
    fun addingAndEditingFiguresKeepsTheSphereAndItsLighting() {
        render(1.0)
        val before = state.snapshot.value
        val clip = scene.clip.copyOf()
        val preset = assertNotNull(state.update { capturePreset() })
        val unit = SpherePlacement(origin, WorldPoint.create(300.0, 0.0, -400.0)!!, PlacementParameters.DEFAULT)
        assertTrue(state.selectModel(SkylineModel.UNIT01))
        assertEquals(InteractionMode.AIMING, state.snapshot.value.mode)
        assertNull(state.snapshot.value.placement)
        assertSame(before.sphere, state.snapshot.value.sphere)
        assertFalse(state.update { restorePreset(preset, unit) })
        assertTrue(state.update { place(unit) && lock() })
        assertEquals(2, state.snapshot.value.modelCount)
        assertNull(state.update { capturePreset() })
        assertFalse(state.update { restorePreset(preset, unit) })
        assertFalse(state.align())
        render(2.0)
        assertSame(before.streetLight, state.snapshot.value.streetLight)
        assertContentEquals(clip, scene.clip)
        assertTrue(scene.uniforms[24] > 0f)
        assertTrue(scene.uniforms[31] > 0f)

        assertTrue(state.selectModel(SkylineModel.SPHERE))
        assertSame(before.sphere, state.snapshot.value.placement)
        assertTrue(state.selectModel(SkylineModel.UNIT01))
        assertTrue(state.update { beginAdjusting() && updatePlacement(tap(960.0, 540.0)) })
        assertSame(before.sphere, state.snapshot.value.sphere)
        state.cancelEdit()
        assertSame(unit, state.snapshot.value.placement)
        assertTrue(state.selectModel(SkylineModel.SHINJI))
        assertTrue(state.update { place(tap(960.0, 540.0)) })
        state.rejectModel(SkylineModel.SHINJI)
        assertEquals(SkylineModel.UNIT01, state.snapshot.value.model)
        assertEquals(2, state.snapshot.value.modelCount)
        assertTrue(state.selectModel(SkylineModel.SPHERE))
        assertTrue(state.removeSelectedModel(SkylineModel.SPHERE))
        assertSame(unit, state.snapshot.value.placement)
        assertNull(state.snapshot.value.streetLight)
        render(3.0)
        assertEquals(0f, scene.uniforms[24])
        assertEquals(0f, scene.uniforms[31])
        state.resetWorld()
        assertEquals(0, state.snapshot.value.modelCount)
    }

    @Test
    fun packagedFiguresUseSupportedMeshesAndMaps() {
        val shinji = FigureAsset(File(requireNotNull(System.getProperty("skyline.shinji"))).readBytes())
        assertEquals(137342, shinji.parts.sumOf { it.count } / 3)
        assertEquals(setOf(5123, 5125), shinji.parts.map { it.type }.toSet())
        assertEquals(.9621664f, shinji.height, .00001f)
        assertEquals(9, shinji.parts.size)
        // The chair has a nickel frame, brushed steel hardware and polished pivots.
        assertEquals(3, shinji.parts.count { it.finish[3] >= 0f && it.metallic > .8f })
        val unit = FigureAsset(File(requireNotNull(System.getProperty("skyline.unit"))).readBytes())
        assertEquals(1f, unit.height)
        for (asset in listOf(shinji, unit)) {
            assertEquals(3, asset.maps.size)
            assertEquals(1, asset.parts.count { it.finish[3] < 0f })
            for (part in asset.parts) {
                val indexWidth = if (part.type == 5123) 2 else 4
                assertTrue(part.indices + part.count * indexWidth <= asset.geometry.limit())
            }
        }
        out.mkdirs()
        out.resolve("figure.vert").writeText(FigureShaders.VERTEX)
        out.resolve("figure.frag").writeText(FigureShaders.FRAGMENT)
    }

    @Test
    fun exportArtworkLoops() {
        out.mkdirs()
        state.update { style = NightSphereStyle.BLUE_CHARACTER }
        render(0.0)
        for (time in listOf(.7, 1.55, 9.5)) {
            render(time)
            floats("show-character-$time", scene.uniforms + scene.face)
        }
        val styles = NightSphereStyle.entries.filter { it.effectId != 0 }
        out.resolve("artwork").writeText(styles.joinToString("\n") { it.effectId.toString() })
        out.resolve("globe-maps").writeText(styles.mapNotNull { style ->
            style.globeMap?.let { "${style.effectId} $it" }
        }.joinToString("\n"))
        for (style in styles) {
            state.update { this.style = style }
            render(0.0)
            for (time in listOf(1.0, 4.0)) {
                render(time)
                assertEquals(style.effectId.toFloat(), scene.uniforms[7])
                assertEquals(scene.animation.effectPhase, scene.uniforms[15])
                floats("show-art-${style.effectId}-$time", scene.uniforms + scene.face)
            }
        }
    }

    @Test
    fun exportMeshComparison() {
        out.mkdirs()
        for (distance in listOf(600, 240)) {
            val parameters = PlacementParameters.create(distance.toDouble(), 160.0, 0.0)!!
            val snapshot = state.snapshot.value.copy(
                placement = tap(960.0, 540.0).adjusted(parameters)!!, facade = null, pavement = null,
            )
            val view = AndroidSkyline()
            scene.projection.copyInto(view.projection)
            view.calibrate(Pose.IDENTITY, Pose.IDENTITY, ArViewport(0, 1920, 1080))
            for (time in listOf(0.0, 0.7, 19.0, 60.0)) {
                view.prepare(snapshot, time, 1f)
                floats("show-mesh-$distance-$time", view.uniforms + view.face)
            }
            floats("mesh-$distance.clip", view.clip)
        }
    }

    @Test
    fun importedSphereMatchesPlacementProfile() {
        val mesh = SphereMesh.decode(File(checkNotNull(System.getProperty("skyline.sphere"))).readBytes())
        val vertices = mesh.points.toList().chunked(4)
        assertTrue(mesh.indices.size < SphereMesh().indices.size)
        assertEquals(0, mesh.indices.size % 3)
        for (axis in 0..2) {
            assertEquals(1f, vertices.maxOf { it[axis] }, 1e-5f)
            val low = if (axis == 1) SphereMesh.CUT - SphereMesh.BASE_HEIGHT else -1f
            assertEquals(low, vertices.minOf { it[axis] }, 1e-5f)
        }
        assertEquals(setOf(-1f, 1f), vertices.map { it[3] }.toSet())
        for (triangle in mesh.indices.toList().chunked(3)) {
            val tags = triangle.map { vertices[it.toInt() and 65535][3] }
            assertTrue(tags.all { it == tags.first() })
        }
    }

    @Test
    fun packedMeshRoundTrip() {
        out.mkdirs()
        val mesh = SphereMesh()
        val packed = ByteBuffer.allocate(12 + mesh.points.size * 4 + mesh.indices.size * 2)
            .order(ByteOrder.LITTLE_ENDIAN)
        packed.put("SPH1".toByteArray()).putInt(mesh.points.size / 4).putInt(mesh.indices.size)
        mesh.points.forEach { packed.putFloat(it) }
        mesh.indices.forEach { packed.putShort(it) }
        val bytes = packed.array()
        val decoded = SphereMesh.decode(bytes)
        assertContentEquals(mesh.points, decoded.points)
        assertContentEquals(mesh.indices, decoded.indices)
        out.resolve("baseline.bin").writeBytes(bytes)
        assertFailsWith<IllegalArgumentException> { SphereMesh.decode(bytes.copyOf(bytes.size - 2)) }
        packed.putShort(bytes.size - 2, -1)
        assertFailsWith<IllegalArgumentException> { SphereMesh.decode(bytes) }
    }

    @Test
    fun exportOpticalChecksInputs() {
        out.mkdirs()
        out.resolve("reduce.vert").writeText(NightShaders.QUAD)
        out.resolve("reduce.frag").writeText(NightShaders.REDUCE)
        out.resolve("composite.vert").writeText(NightShaders.QUAD)
        val shaders = File(checkNotNull(System.getProperty("skyline.shaders")))
        out.resolve("show-map.vert").writeText(NightShaders.QUAD)
        out.resolve("show-map.frag").writeText(NightShaders.showMap(shaders.resolve("Displays.h").readText()))
        out.resolve("composite.frag").writeText(NightShaders.composite(
            shaders.resolve("Scan.h").readText(), shaders.resolve("StreetLight.h").readText(),
        ))
        out.resolve("blueprint.vert").writeText(BlueprintShaders.VERTEX)
        out.resolve("blueprint.frag").writeText(BlueprintShaders.FRAGMENT)
        out.resolve("roof.vert").writeText(NightShaders.ROOF_VERTEX)
        out.resolve("roof.frag").writeText(NightShaders.ROOF)
        out.resolve("foreground.vert").writeText(NightShaders.QUAD)
        out.resolve("foreground.frag").writeText(NightShaders.FOREGROUND)
        out.resolve("ordering.vert").writeText(SkylineShaders.SPHERE_VERTEX)
        out.resolve("ordering.frag").writeText(NightShaders.FOREGROUND)
        out.resolve("diagnostic.vert").writeText(NightShaders.QUAD)
        out.resolve("diagnostic.frag").writeText(NightShaders.DIAGNOSTIC)
        floats("seeds", formSeeds())
        val camera = scene.calibrate(Pose.IDENTITY, Pose.IDENTITY, ArViewport(0, 1920, 1080))!!
        val times = listOf(
            0.0, 0.7, 1.26, 1.55, 3.4, 4.77, 9.5, 11.0, 11.9, 13.5, 18.1, 19.0, 25.0,
            26.75, 28.0, 29.5, 31.0, 35.0, 39.0, 43.0, 50.0, 54.0, 56.5, 59.0, 59.99, 60.0, 60.7,
        )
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
            setRecipient(SpillSurface.PAVEMENT, SpillRegion.create(origin, tap(960.0, 648.0).center, 24.0, 6.0))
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
