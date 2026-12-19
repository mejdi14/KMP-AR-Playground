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
