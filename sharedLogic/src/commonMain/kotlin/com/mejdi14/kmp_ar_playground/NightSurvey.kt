package com.mejdi14.kmp_ar_playground

import kotlin.math.min

/** Per scan. Only a new camera position can renew the time for another search. */
internal class SurveyProgress {
    companion object {
        // Seven half votes settle a faint edge. Searches at views eight and ten can then agree.
        const val FAINT_VIEWS = 10
        /** Recorded scans confirmed their first wall at 16 to 20 views. */
        const val USUAL_VIEWS = 18
        private const val PATIENCE_SECONDS = 9.0
        private const val RECENT_SECONDS = 2.5
        private const val LIMIT_SECONDS = 15.0
        /** For another building, once the first is confirmed. */
        private const val SECOND_SECONDS = 4.0
    }

    private var views = 0
    private var lastView = Double.NEGATIVE_INFINITY
    private var wallAt = Double.POSITIVE_INFINITY

    fun needsMoreViews(elapsed: Double, samples: Int, hasWalls: Boolean, pendingWall: Boolean): Boolean {
        if (samples > views) {
            views = samples
            lastView = elapsed
        }
        if (hasWalls) wallAt = min(wallAt, elapsed)
        // A bright wall can be confirmed at six even when most of the picture looks well lit.
        // After ten views only a new candidate awaiting its second search buys more time.
        return (pendingWall && elapsed < wallAt + SECOND_SECONDS || hasWalls && views < FAINT_VIEWS) && arriving(elapsed)
    }

    /** Without any wall, new views keep the scan going past its usual patience, up to the limit. */
    fun givesUp(elapsed: Double) = elapsed > PATIENCE_SECONDS && !arriving(elapsed)

    private fun arriving(elapsed: Double) = elapsed - lastView < RECENT_SECONDS && elapsed < LIMIT_SECONDS
}

/** One observation per fully projected block and distinct, color-bearing camera view. */
internal class LawnEvidence(blocks: Int, private val side: Int) {
    private val usable = ByteArray(blocks)
    private val grass = ByteArray(blocks)
    private val brightGrass = ByteArray(blocks)

    /**
     * Mean and variance use eight-bit luma. Without range metadata, leave four levels
     * above video black for color, even when edges can still be recovered below it.
     * Properly exposed rough or neutral ground counts against grass.
     */
    inline fun observe(
        block: Int, mean: Double, variance: Double,
        noinline refused: ((LawnCheck, Double, Double) -> Unit)? = null, green: (Int, Int) -> Double,
    ) {
        if (mean !in 20.0..234.0) {
            refused?.invoke(LawnCheck.UNLIT, mean, if (mean < 20) 20.0 else 234.0)
            return
        }
        usable[block]++
        val rough = .12 * mean
        if (variance > rough * rough) {
            refused?.invoke(LawnCheck.ROUGH, variance, rough * rough)
            return
        }

        // A two-code Cb/Cr bias on gray contributes five, enough to pass a ratio alone.
        val threshold = maxOf(6.0, .17 * mean)
        var sum = 0.0
        var supporting = 0
        for (r in 1 until side step 2) for (c in 1 until side step 2) {
            val value = green(r, c)
            sum += value
            if (value > threshold) supporting++
        }
        val taps = (side / 2) * (side / 2)
        if (sum <= taps * threshold) {
            refused?.invoke(LawnCheck.NOT_GREEN, sum / taps, threshold)
            return
        }
        if (mean < 25) {
            // A few saturated pixels cannot establish the color of a dim block.
            if (supporting < .7 * taps) {
                refused?.invoke(LawnCheck.PATCHY_GREEN, supporting.toDouble() / taps, .7)
                return
            }
        } else {
            brightGrass[block]++
        }
        grass[block]++
    }

    fun lawn(block: Int): Boolean {
        val votes = grass[block].toInt()
        val views = usable[block].toInt()
        // Allow a curtain to wash out some bright views. Require more agreement in shadow.
        return if (brightGrass[block] >= 3) votes >= .3 * views else votes >= 5 && 2 * votes >= views
    }
}
