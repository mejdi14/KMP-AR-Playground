package com.mejdi14.kmp_ar_playground

import kotlin.math.*

enum class BlueprintPhase { SCANNING, SEARCHING, CHOOSING, WEAK, REVEALING, FINISHED }

enum class ScanTrouble(val guidance: String) {
    DARK("Too little light to confirm a building."),
    STILL("The phone hardly moved, so nothing was measured."),
    NO_BUILDING("No building was clear enough to measure."),
}

/** One frame to draw, and what was on screen when the user tapped. */
class BlueprintFrame internal constructor(
    val phase: BlueprintPhase,
    /** Short state for the top of the screen. */
    val status: String,
    /** The measurement behind it, or empty. */
    val readout: String,
    /** Where the meters come from, or empty before anything is measured. */
    val basis: String,
    /** A measured spot can be accepted without aiming. */
    val offersSpot: Boolean,
    /** Where to slide the phone, or null when the scan needs no movement. */
    val slide: SlideGuidance?,
    /** Twelve floats a line: two ends, half width, 1 for text, the middle of its label, color with opacity. In pixels. */
    val lines: FloatArray,
    /** Twelve floats a panel: four corners as a strip, then their opacities. */
    val panels: FloatArray,
    /** Two vec4 for shaders/Scan.h: size, dimming, reveal, then the sphere's circle and a plain-fade flag. */
    val uniforms: FloatArray,
    internal val camera: PlacementCamera,
    internal val session: BlueprintScan,
) {
    val showBuilding get() = phase == BlueprintPhase.FINISHED || phase == BlueprintPhase.REVEALING && uniforms[3] > 0
}

/**
 * The Blueprint scan: measured buildings rise as outlines, a circle finds open lawn between them,
 * a tap locks the sphere there. The native owner calls this on its main thread, feeds it surveys
 * from [SiteSurveyor], and discards both on tracking loss or rescan.
 *
 * Everything is kept as geometry around the viewer and projected again for every frame.
 */
class BlueprintScan {
    companion object {
        private const val SHORTEST = 3.0
        /** Normal wait for lawn when buildings have already been found. */
        private const val LAWN_PATIENCE = 7.0
        private const val HINT_HOLD = 2.0
        private const val SEARCH = 1.5
        private const val DOME = .5
        private const val REVEAL = 4.2
    }

    /** What is being placed, at its starting size or as much of it as the buildings allow. Null fits a sphere to the open ground instead. */
    var model: SceneModel? = null
        set(value) {
            if (field != value) outdated = true
            field = value
        }

    /** The offered spot was chosen for another model. */
    private var outdated = false

    /** Set to explain a recorded scan. The app never does. */
    internal var observer: SurveyObserver? = null

    private var start = Double.NaN
    private var phase = BlueprintPhase.SCANNING
    private var phaseAt = 0.0
    private var survey: SiteSurvey? = null
    private val collection = SurveyProgress()
    private val guide = SlideGuide()
    private var measured: Measurements? = null
    private val born = mutableMapOf<Int, Double>()
    private var lastBorn = Double.NEGATIVE_INFINITY
    private var spot: OpenSpot? = null
    private var searched: SiteSurvey? = null
    private var hiddenSince = Double.NaN
    private var lookedAt = Double.NEGATIVE_INFINITY
    private var locked: SpherePlacement? = null
    private var lockedPlan: PlanPoint? = null
    private var trouble = ScanTrouble.NO_BUILDING
    private var hint: String? = null
    private var hintAt = Double.NEGATIVE_INFINITY

    /** Floors above the street, counted from zero, when the user corrected the scale. */
    var floor: Int? = null
        private set

    /** Measured, corrected or assumed height above the ground for this scan. */
    val eyeHeightMeters get() = measured?.eye ?: floor?.let { SiteSurvey.eyeHeightOnFloor(it) } ?: SpherePlacement.EYE_HEIGHT_METERS

    /** The floor that best explains the current scale, for the first step of a correction. */
    val likelyFloor get() = max(0, ((eyeHeightMeters - SiteSurvey.EYE_ABOVE_FLOOR) / SiteSurvey.STOREY_METERS).roundToInt())

    val wantsImages get() = phase == BlueprintPhase.SCANNING

