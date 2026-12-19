package com.mejdi14.kmp_ar_playground

enum class NightSphereStyle {
    BLUE_CHARACTER,
    LIGHT_SHOW,
}

@ConsistentCopyVisibility
data class NightSphereSettings private constructor(
    val bloomStrength: Double,
    val spillStrength: Double,
    val reducedMotion: Boolean,
) {
    companion object {
        val DEFAULT = NightSphereSettings(bloomStrength = 0.35, spillStrength = 0.25, reducedMotion = false)

        /** Strengths are normalized and must be finite. */
        fun create(bloomStrength: Double, spillStrength: Double, reducedMotion: Boolean): NightSphereSettings? {
            if (bloomStrength !in 0.0..1.0 || spillStrength !in 0.0..1.0) return null
            return NightSphereSettings(bloomStrength, spillStrength, reducedMotion)
        }
    }
}

enum class TrackingStatus {
    INITIALIZING,
    TRACKING,
    LIMITED,
    RELOCALIZING,
    INTERRUPTED,
    UNAVAILABLE,
}

enum class InteractionMode {
    SCANNING,
    AIMING,
    ADJUSTING,
    LOCKED,
    RECOVERING,
    RESETTING,
}

/**
 * Owns one experience in one local tracking world. The native host serializes access and reports
 * TRACKING only when that world's pose is usable. If the origin changes, reset this experience.
 */
class NightSphereExperience {
    private var activeMode = InteractionMode.SCANNING
    private var placementBeforeAdjustment: SpherePlacement? = null

    val mode: InteractionMode
        get() = when (activeMode) {
            InteractionMode.AIMING, InteractionMode.ADJUSTING, InteractionMode.LOCKED ->
                if (tracking == TrackingStatus.TRACKING) activeMode else InteractionMode.RECOVERING
            else -> activeMode
        }

    var tracking = TrackingStatus.INITIALIZING
        private set

    var placement: SpherePlacement? = null
        private set

    var style = NightSphereStyle.BLUE_CHARACTER
    var settings = NightSphereSettings.DEFAULT

    var roofline = Roofline.EMPTY
        private set
    private val roofHistory = ArrayDeque<Roofline>()
    val canUndoRoofline get() = mode == InteractionMode.LOCKED && roofHistory.isNotEmpty()

    fun setRoofline(value: Roofline): Boolean {
        if (mode != InteractionMode.LOCKED || value === roofline) return false
        if (roofHistory.size == Roofline.MAX_POINTS) roofHistory.removeFirst()
        roofHistory.addLast(roofline)
        roofline = value
        return true
    }

    fun undoRoofline(): Boolean {
        if (!canUndoRoofline) return false
        roofline = roofHistory.removeLast()
        return true
    }

    private val recipients = mutableMapOf<SpillSurface, SpillRegion>()

    fun recipient(surface: SpillSurface): SpillRegion? = recipients[surface]

    /** Use a fresh displayed-camera tap, independent of the locked building's center. */
    fun markRecipient(surface: SpillSurface, selection: SpherePlacement): Boolean {
        if (mode != InteractionMode.LOCKED) return false
        val previous = recipient(surface)
        val facade = surface == SpillSurface.FACADE
        val region = SpillRegion.create(
            selection.origin, selection.center,
            previous?.widthDegrees ?: if (facade) 13.0 else 21.0,
            previous?.heightDegrees ?: if (facade) 6.0 else 5.0,
        ) ?: return false
        val depth = previous?.distanceMeters ?: placement!!.parameters.distanceMeters
        val adjusted = region.adjusted(depth, region.widthDegrees, region.heightDegrees) ?: return false
        return setRecipient(surface, adjusted)
    }

    fun setRecipient(surface: SpillSurface, region: SpillRegion?): Boolean {
        if (mode != InteractionMode.LOCKED) return false
        if (region == null) recipients.remove(surface) else recipients[surface] = region
        return true
    }

    fun updateTracking(status: TrackingStatus) {
        if (activeMode != InteractionMode.RESETTING) tracking = status
    }

    fun beginAiming(): Boolean {
        if (mode != InteractionMode.SCANNING || tracking != TrackingStatus.TRACKING) return false
        activeMode = InteractionMode.AIMING
        return true
    }

    fun place(placement: SpherePlacement): Boolean {
        if (mode != InteractionMode.AIMING) return false
        this.placement = placement
        activeMode = InteractionMode.ADJUSTING
        return true
    }

    fun calibration(): SkylineCalibration? = placement?.let {
        SkylineCalibration(it, roofline, recipient(SpillSurface.FACADE), recipient(SpillSurface.PAVEMENT))
    }

    fun capturePreset(): SkylinePreset? {
        if (mode != InteractionMode.LOCKED) return null
        val scene = calibration()?.takeIf { it.canRealign() } ?: return null
        return SkylinePreset(scene, style, settings)
    }

    /** Use a fresh, reliably tracked tap at the original landmark before publishing any saved geometry. */
    fun restorePreset(preset: SkylinePreset, selection: SpherePlacement): Boolean {
        if (mode != InteractionMode.AIMING && mode != InteractionMode.LOCKED) return false
        val scene = preset.calibration.realigned(selection) ?: return false
        activeMode = InteractionMode.LOCKED
        applyCalibration(scene)
        style = preset.style
        settings = preset.settings
        return true
    }

    /** Publish only after every point is valid in the destination world. Discard old-world undo data. */
    fun realign(selection: SpherePlacement): Boolean {
        if (mode != InteractionMode.LOCKED) return false
        val scene = calibration()?.realigned(selection) ?: return false
        applyCalibration(scene)
        return true
    }

    private fun applyCalibration(scene: SkylineCalibration) {
        placement = scene.placement
        roofline = scene.roofline
        roofHistory.clear()
        setRecipient(SpillSurface.FACADE, scene.facade)
        setRecipient(SpillSurface.PAVEMENT, scene.pavement)
    }

    fun beginAdjusting(): Boolean {
        if (mode != InteractionMode.LOCKED) return false
        placementBeforeAdjustment = placement
        activeMode = InteractionMode.ADJUSTING
        return true
    }

    fun updatePlacement(placement: SpherePlacement): Boolean {
        if (mode != InteractionMode.ADJUSTING) return false
        this.placement = placement
        return true
    }

    fun lock(): Boolean {
        if (mode != InteractionMode.ADJUSTING) return false
        placementBeforeAdjustment = null
        activeMode = InteractionMode.LOCKED
        return true
    }

    /** Cancels aiming or restores the previous lock if the user was adjusting it. */
    fun cancel(): Boolean {
        when (activeMode) {
            InteractionMode.AIMING -> activeMode = InteractionMode.SCANNING
            InteractionMode.ADJUSTING -> {
                placement = placementBeforeAdjustment
                placementBeforeAdjustment = null
                activeMode = if (placement == null) InteractionMode.AIMING else InteractionMode.LOCKED
            }
            else -> return false
        }
        return true
    }

    /** Discards the placement before the native host resets tracking. */
    fun beginReset(): Boolean {
        if (activeMode == InteractionMode.RESETTING) return false
        recipients.clear()
        roofline = Roofline.EMPTY
        roofHistory.clear()
        activeMode = InteractionMode.RESETTING
        placement = null
        placementBeforeAdjustment = null
        tracking = TrackingStatus.INITIALIZING
        return true
    }

    /** Call after the native reset, then report tracking from the new world. */
    fun finishReset(): Boolean {
        if (activeMode != InteractionMode.RESETTING) return false
        activeMode = InteractionMode.SCANNING
        return true
    }
}
