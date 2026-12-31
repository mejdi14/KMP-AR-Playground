package com.mejdi14.kmp_ar_playground

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal class FormaVector(val x: Double, val y: Double, val z: Double) {
    operator fun plus(v: FormaVector) = FormaVector(x + v.x, y + v.y, z + v.z)
    operator fun minus(v: FormaVector) = FormaVector(x - v.x, y - v.y, z - v.z)
    operator fun times(s: Double) = FormaVector(x * s, y * s, z * s)

    fun dot(v: FormaVector) = x * v.x + y * v.y + z * v.z
    fun cross(v: FormaVector) = FormaVector(y * v.z - z * v.y, z * v.x - x * v.z, x * v.y - y * v.x)
    fun length() = sqrt(dot(this))
    fun unit(): FormaVector? {
        val n = length()
        return if (n > 1e-10 && n.isFinite()) this * (1 / n) else null
    }
}

internal class FormaBasis(val right: FormaVector, val up: FormaVector, val front: FormaVector) {
    // Exponential map of a small rotation in camera axes.
    fun rotate(delta: FormaVector): FormaBasis {
        val angle = delta.length()
        if (angle < 1e-10) return this
        val axis = delta * (1 / angle)
        val c = cos(angle)
        val s = sin(angle)
        fun turn(v: FormaVector) = v * c + axis.cross(v) * s + axis * (axis.dot(v) * (1 - c))
        return FormaBasis(turn(right), turn(up), turn(front))
    }

    fun interpolate(next: FormaBasis, amount: Double): FormaBasis {
        if (this === next) return this
        // Axis from the skew part of next * transpose(this), angle from its
        // trace. Snap on very large turns instead of interpolating a half turn.
        val trace = right.dot(next.right) + up.dot(next.up) + front.dot(next.front)
        if (trace < 0) return next
        val axis = right.cross(next.right) + up.cross(next.up) + front.cross(next.front)
        val length = axis.length()
        if (length < 1e-10) return next
        return rotate(axis * (amount * atan2(length, trace - 1) / length))
    }
}

internal class FormaTransform(val origin: FormaVector, val basis: FormaBasis) {
    fun smooth(next: FormaTransform, elapsedMillis: Long): FormaTransform {
        val t = 1 - exp(-elapsedMillis / 42.0)
        val r = 1 - exp(-elapsedMillis / 85.0)
        return FormaTransform(origin + (next.origin - origin) * t, basis.interpolate(next.basis, r))
    }

    fun matrix(lift: Double, scale: Double): FloatArray {
        val x = basis.right * scale
        val y = basis.up * scale
        val z = basis.front * scale
        val t = origin + basis.up * lift
        return floatArrayOf(
            x.x.toFloat(), x.y.toFloat(), x.z.toFloat(), 0f,
            y.x.toFloat(), y.y.toFloat(), y.z.toFloat(), 0f,
            z.x.toFloat(), z.y.toFloat(), z.z.toFloat(), 0f,
            t.x.toFloat(), t.y.toFloat(), t.z.toFloat(), 1f,
        )
    }
}

// Accumulate Aᵀ[A|b] and solve the small overdetermined systems with pivoting.
// All observations are normalized rays to keep the homography well scaled.
private class Equations(private val n: Int) {
    private val rows = Array(n) { DoubleArray(n + 1) }

    fun add(vararg row: Double) {
        for (i in 0 until n) {
            for (j in 0..n) rows[i][j] += row[i] * row[j]
        }
    }

    fun solve(): DoubleArray? {
        for (i in 0 until n) {
            var pivot = i
            for (k in i + 1 until n) {
                if (abs(rows[k][i]) > abs(rows[pivot][i])) pivot = k
            }
            val row = rows[pivot]
            rows[pivot] = rows[i]
            rows[i] = row
            val divisor = row[i]
            if (abs(divisor) < 1e-12 || !divisor.isFinite()) return null
            for (j in i..n) row[j] /= divisor
            for (k in 0 until n) {
                if (i == k) continue
                val factor = rows[k][i]
                for (j in i..n) rows[k][j] -= factor * row[j]
            }
        }
        return DoubleArray(n) { rows[it][n] }
    }
}

