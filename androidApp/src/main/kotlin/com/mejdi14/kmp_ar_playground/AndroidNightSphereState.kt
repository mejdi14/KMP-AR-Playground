package com.mejdi14.kmp_ar_playground

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class AndroidExperienceSnapshot(
    val mode: InteractionMode,
    val tracking: TrackingStatus,
    val placement: SpherePlacement?,
    val style: NightSphereStyle,
    val settings: NightSphereSettings,
    val roofline: Roofline,
    val facade: SpillRegion?,
    val pavement: SpillRegion?,
    val canUndoRoofline: Boolean,
    val paused: Boolean,
    val playbackRevision: Long,
    val systemReducedMotion: Boolean,
    val roofGuide: Boolean,
    val selected: Int,
    val spillGuide: SpillSurface?,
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
    private var paused = false
    private var playbackRevision = 0L
    private var systemReducedMotion = false
    private var roofGuide = false
    private var selected = -1
    private var spillGuide: SpillSurface? = null
    private val mutableSnapshot = MutableStateFlow(experience.snapshot())
    val snapshot = mutableSnapshot.asStateFlow()

    fun <T> update(action: NightSphereExperience.() -> T): T = synchronized(lock) {
        val result = experience.action()
        if (experience.tracking != TrackingStatus.TRACKING) submitted = null
        if (experience.mode != InteractionMode.AIMING) aimPoint = null
        publish()
        result
    }

    fun setPaused(value: Boolean) = synchronized(lock) {
        paused = value
        publish()
    }

    fun restart() = synchronized(lock) {
        paused = false
        playbackRevision++
        publish()
    }

    fun reduceMotion(value: Boolean) = synchronized(lock) {
        systemReducedMotion = value
        publish()
    }

    fun guides(roof: Boolean = false, selected: Int = -1, spill: SpillSurface? = null) = synchronized(lock) {
        roofGuide = roof
        this.selected = selected
        spillGuide = spill
        publish()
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
        if (previous.style != experience.style || previous.placement != null && experience.placement == null) {
            playbackRevision++
            paused = false
        }
        if (previous.mode != experience.mode || previous.tracking != experience.tracking ||
            previous.placement !== experience.placement || previous.style != experience.style ||
            previous.settings != experience.settings || previous.roofline !== experience.roofline ||
            previous.canUndoRoofline != experience.canUndoRoofline ||
            previous.facade !== experience.recipient(SpillSurface.FACADE) ||
            previous.pavement !== experience.recipient(SpillSurface.PAVEMENT) ||
            previous.paused != paused || previous.playbackRevision != playbackRevision ||
            previous.systemReducedMotion != systemReducedMotion || previous.roofGuide != roofGuide ||
            previous.selected != selected || previous.spillGuide != spillGuide
        ) {
            mutableSnapshot.value = experience.snapshot()
        }
    }

    private fun NightSphereExperience.snapshot() =
        AndroidExperienceSnapshot(
            mode, tracking, placement, style, settings, roofline, recipient(SpillSurface.FACADE),
            recipient(SpillSurface.PAVEMENT), canUndoRoofline, paused, playbackRevision,
            systemReducedMotion, roofGuide, selected, spillGuide,
        )
}
