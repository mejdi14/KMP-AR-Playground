package com.mejdi14.kmp_ar_playground

import kotlin.math.*

/** Room between whatever is placed and the measured buildings. Widths and distances are in meters on the ground. */
internal object BuildingGap {
    /** The gap is this share of the width, and never less than [LEAST]. */
    private const val SHARE = .25
    private const val LEAST = 5.0
    /** One wall says nothing about a building's depth. None is taken to be thinner than this. */
    private const val DEPTH = 10.0

    /** How far from a building the middle has to be. */
    fun needed(width: Double) = width / 2 + max(SHARE * width, LEAST)

    /** The widest that keeps its gap with its middle this far from a building. Negative without room for anything. */
    fun widest(clearance: Double) = min(clearance / (.5 + SHARE), 2 * (clearance - LEAST))

    /** The closest point of the ground a building stands on, or [p] itself inside. In front of a wall that is on the wall. */
    fun nearest(w: SurveyedWall, p: PlanPoint): PlanPoint {
        val along = direction(w)
        val back = back(w)
        val x = p.x - w.left.x
        val z = p.z - w.left.z
        val a = (x * along.x + z * along.z).coerceIn(0.0, w.width)
        val b = (x * back.x + z * back.z).coerceIn(0.0, DEPTH)
        return PlanPoint(w.left.x + a * along.x + b * back.x, w.left.z + a * along.z + b * back.z)
    }

    /** Whether the line of sight to this ground point ends on a building's front or roof instead. */
    fun covers(w: SurveyedWall, p: PlanPoint, eye: Double): Boolean {
        if (!w.hides(p)) return false
        val down = 1 - w.height / eye
        if (down <= 0) return true
        // Where that line comes down to the height of the roof.
        val roof = PlanPoint(p.x * down, p.z * down)
        val back = back(w)
        return !w.hides(roof) || (roof.x - w.left.x) * back.x + (roof.z - w.left.z) * back.z < DEPTH
    }

    /** Away from the nearest buildings in turn until the middle has [needed] meters. Between two of them that may fail. */
    fun clear(p: PlanPoint, m: Measurements, needed: Double): PlanPoint {
        var at = p
        repeat(12) {
            val w = m.walls.minBy { nearest(it, at).to(at) }
            val edge = nearest(w, at)
            val distance = edge.to(at)
            if (distance >= needed) return at
            val reach = needed + .01
            at = if (distance > .01) edge.mix(at, reach / distance) else {
                // Inside, or right at the wall. The viewer's side is the open one.
                val front = w.nearest(at)
                val back = back(w)
                PlanPoint(front.x - reach * back.x, front.z - reach * back.z)
            }
        }
        return at
    }

    private fun direction(w: SurveyedWall) = PlanPoint((w.right.x - w.left.x) / w.width, (w.right.z - w.left.z) / w.width)

    /** Level, at right angles to the wall and away from the viewer, who only sees the front. */
    private fun back(w: SurveyedWall): PlanPoint {
        val along = direction(w)
        val side = if (along.z * w.left.x - along.x * w.left.z < 0) -1 else 1
        return PlanPoint(side * along.z, -side * along.x)
    }
}
