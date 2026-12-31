package com.mejdi14.kmp_ar_playground

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

// Distances below are in a rectified square, independent of sensor resolution.
private const val SIDE = 128
private const val RADIUS = 6
private const val SEARCH = 12
private const val WINDOW = SEARCH * 2 + 1
private const val MAX_POINTS = 32
private const val MIN_POINTS = 5
private const val PROBE_MILLIS = 200L
private const val SAMPLES = (RADIUS + 1) * (RADIUS + 1)

private fun board(pixel: Double) = (pixel + 0.5) / SIDE - 0.5

/**
 * Only a measured pair can write the reference. Each visual observation
 * matches that same photo, using the last raw pose only to predict where
 * to search. Never integrate frame-to-frame flow or learn from a guess.
 */
internal class FormaPhotoTracker {
    private val reference = IntArray(SIDE * SIDE)
    private val current = IntArray(SIDE * SIDE)
    private val scores = DoubleArray(WINDOW * WINDOW)
    private val patches = ArrayList<Patch>(MAX_POINTS)
    private var prediction: FormaTransform? = null
    private var referenceProduct: FormaProduct? = null
    private var lastProbe = 0L
    private var verified = false
    private var markerEnd = 0
    private var markerStart = 0

    fun clear() {
        prediction = null
        referenceProduct = null
        verified = false
        patches.clear()
    }

    /** A pair always wins for rendering. Use a later frame to verify the masked reference independently. */
    fun anchor(
        camera: FormaCamera,
        detector: FormaDetector,
        product: FormaProduct,
        pose: FormaTransform,
        now: Long,
    ): Boolean {
        if (referenceProduct === product) {
            prediction = pose
            if (now - lastProbe < PROBE_MILLIS) {
                // Between full searches, revoke the cue if the details disappear.
                if (verified) {
                    rectify(camera, detector, pose, current)
                    verified = agreesWithReference()
                }
                return verified
            }
            if (follow(camera, detector) != null) {
                prediction = pose
                lastProbe = now
                verified = true
                return true
            }
        }
        // A new product or failed probe needs a new reference and a separate confirming frame.
        clear()
        referenceProduct = product
        lastProbe = now
        // Mask both quiet zones too, with a small allowance for reprojection error.
        markerEnd = ((product.topLeft.origin + product.topLeft.side) * SIDE).toInt() + 2
        markerStart = (product.bottomRight.origin * SIDE).toInt() - 2
        rectify(camera, detector, pose, reference)
        prediction = pose
        return false
    }

    private fun selectPatches() {
        // One strong two-dimensional detail per tile, then suppress neighbors
        // across tile boundaries. A long straight silhouette alone is ambiguous.
        val candidates = ArrayList<Patch>()
        for (top in 0 until SIDE step 16) {
            for (left in 0 until SIDE step 16) {
                var best = 0.0
                var index = -1
                for (y in top until top + 16 step 2) {
                    for (x in left until left + 16 step 2) {
                        if (!inside(x, y)) continue
                        val score = cornerStrength(x, y)
                        if (score > best) {
                            best = score
                            index = y * SIDE + x
                        }
                    }
                }
                if (index >= 0) candidates.add(Patch(index % SIDE, index / SIDE, best, reference))
            }
        }
        for (p in candidates.sortedByDescending { it.strength }) {
            if (patches.any { squared(it.x - p.x, it.y - p.y) < 100 }) continue
            // Discard ambiguous patterns (e.g. repeating ribs) even if they
            // have high contrast. They cannot reliably constrain a new pose.
            if (!p.distinct(reference)) continue
            patches.add(p)
            if (patches.size == MAX_POINTS) break
        }
    }

