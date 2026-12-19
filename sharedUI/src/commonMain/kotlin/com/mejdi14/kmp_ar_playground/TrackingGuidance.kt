package com.mejdi14.kmp_ar_playground

/** Recovery text for the Compose camera panel. A fresh, tracked image needs no warning. */
fun TrackingStatus.guidance(): String? = when (this) {
    TrackingStatus.TRACKING -> null
    TrackingStatus.INTERRUPTED -> "Camera paused"
    TrackingStatus.INITIALIZING -> "Starting tracking…"
    TrackingStatus.RELOCALIZING -> "Return to the original view. If the lock doesn’t return, clear and restore."
    TrackingStatus.UNAVAILABLE -> "Waiting for a fresh camera frame…"
    TrackingStatus.LIMITED -> "Move slowly toward lit building edges. Avoid reflections."
}
