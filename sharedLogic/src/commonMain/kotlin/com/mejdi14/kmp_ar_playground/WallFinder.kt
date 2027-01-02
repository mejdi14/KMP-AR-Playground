package com.mejdi14.kmp_ar_playground

import com.mejdi14.kmp_ar_playground.SurveyMap.Companion.AGREE
import com.mejdi14.kmp_ar_playground.SurveyMap.Companion.COLUMNS
import com.mejdi14.kmp_ar_playground.SurveyMap.Companion.ROWS
import com.mejdi14.kmp_ar_playground.SurveyMap.Companion.slope
import kotlin.math.*

/** A plumb edge in panorama cells. Rows grow downward. */
internal data class PlumbEdge(val column: Int, val top: Int, val foot: Int, val support: Int) {
    val length get() = foot - top
}

/** One corner of a wall as a direction from the viewer. Slopes are rise over horizontal distance. */
internal data class Corner(val azimuth: Double, val top: Double, val foot: Double)

/**
 * A flat upright wall between two plumb corners. Only angles are known here.
 * [storey] is the slope between two window rows at the first corner, or zero without a clear rhythm.
 * [pillars] are near-full-height uprights between the corners, as fractions of the way across.
 * A side is closed when the roofline stops at that corner. An open side continues out of sight.
 */
internal data class WallTrace(
    val left: Corner, val right: Corner, val score: Double, val storey: Double,
    val roofline: Double, val footline: Double, val closedLeft: Boolean = true, val closedRight: Boolean = true,
    val pillars: List<Double> = emptyList(), val house: Boolean = false,
) {
    fun moved(azimuth: Double, slope: Double): WallTrace {
        fun Corner.moved() = Corner(this.azimuth + azimuth, top + slope, foot + slope)
        return copy(left = left.moved(), right = right.moved())
    }
}

/** Pairs plumb edges, then keeps a pair only if the roofline and foot it predicts are in the image. */
internal class WallFinder(private val map: SurveyMap, private val observer: SurveyObserver? = null) {
    companion object {
        const val MIN_LENGTH = 12
        const val MAX_WALLS = 8
        const val MAX_EDGES = 260
        private const val HOUSE_CORNERS = 40
        /** Weakest total evidence for a wall without window rows, in cells of supported outline. */
        const val MIN_SCORE = 120
        private const val LEVEL = 0.03
        /** Pillars that must join the roofline to the ground when there are no window rows. */
        private const val JOINTS = 3
        /** Widest stretch without one, as a share of the wall. */
        private const val UNJOINED = .55
        /** More rows than this on one wall are not floors. */
        private const val MAX_STOREYS = 55
        /** Columns that are enough to see the window rows of a facade. */
        private const val FACADE = 60
    }

    private var plumbs = emptyList<PlumbEdge>()
    private var stage = "pair"

    fun edges(): List<PlumbEdge> {
        val found = mutableListOf<PlumbEdge>()
        for (c in 3 until COLUMNS - 3) {
            // Foliage flips between light and shade. A wall edge keeps one polarity for a long stretch,
            // and changes it at most where the scenery behind changes, such as at the horizon.
            val runs = (runs(c, 1) + runs(c, -1)).sortedBy { it.top }
            var current: PlumbEdge? = null
            for (r in runs) {
                val last = current
                current = if (last != null && r.top - last.foot <= 5 && r.foot > last.foot) {
                    PlumbEdge(c, last.top, r.foot, last.support + r.support)
                } else {
                    last?.let { found += it }
                    r
                }
            }
            current?.let { found += it }
        }
        // One physical edge answers in several neighboring columns. Keep its best one.
        val kept = mutableListOf<PlumbEdge>()
        for (e in found.sortedByDescending { it.support }) {
            if (kept.none { abs(it.column - e.column) <= 3 && overlap(it, e) > e.length / 2 }) kept += e
        }
        return kept
    }

    private fun runs(c: Int, polarity: Int): List<PlumbEdge> {
        val found = mutableListOf<PlumbEdge>()
        var top = -1
        var last = 0
        var hits = 0
        for (r in 2..ROWS - 2) {
            if (r < ROWS - 2 && plumb(c, r, polarity)) {
                if (top < 0) { top = r; hits = 0 }
                last = r
                hits++
            } else if (top >= 0 && (r - last > 4 || r == ROWS - 2)) {
                if (last - top >= MIN_LENGTH && hits >= .75 * (last - top)) found += PlumbEdge(c, top, last + 1, hits)
                top = -1
            }
        }
        return found
    }

