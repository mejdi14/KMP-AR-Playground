package com.mejdi14.kmp_ar_playground

import kotlin.math.*

/** Color of a camera image at its own, usually lower, resolution: Cb and Cr in turn, eight bits each, 128 for gray. */
class SurveyTint(private val bytes: ByteArray, private val width: Int, private val height: Int) {
    init {
        require(width > 0 && height > 0 && bytes.size == 2 * width * height)
    }

    /** How far grass-green stands out at a place in the image, from 0 to 1 both ways. Brown and yellow count against it. */
    internal fun green(x: Double, y: Double): Double {
        val i = 2 * ((y * height).toInt().coerceIn(0, height - 1) * width + (x * width).toInt().coerceIn(0, width - 1))
        return (128 - (bytes[i].toInt() and 255)) + 1.5 * (128 - (bytes[i + 1].toInt() and 255))
    }
}

/**
 * Edges of distant scenery on a gravity-aligned panorama around the first camera position.
 *
 * Columns are compass directions and rows are slopes (rise over horizontal distance). A plumb wall
 * edge is then a straight column whatever the phone's tilt, and level ground at one distance is one row.
 * Scenery keeps its cell while the phone moves a few centimeters. A window frame, curtain or hand
 * slides across the panorama instead, so it never collects enough agreeing samples.
 *
 * Motion tracking has little to hold on to behind a window. It takes part of a sideways slide for a turn,
 * and its heading is then off by up to a degree. Each view is therefore lined up with the map before it counts.
 */
internal class SurveyMap(first: PlacementCamera, private val observer: SurveyObserver? = null) {
    companion object {
        const val STEP = 0.0015
        const val COLUMNS = 1100
        const val ROWS = 1060
        const val TOP = 0.52
        /** A strong step adds one unit of direction, a supported faint one adds half. */
        const val UNIT = 16
        /** Agreement needed before an edge counts, in consecutive samples from different places. */
        const val AGREE = 3.4 * UNIT
        // Ten positions fit in a slow sweep of roughly a hand's breadth.
        const val PLACE_METERS = 0.008
        const val MAX_SAMPLES = 60
        /**
         * Nearest distance, in meters, at which scenery may seem to be while the phone slides. A curtain or a
         * window frame passes much faster, so lining up with one is out of reach.
         */
        private const val NEAREST = 3.0
        /** Error in heading and pitch without any slide, in cells. */
        private const val JITTER = 5
        private const val TILT = 6
        /** Largest jump of the heading worth looking for, in cells, and the agreement below which to look and above which to believe it. */
        private const val JUMP = 40
        private const val LOST = .6f
        private const val CERTAIN = 1.2f
        /** Edges compared to line up a view, and the least that can settle it. */
        private const val MARKS = 4000
        private const val SPARSE = 97
        private const val FEWEST_MARKS = 150
        /** Cells on each side of a block, the unit for judging ground. */
        const val BLOCK = 10
        const val BLOCKS_ACROSS = COLUMNS / BLOCK
        const val BLOCKS_DOWN = ROWS / BLOCK

        fun row(slope: Double) = (TOP - slope) / STEP
        fun slope(row: Double) = TOP - row * STEP
    }

    /**
     * Horizontal and vertical luminance steps, summed over an unbroken streak of agreeing samples.
     * Curtain folds and frame edges often cross a cell, but rarely the same way several times in a row.
     */
    val across = ShortArray(COLUMNS * ROWS)
    val down = ShortArray(COLUMNS * ROWS)
    private val luma = ShortArray(COLUMNS * ROWS)
    private val missed = ByteArray(COLUMNS * ROWS)
    private val ground = LawnEvidence(BLOCKS_ACROSS * BLOCKS_DOWN, BLOCK)
    private val left: Double
    private val places = mutableListOf<WorldPoint>()
    /** Where the latest view shows the scenery of a cell, as cells to the right and down. */
    private var shiftAcross = 0
    private var shiftDown = 0
    private val tilts = mutableListOf(0)

    var samples = 0
        private set

    /** Very few bright cells in the latest view. Coherent shadow edges may still be usable. */
    var dark = false
        private set

    init {
        left = heading(first) - COLUMNS / 2 * STEP
    }

    /** How far the latest view's heading is from the map's. Add it to an azimuth from the map to draw on that view. */
    val drift get() = shiftAcross * STEP

