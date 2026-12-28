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
}