    private fun overlap(a: PlumbEdge, b: PlumbEdge) = min(a.foot, b.foot) - max(a.top, b.top)

    private fun plumb(c: Int, r: Int, polarity: Int): Boolean {
        for (i in r * COLUMNS + c - 1..r * COLUMNS + c + 1) {
            val x = map.across[i] * polarity
            if (x >= AGREE && x > 2 * abs(map.down[i].toInt())) return true
        }
        return false
    }

    fun find(): List<WallTrace> {
        val all = edges()
        val ranked = all.take(MAX_EDGES)
        observer?.searching(all.size, ranked)
        val edges = ranked.sortedBy { it.column }
        plumbs = edges
        val walls = mutableListOf<WallTrace>()
        for (i in edges.indices) for (j in i + 1 until edges.size) {
            val width = edges[j].column - edges[i].column
            if (width < 12) {
                refuse(edges[i], edges[j], WallCheck.TOO_NARROW, width.toDouble(), 12.0)
                continue
            }
            if (width > 520) {
                if (observer != null) for (k in j until edges.size) {
                    refuse(edges[i], edges[k], WallCheck.TOO_WIDE, (edges[k].column - edges[i].column).toDouble(), 520.0)
                }
                break
            }
            wall(corner(edges[i]), corner(edges[j]))?.let { walls += it }
        }
        val kept = mutableListOf<WallTrace>()
        for (w in walls.sortedByDescending { it.score }) {
            if (kept.size == MAX_WALLS) {
                if (observer == null) break
                refuse(w.left, w.right, WallCheck.TOO_MANY, w.score, kept.last().score)
                continue
            }
            if (kept.none { covers(it, w) || covers(w, it) }) kept += w else overlapped(w, kept)
        }
        join(kept)
        stack(kept)
        // Start again from observed corners, before level() extends feet or wall() rejects
        // a missing horizontal roof or short jambs. Keep houses out of both merge passes.
        stage = "house"
        if (kept.size < MAX_WALLS) for (w in houses(ranked)) {
            if (observer != null && kept.size == MAX_WALLS) {
                refuse(w.left, w.right, WallCheck.TOO_MANY, w.score, kept.last().score)
                continue
            }
            if (kept.none { covers(it, w) || covers(w, it) }) kept += w else overlapped(w, kept)
            if (kept.size == MAX_WALLS && observer == null) break
        }
        return kept.map { ends(it) }.also { observer?.found(it) }
    }

    private fun refuse(a: Corner, b: Corner, check: WallCheck, value: Double, limit: Double): Nothing? {
        observer?.refused(stage, a, b, check, value, limit)
        return null
    }

    private fun refuse(a: PlumbEdge, b: PlumbEdge, check: WallCheck, value: Double, limit: Double) {
        if (observer != null) refuse(corner(a), corner(b), check, value, limit)
    }

    private fun overlapped(w: WallTrace, kept: List<WallTrace>) {
        if (observer == null) return
        val better = kept.first { covers(it, w) || covers(w, it) }
        refuse(w.left, w.right, WallCheck.OVERLAPPED, w.score, better.score)
    }

    private fun houses(ranked: List<PlumbEdge>): List<WallTrace> {
        val corners = ranked.asSequence().filter {
            it.length in HouseOutline.HEIGHT && it.support >= .8 * it.length && slope(it.foot.toDouble()) <= -LEVEL
        }.take(HOUSE_CORNERS).sortedBy { it.column }.toList()
        observer?.houseCorners(corners.size)
        if (corners.size < 2) return emptyList()
        var pair: Pair<PlumbEdge, PlumbEdge>? = null
        val refused = observer?.let {
            { check: WallCheck, value: Double, limit: Double -> pair?.let { (a, b) -> refuse(a, b, check, value, limit) } ?: Unit }
        }
        val outline = HouseOutline(map.across, map.down, COLUMNS, ROWS, AGREE, SurveyMap.STEP, SurveyMap.row(0.0), refused)
        val found = mutableListOf<WallTrace>()
        for (i in corners.indices) for (j in i + 1 until corners.size) {
            val a = corners[i]
            val b = corners[j]
            if (b.column - a.column > HouseOutline.MAX_WIDTH) {
                if (observer != null) for (k in j until corners.size) {
                    refuse(a, corners[k], WallCheck.HOUSE_WIDTH, (corners[k].column - a.column).toDouble(), HouseOutline.MAX_WIDTH.toDouble())
                }
                break
            }
            if (observer != null) pair = a to b
            val match = outline.find(a.column, a.top, a.foot, b.column, b.top, b.foot) ?: continue
            found += WallTrace(corner(a), corner(b), match.score, 0.0, match.roof, match.foot, house = true)
        }
        return found.sortedByDescending { it.score }
    }

