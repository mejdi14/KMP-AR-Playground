package com.mejdi14.kmp_ar_playground

import kotlin.math.hypot
import kotlin.test.*

class StreetLightTest {
    private val origin = WorldPoint.create(0.0, 0.0, 0.0)!!
    private val tap = SpherePlacement(origin, WorldPoint.create(0.0, 0.0, -500.0)!!, PlacementParameters.DEFAULT)

    private fun scan() = BlueprintScan().apply {
        advance(Street.camera(0.0), 0.0, false)
        accept(SiteSurveyTest.town)
        correctFloor(20)
    }

    private fun aiming() = NightSphereExperience().apply {
        updateTracking(TrackingStatus.TRACKING)
        assertTrue(beginAiming())
    }

    @Test
    fun finishesRequireLockAndTravelWithThePreset() {
        val scene = aiming()
        assertFalse(scene.setMaterials(PavementFinish.WET, true))
        scene.useSurvey(scan())
        assertTrue(scene.place(tap) && scene.lock())
        val original = assertNotNull(scene.streetLight)
        val old = SkylinePresetCodec.encode(scene.capturePreset()!!)
        assertFalse("\"finish\"" in old || "\"glass\"" in old)
        for (finish in PavementFinish.entries) for (glass in listOf(false, true)) {
            assertTrue(scene.setMaterials(finish, glass))
            val packed = assertNotNull(scene.streetLight)
            assertEquals(finish.ordinal.toFloat() + if (glass) 4f else 0f, packed[3])
            assertContentEquals(original.copyOfRange(4, 68), packed.copyOfRange(4, 68))
            val saved = SkylinePresetCodec.encode(scene.capturePreset()!!)
            val other = aiming()
            assertTrue(other.restorePreset(SkylinePresetCodec.decode(saved)!!, tap))
            assertContentEquals(packed, other.streetLight)
            assertTrue(other.realign(tap))
            assertContentEquals(packed, other.streetLight)
            assertTrue(other.restorePreset(SkylinePresetCodec.decode(old)!!, tap))
            assertContentEquals(original, other.streetLight)
        }
        assertEquals(0f, original[3])
        val wet = SkylinePresetCodec.encode(scene.capturePreset()!!)
        assertNull(SkylinePresetCodec.decode(wet.replace("WET", "ICE")))
        assertTrue(scene.beginReset() && scene.finishReset())
        scene.updateTracking(TrackingStatus.TRACKING)
        assertTrue(scene.beginAiming() && scene.place(tap))
        assertEquals(0f, scene.streetLight!![3])
    }

    @Test
    fun markedGlassPlaneKeepsAnUprightWorldNormalAndDoesNotReplaceWallHeights() {
        val scene = aiming()
        scene.useSurvey(scan())
        assertTrue(scene.place(tap) && scene.lock())
        val automatic = assertNotNull(scene.streetLight)
        val patch = tap.copy(center = WorldPoint.create(300.0, 0.0, -400.0)!!)
        assertTrue(scene.markRecipient(SpillSurface.FACADE, patch))
        assertTrue(scene.setMaterials(PavementFinish.DAMP, true))
        val data = assertNotNull(scene.streetLight)
        assertContentEquals(floatArrayOf(1f, 2f, 0f, 5f), data.copyOf(4))
        assertEquals(3.75f, data[10])
        assertEquals(1.25f, data[11])
        // The marked center reflects the initial viewing ray toward the sphere.
        val dot = .6 * data[18] - .8 * data[19]
        assertEquals(-3.0 / kotlin.math.sqrt(10.0), .6 - 2 * dot * data[18], .0001)
        assertEquals(-1.0 / kotlin.math.sqrt(10.0), -.8 - 2 * dot * data[19], .0001)
        for (i in listOf(8, 9, 16, 17)) assertEquals(automatic[i], data[i])
        assertTrue(scene.beginAdjusting())
        assertTrue(scene.updatePlacement(tap.adjusted(PlacementParameters.create(500.0, 80.0, 0.0)!!)!!))
        assertEquals(7.5f, scene.streetLight!![10])
        assertTrue(scene.cancel())
        assertContentEquals(data, scene.streetLight)
        val turn = tap.copy(center = WorldPoint.create(500.0, 0.0, 0.0)!!)
        assertTrue(scene.realign(turn))
        for (i in data.indices) assertEquals(data[i], scene.streetLight!![i], .0001f)
        assertTrue(scene.beginAdjusting())
        assertTrue(scene.updatePlacement(turn.adjusted(PlacementParameters.create(380.0, 160.0, 0.0)!!)!!))
        assertTrue(scene.lock())
        val saved = SkylinePresetCodec.encode(scene.capturePreset()!!)
        val next = aiming()
        assertTrue(next.restorePreset(SkylinePresetCodec.decode(saved)!!, turn))
        for (i in 18..19) assertEquals(data[i], next.streetLight!![i], .0001f)
        assertNull(SkylinePresetCodec.decode(saved.replace(Regex("\"paneYaw\":[^,}]+"), "\"paneYaw\":4")))
        assertTrue(scene.setRecipient(SpillSurface.FACADE, null))
        assertEquals(0f, scene.streetLight!![18])
    }

