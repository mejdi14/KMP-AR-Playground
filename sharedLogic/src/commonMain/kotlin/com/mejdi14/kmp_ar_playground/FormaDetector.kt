package com.mejdi14.kmp_ar_playground

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal class FormaPoint(val x: Double, val y: Double)

internal const val FORMA_SAMPLE_EDGE = 840
private const val MIN_EDGE = 18
private const val MAX_CANDIDATES = 96

/**
 * One detector per serial camera worker. Reuse the image, summed-area table,
 * mask and flood queue. All processing after sampling is bounded by FORMA_SAMPLE_EDGE²
 * pixels and MAX_CANDIDATES quadrilaterals, regardless of sensor resolution.
 */
internal class FormaDetector {
    private var width = 0
    private var height = 0
    private var gray = ByteArray(0)
    private var mask = ByteArray(0)
    private var integral = IntArray(0)
    private var queue = IntArray(0)
    private val sourceColumns = IntArray(FORMA_SAMPLE_EDGE)
    private val cells = IntArray(81)

    // Inline both ByteArray and native pointer access. No per-pixel Swift calls.
    internal inline fun detect(
        sourceWidth: Int,
        sourceHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        offset: Int,
        byteCount: Long,
        read: (Int) -> Byte,
    ): Map<FormaMarker, Array<FormaPoint>>? {
        // Null means no current image. An empty map still has fresh luma.
        if (sourceWidth !in 32..16384 || sourceHeight !in 32..16384 ||
            offset < 0 || pixelStride < 1
        ) return null
        val rowBytes = (sourceWidth - 1L) * pixelStride + 1
        val required = offset + (sourceHeight - 1L) * rowStride + rowBytes
        if (rowStride < rowBytes || required > min(byteCount, Int.MAX_VALUE.toLong())) return null

        val factor = min(1.0, FORMA_SAMPLE_EDGE.toDouble() / max(sourceWidth, sourceHeight))
        val w = (sourceWidth * factor).roundToInt()
        val h = (sourceHeight * factor).roundToInt()
        if (min(w, h) < 32) return null
        resize(w, h)
        val sx = sourceWidth.toDouble() / w
        val sy = sourceHeight.toDouble() / h
        for (x in 0 until w) sourceColumns[x] = ((x + 0.5) * sx).toInt() * pixelStride
        for (y in 0 until h) {
            val row = offset + ((y + 0.5) * sy).toInt() * rowStride
            val start = y * w
            for (x in 0 until w) gray[start + x] = read(row + sourceColumns[x])
        }
        return findMarkers(sx, sy)
    }

    // Sample the detector's private copy before the next detect() call.
    fun luma(camera: FormaCamera, sensorX: Double, sensorY: Double): Int {
        val x = sensorX * width / camera.width - 0.5
        val y = sensorY * height / camera.height - 0.5
        if (!(x >= 0 && x < width - 1 && y >= 0 && y < height - 1)) return -1
        return sample(x, y).roundToInt()
    }

    private fun resize(w: Int, h: Int) {
        width = w
        height = h
        if (gray.size < w * h) {
            gray = ByteArray(w * h)
            mask = ByteArray(w * h)
            queue = IntArray(w * h)
        }
        val count = (w + 1) * (h + 1)
        if (integral.size < count) integral = IntArray(count)
    }

    private fun value(i: Int) = gray[i].toInt() and 255

    // A local threshold keeps the outside of each black frame connected,
    // even if the screen is brighter at one end or the photo is dark.
    private fun threshold() {
        val pitch = width + 1
        integral.fill(0, 0, pitch)
        for (y in 0 until height) {
            val line = (y + 1) * pitch
            integral[line] = 0
            var sum = 0
            for (x in 0 until width) {
                sum += value(y * width + x)
                integral[line + x + 1] = sum + integral[line + x + 1 - pitch]
            }
        }
        // Keep a zero sentinel around the image so flood fill never wraps.
        mask.fill(0, 0, width * height)
        val radius = (min(width, height) / 36).coerceIn(5, 16)
        for (y in 1 until height - 1) {
            val top = max(0, y - radius)
            val bottom = min(height, y + radius + 1)
            val a = top * pitch
            val b = bottom * pitch
            for (x in 1 until width - 1) {
                val left = max(0, x - radius)
                val right = min(width, x + radius + 1)
                val sum = integral[b + right] - integral[b + left] - integral[a + right] + integral[a + left]
                val index = y * width + x
                if (sum > (value(index) + 10) * (right - left) * (bottom - top)) mask[index] = 1
            }
        }
    }

    private fun visit(index: Int, size: Int): Int {
        if (mask[index].toInt() == 0) return size
        mask[index] = 0
        queue[size] = index
        return size + 1
    }