    /** Copy only confirmed geometry, at the same corrected scale as the preview. */
    internal fun streetWalls(): List<StreetWall> {
        val origin = survey?.origin ?: return emptyList()
        val m = measured ?: return emptyList()
        return m.walls.sortedByDescending { it.trace.score }.mapNotNull { wall ->
            StreetWall(
                origin.xMeters + wall.left.x, origin.zMeters + wall.left.z,
                origin.xMeters + wall.right.x, origin.zMeters + wall.right.z,
                origin.yMeters - m.eye, wall.height,
            ).takeIf { it.valid() }
        }.take(StreetLight.MAX_WALLS)
    }

    fun accept(result: SiteSurvey) {
        if (phase != BlueprintPhase.SCANNING || start.isNaN()) return
        survey = result
        measured = result.measure(floor, observer)
    }

    fun correctFloor(value: Int) {
        if (phase == BlueprintPhase.REVEALING || phase == BlueprintPhase.FINISHED) return
        floor = value.coerceIn(0, 90)
        measured = survey?.measure(floor, observer)
        spot = null
        searched = null
        hiddenSince = 0.0
        lookedAt = 0.0
    }

    /** Take the offered spot, or stand the sphere where the ray meets the ground. Null at or above the horizon. */
    fun tap(frame: BlueprintFrame, x: Double, y: Double, seconds: Double): SpherePlacement? {
        if (frame.session !== this || phase != BlueprintPhase.CHOOSING && phase != BlueprintPhase.WEAK) return null
        val spot = frame.camera.place(x, y, PlacementParameters.DEFAULT)?.onGround(eyeHeightMeters)
        val offer = offer()
        if (frame.offersSpot && offer != null) {
            fun on(shape: SpherePlacement, reach: Double) = frame.camera.projectSphere(shape)
                ?.let { hypot(x - it.center.xPixels, y - it.center.yPixels) < reach * it.widthPixels } ?: false
            // The dome that is drawn there hides the ground behind it. In front of it another place can still be chosen.
            val dome = sized(offer).let { resized(it, 2 * domeRadius(it.parameters.diameterMeters)) }
            val behind = spot == null || plan(spot).range > plan(offer).range
            if (on(offer, .65) || behind && on(dome, .5)) return lock(sized(offer), seconds)
        }
        if (spot == null) return null
        return lock(sized(besideBuildings(spot) ?: return null), seconds)
    }

    private fun started(placement: SpherePlacement) = model?.let(placement::atStartingSize) ?: placement

    /** The size that will be placed: the starting size, or smaller where a measured building is too close for it. */
    private fun sized(placement: SpherePlacement): SpherePlacement {
        val start = started(placement)
        val m = measured?.takeIf { it.walls.isNotEmpty() } ?: return start
        val size = start.parameters.diameterMeters
        val fitted = fitted(size, survey!!.clearance(plan(start), m))
        return if (fitted == size) start else resized(start, fitted)
    }

    private fun fitted(size: Double, clearance: Double) = (BuildingGap.widest(clearance) / spread).coerceIn(smallest(size), size)

    private fun smallest(size: Double) = min(size, PlacementParameters.MIN_DIAMETER_METERS)

    /** Width for each meter of size. A figure's size is its height, and Unit-01 is widest sitting down. */
    private val spread get() = if (model == SceneModel.UNIT01) .76 else 1.0

    private fun resized(placement: SpherePlacement, size: Double) =
        PlacementParameters.onGround(placement.parameters.distanceMeters, size)?.let(placement::adjusted) ?: placement

    private fun plan(placement: SpherePlacement): PlanPoint {
        val o = survey?.origin ?: placement.origin
        return PlanPoint(placement.center.xMeters - o.xMeters, placement.center.zMeters - o.zMeters)
    }

    /**
     * The tapped ground, or a little farther from a building that leaves no room there even for the smallest size.
     * Null for a tap on a building, which is no ground, and where anything would touch one.
     */
    private fun besideBuildings(spot: SpherePlacement): SpherePlacement? {
        val m = measured?.takeIf { it.walls.isNotEmpty() } ?: return spot
        val s = survey!!
        val p = plan(spot)
        // The distance has a lower limit, so the spot can be farther along the line of sight than the ground.
        val depth = spot.origin.yMeters - spot.center.yMeters + spot.parameters.elevationOffsetMeters
        val seen = PlanPoint(p.x * m.eye / depth, p.z * m.eye / depth)
        if (m.walls.any { BuildingGap.covers(it, seen, m.eye) }) return null
        val width = smallest(started(spot).parameters.diameterMeters) * spread
        val needed = BuildingGap.needed(width)
        if (s.clearance(p, m) >= needed) return spot
        return BuildingGap.clear(p, m, needed).takeIf { s.clearance(it, m) >= needed }
            ?.let { standing(it, spot.parameters.diameterMeters) }
            ?.takeIf { !it.parameters.nearby }
            ?: spot.takeIf { s.clearance(p, m) > width / 2 }
    }

