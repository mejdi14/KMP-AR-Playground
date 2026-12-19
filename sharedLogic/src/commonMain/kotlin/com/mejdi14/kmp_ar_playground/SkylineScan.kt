package com.mejdi14.kmp_ar_playground

import kotlin.math.*

enum class ScanPhase { MAPPING, CHOOSING, WEAK, REVEALING, FINISHED }

/** Immutable display payload. Hit testing uses exactly the circles submitted for this camera. */
class ScanFrame internal constructor(
    val uniforms: FloatArray,
    val phase: ScanPhase,
    val percent: Int,
    internal val session: SkylineScan,
) {
    val showBuilding get() = phase == ScanPhase.FINISHED || uniforms[7] > 0f

    internal fun hit(x: Double, y: Double): Int? {
        if (phase != ScanPhase.CHOOSING || !x.isFinite() || !y.isFinite()) return null
        val unit = min(uniforms[0], uniforms[1])
        return (0..2).mapNotNull { i ->
            val j = 8 + 4 * i
            val dx = x - uniforms[j]
            val dy = y - uniforms[j + 1]
            val r = uniforms[j + 2]
            if (r <= 0 || uniforms[j + 3] < .25f) return@mapNotNull null
            val distance = min(hypot(dx, dy) / r, hypot(dx, dy + r + .067 * unit) / (.053 * unit))
            if (distance <= 1.15) i to distance else null
        }.minByOrNull { it.second }?.first
    }
}

/**
 * One scan in one tracking world. The native owner serializes calls and discards this
 * instance on tracking loss or rescan. Only small edge summaries survive a sample.
 */
class SkylineScan {
    companion object {
        const val SIDE = 160
        private const val COLUMNS = 40
        private const val DURATION = 4.55
    }

    private data class Edge(val x: Int, val y: Int, val score: Double)
    private class Sample(val camera: PlacementCamera, val edges: List<Edge>)
    private class Site(val foot: WorldPoint, val placement: SpherePlacement, val scale: Double)
    private var start = Double.NaN
    private var lastSample = Double.NEGATIVE_INFINITY
    private var previous: Sample? = null
    private var sites = emptyList<Site>()
    private var selected = -1
    private var selectedAt = 0.0
    private var phase = ScanPhase.MAPPING
    private var contour = FloatArray(COLUMNS)

    fun needsImage(seconds: Double) = phase == ScanPhase.MAPPING && seconds - lastSample >= .32

    fun choose(frame: ScanFrame, x: Double, y: Double, seconds: Double): SpherePlacement? {
        if (phase != ScanPhase.CHOOSING || frame.session !== this) return null
        selected = frame.hit(x, y) ?: return null
        selectedAt = seconds
        phase = ScanPhase.REVEALING
        return sites[selected].placement
    }

    fun advance(
        camera: PlacementCamera, seconds: Double, reducedMotion: Boolean, luma: ByteArray?,
    ): ScanFrame {
        if (start.isNaN()) start = seconds
        val w = camera.width
        val h = camera.height
        val unit = min(w, h)
        val elapsed = max(0.0, seconds - start)
        val duration = if (reducedMotion) .8 else DURATION
        val progress = min(1.0, elapsed / duration)
        if (phase == ScanPhase.MAPPING) {
            if (needsImage(seconds) && luma?.size == SIDE * SIDE) {
                val edges = analyze(luma, w, h)
                contour = profile(edges)
                sites = previous?.let { locate(camera, edges, it) }.orEmpty()
                previous = Sample(camera, edges)
                lastSample = seconds
            }
            if (progress >= 1.0) {
                phase = if (sites.size == 3 && seconds - lastSample < .55) ScanPhase.CHOOSING else ScanPhase.WEAK
                previous = null
            }
        }
        val age = if (selected < 0) -1.0 else max(0.0, seconds - selectedAt)
        if (age >= 3.25 || reducedMotion && selected >= 0) phase = ScanPhase.FINISHED
        // vec4 layout shared by Metal and GL: viewport/time, animation, three circles, 40 roof heights.
        val u = FloatArray(20 + COLUMNS)
        if (phase != ScanPhase.WEAK && phase != ScanPhase.FINISHED) {
            u[0] = w.toFloat()
            u[1] = h.toFloat()
            u[2] = if (reducedMotion) 0f else (elapsed % 120).toFloat()
            u[3] = progress.toFloat()
            u[4] = if (reducedMotion || contour.none { it > 0 }) 0f else
                ((1 - .72 * smooth(elapsed - duration)) * (1 - smooth(age / 1.7)) *
                    (1 - smooth((elapsed - duration - 2) / 2))).toFloat()
            u[5] = selected.toFloat()
            u[6] = smooth(age / .35).toFloat()
            u[7] = ((age - 1.7) / 1.55).coerceIn(0.0, 1.0).toFloat()
            contour.copyInto(u, 20)
            if (phase != ScanPhase.MAPPING) sites.forEachIndexed { index, site ->
                val projection = camera.projectSphere(site.placement) ?: return@forEachIndexed
                val foot = camera.project(site.foot) ?: return@forEachIndexed
                val chosen = selected == index
                val grow = if (chosen) smooth((age - .18) / 1.52) else 0.0
                val radius = projection.widthPixels * .5
                val small = radius * site.scale
                val j = 8 + 4 * index
                u[j] = (foot.xPixels + (projection.center.xPixels - foot.xPixels) * grow).toFloat()
                val initial = foot.yPixels - small * .56
                u[j + 1] = (initial + (projection.center.yPixels - initial) * grow).toFloat()
                u[j + 2] = (small + (radius - small) * grow).toFloat()
                val appear = if (reducedMotion) 1.0 else smooth((elapsed - duration - .16 * index) / .56)
                u[j + 3] = (appear * if (chosen) 1.0 else 1 - smooth(age / .52)).toFloat()
            }
        }
        return ScanFrame(u, phase, (100 * progress).toInt(), this)
    }

