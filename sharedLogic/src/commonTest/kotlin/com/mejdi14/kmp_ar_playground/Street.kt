package com.mejdi14.kmp_ar_playground

import kotlin.math.*

/**
 * A street with known dimensions, ray traced into the camera's image. The viewer stands
 * [eye] meters above level ground behind a window bar that is half a meter away.
 */
internal class Street(
    private val eye: Double, private val facades: List<Facade>, private val bar: Boolean = true, private val light: Double = 1.0,
    private val lawns: List<Patch> = listOf(YARD, PARK), private val things: List<Patch> = emptyList(),
    /** Grass under bare branches: as green as the lawn, only rougher. */
    private val brush: List<Patch> = emptyList(),
) {
    /**
     * Plan coordinates in meters, x to the right and z toward the viewer. Windows repeat every storey,
     * and [glass] is the part of a storey they fill.
     */
    class Facade(
        val x0: Double, val z0: Double, val x1: Double, val z1: Double, val height: Double,
        val storey: Double, val bay: Double, val wall: Double,
        val glass: ClosedFloatingPointRange<Double> = .3..0.78,
    ) {
        val length = hypot(x1 - x0, z1 - z0)
    }

    /** Part of the ground. Lawns are green, everything else is as gray as asphalt. */
    class Patch(val x0: Double, val z0: Double, val x1: Double, val z1: Double) {
        operator fun contains(p: PlanPoint) = p.x in x0..x1 && p.z in z0..z1
        /** Meters from [p] inside to the nearest side. */
        fun room(p: PlanPoint) = minOf(p.x - x0, x1 - p.x, p.z - z0, z1 - p.z)
    }

    companion object {
        /** A lawn beside the school, a road behind it, and a larger lawn across that road. */
        val YARD = Patch(-8.0, -74.0, 10.0, -54.0)
        val PARK = Patch(-20.0, -118.0, 30.0, -82.0)
        const val WIDTH = 960
        const val HEIGHT = 720
        val TOWER = Facade(10.0, -150.0, 34.0, -146.0, 54.0, 2.7, 3.0, 190.0)
        /** Pillars from the ground to the roof, with glass between them. */
        val SCHOOL = Facade(-26.0, -52.0, -14.0, -66.0, 7.0, 7.0, 2.4, 200.0, .06..0.92)

        fun camera(dx: Double, dy: Double = 0.0, yaw: Double = 0.0): PlacementCamera {
            // Tilted down by 14 degrees, as when looking out of a high window.
            val pitch = -14 * PI / 360
            return PlacementCamera.create(
                WorldPoint.create(dx, dy, 0.0)!!,
                cos(yaw / 2) * sin(pitch), sin(yaw / 2) * cos(pitch), -sin(yaw / 2) * sin(pitch), cos(yaw / 2) * cos(pitch),
                WIDTH.toDouble(), HEIGHT.toDouble(), 2 * 640.0 / WIDTH, 2 * 640.0 / HEIGHT, 0.0, 0.0, .5, 3000.0,
            )!!
        }
    }

    private fun noise(x: Int, y: Int): Double {
        var h = x * 374761393 + y * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        return ((h xor (h ushr 16)) and 1023) / 1023.0
    }

    fun image(camera: PlacementCamera): ByteArray {
        val pixels = ByteArray(WIDTH * HEIGHT)
        val o = camera.origin
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
            val p = camera.pointAt(x + .5, y + .5, 1.0)!!
            val value = shade(o, p.xMeters - o.xMeters, p.yMeters - o.yMeters, p.zMeters - o.zMeters)
            pixels[y * WIDTH + x] = (abs(value) * light).roundToInt().coerceIn(0, 255).toByte()
        }
        return pixels
    }

    fun tint(camera: PlacementCamera): SurveyTint {
        val width = WIDTH / 4
        val height = HEIGHT / 4
        val bytes = ByteArray(2 * width * height) { 126.toByte() }
        val o = camera.origin
        for (y in 0 until height) for (x in 0 until width) {
            val p = camera.pointAt(4 * x + 2.0, 4 * y + 2.0, 1.0)!!
            if (shade(o, p.xMeters - o.xMeters, p.yMeters - o.yMeters, p.zMeters - o.zMeters) >= 0) continue
            bytes[2 * (y * width + x)] = 101
            bytes[2 * (y * width + x) + 1] = 133.toByte()
        }
        return SurveyTint(bytes, width, height)
    }

    /** Luminance, negative on grass. */
    private fun shade(o: WorldPoint, rx: Double, ry: Double, rz: Double): Double {
        if (bar && rz < 0) {
            val x = o.xMeters - rx * (.5 + o.zMeters) / rz
            if (x in -.16..-.12) return 30.0
        }
        var nearest = Double.POSITIVE_INFINITY
        var value = 215.0
        if (ry < 0) {
            nearest = (o.yMeters + eye) / -ry
            val gx = o.xMeters + rx * nearest
            val gz = o.zMeters + rz * nearest
            // Mottled ground whose patches keep about the same size on screen.
            val patch = .012 * hypot(gx, gz).coerceAtLeast(20.0)
            val cell = 2.0.pow(floor(log2(patch)))
            val grain = noise(floor(gx / cell).toInt(), floor(gz / cell).toInt())
            val at = PlanPoint(gx, gz)
            value = when {
                things.any { at in it } -> 200.0
                lawns.any { at in it } -> -(80 + (if (brush.any { at in it }) 70 else 25) * grain)
                else -> 60 + 70 * grain
            }
        }
        for (f in facades) {
            val dx = f.x1 - f.x0
            val dz = f.z1 - f.z0
            val cross = rx * dz - rz * dx
            if (abs(cross) < 1e-9) continue
            val t = ((f.x0 - o.xMeters) * dz - (f.z0 - o.zMeters) * dx) / cross
            val s = ((f.x0 - o.xMeters) * rz - (f.z0 - o.zMeters) * rx) / cross
            val height = o.yMeters + eye + ry * t
            if (t <= 0 || t >= nearest || s !in 0.0..1.0 || height !in 0.0..f.height) continue
            nearest = t
            // Plain wall at both corners, then whole bays.
            val bays = floor((f.length - 2.4) / f.bay)
            val across = (s * f.length - 1.2) / (f.length - 2.4) * bays
            val up = height / f.storey
            val window = across in 0.0..bays && across - floor(across) in .28..0.72 && up - floor(up) in f.glass
            value = if (window) 70.0 else f.wall
        }
        return value
    }

    /** The phone drifts a few centimeters, as a hand does. */
    fun survey(looks: Int = 12, color: Boolean = true): SiteSurvey {
        val surveyor = SiteSurveyor()
        var last: SiteSurvey? = null
        for (i in 0 until looks) {
            val camera = camera(.014 * i, .006 * (i % 3), .01 * i)
            surveyor.survey(image(camera), WIDTH, HEIGHT, camera, if (color) tint(camera) else null)?.let { last = it }
        }
        return last!!
    }
}
