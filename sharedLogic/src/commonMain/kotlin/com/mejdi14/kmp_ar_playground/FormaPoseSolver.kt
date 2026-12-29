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

private class FormaPoseCorner(val x: Double, val z: Double, val u: Double, val v: Double)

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

// With one marker the tilt estimate would be unstable. Keep the last paired
// orientation and solve (tx + u*tz, ty + v*tz) directly for translation.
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

/** A complete pair fits a rigid pose. Only an existing lock can supply [fixedBasis]. */
internal fun estimateFormaTransform(
    camera: FormaCamera,
    product: FormaProduct,
    detections: Map<FormaMarker, Array<FormaPoint>>,
    fixedBasis: FormaBasis?,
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
    val pose = when {
        points.size == 8 -> initialPose(points)
        points.size == 4 && fixedBasis != null -> translationOnly(points, fixedBasis)
        else -> null
    } ?: return null

    // Limit error both in sensor pixels and relative to marker size. Allow
    // a couple of detector pixels for blur or approximate intrinsics.
    val sampleScale = max(1.0, max(camera.width, camera.height).toDouble() / FORMA_SAMPLE_EDGE)
    val meanEdge = perimeter / points.size
    val tolerance = max(2.0 * sampleScale, min(0.008 * min(camera.fx, camera.fy), 0.07 * meanEdge))
    var origin = pose.origin
    var basis = pose.basis
    val iterations = if (points.size == 8) 6 else 0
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
        val delta = fit.solve() ?: return null
        origin += FormaVector(delta[0], delta[1], delta[2])
        basis = basis.rotate(FormaVector(delta[3], delta[4], delta[5]))
    }
    return null
}
