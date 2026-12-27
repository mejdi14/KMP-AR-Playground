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

    init {
        require(columns > 0 && rows > 0 && columns.toLong() * rows == luma.size.toLong())
    }

    /**
     * Call only below the strong cutoff. Apply the weight to the vote after checking
     * direction. Each distinct view then contributes at most half a unit.
     */
    fun weight(i: Int, x: Int, y: Int): Float {
        val strength = maxOf(abs(x), abs(y))
        if (strength < minimum || dark || i !in luma.indices || luma[i] <= 24 * 16) return 0f

        // Follow the edge two cells in either direction. Round the drift along the
        // dominant gradient axis to 0, 1 or 2 cells, so sloped rooflines stay in step.
        val across = abs(x) >= abs(y)
        val major = if (across) x else y
        val minor = if (across) y else x
        val drift = when {
            4 * abs(minor) < strength -> 0
            4 * abs(minor) < 3 * strength -> 1
            else -> 2
        }
        val reachX = if (across) 2 + drift else 2
        val reachY = if (across) 2 else 2 + drift
        val row = i / columns
        val column = i - row * columns
        if (column < reachX || column >= columns - reachX || row < reachY || row >= rows - reachY) return 0f

        // Orient all three profiles from dark to light. Check both axes used to
        // compute the original gradient, including the inner taps at the viewport edge.
        val normal = (if (across) 1 else columns) * (if (major > 0) 1 else -1)
        val other = if (across) columns else 1
        if (luma[i - other] < 0 || luma[i + other] < 0 ||
            luma[i - 2 * other] < 0 || luma[i + 2 * other] < 0
        ) return 0f
        val tangent = 2 * other - (if (minor > 0) drift else -drift) * normal
        if (!supports(i, normal, strength) ||
            !supports(i - tangent, normal, strength) ||
            !supports(i + tangent, normal, strength)
        ) return 0f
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
}
