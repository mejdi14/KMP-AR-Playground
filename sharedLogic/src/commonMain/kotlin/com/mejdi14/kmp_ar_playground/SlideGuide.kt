package com.mejdi14.kmp_ar_playground

import kotlin.math.*

enum class SlideDirection { LEFT, RIGHT }

enum class SlideState { SLIDE, SLOW_DOWN, DO_NOT_TURN, DONE }

/** Where to slide the phone during a scan, and how much of that the survey has already used. */
data class SlideGuidance(
    val direction: SlideDirection,
    /** Accepted views on the way to the target, from 0 to 1. It never falls during a scan. */
    val progress: Double,
    /** Estimated from the views still needed. */
    val centimeters: Int,
    val state: SlideState,
) {
    companion object {
        val START = SlideGuidance(SlideDirection.RIGHT, 0.0, 10, SlideState.SLIDE)
    }
}

/**
 * Turns accepted views into an instruction. Movement only picks the direction and the wording,
 * so the arrow can't fill without the survey. One guide belongs to one scan.
 */
internal class SlideGuide {
    private companion object {
        /** Sideways movement that is clearly meant, in meters. */
        const val CLEAR = .015
        /** New ground one view may cover before the views fall behind. */
        const val GROUND_PER_VIEW = .015
        const val LAGGING = .025
        const val CAUGHT_UP = .012
        /** Limits how long it takes to catch up after one fast sweep. */
        const val MOST_LAG = .035
        /** About 11 degrees, and 7 to stop saying so. */
        const val TURNED = .2
        const val TURNED_BACK = .12
        /** A new state has to last this long, and the old one stays readable. */
        const val STEADY_SECONDS = .35
        const val HOLD_SECONDS = 1.0
        const val CHECK_SECONDS = 1.1
        /** The first view needs no movement. The others share the ten centimeters. */
        const val CENTIMETERS_PER_VIEW = 10.0 / (SurveyProgress.FAINT_VIEWS - 1)
    }

    private var first: WorldPoint? = null
    /** Right of the first usable view, level with the ground. */
    private var axis: PlanPoint? = null
    private var heading = 0.0

    // Sideways positions along the axis.
    private var farLeft = 0.0
    private var farRight = 0.0
    /** End of the ground already covered on the side the arrow points away from. */
    private var behind = 0.0
    private var direction = SlideDirection.RIGHT

    private var views = 0
    private var lag = 0.0
    private var lagging = false
    private var steadyTravel = 0.0
    private var steadyHeading = Double.NaN
    private var turning = false

    private var progress = 0.0
    private var state = SlideState.SLIDE
    private var stateAt = Double.NEGATIVE_INFINITY
    private var next = SlideState.SLIDE
    private var nextAt = Double.NEGATIVE_INFINITY
    private var checkedAt = Double.NaN

    /** Null once the survey needs no more movement and the checkmark has been seen. */
    fun advance(camera: PlacementCamera, seconds: Double, samples: Int, pendingWall: Boolean): SlideGuidance? {
        follow(camera, samples)
        val seen = max(1, samples)
        // Walls are searched for at every even view, and a pending one has to turn up in the next search.
        val needed = max(SurveyProgress.FAINT_VIEWS - seen, if (pendingWall) 2 - samples % 2 else 0)
        progress = max(progress, (seen - 1.0) / (seen - 1 + needed))
        if (needed == 0 && checkedAt.isNaN()) checkedAt = seconds
        if (seconds - checkedAt < CHECK_SECONDS) return SlideGuidance(direction, 1.0, 0, SlideState.DONE)
        if (needed == 0) return null
        checkedAt = Double.NaN
        settle(seconds)
        return SlideGuidance(direction, progress, max(1, (needed * CENTIMETERS_PER_VIEW).roundToInt()), state)
    }

    private fun follow(camera: PlacementCamera, samples: Int) {
        val start = first ?: camera.origin.also { first = it }
        // Only the direction of view matters, so rotating the display changes nothing.
        val m = camera.directionToPixels()
        val level = hypot(m[6], m[8])
        // Straight up or down has no heading.
        if (level > .2) {
            heading = atan2(m[6], -m[8])
            if (axis == null) axis = PlanPoint(-m[8] / level, m[6] / level)
            if (steadyHeading.isNaN()) steadyHeading = heading
        }
        val right = axis ?: return
        val travel = (camera.origin.xMeters - start.xMeters) * right.x + (camera.origin.zMeters - start.zMeters) * right.z

        val covered = farRight - farLeft
        farLeft = min(farLeft, travel)
        farRight = max(farRight, travel)
        // Only new ground beyond everything covered on the other side turns the arrow around.
        // Anything less would ask for the same path again.
        if (direction == SlideDirection.RIGHT && travel < behind - CLEAR) {
            direction = SlideDirection.LEFT
            behind = farRight
        } else if (direction == SlideDirection.LEFT && travel > behind + CLEAR) {
            direction = SlideDirection.RIGHT
            behind = farLeft
        }

        val grown = farRight - farLeft - covered
        lag = (lag + grown - (samples - views) * GROUND_PER_VIEW).coerceIn(0.0, MOST_LAG)
        views = samples
        lagging = lag > if (lagging) CAUGHT_UP else LAGGING

        if (abs(travel - steadyTravel) >= CLEAR) {
            steadyTravel = travel
            steadyHeading = heading
        }
        val turn = heading - steadyHeading
        turning = abs(atan2(sin(turn), cos(turn))) > if (turning) TURNED_BACK else TURNED
    }

    private fun settle(seconds: Double) {
        val wanted = when {
            turning -> SlideState.DO_NOT_TURN
            lagging -> SlideState.SLOW_DOWN
            else -> SlideState.SLIDE
        }
        if (wanted != next) {
            next = wanted
            nextAt = seconds
        }
        if (next != state && seconds - nextAt >= STEADY_SECONDS && seconds - stateAt >= HOLD_SECONDS) {
            state = next
            stateAt = seconds
        }
    }
}
