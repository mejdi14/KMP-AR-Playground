package com.mejdi14.kmp_ar_playground

import kotlin.test.*

class SkylineCalibrationTest {
    private fun point(x: Double, y: Double, z: Double) = WorldPoint.create(x, y, z)!!
    private val origin = point(0.0, 0.0, 0.0)
    private val lock = SpherePlacement(origin, point(0.0, 15.0, -500.0), PlacementParameters.create(500.0, 110.0, 15.0)!!)
    private val scene = NightSphereExperience().apply {
        updateTracking(TrackingStatus.TRACKING)
        beginAiming()
        place(this@SkylineCalibrationTest.lock)
        lock()
        val tap = SpherePlacement(point(1.0, 0.0, 0.0), point(1.0, 0.0, -500.0), PlacementParameters.DEFAULT)
        setRoofline(roofline.marked(0, tap)!!)
        markRecipient(SpillSurface.FACADE, tap)
        markRecipient(SpillSurface.PAVEMENT, tap)
    }

    @Test
    fun alignsTapAcrossYawPitchAndOriginWithoutBakingInElevation() {
        val selection = SpherePlacement(point(3.0, 4.0, 5.0), point(403.0, 304.0, 5.0), PlacementParameters.DEFAULT)
        assertTrue(scene.realign(selection))
        assertEquals(lock.parameters, scene.placement!!.parameters)
        assertEquals(point(403.0, 319.0, 5.0), scene.placement!!.center)
        val corner = scene.roofline.vertex(0)!!
        assertEquals(point(3.0, 4.0, 6.0), corner.origin)
        assertEquals(point(83.0, 64.0, 6.0), corner.position)
        assertFalse(scene.canUndoRoofline)
        for (surface in SpillSurface.entries) {
            val region = scene.recipient(surface)!!
            assertEquals(corner.origin, region.origin)
            assertEquals(point(403.0, 304.0, 6.0), region.center)
        }
        val restored = scene.calibration()!!.realigned(lock)!!
        assertEquals(lock, restored.placement)
        assertEquals(-100.0, restored.roofline.vertex(0)!!.position.zMeters, 1e-8)
    }

    @Test
    fun rejectsInvalidTrackingAndAnyUntransformablePointAtomically() {
        val old = scene.calibration()!!
        scene.updateTracking(TrackingStatus.LIMITED)
        assertFalse(scene.realign(lock))
        scene.updateTracking(TrackingStatus.TRACKING)
        assertFalse(scene.realign(lock.copy(center = origin)))
        assertFalse(scene.realign(lock.copy(center = point(0.0, 515.0, 0.0))))
        // The placement itself fits, but the roof tap origin would move beyond the world bounds.
        assertFalse(scene.realign(lock.copy(
            origin = point(1e6, 0.0, 0.0), center = point(1e6, 15.0, -500.0),
        )))
        assertSame(old.placement, scene.placement)
        assertSame(old.roofline, scene.roofline)
        assertSame(old.facade, scene.recipient(SpillSurface.FACADE))
        assertTrue(scene.canUndoRoofline)
    }
}
