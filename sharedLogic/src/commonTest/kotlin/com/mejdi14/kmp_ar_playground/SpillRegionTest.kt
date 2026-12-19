package com.mejdi14.kmp_ar_playground

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpillRegionTest {
    private val eye = WorldPoint.create(1.0, 3.0, -4.0)!!
    private val target = WorldPoint.create(301.0, 3.0, -404.0)!!
    private val tap = SpherePlacement(eye, target, PlacementParameters.DEFAULT)

    @Test
    fun rejectsInvalidRegionsAndColors() {
        for (invalid in listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0, 0.0, 36.0)) {
            assertNull(SpillRegion.create(eye, target, invalid, 4.0))
            assertNull(SpillRegion.create(eye, target, 4.0, invalid))
        }
        assertNull(SpillRegion.create(eye, eye, 1.0, 1.0))
        assertNull(SpillRegion.create(eye, WorldPoint.create(1.0, 403.0, -4.0)!!, 4.0, 5.0))
        assertNull(DisplayPalette.create(Float.NaN, 0f, 0f))
        assertNull(DisplayPalette.create(0f, -0.01f, 1f))
        assertNull(DisplayPalette.create(0f, 0f, 1.1f))
        assertNotNull(DisplayPalette.create(0f, 1f, 0.5f))
    }

    @Test
    fun changingRangePreservesDirectionAndAngularSize() {
        val region = SpillRegion.create(eye, target, 12.0, 3.0)!!
        assertEquals(52.55211763, region.halfWidthMeters, 1e-6)
        assertEquals(13.09296078, region.halfHeightMeters, 1e-6)
        val nearer = region.adjusted(125.0, 12.0, 3.0)!!
        assertEquals(WorldPoint.create(76.0, 3.0, -104.0), nearer.center)
        assertEquals(region.halfWidthMeters / 4, nearer.halfWidthMeters, 1e-6)
        assertNull(region.adjusted(24.0, 12.0, 3.0))
        assertNull(region.adjusted(2001.0, 12.0, 3.0))
        assertNull(region.adjusted(Double.NaN, 12.0, 3.0))
    }

    @Test
    fun editingDoesNotMoveTheSphereAndOnlyResetForgetsTheWorld() {
        val experience = NightSphereExperience()
        val wall = SpillSurface.FACADE
        val ground = SpillSurface.PAVEMENT
        val building = tap.copy(center = WorldPoint.create(1.0, 3.0, -504.0)!!)
        experience.updateTracking(TrackingStatus.TRACKING)
        assertTrue(experience.beginAiming())
        assertTrue(experience.place(building))
        assertFalse(experience.markRecipient(wall, tap))
        assertTrue(experience.lock())
        assertNull(experience.recipient(wall))
        assertTrue(experience.markRecipient(wall, tap))
        val tuned = experience.recipient(wall)!!.adjusted(125.0, 14.0, 5.0)!!
        assertTrue(experience.setRecipient(wall, tuned))
        assertTrue(experience.markRecipient(ground, tap))
        assertTrue(experience.markRecipient(wall, building))
        val moved = experience.recipient(wall)!!
        assertEquals(14.0, moved.widthDegrees)
        assertEquals(125.0, moved.distanceMeters)
        assertEquals(WorldPoint.create(1.0, 3.0, -129.0), moved.center)
        assertEquals(building, experience.placement)
        assertTrue(experience.setRecipient(ground, null))
        assertNull(experience.recipient(ground))
        experience.updateTracking(TrackingStatus.LIMITED)
        assertFalse(experience.setRecipient(wall, null))
        assertEquals(moved, experience.recipient(wall))
        assertTrue(experience.beginReset())
        assertNull(experience.recipient(wall))
    }
}
