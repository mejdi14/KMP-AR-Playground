package com.mejdi14.kmp_ar_playground

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/** Display grid, bottom left origin. All poses are relative to the same local AR anchor. */
internal class GridCamera {
    val view = FloatArray(16)
    val projection = FloatArray(16)
    fun set(v: FloatArray, p: FloatArray) {
        v.copyInto(view)
        p.copyInto(projection)
    }
}

/** Fold K, R and t into three affine rows. Input (x+.5, y+.5, 1) is a cell center.
 * Direction-only lookup maps a current sky ray back to the reference. Metric splats
 * use the opposite transform, including translation and positive axial depth. */
private class Warp {
    private val m = FloatArray(12)
    fun set(from: GridCamera, to: GridCamera, w: Int, h: Int) {
        val a = from.view
        val b = to.view
        val p = from.projection
        val q = to.projection
        for (r in 0..2) {
            fun rotation(c: Int) = b[r]*a[c] + b[4+r]*a[4+c] + b[8+r]*a[8+c]
            val x = rotation(0)
            val y = rotation(1)
            val z = rotation(2)
            m[r] = x * 2 / (w*p[0])
            m[3+r] = y * 2 / (h*p[5])
            m[6+r] = x*(p[8]-1)/p[0] + y*(p[9]-1)/p[5] - z
            m[9+r] = b[12+r] - x*a[12] - y*a[13] - z*a[14]
        }
        for (i in 0..9 step 3) {
            m[i+2] = -m[i+2]
            m[i] = (q[0]*m[i] + (1-q[8])*m[i+2]) * w * .5f
            m[i+1] = (q[5]*m[i+1] + (1-q[9])*m[i+2]) * h * .5f
        }
    }

    var depth = 0f
    fun map(x: Float, y: Float, w: Int, h: Int, z: Float = 0f): Int {
        val d = if (z > 0) 1f/z else 0f
        val scale = m[2]*x + m[5]*y + m[8] + m[11]*d
        if (scale <= .001f) return -1
        depth = scale*z
        val u = (m[0]*x + m[3]*y + m[6] + m[9]*d)/scale
        val v = (m[1]*x + m[4]*y + m[7] + m[10]*d)/scale
        return if (u >= 0 && u < w && v >= 0 && v < h) v.toInt()*w + u.toInt() else -1
    }
}

/** A robust affine luma fit. Median slopes of well-separated pairs resist local
 * motion. A second median estimates offset, including on low-contrast skies. */
private class Exposure {
    private val bins = IntArray(1025)
    var gain = 1f
    var bias = 0
    var threshold = 0
    private fun median(n: Int): Int {
        var count = 0
        for (i in bins.indices) {
            count += bins[i]
            if (count > n/2) return i
        }
        return 0
    }
    fun adjusted(value: Int) = ((value * gain).roundToInt() + bias).coerceIn(0, 255)

    fun fit(old: IntArray, now: IntArray): Boolean {
        bins.fill(0)
        var n = 0
        for (i in old.indices step 7) {
            val j = (i + old.size/3 + 13) % old.size
            val delta = old[j] - old[i]
            if (old[i] >= 0 && old[j] >= 0 && abs(delta) >= 24) {
                bins[((now[j]-now[i])*128/delta).coerceIn(0, 384)]++
                n++
            }
        }
        gain = if (n >= 32) (median(n)/128f).coerceIn(.45f, 2.3f) else 1f
        bins.fill(0)
        n = 0
        for (i in old.indices step 5) if (old[i] >= 0) {
            bins[640 + now[i] - (gain * old[i]).roundToInt()]++
            n++
        }
        if (n < old.size/10) return false
        bias = median(n) - 640
        bins.fill(0)
        for (i in old.indices step 5) if (old[i] >= 0) bins[abs(adjusted(old[i])-now[i])]++
        val noise = median(n)
        threshold = maxOf(14, 5*noise + 4)
        return noise <= 10
    }
}

internal class ForegroundFusion(val w: Int, val h: Int) {
    private val size = w*h
    val camera = GridCamera()
    val luma = IntArray(size)
    val dense = IntArray(size)
    val raw = IntArray(size)
    val confidence = IntArray(size)
    val coverage = FloatArray(size)
    val meters = FloatArray(size)
    private val reference = IntArray(size)
    private val aligned = IntArray(size)
    private val referenceIndex = IntArray(size)
    private val changed = IntArray(size)
    private val background = GridCamera()
    private val previous = GridCamera()
    private val warp = Warp()
    private val exposure = Exposure()
    private val historyZ = FloatArray(size)
    private val historyY = IntArray(size)
    private val historyTime = LongArray(size)
    private val historyWeight = FloatArray(size)
    private val splat = IntArray(size)
    private var referenceTime = 0L
    private var last = 0L
    var motion = 0
        private set
    var rigid = 0
        private set

