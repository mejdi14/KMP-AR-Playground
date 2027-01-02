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
    /** Stands on a floor the phone measured, not on ground at an estimated height. */
    val nearby get() = distanceMeters < MIN_DISTANCE_METERS

    companion object {
        const val MIN_DISTANCE_METERS = 25.0
        const val MAX_DISTANCE_METERS = 2_000.0
        const val MIN_DIAMETER_METERS = 5.0
        const val MAX_DIAMETER_METERS = 500.0
        /** Lower limits on a measured floor. The ones above are for estimated ground. */
        const val NEARBY_MIN_DISTANCE_METERS = 0.3
        const val NEARBY_MIN_DIAMETER_METERS = 0.1
        const val MIN_ELEVATION_OFFSET_METERS = -250.0
        const val MAX_ELEVATION_OFFSET_METERS = 250.0
        val DEFAULT = PlacementParameters(500.0, 160.0, 0.0)

        fun create(
            distanceMeters: Double,
            diameterMeters: Double,
            elevationOffsetMeters: Double,
        ): PlacementParameters? {
            if (distanceMeters !in NEARBY_MIN_DISTANCE_METERS..MAX_DISTANCE_METERS ||
                diameterMeters !in NEARBY_MIN_DIAMETER_METERS..MAX_DIAMETER_METERS ||
                elevationOffsetMeters !in MIN_ELEVATION_OFFSET_METERS..MAX_ELEVATION_OFFSET_METERS
            ) return null
            return PlacementParameters(distanceMeters, diameterMeters, elevationOffsetMeters)
        }

        /** Raises the center just enough for the base to stand on the aimed point. */
        fun onGround(distanceMeters: Double, diameterMeters: Double): PlacementParameters? = create(
            distanceMeters, diameterMeters, diameterMeters * 0.5 * SphereProfile.CENTER_ABOVE_GROUND,
        )
    }
}

/** The original ray origin and the sphere center in the same local tracking world. */
data class SpherePlacement(
    val origin: WorldPoint,
    val center: WorldPoint,
    val parameters: PlacementParameters,
) {
    companion object {
        /** Assumed height above the street until Distance is adjusted. The camera cannot measure it. */
        const val EYE_HEIGHT_METERS = 30.0
        /** Closer to the horizon than this, a small aiming error moves the ground point too far. */
        const val MIN_DESCENT = 0.0175
        /** Largest automatic size for each meter of distance. The viewer stays outside even when looking steeply down. */
        private const val MAX_REAL_SIZE_RATIO = 1.2
    }

    /**
     * Stand on level ground where this tap ray meets it, keeping the default apparent size.
     * Null for a ray at or above the horizon, which can only be a roof or the sky.
     */
    fun onGround(): SpherePlacement? = onGround(EYE_HEIGHT_METERS)

    /** The same with a surveyed height above the ground. */
    fun onGround(eyeHeightMeters: Double): SpherePlacement? {
        val descent = (origin.yMeters - center.yMeters + parameters.elevationOffsetMeters) / parameters.distanceMeters
        if (!(descent >= MIN_DESCENT)) return null
        val base = PlacementParameters.DEFAULT
        val distance = (eyeHeightMeters / descent)
            .coerceIn(PlacementParameters.MIN_DISTANCE_METERS, PlacementParameters.MAX_DISTANCE_METERS)
        val diameter = (distance * base.diameterMeters / base.distanceMeters)
            .coerceIn(PlacementParameters.MIN_DIAMETER_METERS, PlacementParameters.MAX_DIAMETER_METERS)
        return adjusted(PlacementParameters.onGround(distance, diameter) ?: return null)
    }

    /** Stand on a floor measured at this range along the tap ray, keeping the default apparent size. */
    fun onFloor(distanceMeters: Double): SpherePlacement? {
        if (!(distanceMeters < PlacementParameters.MIN_DISTANCE_METERS)) return null
        val base = PlacementParameters.DEFAULT
        val diameter = (distanceMeters * base.diameterMeters / base.distanceMeters)
            .coerceAtLeast(PlacementParameters.NEARBY_MIN_DIAMETER_METERS)
        return adjusted(PlacementParameters.onGround(distanceMeters, diameter) ?: return null)
    }

    /**
     * The same ground point at the model's starting size: [SceneModel.startScale] of its real size. Too close for the
     * real size, it is that share of what the distance allows outdoors, or of a miniature on a floor in reach.
     */
    fun atStartingSize(model: SceneModel): SpherePlacement {
        val largest = MAX_REAL_SIZE_RATIO * parameters.distanceMeters
        val full = when {
            model.realSizeMeters <= largest -> model.realSizeMeters
            parameters.nearby -> parameters.diameterMeters
            else -> largest
        }
        val size = (full * model.startScale).coerceAtLeast(PlacementParameters.NEARBY_MIN_DIAMETER_METERS)
        return PlacementParameters.onGround(parameters.distanceMeters, size)?.let(::adjusted) ?: this
    }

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
