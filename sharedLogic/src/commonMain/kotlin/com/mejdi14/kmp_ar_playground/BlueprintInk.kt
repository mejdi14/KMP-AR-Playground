package com.mejdi14.kmp_ar_playground

import kotlin.math.*

/** Straight RGB. */
internal class Tint(val r: Float, val g: Float, val b: Float) {
    companion object {
        val WHITE = Tint(1f, .99f, .96f)
        val AMBER = Tint(1f, .70f, .30f)
        val ICE = Tint(.75f, .87f, 1f)
        val SHADE = Tint(.01f, .015f, .03f)
    }
}

/**
 * Collects one frame of drawing in display pixels. Both renderers draw the same two lists.
 * A line is 12 floats: both ends, half width, 1 for text, the middle of its label, then color with opacity.
 * Something close to the camera hides lines pixel by pixel, but a label only as a whole.
 * A panel is 12 floats: four corners in strip order, then the opacity at each corner.
 */
internal class BlueprintInk(val camera: PlacementCamera, private val survey: SiteSurvey?, private val eye: Double) {
    /** Sizes are designed on a 1080 pixel wide display. */
    val unit = min(camera.width, camera.height) / 1080
    private val lines = Floats()
    private val text = Floats()
    val panels = Floats()
    private val labels = mutableListOf<DoubleArray>()

    /** Labels go last, over everything else. */
    fun lines() = lines.apply { append(text) }

    fun at(p: PlanPoint, height: Double): ProjectedPoint? = survey?.world(p, height, eye)?.let { camera.project(it) }

    fun line(a: ProjectedPoint?, b: ProjectedPoint?, width: Double, tint: Tint, opacity: Double) {
        if (a == null || b == null) return
        line(a.xPixels, a.yPixels, b.xPixels, b.yPixels, width, tint, opacity)
    }

    fun line(ax: Double, ay: Double, bx: Double, by: Double, width: Double, tint: Tint, opacity: Double) =
        put(lines, ax, ay, bx, by, width, tint, opacity, null)

    private fun put(to: Floats, ax: Double, ay: Double, bx: Double, by: Double, width: Double, tint: Tint, opacity: Double,
                    label: DoubleArray?) {
        if (opacity <= .004) return
        val margin = 40 * unit
        if (max(ax, bx) < -margin || min(ax, bx) > camera.width + margin ||
            max(ay, by) < -margin || min(ay, by) > camera.height + margin
        ) return
        to.add(ax, ay, bx, by, width * unit, if (label != null) 1.0 else 0.0, label?.get(0) ?: 0.0, label?.get(1) ?: 0.0)
        to.add(tint.r.toDouble(), tint.g.toDouble(), tint.b.toDouble(), opacity.coerceAtMost(1.0))
    }

    fun panel(a: ProjectedPoint?, b: ProjectedPoint?, c: ProjectedPoint?, d: ProjectedPoint?, low: Double, high: Double) {
        if (a == null || b == null || c == null || d == null || max(low, high) <= .004) return
        for (p in arrayOf(a, b, c, d)) panels.add(p.xPixels, p.yPixels)
        panels.add(low, low, high, high)
    }

    /** Straight line on or above level ground, optionally dashed, drawn up to [share] of its length. */
    fun ground(
        a: PlanPoint, b: PlanPoint, share: Double, width: Double, tint: Tint, opacity: Double, dashed: Boolean,
        hidden: (PlanPoint) -> Boolean = { false },
    ) {
        if (opacity <= .004) return
        val n = if (dashed) 40 else 1
        for (i in 0 until n step 2) {
            if (hidden(a.mix(b, share * (i + .5) / n))) continue
            line(at(a.mix(b, share * i / n), 0.0), at(a.mix(b, share * (i + 1) / n), 0.0), width, tint, opacity)
        }
    }

    fun ring(center: PlanPoint, radius: Double, width: Double, tint: Tint, opacity: Double, dashed: Boolean = false) {
        if (opacity <= .004) return
        val n = 96
        var last: ProjectedPoint? = null
        for (i in 0..n) {
            val angle = 2 * PI * i / n
            val p = at(PlanPoint(center.x + radius * cos(angle), center.z + radius * sin(angle)), 0.0)
            if (i > 0 && !(dashed && i % 4 > 1)) line(last, p, width, tint, opacity)
            last = p
        }
    }

    /** Dimension mark with end ticks. Returns its middle. */
    fun dimension(a: ProjectedPoint?, b: ProjectedPoint?, tint: Tint, opacity: Double): DoubleArray? {
        if (a == null || b == null) return null
        val dx = b.xPixels - a.xPixels
        val dy = b.yPixels - a.yPixels
        val size = hypot(dx, dy)
        line(a, b, 1.5, tint, opacity)
        if (size > 1) for (p in arrayOf(a, b)) {
            val tx = -dy / size * 11 * unit
            val ty = dx / size * 11 * unit
            line(p.xPixels - tx, p.yPixels - ty, p.xPixels + tx, p.yPixels + ty, 1.5, tint, opacity)
        }
        return doubleArrayOf((a.xPixels + b.xPixels) / 2, (a.yPixels + b.yPixels) / 2)
    }