    fun reset() {
        referenceTime = 0
        last = 0
        historyZ.fill(0f)
        coverage.fill(0f)
        meters.fill(0f)
        motion = 0
        rigid = 0
    }

    private fun align(now: Long): Boolean {
        if (referenceTime == 0L || now - referenceTime > 12_000_000_000L) return false
        warp.set(camera, background, w, h)
        for (y in 0 until h) for (x in 0 until w) {
            val j = warp.map(x+.5f, y+.5f, w, h)
            referenceIndex[y*w+x] = j
            aligned[y*w+x] = if (j >= 0) reference[j] else -1
        }
        if (!exposure.fit(aligned, luma)) return false
        // A seed must differ even allowing a cell of residual registration error.
        // Weak boundary pixels can join a seed, but cannot start an object.
        changed.fill(0)
        var count = 0
        for (y in 1 until h-1) for (x in 1 until w-1) {
            val i = y*w+x
            if (aligned[i] < 0) continue
            val value = luma[i]
            val delta = abs(value - exposure.adjusted(aligned[i]))
            if (delta <= exposure.threshold) {
                if (delta > exposure.threshold/2) changed[i] = 1
                continue
            }
            count++
            var strong = delta > exposure.threshold + 6
            for (dy in -1..1) for (dx in -1..1) {
                val other = aligned[i+dy*w+dx]
                if (other < 0 || abs(value - exposure.adjusted(other)) < exposure.threshold) strong = false
            }
            changed[i] = if (strong) 3 else 2
        }
        return count < size*.42f
    }

    private fun coherent(i: Int): Boolean {
        if (changed[i] == 0) return false
        // Grow only from original seeds. Permit a weaker residual on the
        // inside of a contour, with tighter color and support requirements.
        val weak = changed[i] == 1
        val radius = if (weak && i%w in 2 until w-2 && i/w in 2 until h-2) 2 else 1
        var support = 0
        for (dy in -radius..radius) for (dx in -radius..radius) {
            val j = i + dy*w + dx
            if (changed[j] == 3 && abs(luma[j] - luma[i]) < (if (weak) 16 else 45)) support++
        }
        return support >= (if (weak) 5 else 3)
    }

    // Rigid candidates need two contrasting sides and a local depth discontinuity.
    // In particular a broad pane cannot bootstrap itself from a textured skyline.
    private fun bar(i: Int, step: Int, z: Int, trusted: Boolean): Boolean {
        var sides = 0
        for (direction in -1..1 step 2) {
            for (k in 1..6) {
                val j = i + step*k*direction
                if (abs(luma[j]-luma[i]) >= 16 &&
                    (dense[j] > z*1.35f || dense[j] == 0 && trusted)) {
                    sides++
                    break
                }
            }
        }
        if (sides < 2) return false
        val axis = if (step == 1) w else 1
        var support = 0
        for (k in -2..2) {
            val j = i + k*axis
            if (abs(luma[j]-luma[i]) < 24 && abs(dense[j]-z) < z*.2f + 50) support++
        }
        return support >= 3
    }

    private fun projectHistory(now: Long) {
        splat.fill(-1)
        if (last == 0L) return
        warp.set(previous, camera, w, h)
        for (i in historyZ.indices) {
            val z = historyZ[i]
            if (z <= 0f || now - historyTime[i] > 180_000_000L) continue
            val j = warp.map(i%w+.5f, i/w+.5f, w, h, z)
            if (j < 0 || splat[j] >= 0 && meters[j] <= warp.depth) continue
            meters[j] = warp.depth
            splat[j] = i
        }
    }

    private var previousGain = 1f
    private var previousBias = 0
    private val nextY = IntArray(size)
    private val nextTime = LongArray(size)
    private val nextWeight = FloatArray(size)

