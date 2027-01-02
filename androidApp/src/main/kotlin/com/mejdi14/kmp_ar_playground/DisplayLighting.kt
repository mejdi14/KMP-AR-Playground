package com.mejdi14.kmp_ar_playground

import kotlin.math.*

/** ARCore ambient intensity, filtered in camera time so repeated display frames have no influence. */
internal class StreetNightMeter {
    private var revision = -1L
    private var last = 0L
    private var level = 0f

    // A subdued fallback until the first valid estimate. Hold through transient tracking gaps.
    var night = .25f
        private set

    fun reset() {
        last = 0L
        night = .25f
    }

    fun update(timestamp: Long, intensity: Float, alignmentRevision: Long) {
        if (revision != alignmentRevision) {
            reset()
            revision = alignmentRevision
        }
        if (timestamp <= last || !intensity.isFinite() || intensity < 0f) return
        val sample = intensity.coerceAtMost(1f)
        val dt = (timestamp - last) * 1e-9f
        level = if (last == 0L || dt > 1f) sample else level + (sample - level) * (1f - exp(-dt / .4f))
        last = timestamp
        // Artistic dusk band in pixel intensity. Apply the ramp after smoothing to reach true zero by day.
        val t = ((.46f - level) / (.46f - .18f)).coerceIn(0f, 1f)
        night = t * t * (3f - 2f * t)
    }
}

/** Same layer sizes and global (not per-layer) golden angles as SpherePass.swift. */
internal fun formSeeds(): FloatArray {
    val seeds = FloatArray(96 * 4)
    var index = 0
    fun layer(count: Int, radius: Float) {
        repeat(count) {
            val y = 1f - 2f * (it + 0.5f) / count
            val angle = index * 2.39996323f
            val r = sqrt(1f - y * y)
            seeds[index * 4] = r * sin(angle)
            seeds[index * 4 + 1] = y
            seeds[index * 4 + 2] = r * cos(angle)
            seeds[index * 4 + 3] = radius
            index++
        }
    }
    layer(42, .344f)
    layer(36, .238f)
    layer(18, .313f)
    return seeds
}

/** Map NDC back to the original gravity-oriented tangent plane using its projected X, Y, W. */
internal class ProjectedPatch {
    val inverse = FloatArray(9)
    val response = FloatArray(4)
    private val plane = FloatArray(9)

    fun project(region: SpillRegion?, scene: AndroidSkyline, guide: Boolean) {
        response.fill(0f)
        if (region == null) return
        val clip = scene.viewProjection
        fun column(i: Int, x: Float, y: Float, z: Float, w: Float) {
            plane[i] = clip[0] * x + clip[4] * y + clip[8] * z + clip[12] * w
            plane[i + 1] = clip[1] * x + clip[5] * y + clip[9] * z + clip[13] * w
            plane[i + 2] = clip[3] * x + clip[7] * y + clip[11] * z + clip[15] * w
        }
        val center = region.center
        val x = center.xMeters.toFloat()
        val y = center.yMeters.toFloat()
        val z = center.zMeters.toFloat()
        val nx = ((region.origin.xMeters - center.xMeters) / region.distanceMeters).toFloat()
        val ny = ((region.origin.yMeters - center.yMeters) / region.distanceMeters).toFloat()
        val nz = ((region.origin.zMeters - center.zMeters) / region.distanceMeters).toFloat()
        val length = hypot(nx, nz)
        val rx = nz / length
        val rz = -nx / length
        val ux = ny * rz
        val uy = length
        val uz = -ny * rx
        val w = region.halfWidthMeters.toFloat()
        val h = region.halfHeightMeters.toFloat()
        column(0, rx * w, 0f, rz * w, 0f)
        column(3, ux * h, uy * h, uz * h, 0f)
        column(6, x, y, z, 1f)
        if (!invertPlane()) return
        val dx = scene.model[12] - x
        val dy = scene.model[13] - y
        val dz = scene.model[14] - z
        val radius = scene.model[5]
        val range = max(radius, sqrt(dx * dx + dy * dy + dz * dz))
        val ratio = range / radius
        response[0] = (dx * rx + dz * rz) / range
        response[1] = (dx * ux + dy * uy + dz * uz) / range
        response[2] = 1f / (1f + .085f * (ratio * ratio - 1f))
        response[3] = if (guide) 1f else 0f
    }

    // Map NDC to the horizontal plane at the foot in units of sphere radius.
    fun projectFootprint(clip: FloatArray) {
        val bottom = SphereMesh.CUT - SphereMesh.BASE_HEIGHT
        for (i in 0..2) {
            val row = if (i == 2) 3 else i
            plane[i] = clip[row]
            plane[i + 3] = clip[8 + row]
            plane[i + 6] = clip[12 + row] + bottom * clip[4 + row]
        }
        invertPlane()
    }

    private fun invertPlane(): Boolean {
        // Each row of the adjugate is the cross product of the other two columns.
        repeat(3) { row ->
            val a = ((row + 1) % 3) * 3
            val b = ((row + 2) % 3) * 3
            inverse[row] = plane[a + 1] * plane[b + 2] - plane[b + 1] * plane[a + 2]
            inverse[row + 3] = plane[a + 2] * plane[b] - plane[b + 2] * plane[a]
            inverse[row + 6] = plane[a] * plane[b + 1] - plane[b] * plane[a + 1]
        }
        val det = inverse[0] * plane[0] + inverse[3] * plane[1] + inverse[6] * plane[2]
        if (!det.isFinite() || abs(det) < 1e-5f) {
            inverse.fill(0f)
            return false
        }
        for (i in inverse.indices) inverse[i] /= det
        return true
    }
}
