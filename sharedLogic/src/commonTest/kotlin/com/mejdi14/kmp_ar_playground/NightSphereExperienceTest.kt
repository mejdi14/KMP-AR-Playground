package com.mejdi14.kmp_ar_playground

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NightSphereExperienceTest {
    private val origin = assertNotNull(WorldPoint.create(0.0, 0.0, 0.0))
    private val initial = SpherePlacement(
        origin,
        assertNotNull(WorldPoint.create(0.0, 0.0, -500.0)),
        PlacementParameters.DEFAULT,
    )
    private val adjusted = initial.copy(parameters = assertNotNull(PlacementParameters.create(500.0, 180.0, 0.0)))

    @Test
    fun placementRemainsFixedUntilTheUserStartsAdjusting() {
        val experience = NightSphereExperience()
        assertEquals(InteractionMode.SCANNING, experience.mode)
        assertEquals(TrackingStatus.INITIALIZING, experience.tracking)
        assertEquals(NightSphereStyle.BLUE_CHARACTER, experience.style)
        assertEquals(NightSphereSettings.DEFAULT, experience.settings)
        assertEquals(500.0, PlacementParameters.DEFAULT.distanceMeters)
        assertEquals(160.0, PlacementParameters.DEFAULT.diameterMeters)
        assertEquals(0.0, PlacementParameters.DEFAULT.elevationOffsetMeters)
        assertFalse(experience.place(initial))
        assertFalse(experience.beginAiming())
        assertFalse(experience.lock())

        experience.updateTracking(TrackingStatus.TRACKING)
        assertTrue(experience.beginAiming())
        assertEquals(InteractionMode.AIMING, experience.mode)
        assertFalse(experience.lock())
        assertTrue(experience.place(initial))
        assertEquals(InteractionMode.ADJUSTING, experience.mode)
        assertTrue(experience.lock())
        assertEquals(InteractionMode.LOCKED, experience.mode)
        assertFalse(experience.place(adjusted))
        assertFalse(experience.beginAiming())
        assertFalse(experience.updatePlacement(adjusted))
        assertFalse(experience.cancel())
        assertEquals(initial, experience.placement)

        assertTrue(experience.beginAdjusting())
        assertTrue(experience.updatePlacement(adjusted))
        assertTrue(experience.lock())
        assertEquals(adjusted, experience.placement)
    }

    @Test
    fun cancelDiscardsInitialPlacementAndRestoresAnyPriorLock() {
        val experience = NightSphereExperience()
        experience.updateTracking(TrackingStatus.TRACKING)
        assertTrue(experience.beginAiming())
        assertTrue(experience.place(initial))
        assertTrue(experience.cancel())
        assertEquals(InteractionMode.AIMING, experience.mode)
        assertNull(experience.placement)
        assertTrue(experience.cancel())
        assertEquals(InteractionMode.SCANNING, experience.mode)

        assertTrue(experience.beginAiming())
        assertTrue(experience.place(initial))
        assertTrue(experience.lock())
        assertTrue(experience.beginAdjusting())
        assertTrue(experience.updatePlacement(adjusted))
        experience.updateTracking(TrackingStatus.LIMITED)
        assertEquals(InteractionMode.RECOVERING, experience.mode)
        assertTrue(experience.cancel())
        assertEquals(initial, experience.placement)
        experience.updateTracking(TrackingStatus.TRACKING)
        assertEquals(InteractionMode.LOCKED, experience.mode)
    }

    @Test
    fun recoveryRetainsPlacementAndResumesThePreviousInteraction() {
        val experience = NightSphereExperience()
        experience.updateTracking(TrackingStatus.TRACKING)
        assertTrue(experience.beginAiming())
        experience.updateTracking(TrackingStatus.LIMITED)
        assertEquals(InteractionMode.RECOVERING, experience.mode)
        assertFalse(experience.place(initial))
        experience.updateTracking(TrackingStatus.TRACKING)
        assertEquals(InteractionMode.AIMING, experience.mode)

        assertTrue(experience.place(initial))
        experience.updateTracking(TrackingStatus.INTERRUPTED)
        assertEquals(InteractionMode.RECOVERING, experience.mode)
        assertFalse(experience.updatePlacement(adjusted))
        assertFalse(experience.lock())
        assertEquals(initial, experience.placement)
        experience.updateTracking(TrackingStatus.TRACKING)
        assertEquals(InteractionMode.ADJUSTING, experience.mode)

        assertTrue(experience.lock())
        experience.updateTracking(TrackingStatus.RELOCALIZING)
        assertEquals(InteractionMode.RECOVERING, experience.mode)
        assertFalse(experience.beginAdjusting())
        assertEquals(initial, experience.placement)
        experience.updateTracking(TrackingStatus.TRACKING)
        assertEquals(InteractionMode.LOCKED, experience.mode)
        assertEquals(initial, experience.placement)
    }

    @Test
    fun resetClearsTheTrackingWorldAndRetainsAppearancePreferences() {
        val experience = NightSphereExperience()
        val settings = assertNotNull(NightSphereSettings.create(0.0, 1.0, true))
        experience.settings = settings
        experience.style = NightSphereStyle.LIGHT_SHOW
        experience.updateTracking(TrackingStatus.TRACKING)
        assertTrue(experience.beginAiming())
        assertTrue(experience.place(initial))
        assertTrue(experience.lock())
        assertTrue(experience.beginAdjusting())
        assertTrue(experience.updatePlacement(adjusted))
        experience.updateTracking(TrackingStatus.UNAVAILABLE)

        assertFalse(experience.finishReset())
        assertTrue(experience.beginReset())
        assertEquals(InteractionMode.RESETTING, experience.mode)
        assertFalse(experience.beginReset())
        experience.updateTracking(TrackingStatus.TRACKING)
        assertEquals(TrackingStatus.INITIALIZING, experience.tracking)
        assertNull(experience.placement)
        assertFalse(experience.cancel())

        assertTrue(experience.finishReset())
        assertEquals(InteractionMode.SCANNING, experience.mode)
        assertFalse(experience.beginAiming())
        assertEquals(settings, experience.settings)
        assertEquals(NightSphereStyle.LIGHT_SHOW, experience.style)
        experience.updateTracking(TrackingStatus.TRACKING)
        assertTrue(experience.beginAiming())
        assertTrue(experience.place(initial))
        assertTrue(experience.cancel())
        assertNull(experience.placement)
    }

    @Test
    fun numericInputsRejectNonfiniteValuesAndEnforceInclusiveBounds() {
        for (invalid in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.MAX_VALUE)) {
            assertNull(WorldPoint.create(invalid, 0.0, 0.0))
            assertNull(WorldPoint.create(0.0, invalid, 0.0))
            assertNull(WorldPoint.create(0.0, 0.0, invalid))
            assertNull(PlacementParameters.create(invalid, 160.0, 0.0))
            assertNull(PlacementParameters.create(500.0, invalid, 0.0))
            assertNull(PlacementParameters.create(500.0, 160.0, invalid))
            assertNull(NightSphereSettings.create(invalid, 0.0, false))
            assertNull(NightSphereSettings.create(0.0, invalid, false))
        }

        with(PlacementParameters) {
            assertNotNull(create(MIN_DISTANCE_METERS, MIN_DIAMETER_METERS, MIN_ELEVATION_OFFSET_METERS))
            assertNotNull(create(MAX_DISTANCE_METERS, MAX_DIAMETER_METERS, MAX_ELEVATION_OFFSET_METERS))
            assertNotNull(create(NEARBY_MIN_DISTANCE_METERS, NEARBY_MIN_DIAMETER_METERS, 0.0))
            assertNull(create(NEARBY_MIN_DISTANCE_METERS - 0.01, 160.0, 0.0))
            assertNull(create(500.0, NEARBY_MIN_DIAMETER_METERS - 0.01, 0.0))
            assertNull(create(500.0, MAX_DIAMETER_METERS + 1.0, 0.0))
            assertNull(create(500.0, 160.0, MIN_ELEVATION_OFFSET_METERS - 1.0))
        }
        assertNull(NightSphereSettings.create(-0.1, 0.5, false))
        assertNull(NightSphereSettings.create(0.5, 1.1, false))
        assertNotNull(WorldPoint.create(WorldPoint.MAX_ABSOLUTE_METERS, -WorldPoint.MAX_ABSOLUTE_METERS, 0.0))
    }
}
