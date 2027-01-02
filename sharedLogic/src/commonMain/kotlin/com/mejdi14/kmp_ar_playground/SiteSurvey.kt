package com.mejdi14.kmp_ar_playground

import kotlin.math.*

/** Where meters come from. The camera itself only measures angles. */
enum class SurveyScale { WINDOW_ROWS, FLOOR, ASSUMED }

/** Position on level ground in meters, relative to the point below the viewer. World axes. */
internal data class PlanPoint(val x: Double, val z: Double) {
    val range get() = hypot(x, z)
    fun to(p: PlanPoint) = hypot(p.x - x, p.z - z)
    fun mix(p: PlanPoint, t: Double) = PlanPoint(x + (p.x - x) * t, z + (p.z - z) * t)
}

internal class SurveyedWall(val index: Int, val trace: WallTrace, val left: PlanPoint, val right: PlanPoint) {
    val height = (left.range * (trace.left.top - trace.left.foot) + right.range * (trace.right.top - trace.right.foot)) / 2
    val width = left.to(right)
    val storeys = if (trace.storey > 0) ((trace.left.top - trace.left.foot) / trace.storey).toInt() else 0

    fun nearest(p: PlanPoint): PlanPoint {
        val dx = right.x - left.x
        val dz = right.z - left.z
        val t = ((p.x - left.x) * dx + (p.z - left.z) * dz) / (dx * dx + dz * dz)
        return left.mix(right, t.coerceIn(0.0, 1.0))
    }

    /** Beyond the wall in the same direction, where its building or its shadow hides the ground. */
    fun hides(p: PlanPoint): Boolean {
        val az = atan2(p.x, -p.z)
        if (az !in trace.left.azimuth..trace.right.azimuth) return false
        // Range of the wall along this direction, from the line through both feet.
        val ux = sin(az)
        val uz = -cos(az)
        val dx = right.x - left.x
        val dz = right.z - left.z
        val range = (left.x * dz - left.z * dx) / (ux * dz - uz * dx)
        return p.range > range
    }
}

/** Open lawn. [clear] is the diameter of the largest circle here that is grass all over and clear of measured buildings. */
internal class OpenSpot(val center: PlanPoint, val clear: Double, val diameter: Double)

internal class Measurements(val eye: Double, val scale: SurveyScale, val walls: List<SurveyedWall>)

