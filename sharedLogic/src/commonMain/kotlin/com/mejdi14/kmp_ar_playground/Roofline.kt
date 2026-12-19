package com.mejdi14.kmp_ar_playground

import kotlin.math.sqrt

/** Each tap can come from a different camera pose. Keep its origin for later range edits. */
class RoofVertex private constructor(val origin: WorldPoint, val position: WorldPoint) {
    companion object {
        fun create(origin: WorldPoint, position: WorldPoint): RoofVertex? {
            val x = position.xMeters - origin.xMeters
            val y = position.yMeters - origin.yMeters
            val z = position.zMeters - origin.zMeters
            val horizontal = x * x + z * z
            val range = sqrt(horizontal + y * y)
            if (horizontal < 0.001 * range * range ||
                range !in (Roofline.MIN_DEPTH - 1e-8)..(Roofline.MAX_DEPTH + 1e-8)
            ) return null
            return RoofVertex(origin, position)
        }
    }

    internal val range: Double
        get() {
            val x = position.xMeters - origin.xMeters
            val y = position.yMeters - origin.yMeters
            val z = position.zMeters - origin.zMeters
            return sqrt(x * x + y * y + z * z)
        }

    internal fun scaled(depth: Double): RoofVertex? {
        val scale = depth / range
        val point = WorldPoint.create(
            origin.xMeters + (position.xMeters - origin.xMeters) * scale,
            origin.yMeters + (position.yMeters - origin.yMeters) * scale,
            origin.zMeters + (position.zMeters - origin.zMeters) * scale,
        ) ?: return null
        return create(origin, point)
    }
}

/** Ordered roof corners. Adjacent pairs form vertical curtains extending toward world -Y. */
class Roofline private constructor(val depthMeters: Double, private val vertices: List<RoofVertex>) {
    companion object {
        const val MIN_DEPTH = 5.0
        const val MAX_DEPTH = 2_000.0
        const val MAX_POINTS = 32
        val EMPTY = Roofline(100.0, emptyList())

        /** Restore only snapshots with consistent per-tap ranges. */
        fun create(depthMeters: Double, vertices: List<RoofVertex>): Roofline? {
            if (depthMeters !in MIN_DEPTH..MAX_DEPTH || vertices.size > MAX_POINTS ||
                vertices.any { kotlin.math.abs(it.range - depthMeters) > 1e-6 }
            ) return null
            return Roofline(depthMeters, vertices.toList())
        }
    }

    val count get() = vertices.size
    fun vertex(index: Int): RoofVertex? = vertices.getOrNull(index)

    /** Index count appends. Any existing index replaces that corner. */
    fun marked(index: Int, selection: SpherePlacement): Roofline? {
        if (index !in 0..count || index >= MAX_POINTS) return null
        val vertex = RoofVertex.create(selection.origin, selection.center)?.scaled(depthMeters) ?: return null
        val revised = vertices.toMutableList()
        if (index == count) revised.add(vertex) else revised[index] = vertex
        return Roofline(depthMeters, revised)
    }

    fun removing(index: Int): Roofline? {
        if (index !in vertices.indices) return null
        return Roofline(depthMeters, vertices.filterIndexed { i, _ -> i != index })
    }

    fun adjusted(depthMeters: Double): Roofline? {
        if (depthMeters !in MIN_DEPTH..MAX_DEPTH) return null
        if (depthMeters == this.depthMeters) return this
        return Roofline(depthMeters, vertices.map { it.scaled(depthMeters) ?: return null })
    }

    fun cleared(): Roofline = if (count == 0) this else Roofline(depthMeters, emptyList())
}
