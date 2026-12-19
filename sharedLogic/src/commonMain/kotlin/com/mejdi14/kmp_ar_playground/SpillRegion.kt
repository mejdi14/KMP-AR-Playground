package com.mejdi14.kmp_ar_playground

import kotlin.math.PI
import kotlin.math.sqrt
import kotlin.math.tan

/** Mean reflected light in linear sRGB at full power. Emission is a separate animation channel. */
class DisplayPalette private constructor(val red: Float, val green: Float, val blue: Float) {
    companion object {
        val BLUE = DisplayPalette(0.025f, 0.29f, 1f)
        val VIOLET = DisplayPalette(0.49f, 0.055f, 1f)
        val AMBER = DisplayPalette(1f, 0.26f, 0.026f)

        fun create(red: Float, green: Float, blue: Float): DisplayPalette? {
            if (red !in 0f..1f || green !in 0f..1f || blue !in 0f..1f) return null
            return DisplayPalette(red, green, blue)
        }
    }
}

enum class SpillSurface { FACADE, PAVEMENT }

/**
 * Gravity-oriented patch tangent to the original tap ray. Width and height are full
 * angles at [origin]. The proxy is fixed in world space even if the sphere moves.
 */
class SpillRegion private constructor(
    val origin: WorldPoint,
    val center: WorldPoint,
    val distanceMeters: Double,
    val widthDegrees: Double,
    val heightDegrees: Double,
) {
    val halfWidthMeters = distanceMeters * tan(widthDegrees * PI / 360)
    val halfHeightMeters = distanceMeters * tan(heightDegrees * PI / 360)

    companion object {
        const val MIN_DEGREES = 1.0
        const val MAX_DEGREES = 35.0

        fun create(origin: WorldPoint, center: WorldPoint, widthDegrees: Double, heightDegrees: Double): SpillRegion? {
            if (widthDegrees !in MIN_DEGREES..MAX_DEGREES || heightDegrees !in MIN_DEGREES..MAX_DEGREES) return null
            val x = center.xMeters - origin.xMeters
            val y = center.yMeters - origin.yMeters
            val z = center.zMeters - origin.zMeters
            val horizontal = x * x + z * z
            val distance = sqrt(horizontal + y * y)
            // Exclude the gravity singularity and allow rounding at the range limits.
            if (horizontal < 0.001 * distance * distance ||
                distance !in (PlacementParameters.MIN_DISTANCE_METERS - 1e-8)..
                    (PlacementParameters.MAX_DISTANCE_METERS + 1e-8)
            ) return null
            return SpillRegion(origin, center, distance.coerceIn(
                PlacementParameters.MIN_DISTANCE_METERS, PlacementParameters.MAX_DISTANCE_METERS,
            ), widthDegrees, heightDegrees)
        }
    }

    /** Keep the angular footprint at the original viewpoint while changing parallax. */
    fun adjusted(distanceMeters: Double, widthDegrees: Double, heightDegrees: Double): SpillRegion? {
        if (distanceMeters !in PlacementParameters.MIN_DISTANCE_METERS..PlacementParameters.MAX_DISTANCE_METERS) return null
        val scale = distanceMeters / this.distanceMeters
        val point = if (scale == 1.0) center else WorldPoint.create(
            origin.xMeters + (center.xMeters - origin.xMeters) * scale,
            origin.yMeters + (center.yMeters - origin.yMeters) * scale,
            origin.zMeters + (center.zMeters - origin.zMeters) * scale,
        ) ?: return null
        return create(origin, point, widthDegrees, heightDegrees)
    }
}
