package com.mejdi14.kmp_ar_playground

import com.google.ar.core.Pose
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class AndroidScanTest {
    private val viewport = ArViewport(0, 1920, 1080)
    private val camera = PlacementCamera.create(
        WorldPoint.create(0.0, 0.0, 0.0)!!, 0.0, 0.0, 0.0, 1.0,
        1920.0, 1080.0, 1.25, 2.2, 0.0, 0.0, .5, 3000.0,
    )!!

    @Test
    fun copiesPaddedLumaAndAveragesLargeImages() {
        // Six bytes in front, two bytes a pixel, 20 bytes of row padding.
        val stride = 8 * 2 + 20
        val bytes = ByteBuffer.allocate(6 + stride * 6).apply { position(6) }
        for (y in 0 until 6) for (x in 0 until 8) bytes.put(6 + y * stride + 2 * x, (100 + 10 * y + x).toByte())
        val full = reducedLuma(bytes, stride, 2, 8, 6, 1)
        assertEquals(8 to 6, full.width to full.height)
        for (y in 0 until 6) for (x in 0 until 8) assertEquals(100 + 10 * y + x, full.luma[y * 8 + x].toInt() and 255)
        val half = reducedLuma(bytes, stride, 2, 8, 6, 2)
        assertEquals(4 to 3, half.width to half.height)
        // Mean of 100, 101, 110 and 111, rounded.
        assertEquals(106, half.luma[0].toInt() and 255)
        assertEquals(6, bytes.position())
    }

    @Test
    fun packsPaddedColorPlanes() {
        // Interleaved planes, as most phones deliver them. The last row stops at its last value.
        val stride = 4 * 2 + 5
        fun plane(first: Int) = ByteBuffer.allocate(stride * 2 + 3 * 2 + 1).also {
            for (y in 0 until 3) for (x in 0 until 4) it.put(y * stride + 2 * x, (first + 10 * y + x).toByte())
        }
        val tint = packedTint(plane(80), plane(100), stride, 2, 4, 3)
        assertEquals(24, tint.size)
        for (y in 0 until 3) for (x in 0 until 4) {
            assertEquals(80 + 10 * y + x, tint[2 * (y * 4 + x)].toInt())
            assertEquals((100 + 10 * y + x).toByte(), tint[2 * (y * 4 + x) + 1])
        }
    }

    @Test
    fun sensorCameraFollowsTheLensAndThePose() {
        val turned = Pose(floatArrayOf(1f, 2f, 3f), floatArrayOf(0f, 0f, 0f, 1f))
        for (step in 1..2) {
            val sensor = sensorCamera(turned, floatArrayOf(1000f, 1000f), floatArrayOf(700f, 300f), 1280, 720, step)!!
            // Straight ahead lands on the principal point, a meter right and up at ten meters lands 100 px away.
            val ahead = sensor.project(WorldPoint.create(1.0, 2.0, -7.0)!!)!!
            assertEquals(700.0 / step, ahead.xPixels, 1e-3)
            assertEquals(300.0 / step, ahead.yPixels, 1e-3)
            val aside = sensor.project(WorldPoint.create(2.0, 3.0, -7.0)!!)!!
            assertEquals(800.0 / step, aside.xPixels, 1e-3)
            assertEquals(200.0 / step, aside.yPixels, 1e-3)
        }
    }

    @Test
    fun surveysOneImageAtATimeOffTheRenderThread() {
        val feed = SurveyFeed()
        val found = CountDownLatch(1)
        var reads = 0
        val image = { reads++; SurveyImage(ByteArray(320 * 180) { (it * 31 % 97).toByte() }, 320, 180) }
        val small = PlacementCamera.create(
            WorldPoint.create(0.0, 0.0, 0.0)!!, 0.0, 0.0, 0.0, 1.0, 320.0, 180.0, 1.25, 2.2, 0.0, 0.0, .5, 3000.0,
        )!!
        val render = Thread.currentThread()
        feed.offer(small, image) {
            assertNotSame(render, Thread.currentThread())
            found.countDown()
        }
        assertTrue(found.await(10, TimeUnit.SECONDS))
        assertEquals(1, reads)
    }

    private fun AndroidNightSphereState.frame(seconds: Double) =
        scanFrame(world, snapshot.value.alignmentRevision, camera, seconds)

    /** Nothing to measure, so the scan says so and leaves the ground to the user. */
    private fun weak() = AndroidNightSphereState().apply {
        trackedFrame(world, viewport, 1)
        for (i in 0..19) frame(i * .5)
    }

    private fun AndroidNightSphereState.tap(y: Float, at: Long): AndroidExperienceSnapshot {
        submit(world, SubmittedCamera(camera, viewport, at, snapshot.value.alignmentRevision, frame(at / 1e9)))
        aimAt(.5f, y, viewport, at + 1)
        return trackedFrame(world, viewport, at + 2)!!
    }

    @Test
    fun startsWithTheCameraAndNeverInventsABuilding() {
        val state = AndroidNightSphereState()
        assertEquals(BlueprintPhase.SCANNING, state.trackedFrame(0, viewport, 1)!!.scanPhase)
        val first = state.frame(0.0)!!
        assertTrue(first.lines.isEmpty() && first.panels.isEmpty())
        val late = weak()
        val shown = late.snapshot.value
        assertEquals(BlueprintPhase.WEAK, shown.scanPhase)
        assertFalse(shown.scanReport.offersSpot)
        assertEquals("", shown.scanReport.readout)
        assertTrue("Tap the ground yourself" in shown.scanReport.status)
        late.takeOffer(10.0)
        assertNull(late.snapshot.value.placement)
    }

    @Test
    fun groundTapLocksAndReveals() {
        val state = weak()
        val sky = state.tap(.2f, 10_000_000_000)
        assertTrue(sky.tapFailed)
        assertNull(sky.placement)
        assertEquals(BlueprintPhase.WEAK, sky.scanPhase)
        val locked = state.tap(.8f, 10_100_000_000)
        assertEquals(InteractionMode.LOCKED, locked.mode)
        val street = assertNotNull(locked.streetLight)
        assertEquals(1f, street[0])
        assertEquals(0f, street[1])
        val placement = locked.placement!!
        assertEquals(-SpherePlacement.EYE_HEIGHT_METERS,
            placement.center.yMeters - placement.parameters.elevationOffsetMeters, 1e-6)
        assertFalse(state.frame(10.2)!!.showBuilding)
        assertTrue(state.frame(12.0)!!.showBuilding)
        assertNull(state.frame(15.0))
        assertNull(state.snapshot.value.scanPhase)
        assertSame(street, state.snapshot.value.streetLight)
        assertNotNull(state.update { capturePreset() })
        state.update { beginAdjusting() }
        state.cancelEdit()
        assertEquals(placement, state.snapshot.value.placement)
        assertNull(state.trackedFrame(0, viewport, 16_000_000_000)!!.scanPhase)
        state.resetWorld()
        assertNull(state.snapshot.value.streetLight)
        assertEquals(BlueprintPhase.SCANNING, state.trackedFrame(state.world, viewport, 17_000_000_000)!!.scanPhase)
    }

    @Test
    fun floorCorrectionScalesTheTap() {
        val state = weak()
        state.correctFloor(10)
        val floor = state.frame(9.6)!!
        assertEquals("Scaled for floor 10", floor.basis)
        val placement = state.tap(.8f, 10_000_000_000).placement!!
        assertEquals(-SiteSurvey.eyeHeightOnFloor(10),
            placement.center.yMeters - placement.parameters.elevationOffsetMeters, 1e-6)
    }

    @Test
    fun skippingKeepsTheHeightAndStaysSkipped() {
        val state = weak()
        state.correctFloor(20)
        state.skipScan()
        assertEquals(InteractionMode.AIMING, state.snapshot.value.mode)
        assertNull(state.snapshot.value.streetLight)
        state.submit(0, SubmittedCamera(camera, viewport, 1, state.snapshot.value.alignmentRevision))
        state.aimAt(.5f, .8f, viewport, 2)
        val placed = state.trackedFrame(0, viewport, 3)!!.placement!!
        assertEquals(1f, state.snapshot.value.streetLight!![0])
        assertEquals(-SiteSurvey.eyeHeightOnFloor(20),
            placed.center.yMeters - placed.parameters.elevationOffsetMeters, 1e-6)
        val other = weak()
        other.skipScan()
        other.cancelEdit()
        assertNull(other.trackedFrame(0, viewport, 1)!!.scanPhase)
        other.rescan()
        assertEquals(BlueprintPhase.SCANNING, other.snapshot.value.scanPhase)
    }

    @Test
    fun trackingLossRescanAndTimeoutRejectOldTaps() {
        val state = weak()
        val old = SubmittedCamera(camera, viewport, 10_000_000_000, state.snapshot.value.alignmentRevision, state.frame(10.0))
        state.submit(0, old)
        state.aimAt(.5f, .8f, viewport, 10_000_000_001)
        state.rescan()
        assertNull(state.trackedFrame(0, viewport, 10_000_000_002)!!.placement)
        assertEquals(BlueprintPhase.SCANNING, state.snapshot.value.scanPhase)

        val lost = weak()
        lost.loseTracking(TrackingStatus.LIMITED, "Low light")
        assertNull(lost.snapshot.value.scanPhase)
        assertEquals("Low light", lost.snapshot.value.trackingHint)
        val back = lost.trackedFrame(0, viewport, 1)!!
        assertNull(back.trackingHint)
        assertEquals(BlueprintPhase.SCANNING, back.scanPhase)

        val slow = weak()
        slow.submit(0, SubmittedCamera(camera, viewport, 1, slow.snapshot.value.alignmentRevision, slow.frame(10.0)))
        slow.aimAt(.5f, .8f, viewport, 2)
        assertNull(slow.trackedFrame(0, viewport, FRAME_TIMEOUT_NS + 5)!!.placement)
    }

    @Test
    fun aNewViewportKeepsTheScan() {
        val state = weak()
        state.viewChanged()
        assertEquals(BlueprintPhase.WEAK, state.snapshot.value.scanPhase)
        assertNotNull(state.tap(.8f, 10_000_000_000).placement)
    }
}