/** Immutable result of one look at the map, safe to hand from the survey thread to the display. */
class SiteSurvey internal constructor(
    internal val origin: WorldPoint,
    internal val walls: List<WallTrace>,
    val samples: Int,
    val dark: Boolean,
    private val outdoors: BooleanArray,
    private val lawn: BooleanArray,
    private val left: Double,
    internal val pendingWall: Boolean = false,
) {
    companion object {
        /** Typical floor-to-floor height of housing. Window rows repeat at this spacing. */
        const val STOREY_METERS = 2.7
        /** Eye level above the floor someone stands on. */
        const val EYE_ABOVE_FLOOR = 1.5
        /** Smallest sphere worth offering, and how small it may look: its width over its distance. */
        private const val SMALLEST = PlacementParameters.MIN_DIAMETER_METERS
        private const val SLIMMEST = .09
        /** Most ground one block may span in depth. Farther away the crown of a tree is as even and green as a lawn. */
        private const val COARSEST = 4.0

        /** The same rule as for window rows, from a floor number counted from zero at street level. */
        fun eyeHeightOnFloor(floor: Int) = floor * STOREY_METERS + EYE_ABOVE_FLOOR
    }

    /**
     * Height above the ground from a tall facade: its window rows give its distance, and the angle
     * down to its foot then gives the viewer's height. Null without a facade that rises past the horizon.
     */
    internal val rowsEyeHeight: Double? = tower()
        ?.let { rowsEye(it) }
        ?.takeIf { it in 4.0..250.0 }

    private fun tower() = walls
        .filter { it.storey > 0 && it.left.top > .03 && it.right.top > .03 }
        .maxByOrNull { it.score }

    private fun rowsEye(tower: WallTrace) = STOREY_METERS / tower.storey * -tower.left.foot

    internal fun measure(floor: Int?, observer: SurveyObserver? = null): Measurements {
        if (observer != null && rowsEyeHeight == null) tower()?.let {
            observer.refused("measure", it.left, it.right, WallCheck.EYE_HEIGHT, rowsEye(it), if (rowsEye(it) < 4) 4.0 else 250.0)
        }
        val eye = floor?.let { eyeHeightOnFloor(it) } ?: rowsEyeHeight ?: SpherePlacement.EYE_HEIGHT_METERS
        val scale = when {
            floor != null -> SurveyScale.FLOOR
            rowsEyeHeight != null -> SurveyScale.WINDOW_ROWS
            else -> SurveyScale.ASSUMED
        }
        return measure(eye, scale, observer)
    }

    internal fun measure(eye: Double, scale: SurveyScale, observer: SurveyObserver? = null) = Measurements(eye, scale, walls.mapIndexedNotNull { index, trace ->
        fun refuse(check: WallCheck, value: Double, limit: Double) {
            observer?.refused("measure", trace.left, trace.right, check, value, limit)
        }
        // Rows that disagree with the ground distance by this much are shutters, tiles or blinds.
        if (trace.storey > 0 && scale == SurveyScale.WINDOW_ROWS) {
            val ratio = (STOREY_METERS / trace.storey) / (eye / -trace.left.foot)
            if (ratio !in .6..1.6) {
                refuse(WallCheck.ROWS_DISAGREE, ratio, if (ratio < .6) .6 else 1.6)
                return@mapIndexedNotNull null
            }
        } else if (trace.storey > 0 && trace.footline < .65 && trace.left.top < 0) {
            refuse(WallCheck.ROWS_WITHOUT_FOOT, trace.footline, .65)
            return@mapIndexedNotNull null
        }
        fun plan(c: Corner): PlanPoint {
            val range = eye / -c.foot
            return PlanPoint(range * sin(c.azimuth), -range * cos(c.azimuth))
        }
        SurveyedWall(index, trace, plan(trace.left), plan(trace.right))
            .takeIf { it.height >= 2.2 && it.width >= 2.5 && it.left.range < 900 && it.right.range < 900 || tooSmall(it, ::refuse) }
    })

    /** Always false. Says which of the limits in meters a wall missed. */
    private fun tooSmall(w: SurveyedWall, refuse: (WallCheck, Double, Double) -> Unit): Boolean {
        when {
            !(w.height >= 2.2) -> refuse(WallCheck.LOW_METERS, w.height, 2.2)
            !(w.width >= 2.5) -> refuse(WallCheck.NARROW_METERS, w.width, 2.5)
            else -> refuse(WallCheck.FAR_METERS, max(w.left.range, w.right.range), 900.0)
        }
        return false
    }

    private fun block(azimuth: Double, slope: Double): Int? {
        val c = floor((azimuth - left) / SurveyMap.STEP / SurveyMap.BLOCK).toInt()
        val r = floor(SurveyMap.row(slope) / SurveyMap.BLOCK).toInt()
        return if (c in 0 until SurveyMap.BLOCKS_ACROSS && r in 0 until SurveyMap.BLOCKS_DOWN) r * SurveyMap.BLOCKS_ACROSS + c else null
    }

    /** Scenery beyond the window, as opposed to its frame, a curtain or the room. */
    internal fun outdoors(azimuth: Double, slope: Double) = block(azimuth, slope)?.let { outdoors[it] } ?: false

    /** Lawn that was seen and lies in front of every measured wall. */
    internal fun open(p: PlanPoint, m: Measurements): Boolean {
        val block = block(atan2(p.x, -p.z), -m.eye / p.range) ?: return false
        return p.range > 1 && lawn[block] && outdoors[block] && m.walls.none { it.hides(p) }
    }

    /**
     * Where the lawn ends: the outline of every other block that touches it. That is a path, a road, a bush,
     * a bench, a building, or simply ground that a curtain hid.
     */
    private fun edges(eye: Double): List<PlanPoint> {
        val across = SurveyMap.BLOCKS_ACROSS
        val found = mutableListOf<PlanPoint>()
        for (i in lawn.indices) {
            val c = i % across
            val r = i / across
            fun lawn(x: Int, y: Int) = x in 0 until across && y in 0 until SurveyMap.BLOCKS_DOWN && lawn[y * across + x]
            if (lawn[i] || !(lawn(c - 1, r) || lawn(c + 1, r) || lawn(c, r - 1) || lawn(c, r + 1))) continue
            for (y in 0..2) for (x in 0..2) {
                val slope = SurveyMap.slope((r + y / 2.0) * SurveyMap.BLOCK)
                if (slope > -.05) continue
                val azimuth = left + (c + x / 2.0) * SurveyMap.BLOCK * SurveyMap.STEP
                found += PlanPoint(eye / -slope * sin(azimuth), -eye / -slope * cos(azimuth))
            }
        }
        return found
    }

    /** To the nearest measured building. */
    internal fun clearance(p: PlanPoint, m: Measurements): Double = m.walls.minOf { BuildingGap.nearest(it, p).to(p) }

    /**
     * The best place for a sphere on open lawn, or null. One in view wins over one the user has to turn to,
     * and near counts for more than big. Only grass is accepted, because nothing measured here can tell
     * a quiet road or a flat roof from a yard.
     *
     * [share] tells how much of its starting size a model can keep at a place with this clearance from buildings.
     * It counts for more than near, and so does distance from the buildings.
     */
    internal fun spot(
        m: Measurements, camera: PlacementCamera, observer: SurveyObserver? = null, share: ((PlanPoint, Double) -> Double)? = null,
    ): OpenSpot? {
        val search = if (observer == null) null else LawnSearch()
        val best = spot(m, camera, search, share)
        if (search != null) observer?.searched(search, best)
        return best
    }

    private fun spot(m: Measurements, camera: PlacementCamera, search: LawnSearch?, share: ((PlanPoint, Double) -> Double)?): OpenSpot? {
        if (m.walls.isEmpty()) {
            search?.refuse(LawnCheck.NO_WALLS)
            return null
        }
        val edges = edges(m.eye)
        if (edges.isEmpty()) {
            search?.refuse(LawnCheck.NO_LAWN)
            return null
        }
        val xs = DoubleArray(edges.size) { edges[it].x }
        val zs = DoubleArray(edges.size) { edges[it].z }
        var best: OpenSpot? = null
        var highest = Double.NEGATIVE_INFINITY
        var slope = -.9
        while (slope < -.1) {
            val range = m.eye / -slope
            slope += .01
            val depth = SurveyMap.BLOCK * SurveyMap.STEP * range * range / m.eye
            if (range < 1.05 * PlacementParameters.MIN_DISTANCE_METERS || depth > COARSEST) {
                search?.refuse(if (depth > COARSEST) LawnCheck.TOO_FAR else LawnCheck.TOO_NEAR)
                continue
            }
            val smallest = max(SMALLEST, range * SLIMMEST)
            val least = 1.1 / 2 * smallest
            val gap = BuildingGap.needed(smallest)
            var azimuth = left
            while (azimuth < left + SurveyMap.COLUMNS * SurveyMap.STEP) {
                val p = PlanPoint(range * sin(azimuth), -range * cos(azimuth))
                azimuth += .01
                if (!open(p, m)) {
                    search?.refuse(closed(p, m))
                    continue
                }
                val away = clearance(p, m)
                if (away < gap) {
                    search?.cramped(2 * away, 2 * gap)
                    continue
                }
                var square = away * away
                for (i in xs.indices) {
                    square = min(square, (xs[i] - p.x) * (xs[i] - p.x) + (zs[i] - p.z) * (zs[i] - p.z))
                    if (square < least * least) break
                }
                if (square < least * least) {
                    search?.cramped(2 * sqrt(min(away * away, xs.indices.minOf { (xs[it] - p.x).pow(2) + (zs[it] - p.z).pow(2) })), 2 * least)
                    continue
                }
                val radius = sqrt(square)
                val diameter = floor(minOf(range * .27, radius * 2 / 1.1, BuildingGap.widest(away)) + 1e-9)
                val pixel = world(p, 0.0, m.eye)?.let { camera.project(it) }
                val x = (pixel?.xPixels ?: 0.0) / camera.width
                val y = (pixel?.yPixels ?: 0.0) / camera.height
                val reach = .5 * diameter / range * (camera.focal / camera.width)
                val shown = pixel != null && x - reach >= .06 && x + reach <= .94 && y in .3..0.76
                val score = 6 * min(diameter / range, .2) - range / 60 +
                    (if (shown) 9 - .6 * abs(x - .5) - .4 * abs(y - .6) else 0.0) +
                    (if (share != null) 4 * share(p, away) + min(away / range, 1.0) else 0.0)
                if (score > highest) {
                    highest = score
                    best = OpenSpot(p, 2 * radius, diameter)
                }
            }
        }
        return best
    }

    /** Why [open] said no. For reports only. */
    private fun closed(p: PlanPoint, m: Measurements): LawnCheck {
        val block = block(atan2(p.x, -p.z), -m.eye / p.range)
        return when {
            p.range <= 1 -> LawnCheck.TOO_NEAR
            block == null || !lawn[block] -> LawnCheck.NOT_LAWN
            !outdoors[block] -> LawnCheck.INDOORS
            else -> LawnCheck.BEHIND_WALL
        }
    }

    internal fun world(p: PlanPoint, height: Double, eye: Double): WorldPoint? =
        WorldPoint.create(origin.xMeters + p.x, origin.yMeters - eye + height, origin.zMeters + p.z)
}

