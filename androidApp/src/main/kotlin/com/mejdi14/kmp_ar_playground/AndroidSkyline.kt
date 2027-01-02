package com.mejdi14.kmp_ar_playground

import com.google.ar.core.Pose
import kotlin.math.*

internal const val NEAR_METERS = 0.5f
internal const val FAR_METERS = 3000f
internal const val FRAME_TIMEOUT_NS = 200_000_000L

/** Frame.timestamp has an unspecified timebase. Measure age since the last advance locally. */
internal class FrameClock {
    private var timestamp = 0L
    var receivedNs = 0L
        private set
    var fresh = false
        private set
    private var visibleSinceNs: Long? = null

    fun invalidate() {
        // Keep the high-water mark to reject a pre-resume/pre-resize image.
        receivedNs = 0L
        fresh = false
        visibleSinceNs = null
    }

    var decision = "initial"
        private set
    var repeats = 0
        private set
    var rejects = 0
        private set

    fun accept(stamp: Long, now: Long): Boolean {
        fresh = false
        decision = when {
            stamp <= 0 -> "no capture"
            stamp < timestamp -> "out of order"
            stamp > timestamp -> "new"
            receivedNs == 0L -> "invalidated"
            now - receivedNs !in 0..FRAME_TIMEOUT_NS -> "stalled"
            else -> "repeat"
        }
        if (stamp <= timestamp || stamp <= 0) {
            if (decision == "repeat") repeats++ else rejects++
            return decision == "repeat"
        }
        if (now - receivedNs > FRAME_TIMEOUT_NS) visibleSinceNs = null
        timestamp = stamp
        receivedNs = now
        fresh = true
        return true
    }

