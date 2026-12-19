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

    // The visor arrives while centered, follows the gaze, then winds up before the spin.
    private val visorPoses = arrayOf(
        Pose(8.96, 0.00, 0.085, 0.00),
        Pose(9.46, 0.00, 0.014, 0.00),
        Pose(10.21, 0.00, 0.14, 0.00),
        Pose(10.62, 0.00, 0.08, 0.00),
        Pose(11.25, 0.00, 0.08, 0.00),
        Pose(11.53, -0.10, 0.05, -0.06),
        Pose(12.27, 0.96, 0.18, 0.17),
        Pose(12.59, 0.84, 0.14, 0.13),
        Pose(13.40, 0.84, 0.14, 0.13),
        Pose(13.80, 0.66, 0.20, 0.06),
        Pose(14.60, 0.66, 0.20, 0.06),
        Pose(15.60, -0.23, 0.09, -0.04),
        Pose(16.00, -0.16, 0.09, -0.02),
        Pose(16.77, -0.16, 0.09, -0.02),
        Pose(17.27, 0.07, 0.04, 0.03),
        Pose(18.86, -1.61, 0.19, -0.23),
        Pose(19.34, -1.49, 0.16, -0.17),
        Pose(19.92, -1.49, 0.16, -0.17),
        Pose(20.37, -1.10, 0.24, -0.10),
        Pose(21.10, -1.10, 0.24, -0.10),
        Pose(22.28, 0.42, 0.12, 0.18),
        Pose(22.73, 0.29, 0.09, 0.12),
        Pose(23.62, 0.29, 0.09, 0.12),
        Pose(24.67, -0.42, 0.13, -0.19),
        Pose(25.50, -0.42, 0.13, -0.19),
        Pose(26.00, -0.61, 0.12, -0.11),
        Pose(26.74, -0.61, 0.07, 0.00),
    )

    var style = NightSphereStyle.BLUE_CHARACTER
        set(value) {
            if (value == field) return
            field = value
            restart()
        }
    var reducedMotion = false
        set(value) {
            if (value == field) return
            field = value
            sample()
        }

    // Scalar cues keep frame sampling allocation-free. The palette is linear RGB
    // for both the display and the projected spill, even during transitions.
    var eyeOpacity = 1f
        private set
    var visor = 0f
        private set
    var streaks = 0f
        private set
    var forms = 0f
        private set
    var spinRadians = 0f
        private set
    var driftSeconds = 0f
        private set
    var monochrome = 0f
        private set
    var red = 0f
        private set
    var green = 0f
        private set
    var blue = 0f
        private set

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
        val show = style == NightSphereStyle.LIGHT_SHOW
        val time = if (show) elapsedSeconds % 60.0 else elapsedSeconds
        emission = (ease(time, 0.0, 0.48) * (if (show) 1 - ease(time, 58.55, 59.95) else 1.0)).toFloat()
        sampleLights(if (show) time else 0.0)

        // Join the opening on a hold. Return on a front-facing hold for a final smile.
        val helmet = show && time >= 8.96 && time < 40.0
        val track = if (helmet) visorPoses else poses
        val t = when {
            helmet -> time.coerceAtMost(track.last().time)
            show && time >= 40 -> (time - 53.0).coerceIn(2.98, 4.44)
            else -> time % poses.last().time
        }
        var i = 1
        while (track[i].time < t) i++
        val a = track[i - 1]
        val b = track[i]
        val f = ease(t, a.time, b.time)
        yaw = (a.yaw + (b.yaw - a.yaw) * f).toFloat()
        pitch = (a.pitch + (b.pitch - a.pitch) * f + 0.009 * sin(t * PI / 2)).toFloat()
        roll = (a.roll + (b.roll - a.roll) * f).toFloat()

        val happy = ease(t, 3.04, 3.30) - ease(t, 3.68, 3.97) +
            ease(t, 15.58, 15.93) - ease(t, 16.56, 16.89)
        val squint = ease(t, 4.77, 5.06) - ease(t, 5.52, 5.91) +
            ease(t, 12.96, 13.42) - ease(t, 14.28, 14.66) +
            ease(t, 24.27, 24.74) - ease(t, 25.71, 26.11)
        arch = happy.toFloat()
        leftOpen = (ease(time, 0.09, 0.39) * (1 - 0.72 * squint - happy) *
            (1 - blink(t, 1.46) - blink(t, 8.79) - blink(t, 10.71) - blink(t, 20.48) - blink(t, 23.00))).toFloat()
        rightOpen = (ease(time, 0.13, 0.45) * (1 - 0.61 * squint - happy) *
            (1 - blink(t, 1.49) - blink(t, 8.76) - blink(t, 10.75) - blink(t, 20.51) - blink(t, 23.03))).toFloat()
        if (reducedMotion) {
            yaw *= 0.09f
            pitch = 0.08f
            roll = 0f
        } else if (helmet) {
            yaw += spinRadians
        }
    }

    private fun sampleLights(t: Double) {
        eyeOpacity = (1 - ease(t, 30.2, 31.0) + ease(t, 54.45, 55.1)).toFloat()
        visor = (ease(t, 9.0, 10.15) - ease(t, 30.2, 31.0)).toFloat()
        // Once fully streaked the longitudinal speed keeps rising but is bounded
        // to keep large details readable even at 24 Hz. No spin under Reduce Motion.
        val run = (t - 26.0).coerceIn(0.0, 4.2)
        spinRadians = if (reducedMotion) 0f else (3.4 * run * run / (1 + 0.39 * run)).toFloat()
        streaks = if (reducedMotion) 0f else
            (ease(t, 26.36, 27.06) - ease(t, 30.2, 31.0)).toFloat()
        forms = (ease(t, if (reducedMotion) 27.1 else 28.9, 30.18) - ease(t, 53.0, 55.0)).toFloat()
        driftSeconds = if (reducedMotion) 4f else (t - 30.0).toFloat()

        val cyan = ease(t, 32.12, 33.83) - ease(t, 36.31, 37.93)
        val violet = ease(t, 36.31, 37.93) - ease(t, 40.27, 42.07)
        val amber = ease(t, 40.27, 42.07) - ease(t, 45.92, 48.14)
        monochrome = (cyan + violet + amber).toFloat()
        val mixed = (ease(t, 26.5, 28.2) - ease(t, 53.0, 55.0)).toFloat() - monochrome
        val base = DisplayPalette.BLUE
        val purple = DisplayPalette.VIOLET
        val orange = DisplayPalette.AMBER
        val face = 1f - mixed - monochrome
        red = base.red * face + 0.42f * mixed + 0.012f * cyan.toFloat() +
            purple.red * violet.toFloat() + orange.red * amber.toFloat()
        green = base.green * face + 0.16f * mixed + 0.55f * cyan.toFloat() +
            purple.green * violet.toFloat() + orange.green * amber.toFloat()
        blue = base.blue * face + 0.84f * mixed + cyan.toFloat() +
            purple.blue * violet.toFloat() + orange.blue * amber.toFloat()
    }

    private fun blink(t: Double, start: Double) =
        ease(t, start, start + 0.07) - ease(t, start + 0.11, start + 0.25)

    private fun ease(t: Double, start: Double, end: Double): Double {
        val f = ((t - start) / (end - start)).coerceIn(0.0, 1.0)
        return f * f * (3 - 2 * f)
    }
}