    /** A pillar or downpipe can split one facade. Rejoin pieces whose shared outline passes the same tests. */
    private fun join(walls: MutableList<WallTrace>) {
        stage = "join"
        var i = 0
        while (i < walls.size) {
            val a = walls[i]
            val merged = walls.firstNotNullOfOrNull { b ->
                val gap = (b.left.azimuth - a.right.azimuth) / SurveyMap.STEP
                if (a === b || abs(gap) > 14) return@firstNotNullOfOrNull null
                wall(a.left, b.right)?.takeIf { it.score > max(a.score, b.score) }?.let { b to it }
            }
            if (merged == null) { i++; continue }
            for (w in listOf(a, merged.first)) refuse(w.left, w.right, WallCheck.JOINED, w.score, merged.second.score)
            walls.remove(merged.first)
            walls[walls.indexOf(a)] = merged.second
            i = 0
        }
    }

    /** A canopy or beam can split one wall into an upper and a lower part. Only the lower part has a foot. */
    private fun stack(walls: MutableList<WallTrace>) {
        for (upper in walls.toList()) for (lower in walls.toList()) {
            if (upper === lower || upper !in walls || lower !in walls) continue
            val shared = min(upper.right.azimuth, lower.right.azimuth) - max(upper.left.azimuth, lower.left.azimuth)
            if (shared < .6 * (upper.right.azimuth - upper.left.azimuth)) continue
            fun at(a: Double, b: Double, w: WallTrace, az: Double) =
                a + (b - a) * (az - w.left.azimuth) / (w.right.azimuth - w.left.azimuth)
            val seam = listOf(upper.left.azimuth, upper.right.azimuth).all {
                abs(at(upper.left.foot, upper.right.foot, upper, it) - at(lower.left.top, lower.right.top, lower, it)) < 10 * SurveyMap.STEP
            }
            if (!seam) continue
            fun down(c: Corner) = c.copy(foot = at(lower.left.foot, lower.right.foot, lower, c.azimuth))
            refuse(lower.left, lower.right, WallCheck.STACKED, lower.score, upper.score + lower.score)
            walls.remove(lower)
            walls[walls.indexOf(upper)] = upper.copy(
                left = down(upper.left), right = down(upper.right), score = upper.score + lower.score, footline = lower.footline,
            )
        }
    }

    private fun ends(w: WallTrace): WallTrace {
        val width = w.right.azimuth - w.left.azimuth
        val reach = min(24 * SurveyMap.STEP, width / 2)
        val rise = (w.right.top - w.left.top) / width
        fun closed(c: Corner, side: Int): Boolean {
            val near = side * 3 * SurveyMap.STEP
            val far = near + side * reach
            val line = evidence(c.azimuth + near, c.top + near * rise, c.azimuth + far, c.top + far * rise, false)
            return line.fraction < .5 && passes(c, side)
        }
        return w.copy(closedLeft = closed(w.left, -1), closedRight = closed(w.right, 1))
    }

    /**
     * The wall really stops only if the scenery beside it was seen. Next to a curtain or window frame it may run on.
     * Beside a wall that rises above the horizon there also has to be open sky.
     */
    private fun passes(c: Corner, side: Int): Boolean {
        fun settled(from: Double, to: Double): Double {
            var edges = 0
            var cells = 0
            for (r in SurveyMap.row(from).toInt()..SurveyMap.row(to).toInt()) for (k in 6..24) {
                val x = map.column(c.azimuth).roundToInt() + side * k
                cells++
                if (r !in 0 until ROWS || x !in 0 until COLUMNS) continue
                val gx = map.across[r * COLUMNS + x].toInt()
                val gy = map.down[r * COLUMNS + x].toInt()
                if (gx * gx + gy * gy >= AGREE * AGREE) edges++
            }
            return if (cells == 0) 0.0 else edges.toDouble() / cells
        }
        return settled(min(c.top, -.02), c.foot) >= .05 && (c.top < .06 || settled(c.top - .01, .03) < .05)
    }

    private fun corner(e: PlumbEdge) = Corner(map.azimuth(e.column.toDouble()), slope(e.top.toDouble()), slope(e.foot.toDouble()))

