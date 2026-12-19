package com.mejdi14.kmp_ar_playground

import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.*

class RooflineTest {
    private val eye = WorldPoint.create(0.0, 0.0, 0.0)!!
    private val tap = SpherePlacement(eye, WorldPoint.create(0.0, 0.0, -500.0)!!, PlacementParameters.DEFAULT)
    private val first = Roofline.EMPTY.marked(0, tap)!!

    @Test
    fun validatesBoundsAndRestoredSnapshots() {
        for (invalid in listOf(Double.NaN, Double.POSITIVE_INFINITY, 4.9, 2001.0)) {
            assertNull(first.adjusted(invalid))
            assertNull(Roofline.create(invalid, emptyList()))
        }
        assertNull(first.marked(-1, tap))
        assertNull(first.marked(2, tap))
        assertNull(first.removing(1))
        assertNull(first.marked(1, tap.copy(center = eye)))
        assertNull(RoofVertex.create(eye, WorldPoint.create(0.0, 500.0, 0.0)!!))
        val corners = MutableList(Roofline.MAX_POINTS) { first.vertex(0)!! }
        assertNull(Roofline.create(99.0, corners))
        val full = Roofline.create(100.0, corners)!!
        assertNull(full.marked(full.count, tap))
        corners.add(corners.first())
        assertNull(Roofline.create(100.0, corners))
        corners.clear()
        assertEquals(Roofline.MAX_POINTS, full.count)
        assertEquals(first.vertex(0)!!.position, full.vertex(0)!!.position)
    }

    @Test
    fun editsRequireLockAndUndoSurvivesTrackingLossButNotReset() {
        val session = NightSphereExperience()
        session.updateTracking(TrackingStatus.TRACKING)
        assertTrue(session.beginAiming() && session.place(tap))
        assertFalse(session.setRoofline(first))
        assertTrue(session.lock() && session.setRoofline(first))
        val second = first.marked(1, tap.copy(center = WorldPoint.create(300.0, 0.0, -400.0)!!))!!
        assertTrue(session.setRoofline(second))
        val replaced = second.marked(0, tap.copy(center = WorldPoint.create(-300.0, 0.0, -400.0)!!))!!
        assertTrue(session.setRoofline(replaced))
        assertEquals(-60.0, replaced.vertex(0)!!.position.xMeters)
        assertEquals(60.0, replaced.removing(0)!!.vertex(0)!!.position.xMeters)
        assertTrue(session.setRoofline(replaced.cleared()))
        session.updateTracking(TrackingStatus.LIMITED)
        assertFalse(session.undoRoofline())
        assertFalse(session.setRoofline(first))
        session.updateTracking(TrackingStatus.TRACKING)
        assertTrue(session.undoRoofline())
        assertSame(replaced, session.roofline)
        assertTrue(session.undoRoofline())
        assertSame(second, session.roofline)
        assertSame(tap, session.placement)
        repeat(64) { assertTrue(session.setRoofline(if (it % 2 == 0) first else second)) }
        assertEquals(Roofline.MAX_POINTS, (1..64).count { session.undoRoofline() })
        assertTrue(session.setRoofline(first))
        assertTrue(session.beginReset())
        assertSame(Roofline.EMPTY, session.roofline)
        assertTrue(session.finishReset())
        session.updateTracking(TrackingStatus.TRACKING)
        assertTrue(session.beginAiming() && session.place(tap) && session.lock())
        assertFalse(session.undoRoofline())
    }

    @Test
    fun preservesTapRaysThroughRollAspectChangeAndTranslation() {
        fun camera(x: Double, width: Double, height: Double, roll: Double) = PlacementCamera.create(
            WorldPoint.create(x, 0.0, 0.0)!!, 0.0, 0.0, sin(roll / 2), cos(roll / 2),
            width, height, 2400 / width, 2400 / height, 0.0, 0.0, 0.5, 3000.0,
        )!!
        val original = camera(0.0, 1920.0, 1080.0, 0.0)
        val moved = camera(0.30, 1920.0, 1080.0, 0.0)
        val second = first.marked(1, moved.place(1700.0, 630.0, PlacementParameters.DEFAULT)!!)!!
        val rolled = camera(0.0, 1080.0, 1920.0, kotlin.math.PI / 2)
        for (depth in listOf(5.0, 50.0, 100.0, 2000.0)) {
            val line = second.adjusted(depth)!!
            val center = line.vertex(0)!!.position
            val edge = line.vertex(1)!!.position
            assertEquals(960.0, original.project(center)!!.xPixels, 1e-8)
            assertEquals(960 - 360 / depth, moved.project(center)!!.xPixels, 1e-8)
            assertEquals(1700.0, moved.project(edge)!!.xPixels, 1e-8)
            assertEquals(630.0, moved.project(edge)!!.yPixels, 1e-8)
            assertEquals(450.0, rolled.project(edge)!!.xPixels, 1e-8)
            assertEquals(original.project(edge)!!.xPixels, rolled.project(edge)!!.yPixels, 1e-8)
        }
    }
}
