package com.mejdi14.kmp_ar_playground

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * One mutable sample per renderer. Call [update] on the render thread with monotonic seconds.
 * Angles are in radians from the original placement basis. Positive yaw looks toward +X,
 * positive pitch toward +Y and positive roll lifts the right eye. No camera pose enters here.
 */
class CharacterAnimation(seed: Int) {
    private class Pose(val time: Double, val yaw: Double, val pitch: Double, val roll: Double)

    // Choose the places to look once. Seeking over a beat or dropping frames cannot change them.
    private val poses = with(Random(seed)) {
        val left = nextDouble(-0.64, -0.46)
        val high = nextDouble(0.20, 0.30)
        val far = nextDouble(1.33, 1.40)
        val curious = nextDouble(-0.98, -0.76)
        val home = 0.32
        arrayOf(
            Pose(0.00, home, 0.090, 0.035),
            Pose(0.98, home, 0.090, 0.035),
            Pose(1.13, home + 0.045, 0.067, 0.055), // dip before the dart
            Pose(1.39, left - 0.04, high, -0.095),
            Pose(1.54, left, high, -0.080),
            Pose(2.12, left, high, -0.080),
            Pose(2.24, left + 0.13, high - 0.04, -0.064),
            Pose(2.64, left + 0.13, high - 0.04, -0.064),
            Pose(2.98, 0.00, 0.085, 0.000),
            Pose(3.43, 0.00, 0.133, 0.000),
            Pose(3.92, 0.00, 0.085, 0.000),
            Pose(4.44, 0.00, 0.085, 0.000),
            Pose(4.60, -0.06, 0.070, -0.031),
            Pose(4.92, 0.64, 0.175, 0.123),
            Pose(5.52, 0.64, 0.175, 0.123),
            Pose(5.70, 0.55, 0.130, 0.086),
            Pose(6.23, far, 0.105, 0.014),
            Pose(6.92, far, 0.105, 0.014),
            Pose(7.21, far - 0.14, 0.205, 0.055),
            Pose(7.51, far - 0.14, 0.205, 0.055),
            Pose(8.13, -0.08, 0.080, -0.028),
            Pose(8.36, 0.00, 0.085, 0.000),
            Pose(8.96, 0.00, 0.085, 0.000),
            Pose(9.42, curious, 0.156, -0.142),
            Pose(9.98, curious, 0.156, -0.142),
            Pose(10.13, curious + 0.17, high, -0.107),
            Pose(10.64, curious + 0.17, high, -0.107),
            Pose(11.25, home + 0.03, 0.097, 0.047),
            Pose(11.46, home, 0.090, 0.035),
            Pose(12.00, home, 0.090, 0.035),
        )
    }

    var elapsedSeconds = 0.0
        private set
    var emission = 0f
        private set
    var yaw = 0f
        private set
    var pitch = 0f
        private set
    var roll = 0f
        private set
    var leftOpen = 0f
        private set
    var rightOpen = 0f
        private set
    var arch = 0f
        private set

    private var paused = false
    private var lastTimestamp = Double.NaN

    init {
        sample()
    }

    fun restart() {
        paused = false
        lastTimestamp = Double.NaN
        elapsedSeconds = 0.0
        sample()
    }

    /** Freeze at the last displayed sample, without requiring the OS clock to stop. */
    fun pause() {
        paused = true
    }

    fun resume() {
        if (paused) lastTimestamp = Double.NaN
        paused = false
    }

    fun update(timestampSeconds: Double) {
        if (paused || !timestampSeconds.isFinite() || timestampSeconds < 0.0) return
        if (lastTimestamp.isNaN()) {
            lastTimestamp = timestampSeconds
            return
        }
        if (timestampSeconds <= lastTimestamp) return
        elapsedSeconds += timestampSeconds - lastTimestamp
        lastTimestamp = timestampSeconds
        sample()
    }

    private fun sample() {
        // Only wake once. The periodic track returns to a fully awake hold at the seam.
        emission = ease(elapsedSeconds, 0.0, 0.48).toFloat()
        val t = elapsedSeconds % poses.last().time
        var i = 1
        while (poses[i].time < t) i++
        val a = poses[i - 1]
        val b = poses[i]
        val f = ease(t, a.time, b.time)
        yaw = (a.yaw + (b.yaw - a.yaw) * f).toFloat()
        pitch = (a.pitch + (b.pitch - a.pitch) * f + 0.009 * sin(t * PI / 2)).toFloat()
        roll = (a.roll + (b.roll - a.roll) * f).toFloat()

        val happy = ease(t, 3.04, 3.30) - ease(t, 3.68, 3.97)
        val squint = ease(t, 4.77, 5.06) - ease(t, 5.52, 5.91)
        arch = happy.toFloat()
        leftOpen = (ease(elapsedSeconds, 0.09, 0.39) * (1 - 0.72 * squint - happy) *
            (1 - blink(t, 1.46) - blink(t, 8.79) - blink(t, 10.71))).toFloat()
        rightOpen = (ease(elapsedSeconds, 0.13, 0.45) * (1 - 0.61 * squint - happy) *
            (1 - blink(t, 1.49) - blink(t, 8.76) - blink(t, 10.75))).toFloat()
    }

    private fun blink(t: Double, start: Double) =
        ease(t, start, start + 0.07) - ease(t, start + 0.11, start + 0.25)

    private fun ease(t: Double, start: Double, end: Double): Double {
        val f = ((t - start) / (end - start)).coerceIn(0.0, 1.0)
        return f * f * (3 - 2 * f)
    }
}
