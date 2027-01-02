package com.mejdi14.kmp_ar_playground

import kotlin.math.*

enum class SlideDirection { LEFT, RIGHT }

/**
 * [SLOW_DOWN] also stands for the end of the slide, when only the survey knows how much is missing.
 * [KEEP_IN_VIEW] follows [DO_NOT_TURN] once much of the first view is out of the picture.
 */
enum class SlideState { SLIDE, SLOW_DOWN, DO_NOT_TURN, KEEP_IN_VIEW, DONE }

/** Where to slide the phone during a scan, and how much of that the survey has already used. */
data class SlideGuidance(
    val direction: SlideDirection,
    /** Accepted views on the way to a measured building, from 0 to 1. It never falls during a scan. */
    val progress: Double,
    /** Estimated from the views a scan usually needs. It never grows, and it only matters to [SlideState.SLIDE]. */
    val centimeters: Int,
    val state: SlideState,
) {
    companion object {
        val START = SlideGuidance(SlideDirection.RIGHT, 0.0, SlideGuide.CENTIMETERS, SlideState.SLIDE)
    }
}

/**
 * Turns accepted views into an instruction. Movement only picks the direction and the wording,
 * so the arrow can't fill without the survey. One guide belongs to one scan.
 */
internal class SlideGuide {
    companion object {
        /** The whole slide. The first view needs no movement, the other usual ones share it. */
        const val CENTIMETERS = 15
        /** The countdown stops here. What is left depends on the building, not on a distance. */
        private const val LAST_CENTIMETERS = 2.0
        /** How full the arrow gets before a building is confirmed, and after that until the scan moves on. */
        private const val SEARCHED = .85
        private const val CONFIRMED = .95
        /** Sideways movement that is clearly meant, in meters. */
        private const val CLEAR = .015
        /** New ground one view may cover before the views fall behind. */
        private const val GROUND_PER_VIEW = .015
        private const val LAGGING = .025
        private const val CAUGHT_UP = .012
        /** Limits how long it takes to catch up after one fast sweep. */
        private const val MOST_LAG = .035
        /** About 11 degrees away from the aim, and 7 to stop saying so. */
        private const val TURNED = .2
        private const val TURNED_BACK = .12
        /** About 20 degrees, where a third of the first view is gone, and 15. */
        private const val TURNED_FAR = .35
        private const val TURNED_LESS = .26
        /** A new state has to last this long, and the old one stays readable. */
        private const val STEADY_SECONDS = .35
        private const val HOLD_SECONDS = 1.0
        private const val CHECK_SECONDS = 1.1
    }

    private var first: WorldPoint? = null
    /** Right of the first usable view, level with the ground. */
    private var axis: PlanPoint? = null
    /** Where the phone should keep looking: at the first view, then at the first building found. */
    private var aim = 0.0
    private var found = false

    // Sideways positions along the axis.
    private var farLeft = 0.0
    private var farRight = 0.0
    /** End of the ground already covered on the side the arrow points away from. */
    private var behind = 0.0
    private var direction = SlideDirection.RIGHT

    private var views = 0
    private var lag = 0.0
    private var lagging = false
    private var turned = false
    private var turnedFar = false

    private var progress = 0.0
    private var state = SlideState.SLIDE
    private var stateAt = Double.NEGATIVE_INFINITY
    private var next = SlideState.SLIDE
    private var nextAt = Double.NEGATIVE_INFINITY
    private var checkedAt = Double.NaN

    /**
     * [done] means the scan has a confirmed wall and has stopped collecting, so nothing can take the checkmark back.
     * Null once the checkmark has been seen.
     */
    fun advance(
        camera: PlacementCamera, seconds: Double, samples: Int, hasWalls: Boolean, pendingWall: Boolean, done: Boolean,
    ): SlideGuidance? {
        if (done) {
            if (checkedAt.isNaN()) checkedAt = seconds
            return SlideGuidance(direction, 1.0, 0, SlideState.DONE).takeIf { seconds - checkedAt < CHECK_SECONDS }
        }
        follow(camera, samples, hasWalls || pendingWall)
        val moved = max(0, samples - 1).toDouble()
        val share = moved / ((if (hasWalls) SurveyProgress.FAINT_VIEWS else SurveyProgress.USUAL_VIEWS) - 1)
        progress = max(progress, share.coerceAtMost(1.0) * if (hasWalls) CONFIRMED else SEARCHED)
        val left = CENTIMETERS * (1 - moved / (SurveyProgress.USUAL_VIEWS - 1))
        settle(seconds, when {
            // Everything found so far is measured, so turning costs nothing anymore.
            hasWalls && !pendingWall -> SlideState.SLOW_DOWN
            turnedFar -> SlideState.KEEP_IN_VIEW
            turned -> SlideState.DO_NOT_TURN
            // With a building in sight or too little left to count, it never goes back to a distance.
            lagging || found || left <= LAST_CENTIMETERS -> SlideState.SLOW_DOWN
            else -> SlideState.SLIDE
        })
        return SlideGuidance(direction, progress, max(LAST_CENTIMETERS, left).roundToInt(), state)
    }

    private fun follow(camera: PlacementCamera, samples: Int, building: Boolean) {
        val start = first ?: camera.origin.also { first = it }
        // Only the direction of view matters, so rotating the display changes nothing.
        val m = camera.directionToPixels()
        val level = hypot(m[6], m[8])
        // Straight up or down has no heading.
        if (level > .2) {
            val heading = atan2(m[6], -m[8])
            if (axis == null) {
                axis = PlanPoint(-m[8] / level, m[6] / level)
                aim = heading
            }
            // The building may not be where the scan started. Nobody should turn away from it again.
            if (building && !found) aim = heading
            // A turn adds up over the whole slide, so it is not measured from the last few centimeters.
            val turn = abs(atan2(sin(heading - aim), cos(heading - aim)))
            turned = turn > if (turned) TURNED_BACK else TURNED
            turnedFar = turn > if (turnedFar) TURNED_LESS else TURNED_FAR
        }
        if (building) found = true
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
    }

    private fun settle(seconds: Double, wanted: SlideState) {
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
