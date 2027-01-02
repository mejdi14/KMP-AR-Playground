package com.mejdi14.kmp_ar_playground

import android.content.res.AssetManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Same closed profile and material split as SpherePass.swift. XYZW = radius units, material (-1 imported, 0 procedural, 1 plinth). */
internal class SphereMesh private constructor(val points: FloatArray, val indices: ShortArray) {
    companion object {
        const val CUT = SphereProfile.CUT
        const val BASE_HEIGHT = SphereProfile.BASE_HEIGHT
        private const val COLUMNS = 160
        private const val ROWS = 56

        private const val FILE = "MputtoSphere.bin"

        fun load(assets: AssetManager): SphereMesh {
            if (!SphereProfile.USE_IMPORTED_MESH) return SphereMesh()
            return decode(assets.open(FILE).use { it.readBytes() })
        }

        // SPH1, vertex and index counts, float4 positions/material, uint16 triangles.
        fun decode(bytes: ByteArray): SphereMesh {
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(data.remaining() >= 12 && data.int == 0x31485053)
            val vertices = data.int
            val count = data.int
            require(vertices in 3..65535 && count > 0 && count % 3 == 0)
            require(data.remaining().toLong() == 16L * vertices + 2L * count)
            val points = FloatArray(vertices * 4)
            data.asFloatBuffer().get(points)
            data.position(12 + vertices * 16)
            val indices = ShortArray(count)
            data.asShortBuffer().get(indices)
            require(points.all { it.isFinite() } && indices.all { (it.toInt() and 65535) < vertices })
            return SphereMesh(points, indices)
        }
    }

    constructor() : this(FloatArray((COLUMNS * (ROWS + 7) + 2) * 4), ShortArray(COLUMNS * (ROWS + 6) * 6)) {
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
