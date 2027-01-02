package com.mejdi14.kmp_ar_playground

import com.google.ar.core.ArCoreApk.Availability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertNull

class AndroidArHostTest {
    @Test
    fun unsupportedHardwareAndServiceErrorsStayOutsideCamera() {
        assertEquals(ArEntryPhase.UNSUPPORTED, supportGate(false, Availability.SUPPORTED_INSTALLED))
        assertEquals(ArEntryPhase.UNSUPPORTED, supportGate(true, Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE))
        assertEquals(ArEntryPhase.SUPPORT_CHECK_FAILED, supportGate(true, Availability.UNKNOWN_ERROR))
        assertEquals(ArEntryPhase.CHECKING_SUPPORT, supportGate(true, null))
        assertNull(supportGate(true, Availability.SUPPORTED_NOT_INSTALLED))
    }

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
    private fun submitted(x: Double = 0.0, revision: Long = 0L) = SubmittedCamera(
        PlacementCamera.create(
            WorldPoint.create(x, 0.0, 0.0)!!, 0.0, 0.0, 0.0, 1.0,
            1920.0, 1080.0, 1.25, 2.2, 0.0, 0.0, 0.5, 3000.0,
        )!!, viewport, 1L, revision,
    )

    private fun aiming() = AndroidNightSphereState().apply {
        trackedFrame(world, viewport, 1L)
        update { beginAiming() }
        submit(world, submitted(revision = snapshot.value.alignmentRevision))
        aimAt(0.5f, 0.7f, viewport, 2L)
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
    fun pauseHidesRetainedImageUntilFreshCameraWithoutDiscardingTheLock() {
        val state = locked()
        val placement = state.snapshot.value.placement
        val clock = FrameClock()
        assertTrue(clock.accept(1_000L, 3L))
        fun report(status: TrackingStatus, covered: Boolean) {
            state.update { updateTracking(status) }
            assertEquals(covered, state.snapshot.value.coverCamera)
            assertEquals(placement, state.snapshot.value.placement)
        }
        report(TrackingStatus.INTERRUPTED, true)
        report(TrackingStatus.INITIALIZING, true)
        clock.invalidate()
        assertTrue(!clock.accept(1_000L, 4L))
        report(TrackingStatus.UNAVAILABLE, true)
        assertTrue(clock.accept(2_000L, 5L))
        report(TrackingStatus.LIMITED, false)
        report(TrackingStatus.RELOCALIZING, false)
        report(TrackingStatus.TRACKING, false)
        assertEquals(InteractionMode.LOCKED, state.snapshot.value.mode)
    }

    @Test
    fun placementIsLockedUntilExplicitWorldReset() {
        val state = aiming()
        val world = state.world
        state.submit(world, submitted(0.3, state.snapshot.value.alignmentRevision))
        val placement = assertNotNull(state.trackedFrame(world, viewport, 3L)!!.placement)
        val parameters = placement.parameters
        val foot = placement.center.yMeters - parameters.elevationOffsetMeters
        assertEquals(-SpherePlacement.EYE_HEIGHT_METERS, foot, 1e-6)
        assertEquals(parameters.diameterMeters * .5 * SphereProfile.CENTER_ABOVE_GROUND, parameters.elevationOffsetMeters, 1e-9)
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

    @Test
    fun roofsAndSkyAreRefusedAndTheNextGroundTapWorks() {
        val state = aiming()
        for (y in listOf(0.1f, 0.5f)) {
            state.aimAt(0.5f, y, viewport, 4L)
            val refused = state.trackedFrame(0, viewport, 5L)!!
            assertNull(refused.placement)
            assertTrue(refused.tapFailed)
        }
        state.aimAt(0.5f, 0.8f, viewport, 4L)
        assertNotNull(state.trackedFrame(0, viewport, 5L)!!.placement)
    }

    private fun locked() = aiming().apply {
        trackedFrame(world, viewport, 3L)
        update { lock() }
    }

    private fun AndroidNightSphereState.tap(x: Float = 0.5f): AndroidExperienceSnapshot {
        aimAt(x, 0.5f, viewport, 4L)
        return trackedFrame(world, viewport, 5L)!!
    }

    @Test
    fun editorTapsNeedCurrentFrameAndMatchingTool() {
        val state = locked()
        val placement = state.snapshot.value.placement
        state.guides(roof = true)
        state.aimAt(0.1f, 0.5f, viewport, 4L)
        assertEquals(0, state.trackedFrame(0, viewport.copy(rotation = 2), 5L)!!.roofline.count)
        assertEquals(1, state.tap(0.2f).roofline.count)
        val before = state.tap(0.8f).roofline
        state.guides(roof = true, selected = 0)
        val moved = state.tap(0.4f).roofline
        assertEquals(-1, state.snapshot.value.selected)
        assertEquals(2, moved.count)
        assertTrue(moved.vertex(0)!!.position != before.vertex(0)!!.position)
        assertTrue(state.update { undoRoofline() })
        assertEquals(before, state.snapshot.value.roofline)
        state.aimAt(0.1f, 0.5f, viewport, 4L)
        state.guides(spill = SpillSurface.FACADE)
        assertNull(state.trackedFrame(0, viewport, 5L)!!.facade)
        assertNotNull(state.tap().facade)
        state.guides(spill = SpillSurface.PAVEMENT)
        assertNotNull(state.tap().pavement)
        state.guides()
        assertEquals(placement, state.tap(0.8f).placement)
    }

    @Test
    fun realignmentRejectsCoveredAndLateFramesFromAPreviousAttempt() {
        val state = locked()
        val original = state.snapshot.value.placement
        assertTrue(state.align())
        val first = state.snapshot.value.alignmentRevision
        assertTrue(state.tap(0.7f).tapFailed)
        state.cancelEdit()
        assertTrue(state.align())
        state.submit(0, submitted(revision = first))
        assertEquals(original, state.tap(0.7f).placement)
        assertTrue(state.snapshot.value.aligning)
        state.submit(0, submitted(revision = state.snapshot.value.alignmentRevision))
        assertTrue(original != state.tap(0.7f).placement)
    }

    @Test
    fun correctionCancelInterruptionAndWorldResetInvalidateSelection() {
        val state = locked()
        val original = state.snapshot.value.placement
        assertTrue(state.align())
        state.aimAt(0.8f, 0.5f, viewport, 4L)
        state.cancelEdit()
        assertEquals(original, state.tap(0.1f).placement)
        assertTrue(state.align())
        state.aimAt(0.8f, 0.5f, viewport, 4L)
        state.update { updateTracking(TrackingStatus.INTERRUPTED) }
        assertTrue(!state.snapshot.value.aligning)
        assertEquals(original, state.trackedFrame(0, viewport, 6L)!!.placement)
        assertTrue(state.align())
        state.submit(0, submitted(revision = state.snapshot.value.alignmentRevision))
        assertTrue(original != state.tap(0.7f).placement)
        assertTrue(state.align())
        state.resetWorld()
        assertTrue(!state.snapshot.value.aligning)
        assertNull(state.snapshot.value.placement)
    }

    @Test
    fun recreatedWorldNeedsNewTrackedLandmarkEvenWithValidFile() {
        val directory = kotlin.io.path.createTempDirectory().toFile()
        try {
            val store = AndroidPreset(directory)
            assertTrue(!store.read().exists)
            val previous = locked()
            store.save(previous.update { capturePreset()!! })
            previous.update { style = NightSphereStyle.LIGHT_SHOW }
            store.save(previous.update { capturePreset()!! })
            directory.resolve("skyline.tmp").writeText("interrupted")
            val preset = AndroidPreset(directory).read().preset!!
            val fresh = AndroidNightSphereState()
            assertTrue(!fresh.align(preset))
            fresh.trackedFrame(0, viewport, 1L)
            assertTrue(fresh.align(preset))
            fresh.update { updateTracking(TrackingStatus.LIMITED) }
            assertEquals(InteractionMode.SCANNING, fresh.snapshot.value.mode)
            fresh.trackedFrame(0, viewport, 2L)
            assertTrue(fresh.align(preset))
            fresh.submit(0, submitted(2.0, fresh.snapshot.value.alignmentRevision))
            fresh.aimAt(0.5f, 0.5f, viewport, 3L)
            assertNull(fresh.trackedFrame(0, viewport, FRAME_TIMEOUT_NS + 2)!!.placement)
            assertTrue(fresh.snapshot.value.aligning)
            fresh.submit(0, submitted(2.0, fresh.snapshot.value.alignmentRevision))
            val restored = fresh.tap()
            assertEquals(InteractionMode.LOCKED, restored.mode)
            assertEquals(2.0, restored.placement!!.origin.xMeters)
            assertEquals(NightSphereStyle.LIGHT_SHOW, restored.style)
            assertTrue(!restored.aligning && !restored.paused)
            directory.resolve("skyline.json").writeText("bad")
            assertEquals(SavedScene(true, null), store.read())
            store.delete()
            assertTrue(!store.read().exists)
        } finally {
            directory.deleteRecursively()
        }
    }
}