    fun azimuth(column: Double) = left + column * STEP
    fun column(azimuth: Double) = (azimuth - left) / STEP

    private fun heading(camera: PlacementCamera): Double {
        val m = camera.directionToPixels()
        return atan2(m[6], -m[8])
    }

    /** Share of settled edge cells in a square of cells. Lawns and paths are calm, trees and cars are not. */
    fun clutter(column: Int, row: Int, reach: Int): Double {
        var edges = 0
        var cells = 0
        for (r in max(0, row - reach)..min(ROWS - 1, row + reach) step 2) {
            for (i in r * COLUMNS + max(0, column - reach)..r * COLUMNS + min(COLUMNS - 1, column + reach) step 2) {
                val x = across[i].toInt()
                val y = down[i].toInt()
                if (x * x + y * y >= AGREE * AGREE) edges++
                cells++
            }
        }
        return if (cells == 0) 0.0 else edges.toDouble() / cells
    }

    /**
     * Even green ground in several views. A road or a flat roof is as even as a lawn, so without color there is
     * no telling them apart. A sheer curtain washes the color out, so not every view has to agree.
     */
    fun lawn(block: Int) = ground.lawn(block)

    /** A turn alone adds no parallax. Returning to any sampled position also adds no evidence. */
    fun needs(camera: PlacementCamera): Boolean {
        if (samples >= MAX_SAMPLES) return false
        val p = camera.origin
        return places.none {
            val dx = p.xMeters - it.xMeters
            val dy = p.yMeters - it.yMeters
            val dz = p.zMeters - it.zMeters
            dx * dx + dy * dy + dz * dz < PLACE_METERS * PLACE_METERS
        }
    }

    /** Eight-bit luminance whose pixels match the camera's viewport, and its color if there is any. */
    fun add(image: ByteArray, width: Int, height: Int, camera: PlacementCamera, tint: SurveyTint? = null): Boolean {
        if (image.size != width * height || camera.width != width.toDouble() || camera.height != height.toDouble() ||
            !needs(camera)
        ) return false
        val m = camera.directionToPixels()
        project(image, width, height, m)
        val quiet = quiet()
        val threshold = (4 * quiet).coerceIn(10, 28) * 16
        if (samples > 0) {
            align(threshold, camera, m)
            tilts += shiftDown
        }
        if (tint != null) judge(tint, m, camera)
        accumulate(quiet, threshold)
        places += camera.origin
        samples++
        return true
    }

    private fun project(image: ByteArray, width: Int, height: Int, m: DoubleArray) {
        luma.fill(-1)
        var lit = 0
        var seen = 0
        for (c in 0 until COLUMNS) {
            val az = azimuth(c.toDouble())
            val x = sin(az)
            val z = -cos(az)
            var u = m[0] * x + m[1] * TOP + m[2] * z
            var v = m[3] * x + m[4] * TOP + m[5] * z
            var w = m[6] * x + m[7] * TOP + m[8] * z
            var i = c
            repeat(ROWS) {
                if (w > 0.05) {
                    val px = u / w - .5
                    val py = v / w - .5
                    if (px >= 0 && py >= 0 && px < width - 1 && py < height - 1) {
                        val ix = px.toInt()
                        val iy = py.toInt()
                        val fx = ((px - ix) * 32).toInt()
                        val fy = ((py - iy) * 32).toInt()
                        val k = iy * width + ix
                        val a = (image[k].toInt() and 255) * (32 - fx) + (image[k + 1].toInt() and 255) * fx
                        val b = (image[k + width].toInt() and 255) * (32 - fx) + (image[k + width + 1].toInt() and 255) * fx
                        val value = (a * (32 - fy) + b * fy) shr 6
                        luma[i] = value.toShort()
                        seen++
                        if (value > 24 * 16) lit++
                    }
                }
                u -= m[1] * STEP
                v -= m[4] * STEP
                w -= m[7] * STEP
                i += COLUMNS
            }
        }
        dark = lit < seen / 50
    }