    fun takeOffer(seconds: Double): SpherePlacement? {
        if (phase != BlueprintPhase.CHOOSING) return null
        return lock(sized(offer() ?: return null), seconds)
    }

    private fun lock(placement: SpherePlacement, seconds: Double): SpherePlacement {
        locked = placement
        lockedPlan = plan(placement)
        enter(BlueprintPhase.REVEALING, seconds)
        return placement
    }

    private fun offer(): SpherePlacement? = spot?.let { standing(it.center, it.diameter) }

    private fun look(camera: PlacementCamera): OpenSpot? {
        outdated = false
        return survey!!.spot(measured!!, camera, observer, model?.let { ::share })
    }

    /** How much of its starting size the model keeps at a place, from 0 to 1. */
    private fun share(p: PlanPoint, clearance: Double): Double {
        val size = started(standing(p, PlacementParameters.MIN_DIAMETER_METERS) ?: return 0.0).parameters.diameterMeters
        return fitted(size, clearance) / size
    }

    private fun standing(at: PlanPoint, diameter: Double): SpherePlacement? {
        val s = survey ?: return null
        val foot = s.world(at, 0.0, eyeHeightMeters) ?: return null
        val parameters = PlacementParameters.onGround(hypot(at.range, eyeHeightMeters), diameter) ?: return null
        val center = WorldPoint.create(foot.xMeters, foot.yMeters + parameters.elevationOffsetMeters, foot.zMeters) ?: return null
        return SpherePlacement(s.origin, center, parameters).takeIf { it.isOutsideShell() }
    }

    private fun enter(next: BlueprintPhase, seconds: Double) {
        phase = next
        phaseAt = seconds
    }

    private fun progress(camera: PlacementCamera, seconds: Double, still: Boolean) {
        val elapsed = seconds - start
        val walls = measured?.walls.orEmpty()
        if (phase == BlueprintPhase.SCANNING) {
            for (w in walls) if (w.index !in born) {
                lastBorn = max(seconds, lastBorn + .35)
                born[w.index] = lastBorn
            }
            val s = survey
            if (collection.needsMoreViews(elapsed, s?.samples ?: 0, walls.isNotEmpty(), s?.pendingWall == true)) return
            val settled = walls.isNotEmpty() && seconds - lastBorn > 1.9
            if (settled && elapsed > SHORTEST) {
                if (searched !== survey || elapsed > LAWN_PATIENCE) {
                    searched = survey
                    spot = look(camera)
                }
                if (spot != null || elapsed > LAWN_PATIENCE) enter(BlueprintPhase.SEARCHING, seconds)
            } else if (walls.isEmpty() && collection.givesUp(elapsed)) {
                trouble = when {
                    s?.dark == true -> ScanTrouble.DARK
                    s == null || s.samples < 6 -> ScanTrouble.STILL
                    else -> ScanTrouble.NO_BUILDING
                }
                enter(BlueprintPhase.WEAK, seconds)
            }
        }
        if (phase == BlueprintPhase.SEARCHING && (spot == null || seconds - phaseAt > if (still) .6 else SEARCH)) {
            enter(BlueprintPhase.CHOOSING, seconds)
            hiddenSince = if (sees(camera)) Double.NaN else seconds - .5
        }
        // The offer stays put while it can be seen. Turn away for a moment and look for another one.
        if (phase == BlueprintPhase.CHOOSING && walls.isNotEmpty()) {
            if (outdated) spot = look(camera) ?: spot
            if (sees(camera)) hiddenSince = Double.NaN
            else if (hiddenSince.isNaN()) hiddenSince = seconds
            else if (seconds - max(hiddenSince, lookedAt) > 1) {
                spot = look(camera) ?: spot
                lookedAt = seconds
            }
        }
        if (phase == BlueprintPhase.REVEALING && seconds - phaseAt > if (still) 1.2 else REVEAL) {
            enter(BlueprintPhase.FINISHED, seconds)
        }
    }