    private fun wall(first: Corner, second: Corner): WallTrace? {
        val columns = (second.azimuth - first.azimuth) / SurveyMap.STEP
        if (columns < 12) return refuse(first, second, WallCheck.TOO_NARROW, columns, 12.0)
        var (a, b) = level(first, second, 1.4) ?: return null
        // Nearly edge-on walls run along their own corners, and prove nothing.
        val skew = max(abs(a.top - b.top), abs(a.foot - b.foot))
        if (skew > 2.2 * columns * SurveyMap.STEP) return refuse(a, b, WallCheck.EDGE_ON, skew, 2.2 * columns * SurveyMap.STEP)
        val draft = evidence(a.azimuth, a.top, b.azimuth, b.top, false).fraction
        // A white wall under a white sky has no roofline. Pillars that all stop at one height still show it.
        val sky = min(a.top, b.top) > .06
        if (draft < .45 && !sky) return refuse(a, b, WallCheck.ROOFLINE_FAINT, draft, .45)
        // Windows and pillars between the corners. A hedge or road can imitate the outline, but not these.
        var inside = 0
        val feet = mutableListOf(first.foot - a.foot, second.foot - b.foot)
        var comb = 0
        for (e in plumbs) {
            val f = (map.azimuth(e.column.toDouble()) - a.azimuth) / (b.azimuth - a.azimuth)
            if (f !in .03..0.97) continue
            val high = slope(e.top.toDouble()) - a.top - (b.top - a.top) * f
            val low = slope(e.foot.toDouble()) - a.foot - (b.foot - a.foot) * f
            if (high > 6 * SurveyMap.STEP || low < -(if (sky) 24 else 10) * SurveyMap.STEP) continue
            inside++
            if (high > -6 * SurveyMap.STEP && e.length * SurveyMap.STEP > .5 * (a.top - a.foot)) {
                comb++
                feet += low
            }
        }
        // Separate windows leave no long pillars. A tall facade can still show regular rows of them.
        val pillared = inside >= 2
        if (!pillared && !sky || draft < .45 && comb < 5) {
            return if (!pillared && !sky) refuse(a, b, WallCheck.FEW_UPRIGHTS, inside.toDouble(), 2.0)
            else refuse(a, b, WallCheck.FEW_PILLARS, comb.toDouble(), 5.0)
        }

        val top = fit(a.azimuth, a.top, b.azimuth, b.top, 5)
        val roof = evidence(a.azimuth, top.first, b.azimuth, top.second)
        val roofed = roof.fraction >= .7 && roof.fraction - roof.nearby >= .35
        if (!roofed && !(sky && comb >= 5)) {
            return if (roof.fraction < .7) refuse(a, b, WallCheck.ROOFLINE_BROKEN, roof.fraction, .7)
            else refuse(a, b, WallCheck.ROOFLINE_CROWDED, roof.fraction - roof.nearby, .35)
        }
        val base = fit(a.azimuth, a.foot, b.azimuth, b.foot, 9)
        val foot = evidence(a.azimuth, base.first, b.azimuth, base.second)
        val stands = foot.fraction >= .65 && foot.fraction - foot.nearby >= .35
        if (roofed) { a = a.copy(top = top.first); b = b.copy(top = top.second) }
        if (stands) { a = a.copy(foot = base.first); b = b.copy(foot = base.second) }
        val rows = min(a.top - a.foot, b.top - b.foot) / SurveyMap.STEP
        if (rows < MIN_LENGTH) return refuse(a, b, WallCheck.TOO_SHORT, rows, MIN_LENGTH.toDouble())
        val storey = if (rows > 48 && (comb >= 4 || sky && roofed)) rhythm(a, b) else 0.0
        if (!pillared && storey == 0.0) return refuse(a, b, WallCheck.NO_WINDOW_ROWS, inside.toDouble(), 2.0)
        if (storey == 0.0) {
            if (!roofed || !stands || !joined(joints(a, b))) return if (observer == null) null else bare(a, b, roof, foot)
            level(a, b, 1.0, fitted = true)?.let { a = it.first; b = it.second } ?: return null
        } else if (!stands) {
            // Trees hide most of a tower's foot. Trust the lowest pillars, but not a single stray one.
            val drop = feet.sorted().getOrElse(2) { 0.0 }.coerceAtMost(0.0)
            a = a.copy(foot = a.foot + drop)
            b = b.copy(foot = b.foot + drop)
        }
        val covered = min(cover(a), cover(b))
        if (covered < .55) return refuse(a, b, WallCheck.CORNERS_BARE, covered, .55)
        val score = (roof.fraction - roof.nearby) * roof.length + .8 * (foot.fraction - foot.nearby) * foot.length +
            covered * rows + if (storey > 0) .5 * roof.length + 100 else 0.0
        if (score < MIN_SCORE) return refuse(a, b, WallCheck.WEAK_SCORE, score, MIN_SCORE.toDouble())
        return WallTrace(a, b, score, storey, roof.fraction, foot.fraction, pillars = joints(a, b))
    }

