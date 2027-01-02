package com.mejdi14.kmp_ar_playground

import kotlin.math.sqrt

/** One immutable local-world calibration. A saved calibration must be realigned before rendering. */
class SkylineCalibration internal constructor(
    val placement: SpherePlacement,
    val roofline: Roofline,
    val facade: SpillRegion?,
    val pavement: SpillRegion?,
    internal val walls: List<StreetWall>,
    internal val paneYaw: Double = StreetLight.paneYaw(facade, placement),
) {
    constructor(placement: SpherePlacement, roofline: Roofline, facade: SpillRegion?, pavement: SpillRegion?) :
        this(placement, roofline, facade, pavement, emptyList())

    internal fun canRealign(): Boolean = Basis.from(placement) != null

    /** Align the original tap ray, independent of elevation edits, preserving distances and angular sizes. */
    fun realigned(selection: SpherePlacement): SkylineCalibration? {
        val old = Basis.from(placement) ?: return null
        val new = Basis.from(selection) ?: return null
        val aligned = selection.adjusted(placement.parameters) ?: return null

        fun transform(point: WorldPoint): WorldPoint? {
            val relative = Vector.between(placement.origin, point)
            val rotated = new.right * relative.dot(old.right) +
                new.up * relative.dot(old.up) + new.forward * relative.dot(old.forward)
            return WorldPoint.create(
                selection.origin.xMeters + rotated.x,
                selection.origin.yMeters + rotated.y,
                selection.origin.zMeters + rotated.z,
            )
        }

        fun region(value: SpillRegion): SpillRegion? {
            return SpillRegion.create(
                transform(value.origin) ?: return null,
                transform(value.center) ?: return null,
                value.widthDegrees, value.heightDegrees,
            )
        }

        val vertices = List(roofline.count) { i ->
            val vertex = roofline.vertex(i) ?: return null
            RoofVertex.create(
                transform(vertex.origin) ?: return null,
                transform(vertex.position) ?: return null,
            ) ?: return null
        }
        return SkylineCalibration(
            aligned, Roofline.create(roofline.depthMeters, vertices) ?: return null,
            facade?.let { region(it) ?: return null },
            pavement?.let { region(it) ?: return null },
            walls.map { it.realigned(placement, aligned) ?: return null },
            paneYaw,
        )
    }

    private class Vector(val x: Double, val y: Double, val z: Double) {
        fun dot(b: Vector) = x * b.x + y * b.y + z * b.z
        operator fun times(k: Double) = Vector(x * k, y * k, z * k)
        operator fun plus(b: Vector) = Vector(x + b.x, y + b.y, z + b.z)
        companion object {
            fun between(a: WorldPoint, b: WorldPoint) =
                Vector(b.xMeters - a.xMeters, b.yMeters - a.yMeters, b.zMeters - a.zMeters)
        }
    }

    private class Basis(val right: Vector, val up: Vector, val forward: Vector) {
        companion object {
            fun from(tap: SpherePlacement): Basis? {
                tap.adjusted(tap.parameters) ?: return null
                val delta = Vector.between(tap.origin, tap.center) +
                    Vector(0.0, -tap.parameters.elevationOffsetMeters, 0.0)
                val f = delta * (1.0 / sqrt(delta.dot(delta)))
                val horizontal = sqrt(f.x * f.x + f.z * f.z)
                if (horizontal < 0.032) return null
                val right = Vector(-f.z / horizontal, 0.0, f.x / horizontal)
                val up = Vector(-right.z * f.y, horizontal, right.x * f.y)
                return Basis(right, up, f)
            }
        }
    }
}