    private fun sees(camera: PlacementCamera) = offer()?.let { camera.project(it.center) }?.inViewport == true

    /** The checkmark comes with the search for ground, which needs a measured building and never returns to scanning. */
    private fun slide(camera: PlacementCamera, seconds: Double): SlideGuidance? {
        if (phase != BlueprintPhase.SCANNING && phase != BlueprintPhase.SEARCHING) return null
        return guide.advance(camera, seconds, survey?.samples ?: 0, measured?.walls.orEmpty().isNotEmpty(),
            survey?.pendingWall == true, phase == BlueprintPhase.SEARCHING)
    }

    fun advance(camera: PlacementCamera, seconds: Double, reducedMotion: Boolean): BlueprintFrame {
        if (start.isNaN()) start = seconds
        progress(camera, seconds, reducedMotion)
        val m = measured
        val ink = BlueprintInk(camera, survey, eyeHeightMeters)
        val age = if (phase == BlueprintPhase.REVEALING) seconds - phaseAt else 0.0
        val done = phase == BlueprintPhase.FINISHED
        // Drawings leave as the picture returns to normal.
        val fade = if (done) 0.0 else 1 - smooth(.15, .9, age)
        val dim = if (done) 0.0 else when (phase) {
            BlueprintPhase.WEAK -> 1 - smooth(0.0, .6, seconds - phaseAt)
            else -> smooth(0.0, .6, seconds - start) * (1 - smooth(.35, 1.5, age))
        }
        if (m != null && fade > 0) {
            for (w in m.walls) building(ink, w, seconds - (born[w.index] ?: continue), fade, reducedMotion)
            roofs(ink, m, seconds, fade, reducedMotion)
            for (w in m.walls) dimensions(ink, w, m.scale, seconds - (born[w.index] ?: continue), fade, reducedMotion)
        }
        var readout = when {
            m == null || m.walls.isEmpty() -> ""
            phase == BlueprintPhase.SCANNING -> "measuring " + buildings(m)
            else -> buildings(m) + " measured"
        }
        val open = spot
        if (m != null && open != null && phase != BlueprintPhase.SCANNING && phase != BlueprintPhase.FINISHED) {
            readout = search(ink, m, open, seconds, fade, reducedMotion)
        }
        if (phase == BlueprintPhase.REVEALING) reveal(ink, m, age, reducedMotion)
        return BlueprintFrame(
            phase, status(m, camera, seconds), if (phase == BlueprintPhase.REVEALING) "" else readout, basis(m),
            phase == BlueprintPhase.CHOOSING && sees(camera), slide(camera, seconds),
            ink.lines().trimmed(), ink.panels.trimmed(), uniforms(camera, dim, age, reducedMotion), camera, this,
        )
    }

    private fun uniforms(camera: PlacementCamera, dim: Double, age: Double, still: Boolean): FloatArray {
        val u = FloatArray(8)
        if (phase == BlueprintPhase.FINISHED) return u
        u[0] = camera.width.toFloat()
        u[1] = camera.height.toFloat()
        u[2] = dim.toFloat()
        u[3] = (if (still) smooth(.1, .9, age) else ((age - .6) / 1.3).coerceIn(0.0, 1.0)).toFloat()
        locked?.let { camera.projectSphere(it) }?.let {
            u[4] = it.center.xPixels.toFloat()
            u[5] = it.center.yPixels.toFloat()
            u[6] = (it.widthPixels / 2).toFloat()
        }
        u[7] = if (still) 1f else 0f
        return u
    }

    /** The arrow asks for the movement. Native labels announce changes, so give each message time to be heard. */
    private fun scanning(m: Measurements?, elapsed: Double): String {
        val initial = "Scanning the buildings"
        val s = survey
        if (elapsed < 1.25) return initial
        if (elapsed - hintAt >= HINT_HOLD) {
            val next = if (m?.walls.isNullOrEmpty() && s?.dark == true && !s.pendingWall) "Try a brighter wall." else initial
            if (next != hint) {
                hint = next
                hintAt = elapsed
            }
        }
        return hint ?: initial
    }

