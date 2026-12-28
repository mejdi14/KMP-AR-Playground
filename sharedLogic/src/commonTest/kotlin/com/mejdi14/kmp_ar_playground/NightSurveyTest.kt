package com.mejdi14.kmp_ar_playground

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NightSurveyTest {
    @Test
    fun aBrightWallLeavesTimeForTheFaintOneBesideIt() {
        val progress = SurveyProgress()
        assertTrue(progress.needsMoreViews(1.0, 6, hasWalls = true, pendingWall = false))
        assertTrue(progress.needsMoreViews(3.1, 6, hasWalls = true, pendingWall = false))
        assertTrue(progress.needsMoreViews(3.3, 7, hasWalls = true, pendingWall = false))
        assertTrue(progress.needsMoreViews(5.2, 8, hasWalls = true, pendingWall = true))
        assertTrue(progress.needsMoreViews(7.1, 9, hasWalls = true, pendingWall = true))
        assertFalse(progress.needsMoreViews(8.0, 10, hasWalls = true, pendingWall = false))
        assertFalse(SurveyProgress().needsMoreViews(3.1, 12, hasWalls = true, pendingWall = false))
    }

    @Test
    fun onlyRecentProgressCanExtendTheScan() {
        val progress = SurveyProgress()
        assertFalse(progress.needsMoreViews(0.0, 0, hasWalls = false, pendingWall = false))
        assertFalse(progress.needsMoreViews(8.0, 7, hasWalls = false, pendingWall = false))
        assertTrue(progress.needsMoreViews(8.9, 8, hasWalls = false, pendingWall = true))
        assertTrue(progress.needsMoreViews(9.1, 8, hasWalls = false, pendingWall = true))
        assertFalse(progress.needsMoreViews(11.5, 8, hasWalls = false, pendingWall = true))
        assertTrue(progress.needsMoreViews(11.6, 10, hasWalls = true, pendingWall = true))
        assertFalse(progress.needsMoreViews(12.0, 11, hasWalls = true, pendingWall = true))
    }

    @Test
    fun unusableExposureDoesNotOutvoteDimGrass() {
        val ground = LawnEvidence(1, 10)
        repeat(12) {
            ground.observe(0, 19.9, 0.0) { _, _ -> error("Underexposed") }
            ground.observe(0, 235.0, 0.0) { _, _ -> error("Clipped") }
        }
        repeat(4) { ground.observe(0, 22.0, 4.0) { _, _ -> 8.0 } }
        assertFalse(ground.lawn(0))
        ground.observe(0, 22.0, 4.0) { _, _ -> 8.0 }
        assertTrue(ground.lawn(0))
        repeat(6) { ground.observe(0, 22.0, 4.0) { _, _ -> 0.0 } }
        assertFalse(ground.lawn(0))
    }

    @Test
    fun dimGrassNeedsConsistentColorAndSmoothGround() {
        val ground = LawnEvidence(4, 10)
        repeat(8) {
            ground.observe(0, 16.0, 0.0) { _, _ -> 20.0 }
            ground.observe(1, 21.0, 0.0) { _, _ -> 5.0 }
            ground.observe(2, 21.0, 0.0) { r, _ -> if (r == 1) 40.0 else 0.0 }
            ground.observe(3, 21.0, 7.0) { _, _ -> 20.0 }
        }
        for (block in 0..3) assertFalse(ground.lawn(block))
    }

    @Test
    fun threeBrightVotesStillSufficeInTenUsableViews() {
        val ground = LawnEvidence(1, 10)
        repeat(3) { ground.observe(0, 100.0, 100.0) { _, _ -> 19.5 } }
        repeat(7) { ground.observe(0, 100.0, 0.0) { _, _ -> 16.0 } }
        assertTrue(ground.lawn(0))
        ground.observe(0, 100.0, 150.0) { _, _ -> 20.0 }
        assertFalse(ground.lawn(0))
    }
}
