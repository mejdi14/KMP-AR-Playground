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

internal class SubmittedCamera(
    val camera: PlacementCamera,
    val viewport: ArViewport,
    val receivedNs: Long,
) {
    fun matches(current: ArViewport, now: Long) =
        viewport == current && now - receivedNs in 0..FRAME_TIMEOUT_NS
}

private class AndroidAimPoint(val x: Float, val y: Float, val frame: SubmittedCamera)

/** Compose and the render thread share one serialized local world. */
internal class AndroidNightSphereState {
    private val lock = Any()
    private val experience = NightSphereExperience()
    @Volatile var world = 0L
        private set
    private var submitted: SubmittedCamera? = null
    private var aimPoint: AndroidAimPoint? = null
    private val mutableSnapshot = MutableStateFlow(experience.snapshot())
    val snapshot = mutableSnapshot.asStateFlow()

    fun <T> update(action: NightSphereExperience.() -> T): T = synchronized(lock) {
        val result = experience.action()
        if (experience.tracking != TrackingStatus.TRACKING) submitted = null
        if (experience.mode != InteractionMode.AIMING) aimPoint = null
        publish()
        result
    }

    fun submit(world: Long, frame: SubmittedCamera?) = synchronized(lock) {
        if (this.world == world) submitted = frame
        if (frame == null) aimPoint = null
    }

    fun aimAt(x: Float, y: Float, viewport: ArViewport, now: Long) = synchronized(lock) {
        val frame = submitted ?: return@synchronized
        if (experience.mode == InteractionMode.AIMING && x in 0f..1f && y in 0f..1f &&
            frame.matches(viewport, now)
        ) {
            aimPoint = AndroidAimPoint(x, y, frame)
        }
    }

    /** Require continued tracking, but use the latest submitted camera at tap time. */
    fun trackedFrame(world: Long, viewport: ArViewport, now: Long): AndroidExperienceSnapshot? = synchronized(lock) {
        if (this.world != world) return@synchronized null
        experience.updateTracking(TrackingStatus.TRACKING)
        val point = aimPoint
        aimPoint = null
        if (point != null && experience.mode == InteractionMode.AIMING && point.frame.matches(viewport, now)) {
            point.frame.camera.place(
                point.x.toDouble() * viewport.width, point.y.toDouble() * viewport.height, PlacementParameters.DEFAULT,
            )?.let(experience::place)
        }
        publish()
        mutableSnapshot.value
    }

    fun resetWorld() = update {
        world++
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
