package com.mejdi14.kmp_ar_playground

import kotlin.math.*

/**
 * Additional evidence for a low wall with too few storeys for a reliable period.
 * Reuse one instance per finder, serially. The arrays are the signed panorama steps.
 * Call only after verifying a distinct foot and two plumb corners reaching that foot.
 */
internal class HouseEvidence(
    private val across: ShortArray, private val down: ShortArray,
    private val columns: Int, private val rows: Int, private val agree: Double,
    private val step: Double = .0015, private val horizon: Double = .52 / step, private val explain: Boolean = false,
) {
    companion object {
        private const val MAX_WIDTH = 520
        private const val MAX_HEIGHT = 240
        private const val MAX_PAIRS = 96
        private const val MAX_PEAKS = 64
    }

    /** Distance between window centres in cells, and weaker roof slope support (zero for verified eaves). */
    class Match(val windowSpan: Int, val gable: Double)

    init {
        require(columns > 0 && rows > 0 && columns.toLong() * rows == across.size.toLong() && down.size == across.size)
        require(horizon.isFinite() && agree > 0 && step > 0 && step * MAX_WIDTH < PI / 2)
    }

    // A level line on the panorama interpolates with sine weights. Offsets below are local to the wall.
    private val sine = DoubleArray(MAX_WIDTH + 1) { sin(it * step) }
    private val top = DoubleArray(MAX_WIDTH + 1)
    private val height = DoubleArray(MAX_WIDTH + 1)
    private val cuts = intArrayOf(6, 3, 9, 5, 7, 2, 10, 4, 8, 1, 11)
    /** Why the last [find] failed, for reports. Null when only the roof was missing. */
    var fault: WallFault? = null
        private set
    private var left = 0
    private var width = 0

    /** Coordinates in cells, rows increasing downwards. [roofed] requires a strong, isolated eave. */
    fun find(
        left: Int, leftTop: Int, leftFoot: Int, right: Int, rightTop: Int, rightFoot: Int, roofed: Boolean,
    ): Match? {
        if (left < 0 || right <= left || right >= columns || right - left !in 32..MAX_WIDTH ||
            leftTop !in 0 until leftFoot || rightTop !in 0 until rightFoot || leftFoot > rows || rightFoot > rows ||
            leftFoot - leftTop !in 20..MAX_HEIGHT || rightFoot - rightTop !in 20..MAX_HEIGHT
        ) return miss(WallCheck.HOUSE_OUTSIDE, left.toDouble(), 0.0)
        fault = null
        this.left = left
        width = right - left
        // y = (horizon - slope / step). Account for curvature as well as foreshortening.
        for (x in 0..width) {
            val a = sine[width - x] / sine[width]
            val b = sine[x] / sine[width]
            top[x] = horizon + (leftTop - horizon) * a + (rightTop - horizon) * b
            height[x] = (leftFoot - leftTop) * a + (rightFoot - rightTop) * b
            if (!top[x].isFinite() || top[x] < 0 || top[x] + height[x] > rows) {
                return if (top[x] + height[x] > rows) miss(WallCheck.HOUSE_OUTSIDE, top[x] + height[x], rows.toDouble())
                else miss(WallCheck.HOUSE_OUTSIDE, top[x], 0.0)
            }
        }
        val span = windows()
        if (span == 0) return null
        fault = null
        if (roofed) return Match(span, 0.0)
        val gable = gable()
        return if (gable > 0) Match(span, gable) else null
    }

    private fun miss(check: WallCheck, value: Double, limit: Double): Match? {
        if (explain) fault = WallFault(check, value, limit)
        return null
    }

    private fun plumb(x: Int, y: Int): Int {
        val i = y * columns + left + x
        val gx = across[i].toInt()
        return if (abs(gx) >= agree && abs(gx) > 2 * abs(down[i].toInt())) gx else 0
    }

    private class Opening(val centre: Int, val width: Int, val head: Double, val sill: Double, val sign: Int)

    /** Search a few level cuts, so a short jamb need not make the global list of long corners. */
    private fun windows(): Int {
        var pairs = 0
        var single = false
        val found = mutableListOf<Opening>()
        for (cut in cuts) {
            found.clear()
            val level = cut / 12.0
            var previous = 0
            var sign = 0
            var x = 4
            while (x <= width - 4) {
                val start = x
                val edge = plumb(x, row(x, level))
                x++
                if (edge == 0) continue
                val direction = if (edge > 0) 1 else -1
                while (x <= width - 4 && plumb(x, row(x, level)) * direction > 0) x++
                val centre = (start + x - 1) / 2
                val separation = centre - previous
                if (sign == -direction && separation >= 6 && separation <= .32 * width) {
                    if (++pairs > MAX_PAIRS) {
                        miss(WallCheck.HOUSE_CLUTTERED, pairs.toDouble(), MAX_PAIRS.toDouble())
                        return 0
                    }
                    val next = opening(previous, centre, level, sign)
                    if (next != null) {
                        for (other in found) {
                            val span = next.centre - other.centre
                            if (span >= .25 * width && aligned(other, next)) return span
                            if (explain) mismatch(other, next).let { if (it.check >= (fault?.check ?: it.check)) fault = it }
                        }
                        found += next
                        single = true
                    }
                }
                sign = direction
                previous = centre
            }
        }
        if (fault == null) miss(WallCheck.HOUSE_WINDOWS_FEW, if (single) 1.0 else 0.0, 2.0)
        return 0
    }

    /** What keeps two openings from being one row of windows. For reports only. */
    private fun mismatch(a: Opening, b: Opening): WallFault {
        val span = (b.centre - a.centre).toDouble() / width
        if (span < .25) return WallFault(WallCheck.HOUSE_WINDOWS_CLOSE, span, .25)
        if (a.sign != b.sign) return WallFault(WallCheck.HOUSE_WINDOWS_CONTRAST, 1.0, 2.0)
        val gap = b.centre - a.centre - (a.width + b.width) / 2
        val least = max(5, min(a.width, b.width) / 2)
        if (gap < least) return WallFault(WallCheck.HOUSE_WINDOWS_JOINED, gap.toDouble(), least.toDouble())
        val offset = max(abs(a.head - b.head), abs(a.sill - b.sill))
        val tolerance = .035 + 1.5 / min(height[a.centre], height[b.centre])
        if (offset > tolerance) return WallFault(WallCheck.HOUSE_WINDOWS_UNEVEN, offset, tolerance)
        val ratio = a.width * height[b.centre].pow(2) / (b.width * height[a.centre].pow(2))
        return WallFault(WallCheck.HOUSE_WINDOWS_UNLIKE, ratio, if (ratio < .48) .48 else 2.1)
    }

    private fun aligned(a: Opening, b: Opening): Boolean {
        val gap = b.centre - a.centre - (a.width + b.width) / 2
        if (a.sign != b.sign || gap < max(5, min(a.width, b.width) / 2)) return false
        // Apparent bay width scales with inverse distance squared on a plane viewed obliquely.
        val ratio = a.width * height[b.centre].pow(2) / (b.width * height[a.centre].pow(2))
        val tolerance = .035 + 1.5 / min(height[a.centre], height[b.centre])
        return ratio in .48..2.1 && abs(a.head - b.head) <= tolerance && abs(a.sill - b.sill) <= tolerance
    }

    private fun row(x: Int, fraction: Double) = (top[x] + fraction * height[x]).roundToInt()

    /** Trace a jamb on both sides of the cut. Allow a single missed cell, but no broken chains. */
    private fun end(x: Int, y: Int, step: Int, sign: Int): Int {
        var last = y
        var hits = 1
        var r = y + step
        while (r >= top[x] && r < top[x] + height[x] && abs(r - last) <= 2) {
            if (plumb(x, r) * sign > 0) {
                last = r
                hits++
            }
            r += step
        }
        return if (hits >= .8 * (abs(last - y) + 1)) last else -1
    }

    private fun opening(a: Int, b: Int, level: Double, sign: Int): Opening? {
        val ay = row(a, level)
        val by = row(b, level)
        val headA = (end(a, ay, -1, sign) - top[a]) / height[a]
        val headB = (end(b, by, -1, -sign) - top[b]) / height[b]
        val sillA = (end(a, ay, 1, sign) - top[a]) / height[a]
        val sillB = (end(b, by, 1, -sign) - top[b]) / height[b]
        val size = min(height[a], height[b])
        if (abs(headA - headB) * size > 3 || abs(sillA - sillB) * size > 3) return null
        val head = (headA + headB) / 2
        val sill = (sillA + sillB) / 2
        val length = (sill - head) * size
        if (min(head, 1 - sill) * size < max(4.0, .08 * size) || sill - head !in 0.12..0.65 ||
            length < 5.5 || (b - a) / length !in .3..2.5
        ) return null

        // Require independent lintel and sill edges, with the same inside/outside contrast as the
        // jambs. Repeated stripes through the pane are more likely to be shutters or railings.
        var heads = 0
        var sills = 0
        for (x in a + 2..b - 2) {
            if (horizontal(x, head) == sign) heads++
            if (horizontal(x, sill) == -sign) sills++
        }
        val n = b - a - 3
        if (min(heads, sills) < .65 * n) return null
        var striped = 0
        for (k in 1..3) {
            val x = a + k * (b - a) / 4
            var previous = 0
            var edges = 0
            for (y in row(x, head) + 2..row(x, sill) - 2) {
                val gy = down[y * columns + left + x].toInt()
                val current = if (abs(gy) >= agree) gy.sign else 0
                if (current != 0 && current != previous) edges++
                previous = current
            }
            if (edges >= 3) striped++
        }
        if (striped >= 2) return null
        // Reject rails shared across several apparent openings.
        if (horizontal(a - 4, head) == sign && horizontal(b + 4, head) == sign ||
            horizontal(a - 4, sill) == -sign && horizontal(b + 4, sill) == -sign
        ) return null
        return Opening((a + b) / 2, b - a, head, sill, sign)
    }

    private fun horizontal(x: Int, level: Double): Int {
        val next = min(x + 1, width)
        val prev = max(x - 1, 0)
        val fall = ((top[next] - top[prev]) + level * (height[next] - height[prev])) / (next - prev)
        return normal(x, row(x, level), fall)
    }

    /** Strongest settled edge normal to a line with the given downward slope. */
    private fun normal(x: Int, y: Int, fall: Double): Int {
        var best = 0.0
        for (r in max(0, y - 2)..min(rows - 1, y + 2)) {
            val i = r * columns + left + x
            val gx = across[i].toDouble()
            val gy = down[i].toDouble()
            val along = gy - gx * fall
            val cross = gx + gy * fall
            if (abs(along) > abs(best) && along * along > 3 * cross * cross) best = along
        }
        if (best * best < agree * agree * (1 + fall * fall)) return 0
        return if (best > 0) 1 else -1
    }

    /**
     * A ridge above the midpoint of the wall projects closer to the shorter corner.
     * Allow some asymmetry. Propose rises from the middle of the longer flank, since
     * the peak itself can be lost where the two edge directions cancel.
     */
    private fun gable(): Double {
        val mid = atan2(height[0] * sine[width], height[width] + height[0] * cos(width * step))
        val centre = (mid / step).roundToInt()
        val maximum = min(.65 * width, 1.2 * min(height[0], height[width])).toInt()
        val minimum = max(8, width / 10)
        var peaks = 0
        for (k in 0..12) {
            val offset = (k + 1) / 2 * max(1, width / 60)
            val peak = centre + if (k % 2 == 0) offset else -offset
            if (peak !in width / 4..width * 3 / 4) continue
            val start = if (peak >= width - peak) 0 else width
            val probe = (start + peak) / 2
            val scale = sine[abs(probe - start)] / sine[abs(peak - start)]
            for (rise in minimum..min(maximum, top[peak].toInt()) step 2) {
                val y = (top[probe] - rise * scale).roundToInt()
                val fall = (top[peak] - rise - top[start]) / (peak - start)
                val sign = normal(probe, y, fall)
                if (sign == 0) continue
                if (++peaks > MAX_PEAKS) return 0.0
                val first = flank(start, peak, rise, sign)
                if (first == 0.0) continue
                val second = flank(width - start, peak, rise, sign)
                if (second > 0) return min(first, second)
            }
        }
        return 0.0
    }

    /** Follow each flank from corner to ridge, comparing it with parallel lines in the same patch. */
    private fun flank(start: Int, peak: Int, rise: Int, sign: Int): Double {
        val run = abs(peak - start)
        val direction = if (start == 0) 1 else -1
        val scale = rise / sine[run]
        val samples = min(24, run - 1)
        var near = 0
        var hits = 0
        var ends = 0
        for (k in 1..samples) {
            val d = (k * run) / (samples + 1)
            val x = start + direction * d
            val y = (top[x] - scale * sine[d]).roundToInt()
            val fall = (top[x + 1] - top[x - 1] - direction * scale * (sine[d + 1] - sine[d - 1])) / 2
            if (normal(x, y, fall) == sign) {
                hits++
                if (k <= 1 + samples / 5) ends = ends or 1
                if (k >= samples - samples / 5) ends = ends or 2
            }
            if (normal(x, y - 6, fall) != 0) near++
            if (normal(x, y + 6, fall) != 0) near++
        }
        if (ends != 3 || hits < .72 * samples || hits - .5 * near < .4 * samples) return 0.0
        return hits.toDouble() / samples
    }
}
