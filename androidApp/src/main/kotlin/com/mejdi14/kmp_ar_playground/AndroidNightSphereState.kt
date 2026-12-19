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
    val aligning: Boolean,
    val alignmentRevision: Long,
    val tapFailed: Boolean,
) {
    // The GL surface can retain its last buffer across a pause. Limited and
    // relocalizing frames still carry fresh camera imagery for recovery.
    val coverCamera: Boolean
        get() = when (tracking) {
            TrackingStatus.INITIALIZING, TrackingStatus.INTERRUPTED, TrackingStatus.UNAVAILABLE -> true
            TrackingStatus.TRACKING, TrackingStatus.LIMITED, TrackingStatus.RELOCALIZING -> false
        }
}

internal class SubmittedCamera(
    val camera: PlacementCamera,
    val viewport: ArViewport,
    val receivedNs: Long,
    val alignmentRevision: Long,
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
    private var aligning = false
    private var alignmentRevision = 0L
    private var restoring: SkylinePreset? = null
    private var tapFailed = false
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
        if (experience.tracking != TrackingStatus.TRACKING) {
            submitted = null
            if (aligning) endAlignment()
        }
        if (experience.mode != InteractionMode.LOCKED) {
            roofGuide = false
            selected = -1
            spillGuide = null
        }
        val previous = mutableSnapshot.value
        if (previous.mode != experience.mode || previous.roofline !== experience.roofline ||
            previous.facade !== experience.recipient(SpillSurface.FACADE) ||
            previous.pavement !== experience.recipient(SpillSurface.PAVEMENT)
        ) {
            aimPoint = null
            tapFailed = false
        }
        publish()
        result
    }

    fun setPaused(value: Boolean) = synchronized(lock) {
        if (experience.mode != InteractionMode.LOCKED || aligning) return@synchronized
        paused = value
        publish()
    }

    fun restart() = synchronized(lock) {
        if (experience.mode != InteractionMode.LOCKED || aligning) return@synchronized
        restartPlayback()
        publish()
    }

    private fun restartPlayback() {
        paused = false
        playbackRevision++
    }

    fun reduceMotion(value: Boolean) = synchronized(lock) {
        systemReducedMotion = value
        publish()
    }

    fun guides(roof: Boolean = false, selected: Int = -1, spill: SpillSurface? = null) = synchronized(lock) {
        if (experience.mode != InteractionMode.LOCKED || aligning) return@synchronized
        aimPoint = null
        tapFailed = false
        roofGuide = roof
        this.selected = selected
        spillGuide = spill
        publish()
    }

    // A restore into an empty world borrows AIMING. A live correction keeps the old
    // lock intact until every transformed vertex validates, so cancel is lossless.
    fun align(preset: SkylinePreset? = null) = synchronized(lock) {
        if (aligning || roofGuide || spillGuide != null) return@synchronized false
        if (experience.mode != InteractionMode.LOCKED && (preset == null || !experience.beginAiming())) {
            return@synchronized false
        }
        aimPoint = null
        tapFailed = false
        aligning = true
        alignmentRevision++
        restoring = preset
        publish()
        true
    }

    private fun endAlignment() {
        aligning = false
        alignmentRevision++
        restoring = null
        aimPoint = null
        tapFailed = false
        if (experience.placement == null) experience.cancel()
    }

    fun cancelEdit() = update {
        if (aligning) endAlignment() else cancel()
    }

    fun submit(world: Long, frame: SubmittedCamera?) = synchronized(lock) {
        if (this.world != world) return@synchronized
        // A draw that started before the sphere was hidden can finish after
        // Realign. Neither that draw nor the previous lock is a valid tap target.
        if (frame != null && frame.alignmentRevision != alignmentRevision) return@synchronized
        submitted = frame
        if (frame == null) aimPoint = null
    }

    fun aimAt(x: Float, y: Float, viewport: ArViewport, now: Long) = synchronized(lock) {
        if (experience.tracking != TrackingStatus.TRACKING ||
            !(experience.mode == InteractionMode.AIMING || aligning || roofGuide || spillGuide != null)
        ) return@synchronized
        val frame = submitted
        if (frame == null || frame.alignmentRevision != alignmentRevision ||
            !frame.matches(viewport, now) || x !in 0f..1f || y !in 0f..1f
        ) {
            aimPoint = null
            tapFailed = true
            publish()
            return@synchronized
        }
        aimPoint = AndroidAimPoint(x, y, frame)
    }

    /** Require continued tracking, but use the latest submitted camera at tap time. */
    fun trackedFrame(world: Long, viewport: ArViewport, now: Long): AndroidExperienceSnapshot? = synchronized(lock) {
        if (this.world != world) return@synchronized null
        experience.updateTracking(TrackingStatus.TRACKING)
        val point = aimPoint
        aimPoint = null
        if (point != null) {
            val selection = if (point.frame.matches(viewport, now)) point.frame.camera.place(
                point.x.toDouble() * viewport.width, point.y.toDouble() * viewport.height, PlacementParameters.DEFAULT,
            ) else null
            tapFailed = selection == null || !applyTap(selection)
        }
        publish()
        mutableSnapshot.value
    }

    private fun applyTap(selection: SpherePlacement): Boolean {
        val preset = restoring
        val surface = spillGuide
        return when {
            aligning -> {
                if (preset != null) {
                    if (!experience.restorePreset(preset, selection)) return false
                    restartPlayback()
                } else if (!experience.realign(selection)) return false
                endAlignment()
                true
            }
            roofGuide -> {
                val line = experience.roofline
                val next = line.marked(if (selected < 0) line.count else selected, selection) ?: return false
                selected = -1
                experience.setRoofline(next)
            }
            surface != null -> experience.markRecipient(surface, selection)
            else -> experience.place(selection)
        }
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
            previous.selected != selected || previous.spillGuide != spillGuide ||
            previous.aligning != aligning || previous.tapFailed != tapFailed
        ) {
            mutableSnapshot.value = experience.snapshot()
        }
    }

    private fun NightSphereExperience.snapshot() =
        AndroidExperienceSnapshot(
            mode, tracking, placement, style, settings, roofline, recipient(SpillSurface.FACADE),
            recipient(SpillSurface.PAVEMENT), canUndoRoofline, paused, playbackRevision,
            systemReducedMotion, roofGuide, selected, spillGuide, aligning, alignmentRevision, tapFailed,
        )
}
