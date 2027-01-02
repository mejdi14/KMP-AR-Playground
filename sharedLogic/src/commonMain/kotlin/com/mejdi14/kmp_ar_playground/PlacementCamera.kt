package com.mejdi14.kmp_ar_playground

import kotlin.math.asin
import kotlin.math.sqrt

class ProjectedPoint internal constructor(
    val xPixels: Double,
    val yPixels: Double,
    val depthMeters: Double,
    val inViewport: Boolean,
)

/** Bounds of the full tangent silhouette, before cropping or cutting the base. */
class SphereProjection internal constructor(
    val center: ProjectedPoint,
    val angularDiameterRadians: Double,
    val widthPixels: Double,
    val heightPixels: Double,
)

/**
 * One display-oriented, right-handed camera. Supply the rotation of the inverse view
 * and the matching projection from the same frame and viewport. See docs/COORDINATES.md.
 */
class PlacementCamera private constructor(
    internal val origin: WorldPoint,
    private val rotation: Rotation,
    internal val width: Double,
    internal val height: Double,
    private val fx: Double,
    private val fy: Double,
    private val cx: Double,
    private val cy: Double,
    private val near: Double,
    private val far: Double,
) {
    companion object {
        fun create(
            origin: WorldPoint,
            qx: Double, qy: Double, qz: Double, qw: Double,
            widthPixels: Double, heightPixels: Double,
            p00: Double, p11: Double, p02: Double, p12: Double,
            nearMeters: Double, farMeters: Double,
        ): PlacementCamera? {
            val normSquared = qx * qx + qy * qy + qz * qz + qw * qw
            if (normSquared !in 0.999..1.001 ||
                !widthPixels.isFinite() || !heightPixels.isFinite() ||
                widthPixels < 1 || heightPixels < 1 ||
                !(nearMeters > 0 && farMeters > nearMeters && farMeters.isFinite())
            ) return null
            val fx = widthPixels * 0.5 * p00
            val fy = heightPixels * 0.5 * p11
            val cx = widthPixels * 0.5 * (1 - p02)
            val cy = heightPixels * 0.5 * (1 + p12)
            if (!fx.isFinite() || !fy.isFinite() || fx <= 0 || fy <= 0 ||
                !cx.isFinite() || !cy.isFinite()
            ) return null
            val n = sqrt(normSquared)
            return PlacementCamera(
                origin, Rotation(qx / n, qy / n, qz / n, qw / n),
                widthPixels, heightPixels, fx, fy, cx, cy, nearMeters, farMeters,
            )
        }
    }

    internal val focal get() = fx

    /** Euclidean range along the ray, independent of the depth clip planes. */
    fun pointAt(xPixels: Double, yPixels: Double, distanceMeters: Double): WorldPoint? {
        if (xPixels !in 0.0..width || yPixels !in 0.0..height ||
            !distanceMeters.isFinite() || distanceMeters <= 0
        ) return null
        val x = (xPixels - cx) / fx
        val y = (cy - yPixels) / fy
        val length = sqrt(x * x + y * y + 1)
        if (!length.isFinite()) return null
        val ray = rotation.apply(x, y, -1.0, inverse = false)
        val scale = distanceMeters / length
        return WorldPoint.create(
            origin.xMeters + ray.x * scale,
            origin.yMeters + ray.y * scale,
            origin.zMeters + ray.z * scale,
        )
    }

    fun place(xPixels: Double, yPixels: Double, parameters: PlacementParameters): SpherePlacement? {
        val target = pointAt(xPixels, yPixels, parameters.distanceMeters) ?: return null
        val center = WorldPoint.create(
            target.xMeters, target.yMeters + parameters.elevationOffsetMeters, target.zMeters,
        ) ?: return null
        return SpherePlacement(origin, center, parameters).takeIf { it.isOutsideShell() }
    }

    /**
     * Rows of the matrix from a world direction to homogeneous pixels. The third value is the
     * depth along the direction, positive in front. Position is ignored, as for distant scenery.
     */
    internal fun directionToPixels(): DoubleArray {
        val x = rotation.apply(1.0, 0.0, 0.0, inverse = false)
        val y = rotation.apply(0.0, 1.0, 0.0, inverse = false)
        val z = rotation.apply(0.0, 0.0, 1.0, inverse = false)
        return doubleArrayOf(
            fx * x.x - cx * z.x, fx * x.y - cx * z.y, fx * x.z - cx * z.z,
            -fy * y.x - cy * z.x, -fy * y.y - cy * z.y, -fy * y.z - cy * z.z,
            -z.x, -z.y, -z.z,
        )
    }

    /** Reject depth-clipped points. Keep offscreen coordinates for partially visible geometry. */
    fun project(point: WorldPoint): ProjectedPoint? = project(cameraSpace(point))

    private fun cameraSpace(point: WorldPoint) = rotation.apply(
        point.xMeters - origin.xMeters,
        point.yMeters - origin.yMeters,
        point.zMeters - origin.zMeters,
        inverse = true,
    )

    private fun project(local: Vector): ProjectedPoint? {
        val depth = -local.z
        if (depth !in near..far) return null
        val x = cx + fx * local.x / depth
        val y = cy - fy * local.y / depth
        if (!x.isFinite() || !y.isFinite()) return null
        return ProjectedPoint(x, y, depth, x in 0.0..width && y in 0.0..height)
    }

    /** Exact size for an exterior viewer with the whole shell between the depth planes. */
    fun projectSphere(placement: SpherePlacement): SphereProjection? {
        val local = cameraSpace(placement.center)
        val radius = placement.parameters.diameterMeters * 0.5
        val depth = -local.z
        if (depth - radius < near || depth + radius > far) return null
        val center = project(local) ?: return null
        val range = sqrt(local.x * local.x + local.y * local.y + depth * depth)
        // The two tangent slopes in each axial plane differ by 2r sqrt(axis² + k) / k.
        val k = (depth - radius) * (depth + radius)
        val widthPixels = fx * 2 * radius * sqrt(local.x * local.x + k) / k
        val heightPixels = fy * 2 * radius * sqrt(local.y * local.y + k) / k
        if (!widthPixels.isFinite() || !heightPixels.isFinite()) return null
        return SphereProjection(center, 2 * asin(radius / range), widthPixels, heightPixels)
    }
}

private class Vector(val x: Double, val y: Double, val z: Double)

private class Rotation(val x: Double, val y: Double, val z: Double, val w: Double) {
    // Unit quaternion rotation v + w t + q.xyz × t, t = 2 q.xyz × v.
    // Negating w gives the negative conjugate, equivalent to the inverse rotation.
    fun apply(vx: Double, vy: Double, vz: Double, inverse: Boolean): Vector {
        val tx = 2 * (y * vz - z * vy)
        val ty = 2 * (z * vx - x * vz)
        val tz = 2 * (x * vy - y * vx)
        val scalar = if (inverse) -w else w
        return Vector(
            vx + scalar * tx + y * tz - z * ty,
            vy + scalar * ty + z * tx - x * tz,
            vz + scalar * tz + x * ty - y * tx,
        )
    }
}
