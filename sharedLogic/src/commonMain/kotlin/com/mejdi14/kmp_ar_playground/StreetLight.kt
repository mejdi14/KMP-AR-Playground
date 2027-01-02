package com.mejdi14.kmp_ar_playground

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

@Serializable
enum class PavementFinish { DRY, DAMP, WET }

/** The visible portion of a confirmed upright face. Keep meters until the placement is edited. */
@Serializable
internal data class StreetWall(
    val ax: Double, val az: Double, val bx: Double, val bz: Double,
    val bottom: Double, val height: Double,
) {
    fun valid(): Boolean {
        val bound = WorldPoint.MAX_ABSOLUTE_METERS
        return abs(ax) <= bound && abs(az) <= bound && abs(bx) <= bound && abs(bz) <= bound &&
            abs(bottom) <= bound && abs(bottom + height) <= bound && height in 1.0..2000.0 &&
            hypot(bx - ax, bz - az) in 1.0..2000.0
    }

    /** A new landmark can change pitch. Keep vertical walls plumb about the new sphere center. */
    fun realigned(old: SpherePlacement, aligned: SpherePlacement): StreetWall? {
        val a = old.front()
        val b = aligned.front()
        val cos = a.x * b.x + a.z * b.z
        val sin = a.z * b.x - a.x * b.z
        fun corner(x: Double, z: Double): PlanPoint {
            val dx = x - old.center.xMeters
            val dz = z - old.center.zMeters
            return PlanPoint(aligned.center.xMeters + dx * cos + dz * sin,
                             aligned.center.zMeters + dz * cos - dx * sin)
        }
        val left = corner(ax, az)
        val right = corner(bx, bz)
        return StreetWall(left.x, left.z, right.x, right.z,
            bottom + (aligned.center.yMeters - old.center.yMeters), height).takeIf { it.valid() }
    }
}

// Both native footprint matrices face local +Z toward the original horizontal viewing position.
private fun SpherePlacement.front(): PlanPoint {
    val x = origin.xMeters - center.xMeters
    val z = origin.zMeters - center.zMeters
    val length = hypot(x, z)
    return if (length > 1e-4) PlanPoint(x / length, z / length) else PlanPoint(0.0, 1.0)
}

/** Shared ABI with StreetLight.h. Publish a new immutable snapshot only on geometry edits. */
internal object StreetLight {
    const val MAX_WALLS = 8

    // A single mark gives no measured façade orientation. Interpret it as
    // the intended horizontal mirror highlight. The pane normal bisects
    // the directions to the original observer and emitter at calibration.
    fun paneYaw(region: SpillRegion?, placement: SpherePlacement): Double {
        region ?: return 0.0
        val ex = region.origin.xMeters - region.center.xMeters
        val ez = region.origin.zMeters - region.center.zMeters
        val sx = placement.center.xMeters - region.center.xMeters
        val sz = placement.center.zMeters - region.center.zMeters
        return if (hypot(sx, sz) < 1e-4) 0.0 else .5 * atan2(ez * sx - ex * sz, ex * sx + ez * sz)
    }

    fun uniforms(
        placement: SpherePlacement, walls: List<StreetWall>, ground: Boolean, facade: SpillRegion?,
        pavement: PavementFinish, glass: Boolean, paneYaw: Double,
    ): FloatArray {
        val data = FloatArray(4 + MAX_WALLS * 8)
        val center = placement.center
        val radius = placement.parameters.diameterMeters * .5
        val front = placement.front()
        // A measured indoor floor and an outdoor scan do not share receivers.
        val count = if (placement.parameters.nearby) 0 else walls.size
        data[0] = if (ground) 1f else 0f
        data[1] = count.toFloat()
        data[2] = if (facade == null && count > 0) 1f else 0f
        data[3] = pavement.ordinal.toFloat() + if (glass) 4f else 0f
        fun vertex(at: Int, x: Double, z: Double) {
            val dx = (x - center.xMeters) / radius
            val dz = (z - center.zMeters) / radius
            data[at] = (front.z * dx - front.x * dz).toFloat()
            data[at + 1] = (front.x * dx + front.z * dz).toFloat()
        }
        for (i in 0 until count) {
            val wall = walls[i]
            val at = 4 + 8 * i
            vertex(at, wall.ax, wall.az)
            vertex(at + 2, wall.bx, wall.bz)
            data[at + 4] = ((wall.bottom - center.yMeters) / radius).toFloat()
            data[at + 5] = ((wall.bottom + wall.height - center.yMeters) / radius).toFloat()
        }
        // The marked rectangle supplies coverage. Its upright mirror plane passes
        // through the selected center at the original calibrated angle.
        // Spare zw components of the first two height vectors hold center and normal.
        if (facade != null) {
            vertex(10, facade.center.xMeters, facade.center.zMeters)
            val x = facade.origin.xMeters - facade.center.xMeters
            val z = facade.origin.zMeters - facade.center.zMeters
            val length = hypot(x, z)
            val nx = (front.z * x - front.x * z) / length
            val nz = (front.x * x + front.z * z) / length
            data[18] = (nx * cos(paneYaw) + nz * sin(paneYaw)).toFloat()
            data[19] = (nz * cos(paneYaw) - nx * sin(paneYaw)).toFloat()
        }
        return data
    }
}