    fun follow(camera: FormaCamera, detector: FormaDetector): FormaTransform? {
        val pose = prediction ?: return null
        if (patches.isEmpty()) {
            selectPatches()
            if (patches.size < MIN_POINTS) {
                clear()
                return null
            }
        }
        rectify(camera, detector, pose, current)
        val matches = patches.mapNotNull { match(it) }
        val minimum = max(MIN_POINTS, (patches.size * 2 + 4) / 5)
        if (matches.size < minimum) return null
        val inliers = consensus(matches)
        if (inliers.size < minimum || inliers.size * 5 < matches.size * 3 || !spread(inliers)) return null

        // A match in the predicted square corresponds to a camera ray. Fit
        // the original board points to those rays, allowing perspective change.
        val points = inliers.map {
            val ray = pose.origin + pose.basis.right * board(it.u) + pose.basis.front * board(it.v)
            if (ray.z >= -0.1) return null
            FormaPoseCorner(
                board(it.patch.x.toDouble()), board(it.patch.y.toDouble()), ray.x / -ray.z, ray.y / -ray.z,
            )
        }
        val measured = fitFormaPhoto(camera, points, pose) ?: return null

        // Recheck the fitted pose against the original reference with no
        // search. Reject drift, occlusion and local lookalikes before advancing.
        rectify(camera, detector, measured, current)
        if (!agreesWithReference()) return null
        prediction = measured
        return measured
    }

    private fun agreesWithReference() =
        patches.count { it.correlation(current, it.x, it.y) >= 0.78 } >= max(MIN_POINTS, (patches.size + 1) / 2)

    private fun inside(x: Int, y: Int): Boolean =
        x in RADIUS until SIDE - RADIUS && y in RADIUS until SIDE - RADIUS &&
            !(x - RADIUS <= markerEnd && y - RADIUS <= markerEnd) &&
            !(x + RADIUS >= markerStart && y + RADIUS >= markerStart)

    private fun rectify(camera: FormaCamera, detector: FormaDetector, pose: FormaTransform, out: IntArray) {
        val right = pose.basis.right
        for (y in 0 until SIDE) {
            val row = pose.origin + pose.basis.front * board(y.toDouble())
            for (x in 0 until SIDE) {
                val index = y * SIDE + x
                val dx = board(x.toDouble())
                val depth = -row.z - right.z * dx
                if (depth < 0.1 || (x <= markerEnd && y <= markerEnd) || (x >= markerStart && y >= markerStart)) {
                    out[index] = -1
                    continue
                }
                val u = (row.x + right.x * dx) / depth
                val v = (row.y + right.y * dx) / depth
                // Inverse of FormaCamera.ray, back into the raw luma plane.
                val rx: Double
                val ry: Double
                when (camera.rotationDegrees) {
                    90 -> {
                        rx = -v
                        ry = u
                    }
                    180 -> {
                        rx = -u
                        ry = -v
                    }
                    270 -> {
                        rx = v
                        ry = -u
                    }
                    else -> {
                        rx = u
                        ry = v
                    }
                }
                out[index] = detector.luma(camera, camera.cx + camera.fx * rx, camera.cy - camera.fy * ry)
            }
        }
    }

    // Determinant / trace of the local gradient tensor. Low when either
    // direction lacks contrast, including single edges and uniform regions.
    private fun cornerStrength(x: Int, y: Int): Double {
        var xx = 0.0
        var yy = 0.0
        var xy = 0.0
        for (j in y - 4..y + 4 step 2) {
            for (i in x - 4..x + 4 step 2) {
                val k = j * SIDE + i
                val dx = reference[k + 1] - reference[k - 1]
                val dy = reference[k + SIDE] - reference[k - SIDE]
                xx += dx * dx
                yy += dy * dy
                xy += dx * dy
            }
        }
        if (xx + yy < 2500) return 0.0
        return (xx * yy - xy * xy) / (xx + yy)
    }

    // Zero-mean normalized cross-correlation on a 7x7 lattice. All sums
    // including the scaled dot product fit in Int for 8-bit luma.
    private class Patch(val x: Int, val y: Int, val strength: Double, reference: IntArray) {
        private val values = IntArray(SAMPLES) { i ->
            val px = x - RADIUS + (i % (RADIUS + 1)) * 2
            val py = y - RADIUS + (i / (RADIUS + 1)) * 2
            reference[py * SIDE + px]
        }
        private val sum = values.sum()
        private val variance = SAMPLES * values.sumOf { it * it } - sum * sum

        fun distinct(image: IntArray): Boolean {
            if (values.any { it < 0 } || variance < SAMPLES * SAMPLES * 64) return false
            // Probe along and across edges four pixels away from the peak.
            for (dy in -4..4) {
                for (dx in -4..4) {
                    if (max(abs(dx), abs(dy)) != 4) continue
                    val cx = x + dx
                    val cy = y + dy
                    if (cx !in RADIUS until SIDE - RADIUS || cy !in RADIUS until SIDE - RADIUS) continue
                    if (correlation(image, cx, cy) > 0.965) return false
                }
            }
            return true
        }

