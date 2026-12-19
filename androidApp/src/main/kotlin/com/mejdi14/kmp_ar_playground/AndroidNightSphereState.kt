package com.mejdi14.kmp_ar_playground

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class AndroidExperienceSnapshot(
    val mode: InteractionMode,
    val tracking: TrackingStatus,
    val placement: SpherePlacement?,
    val style: NightSphereStyle,
    val settings: NightSphereSettings,
)

internal data class AndroidAimPoint(val x: Float, val y: Float)

/** Compose and the render thread share one serialized local world. */
internal class AndroidNightSphereState {
    private val lock = Any()
    private val experience = NightSphereExperience()
    private var aimPoint: AndroidAimPoint? = null
    private val mutableSnapshot = MutableStateFlow(experience.snapshot())
    val snapshot = mutableSnapshot.asStateFlow()

    fun <T> update(action: NightSphereExperience.() -> T): T = synchronized(lock) {
        val result = experience.action()
        if (experience.mode != InteractionMode.AIMING) aimPoint = null
        publish()
        result
    }

    fun aimAt(x: Float, y: Float) = synchronized(lock) {
        if (experience.mode == InteractionMode.AIMING && x in 0f..1f && y in 0f..1f) {
            aimPoint = AndroidAimPoint(x, y)
        }
    }

    /** Consume at most one tap against a fresh frame, within the shared world lock. */
    fun placeFromFrame(placementAt: (AndroidAimPoint) -> SpherePlacement?) = synchronized(lock) {
        val point = aimPoint ?: return@synchronized
        aimPoint = null
        if (experience.mode == InteractionMode.AIMING) {
            placementAt(point)?.let(experience::place)
            publish()
        }
    }

    fun resetWorld() = update {
        beginReset()
        finishReset()
    }

    private fun publish() {
        val previous = mutableSnapshot.value
        if (previous.mode != experience.mode || previous.tracking != experience.tracking ||
            previous.placement !== experience.placement || previous.style != experience.style ||
            previous.settings != experience.settings
        ) {
            mutableSnapshot.value = experience.snapshot()
        }
    }

    private fun NightSphereExperience.snapshot() =
        AndroidExperienceSnapshot(mode, tracking, placement, style, settings)
}