internal class FormaPoseCorner(val x: Double, val z: Double, val u: Double, val v: Double)

private fun initialPose(points: List<FormaPoseCorner>): FormaTransform? {
    val fit = Equations(8)
    for (p in points) {
        fit.add(p.x, p.z, 1.0, 0.0, 0.0, 0.0, -p.u * p.x, -p.u * p.z, p.u)
        fit.add(0.0, 0.0, 0.0, p.x, p.z, 1.0, -p.v * p.x, -p.v * p.z, p.v)
    }
    val h = fit.solve() ?: return null
    val x = FormaVector(h[0], h[3], -h[6])
    val z = FormaVector(h[1], h[4], -h[7])
    val depth = 2 / (x.length() + z.length())
    val origin = FormaVector(h[2], h[5], -1.0) * depth
    val right = x.unit() ?: return null
    val up = z.cross(right).unit() ?: return null
    return FormaTransform(origin, FormaBasis(right, up, right.cross(up)))
}

// For a given orientation solve (tx + u*tz, ty + v*tz) directly for translation.
private fun translationOnly(points: List<FormaPoseCorner>, basis: FormaBasis): FormaTransform? {
    val fit = Equations(3)
    for (p in points) {
        val offset = basis.right * p.x + basis.front * p.z
        fit.add(1.0, 0.0, p.u, -offset.x - p.u * offset.z)
        fit.add(0.0, 1.0, p.v, -offset.y - p.v * offset.z)
    }
    val t = fit.solve() ?: return null
    return FormaTransform(FormaVector(t[0], t[1], t[2]), basis)
}

// Bound depth and projected center motion separately. Express the latter in
// photo widths at the candidate depth so moving along a viewing ray is free.
private fun FormaVector.near(reference: FormaVector, depthFactor: Double, maxShift: Double): Boolean {
    val ratio = z / reference.z
    return ratio in (1.0 / depthFactor)..depthFactor &&
        hypot(x - reference.x * ratio, y - reference.y * ratio) <= maxShift
}

/** A complete pair fits a rigid pose. Only a handheld partial supplies [pairedAnchor]. */
internal fun estimateFormaTransform(
    camera: FormaCamera,
    product: FormaProduct,
    detections: Map<FormaMarker, Array<FormaPoint>>,
    previous: FormaTransform?,
    pairedAnchor: FormaTransform? = null,
    allowSingle: Boolean = false,
): FormaTransform? {
    val points = ArrayList<FormaPoseCorner>(8)
    var perimeter = 0.0
    for (marker in listOf(product.topLeft, product.bottomRight)) {
        val quad = detections[marker] ?: continue
        for (i in 0..3) {
            val a = quad[i]
            val b = quad[(i + 1) % 4]
            perimeter += hypot(b.x - a.x, b.y - a.y)
            val ray = camera.ray(a)
            points.add(
                FormaPoseCorner(
                    if (i == 1 || i == 2) marker.end else marker.start,
                    if (i >= 2) marker.end else marker.start,
                    ray.x, ray.y,
                ),
            )
        }
    }
    if (points.isEmpty()) return null
    // Limit error both in sensor pixels and relative to marker size. Allow
    // a couple of detector pixels for blur or approximate intrinsics.
    val sampleScale = max(1.0, max(camera.width, camera.height).toDouble() / FORMA_SAMPLE_EDGE)
    val meanEdge = perimeter / points.size
    val pixelTolerance = max(2.0 * sampleScale, min(0.008 * min(camera.fx, camera.fy), 0.07 * meanEdge))
    if (points.size == 8) {
        return refine(camera, points, initialPose(points) ?: return null, pixelTolerance, iterations = 6)
    }
    if (allowSingle) {
        // A small distant square can support two nearly equivalent tilts.
        // Prefer the continuous solution while it still fits all four corners.
        val tolerance = min(pixelTolerance, 0.04 * meanEdge)
        if (previous != null) {
            translationOnly(points, previous.basis)?.let { seed ->
                val tracked = refine(camera, points, seed, tolerance, iterations = 4, damping = 0.16 * meanEdge)
                if (tracked != null && tracked.inFront()) return tracked
            }
        }
        // Use the decoded marker's actual board coordinates, including its
        // off-center origin, for first acquisition or a discontinuous turn.
        val seed = initialPose(points) ?: return null
        return refine(camera, points, seed, tolerance, iterations = 6)?.takeIf { it.inFront() }
    }
    val basis = pairedAnchor?.basis ?: previous?.basis ?: return null
    val seed = translationOnly(points, basis) ?: return null
    if (pairedAnchor == null) return refine(camera, points, seed, pixelTolerance, iterations = 0)
    val pose = refine(
        camera, points, seed, min(pixelTolerance, 0.08 * meanEdge), iterations = 1,
        damping = 0.35 * meanEdge, partial = true,
    ) ?: return null
    return pose.takeIf {
        it.inFront() && previous != null &&
            it.origin.near(previous.origin, depthFactor = 1.25, maxShift = 0.35) &&
            it.origin.near(pairedAnchor.origin, depthFactor = 1.4, maxShift = 0.8)
    }
}