        fun correlation(image: IntArray, cx: Int, cy: Int): Double {
            var total = 0
            var squares = 0
            var dot = 0
            var i = 0
            for (y in cy - RADIUS..cy + RADIUS step 2) {
                var k = y * SIDE + cx - RADIUS
                repeat(RADIUS + 1) {
                    val value = image[k]
                    if (value < 0) return -1.0
                    total += value
                    squares += value * value
                    dot += value * values[i++]
                    k += 2
                }
            }
            val energy = SAMPLES * squares - total * total
            if (energy < SAMPLES * SAMPLES * 64 || variance <= 0) return -1.0
            return (SAMPLES * dot - total * sum) / sqrt(variance.toDouble() * energy)
        }
    }

    private class Match(val patch: Patch, val u: Double, val v: Double)

    private fun match(p: Patch): Match? {
        var peak = 0.82
        var best = -1
        for (i in scores.indices) {
            val x = p.x + i % WINDOW - SEARCH
            val y = p.y + i / WINDOW - SEARCH
            val score = if (inside(x, y)) p.correlation(current, x, y) else -1.0
            scores[i] = score
            if (score > peak) {
                best = i
                peak = score
            }
        }
        if (best < 0) return null
        val x = best % WINDOW
        val y = best / WINDOW
        if (x == 0 || y == 0 || x == WINDOW - 1 || y == WINDOW - 1) return null
        for (i in scores.indices) {
            if (scores[i] > peak - 0.035 && squared(i % WINDOW - x, i / WINDOW - y) > 9) return null
        }
        // Subpixel peak of the parabola through each pair of neighbors.
        fun offset(stride: Int): Double {
            val a = scores[best - stride]
            val b = scores[best + stride]
            val curvature = 2 * peak - a - b
            return if (a < 0 || b < 0 || curvature < 1e-6) 0.0 else (b - a) / (2 * curvature)
        }
        return Match(p, p.x + x - SEARCH + offset(1), p.y + y - SEARCH + offset(WINDOW))
    }

    // Deterministic two-point similarity hypotheses reject independent motion
    // before the rigid fit. At most 496 hypotheses, each scored on <=32 points.
    private fun consensus(matches: List<Match>): List<Match> {
        var best = emptyList<Match>()
        for (i in matches.indices) {
            val a = matches[i]
            for (j in 0 until i) {
                val b = matches[j]
                val x = b.patch.x - a.patch.x
                val y = b.patch.y - a.patch.y
                val length2 = squared(x, y)
                if (length2 < 20 * 20) continue
                val u = b.u - a.u
                val v = b.v - a.v
                val c = (x * u + y * v) / length2
                val s = (x * v - y * u) / length2
                if (c !in 0.8..1.2 || abs(s) > 0.25) continue
                fun agrees(m: Match): Boolean {
                    val dx = m.patch.x - a.patch.x
                    val dy = m.patch.y - a.patch.y
                    val du = m.u - a.u - (c * dx - s * dy)
                    val dv = m.v - a.v - (s * dx + c * dy)
                    return du * du + dv * dv <= 2.5 * 2.5
                }
                if (matches.count { agrees(it) } > best.size) best = matches.filter { agrees(it) }
                if (best.size == matches.size) return best
            }
        }
        return best
    }

    // Require coverage in two dimensions, even if a small cluster agrees.
    private fun spread(matches: List<Match>): Boolean {
        val x = matches.sumOf { it.patch.x }.toDouble() / matches.size
        val y = matches.sumOf { it.patch.y }.toDouble() / matches.size
        var xx = 0.0
        var yy = 0.0
        var xy = 0.0
        for (m in matches) {
            val dx = m.patch.x - x
            val dy = m.patch.y - y
            xx += dx * dx
            yy += dy * dy
            xy += dx * dy
        }
        return xx * yy - xy * xy > (xx + yy) * matches.size * 36
    }

    private fun squared(x: Int, y: Int) = x * x + y * y
}