    /** Which part of the outline failed without window rows, in the order they are checked. For reports only. */
    private fun bare(a: Corner, b: Corner, roof: Evidence, foot: Evidence): WallTrace? {
        if (roof.fraction < .7) return refuse(a, b, WallCheck.ROOFLINE_NEEDED, roof.fraction, .7)
        if (roof.fraction - roof.nearby < .35) return refuse(a, b, WallCheck.ROOFLINE_NEEDED, roof.fraction - roof.nearby, .35)
        if (foot.fraction < .65) return refuse(a, b, WallCheck.FOOT_BROKEN, foot.fraction, .65)
        if (foot.fraction - foot.nearby < .35) return refuse(a, b, WallCheck.FOOT_CROWDED, foot.fraction - foot.nearby, .35)
        val joints = joints(a, b)
        if (joints.size < JOINTS) return refuse(a, b, WallCheck.FEW_JOINTS, joints.size.toDouble(), JOINTS.toDouble())
        return refuse(a, b, WallCheck.JOINTS_APART, (listOf(0.0) + joints + 1.0).zipWithNext { p, q -> q - p }.max(), UNJOINED)
    }

    /**
     * A roofline, a foot and two corners can each belong to something else: a terrace, the edge of a flat roof
     * in front of it, a tree on either side. Only one real wall has upright edges that run from its
     * roofline down to its foot, spread along its length.
     */
    private fun joined(joints: List<Double>) =
        joints.size >= JOINTS && (listOf(0.0) + joints + 1.0).zipWithNext { p, q -> q - p }.max() <= UNJOINED

    private fun joints(a: Corner, b: Corner) =
        plumbs.mapNotNull { e ->
            val f = (map.azimuth(e.column.toDouble()) - a.azimuth) / (b.azimuth - a.azimuth)
            if (f !in .03..0.97) return@mapNotNull null
            val foot = a.foot + (b.foot - a.foot) * f
            val height = a.top + (b.top - a.top) * f - foot
            val top = (slope(e.top.toDouble()) - foot) / height
            val low = (slope(e.foot.toDouble()) - foot) / height
            f.takeIf { top in .75..1.25 && low in -.25..0.15 }
        }.sorted()

    /** Share of a corner's height backed by a plumb edge that does not run on past the roof. */
    private fun cover(c: Corner): Double {
        val column = map.column(c.azimuth)
        val top = SurveyMap.row(c.top)
        val foot = SurveyMap.row(c.foot)
        return plumbs.filter { abs(it.column - column) <= 3 && it.top > top - 6 }
            .maxOfOrNull { (min(foot, it.foot.toDouble()) - max(top, it.top.toDouble())) / (foot - top) } ?: 0.0
    }

    /** Plumb edges end a few cells early or late. Slide both ends of a line to the clearest edge nearby. */
    private fun fit(a: Double, slopeA: Double, b: Double, slopeB: Double, limit: Int): Pair<Double, Double> {
        var best = slopeA to slopeB
        var top = evidence(a, slopeA, b, slopeB, false).fraction
        for ((reach, stride) in listOf(limit / 3 * 3 to 3, 2 to 1)) {
            val from = best
            for (i in -reach..reach step stride) for (j in -reach..reach step stride) {
                val x = from.first + i * SurveyMap.STEP
                val y = from.second + j * SurveyMap.STEP
                val value = evidence(a, x, b, y, false).fraction - .004 * (abs(i) + abs(j))
                if (value > top) { top = value; best = x to y }
            }
        }
        return best
    }