// Keep even the unseen corners of the square in front of the camera.
private fun FormaTransform.inFront() =
    -origin.z - 0.5 * (abs(basis.right.z) + abs(basis.front.z)) >= 0.1

internal fun fitFormaPhoto(
    camera: FormaCamera,
    points: List<FormaPoseCorner>,
    previous: FormaTransform,
): FormaTransform? {
    val width = min(camera.fx, camera.fy) / -previous.origin.z
    if (width < 64 || points.size < 5) return null
    val pose = refine(
        camera, points, previous, tolerance = width * 0.015, iterations = 5, damping = width * 0.05,
    ) ?: return null
    return pose.takeIf {
        it.inFront() && it.origin.near(previous.origin, depthFactor = 1.25, maxShift = 0.18) &&
            it.basis.up.dot(previous.basis.up) > 0.95 && it.basis.right.dot(previous.basis.right) > 0.95
    }
}

private fun refine(
    camera: FormaCamera,
    points: List<FormaPoseCorner>,
    seed: FormaTransform,
    tolerance: Double,
    iterations: Int,
    damping: Double = 0.0,
    partial: Boolean = false,
): FormaTransform? {
    var origin = seed.origin
    var basis = seed.basis
    for (step in 0..iterations) {
        val fit = Equations(6)
        var error = 0.0
        var worst = 0.0
        for (p in points) {
            val offset = basis.right * p.x + basis.front * p.z
            val x = offset.x
            val y = offset.y
            val z = offset.z
            val depth = -origin.z - z
            if (depth !in 0.1..100.0) return null
            val u = (origin.x + x) / depth
            val v = (origin.y + y) / depth
            val du = (p.u - u) * camera.displayFx
            val dv = (p.v - v) * camera.displayFy
            val squared = du * du + dv * dv
            error += squared
            worst = max(worst, squared)
            if (step == iterations) continue
            // Jacobian of projection with respect to translation followed
            // by a small camera-space rotation about the board center.
            val a = camera.displayFx / depth
            val b = camera.displayFy / depth
            fit.add(a, 0.0, a * u, a * u * y, a * (z - u * x), -a * y, du)
            fit.add(0.0, b, b * v, b * (v * y - z), -b * v * x, b * x, dv)
        }
        if (step == iterations || error < 1e-8) {
            if (basis.up.dot(origin) >= 0 || origin.z >= -0.1 ||
                !error.isFinite() || error > points.size * tolerance * tolerance ||
                worst > 5 * tolerance * tolerance
            ) return null
            return FormaTransform(origin, basis)
        }
        if (damping > 0) {
            // Angular prior in pixels per radian for weakly observed tilt.
            fit.add(0.0, 0.0, 0.0, damping, 0.0, 0.0, 0.0)
            fit.add(0.0, 0.0, 0.0, 0.0, damping, 0.0, 0.0)
            fit.add(0.0, 0.0, 0.0, 0.0, 0.0, damping, 0.0)
        }
        val delta = fit.solve() ?: return null
        val turn = FormaVector(delta[3], delta[4], delta[5])
        if (partial && turn.length() > 0.25) return null
        basis = basis.rotate(turn)
        origin = if (partial) {
            translationOnly(points, basis)?.origin ?: return null
        } else {
            origin + FormaVector(delta[0], delta[1], delta[2])
        }
    }
    return null
}