    private fun findMarkers(sx: Double, sy: Double): Map<FormaMarker, Array<FormaPoint>> {
        threshold()
        val found = mutableMapOf<FormaMarker, Array<FormaPoint>>()
        val ambiguous = mutableSetOf<FormaMarker>()
        var candidates = 0
        for (seed in 0 until width * height) {
            if (mask[seed].toInt() == 0) continue
            var size = visit(seed, 0)
            var cursor = 0
            while (cursor < size) {
                val i = queue[cursor++]
                size = visit(i - 1, size)
                size = visit(i + 1, size)
                size = visit(i - width, size)
                size = visit(i + width, size)
            }
            if (size < 4 * MIN_EDGE || size > width * height / 3) continue
            val quad = corners(size) ?: continue
            if (++candidates > MAX_CANDIDATES) break
            val refined = refine(quad) ?: continue
            val match = decode(refined) ?: continue
            // Multiple copies of a code could mix corners from different boards.
            if (match.marker in found) ambiguous.add(match.marker)
            found[match.marker] = Array(4) { i ->
                val p = refined[(i + match.turns) % 4]
                // Internal integer coordinates are pixel centers. Restore full
                // sensor coordinates measured from the top left pixel edge.
                FormaPoint((p.x + 0.5) * sx, (p.y + 0.5) * sy)
            }
        }
        for (marker in ambiguous) found.remove(marker)
        return found
    }

    private fun farthest(index: Int, size: Int): Int {
        val x = index % width
        val y = index / width
        var distance = 0
        var best = index
        for (i in 0 until size) {
            val p = queue[i]
            val dx = p % width - x
            val dy = p / width - y
            val d = dx * dx + dy * dy
            if (d > distance) {
                best = p
                distance = d
            }
        }
        return best
    }

    // Pick a long diagonal and the most distant pixels on either side.
    // Order clockwise in the y-down image. The dictionary resolves corner 0.
    private fun corners(size: Int): Array<FormaPoint>? {
        val a = farthest(queue[0], size)
        val c = farthest(a, size)
        val x = a % width
        val y = a / width
        val dx = c % width - x
        val dy = c / width - y
        var b = a
        var d = a
        var low = 0
        var high = 0
        for (i in 0 until size) {
            val p = queue[i]
            val cross = dx * (p / width - y) - dy * (p % width - x)
            if (cross < low) {
                low = cross
                b = p
            }
            if (cross > high) {
                high = cross
                d = p
            }
        }
        if (min(high, -low) < MIN_EDGE * MIN_EDGE / 2 || high - low > 32 * size) return null
        fun point(p: Int) = FormaPoint((p % width).toDouble(), (p / width).toDouble())
        val quad = arrayOf(point(a), point(b), point(c), point(d))
        var shortest = Double.MAX_VALUE
        var longest = 0.0
        for (i in 0..3) {
            val p = quad[i]
            val q = quad[(i + 1) % 4]
            val r = quad[(i + 2) % 4]
            val length = hypot(q.x - p.x, q.y - p.y)
            val cross = (q.x - p.x) * (r.y - q.y) - (q.y - p.y) * (r.x - q.x)
            if (cross < 0.32 * length * hypot(r.x - q.x, r.y - q.y)) return null
            shortest = min(shortest, length)
            longest = max(longest, length)
        }
        return quad.takeIf { shortest >= 13 && longest >= MIN_EDGE && longest < 4 * shortest }
    }

    // Bilinear luma for subpixel edge and cell samples.
    private fun sample(x: Double, y: Double): Double {
        val i = x.toInt()
        val j = y.toInt()
        val offset = j * width + i
        val u = x - i
        val v = y - j
        val a = value(offset) * (1 - u) + value(offset + 1) * u
        val b = value(offset + width) * (1 - u) + value(offset + width + 1) * u
        return a * (1 - v) + b * v
    }

    private class Line(val a: Double, val b: Double, val c: Double)

    // Locate the black-to-white transition along each outward normal, then
    // regress displacement along the edge. Pixel extrema alone bias distance
    // and make tilt jump as the phone moves by fractions of a pixel.
    private fun edge(p: FormaPoint, q: FormaPoint): Line? {
        val dx = q.x - p.x
        val dy = q.y - p.y
        val length = hypot(dx, dy)
        val nx = dy / length
        val ny = -dx / length
        val radius = (length * 0.055).roundToInt().coerceIn(2, 6)
        var count = 0
        var sumX = 0.0
        var sumY = 0.0
        var sumXX = 0.0
        var sumXY = 0.0
        for (i in 2..14) {
            val t = i / 16.0
            val x = p.x + t * dx
            val y = p.y + t * dy
            if (x < radius || y < radius || x >= width - radius - 1 || y >= height - radius - 1) continue
            var previous = sample(x - radius * nx, y - radius * ny)
            val inside = previous
            var weight = 0.0
            var moment = 0.0
            for (step in 1 - radius..radius) {
                val current = sample(x + step * nx, y + step * ny)
                val rise = max(0.0, current - previous)
                moment += rise * (step - 0.5)
                weight += rise
                previous = current
            }
            if (previous - inside < 28) continue
            val shift = moment / weight
            count++
            sumX += t
            sumY += shift
            sumXX += t * t
            sumXY += t * shift
        }
        val denom = count * sumXX - sumX * sumX
        if (count < 7 || denom < 0.25) return null
        val slope = (count * sumXY - sumX * sumY) / denom
        val intercept = (sumY - slope * sumX) / count
        val a = nx - dx * slope / (length * length)
        val b = ny - dy * slope / (length * length)
        return Line(a, b, a * p.x + b * p.y + intercept)
    }