    @Test
    fun scannedWallsKeepTheirScaleAndFollowPlacementEdits() {
        val survey = scan()
        val spot = assertNotNull(tap.adjusted(PlacementParameters.onGround(500.0, 160.0)!!))
        val scene = aiming()
        assertTrue(scene.place(spot))
        scene.useSurvey(survey)
        assertTrue(scene.lock())
        val data = assertNotNull(scene.streetLight)
        assertEquals(68, data.size)
        assertContentEquals(floatArrayOf(1f, 2f, 1f, 0f), data.copyOf(4))
        val measured = SiteSurveyTest.town.measure(20)
        measured.walls.sortedByDescending { it.trace.score }.forEachIndexed { index, wall ->
            val at = 4 + 8 * index
            val width = hypot(data[at] - data[at + 2], data[at + 1] - data[at + 3])
            assertEquals(wall.width, width * 80.0, .0001)
            assertEquals(wall.height, (data[at + 5] - data[at + 4]) * 80.0, .0001)
            assertEquals(-measured.eye, data[at + 4] * 80.0 + spot.center.yMeters, .0001)
            assertEquals(wall.left.x, data[at] * 80.0, .0001)
            assertEquals(wall.left.z, data[at + 1] * 80.0 - 500.0, .0001)
        }
        assertTrue(scene.beginAdjusting())
        assertTrue(scene.updatePlacement(spot.adjusted(PlacementParameters.onGround(500.0, 320.0)!!)!!))
        assertEquals(data[5] / 2f, scene.streetLight!![5], .00001f)
        assertTrue(scene.cancel())
        assertContentEquals(data, scene.streetLight)
    }

    @Test
    fun manualRegionsOverrideOnlyTheirOwnSurfaceAndResetClearsTheSurvey() {
        val scene = aiming()
        scene.useSurvey(scan())
        assertNull(scene.streetLight)
        assertTrue(scene.place(tap))
        assertTrue(scene.lock())
        val automatic = assertNotNull(scene.streetLight)
        assertTrue(scene.markRecipient(SpillSurface.PAVEMENT, tap))
        assertContentEquals(floatArrayOf(0f, 2f, 1f, 0f), scene.streetLight!!.copyOf(4))
        assertTrue(scene.markRecipient(SpillSurface.FACADE, tap))
        assertContentEquals(floatArrayOf(0f, 2f, 0f, 0f), scene.streetLight!!.copyOf(4))
        assertTrue(scene.setRecipient(SpillSurface.PAVEMENT, null))
        assertContentEquals(floatArrayOf(1f, 2f, 0f, 0f), scene.streetLight!!.copyOf(4))
        assertTrue(scene.setRecipient(SpillSurface.FACADE, null))
        assertContentEquals(automatic, scene.streetLight)

        assertTrue(scene.beginReset())
        assertNull(scene.streetLight)
        assertTrue(scene.finishReset())
        scene.updateTracking(TrackingStatus.TRACKING)
        assertTrue(scene.beginAiming())
        assertTrue(scene.place(tap))
        assertContentEquals(floatArrayOf(1f, 0f, 0f, 0f), scene.streetLight!!.copyOf(4))
    }

    @Test
    fun nearbyFloorUsesOnlyThePoolAndOldPresetsRemainReadable() {
        val scene = aiming()
        scene.useSurvey(scan())
        assertTrue(scene.place(tap.adjusted(PlacementParameters.onGround(4.0, 1.2)!!)!!))
        assertTrue(scene.lock())
        assertContentEquals(floatArrayOf(1f, 0f, 0f, 0f), scene.streetLight!!.copyOf(4))
        val saved = SkylinePresetCodec.encode(scene.capturePreset()!!)
        assertFalse("\"walls\"" in saved)
        assertTrue(SkylinePresetCodec.decode(saved)!!.calibration.walls.isEmpty())
    }

    @Test
    fun presetKeepsWallsUprightAcrossNewOriginYawAndPitch() {
        val scene = aiming()
        scene.useSurvey(scan())
        assertTrue(scene.place(tap))
        assertTrue(scene.lock())
        val before = assertNotNull(scene.streetLight)
        val saved = SkylinePresetCodec.encode(scene.capturePreset()!!)
        val other = aiming()
        val turned = SpherePlacement(WorldPoint.create(3.0, 4.0, 5.0)!!,
            WorldPoint.create(483.0, -136.0, 5.0)!!, PlacementParameters.DEFAULT)
        assertTrue(other.restorePreset(SkylinePresetCodec.decode(saved)!!, turned))
        val after = assertNotNull(other.streetLight)
        for (i in before.indices) assertEquals(before[i], after[i], .00001f)
        assertEquals(2, other.calibration()!!.walls.size)
    }

    @Test
    fun rejectInvalidOrExcessWallsBeforeRendering() {
        fun roundTrip(walls: List<StreetWall>): SkylinePreset? {
            val calibration = SkylineCalibration(tap, Roofline.EMPTY, null, null, walls)
            val preset = SkylinePreset(calibration, NightSphereStyle.AURORA, NightSphereSettings.DEFAULT)
            return SkylinePresetCodec.decode(SkylinePresetCodec.encode(preset))
        }
        val wall = StreetWall(-10.0, -20.0, 10.0, -20.0, -2.0, 15.0)
        assertNotNull(roundTrip(List(8) { wall }))
        assertNull(roundTrip(List(9) { wall }))
        assertNull(roundTrip(listOf(wall.copy(height = -1.0))))
        assertNull(roundTrip(listOf(wall.copy(bx = wall.ax))))
    }
}