    fun visibility(tracked: Boolean, nowNs: Long = receivedNs): Float {
        if (!tracked) {
            visibleSinceNs = null
            return 0f
        }
        val start = visibleSinceNs ?: nowNs.also { visibleSinceNs = it }
        val t = ((nowNs - start) / 220_000_000f).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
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
    class ModelPose {
        val model = FloatArray(16)
        val clip = FloatArray(16)
        val eye = FloatArray(3)
        var distance = 0f
    }

    private val primary = ModelPose()
    val model get() = primary.model
    val clip get() = primary.clip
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
    fun position(placement: SpherePlacement, pose: ModelPose = primary) {
        val model = pose.model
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
        multiply(viewProjection, model, pose.clip)
        val dx = localCamera.tx() - model[12]
        val dy = localCamera.ty() - model[13]
        val dz = localCamera.tz() - model[14]
        pose.distance = sqrt(dx * dx + dy * dy + dz * dz)
        pose.eye[0] = (dx * model[0] + dz * model[2]) / (radius * radius)
        pose.eye[1] = dy / radius
        pose.eye[2] = (dx * model[8] + dz * model[10]) / (radius * radius)
    }

    val animation = CharacterAnimation(seed = 14)
    val face = FloatArray(9)
    // Six contiguous vec4s, followed by optical response and spill tint for the composite.
    val uniforms = FloatArray(32)
    val wall = ProjectedPatch()
    val road = ProjectedPatch()
    val footprint = ProjectedPatch()
    var streetNight = 0f
        private set
    var streetPower = 0f
        private set
    val corners = FloatArray(Roofline.MAX_POINTS * 4)
    private var line = Roofline.EMPTY
    private var playbackRevision = -1L

    fun prepare(snapshot: AndroidExperienceSnapshot, seconds: Double, visibility: Float, night: Float = 0f) {
        // The shell mask, display and street uniforms always share the sphere's frame.
        val sphere = snapshot.sphere
        position(sphere ?: SkylineModel.entries.firstNotNullOf { snapshot.placementFor(it) })
        prepareRoof(snapshot.roofline)
        if (sphere == null) {
            animation.pause()
            uniforms.fill(0f)
            uniforms[25] = visibility
            streetNight = 0f
            streetPower = 0f
            footprint.inverse.fill(0f)
            return
        }
        val a = animation
        a.style = snapshot.style
        a.reducedMotion = snapshot.settings.reducedMotion || snapshot.systemReducedMotion
        if (playbackRevision != snapshot.playbackRevision) {
            playbackRevision = snapshot.playbackRevision
            a.restart()
        }
        if (snapshot.paused) a.pause() else a.resume()
        a.update(seconds)
        // Transpose of yaw(+Y) * pitch(-X) * roll(+Z), matching SphereDisplay.
        val cy = cos(a.yaw)
        val sy = sin(a.yaw)
        val cp = cos(a.pitch)
        val sp = sin(a.pitch)
        val cr = cos(a.roll)
        val sr = sin(a.roll)
        face[0] = cy * cr - sy * sp * sr
        face[1] = -cy * sr - sy * sp * cr
        face[2] = sy * cp
        face[3] = cp * sr
        face[4] = cp * cr
        face[5] = sp
        face[6] = -sy * cr - cy * sp * sr
        face[7] = sy * sr - cy * sp * cr
        face[8] = cy * cp
        val distance = primary.distance
        val power = snapshot.settings.spillStrength.toFloat() * a.emission
        val lighting = (snapshot.facade != null || snapshot.pavement != null) &&
            (snapshot.settings.spillStrength > 0 || snapshot.spillGuide != null)
        fun vector(i: Int, r: Float, g: Float, b: Float, w: Float) {
            uniforms[i] = r
            uniforms[i + 1] = g
            uniforms[i + 2] = b
            uniforms[i + 3] = w
        }
        vector(0, primary.eye[0], primary.eye[1], primary.eye[2], visibility)
        vector(4, a.emission * exp(-0.00012f * distance), SphereMesh.CUT, SphereMesh.BASE_HEIGHT, a.style.effectId.toFloat())
        vector(8, a.leftOpen, a.rightOpen, a.arch, a.eyeOpacity)
        vector(12, a.red, a.green, a.blue, a.effectPhase)
        vector(16, a.visor, a.streaks, a.forms, a.monochrome)
        vector(20, a.spinRadians, a.driftSeconds, if (a.reducedMotion) 1f else 0f, a.yawVelocity)
        vector(24, snapshot.settings.bloomStrength.toFloat(), visibility, 1f - exp(-0.00015f * distance), 1f)
        vector(28, a.red * power, a.green * power, a.blue * power, if (lighting) 1f + snapshot.settings.spillStrength.toFloat() else 0f)
        wall.project(snapshot.facade, this, snapshot.spillGuide == SpillSurface.FACADE)
        road.project(snapshot.pavement, this, snapshot.spillGuide == SpillSurface.PAVEMENT)
        val street = snapshot.streetLight
        streetNight = if (visibility > 0f && power > 0f &&
            night > 0f && street != null && (lighting || street[0] > 0f || street[1] > 0f && street[2] > 0f)
        ) night else 0f
        streetPower = if (streetNight > 0f) power else 0f
        // Both surveyed walls and the ground reconstruct rays from the unturned base plane.
        if (streetNight > 0f || snapshot.pavement != null && snapshot.settings.spillStrength > 0) {
            footprint.projectFootprint(clip)
        } else {
            footprint.inverse.fill(0f)
        }
    }

    private fun prepareRoof(roofline: Roofline) {
        if (line !== roofline) {
            line = roofline
            repeat(line.count) {
                val point = line.vertex(it)!!.position
                corners[it * 4] = point.xMeters.toFloat()
                corners[it * 4 + 1] = point.yMeters.toFloat()
                corners[it * 4 + 2] = point.zMeters.toFloat()
                corners[it * 4 + 3] = 1f
            }
        }
    }

    private fun multiply(a: FloatArray, b: FloatArray, result: FloatArray) {
        for (c in 0..12 step 4) {
            for (r in 0..3) {
                result[c + r] = a[r] * b[c] + a[r + 4] * b[c + 1] + a[r + 8] * b[c + 2] + a[r + 12] * b[c + 3]
            }
        }
    }
}
