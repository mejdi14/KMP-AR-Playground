package com.mejdi14.kmp_ar_playground

import java.nio.ByteBuffer
import kotlin.test.*

class AndroidScanTest {
    private val viewport = ArViewport(0, 1920, 1080)
    private val camera = PlacementCamera.create(
        WorldPoint.create(0.0, 0.0, 0.0)!!, 0.0, 0.0, 0.0, 1.0,
        1920.0, 1080.0, 1.25, 2.2, 0.0, 0.0, .5, 3000.0,
    )!!

    @Test
    fun samplesRotatedPaddedCameraPlane() {
        val bytes = ByteBuffer.allocate(164 * 160)
        for (i in 0 until 160) for (j in 0 until 160) bytes.put(i * 164 + j, (i - j).toByte())
        val luma = sampleLuma(bytes, 164, 1, 160, 160, floatArrayOf(160f, 0f, 160f, 160f, 0f, 0f))
        assertEquals(-30, luma[60 * 160 + 69].toInt())
    }

    private fun AndroidNightSphereState.queueTap(): Long {
        val rev = trackedFrame(world, viewport, 1)!!.alignmentRevision
        val image = ByteArray(160 * 160) {
            if (it / 160 < 90) 5 else if (it % 7 < 3) 120 else 48
        }
        scanFrame(world, rev, camera, 0.0, image)
        scanFrame(world, rev, camera, 4.6, image)
        val frame = scanFrame(world, rev, camera, 5.7, null)!!
        assertEquals(ScanPhase.CHOOSING, frame.phase)
        submit(world, SubmittedCamera(camera, viewport, 5_700_000_000, rev, frame))
        aimAt(frame.uniforms[12] / viewport.width, frame.uniforms[13] / viewport.height, viewport, 5_710_000_000)
        return rev
    }

    @Test
    fun locksRevealsAndKeepsEditablePlacement() {
        val state = AndroidNightSphereState()
        val rev = state.queueTap()
        val locked = state.trackedFrame(0, viewport, 5_720_000_000)!!
        assertEquals(InteractionMode.LOCKED, locked.mode)
        assertFalse(state.scanFrame(0, rev, camera, 6.0, null)!!.showBuilding)
        assertTrue(state.scanFrame(0, rev, camera, 8.0, null)!!.showBuilding)
        assertNull(state.scanFrame(0, rev, camera, 9.0, null))
        assertNotNull(state.update { capturePreset() })
        state.update { beginAdjusting() }
        state.cancelEdit()
        assertEquals(locked.placement, state.snapshot.value.placement)
        state.resetWorld()
        assertEquals(ScanPhase.MAPPING, state.snapshot.value.scanPhase)
    }

    @Test
    fun interruptionRescanAndTimeoutRejectOldChoices() {
        val state = AndroidNightSphereState()
        val rev = state.queueTap()
        state.rescan()
        assertNull(state.scanFrame(0, rev, camera, 5.72, null))
        assertNull(state.trackedFrame(0, viewport, 5_720_000_000)!!.placement)
        state.queueTap()
        state.update { updateTracking(TrackingStatus.LIMITED) }
        assertNull(state.trackedFrame(0, viewport, 5_720_000_000)!!.placement)
        state.queueTap()
        assertNull(state.trackedFrame(0, viewport, 6_000_000_000)!!.placement)
    }
}
