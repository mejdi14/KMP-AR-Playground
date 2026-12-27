package com.mejdi14.kmp_ar_playground

import kotlin.test.*

class HouseOutlineTest {
    private val width = 90
    private val rows = 110
    private val across = ShortArray(width * rows)
    private val down = ShortArray(width * rows)
    private val outline = HouseOutline(across, down, width, rows, 54.4, .0015, 20.0)

    // Both eaves are below the horizon. Neither eight-cell jamb makes the list of long edges.
    private fun face() {
        for (y in 56 until 80) {
            across[y * width + 20] = 80
            across[y * width + 68] = -80
        }
        for (x in 21..67) down[80 * width + x] = -80
        for (x in listOf(27, 51)) {
            for (y in 64..72) {
                across[y * width + x] = -80
                across[y * width + x + 9] = 80
            }
            for (c in x + 1..x + 8) {
                down[64 * width + c] = -80
                down[72 * width + c] = 80
            }
        }
    }

    private fun find() = outline.find(20, 56, 80, 68, 56, 80)

    @Test
    fun aSmallFaceNeedsAnIsolatedEaveOrTwoSlopes() {
        face()
        assertNull(find())
        for (x in 21..67) down[56 * width + x] = 80
        val flat = assertNotNull(find())
        assertTrue(flat.score in 55.0..100.0)
        assertEquals(1.0, flat.foot)
        for (x in 21..67) down[56 * width + x] = 0
        for (side in listOf(-1, 1)) {
            for (d in 1..23) {
                val i = (44 + d / 2) * width + 44 + d * side
                across[i] = (-40 * side).toShort()
                down[i] = 80
            }
            if (side == -1) assertNull(find())
        }
        assertTrue(assertNotNull(find()).roof >= .72)
    }

    @Test
    fun aFrontRoofCannotSupplyTheMissingGroundLine() {
        face()
        for (x in 21..67) down[56 * width + x] = 80
        for (x in 0 until width) down[80 * width + x] = -80
        assertNull(find())
        // The same foreground roof crosses dark trees on either side of the bright facade.
        for (x in 0 until width) if (x !in 20..68) down[80 * width + x] = 80
        assertNull(find())
        for (x in 0 until width) down[80 * width + x] = 0
        assertNull(find())
    }

    @Test
    fun neitherASparseCornerNorAnInconsistentHeightCanBeCompleted() {
        face()
        for (x in 21..67) down[56 * width + x] = 80
        assertNull(outline.find(20, 56, 80, 68, 45, 80))
        for (y in 64..72) across[y * width + 68] = 0
        assertNull(find())
        assertNull(outline.find(20, 56, 80, width, 56, 80))
    }
}
