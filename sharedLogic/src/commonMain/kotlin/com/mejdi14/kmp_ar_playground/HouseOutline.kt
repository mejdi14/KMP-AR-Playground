package com.mejdi14.kmp_ar_playground

import kotlin.math.*

/** Check the outline at the observed ends of two plumb runs. Never extend a run to make it fit. */
internal class HouseOutline(
    private val across: ShortArray, private val down: ShortArray,
    private val columns: Int, private val rows: Int, private val agree: Double,
    private val step: Double, private val horizon: Double,
    private val refused: ((WallCheck, Double, Double) -> Unit)? = null,
) {
    companion object {
        const val MAX_WIDTH = 520
        val HEIGHT = 20..240
        private const val PROBES = 48
        private const val OUTSIDE = 12
    }

    class Match(val roof: Double, val foot: Double, val score: Double)

    private val details = HouseEvidence(across, down, columns, rows, agree, step, horizon, explain = refused != null)
    private val sine = DoubleArray(MAX_WIDTH + OUTSIDE + 1) { sin(it * step) }
    /** Why [line] failed. Only filled in for reports. */
    private var fault: WallFault? = null

    /** Cell coordinates, with [leftFoot] and [rightFoot] just past the last plumb cell. */
    fun find(left: Int, leftTop: Int, leftFoot: Int, right: Int, rightTop: Int, rightFoot: Int): Match? {
        val width = right - left
        val a = leftFoot - leftTop
        val b = rightFoot - rightTop
        if (left < 1 || right >= columns - 1 || width !in 32..MAX_WIDTH ||
            min(leftTop, rightTop) < 0 || max(leftFoot, rightFoot) > rows || a !in HEIGHT || b !in HEIGHT
        ) return if (refused == null) null else outside(left, right, min(leftTop, rightTop), max(leftFoot, rightFoot), a, b)

        // On level ground, height divided by the drop from the horizon is the same at each end.
        val dropA = leftFoot - horizon
        val dropB = rightFoot - horizon
        val skew = max(abs(leftFoot - rightFoot), abs(leftTop - rightTop))
        if (min(dropA, dropB) * step < .03 || skew > width) {
            return if (min(dropA, dropB) * step < .03) refuse(WallCheck.HOUSE_FOOT_HIGH, min(dropA, dropB) * step, .03)
            else refuse(WallCheck.HOUSE_EDGE_ON, skew.toDouble(), width.toDouble())
        }
        val heightA = a / dropA
        val heightB = b / dropB
        if (abs(heightA - heightB) > .05 * (1 + max(heightA, heightB))) {
            return refuse(WallCheck.HOUSE_HEIGHTS_DIFFER, abs(heightA - heightB), .05 * (1 + max(heightA, heightB)))
        }

        val corners = min(support(left, leftTop, leftFoot), support(right, rightTop, rightFoot))
        if (corners < .8) return refuse(WallCheck.HOUSE_CORNERS_BARE, corners, .8)
        val base = line(left, leftFoot, width, rightFoot, ground = true) ?: return refuse(fault)
        val eave = line(left, leftTop, width, rightTop, ground = false)
        val match = details.find(left, leftTop, leftFoot, right, rightTop, rightFoot, eave != null)
            ?: return refuse(details.fault ?: fault) // No gable either, so say why the eave failed.

        // Use fractions for small faces. Even a perfect match ranks below a full wall (120).
        val roof = eave?.fraction ?: match.gable
        val score = 25 * corners + 30 * base.margin + 30 * (eave?.margin ?: roof) +
            15.0 * match.windowSpan / width
        if (score < 55) return refuse(WallCheck.HOUSE_WEAK_SCORE, score, 55.0)
        return Match(roof, base.fraction, score)
    }

    private fun refuse(check: WallCheck, value: Double, limit: Double): Match? {
        refused?.invoke(check, value, limit)
        return null
    }

    private fun refuse(fault: WallFault?): Match? = fault?.let { refuse(it.check, it.value, it.limit) }

    private fun outside(left: Int, right: Int, top: Int, foot: Int, a: Int, b: Int): Match? {
        fun refuse(check: WallCheck, value: Int, limit: Int) = refuse(check, value.toDouble(), limit.toDouble())
        val width = right - left
        val height = if (a !in HEIGHT) a else b
        return when {
            width !in 32..MAX_WIDTH -> refuse(WallCheck.HOUSE_WIDTH, width, if (width < 32) 32 else MAX_WIDTH)
            height !in HEIGHT -> refuse(WallCheck.HOUSE_HEIGHT, height, if (height < HEIGHT.first) HEIGHT.first else HEIGHT.last)
            left < 1 -> refuse(WallCheck.HOUSE_OUTSIDE, left, 1)
            right >= columns - 1 -> refuse(WallCheck.HOUSE_OUTSIDE, right, columns - 2)
            top < 0 -> refuse(WallCheck.HOUSE_OUTSIDE, top, 0)
            else -> refuse(WallCheck.HOUSE_OUTSIDE, foot, rows)
        }
    }

    private fun broken(check: WallCheck, value: Double, limit: Double): Line? {
        if (refused != null) fault = WallFault(check, value, limit)
        return null
    }

    private fun support(x: Int, top: Int, foot: Int): Double {
        var hits = 0
        for (r in top until foot) {
            val i = r * columns + x
            for (p in i - 1..i + 1) {
                val gx = abs(across[p].toInt())
                if (gx >= agree && gx > 2 * abs(down[p].toInt())) {
                    hits++
                    break
                }
            }
        }
        return hits.toDouble() / (foot - top)
    }

    private class Line(val fraction: Double, val margin: Double)

    /** Probe a level line at fixed cost. Require one polarity out to both corners. */
    private fun line(left: Int, from: Int, width: Int, to: Int, ground: Boolean): Line? {
        val a = (from - horizon) / sine[width]
        val b = (to - horizon) / sine[width]
        fun sinAt(x: Int) = if (x < 0) -sine[-x] else sine[x]
        fun row(x: Int) = horizon + a * sinAt(width - x) + b * sinAt(x)
        fun edge(x: Int, offset: Int = 0): Int {
            val c = left + x
            if (c !in 0 until columns) return 0
            val y = (row(x) + offset).roundToInt()
            val fall = (row(x + 1) - row(x - 1)) * .5
            var best = 0.0
            for (r in max(0, y - 2)..min(rows - 1, y + 2)) {
                val i = r * columns + c
                val gx = across[i].toDouble()
                val gy = down[i].toDouble()
                val normal = gy - fall * gx
                val tangent = gx + fall * gy
                if (abs(normal) > abs(best) && normal * normal > 3 * tangent * tangent) best = normal
            }
            if (best * best < agree * agree * (1 + fall * fall)) return 0
            return if (best > 0) 1 else -1
        }

        val n = min(PROBES, width - 1)
        var light = 0
        var shade = 0
        var lightEnds = 0
        var shadeEnds = 0
        var near = 0
        for (k in 1..n) {
            val x = k * width / (n + 1)
            val end = when {
                k <= n / 6 -> 1
                k > n - n / 6 -> 2
                else -> 0
            }
            when (edge(x)) {
                1 -> { light++; lightEnds = lightEnds or end }
                -1 -> { shade++; shadeEnds = shadeEnds or end }
            }
            if (edge(x, -6) != 0) near++
            if (edge(x, 6) != 0) near++
        }
        val ends = if (light > shade) lightEnds else shadeEnds
        if (ends != 3) return broken(if (ground) WallCheck.HOUSE_FOOT_ENDS else WallCheck.HOUSE_ROOF_ENDS, ends.countOneBits().toDouble(), 2.0)
        val fraction = max(light, shade).toDouble() / n
        val margin = fraction - .5 * near / n
        if (fraction < .7 || margin < .35) {
            return if (fraction < .7) broken(if (ground) WallCheck.HOUSE_FOOT_BROKEN else WallCheck.HOUSE_ROOF_BROKEN, fraction, .7)
            else broken(if (ground) WallCheck.HOUSE_FOOT_CROWDED else WallCheck.HOUSE_ROOF_CROWDED, margin, .35)
        }
        if (ground) {
            // A foreground roof may be darker than the wall but lighter than the trees beside it.
            // Look for either consistent polarity along each extension of the supposed foot.
            fun continues(side: Int): Boolean {
                var positive = 0
                var negative = 0
                for (d in 3 until OUTSIDE) {
                    when (edge(if (side < 0) -d else width + d)) {
                        1 -> positive++
                        -1 -> negative++
                    }
                }
                return max(positive, negative) >= 7
            }
            // Both sides run on where only one may.
            if (continues(-1) && continues(1)) return broken(WallCheck.HOUSE_FOOT_RUNS_ON, 2.0, 1.0)
        }
        return Line(fraction, margin)
    }
}
