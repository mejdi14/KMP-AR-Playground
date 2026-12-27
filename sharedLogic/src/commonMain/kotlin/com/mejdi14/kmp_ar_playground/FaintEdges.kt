package com.mejdi14.kmp_ar_playground

import kotlin.math.abs

/**
 * One projected view. Luma and steps are in sixteenths, [quiet] is the lower quartile
 * of absolute step sums in whole levels. Missing projections have negative luma.
 */
internal class FaintEdges(
    private val luma: ShortArray,
    private val columns: Int,
    private val rows: Int,
    quiet: Int,
    private val dark: Boolean,
) {
    // At least two levels between the two-cell means, more in grainy views.
    private val minimum = maxOf(4, 2 * quiet) * 16
    // In shadow require one extra level of mean contrast above this noise floor.
    private val dimMinimum = minimum + 2 * 16

    init {
        require(columns > 0 && rows > 0 && columns.toLong() * rows == luma.size.toLong())
    }

    /**
     * Call only below the strong cutoff. Apply the weight to the vote after checking
     * direction. Each distinct view then contributes at most half a unit.
     */
    fun weight(i: Int, x: Int, y: Int): Float {
        val strength = maxOf(abs(x), abs(y))
        if (strength < minimum || i !in luma.indices) return 0f
        val dim = luma[i] <= 24 * 16
        if (dim) {
            if (strength < dimMinimum || luma[i] <= BLACK) return 0f
        } else if (dark) return 0f // Bright islands in an otherwise dark view.

        // Bound the furthest rounded tangent offset plus two taps along the normal.
        val across = abs(x) >= abs(y)
        val major = if (across) x else y
        val minor = if (across) y else x
        val reach = if (dim) DIM_RADIUS else 2
        val drift = when {
            dim -> (reach * abs(minor) + strength / 2) / strength
            4 * abs(minor) < strength -> 0
            4 * abs(minor) < 3 * strength -> 1
            else -> 2
        }
        val reachX = if (across) 2 + drift else reach
        val reachY = if (across) reach else 2 + drift
        val row = i / columns
        val column = i - row * columns
        if (column < reachX || column >= columns - reachX || row < reachY || row >= rows - reachY) return 0f

        // Orient profiles from dark to light. Check both axes used to
        // compute the original gradient, including the inner taps at the viewport edge.
        val normal = (if (across) 1 else columns) * (if (major > 0) 1 else -1)
        val other = if (across) columns else 1
        val floor = if (dim) BLACK else -1
        if (luma[i - other] <= floor || luma[i + other] <= floor ||
            luma[i - 2 * other] <= floor || luma[i + 2 * other] <= floor
        ) return 0f
        if (dim) return dimWeight(i, normal, other, minor, strength)

        val tangent = 2 * other - (if (minor > 0) drift else -drift) * normal
        if (!supports(i, normal, strength) ||
            !supports(i - tangent, normal, strength) ||
            !supports(i + tangent, normal, strength)
        ) return 0f
        return .5f
    }

    private fun dimWeight(i: Int, normal: Int, other: Int, minor: Int, strength: Int): Float {
        val low = luma[i - normal] + luma[i - 2 * normal]
        val high = luma[i + normal] + luma[i + 2 * normal]
        var noisy = false
        for (offset in -DIM_RADIUS..DIM_RADIUS) {
            // Round each offset independently so a shallow slope doesn't drift off the edge.
            val shift = offset * minor
            val drift = (shift + (if (shift < 0) -strength else strength) / 2) / strength
            val j = i + offset * other - drift * normal
            val a = luma[j - 2 * normal].toInt()
            val b = luma[j - normal].toInt()
            val mid = luma[j].toInt()
            val c = luma[j + normal].toInt()
            val d = luma[j + 2 * normal].toInt()
            if (a <= BLACK || b <= BLACK || mid <= BLACK || c <= BLACK || d <= BLACK) return 0f

            // Both sides must track the same surfaces to within half the central
            // contrast. The transition cell may be interpolated, but not a spike.
            if (2 * abs(a + b - low) > strength || 2 * abs(c + d - high) > strength ||
                mid < minOf(a, b) - 16 || mid > maxOf(c, d) + 16
            ) return 0f
            val step = c + d - a - b
            val variation = abs(b - a) + abs(d - c)
            if (2 * step < strength || step <= variation) return 0f
            // Allow one grainy neighbor, never a reversal, gap or noisy center.
            if (step < dimMinimum || step <= 3 * variation) {
                if (offset == 0 || noisy) return 0f
                noisy = true
            }
        }
        return .5f
    }

    private fun supports(i: Int, stride: Int, strength: Int): Boolean {
        val a = luma[i - 2 * stride].toInt()
        val b = luma[i - stride].toInt()
        val c = luma[i + stride].toInt()
        val d = luma[i + 2 * stride].toInt()
        if (a < 0 || b < 0 || c < 0 || d < 0 || luma[i] < 0) return false
        val step = c + d - a - b
        if (step < minimum || 2 * step < strength || step > 2 * strength) return false
        // A smooth ramp has exactly three times as much step as within-side variation.
        // Require a sharper transition to exclude shading, single spikes and rough texture.
        return step > 3 * (abs(b - a) + abs(d - c))
    }

    private companion object {
        // Treat video-range black as clipped even when the camera range is unknown.
        const val BLACK = 16 * 16
        const val DIM_RADIUS = 4
    }
}
