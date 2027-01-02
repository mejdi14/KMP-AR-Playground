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
            Pose(0.88, home, 0.090, 0.035),
            Pose(1.075, home + 0.052, 0.067, 0.055), // dip before the dart
            Pose(1.445, left - 0.02, high, -0.090),
            Pose(1.56, left, high, -0.080),
            Pose(2.12, left, high, -0.080),
            Pose(2.27, left + 0.14, high - 0.04, -0.064),
            Pose(2.58, left + 0.14, high - 0.04, -0.064),
            Pose(2.98, 0.00, 0.085, 0.000),
            Pose(3.43, 0.00, 0.133, 0.000),
            Pose(3.92, 0.00, 0.085, 0.000),
            Pose(4.36, 0.00, 0.085, 0.000),
            Pose(4.55, -0.06, 0.070, -0.031),
            Pose(4.97, 0.64, 0.175, 0.123),
            Pose(5.52, 0.64, 0.175, 0.123),
            Pose(5.74, 0.55, 0.130, 0.086),
            Pose(6.33, far, 0.105, 0.014),
            Pose(6.92, far, 0.105, 0.014),
            Pose(7.21, far - 0.14, 0.205, 0.055),
            Pose(7.43, far - 0.14, 0.205, 0.055),
            Pose(8.23, -0.08, 0.080, -0.028),
            Pose(8.48, 0.00, 0.085, 0.000),
            Pose(8.96, 0.00, 0.085, 0.000),
            Pose(9.50, curious, 0.156, -0.142),
            Pose(9.91, curious, 0.156, -0.142),
            Pose(10.15, curious + 0.17, high, -0.107),
            Pose(10.58, curious + 0.17, high, -0.107),
            Pose(11.27, home + 0.03, 0.097, 0.047),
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
        Pose(30.82, -0.61, 0.07, 0.00),
        Pose(32.50, 0.00, 0.085, 0.00), // center behind the forms
        Pose(55.98, 0.00, 0.085, 0.00),
        Pose(56.43, 0.00, 0.133, 0.00),
        Pose(56.92, 0.00, 0.085, 0.00),
        Pose(60.00, 0.00, 0.085, 0.00),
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
    var effectPhase = 0f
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
    // Signed radians per second for a synthetic shutter. Never estimate from the
    // previous frame, which may have been dropped, delayed or paused.
    private var angularRate = 0f
    val yawVelocity: Float get() = if (paused || reducedMotion) 0f else angularRate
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
        val time = if (show) elapsedSeconds % style.loopSeconds else elapsedSeconds
        emission = (ease(time, 0.0, 0.48) * (if (show) 1 - ease(time, 58.55, 59.95) else 1.0)).toFloat()
        if (style.effectId != 0) {
            sampleArtwork(if (reducedMotion) 0.0 else elapsedSeconds % style.loopSeconds)
            return
        }
        effectPhase = 0f
        sampleLights(if (show) time else 0.0)

        // Join on a hold. Keep one continuous phase through the returning smile.
        val track = if (show && time >= visorPoses.first().time) visorPoses else poses
        val t = if (show) time else time % poses.last().time
        val i = segment(track, t)
        val a = track[i - 1]
        val b = track[i]
        val f = ease(t, a.time, b.time)
        yaw = (a.yaw + (b.yaw - a.yaw) * f).toFloat()
        angularRate = ((b.yaw - a.yaw) * easeRate(t, a.time, b.time)).toFloat()
        sampleSpin(if (show) time else 0.0)
        pitch = (a.pitch + (b.pitch - a.pitch) * f + 0.009 * sin(t * PI / 2)).toFloat()
        // Let the tilt follow the gaze by about one frame at 24 Hz, including
        // across a key boundary. Both ends of the loop are stationary holds.
        val follow = t - 0.045
        val j = segment(track, follow)
        val from = track[j - 1]
        val to = track[j]
        roll = (from.roll + (to.roll - from.roll) * ease(follow, from.time, to.time)).toFloat()

        val happy = ease(t, 3.04, 3.30) - ease(t, 3.68, 3.97) +
            ease(t, 15.58, 15.93) - ease(t, 16.56, 16.89) +
            ease(t, 56.04, 56.30) - ease(t, 56.68, 56.97)
        val squint = ease(t, 4.77, 5.06) - ease(t, 5.52, 5.91) +
            ease(t, 12.96, 13.42) - ease(t, 14.28, 14.66) +
            ease(t, 24.27, 24.74) - ease(t, 25.71, 26.11)
        arch = happy.toFloat()
        leftOpen = (ease(time, 0.09, 0.39) * (1 - 0.72 * squint - happy) *
            (1 - blink(t, 1.53) - blink(t, 8.86) - blink(t, 10.78) - blink(t, 20.55) - blink(t, 23.07))).toFloat()
        rightOpen = (ease(time, 0.13, 0.45) * (1 - 0.61 * squint - happy) *
            (1 - blink(t, 1.56) - blink(t, 8.83) - blink(t, 10.82) - blink(t, 20.58) - blink(t, 23.10))).toFloat()
        if (reducedMotion) {
            yaw *= 0.09f
            pitch = 0.08f
            roll = 0f
        }
    }

    // The full-surface pieces use a single periodic angle, independent of the
    // opening fade. Spill and the plinth follow the artwork even when paused.
    private fun sampleArtwork(t: Double) {
        val phase = 2 * PI * t / style.loopSeconds
        effectPhase = phase.toFloat()
        eyeOpacity = 0f
        visor = 0f
        streaks = 0f
        forms = 0f
        monochrome = 0f
        driftSeconds = 0f
        spinRadians = 0f
        yaw = 0f
        angularRate = 0f
        pitch = 0f
        roll = 0f
        arch = 0f
        leftOpen = 1f
        rightOpen = 1f

        val wave = sin(phase).toFloat()
        when (style) {
            NightSphereStyle.AURORA -> spill(0.06f, 0.41f + 0.13f * wave, 0.46f - 0.10f * wave)
            NightSphereStyle.SOLAR_FLARE -> spill(0.94f, 0.23f + 0.08f * wave, 0.022f)
            NightSphereStyle.NEON_TUNNEL -> spill(0.30f + 0.15f * wave, 0.18f - 0.09f * wave, 0.79f)
            NightSphereStyle.PRISM_BLOOM -> spill(0.65f, 0.19f + 0.07f * wave, 0.49f - 0.19f * wave)
            NightSphereStyle.SUNSET_FOX -> {
                val peek = ease(t, 1.12, 1.65) - ease(t, 2.73, 3.48)
                val turn = ease(t, 4.12, 4.89) - ease(t, 6.35, 7.24)
                val laugh = ease(t, 8.04, 8.52) - ease(t, 9.54, 10.1)
                yaw = (0.46 * peek - 0.53 * turn + 0.045 * wave).toFloat()
                pitch = (0.22 + 0.11 * peek + 0.07 * turn + 0.04 * laugh + 0.018 * sin(phase * 3)).toFloat()
                roll = (0.13 * peek - 0.15 * turn + 0.065 * laugh).toFloat()
                leftOpen = (1 - blink(t, 2.67) - blink(t, 5.48) - laugh).toFloat()
                rightOpen = (1 - blink(t, 2.70) - laugh).toFloat()
                arch = laugh.toFloat()
                spill(0.91f, 0.33f + 0.04f * wave, 0.053f)
            }
            NightSphereStyle.COLOR_FALLS -> spill(0.66f, 0.21f - 0.11f * wave, 0.54f + 0.22f * wave)
            NightSphereStyle.GOLDEN_TIDE -> spill(0.68f + 0.13f * wave, 0.34f + 0.08f * wave, 0.064f)
            NightSphereStyle.LIQUID_BALLET -> spill(0.53f + 0.23f * wave, 0.26f, 0.6f - 0.23f * wave)
            NightSphereStyle.SILK_CURRENT -> spill(0.45f + 0.25f * wave, 0.26f - 0.1f * wave, 0.64f)
            NightSphereStyle.SIGNAL_GLOBE -> spill(0.025f, 0.55f + 0.12f * wave, 0.38f)
            NightSphereStyle.MOON -> spill(0.38f + 0.1f * wave, 0.41f + 0.1f * wave, 0.53f + 0.09f * wave)
            NightSphereStyle.EARTH -> spill(0.14f, 0.32f + 0.07f * wave, 0.63f)
            NightSphereStyle.AQUARIUM -> spill(0.045f, 0.34f + 0.08f * wave, 0.71f)
            NightSphereStyle.BASKETBALL -> spill(0.76f, 0.149f + 0.018f * wave, 0.025f)
            NightSphereStyle.PLUM_MONSTER -> {
                // Yawn, search the skyline, wink, then laugh. A negative arch opens the yawn.
                val yawn = ease(t, 1.1, 1.9) - ease(t, 2.8, 3.5)
                val left = ease(t, 3.9, 4.5) - ease(t, 6.1, 6.9)
                val right = ease(t, 6.1, 6.9) - ease(t, 8.6, 9.3)
                val curious = ease(t, 7.2, 7.7) - ease(t, 8.5, 9.1)
                val grin = ease(t, 10.5, 11.0) - ease(t, 13.5, 14.2)
                val laugh = ease(t, 11.6, 11.9) - ease(t, 12.9, 13.2)
                yaw = (0.52 * right - 0.48 * left + 0.03 * wave).toFloat()
                pitch = (0.20 + 0.12 * yawn + 0.05 * curious +
                    laugh * (0.05 + 0.035 * sin(phase * 32)) + 0.012 * sin(phase * 4)).toFloat()
                roll = (0.17 * curious - 0.09 * grin + 0.02 * wave).toFloat()
                val lids = 1 - 0.88 * yawn - laugh
                leftOpen = (lids - blink(t, 4.2) - blink(t, 6.5) - blink(t, 14.9)).toFloat()
                rightOpen = (lids - blink(t, 4.23) - blink(t, 6.5) - blink(t, 10.1) - blink(t, 14.93)).toFloat()
                arch = (grin - yawn).toFloat()
                spill(0.36f + 0.05f * wave, 0.13f, 0.66f)
            }
            NightSphereStyle.COSMIC_EYE, NightSphereStyle.GIANT_EYE -> {
                // Look left, scan across the skyline, then glance up and settle.
                yaw = (-0.48 * ease(t, 1.1, 1.62) + 0.93 * ease(t, 3.18, 3.92) -
                    0.45 * ease(t, 6.05, 6.72)).toFloat()
                angularRate = (-0.48 * easeRate(t, 1.1, 1.62) + 0.93 * easeRate(t, 3.18, 3.92) -
                    0.45 * easeRate(t, 6.05, 6.72)).toFloat()
                pitch = (0.18 + 0.22 * (ease(t, 6.05, 6.72) - ease(t, 7.7, 8.19))).toFloat()
                leftOpen = (1 - blink(t, 2.85) - blink(t, 8.7)).toFloat()
                rightOpen = leftOpen
                if (style == NightSphereStyle.GIANT_EYE) {
                    spill(0.25f + 0.31f * leftOpen, 0.12f + 0.51f * leftOpen, 0.12f + 0.54f * leftOpen)
                } else {
                    spill(0.21f + 0.25f * leftOpen, 0.08f + 0.55f * leftOpen, 0.52f + 0.32f * leftOpen)
                }
            }
            else -> error("Missing display artwork for $style")
        }
    }

    private fun spill(r: Float, g: Float, b: Float) {
        red = r
        green = g
        blue = b
    }

    // Four turns. Brake under the forms, keeping yaw unwrapped until blackout.
    private fun sampleSpin(t: Double) {
        val start = 26.0
        val brake = 30.18
        if (reducedMotion || t <= start) {
            spinRadians = 0f
            return
        }
        val rise = 1.8
        val fall = 0.64
        val speed = 8 * PI / (brake - start + (fall - rise) / 2)
        spinRadians = (speed * (rampArea(t - start, rise) - rampArea(t - brake, fall))).toFloat()
        yaw += spinRadians
        angularRate += (speed * (ramp((t - start) / rise) - ramp((t - brake) / fall))).toFloat()
    }

    private fun sampleLights(t: Double) {
        eyeOpacity = (1 - ease(t, 30.2, 31.0) + ease(t, 54.45, 55.1)).toFloat()
        visor = (ease(t, 9.0, 10.15) - ease(t, 30.2, 31.0)).toFloat()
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

    private fun segment(track: Array<Pose>, t: Double): Int {
        var i = 1
        while (track[i].time < t) i++
        return i
    }

    private fun blink(t: Double, closed: Double) =
        ease(t, closed - 0.11, closed) - ease(t, closed + 0.045, closed + 0.235)

    private fun ramp(x: Double): Double {
        val f = x.coerceIn(0.0, 1.0)
        return f * f * (3 - 2 * f)
    }

    // Integral of the smoothstep velocity ramp, including constant speed after it.
    private fun rampArea(t: Double, duration: Double): Double {
        if (t <= 0.0) return 0.0
        if (t >= duration) return t - 0.5 * duration
        val f = t / duration
        return t * f * f * (1 - 0.5 * f)
    }

    // Three equal parts of acceleration, cruise and braking. Zero velocity and
    // acceleration at each hold, with the same peak speed as cubic smoothstep.
    private fun ease(t: Double, start: Double, end: Double): Double {
        val f = (t - start) / (end - start)
        return if (f < 0.5) 1.5 * rampArea(f, 1.0 / 3.0) else 1 - 1.5 * rampArea(1 - f, 1.0 / 3.0)
    }

    private fun easeRate(t: Double, start: Double, end: Double): Double {
        val f = (t - start) / (end - start)
        return 1.5 * ramp(3 * minOf(f, 1 - f)) / (end - start)
    }
}