    fun process(now: Long, image: Boolean, freshDense: Boolean, freshRaw: Boolean) {
        if (now == last) return
        if (now < last || now-last > FRAME_TIMEOUT_NS) reset()
        val alignedOk = image && align(now)
        meters.fill(0f)
        coverage.fill(0f)
        nextTime.fill(0)
        motion = 0
        rigid = 0
        projectHistory(now)
        for (y in 1 until h-1) for (x in 1 until w-1) {
            val i = y*w+x
            val d = dense[i]
            val r = raw[i]
            val agrees = r in 100..8000 && confidence[i] >= 128 && abs(d-r) <= 80 + r*.18f
            val conflict = r > 0 && confidence[i] >= 160 && !agrees
            val previousIndex = splat[i]
            val z = meters[i]
            val oldY = if (previousIndex >= 0) historyY[previousIndex] else 0
            val expectedY = if (alignedOk) {
                ((oldY-previousBias)*exposure.gain/previousGain + exposure.bias).roundToInt().coerceIn(0,255)
            } else oldY
            val matches = previousIndex >= 0 && (!image || abs(luma[i]-expectedY) < 18)
            val visibleEdge = image && x in 6 until w-6 && y in 6 until h-6
            val supported = visibleEdge && d in 100..8000 && !conflict &&
                (freshDense || agrees && freshRaw) &&
                (bar(i, 1, d, agrees) || bar(i, w, d, agrees))
            if (alignedOk && coherent(i) && !matches) {
                // A plausible measurement supplies ordering. No depth is required for motion.
                meters[i] = when {
                    agrees -> r*.001f
                    d in 100..3000 && !conflict -> d*.001f
                    else -> 0f
                }
                coverage[i] = 1f
                motion++
            } else if (supported) {
                // Depth may first resolve a bar *after* taking the keyframe.
                // Exclude that matching reference sample on future reveals.
                if (alignedOk && aligned[i] >= 0 && changed[i] == 0) reference[referenceIndex[i]] = -1
                val range = if (agrees) r else d
                meters[i] = range * .001f
                val reliability = if (agrees) confidence[i]/255f else 0f
                val rangeWeight = ((8000-range)/5000f).coerceIn(0f, 1f)
                coverage[i] = maxOf(rangeWeight, reliability)
                nextTime[i] = now
                nextWeight[i] = coverage[i]
                rigid++
            } else if (matches &&
                !(freshRaw && confidence[i] >= 160 && r > 0 && abs(r*.001f-z) > .12f + z*.2f)
            ) {
                val age = now - historyTime[previousIndex]
                coverage[i] = historyWeight[previousIndex] * ((180_000_000L-age)/100_000_000f).coerceIn(0f,1f)
                nextTime[i] = historyTime[previousIndex]
                nextWeight[i] = historyWeight[previousIndex]
                rigid++
            } else meters[i] = 0f
            nextY[i] = if (image) luma[i] else oldY
        }
        for (i in historyZ.indices) {
            historyZ[i] = if (nextTime[i] > 0) meters[i] else 0f
            historyY[i] = nextY[i]
        }
        nextTime.copyInto(historyTime)
        nextWeight.copyInto(historyWeight)
        previous.set(camera.view, camera.projection)
        last = now
        if (alignedOk) {
            previousGain = exposure.gain
            previousBias = exposure.bias
        }
        // Freeze a clear keyframe through a hold. Never re-use a rigid bar's
        // reference pixels as exposed background after a sideways step.
        if (image && (!alignedOk || motion == 0 && now - referenceTime >= 400_000_000L)) {
            for (i in reference.indices) reference[i] = if (historyZ[i] > 0) -1 else luma[i]
            background.set(camera.view, camera.projection)
            referenceTime = now
            previousGain = 1f
            previousBias = 0
        }
    }

    /** RGBA8 = coverage, camera Y, depth in 4 cm units, raw confidence. */
    private val packed = ByteArray(size*4)
    fun pack(bytes: ByteBuffer, image: Boolean) {
        bytes.clear()
        for (i in coverage.indices) {
            packed[4*i] = (coverage[i]*255).roundToInt().toByte()
            packed[4*i+1] = if (image) luma[i].toByte() else 0
            packed[4*i+2] = (meters[i]*25).roundToInt().coerceIn(0,255).toByte()
            packed[4*i+3] = if (raw[i] > 0) confidence[i].toByte() else 0
        }
        bytes.put(packed).flip()
    }
}

/** One manually measured upright strip. Each boundary is the homogeneous
 * line through its projected point and the vertical vanishing point. */
internal class WindowBar(val point: WorldPoint, val dx: Float, val dz: Float) {
    fun project(m: FloatArray, out: FloatArray) {
        fun center(i: Int) = m[i]*point.xMeters.toFloat() + m[i+4]*point.yMeters.toFloat() +
            m[i+8]*point.zMeters.toFloat() + m[i+12]
        val x = center(0)
        val y = center(1)
        val w = center(3)
        if (w <= 0f) return
        for (i in 0..3 step 3) {
            val side = if (i == 0) 1f else -1f
            val a = x + side*(dx*m[0]+dz*m[8])
            val b = y + side*(dx*m[1]+dz*m[9])
            val c = w + side*(dx*m[3]+dz*m[11])
            if (c <= 0f) return
            val u = b*m[7]-c*m[5]
            val v = c*m[4]-a*m[7]
            val t = a*m[5]-b*m[4]
            val sign = if (u*x+v*y+t*w > 0) 1f else -1f
            out[i] = sign*u
            out[i+1] = sign*v
            out[i+2] = sign*t
        }
    }
}
