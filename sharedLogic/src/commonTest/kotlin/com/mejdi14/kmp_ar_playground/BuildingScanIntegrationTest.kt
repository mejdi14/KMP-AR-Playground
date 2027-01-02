package com.mejdi14.kmp_ar_playground

import kotlin.math.*
import kotlin.test.*

class BuildingScanIntegrationTest {
    private val width = 200
    private val height = 160
    private val focal = 1 / SurveyMap.STEP

    private fun camera(view: Int, yaw: Double = 0.0) = PlacementCamera.create(
        WorldPoint.create(view * .009, 0.0, 0.0)!!, 0.0, sin(yaw / 2), 0.0, cos(yaw / 2),
        width.toDouble(), height.toDouble(), 2 * focal / width, 2 * focal / height, 0.0, 0.0, .5, 3000.0,
    )!!

    @Test
    fun onlyDistinctOriginsVoteAndTwoMissesResetAnUnsettledStep() {
        val map = SurveyMap(camera(0))
        val cell = SurveyMap.row(0.0).roundToInt() * SurveyMap.COLUMNS + SurveyMap.COLUMNS / 2
        fun add(view: Int, step: Int) {
            val image = ByteArray(width * height) { if (it % width < width / 2) 100 else (100 + step).toByte() }
            assertTrue(map.add(image, width, height, camera(view)))
        }
        add(0, 3)
        assertFalse(map.needs(camera(0, .5)))
        add(1, 3)
        assertEquals(16, map.across[cell].toInt())
        add(2, 0)
        add(3, 0)
        assertEquals(0, map.across[cell].toInt())
        for (i in 4..10) add(i, 3)
        assertEquals(56, map.across[cell].toInt())
        assertFalse(map.needs(camera(1, -.4)))
        add(11, 20)
        assertEquals(72, map.across[cell].toInt())
        add(12, 0)
        add(13, 0)
        assertEquals(72, map.across[cell].toInt())
    }

    @Test
    fun aSingleRowBelowTheHorizonNeedsTwoFindsAndSuppliesNoPillarsOrScale() {
        // A distant wall projects to the same pixels through this short sweep.
        val image = ByteArray(width * height) {
            val x = it % width
            val y = it / width
            when {
                x !in 50..149 || y !in 100..143 -> 80
                y in 116..126 && (x in 65..76 || x in 123..134) -> 50
                else -> 180.toByte()
            }
        }
        val surveyor = SiteSurveyor()
        fun survey(i: Int) = assertNotNull(surveyor.survey(image, width, height, camera(i)))
        for (i in 0..4) assertTrue(survey(i).walls.isEmpty())
        val confirmed = survey(5)
        val wall = confirmed.walls.single()
        assertTrue(wall.house && wall.pillars.isEmpty())
        assertTrue(wall.left.top < 0 && wall.score < WallFinder.MIN_SCORE)
        assertEquals(0.0, wall.storey)
        assertNull(confirmed.rowsEyeHeight)
        assertEquals(SurveyScale.ASSUMED, confirmed.measure(null).scale)
    }

    @Test
    fun hintsStayReadableUntilManualPlacementAndStreetLevelIsZero() {
        val scan = BlueprintScan()
        val view = camera(0)
        fun frame(seconds: Double) = scan.advance(view, seconds, reducedMotion = true)
        fun accept(samples: Int, dark: Boolean) {
            val blocks = SurveyMap.BLOCKS_ACROSS * SurveyMap.BLOCKS_DOWN
            scan.accept(SiteSurvey(view.origin, emptyList(), samples, dark, BooleanArray(blocks), BooleanArray(blocks), 0.0))
        }
        frame(0.0)
        accept(1, false)
        val move = frame(1.5).status
        assertEquals("Scanning the buildings", move)
        accept(2, true)
        assertEquals(move, frame(1.6).status)
        assertTrue("brighter" in frame(3.6).status)
        accept(10, false)
        assertEquals(move, frame(5.7).status, "The arrow gives the instructions")
        accept(11, false)
        assertEquals(BlueprintPhase.SCANNING, frame(9.1).phase, "Views still arrive")
        assertEquals(BlueprintPhase.SCANNING, frame(11.5).phase)
        val weak = frame(11.7)
        assertEquals(BlueprintPhase.WEAK, weak.phase)
        assertTrue("roof" in weak.status)
        assertNull(weak.slide)
        scan.correctFloor(0)
        assertEquals(0, scan.floor)
        assertEquals(1.5, scan.eyeHeightMeters)
        assertEquals("Scaled for floor 0", frame(11.8).basis)
    }
}
