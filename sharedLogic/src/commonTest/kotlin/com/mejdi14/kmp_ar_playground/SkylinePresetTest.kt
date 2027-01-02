package com.mejdi14.kmp_ar_playground

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SkylinePresetTest {
    private val point = WorldPoint.Companion::create
    private val start = point(0.0, 0.0, 0.0)!!
    private val tap = SpherePlacement(start, point(0.0, 0.0, -500.0)!!, PlacementParameters.DEFAULT)
    private val style = NightSphereStyle.LIGHT_SHOW
    private val settings = NightSphereSettings.create(0.22, 0.77, reducedMotion = true)!!

    private fun aiming() = NightSphereExperience().apply {
        updateTracking(TrackingStatus.TRACKING)
        assertTrue(beginAiming())
    }

    private fun locked() = aiming().apply {
        assertTrue(place(tap.adjusted(PlacementParameters.create(625.0, 180.0, 15.0)!!)!!))
        assertTrue(lock())
        this.style = this@SkylinePresetTest.style
        this.settings = this@SkylinePresetTest.settings
    }

    @Test
    fun allDisplaysRoundTripAndKeepOriginalPresetNames() {
        val source = locked()
        for (style in NightSphereStyle.entries) {
            source.style = style
            val text = SkylinePresetCodec.encode(source.capturePreset()!!)
            if (style == NightSphereStyle.BLUE_CHARACTER) assertTrue("\"blue-character\"" in text)
            if (style == NightSphereStyle.LIGHT_SHOW) assertTrue("\"light-show\"" in text)
            val destination = aiming()
            assertTrue(destination.restorePreset(assertNotNull(SkylinePresetCodec.decode(text)), tap))
            assertEquals(style, destination.style)
        }
    }

    @Test
    fun roundTripRealignsBeforePublishingAllSavedValues() {
        val source = locked()
        val secondTap = SpherePlacement(point(1.0, 0.0, 0.0)!!, point(1.0, 0.0, -500.0)!!, tap.parameters)
        source.setRoofline(source.roofline.marked(0, tap)!!.marked(1, secondTap)!!.adjusted(50.0)!!)
        source.markRecipient(SpillSurface.FACADE, tap)
        source.markRecipient(SpillSurface.PAVEMENT, secondTap)
        val text = SkylinePresetCodec.encode(source.capturePreset()!!)
        val decoded = assertNotNull(SkylinePresetCodec.decode(text))
        assertEquals(text, SkylinePresetCodec.encode(decoded))

        val destination = aiming()
        assertNull(destination.placement)
        assertEquals(0, destination.roofline.count)
        assertEquals(NightSphereStyle.BLUE_CHARACTER, destination.style)
        val fresh = SpherePlacement(point(3.0, 4.0, 5.0)!!, point(503.0, 4.0, 5.0)!!, tap.parameters)
        assertTrue(destination.restorePreset(decoded, fresh))
        assertEquals(InteractionMode.LOCKED, destination.mode)
        assertEquals(point(628.0, 19.0, 5.0), destination.placement!!.center)
        assertEquals(source.placement!!.parameters, destination.placement!!.parameters)
        assertEquals(settings, destination.settings)
        assertEquals(style, destination.style)
        assertEquals(50.0, destination.roofline.depthMeters)
        assertEquals(2, destination.roofline.count)
        assertEquals(point(53.0, 4.0, 5.0), destination.roofline.vertex(0)!!.position)
        assertEquals(point(3.0, 4.0, 6.0), destination.roofline.vertex(1)!!.origin)
        assertFalse(destination.canUndoRoofline)
        assertEquals(point(628.0, 4.0, 5.0), destination.recipient(SpillSurface.FACADE)!!.center)
        assertEquals(point(628.0, 4.0, 6.0), destination.recipient(SpillSurface.PAVEMENT)!!.center)
    }

    @Test
    fun untouchedExperienceAndLockedPresetWithoutLandmarkCapture() {
        val source = aiming()
        assertNull(source.capturePreset())
        assertTrue(source.place(tap))
        assertNull(source.capturePreset())
        assertTrue(source.lock())
        val decoded = assertNotNull(SkylinePresetCodec.decode(SkylinePresetCodec.encode(source.capturePreset()!!)))

        val destination = aiming()
        destination.updateTracking(TrackingStatus.LIMITED)
        assertFalse(destination.restorePreset(decoded, tap))
        assertNull(destination.placement)
        destination.updateTracking(TrackingStatus.TRACKING)
        assertTrue(destination.restorePreset(decoded, tap))
        assertEquals(0, destination.roofline.count)
        assertNull(destination.recipient(SpillSurface.FACADE))
        assertNull(destination.recipient(SpillSurface.PAVEMENT))
    }

    @Test
    fun rejectsVersionsAndMalformedGeometryOrSettings() {
        val encoded = SkylinePresetCodec.encode(locked().capturePreset()!!)
        for (invalid in listOf(
            "", encoded.dropLast(1), " ".repeat(SkylinePresetCodec.MAX_BYTES + 1),
            encoded.replace("\"version\":1", "\"version\":0"),
            encoded.replace("\"version\":1", "\"version\":2"),
            encoded.replace("\"version\":1,", ""),
            encoded.replace("light-show", "unknown"),
            encoded.replace("\"spillStrength\":0.77", "\"spillStrength\":1.2"),
            encoded.replace("\"bloomStrength\":0.22", "\"bloomStrength\":1e9999"),
            encoded.replace("\"distanceMeters\":625.0", "\"distanceMeters\":624.0"),
            encoded.replace("\"depthMeters\":100.0", "\"depthMeters\":0.0"),
            encoded.replace("\"center\":{\"x\":0.0,\"y\":15.0,\"z\":-625.0}", "\"center\":{\"x\":0.0,\"y\":640.0,\"z\":0.0}"),
            encoded.replace("\"facade\":null", "\"facade\":{}"),
        )) {
            assertNull(SkylinePresetCodec.decode(invalid), invalid.take(120))
        }
    }

    @Test
    fun failureLeavesActiveLockUntouchedAndSuccessClearsOldMasks() {
        val preset = locked().capturePreset()!!
        val active = aiming()
        assertTrue(active.place(tap))
        assertTrue(active.lock())
        assertTrue(active.setRoofline(active.roofline.marked(0, tap)!!))
        assertTrue(active.markRecipient(SpillSurface.FACADE, tap))
        val oldRoof = active.roofline
        val oldFacade = active.recipient(SpillSurface.FACADE)
        assertFalse(active.restorePreset(preset, tap.copy(center = start)))
        assertSame(tap, active.placement)
        assertSame(oldRoof, active.roofline)
        assertSame(oldFacade, active.recipient(SpillSurface.FACADE))
        assertEquals(NightSphereSettings.DEFAULT, active.settings)
        assertTrue(active.restorePreset(preset, tap))
        assertEquals(0, active.roofline.count)
        assertFalse(active.canUndoRoofline)
        assertNull(active.recipient(SpillSurface.FACADE))
        assertEquals(settings, active.settings)
    }
}