    private fun refine(quad: Array<FormaPoint>): Array<FormaPoint>? {
        val lines = Array(4) { i -> edge(quad[i], quad[(i + 1) % 4]) ?: return null }
        return Array(4) { i ->
            val p = lines[(i + 3) % 4]
            val q = lines[i]
            val det = p.a * q.b - p.b * q.a
            if (det < 0.2) return null
            val x = (p.c * q.b - p.b * q.c) / det
            val y = (p.a * q.c - p.c * q.a) / det
            if (hypot(x - quad[i].x, y - quad[i].y) > 8) return null
            FormaPoint(x, y)
        }
    }

    // Fit a unit-square homography through the four border corners, then
    // sample the payload, black frame and white margin through that mapping.
    private fun decode(quad: Array<FormaPoint>): Pattern? {
        val (a, b, c, d) = quad
        val bx = b.x - c.x
        val by = b.y - c.y
        val dx = d.x - c.x
        val dy = d.y - c.y
        val ex = a.x - b.x + c.x - d.x
        val ey = a.y - b.y + c.y - d.y
        val det = bx * dy - by * dx
        if (abs(det) < 1.0) return null
        val g = (ex * dy - ey * dx) / det
        val h = (bx * ey - by * ex) / det
        val ux = b.x * (1 + g) - a.x
        val uy = b.y * (1 + g) - a.y
        val vx = d.x * (1 + h) - a.x
        val vy = d.y * (1 + h) - a.y
        var white = 0
        var black = 0
        for (row in 0..8) {
            for (column in 0..8) {
                var sum = 0.0
                for (i in 0..3) {
                    val u = (column - 0.5 + if (i and 1 == 0) -0.16 else 0.16) / 7
                    val v = (row - 0.5 + if (i and 2 == 0) -0.16 else 0.16) / 7
                    val w = 1 + g * u + h * v
                    if (w < 0.1) return null
                    val x = (a.x + ux * u + vx * v) / w
                    val y = (a.y + uy * u + vy * v) / w
                    if (x < 0 || y < 0 || x >= width - 1 || y >= height - 1) return null
                    sum += sample(x, y)
                }
                val level = (sum / 4).roundToInt()
                cells[row * 9 + column] = level
                if (column !in 1..7 || row !in 1..7) white += level
                else if (column !in 2..6 || row !in 2..6) black += level
            }
        }
        white /= 32
        black /= 24
        if (white - black < 40) return null
        val threshold = (white + black) / 2
        var marginErrors = 0
        var borderErrors = 0
        var weak = 0
        var bits = 0
        for (row in 0..8) {
            for (column in 0..8) {
                val level = cells[row * 9 + column]
                when {
                    column !in 1..7 || row !in 1..7 -> if (level < threshold) marginErrors++
                    column !in 2..6 || row !in 2..6 -> if (level >= threshold) borderErrors++
                    else -> {
                        if (abs(level - threshold) < (white - black) / 8) weak++
                        if (level >= threshold) bits = bits or (1 shl ((row - 2) * 5 + column - 2))
                    }
                }
            }
        }
        if (marginErrors > 3 || borderErrors > 1 || weak > 3) return null
        var result: Pattern? = null
        for (pattern in patterns) {
            if ((pattern.bits xor bits).countOneBits() > 1) continue
            if (result != null) return null
            result = pattern
        }
        return result
    }
}

private class Pattern(val marker: FormaMarker, val turns: Int, val bits: Int)

// Clockwise payload rotation moves the canonical top left to the next corner.
private val patterns = buildList {
    for (product in FormaCatalog.products) {
        for (marker in listOf(product.topLeft, product.bottomRight)) {
            var bits = marker.whiteBits
            repeat(4) { turns ->
                add(Pattern(marker, turns, bits))
                var rotated = 0
                for (y in 0..4) {
                    for (x in 0..4) {
                        if (bits and (1 shl (y * 5 + x)) != 0) {
                            rotated = rotated or (1 shl (x * 5 + 4 - y))
                        }
                    }
                }
                bits = rotated
            }
        }
    }
}
