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
    fun dimWallsAndRooflinesStillNeedContrastAboveNoise() {
        val wall = patch { x, _ -> if (x < 0) 18 else 21 }
        assertEquals(.5f, vote(wall, quiet = 2, dark = true))
        assertEquals(.5f, vote(wall))
        assertEquals(0f, vote(wall, quiet = 3, dark = true))
        assertEquals(.5f, vote(patch { _, y -> if (y < 0) 24 else 20 }, quiet = 3, dark = true))
        assertEquals(.5f, vote(patch { x, y -> if (x - y < 0) 21 else 18 }, dark = true))
        assertEquals(.5f, vote(patch { x, _ -> if (x < 0) 21 else 24 }, dark = true))
        assertEquals(0f, vote(patch { x, _ -> if (x < 0) 16 else 20 }, dark = true))
        assertEquals(0f, vote(patch { x, _ -> if (x < 0) 19 else 21 }, dark = true))
    }

    @Test
    fun deepShadowsNeedEvidenceOfUsableLumaBelowVideoBlack() {
        assertEquals(.5f, vote(patch { x, _ -> if (x < 0) 8 else 11 }, dark = true))
        assertEquals(.5f, vote(patch { x, y -> if (x - y < 0) 13 else 9 }, dark = true))
        val ambiguous = patch { x, _ -> if (x < 0) 12 else 15 }
        ambiguous[0] = (6 * 16).toShort()
        assertEquals(0f, vote(ambiguous, dark = true))
        // The same edge in a view with many unclipped shadow samples.
        for (i in ambiguous.indices) if (i % columns < 3) ambiguous[i] = (6 * 16).toShort()
        assertEquals(.5f, vote(ambiguous, dark = true))
        val clipped = patch { x, _ -> if (x < -3) 8 else if (x < 0) 16 else 20 }
        assertEquals(0f, vote(clipped, dark = true))
    }

    @Test
    fun neighboringProfilesCanResolveMildGrainAndBlur() {
        val grain = patch { x, y ->
            when {
                x < 0 -> 8
                x == 1 && y % 2 == 0 -> if (y % 4 == 0) 10 else 12
                else -> 11
            }
        }
        assertEquals(.5f, vote(grain, dark = true))
        assertEquals(0f, vote(grain, quiet = 3, dark = true))

        // The projected inner taps are 18.5 and 20.5, half a level inward on each side.
        val soft = patch { x, _ -> if (x < 0) 18 else 21 }
        for (row in 0 until rows) {
            val i = row * columns + columns / 2
            soft[i - 1] = (18 * 16 + 8).toShort()
            soft[i] = (19 * 16 + 8).toShort()
            soft[i + 1] = (20 * 16 + 8).toShort()
        }
        assertEquals(.5f, vote(soft, dark = true))
        assertEquals(0f, vote(soft, quiet = 3, dark = true))
    }

    @Test
    fun poolingCannotHideClippingGapsTextureOrReversals() {
        val wall = patch { x, _ -> if (x < 0) 8 else 12 }
        for (bad in listOf(-1, 0, 16, 90 * 16)) {
            wall[center + 3 * columns - 2] = bad.toShort()
            assertEquals(0f, vote(wall, dark = true))
        }
        val ramp = patch { x, _ -> 8 + x }
        assertEquals(0f, vote(ramp, dark = true))
        ramp[center + 3 * columns + 1] = (10 * 16).toShort()
        assertEquals(0f, vote(ramp, dark = true))
        assertEquals(0f, vote(patch { x, _ -> if (x <= 0) 22 else 26 }, dark = true))
        assertEquals(0f, vote(patch { x, y -> if ((x < 0) == (y == -4)) 12 else 8 }, dark = true))
        val rough = patch { x, y ->
            val grain = if ((x + y) % 2 == 0) 1 else -1
            if (x == 0) 10 else if (x < 0) 8 + grain else 12 + grain
        }
        assertEquals(0f, vote(rough, dark = true))
    }

    @Test
    fun widerSupportCanCarryOneGrainyProfileButNeverAReversal() {
        val wall = patch { x, _ -> if (x < 0) 18 else 21 }
        wall[center + 2 * columns + 1] = (20 * 16).toShort()
        assertEquals(.5f, vote(wall, dark = true))
        wall[center - 3 * columns + 1] = (20 * 16).toShort()
        assertEquals(0f, vote(wall, dark = true))
        assertEquals(0f, vote(patch { x, y -> if ((x < 0) == (y == 4)) 21 else 18 }, dark = true))
    }

    @Test
    fun dimTextureShadingAndIsolatedLightsDoNotCount() {
        assertEquals(0f, vote(patch { _, _ -> 20 }, dark = true))
        assertEquals(0f, vote(patch { x, y -> if ((x + y) % 2 == 0) 18 else 22 }, dark = true))
        assertEquals(0f, vote(patch { x, _ -> 21 + x }, dark = true))
        assertEquals(0f, vote(patch { x, _ -> if (x == 1) 25 else 18 }, dark = true))
        assertEquals(0f, vote(patch { x, y -> if (x in 0..2 && y in -2..2) 22 else 18 }, dark = true))
        // A bright point on an otherwise convincing boundary must not supply support.
        val wall = patch { x, _ -> if (x < 0) 18 else 21 }
        wall[center + 3 * columns] = (90 * 16).toShort()
        assertEquals(0f, vote(wall, dark = true))
    }

    @Test
    fun dimSupportCannotSkipMissingTapsOrWrapAtTheBorder() {
        for (offset in listOf(0, -columns, 4 * columns + 2, -3 * columns - 1)) {
            val wall = patch { x, _ -> if (x < 0) 18 else 21 }
            wall[center + offset] = -1
            assertEquals(0f, vote(wall, dark = true))
        }
        val wall = patch { x, _ -> if (x < 0) 18 else 21 }
        val faint = FaintEdges(wall, columns, rows, quiet = 0, dark = true)
        assertEquals(0f, faint.weight(center - columns, 96, 0))
        assertEquals(0f, faint.weight(center + columns, 96, 0))
        val roof = patch { _, y -> if (y < 0) 18 else 21 }
        val horizontal = FaintEdges(roof, columns, rows, quiet = 0, dark = true)
        assertEquals(0f, horizontal.weight(center - 3, 0, 96))
        assertEquals(.5f, horizontal.weight(center - 2, 0, 96))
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
