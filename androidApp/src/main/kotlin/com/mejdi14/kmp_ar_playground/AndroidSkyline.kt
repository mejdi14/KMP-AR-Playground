package com.mejdi14.kmp_ar_playground

import com.google.ar.core.Pose
import kotlin.math.hypot

internal const val NEAR_METERS = 0.5f
internal const val FAR_METERS = 3000f
internal const val FRAME_TIMEOUT_NS = 200_000_000L

/** Frame.timestamp has an unspecified timebase. Measure age since the last advance locally. */
internal class FrameClock {
    private var timestamp = 0L
    var receivedNs = 0L
        private set
    private var visibleSinceNs: Long? = null

    fun invalidate() {
        // Keep the high-water mark to reject a pre-resume/pre-resize image.
        receivedNs = 0L
        visibleSinceNs = null
    }

    fun accept(stamp: Long, now: Long): Boolean {
        if (stamp <= 0 || stamp < timestamp) return false
        if (stamp == timestamp) return receivedNs != 0L && now - receivedNs in 0..FRAME_TIMEOUT_NS
        if (now - receivedNs > FRAME_TIMEOUT_NS) visibleSinceNs = null
        timestamp = stamp
        receivedNs = now
        return true
    }

    fun visibility(tracked: Boolean): Float {
        if (!tracked) {
            visibleSinceNs = null
            return 0f
        }
        val start = visibleSinceNs ?: receivedNs.also { visibleSinceNs = it }
        return ((receivedNs - start) / 220_000_000f).coerceIn(0f, 1f)
    }
}

internal fun Pose.validPose(): Boolean =
    tx().isFinite() && ty().isFinite() && tz().isFinite() &&
        qx() * qx() + qy() * qy() + qz() * qz() + qw() * qw() in 0.999f..1.001f

/** Reused GL-thread matrices, all column-major. Only the immutable PlacementCamera escapes. */
internal class AndroidSkyline {
    val projection = FloatArray(16)
    val view = FloatArray(16)
    val viewProjection = FloatArray(16)
    val model = FloatArray(16)
    val clip = FloatArray(16)
    var localCamera: Pose = Pose.IDENTITY
        private set

    fun calibrate(displayPose: Pose, reference: Pose, viewport: ArViewport): PlacementCamera? {
        if (!displayPose.validPose() || !reference.validPose() ||
            !projection.all { it.isFinite() } || projection[11] != -1f || projection[15] != 0f
        ) return null
        val pose = reference.inverse().compose(displayPose)
        val eye = WorldPoint.create(pose.tx().toDouble(), pose.ty().toDouble(), pose.tz().toDouble()) ?: return null
        val camera = PlacementCamera.create(
            eye, pose.qx().toDouble(), pose.qy().toDouble(), pose.qz().toDouble(), pose.qw().toDouble(),
            viewport.width.toDouble(), viewport.height.toDouble(),
            projection[0].toDouble(), projection[5].toDouble(), projection[8].toDouble(), projection[9].toDouble(),
            NEAR_METERS.toDouble(), FAR_METERS.toDouble(),
        ) ?: return null
        localCamera = pose
        pose.inverse().toMatrix(view, 0)
        multiply(projection, view, viewProjection)
        return camera
    }

    /** Face +Z toward the original observer and keep the structure vertical as the phone rolls. */
    fun position(placement: SpherePlacement) {
        val center = placement.center
        val x = placement.origin.xMeters - center.xMeters
        val z = placement.origin.zMeters - center.zMeters
        val length = hypot(x, z)
        val frontX = if (length > 1e-4) (x / length).toFloat() else 0f
        val frontZ = if (length > 1e-4) (z / length).toFloat() else 1f
        val radius = placement.parameters.diameterMeters.toFloat() * 0.5f
        model[0] = frontZ * radius
        model[2] = -frontX * radius
        model[5] = radius
        model[8] = frontX * radius
        model[10] = frontZ * radius
        model[12] = center.xMeters.toFloat()
        model[13] = center.yMeters.toFloat()
        model[14] = center.zMeters.toFloat()
        model[15] = 1f
        multiply(viewProjection, model, clip)
    }

    private fun multiply(a: FloatArray, b: FloatArray, result: FloatArray) {
        for (c in 0..12 step 4) {
            for (r in 0..3) {
                result[c + r] = a[r] * b[c] + a[r + 4] * b[c + 1] + a[r + 8] * b[c + 2] + a[r + 12] * b[c + 3]
            }
        }
    }
}
