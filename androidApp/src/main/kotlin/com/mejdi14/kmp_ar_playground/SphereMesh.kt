package com.mejdi14.kmp_ar_playground

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Same closed profile and material split as SpherePass.swift. XYZW = unit position, plinth flag. */
internal class SphereMesh {
    companion object {
        const val CUT = -0.46f
        const val BASE_HEIGHT = 0.095f
        private const val COLUMNS = 160
        private const val ROWS = 56
    }

    val points = FloatArray((COLUMNS * (ROWS + 7) + 2) * 4)
    val indices = ShortArray(COLUMNS * (ROWS + 6) * 6)

    init {
        var vertex = 0
        var index = 0
        fun triangle(a: Int, b: Int, c: Int) {
            indices[index++] = a.toShort()
            indices[index++] = b.toShort()
            indices[index++] = c.toShort()
        }
        fun ring(radius: Float, y: Float, base: Boolean, start: Boolean = false) {
            val first = vertex
            val fan = first == 1
            val below = if (fan) 0 else first - COLUMNS
            repeat(if (radius == 0f) 1 else COLUMNS) { i ->
                val angle = 2 * PI * i / COLUMNS
                points[vertex * 4] = radius * sin(angle).toFloat()
                points[vertex * 4 + 1] = y
                points[vertex * 4 + 2] = radius * cos(angle).toFloat()
                points[vertex * 4 + 3] = if (base) 1f else 0f
                vertex++
            }
            if (start) return
            repeat(COLUMNS) { i ->
                val j = (i + 1) % COLUMNS
                if (!fan) triangle(below + i, below + j, if (radius == 0f) first else first + i)
                if (radius != 0f) triangle(if (fan) 0 else below + j, first + j, first + i)
            }
        }
        val edge = sqrt(1 - CUT * CUT)
        val bottom = CUT - BASE_HEIGHT
        ring(0f, bottom, true, start = true)
        ring(edge + 0.020f, bottom, true)
        ring(edge + 0.039f, bottom + 0.014f, true)
        ring(edge + 0.039f, CUT - 0.026f, true)
        ring(edge + 0.054f, CUT - 0.020f, true)
        ring(edge + 0.054f, CUT - 0.006f, true)
        ring(edge + 0.048f, CUT, true)
        ring(edge, CUT, true)
        ring(edge, CUT, false, start = true)
        val latitude = asin(CUT)
        for (row in 1 until ROWS) {
            val angle = latitude + (PI / 2 - latitude) * row / ROWS
            ring(cos(angle).toFloat(), sin(angle).toFloat(), false)
        }
        ring(0f, 1f, false)
        check(vertex * 4 == points.size && index == indices.size)
    }
}