    /** [anchor] is 0 for text starting at x, 0.5 centered, 1 ending there. Overlapping labels are left out. */
    fun label(value: String, x: Double, y: Double, size: Double, tint: Tint, opacity: Double, anchor: Double): Boolean {
        val scale = size * unit
        val width = StrokeText.width(value) * scale
        val left = x - anchor * width
        val top = y - scale / 2
        val margin = 12 * unit
        val box = doubleArrayOf(left - margin / 2, top - margin / 2, left + width + margin / 2, top + scale + margin / 2)
        if (box[0] < 0 || box[2] > camera.width || box[1] < 0 || box[3] > camera.height) return false
        if (labels.any { it[0] < box[2] && box[0] < it[2] && it[1] < box[3] && box[1] < it[3] }) return false
        labels += box
        if (opacity <= .004) return true
        val middle = doubleArrayOf(left + width / 2, y)
        for (halo in arrayOf(true, false)) StrokeText.draw(value) { ax, ay, bx, by ->
            put(text, left + ax * scale, top + ay * scale, left + bx * scale, top + by * scale,
                if (halo) .17 * size else .068 * size, if (halo) Tint.SHADE else tint, if (halo) .5 * opacity else opacity, middle)
        }
        return true
    }
}

internal class Floats {
    var data = FloatArray(4096)
        private set
    var size = 0
        private set

    fun add(vararg values: Double) {
        reserve(values.size)
        for (v in values) data[size++] = v.toFloat()
    }

    fun append(other: Floats) {
        reserve(other.size)
        other.data.copyInto(data, size, 0, other.size)
        size += other.size
    }

    private fun reserve(extra: Int) {
        if (size + extra > data.size) data = data.copyOf(max(2 * data.size, size + extra))
    }

    fun trimmed() = data.copyOf(size)
}

/** Drafting numerals as strokes, so labels stay sharp and both renderers need no font. Height 1, y down. */
internal object StrokeText {
    private const val ADVANCE = .74
    private val glyphs = mapOf(
        '0' to "0,.2 0,.8 .15,1 .4,1 .55,.8 .55,.2 .4,0 .15,0 0,.2",
        '1' to ".08,.2 .32,0 .32,1",
        '2' to "0,.2 .15,0 .4,0 .55,.2 .55,.4 0,1 .55,1",
        '3' to "0,0 .55,0 .26,.4 .4,.4 .55,.55 .55,.82 .4,1 .13,1 0,.85",
        '4' to ".42,1 .42,0 0,.7 .55,.7",
        '5' to ".5,0 .06,0 .03,.44 .38,.4 .55,.55 .55,.82 .4,1 .13,1 0,.86",
        '6' to ".46,0 .1,.42 0,.7 .06,.9 .2,1 .38,1 .55,.85 .55,.6 .4,.46 .18,.46 .03,.6",
        '7' to "0,0 .55,0 .2,1",
        '8' to ".15,.45 .02,.3 .02,.14 .16,0 .39,0 .53,.14 .53,.3 .4,.45 .15,.45 0,.62 0,.85 .15,1 .4,1 .55,.85 .55,.62 .4,.45",
        '9' to ".09,1 .45,.58 .55,.3 .49,.1 .35,0 .17,0 0,.15 0,.4 .15,.54 .37,.54 .52,.4",
        '.' to ".25,.97 .29,.97",
        'm' to "0,1 0,.4;0,.52 .1,.4 .22,.4 .3,.52 .3,1;.3,.52 .4,.4 .52,.4 .6,.52 .6,1",
        '≈' to "0,.46 .13,.36 .4,.48 .55,.38;0,.7 .13,.6 .4,.72 .55,.62",
    )
    private val paths = glyphs.mapValues { (_, path) ->
        path.split(';').flatMap { stroke ->
            stroke.split(' ').map { p -> p.split(',').map { it.toDouble() } }.zipWithNext { a, b -> doubleArrayOf(a[0], a[1], b[0], b[1]) }
        }
    }

    private fun advance(c: Char) = if (c == '.') .5 else if (c == ' ') .38 else ADVANCE
    fun width(text: String) = text.sumOf { advance(it) } - (ADVANCE - .55)

    inline fun draw(text: String, stroke: (Double, Double, Double, Double) -> Unit) {
        var x = 0.0
        for (c in text) {
            val shift = if (c == '.') -.08 else 0.0
            lines(c).forEach { stroke(x + shift + it[0], it[1], x + shift + it[2], it[3]) }
            x += step(c)
        }
    }

    fun lines(c: Char) = paths[c].orEmpty()
    fun step(c: Char) = advance(c)
}
