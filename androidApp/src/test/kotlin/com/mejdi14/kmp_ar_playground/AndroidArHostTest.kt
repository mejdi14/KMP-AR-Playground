package com.mejdi14.kmp_ar_playground

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertNull

class AndroidArHostTest {
    @Test
    fun firstLaunchExplainsCameraBeforePermissionPrompt() {
        assertEquals(ArEntryPhase.CAMERA_PERMISSION, cameraPermissionPhase(false, false, false))
    }

    @Test
    fun normalDenialOffersRationaleAndRetry() {
        assertEquals(ArEntryPhase.CAMERA_RATIONALE, cameraPermissionPhase(false, true, true))
    }

    @Test
    fun aDenialWithoutSystemPromptOffersSettings() {
        assertEquals(ArEntryPhase.CAMERA_SETTINGS, cameraPermissionPhase(false, false, true))
    }

    @Test
    fun grantingInSettingsRemovesPermissionGate() {
        assertNull(cameraPermissionPhase(true, false, true))
    }

    private val viewport = ArViewport(0, 1920, 1080)
    private fun submitted(x: Double = 0.0) = SubmittedCamera(
        PlacementCamera.create(
            WorldPoint.create(x, 0.0, 0.0)!!, 0.0, 0.0, 0.0, 1.0,
            1920.0, 1080.0, 1.25, 2.2, 0.0, 0.0, 0.5, 3000.0,
        )!!, viewport, 1L,
    )

    private fun aiming() = AndroidNightSphereState().apply {
        trackedFrame(world, viewport, 1L)
        update { beginAiming() }
        submit(world, submitted())
        aimAt(0.5f, 0.5f, viewport, 2L)
    }

    @Test
    fun interruptionClearsQueuedTapAndAllowsCancelWhileRecovering() {
        val state = aiming()
        state.update { updateTracking(TrackingStatus.INTERRUPTED) }
        assertEquals(InteractionMode.RECOVERING, state.snapshot.value.mode)
        state.update { cancel() }
        assertEquals(InteractionMode.SCANNING, state.snapshot.value.mode)
        state.update {
            updateTracking(TrackingStatus.TRACKING)
            beginAiming()
        }
        assertNull(state.trackedFrame(state.world, viewport, 3L)!!.placement)
    }

    @Test
    fun placementIsLockedUntilExplicitWorldReset() {
        val state = aiming()
        val world = state.world
        state.submit(world, submitted(0.3))
        val placement = assertNotNull(state.trackedFrame(world, viewport, 3L)!!.placement)
        assertEquals(WorldPoint.create(0.0, 0.0, -500.0), placement.center)
        assertEquals(InteractionMode.ADJUSTING, state.snapshot.value.mode)
        state.update { lock() }
        state.aimAt(0.5f, 0.5f, viewport, 4L)
        state.update { updateTracking(TrackingStatus.LIMITED) }
        assertEquals(InteractionMode.RECOVERING, state.snapshot.value.mode)
        assertEquals(InteractionMode.LOCKED, state.trackedFrame(world, viewport, 5L)!!.mode)
        assertEquals(placement, state.snapshot.value.placement)
        state.resetWorld()
        assertTrue(world != state.world)
        assertNull(state.trackedFrame(world, viewport, 6L))
        assertNull(state.snapshot.value.placement)
        assertEquals(TrackingStatus.INITIALIZING, state.snapshot.value.tracking)
    }

    @Test
    fun invalidatedFramesCannotPlace() {
        val state = aiming()
        assertNull(state.trackedFrame(0, viewport.copy(rotation = 2), 3L)!!.placement)
        state.aimAt(0.5f, 0.5f, viewport, 4L)
        assertNull(state.trackedFrame(0, viewport, FRAME_TIMEOUT_NS + 2)!!.placement)
        state.aimAt(0.5f, 0.5f, viewport, 5L)
        state.submit(0, null)
        assertNull(state.trackedFrame(0, viewport, 6L)!!.placement)
    }
}