/**
 * Turns camera images into surveys. Heavy and stateful: call it from one background queue at a time.
 * Images never leave this class. It keeps only settled edges, and only while a scan runs.
 */
class SiteSurveyor {
    /** Set before the first image to explain a recorded scan. The app never does. */
    internal var observer: SurveyObserver? = null
    private var map: SurveyMap? = null
    private var origin: WorldPoint? = null
    private var candidates = emptyList<WallTrace>()
    private val settled = mutableListOf<WallTrace>()
    /** Every reading of a settled wall's window rows, as storeys from the ground up to the eye. */
    private val readings = mutableListOf<MutableList<Double>>()
    private var searched = 0
    private var pendingWall = false

    /** Cheap check before copying an image. */
    fun needs(camera: PlacementCamera): Boolean = map?.needs(camera) ?: true

    /**
     * Add one eight-bit luminance image whose pixels match the camera's viewport. Without its color
     * buildings are still measured, but no ground is recognized.
     * Null when it adds nothing, otherwise the survey so far.
     */
    fun survey(image: ByteArray, width: Int, height: Int, camera: PlacementCamera, tint: SurveyTint? = null): SiteSurvey? {
        val current = map ?: SurveyMap(camera, observer).also { map = it; origin = camera.origin }
        if (!current.add(image, width, height, camera, tint)) return null
        observer?.mapped(current)
        if (current.samples >= 4 && current.samples - searched >= 2) {
            searched = current.samples
            confirm(WallFinder(current, observer).find())
        }
        val walls = settled.mapIndexed { i, w -> w.copy(storey = storey(w, readings[i])) }
        val lawn = BooleanArray(SurveyMap.BLOCKS_ACROSS * SurveyMap.BLOCKS_DOWN) { current.lawn(it) }
        return SiteSurvey(origin!!, walls, current.samples, current.dark, outdoors(current), lawn, current.azimuth(0.0),
            pendingWall && current.samples < SurveyMap.MAX_SAMPLES)
    }

