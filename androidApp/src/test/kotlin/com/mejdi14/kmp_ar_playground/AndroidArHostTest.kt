package com.mejdi14.kmp_ar_playground

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    @Test
    fun interruptionClearsQueuedTapAndAllowsCancelWhileRecovering() {
        val state = AndroidNightSphereState()
        var handledTap = false
        state.update {
            updateTracking(TrackingStatus.TRACKING)
            beginAiming()
        }
        state.aimAt(0.5f, 0.5f)
        state.update { updateTracking(TrackingStatus.INTERRUPTED) }
        assertEquals(InteractionMode.RECOVERING, state.snapshot.value.mode)
        state.placeFromFrame { error("A frame must not place a sphere while tracking is interrupted") }
        state.update { cancel() }
        assertEquals(InteractionMode.SCANNING, state.snapshot.value.mode)
        state.update {
            updateTracking(TrackingStatus.TRACKING)
            beginAiming()
        }
        state.placeFromFrame {
            handledTap = true
            null
        }
        assertFalse(handledTap)
    }

    @Test
    fun placementIsLockedUntilExplicitWorldReset() {
        val state = AndroidNightSphereState()
        val placement = SpherePlacement(
            WorldPoint.create(0.0, 0.0, 0.0)!!,
            WorldPoint.create(0.0, 0.0, -500.0)!!,
            PlacementParameters.DEFAULT,
        )
        state.update {
            updateTracking(TrackingStatus.TRACKING)
            beginAiming()
        }
        state.aimAt(0.25f, 0.75f)
        state.placeFromFrame { point ->
            assertEquals(AndroidAimPoint(0.25f, 0.75f), point)
            placement
        }
        assertEquals(InteractionMode.ADJUSTING, state.snapshot.value.mode)
        state.update { lock() }
        state.aimAt(0.5f, 0.5f)
        state.placeFromFrame { error("A locked sphere cannot be moved by tapping") }
        assertEquals(placement, state.snapshot.value.placement)
        state.resetWorld()
        assertNull(state.snapshot.value.placement)
        assertEquals(TrackingStatus.INITIALIZING, state.snapshot.value.tracking)
    }
}