    private fun smooth(value: Double): Double {
        val x = value.coerceIn(0.0, 1.0)
        return x * x * (3 - 2 * x)
    }

    // Seek runs of vertical contrast backed by texture below and quieter sky above.
    // Cap each gradient so a single headlight cannot outvote a long, dim edge.
    private fun analyze(data: ByteArray, width: Double, height: Double): List<Edge> {
        fun value(i: Int) = data[i].toInt() and 255
        val gradient = IntArray(data.size)
        val texture = IntArray(data.size)
        for (i in SIDE until data.size - SIDE) {
            val dy = abs(value(i + SIDE) - value(i - SIDE))
            gradient[i] = min(dy, 32)
            texture[i] = min(24, dy + abs(value(i + 1) - value(i - 1)))
        }
        val result = mutableListOf<Edge>()
        val top = max(18, (.15 * SIDE + .27 * SIDE * min(width / height, 1.0)).toInt())
        for (x in 6 until SIDE - 6) {
            var best = 0.0
            var row = 0
            for (y in top..SIDE * 4 / 5) {
                var run = 0
                var above = 0
                var below = 0
                var support = 0
                for (i in y * SIDE + x - 5..y * SIDE + x + 5) {
                    val edge = maxOf(gradient[i - SIDE], gradient[i], gradient[i + SIDE])
                    run += edge
                    if (edge >= 9) support++
                    for (d in 3..15 step 3) {
                        above += texture[i - d * SIDE]
                        below += texture[i + d * SIDE]
                    }
                }
                if (support < 5 || gradient[y * SIDE + x] < 6 || below < 135 || above > 510) continue
                val score = run + below * .18 - above * .54
                // Prefer the first skyline boundary over a brighter street below it.
                if (row > 0 && y > row + 6) break
                if (score > max(105.0, best)) {
                    row = y
                    best = score
                }
            }
            if (row > 0) result.add(Edge(x, row, best))
        }
        return result
    }

    private fun profile(edges: List<Edge>): FloatArray {
        if (edges.size < 10) return FloatArray(COLUMNS)
        val heights = FloatArray(COLUMNS) { i ->
            val x = i * SIDE / COLUMNS + 2
            val local = edges.filter { abs(it.x - x) <= 10 }.map { it.y }.sorted()
            val y = if (local.isEmpty()) edges.minBy { abs(it.x - x) }.y else local[local.size / 3]
            (y + .5f) / SIDE
        }
        // Soften discontinuities in the wave without moving the actual placement rays.
        return FloatArray(COLUMNS) { i ->
            (heights[max(0, i - 1)] + 2 * heights[i] + heights[min(i + 1, COLUMNS - 1)]) / 4
        }
    }

    private fun locate(camera: PlacementCamera, edges: List<Edge>, prior: Sample): List<Site> {
        val w = camera.width
        val h = camera.height
        val unit = min(w, h)
        val distance = PlacementParameters.DEFAULT.distanceMeters
        val margin = .13 * unit
        val gap = .255 * min(w, 1.5 * h)
        val candidates = edges.mapNotNull { e ->
            val x = (e.x + .5) * w / SIDE
            val y = (e.y + .5) * h / SIDE
            if (x < margin || x > w - margin) return@mapNotNull null
            val foot = camera.pointAt(x, y, distance) ?: return@mapNotNull null
            val p = prior.camera.project(foot) ?: return@mapNotNull null
            val px = p.xPixels / prior.camera.width * SIDE - .5
            val py = p.yPixels / prior.camera.height * SIDE - .5
            if (prior.edges.none { abs(it.x - px) < 3 && abs(it.y - py) < 3 }) return@mapNotNull null
            val ridge = contour[e.x * COLUMNS / SIDE]
            val deviation = abs(y / h - ridge)
            x to e.copy(score = e.score * (1 - min(.65, deviation * 3)))
        }
        // Maximize joint quality and separation. Picking the strongest first can block both neighbors.
        var best = 0.0
        var triple = emptyList<Edge>()
        for ((x, middle) in candidates) {
            val left = candidates.filter { it.first <= x - gap }.maxByOrNull { it.second.score - 260 * it.first / w } ?: continue
            val right = candidates.filter { it.first >= x + gap }.maxByOrNull { it.second.score + 260 * it.first / w } ?: continue
            val span = right.first - left.first
            val imbalance = abs(2 * x - left.first - right.first)
            val score = left.second.score + middle.score + right.second.score + (320 * span - 225 * imbalance) / w
            if (score > best) {
                best = score
                triple = listOf(left.second, middle, right.second)
            }
        }
        return triple.map { e ->
            val x = (e.x + .5) * w / SIDE
            val y = (e.y + .5) * h / SIDE
            val initial = camera.place(x, y, PlacementParameters.DEFAULT) ?: return emptyList()
            val projected = camera.projectSphere(initial) ?: return emptyList()
            // Size by apparent angle. Range is the editable manual default, never inferred depth.
            val diameter = (160 * .52 * unit / projected.widthPixels).coerceIn(40.0, 400.0)
            val parameters = PlacementParameters.create(distance, diameter, diameter * .2775) ?: return emptyList()
            val final = initial.adjusted(parameters) ?: return emptyList()
            val full = camera.projectSphere(final) ?: return emptyList()
            val preview = unit * (.091 + .024 * (e.score / best * 3).coerceAtMost(1.0))
            Site(initial.center, final, 2 * preview / full.widthPixels)
        }
    }
}
