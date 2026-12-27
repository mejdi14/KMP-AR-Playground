package com.mejdi14.kmp_ar_playground

import kotlin.test.Test
import kotlin.test.assertEquals

class FaintEdgesTest {
    private val columns = 13
    private val rows = 9
    private val center = rows / 2 * columns + columns / 2

    private fun patch(level: (Int, Int) -> Int) = ShortArray(rows * columns) {
        (16 * level(it % columns - columns / 2, it / columns - rows / 2)).toShort()
    }

    private fun vote(luma: ShortArray, quiet: Int = 0, dark: Boolean = false): Float {
        fun step(d: Int) = luma[center + d] + luma[center + 2 * d] - luma[center - d] - luma[center - 2 * d]
        return FaintEdges(luma, columns, rows, quiet, dark).weight(center, step(1), step(columns))
    }

    @Test
    fun faintCornersAndRooflinesContributeHalfAVote() {
        // Even the diagonal has magnitude below the hard cutoff of 10 * 16.
        assertEquals(.5f, vote(patch { x, _ -> if (x < 0) 100 else 103 }))
        assertEquals(.5f, vote(patch { _, y -> if (y < 0) 103 else 100 }))
        assertEquals(.5f, vote(patch { x, y -> if (x + y < 0) 100 else 103 }))
        assertEquals(.5f, vote(patch { x, y -> if (x - y < 0) 103 else 100 }))
    }

    @Test
    fun contrastMustStandOutAboveNoiseAndBlack() {
        val edge = patch { x, _ -> if (x < 0) 100 else 103 }
        assertEquals(0f, vote(edge, quiet = 4))
        assertEquals(0f, vote(edge, dark = true))
        assertEquals(0f, vote(patch { x, _ -> if (x < 0) 12 else 15 }))
        assertEquals(0f, vote(patch { x, _ -> if (x < 0) 100 else 101 }))
    }

    @Test
    fun noiseShadingAndReversedSupportDoNotCount() {
        assertEquals(0f, vote(patch { x, y -> if (x == 1 && y == 0) 107 else 100 }))
        assertEquals(0f, vote(patch { x, y -> if (x > 0 && y == 0) 103 else 100 }))
        assertEquals(0f, vote(patch { x, _ -> 100 + x }))
        assertEquals(0f, vote(patch { x, y -> if ((x < 0) == (y < 2)) 103 else 100 }))
    }

    @Test
    fun theWholeProfileMustBeInView() {
        for (offset in listOf(0, -columns, 1, 2 * columns - 2)) {
            val edge = patch { x, _ -> if (x < 0) 100 else 103 }
            edge[center + offset] = -1
            assertEquals(0f, vote(edge))
        }
        val edge = patch { x, y -> if (x + y < -2) 100 else 103 }
        val faint = FaintEdges(edge, columns, rows, quiet = 0, dark = false)
        // The central gradient fits two columns from the border, its diagonal support does not.
        assertEquals(0f, faint.weight(6 * columns + 2, 96, 96))
    }
}