    /**
     * Both corners must rise to one height above the same level ground. A foot hidden by a tree or car
     * ends too early, so complete it from the corner that reaches lower.
     */
    private fun level(a: Corner, b: Corner, slack: Double, fitted: Boolean = false): Pair<Corner, Corner>? {
        if (a.foot > -LEVEL || b.foot > -LEVEL) {
            return refuse(a, b, if (fitted) WallCheck.FITTED_FOOT_HIGH else WallCheck.FOOT_HIGH, max(a.foot, b.foot), -LEVEL)
        }
        val heightA = 1 - a.top / a.foot
        val heightB = 1 - b.top / b.foot
        if (abs(heightA - heightB) <= (.05 + .05 * max(heightA, heightB)) * slack) return a to b
        if (min(abs(a.top), abs(b.top)) < LEVEL || a.top * b.top < 0) {
            return refuse(a, b, if (fitted) WallCheck.FITTED_HEIGHTS_DIFFER else WallCheck.HEIGHTS_DIFFER,
                abs(heightA - heightB), (.05 + .05 * max(heightA, heightB)) * slack)
        }
        val foot = a.foot * b.top / a.top
        if (foot <= b.foot && foot > 2 * b.foot) return a to b.copy(foot = foot)
        val other = b.foot * a.top / b.top
        if (other <= a.foot && other > 2 * a.foot) return a.copy(foot = other) to b
        // One foot would have to reach at least twice as low as it was seen.
        return refuse(a, b, if (fitted) WallCheck.FITTED_FOOT_HIDDEN else WallCheck.FOOT_HIDDEN,
            max(foot / b.foot, b.foot / foot), 2.0)
    }

    /** [nearby] is the same share on parallel lines. Hedges and roads are streaky everywhere, a roofline is not. */
    private class Evidence(val fraction: Double, val length: Double, val nearby: Double)

    /** Share of a straight level line that shows an edge of one polarity along its own direction. */
    private fun evidence(a: Double, slopeA: Double, b: Double, slopeB: Double, compare: Boolean = true): Evidence {
        // A straight level line keeps the form p cos + q sin on this panorama.
        val s = sin(b - a)
        val p = (slopeA * sin(b) - slopeB * sin(a)) / s
        val q = (slopeB * cos(a) - slopeA * cos(b)) / s
        val columns = map.column(b) - map.column(a)
        val rise = abs(slopeA - slopeB) / SurveyMap.STEP
        val n = max(columns, rise).toInt()
        val light = IntArray(5)
        val shade = IntArray(5)
        for (k in 1 until n) {
            val az = a + (b - a) * k / n
            val x = map.column(az)
            val y = SurveyMap.row(p * cos(az) + q * sin(az))
            // Tangent in cells. Rows grow downward.
            val fall = -(q * cos(az) - p * sin(az))
            val size = sqrt(1 + fall * fall)
            val nx = -fall / size
            val ny = 1 / size
            for (line in if (compare) 0..4 else 2..2) {
                var best = 0.0
                for (d in -1..1) {
                    val offset = 6 * (line - 2) + d
                    val c = (x + nx * offset).roundToInt()
                    val r = (y + ny * offset).roundToInt()
                    if (c !in 0 until COLUMNS || r !in 0 until ROWS) continue
                    val i = r * COLUMNS + c
                    val gx = map.across[i].toInt()
                    val gy = map.down[i].toInt()
                    val along = gx * nx + gy * ny
                    if (abs(along) > abs(best) && along * along > .75 * (gx * gx + gy * gy)) best = along
                }
                if (best >= AGREE) light[line]++ else if (best <= -AGREE) shade[line]++
            }
        }
        val share = DoubleArray(5) { max(light[it], shade[it]) / max(1.0, n - 1.0) }
        return Evidence(share[2], hypot(columns, rise), (share[0] + share[1] + share[3] + share[4]) / 4)
    }