    private fun status(m: Measurements?, camera: PlacementCamera, seconds: Double) = when (phase) {
        BlueprintPhase.SCANNING -> scanning(m, seconds - start)
        BlueprintPhase.SEARCHING -> "Finding the ground"
        BlueprintPhase.CHOOSING -> spot.let {
            if (it == null) "No open lawn found. Tap the ground yourself." else if (sees(camera) || seconds - hiddenSince < .5) "Tap the ground" else turn(it, camera)
        }
        BlueprintPhase.WEAK -> trouble.guidance + " Tap the ground yourself" + when (trouble) {
            ScanTrouble.STILL -> ", or rescan and keep sliding sideways."
            ScanTrouble.NO_BUILDING -> ", or rescan with a roof and the ground in view."
            ScanTrouble.DARK -> "."
        }
        BlueprintPhase.REVEALING, BlueprintPhase.FINISHED ->
            (if (model == null) "Locked · " else "Placed · ") + (if (m?.scale == SurveyScale.WINDOW_ROWS || floor != null) "" else "≈") + "${lockedPlan?.range?.roundToInt() ?: 0} m away"
    }

    /** Which way to the lawn, once it is out of view. */
    private fun turn(open: OpenSpot, camera: PlacementCamera): String {
        val m = camera.directionToPixels()
        // Sideways part of the way there, seen from the camera's heading.
        val side = m[6] * open.center.z - m[8] * open.center.x
        val ahead = m[6] * open.center.x + m[8] * open.center.z
        return when {
            ahead > 0 && abs(side) < .25 * ahead -> "Tilt the phone to see the open lawn"
            side > 0 -> "Turn right to see the open lawn"
            else -> "Turn left to see the open lawn"
        }
    }

    private fun basis(m: Measurements?) = when {
        floor != null -> "Scaled for floor $floor"
        // A tap by hand still needs a height above the ground.
        (m == null || m.walls.isEmpty()) && phase != BlueprintPhase.WEAK -> ""
        m?.scale == SurveyScale.WINDOW_ROWS -> "Estimated from window rows, give or take 20%"
        else -> "Rough scale. Assumes you are 30 m up."
    }

    private fun buildings(m: Measurements): String {
        // Two walls that meet at a corner belong to one building.
        val groups = m.walls.indices.toMutableList()
        for (i in m.walls.indices) for (j in 0 until i) if (meet(m.walls[i], m.walls[j]) != null) {
            val from = groups[i]
            for (k in groups.indices) if (groups[k] == from) groups[k] = groups[j]
        }
        val n = groups.distinct().size
        return if (n == 1) "1 building" else "$n buildings"
    }

    private fun meet(a: SurveyedWall, b: SurveyedWall): PlanPoint? {
        val limit = max(1.5, .02 * a.left.range)
        return when {
            a.left.to(b.right) < limit -> a.left
            a.right.to(b.left) < limit -> a.right
            else -> null
        }
    }

    private fun rise(w: SurveyedWall, age: Double, still: Boolean): Double {
        if (still) return 1.0
        if (w.storeys < 5) return ease(age / .7)
        // Whole storeys, one after another.
        return (ceil(w.storeys * ease(age / 1.3)) / w.storeys).coerceIn(0.0, 1.0)
    }

    private fun building(ink: BlueprintInk, w: SurveyedWall, age: Double, fade: Double, still: Boolean) {
        if (age <= 0) return
        val up = rise(w, age, still)
        val fresh = if (still) 0.0 else exp(-max(0.0, age - .35) * 2.8)
        val k = (.4 + .7 * fresh) * fade * if (still) smooth(0.0, .4, age) else 1.0
        val t = w.trace
        fun top(f: Double) = w.left.range * (t.left.top - t.left.foot) * (1 - f) + w.right.range * (t.right.top - t.right.foot) * f
        fun p(f: Double, v: Double) = ink.at(w.left.mix(w.right, f), top(f) * v)
        ink.panel(p(0.0, 0.0), p(1.0, 0.0), p(0.0, up), p(1.0, up), .05 * k, .30 * k)
        ink.line(p(0.0, 0.0), p(0.0, up), 1.7, Tint.WHITE, 1.4 * k)
        ink.line(p(1.0, 0.0), p(1.0, up), 1.7, Tint.WHITE, 1.4 * k)
        ink.line(p(0.0, 0.0), p(1.0, 0.0), 1.4, Tint.WHITE, 1.1 * k)
        ink.line(p(0.0, up), p(1.0, up), 1.8, Tint.WHITE, 1.6 * k)
        for (f in t.pillars) ink.line(p(f, 0.0), p(f, up), .8, Tint.WHITE, .55 * k)
        if (w.storeys >= 5) {
            // The measured spacing, counted down from the roof.
            val step = t.storey / (t.left.top - t.left.foot)
            var v = 1 - step
            while (v > 0) {
                if (v <= up) ink.line(p(0.0, v), p(1.0, v), .8, Tint.WHITE, .5 * k)
                v -= step
            }
        }
    }