    // A wall has to turn up twice with more evidence in between. Then it stays, even if a curtain covers it.
    private fun confirm(found: List<WallTrace>) {
        pendingWall = false
        for (w in found) {
            val known = settled.indexOfFirst { same(it, w) }
            if (known >= 0) {
                if (w.score > settled[known].score * 1.1) settled[known] = w
                read(w, readings[known])
            } else {
                val before = candidates.firstOrNull { same(it, w) }
                if (before == null) {
                    pendingWall = true
                    unmatched(w)
                    continue
                }
                val rows = mutableListOf<Double>().also { read(before, it); read(w, it) }
                val rivals = settled.indices.filter { crosses(settled[it], w) }
                if (rivals.isEmpty()) {
                    settled += w
                    readings += rows
                    observer?.settled(w)
                } else if (rivals.size == 1 && min(before.score, w.score) > settled[rivals[0]].score * 1.1) {
                    // Few views can show only a piece of a wall. The whole one takes its place.
                    settled[rivals[0]] = w
                    readings[rivals[0]] = rows
                    observer?.settled(w)
                } else if (rivals.size > 1) {
                    refuse(w, WallCheck.CROSSES_SEVERAL, rivals.size.toDouble(), 1.0)
                } else {
                    refuse(w, WallCheck.CROSSES_SETTLED, min(before.score, w.score), settled[rivals[0]].score * 1.1)
                }
            }
        }
        if (observer != null) for (w in candidates) {
            if (found.none { same(w, it) } && settled.none { same(it, w) }) refuse(w, WallCheck.NOT_SEEN_AGAIN, 1.0, 2.0)
        }
        candidates = found
    }

    private fun refuse(w: WallTrace, check: WallCheck, value: Double, limit: Double) {
        observer?.refused("confirm", w.left, w.right, check, value, limit)
    }

