package com.mejdi14.kmp_ar_playground

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlacementCameraTest {
    private val zero = point(0.0, 0.0, 0.0)
    private val defaults = PlacementParameters.DEFAULT
    private fun point(x: Double, y: Double, z: Double) = assertNotNull(WorldPoint.create(x, y, z))

    // Noncentral optical axis, unequal focal lengths. Rotation is Ry(yaw) * Rz(roll).
    private fun camera(
        origin: WorldPoint = zero,
        yaw: Double = 0.0,
        roll: Double = 0.0,
        far: Double = 3000.0,
    ): PlacementCamera {
        val c = cos(yaw / 2)
        val s = sin(yaw / 2)
        val cr = cos(roll / 2)
        val sr = sin(roll / 2)
        return assertNotNull(
            PlacementCamera.create(
                origin, s * sr, s * cr, c * sr, c * cr, 1920.0, 1080.0,
                1324.0 / 960, 1310.0 / 540, 9.0 / 960, 10.0 / 540, 0.5, far,
            ),
        )
    }

    private fun close(expected: Double, actual: Double) = assertEquals(expected, actual, 1e-8)

    @Test
    fun opticalAxisAndCornersUseCalibratedRangeAndTopLeftCoordinates() {
        val camera = camera()
        val center = assertNotNull(camera.place(951.0, 550.0, defaults)).center
        close(0.0, center.xMeters)
        close(0.0, center.yMeters)
        close(-500.0, center.zMeters)
        val corner = assertNotNull(camera.pointAt(0.0, 0.0, 500.0))
        assertTrue(corner.xMeters < 0 && corner.yMeters > 0 && corner.zMeters < 0)
        close(500.0, hypot(hypot(corner.xMeters, corner.yMeters), corner.zMeters))
        close(-951.0 / 1324, corner.xMeters / -corner.zMeters)
        close(550.0 / 1310, corner.yMeters / -corner.zMeters)
        val opposite = assertNotNull(camera.pointAt(1920.0, 1080.0, 500.0))
        assertTrue(opposite.xMeters > 0 && opposite.yMeters < 0)
    }

    @Test
    fun rotatedPortraitAndLandscapeRoundTripTranslatedOffAxisPoints() {
        val origin = point(13.0, 1.0, -0.75)
        val landscape = camera(origin, yaw = 0.23, roll = -0.4)
        val half = sqrt(0.5)
        val portrait = assertNotNull(
            PlacementCamera.create(
                origin, 0.0, 0.0, half, half, 1080.0, 1920.0,
                1310.0 / 540, 1324.0 / 960, -10.0 / 540, 9.0 / 960, 0.5, 3000.0,
            ),
        )
        for (camera in listOf(landscape, portrait)) {
            val center = assertNotNull(camera.place(1000.0, 120.0, defaults)).center
            val screen = assertNotNull(camera.project(center))
            close(1000.0, screen.xPixels)
            close(120.0, screen.yPixels)
        }
        // Positive roll rotates display right into world up.
        val right = assertNotNull(portrait.pointAt(900.0, 969.0, 500.0))
        close(origin.xMeters, right.xMeters)
        assertTrue(right.yMeters > origin.yMeters)
        val top = assertNotNull(portrait.pointAt(550.0, 0.0, 500.0))
        assertTrue(top.xMeters < origin.xMeters)
    }

    @Test
    fun fixedWorldTargetMatchesIndependentFullHdProjectionsAndReturnsAfterPan() {
        val target = assertNotNull(camera().place(951.0, 550.0, defaults)).center
        fun verify(camera: PlacementCamera, x: Double, y: Double) {
            val projected = assertNotNull(camera.project(target))
            assertTrue(projected.inViewport)
            assertTrue(hypot(projected.xPixels - x, projected.yPixels - y) <= 1.0)
        }
        // Reference pixels from Swift SIMD P * inverse(worldFromCamera) * (0,0,-500,1).
        verify(camera(), 951.0, 550.0)
        verify(camera(point(0.30, 0.04, -0.05), 0.15, -0.09), 1149.493522, 532.383025)
        verify(camera(point(-0.13, 0.14, 0.08), -0.2, 0.3), 694.829613, 471.986802)
        assertFalse(assertNotNull(camera(yaw = 1.0).project(target)).inViewport)
        assertNull(camera(yaw = PI).project(target))
        verify(camera(), 951.0, 550.0)
    }

    @Test
    fun lateralStepAtFiveHundredMetersProducesSmallLeftwardParallax() {
        val shifted = camera(point(0.30, 0.0, 0.0))
        val screen = assertNotNull(shifted.project(point(0.0, 0.0, -500.0)))
        close(500.0, screen.depthMeters)
        close(951.0 - 0.7944, screen.xPixels)
        assertEquals(-0.03438, atan((screen.xPixels - 951) / 1324) * 180 / PI, 0.00001)
    }

    @Test
    fun editsPreserveOriginalTapAndApplyElevationAlongGravityAxis() {
        val origin = point(2.0, -0.1, 0.7)
        val camera = camera(origin, yaw = 0.25, roll = 1.0)
        val initial = assertNotNull(camera.place(1532.0, 140.0, defaults))
        fun params(distance: Double, height: Double) =
            assertNotNull(PlacementParameters.create(distance, 200.0, height))
        val wider = assertNotNull(initial.adjusted(params(500.0, 0.0)))
        assertEquals(initial.center, wider.center)
        val higher = assertNotNull(wider.adjusted(params(500.0, 15.0)))
        close(initial.center.xMeters, higher.center.xMeters)
        close(initial.center.yMeters + 15.0, higher.center.yMeters)
        close(initial.center.zMeters, higher.center.zMeters)
        val farther = assertNotNull(higher.adjusted(params(1000.0, -10.0)))
        assertEquals(origin, farther.origin)
        close(2 * initial.center.xMeters - origin.xMeters, farther.center.xMeters)
        close(2 * initial.center.yMeters - origin.yMeters - 10.0, farther.center.yMeters)
        close(2 * initial.center.zMeters - origin.zMeters, farther.center.zMeters)
        val restored = assertNotNull(camera.project(assertNotNull(farther.adjusted(defaults)).center))
        close(1532.0, restored.xPixels)
        close(140.0, restored.yPixels)
    }

    @Test
    fun silhouetteUsesCalibratedTangentAnglesAndDepthPlanes() {
        val camera = camera()
        val sphere = assertNotNull(camera.place(951.0, 550.0, defaults))
        val size = assertNotNull(camera.projectSphere(sphere))
        val halfAngle = atan(80.0 / sqrt(500.0 * 500 - 80.0 * 80))
        close(halfAngle * 2, size.angularDiameterRadians)
        close(2 * 1324 * tan(halfAngle), size.widthPixels)
        close(2 * 1310 * tan(halfAngle), size.heightPixels)
        val offset = assertNotNull(camera(point(-200.0, 0.0, 0.0)).projectSphere(sphere))
        val angle = atan(200.0 / 500)
        val half = offset.angularDiameterRadians / 2
        close(1324 * (tan(angle + half) - tan(angle - half)), offset.widthPixels)
        close(size.heightPixels, offset.heightPixels)
        assertNull(camera(far = 579.0).projectSphere(sphere))
        assertNull(camera(point(0.0, 0.0, -499.0)).projectSphere(sphere))
        assertNull(camera.project(point(0.0, 0.0, -0.25)))
        assertNull(camera.project(point(0.0, 0.0, -3001.0)))
        assertNotNull(camera.project(point(0.0, 0.0, -0.5)))
        assertNotNull(camera.project(point(0.0, 0.0, -3000.0)))
    }

    @Test
    fun elevationCanMoveATiltedPlacementOntoTheViewer() {
        val half = sqrt(0.5)
        val camera = assertNotNull(
            PlacementCamera.create(
                zero, half, 0.0, 0.0, half, 1920.0, 1080.0,
                1.0, 1.0, 0.0, 0.0, 0.5, 3000.0,
            ),
        )
        val up = assertNotNull(camera.place(960.0, 540.0, defaults))
        close(500.0, up.center.yMeters)
        val enclosing = assertNotNull(PlacementParameters.create(200.0, 160.0, -180.0))
        assertNull(camera.place(960.0, 540.0, enclosing))
        assertNull(up.adjusted(enclosing))
    }

    @Test
    fun rejectsInvalidCalibrationTapsAndShellsEnclosingTheOrigin() {
        fun create(w: Double = 1.0, fx: Double = 1.0, near: Double = 0.5) =
            PlacementCamera.create(zero, 0.0, 0.0, 0.0, w, 1920.0, 1080.0, fx, 1.0, 0.0, 0.0, near, 3000.0)
        assertNull(create(w = 0.0))
        assertNull(create(w = Double.NaN))
        assertNull(create(fx = Double.POSITIVE_INFINITY))
        assertNull(create(fx = -1.0))
        assertNull(create(near = 3000.0))
        val camera = camera()
        assertNull(camera.place(Double.NaN, 0.0, defaults))
        assertNull(camera.place(1921.0, 0.0, defaults))
        assertNull(camera.pointAt(0.0, 0.0, -1.0))
        val sphere = assertNotNull(camera.place(951.0, 550.0, defaults))
        for (diameter in listOf(50.0, 60.0)) {
            val invalid = assertNotNull(PlacementParameters.create(25.0, diameter, 0.0))
            assertNull(camera.place(951.0, 550.0, invalid))
            assertNull(camera.place(1777.0, 11.0, invalid))
            assertNull(sphere.adjusted(invalid))
        }
        assertNull(sphere.copy(center = zero).adjusted(defaults))
    }

    @Test
    fun groundTapsStandOnThePointAndRoofsAreRefused() {
        val eye = WorldPoint.create(3.0, 12.0, -7.0)!!
        fun tap(dy: Double, dz: Double) = SpherePlacement(
            eye, WorldPoint.create(eye.xMeters, eye.yMeters + dy, eye.zMeters + dz)!!, defaults,
        )
        // Level, above the horizon, and barely below it.
        for ((dy, dz) in listOf(0.0 to -500.0, 300.0 to -400.0, -5.0 to -499.974999)) {
            assertNull(tap(dy, dz).onGround())
        }
        for ((dy, dz) in listOf(-300.0 to -400.0, -140.0 to -480.0)) {
            val placed = assertNotNull(tap(dy, dz).onGround())
            val p = placed.parameters
            assertEquals(eye.yMeters - SpherePlacement.EYE_HEIGHT_METERS, placed.center.yMeters - p.elevationOffsetMeters, 1e-6)
            assertEquals(dz / dy, (placed.center.zMeters - eye.zMeters) / -SpherePlacement.EYE_HEIGHT_METERS, 1e-6)
            assertEquals(defaults.diameterMeters / defaults.distanceMeters, p.diameterMeters / p.distanceMeters, 1e-9)
            // A larger sphere still stands on the same point.
            val larger = PlacementParameters.onGround(p.distanceMeters, p.diameterMeters * 1.4)!!
            val grown = assertNotNull(placed.adjusted(larger))
            assertEquals(placed.center.yMeters - p.elevationOffsetMeters, grown.center.yMeters - larger.elevationOffsetMeters, 1e-9)
        }
    }

    @Test
    fun aMeasuredFloorKeepsTheModelOnTheTappedPoint() {
        val eye = WorldPoint.create(3.0, 1.4, -7.0)!!
        // 45 degrees down from 1.4 m above the floor.
        val range = 1.4 * sqrt(2.0)
        val aim = 500.0 / sqrt(2.0)
        val tap = SpherePlacement(eye, WorldPoint.create(3.0, 1.4 - aim, -7.0 - aim)!!, defaults)
        val placed = assertNotNull(tap.onFloor(range))
        val p = placed.parameters
        assertTrue(p.nearby)
        assertEquals(0.0, placed.center.yMeters - p.elevationOffsetMeters, 1e-6)
        assertEquals(-8.4, placed.center.zMeters, 1e-6)
        assertEquals(defaults.diameterMeters / defaults.distanceMeters, p.diameterMeters / p.distanceMeters, 1e-9)
        assertNull(tap.onFloor(PlacementParameters.MIN_DISTANCE_METERS))
        assertNull(tap.onFloor(Double.NaN))
        assertFalse(assertNotNull(tap.onGround()).parameters.nearby)
    }
}