    /** A roof closes only where two measured walls meet. One wall says nothing about a building's depth. */
    private fun roofs(ink: BlueprintInk, m: Measurements, seconds: Double, fade: Double, still: Boolean) {
        for (i in m.walls.indices) for (j in 0 until i) {
            val a = m.walls[i]
            val b = m.walls[j]
            val corner = meet(a, b) ?: continue
            val age = seconds - max(born[a.index] ?: continue, born[b.index] ?: continue) - .5
            val k = (if (still) smooth(0.0, .4, age) else ease(age / .6)) * fade * .7
            val p = if (a.left.to(corner) < a.right.to(corner)) a.right else a.left
            val q = if (b.left.to(corner) < b.right.to(corner)) b.right else b.left
            val far = PlanPoint(p.x + q.x - corner.x, p.z + q.z - corner.z)
            ink.line(ink.at(p, a.height), ink.at(p.mix(far, k), a.height), 1.4, Tint.WHITE, k)
            ink.line(ink.at(q, b.height), ink.at(q.mix(far, k), b.height), 1.4, Tint.WHITE, k)
        }
    }

    private fun dimensions(ink: BlueprintInk, w: SurveyedWall, scale: SurveyScale, age: Double, fade: Double, still: Boolean) {
        val up = rise(w, age, still)
        val k = smooth(.25, .5, age) * fade
        if (k <= 0) return
        val gap = max(.8, .025 * w.left.range)
        fun height(corner: PlanPoint, other: PlanPoint, side: Double): Boolean {
            val away = corner.mix(other, -gap / w.width)
            val foot = ink.at(away, 0.0) ?: return true
            val top = ink.at(away, w.height * up) ?: return true
            val x = min(foot.xPixels, top.xPixels) * (side + 1) / 2 + max(foot.xPixels, top.xPixels) * (1 - side) / 2
            val fits = ink.label(meters(w.height * up, scale), x - side * 20 * ink.unit, (foot.yPixels + top.yPixels) / 2, 26.0,
                Tint.AMBER, k, (side + 1) / 2)
            if (fits) ink.dimension(foot, top, Tint.AMBER, k)
            return fits
        }
        height(w.left, w.right, 1.0) || height(w.right, w.left, -1.0)

        // The width of a wall that runs on behind something else is unknown.
        if (!w.trace.closedLeft || !w.trace.closedRight) return
        val share = if (still) 1.0 else ease((age - .7) / .5)
        val wide = smooth(.7, .8, age) * fade
        if (wide <= 0) return
        val sky = w.trace.left.top > 0
        val a = ink.at(w.left, if (sky) w.height else 0.0) ?: return
        val b = ink.at(w.right, if (sky) w.height else 0.0) ?: return
        val dx = b.xPixels - a.xPixels
        val dy = b.yPixels - a.yPixels
        val size = hypot(dx, dy)
        if (size < 44 * ink.unit) return
        // Away from the wall: above a skyline, below a foot.
        val out = 22 * ink.unit * if (sky) -1 else 1
        val nx = -dy / size * out
        val ny = dx / size * out
        val label = 1 + 26 * ink.unit / abs(out)
        val anchor = (.5 - .7 * nx / abs(out)).coerceIn(0.0, 1.0)
        val x = (a.xPixels + b.xPixels) / 2 + nx * label
        val y = (a.yPixels + b.yPixels) / 2 + ny * label
        if (!ink.label(meters(w.width * share, scale), x, y, 26.0, Tint.AMBER, wide, anchor)) return
        val ex = a.xPixels + dx * share
        val ey = a.yPixels + dy * share
        ink.line(a.xPixels + nx, a.yPixels + ny, ex + nx, ey + ny, 1.5, Tint.AMBER, wide)
        for ((px, py) in arrayOf(a.xPixels to a.yPixels, ex to ey)) {
            ink.line(px + nx * .55, py + ny * .55, px + nx * 1.45, py + ny * 1.45, 1.5, Tint.AMBER, wide)
        }
    }