    private fun judge(tint: SurveyTint, m: DoubleArray, camera: PlacementCamera) {
        for (block in 0 until BLOCKS_ACROSS * BLOCKS_DOWN) {
            val top = block / BLOCKS_ACROSS * BLOCK
            val first = block % BLOCKS_ACROSS * BLOCK
            var sum = 0.0
            var squares = 0.0
            var whole = true
            // Every view judges the ground at its own slope, which evens out small errors in pitch.
            if (first + shiftAcross !in 0..COLUMNS - BLOCK) continue
            val from = top * COLUMNS + first + shiftAcross
            for (r in 0 until BLOCK) for (i in from + r * COLUMNS until from + r * COLUMNS + BLOCK) {
                val v = luma[i] / 16.0
                if (v < 0) whole = false
                sum += v
                squares += v * v
            }
            if (!whole) continue
            val mean = sum / (BLOCK * BLOCK)
            val refused = observer?.let { o -> { check: LawnCheck, value: Double, limit: Double -> o.ground(block, check, value, limit) } }
            ground.observe(block, mean, squares / (BLOCK * BLOCK) - mean * mean, refused) { r, c ->
                val az = azimuth((first + c + shiftAcross).toDouble())
                val x = sin(az)
                val y = slope((top + r).toDouble())
                val z = -cos(az)
                val w = m[6] * x + m[7] * y + m[8] * z
                tint.green((m[0] * x + m[1] * y + m[2] * z) / w / camera.width, (m[3] * x + m[4] * y + m[5] * z) / w / camera.height)
            }
        }
    }

    /** Lower quartile of the steps in this view, in whole levels. */
    private fun quiet(): Int {
        val sizes = IntArray(64)
        var count = 0
        for (r in 2 until ROWS - 2 step 5) for (c in 2 until COLUMNS - 2 step 5) {
            val i = r * COLUMNS + c
            if (!complete(i)) continue
            sizes[min(63, (abs(stepAcross(i)) + abs(stepDown(i))) / 16)]++
            count++
        }
        var quiet = 0
        var total = sizes[0]
        while (quiet < 63 && total < count / 4) total += sizes[++quiet]
        return quiet
    }

    /**
     * Slide this view over the map until its strong edges fall on edges of the same direction. Edges that agreed
     * several times count for more, so the scenery decides and not what just came into view.
     */
    private fun align(threshold: Int, camera: PlacementCamera, m: DoubleArray) {
        val at = IntArray(MARKS)
        val x = FloatArray(MARKS)
        val y = FloatArray(MARKS)
        var marks = 0
        fun strong(i: Int): Boolean {
            if (i % COLUMNS !in 2 until COLUMNS - 2 || !complete(i)) return false
            val sx = stepAcross(i)
            val sy = stepDown(i)
            return sx * sx + sy * sy >= threshold * threshold
        }
        val cells = 2 * COLUMNS until (ROWS - 2) * COLUMNS
        // Both strides walk through all columns, so the marks are spread over the whole view.
        val rough = cells.step(SPARSE).count { strong(it) }
        var stride = max(1, rough * SPARSE / MARKS + 1)
        while (stride % 2 == 0 || stride % 5 == 0 || stride % 11 == 0) stride++
        for (i in cells step stride) {
            if (marks == MARKS) break
            if (!strong(i)) continue
            val sx = stepAcross(i).toFloat()
            val sy = stepDown(i).toFloat()
            val scale = 1 / sqrt(sx * sx + sy * sy)
            at[marks] = i
            x[marks] = sx * scale
            y[marks] = sy * scale
            marks++
        }
        if (marks < FEWEST_MARKS) return

        /** Mean agreement of the marks, from about -4 to 4. */
        fun match(dx: Int, dy: Int, least: Float): Float {
            var sum = 0f
            for (k in 0 until marks) {
                val column = at[k] % COLUMNS - dx
                val row = at[k] / COLUMNS - dy
                if (column !in 0 until COLUMNS || row !in 0 until ROWS) continue
                val i = row * COLUMNS + column
                val gx = across[i].toFloat()
                val gy = down[i].toFloat()
                if (least > 0 && gx * gx + gy * gy < least * least) continue
                sum += min(x[k] * gx + y[k] * gy, 4f * UNIT)
            }
            return sum / marks / UNIT
        }
        var best = Float.NEGATIVE_INFINITY
        var bestX = shiftAcross
        var bestY = shiftDown
        fun look(reach: Int, tilt: Int, stride: Int, least: Float) {
            val fromX = bestX
            val fromY = bestY
            for (dy in fromY - tilt..fromY + tilt step stride) for (dx in fromX - reach..fromX + reach step stride) {
                val value = match(dx, dy, least)
                if (value > best) { best = value; bestX = dx; bestY = dy }
            }
        }
        // Only a slide across the view moves near things sideways.
        val p = camera.origin
        val last = places.last()
        val slide = abs((p.zMeters - last.zMeters) * m[6] - (p.xMeters - last.xMeters) * m[8]) / hypot(m[6], m[8])
        look(JITTER + (slide / NEAREST / STEP).toInt(), TILT, 2, 0f)
        look(1, 1, 1, 0f)
        if (best < LOST && samples > 3) {
            // Tracking can also jump. Only settled edges can tell where to, because a curtain never settles.
            val nearX = bestX
            val nearY = bestY
            best = CERTAIN
            bestX = shiftAcross
            bestY = shiftDown
            look(JUMP, 2 * TILT, 2, AGREE.toFloat())
            if (best > CERTAIN) look(1, 1, 1, AGREE.toFloat()) else { bestX = nearX; bestY = nearY }
        }
        shiftAcross = bestX
        shiftDown = bestY
    }

