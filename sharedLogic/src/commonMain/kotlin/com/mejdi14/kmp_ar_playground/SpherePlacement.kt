package com.mejdi14.kmp_ar_playground

import kotlin.math.abs
import kotlin.math.sqrt

/** A position in the current tracking session's local world, in meters. */
@ConsistentCopyVisibility
data class WorldPoint private constructor(
    val xMeters: Double,
    val yMeters: Double,
    val zMeters: Double,
) {
    companion object {
        const val MAX_ABSOLUTE_METERS = 1_000_000.0

        fun create(xMeters: Double, yMeters: Double, zMeters: Double): WorldPoint? {
            if (xMeters !in -MAX_ABSOLUTE_METERS..MAX_ABSOLUTE_METERS ||
                yMeters !in -MAX_ABSOLUTE_METERS..MAX_ABSOLUTE_METERS ||
                zMeters !in -MAX_ABSOLUTE_METERS..MAX_ABSOLUTE_METERS
            ) return null
            return WorldPoint(xMeters, yMeters, zMeters)
        }
    }
}

@ConsistentCopyVisibility
data class PlacementParameters private constructor(
    val distanceMeters: Double,
    val diameterMeters: Double,
    val elevationOffsetMeters: Double,
) {
    companion object {
        const val MIN_DISTANCE_METERS = 25.0
        const val MAX_DISTANCE_METERS = 2_000.0
        const val MIN_DIAMETER_METERS = 5.0
        const val MAX_DIAMETER_METERS = 500.0
        const val MIN_ELEVATION_OFFSET_METERS = -250.0
        const val MAX_ELEVATION_OFFSET_METERS = 250.0
        val DEFAULT = PlacementParameters(500.0, 160.0, 0.0)

        fun create(
            distanceMeters: Double,
            diameterMeters: Double,
            elevationOffsetMeters: Double,
        ): PlacementParameters? {
            if (distanceMeters !in MIN_DISTANCE_METERS..MAX_DISTANCE_METERS ||
                diameterMeters !in MIN_DIAMETER_METERS..MAX_DIAMETER_METERS ||
                elevationOffsetMeters !in MIN_ELEVATION_OFFSET_METERS..MAX_ELEVATION_OFFSET_METERS
            ) return null
            return PlacementParameters(distanceMeters, diameterMeters, elevationOffsetMeters)
        }
    }
}

/** The original ray origin and the sphere center in the same local tracking world. */
data class SpherePlacement(
    val origin: WorldPoint,
    val center: WorldPoint,
    val parameters: PlacementParameters,
) {
    /** Rescale the original tap ray before adding the new world-up offset. */
    fun adjusted(parameters: PlacementParameters): SpherePlacement? {
        val dx = center.xMeters - origin.xMeters
        val dy = center.yMeters - origin.yMeters - this.parameters.elevationOffsetMeters
        val dz = center.zMeters - origin.zMeters
        val distance = this.parameters.distanceMeters
        if (abs(sqrt(dx * dx + dy * dy + dz * dz) - distance) > 0.001) return null
        val scale = parameters.distanceMeters / distance
        val revised = when {
            scale == 1.0 && parameters.elevationOffsetMeters == this.parameters.elevationOffsetMeters -> center
            else -> WorldPoint.create(
                origin.xMeters + dx * scale,
                origin.yMeters + dy * scale + parameters.elevationOffsetMeters,
                origin.zMeters + dz * scale,
            ) ?: return null
        }
        return SpherePlacement(origin, revised, parameters).takeIf { it.isOutsideShell() }
    }

    internal fun isOutsideShell(): Boolean {
        val x = center.xMeters - origin.xMeters
        val y = center.yMeters - origin.yMeters
        val z = center.zMeters - origin.zMeters
        // Allow for rounding when the ray starts exactly on the surface.
        val radius = parameters.diameterMeters * 0.5
        return sqrt(x * x + y * y + z * z) > radius + 1e-8
    }
}