    private fun search(ink: BlueprintInk, m: Measurements, open: OpenSpot, seconds: Double, fade: Double, still: Boolean): String {
        val searching = phase == BlueprintPhase.SEARCHING
        val age = seconds - phaseAt
        // Start at the edge of the lawn, on the side of the nearest wall, and move in to where the sphere fits.
        val nearest = m.walls.minBy { it.nearest(open.center).to(open.center) }.nearest(open.center)
        val t = if (still || !searching) 1.0 else ease(age / (SEARCH - .2))
        val shift = .4 * open.clear * (1 - t)
        val center = open.center.mix(nearest, shift / open.center.to(nearest))
        // The number always belongs to the circle on screen, which never leaves the lawn.
        val clear = open.clear - 2 * shift
        val size = offer()?.let(::sized)?.parameters?.diameterMeters ?: open.diameter
        val figure = model != null && model != SceneModel.SPHERE
        // A model only needs the lawn for its base. Its size already leaves room to the buildings.
        val fits = model != null || clear >= size
        val gone = phase == BlueprintPhase.REVEALING
        val taken = lockedPlan?.let { it.to(open.center) < .5 } ?: true
        val k = fade * if (searching) smooth(0.0, .25, age) else 1.0
        ink.ring(center, clear / 2, 1.9, if (fits) Tint.AMBER else Tint.WHITE, k)
        if (!figure) ink.ring(center, size / 2, 1.1, Tint.WHITE, .45 * k, dashed = true)
        ties(ink, m, center, 0.0, 1.0, Tint.WHITE, k * smooth(.1, .35, if (searching) age else 1.0))
        if (!searching && !gone) {
            val grow = if (still) 1.0 else smooth(0.0, DOME, age)
            val seen = smooth(0.0, DOME, age)
            val radius = domeRadius(size)
            dome(ink, open.center, radius, grow, .75 * seen)
            val height = radius * (1 + SphereProfile.CENTER_ABOVE_GROUND)
            val side = side(open.center, radius * 1.2)
            val mark = ink.dimension(ink.at(side, 0.0), ink.at(side, height * grow), Tint.AMBER, seen * fade)
            // The model's size is known even where the scan's scale is assumed.
            val scale = if (model == null) m.scale else SurveyScale.WINDOW_ROWS
            if (mark != null) ink.label(meters(height * grow, scale), mark[0] + 20 * ink.unit, mark[1], 26.0, Tint.AMBER, seen * fade, 0.0)
        } else if (gone && !taken) {
            dome(ink, open.center, domeRadius(size), 1.0, .75 * fade)
        }
        val lawn = "${meters(clear, m.scale)} of open lawn"
        return when {
            model == null -> "$lawn ${if (fits) "≥" else "<"} ${size.roundToInt()} m sphere"
            figure || searching -> lawn
            else -> {
                val gap = survey!!.clearance(open.center, m) - size / 2
                "${size.roundToInt()} m sphere, ${if (m.scale == SurveyScale.ASSUMED) "≈" else ""}${gap.toInt()} m clear of buildings"
            }
        }
    }

    /** A figure's size is its height, so its dome reaches just that high. */
    private fun domeRadius(size: Double) =
        if (model == null || model == SceneModel.SPHERE) size / 2 else size / (1 + SphereProfile.CENTER_ABOVE_GROUND)

    private fun ties(ink: BlueprintInk, m: Measurements, from: PlanPoint, solid: Double, share: Double, tint: Tint, k: Double) {
        if (k <= 0) return
        val near = m.walls.map { it.nearest(from) }.sortedBy { it.to(from) }.take(3)
        for (p in near) {
            val length = from.to(p)
            if (length <= solid) continue
            // A solid sphere hides what runs behind it.
            ink.ground(from.mix(p, solid / length), p, share, 1.3, tint, .85 * k, dashed = true) {
                solid > 0 && it.range > from.range && ink.at(it, 0.0).let { dot -> dot != null && inside(ink.camera, dot) }
            }
            val mid = ink.at(from.mix(p, .55), 0.0) ?: continue
            val text = (if (m.scale == SurveyScale.ASSUMED) "≈" else "") + "${from.to(p).roundToInt()} m"
            if (solid > 0 && inside(ink.camera, mid)) continue
            ink.label(text, mid.xPixels, mid.yPixels - 26 * ink.unit, 25.0, Tint.WHITE, k * smooth(.5, .9, share), .5)
        }
    }