    /**
     * Put level ground back in its place after the first views leaned a little. Gravity is as good as the middle one
     * of all views. Returns how much steeper every slope in the map became, for anything that was read from it before.
     */
    fun level(): Double {
        val rows = tilts.sorted()[tilts.size / 2]
        if (rows == 0) return 0.0
        for (cells in listOf(across, down)) {
            if (rows > 0) {
                cells.copyInto(cells, rows * COLUMNS, 0, (ROWS - rows) * COLUMNS)
                cells.fill(0, 0, rows * COLUMNS)
            } else {
                cells.copyInto(cells, 0, -rows * COLUMNS, ROWS * COLUMNS)
                cells.fill(0, (ROWS + rows) * COLUMNS, ROWS * COLUMNS)
            }
        }
        // Only counts misses in a row, and the next view starts them again.
        missed.fill(0)
        for (i in tilts.indices) tilts[i] -= rows
        shiftDown -= rows
        return rows * STEP
    }

    // Luminance is in sixteenths here, and each step is twice the difference of two-cell means.
    private fun accumulate(quiet: Int, threshold: Int) {
        val faint = FaintEdges(luma, COLUMNS, ROWS, quiet, dark)
        for (r in max(2, 2 - shiftDown) until min(ROWS - 2, ROWS - 2 - shiftDown)) {
            for (c in max(2, 2 - shiftAcross) until min(COLUMNS - 2, COLUMNS - 2 - shiftAcross)) {
                val i = r * COLUMNS + c
                val seen = i + shiftDown * COLUMNS + shiftAcross
                if (!complete(seen)) continue
                val x = stepAcross(seen)
                val y = stepDown(seen)
                val size = x * x + y * y
                val oldX = across[i].toInt()
                val oldY = down[i].toInt()
                val old = oldX * oldX + oldY * oldY
                val along = x * oldX + y * oldY
                val weight = if (size >= threshold * threshold) 1f else faint.weight(seen, x, y)
                val scale = if (size > 0) UNIT / sqrt(size.toFloat()) else 0f
                val agrees = weight > 0f &&
                    (old == 0 || along > 0 && along * scale > .7f * UNIT * sqrt(old.toFloat()))
                if (agrees) {
                    across[i] = (oldX + (x * scale * weight).roundToInt()).toShort()
                    down[i] = (oldY + (y * scale * weight).roundToInt()).toShort()
                    missed[i] = 0
                } else if (old > 0 && old < AGREE * AGREE && ++missed[i] >= 2) {
                    // Settled edges stay, so a curtain drawn across later does not erase a building.
                    across[i] = 0
                    down[i] = 0
                    missed[i] = 0
                }
            }
        }
    }

    private fun complete(i: Int) =
        luma[i - 2] >= 0 && luma[i + 2] >= 0 && luma[i - 2 * COLUMNS] >= 0 && luma[i + 2 * COLUMNS] >= 0

    private fun stepAcross(i: Int) = luma[i + 1] + luma[i + 2] - luma[i - 1] - luma[i - 2]
    private fun stepDown(i: Int) =
        luma[i + COLUMNS] + luma[i + 2 * COLUMNS] - luma[i - COLUMNS] - luma[i - 2 * COLUMNS]
}