    /** Spacing of repeated window rows, as a slope at the first corner. Zero unless it clearly repeats. */
    private fun rhythm(a: Corner, b: Corner): Double {
        val rows = ((a.top - a.foot) / SurveyMap.STEP).toInt()
        if (rows < 30) return 0.0
        val signal = DoubleArray(rows)
        val columns = (map.column(b.azimuth) - map.column(a.azimuth)).toInt()
        val stride = max(1, columns / FACADE)
        for (k in 1 until columns step stride) {
            val f = k.toDouble() / columns
            val c = (map.column(a.azimuth) + k).roundToInt()
            val top = a.top + (b.top - a.top) * f
            val foot = a.foot + (b.foot - a.foot) * f
            for (r in 0 until rows) {
                val y = SurveyMap.row(top + (foot - top) * (r + .5) / rows).roundToInt()
                if (y !in 0 until ROWS) continue
                val step = map.down[y * COLUMNS + c]
                // Signed, so the top and bottom of one window do not pass for two storeys.
                if (abs(step.toInt()) >= AGREE) signal[r] += sign(step.toDouble()) * stride / columns
            }
        }
        // Real rows are rarely a whole number of cells apart. Without some blur every other one would seem to fit worse.
        val soft = DoubleArray(rows) {
            (signal[max(0, it - 1)] + 2 * signal[it] + signal[min(rows - 1, it + 1)]) / 4
        }
        val mean = soft.average()
        for (r in soft.indices) soft[r] -= mean
        // Six storeys or more. Fewer repeats turn up by chance in hedges and shutters.
        val limit = min(48, rows / 6)
        val longest = rows / 2
        val match = DoubleArray(longest + 2)
        for (lag in 3..longest + 1) {
            var sum = 0.0
            var first = 0.0
            var second = 0.0
            for (r in 0 until rows - lag) {
                sum += soft[r] * soft[r + lag]
                first += soft[r] * soft[r]
                second += soft[r + lag] * soft[r + lag]
            }
            match[lag] = sum / max(1e-9, sqrt(first * second))
        }
        // Between two rows the picture has to differ. A wall with few edges matches itself at every short distance,
        // only ever less, and the ripples on that slope are no rows.
        fun rises(lag: Int) = match[lag] >= match[lag - 1] && match[lag] >= match[lag + 1]
        val clear = (4..limit).filter { lag ->
            rises(lag) && match[lag] >= .25 && match[lag] - (max(3, lag / 2 - 1) until lag).minOf { match[it] } >= .3
        }
        val best = clear.maxOfOrNull { match[it] } ?: return 0.0
        val lag = clear.first { match[it] > .8 * best }
        // Rows half as far apart that fit worse, but too well to be ignored.
        val half = (max(4, lag / 2 - 1)..lag / 2 + 1).filter { it < lag && rises(it) }.maxOfOrNull { match[it] } ?: 0.0
        if (half > .5 * match[lag]) return 0.0
        // Refine on the longest multiple that still repeats.
        var period = peak(match, lag)
        for (n in 2..longest / lag) {
            val near = (period * n).roundToInt()
            if (near !in 4 until longest) break
            val local = (near - 1..near + 1).maxByOrNull { match[it] } ?: break
            if (match[local] < .5 * match[lag]) break
            period = peak(match, local) / n
        }
        // Windows, the slabs between them and their rails can repeat two or three times a storey.
        // Then every second or third repeat fits better. If that is not clear either way, there is no telling.
        for (count in 2..3) {
            val gain = gain(match, period, count, longest)
            if (gain > .2) { period *= count; break }
            if (gain > .15) return 0.0
        }
        return if (period > limit || rows / period > MAX_STOREYS) 0.0 else period * (a.top - a.foot) / rows
    }

    /** How much better every [count]-th multiple of a period matches than the ones next to it. */
    private fun gain(match: DoubleArray, period: Double, count: Int, longest: Int): Double {
        fun at(n: Int): Double {
            val x = n * period
            val i = x.toInt()
            return match[i] + (match[i + 1] - match[i]) * (x - i)
        }
        var sum = 0.0
        var found = 0
        var n = count
        while ((n + 1) * period <= longest) {
            sum += at(n) - (at(n - 1) + at(n + 1)) / 2
            found++
            n += count
        }
        return if (found == 0) 0.0 else sum / found
    }

    private fun peak(v: DoubleArray, i: Int): Double {
        val bend = v[i - 1] - 2 * v[i] + v[i + 1]
        return if (bend >= 0) i.toDouble() else i + .5 * (v[i - 1] - v[i + 1]) / bend
    }

    private fun covers(outer: WallTrace, inner: WallTrace): Boolean {
        var inside = 0
        for (i in 0 until 8) for (j in 0 until 8) {
            val f = (i + .5) / 8
            val g = (j + .5) / 8
            val az = inner.left.azimuth + (inner.right.azimuth - inner.left.azimuth) * f
            val top = inner.left.top + (inner.right.top - inner.left.top) * f
            val foot = inner.left.foot + (inner.right.foot - inner.left.foot) * f
            val y = top + (foot - top) * g
            val s = (az - outer.left.azimuth) / (outer.right.azimuth - outer.left.azimuth)
            if (s !in 0.0..1.0) continue
            val high = outer.left.top + (outer.right.top - outer.left.top) * s
            val low = outer.left.foot + (outer.right.foot - outer.left.foot) * s
            if (y in low..high) inside++
        }
        return inside > 16
    }
}