    private fun inside(camera: PlacementCamera, p: ProjectedPoint): Boolean {
        val circle = locked?.let { camera.projectSphere(it) } ?: return false
        return hypot(p.xPixels - circle.center.xPixels, p.yPixels - circle.center.yPixels) < .51 * circle.widthPixels
    }

    private fun reveal(ink: BlueprintInk, m: Measurements?, age: Double, still: Boolean) {
        val placement = locked ?: return
        val center = lockedPlan ?: return
        val radius = domeRadius(placement.parameters.diameterMeters)
        val offered = spot?.let { it.center.to(center) < .5 } ?: false
        val grow = if (still || offered) 1.0 else ease(age / .6)
        val foot = ink.world(placement, center) ?: return
        dome(ink, center, radius, grow, .9 * (1 - smooth(1.25, 1.9, age)), foot)
        ink.ring(center, radius * .933, 2.0, Tint.AMBER, 1 - smooth(.7, 1.5, age))
        if (m != null && m.walls.isNotEmpty()) {
            val k = if (still) 0.0 else smooth(2.0, 2.4, age) * (1 - smooth(3.6, 4.1, age))
            ties(ink, m, center, radius, ease((age - 2.0) / .7), Tint.AMBER, k)
        }
    }

    // Placements stand at the height the tap ray met the ground, which is the plan's zero.
    private fun BlueprintInk.world(placement: SpherePlacement, center: PlanPoint): Double? =
        if (survey == null || at(center, 0.0) == null) null else
            placement.center.yMeters - placement.parameters.elevationOffsetMeters - (survey!!.origin.yMeters - eyeHeightMeters)

    private fun side(center: PlanPoint, reach: Double): PlanPoint {
        val r = center.range
        return PlanPoint(center.x - center.z / r * reach, center.z + center.x / r * reach)
    }

    private fun dome(ink: BlueprintInk, c: PlanPoint, radius: Double, grow: Double, k: Double, foot: Double = 0.0) {
        if (k <= .004 || grow <= 0) return
        val rise = SphereProfile.CENTER_ABOVE_GROUND
        val low = asin(-rise)
        val high = low + (PI / 2 - low) * grow
        val eye = eyeHeightMeters - radius * rise
        val away = sqrt(c.x * c.x + c.z * c.z + eye * eye)
        fun at(lat: Double, lon: Double) = ink.at(
            PlanPoint(c.x + radius * cos(lat) * cos(lon), c.z + radius * cos(lat) * sin(lon)), foot + radius * (rise + sin(lat)),
        )
        fun front(lat: Double, lon: Double) = (-cos(lat) * (cos(lon) * c.x + sin(lon) * c.z) + sin(lat) * eye) / away > -.05
        for (j in 0 until 20) {
            val lon = j * PI / 10
            var last = at(low, lon)
            for (i in 1..12) {
                val lat = low + (high - low) * i / 12
                val next = at(lat, lon)
                ink.line(last, next, .9, Tint.WHITE, k * if (front(lat, lon)) .62 else .12)
                last = next
            }
        }
        for (j in 0..8) {
            val lat = low + (PI / 2 - low) * j / 9
            if (lat > high) break
            var last = at(lat, 0.0)
            for (i in 1..48) {
                val lon = i * PI / 24
                val next = at(lat, lon)
                ink.line(last, next, .9, Tint.WHITE, k * if (front(lat, lon)) .5 else .12)
                last = next
            }
        }
    }

    /** Tenths only where the scale was measured. */
    private fun meters(value: Double, scale: SurveyScale): String {
        if (scale == SurveyScale.ASSUMED) return "≈${value.roundToInt()} m"
        if (value >= 99.95) return "${value.roundToInt()} m"
        val tenths = (value * 10).roundToInt()
        return "${tenths / 10}.${tenths % 10} m"
    }

    private fun smooth(from: Double, to: Double, value: Double): Double {
        val x = ((value - from) / (to - from)).coerceIn(0.0, 1.0)
        return x * x * (3 - 2 * x)
    }

    private fun ease(value: Double): Double {
        val x = value.coerceIn(0.0, 1.0)
        return if (x < .5) 4 * x * x * x else 1 - (2 - 2 * x).pow(3) / 2
    }
}
