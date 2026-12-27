package com.mejdi14.kmp_ar_playground

import kotlin.math.roundToInt
import kotlin.test.*

class HouseEvidenceTest {
    private val columns = 120
    private val rows = 120
    private val across = ShortArray(columns * rows)
    private val down = ShortArray(columns * rows)
    private val evidence = HouseEvidence(across, down, columns, rows, 54.4, horizon = 80.0)

    // The caller has already checked the outside corners, foot and (unless requested) roofline.
    private fun find(roofed: Boolean = true) = evidence.find(10, 50, 110, 110, 50, 110, roofed)

    private fun rail(a: Int, b: Int, y: Int, sign: Int) {
        for (x in a..b) down[y * columns + x] = (80 * sign).toShort()
    }

    private fun window(a: Int, b: Int, head: Int = 68, sill: Int = 92, sign: Int = -1) {
        for (r in head..sill) {
            across[r * columns + a] = (80 * sign).toShort()
            across[r * columns + b] = (-80 * sign).toShort()
        }
        rail(a + 1, b - 1, head, sign)
        rail(a + 1, b - 1, sill, -sign)
    }

    private fun slope(side: Int, sign: Int) {
        for (d in 1..49) {
            val x = 60 + side * d
            val y = (20 + .6 * d).roundToInt()
            across[y * columns + x] = (-48 * side * sign).toShort()
            down[y * columns + x] = (80 * sign).toShort()
        }
    }

    @Test
    fun twoOpeningsInOneRowSupportEitherContrast() {
        for (sign in listOf(1, -1)) {
            window(24, 40, sign = sign)
            window(80, 96, sign = sign)
            val match = assertNotNull(find())
            assertEquals(56, match.windowSpan)
            assertEquals(0.0, match.gable)
            assertNull(find(roofed = false))
        }
    }

    @Test
    fun foreshortenedWindowsAlignInWallCoordinates() {
        window(20, 36, 69, 91)
        window(85, 95, 71, 89)
        assertNotNull(evidence.find(10, 50, 110, 110, 60, 100, true))
    }

    @Test
    fun gableNeedsBothSlopesOfOneContrastAndWindowEvidence() {
        slope(-1, 1)
        slope(1, 1)
        assertNull(find(false))
        window(24, 40)
        assertNull(find(false))
        window(80, 96)
        assertTrue(assertNotNull(find(false)).gable >= .72)
        slope(1, 0)
        assertNull(find(false))
        slope(1, -1)
        assertNull(find(false))
        slope(-1, -1)
        assertNotNull(find(false))
    }

    @Test
    fun separateBoxesMustShareHeadAndSillAndEndBeforeTheFoot() {
        window(24, 40)
        assertNull(find())
        window(80, 96, 78, 102)
        assertNull(find())
        across.fill(0)
        down.fill(0)
        window(24, 40, 78, 109)
        window(80, 96, 78, 109)
        assertNull(find())
    }

    @Test
    fun neitherFenceRailsNorShutterSlatsAreWindows() {
        window(24, 40)
        window(80, 96)
        rail(10, 110, 68, -1)
        rail(10, 110, 92, 1)
        assertNull(find())
        down.fill(0)
        window(24, 40)
        window(80, 96)
        for (y in 71..89 step 4) {
            rail(25, 39, y, 1)
            rail(81, 95, y, 1)
        }
        assertNull(find())
    }

    @Test
    fun unsettledOrOutOfBoundsEdgesGiveNoSupport() {
        window(24, 40)
        window(80, 96)
        for (i in across.indices) across[i] = (across[i] / 2).toShort()
        assertNull(find())
        assertNull(evidence.find(-1, 50, 110, 110, 50, 110, true))
        assertNull(evidence.find(10, 50, 110, 120, 50, 110, true))
        assertNull(evidence.find(10, 50, 110, 110, 50, 121, true))
    }
}