/**
 * Why a possible wall went no further, in the order of the checks. Reports use these names, so keep them.
 * The value is below its limit where at least that much was needed, and above it where at most that much was allowed.
 */
internal enum class WallCheck {
    // Two plumb edges as the corners of a wall.
    TOO_NARROW, TOO_WIDE, FOOT_HIGH, HEIGHTS_DIFFER, FOOT_HIDDEN, EDGE_ON, ROOFLINE_FAINT, FEW_UPRIGHTS, FEW_PILLARS,
    ROOFLINE_BROKEN, ROOFLINE_CROWDED, TOO_SHORT, NO_WINDOW_ROWS, ROOFLINE_NEEDED, FOOT_BROKEN, FOOT_CROWDED,
    FEW_JOINTS, JOINTS_APART, FITTED_FOOT_HIGH, FITTED_HEIGHTS_DIFFER, FITTED_FOOT_HIDDEN, CORNERS_BARE, WEAK_SCORE,

    // The separate search for low houses.
    HOUSE_WIDTH, HOUSE_HEIGHT, HOUSE_OUTSIDE, HOUSE_FOOT_HIGH, HOUSE_EDGE_ON, HOUSE_HEIGHTS_DIFFER, HOUSE_CORNERS_BARE,
    HOUSE_FOOT_ENDS, HOUSE_FOOT_BROKEN, HOUSE_FOOT_CROWDED, HOUSE_FOOT_RUNS_ON, HOUSE_CLUTTERED, HOUSE_WINDOWS_FEW,
    HOUSE_WINDOWS_CLOSE, HOUSE_WINDOWS_CONTRAST, HOUSE_WINDOWS_JOINED, HOUSE_WINDOWS_UNEVEN, HOUSE_WINDOWS_UNLIKE,
    HOUSE_ROOF_ENDS, HOUSE_ROOF_BROKEN, HOUSE_ROOF_CROWDED, HOUSE_WEAK_SCORE,

    // A good outline that became part of a better one, or had no room.
    OVERLAPPED, TOO_MANY, JOINED, STACKED,

    // The second look that has to agree with the first.
    NOT_SEEN_BEFORE, SIDES_MOVED, FOOT_MOVED, TOP_MOVED, CROSSES_SEVERAL, CROSSES_SETTLED, NOT_SEEN_AGAIN,

    // From angles to meters.
    EYE_HEIGHT, ROWS_DISAGREE, ROWS_WITHOUT_FOOT, LOW_METERS, NARROW_METERS, FAR_METERS,
}

/** Why a check failed: what it measured and the limit it missed. */
internal class WallFault(val check: WallCheck, val value: Double, val limit: Double)

/** Why ground was not counted as lawn, or a place on it not offered. */
internal enum class LawnCheck {
    // One block of ground in one view.
    UNLIT, ROUGH, NOT_GREEN, PATCHY_GREEN,

    // One place for a sphere.
    NO_WALLS, NO_LAWN, TOO_NEAR, TOO_FAR, NOT_LAWN, INDOORS, BEHIND_WALL, CRAMPED,
}

/** Everything one search for open lawn turned down. [widest] is the largest clear circle seen on lawn and [needed] its limit. */
internal class LawnSearch {
    val refused = IntArray(LawnCheck.entries.size)
    var widest = 0.0
        private set
    var needed = 0.0
        private set

    fun refuse(check: LawnCheck) { refused[check.ordinal]++ }

    fun cramped(clear: Double, least: Double) {
        refuse(LawnCheck.CRAMPED)
        if (needed == 0.0 || clear * needed > widest * least) { widest = clear; needed = least }
    }
}

/**
 * Hears what a scan considered and why it was refused, to explain a recorded scan. The app leaves it out.
 * It only listens: every decision is the same with or without it.
 */
internal interface SurveyObserver {
    /** One more view is in the map. */
    fun mapped(map: SurveyMap)
    /** [edges] are the strongest of [count] plumb edges, the only ones a search uses. */
    fun searching(count: Int, edges: List<PlumbEdge>)
    /** Edges that could be the corner of a low house. */
    fun houseCorners(count: Int)
    fun refused(stage: String, left: Corner, right: Corner, check: WallCheck, value: Double, limit: Double)
    /** What one search proposes, before it is compared with the previous one. */
    fun found(walls: List<WallTrace>)
    /** Seen twice, so it stays. */
    fun settled(wall: WallTrace)
    fun ground(block: Int, check: LawnCheck, value: Double, limit: Double)
    fun searched(search: LawnSearch, spot: OpenSpot?)
}