    /** What keeps a wall from matching the closest one of the previous search, in the terms of [same]. For reports only. */
    private fun unmatched(w: WallTrace) {
        if (observer == null) return
        val old = candidates.filter { it.house == w.house && shared(it, w) > 0 }.maxByOrNull { shared(it, w) }
            ?: return refuse(w, WallCheck.NOT_SEEN_BEFORE, 1.0, 2.0)
        val width = max(old.right.azimuth - old.left.azimuth, w.right.azimuth - w.left.azimuth)
        if (w.house) {
            val side = max(abs(old.left.azimuth - w.left.azimuth), abs(old.right.azimuth - w.right.azimuth))
            val sides = max(3 * SurveyMap.STEP, .08 * width)
            if (side > sides) return refuse(w, WallCheck.SIDES_MOVED, side, sides)
            for ((p, q) in listOf(old.left to w.left, old.right to w.right)) {
                val drift = max(3 * SurveyMap.STEP, .1 * min(p.top - p.foot, q.top - q.foot))
                if (abs(p.top - q.top) > drift) return refuse(w, WallCheck.TOP_MOVED, abs(p.top - q.top), drift)
                if (abs(p.foot - q.foot) > drift) return refuse(w, WallCheck.FOOT_MOVED, abs(p.foot - q.foot), drift)
            }
            return
        }
        if (shared(old, w) <= .6 * width) return refuse(w, WallCheck.SIDES_MOVED, shared(old, w), .6 * width)
        val foot = (old.left.foot + old.right.foot) / 2
        val height = (old.left.top + old.right.top) / 2 - foot
        val lower = abs(foot - (w.left.foot + w.right.foot) / 2)
        if (lower >= .3 * height) return refuse(w, WallCheck.FOOT_MOVED, lower, .3 * height)
        refuse(w, WallCheck.TOP_MOVED, abs((old.left.top + old.right.top - w.left.top - w.right.top) / 2), .3 * height)
    }

    private fun read(w: WallTrace, into: MutableList<Double>) {
        if (w.storey > 0) into += -w.left.foot / w.storey
    }

    // One reading can count half storeys or shutters. The middle one of many rarely does.
    private fun storey(w: WallTrace, readings: List<Double>) =
        if (readings.isEmpty()) 0.0 else -w.left.foot / readings.sorted()[readings.size / 2]

    private fun shared(a: WallTrace, b: WallTrace) =
        min(a.right.azimuth, b.right.azimuth) - max(a.left.azimuth, b.left.azimuth)

    private fun same(a: WallTrace, b: WallTrace): Boolean {
        // Never confirm a house with a piece of a taller wall or inherit its storey readings.
        // A stronger, separately confirmed wall can still replace it through crosses().
        if (a.house != b.house) return false
        val width = max(a.right.azimuth - a.left.azimuth, b.right.azimuth - b.left.azimuth)
        if (a.house) {
            fun agrees(p: Corner, q: Corner): Boolean {
                val drift = max(3 * SurveyMap.STEP, .1 * min(p.top - p.foot, q.top - q.foot))
                return abs(p.azimuth - q.azimuth) <= max(3 * SurveyMap.STEP, .08 * width) &&
                    abs(p.top - q.top) <= drift && abs(p.foot - q.foot) <= drift
            }
            return agrees(a.left, b.left) && agrees(a.right, b.right)
        }
        val foot = (a.left.foot + a.right.foot) / 2
        val other = (b.left.foot + b.right.foot) / 2
        val top = (a.left.top + a.right.top - b.left.top - b.right.top) / 2
        val height = (a.left.top + a.right.top) / 2 - foot
        return shared(a, b) > .6 * width && abs(foot - other) < .3 * height && abs(top) < .3 * height
    }

    private fun crosses(a: WallTrace, b: WallTrace): Boolean {
        val width = min(a.right.azimuth - a.left.azimuth, b.right.azimuth - b.left.azimuth)
        val low = max((a.left.foot + a.right.foot) / 2, (b.left.foot + b.right.foot) / 2)
        val high = min((a.left.top + a.right.top) / 2, (b.left.top + b.right.top) / 2)
        val height = min(a.left.top - a.left.foot, b.left.top - b.left.foot)
        return shared(a, b) > .3 * width && high - low > .3 * height
    }

    private fun outdoors(map: SurveyMap) = BooleanArray(SurveyMap.BLOCKS_ACROSS * SurveyMap.BLOCKS_DOWN) {
        val c = it % SurveyMap.BLOCKS_ACROSS * SurveyMap.BLOCK + SurveyMap.BLOCK / 2
        val r = it / SurveyMap.BLOCKS_ACROSS * SurveyMap.BLOCK + SurveyMap.BLOCK / 2
        map.clutter(c, r, 14) > .08
    }
}
