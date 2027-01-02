package com.mejdi14.kmp_ar_playground

import android.content.res.AssetManager
import android.opengl.GLES30.*
import com.google.ar.core.Anchor
import com.google.ar.core.Coordinates2d
import com.google.ar.core.LightEstimate
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotTrackingException

/** One renderer per ARCore session. The local reference and playback survive an EGL context loss. */
internal class AndroidArCameraRenderer(private val state: AndroidNightSphereState, private val assets: AssetManager) : AndroidArRenderer {
    private val skyline = AndroidSkyline()
    private val pacing = GraphicsPacing()
    private val clock = FrameClock()
    private val streetMeter = StreetNightMeter()
    private var graphics: SkylineGl? = null
    private var generation = -1L
    private var geometry: ArViewport? = null
    private var reference: Anchor? = null
    private val debug = state.diagnostics
    private var stamp = 0L
    private var world = -1L

    override fun onSurfaceCreated() {
        skyline.animation.pause()
        graphics = null
        generation = -1L
        state.submit(world, null)
        glClearColor(0f, 0f, 0f, 1f)
    }

    private fun shader(name: String) = assets.open(name).bufferedReader().use { it.readText() }

    override fun draw(running: ArRenderSession, viewport: ArViewport, displayNs: Long) {
        val session = running.session
        val gl = graphics ?: SkylineGl(
            shader("Scan.h"), shader("Displays.h"), shader("StreetLight.h"), SphereMesh.load(assets), assets,
        ).also { graphics = it }
        if (generation != running.resumeGeneration) {
            skyline.animation.pause()
            session.setCameraTextureName(gl.texture)
            generation = running.resumeGeneration
            geometry = null
        }
        val changed = geometry != viewport
        if (changed) {
            session.setDisplayGeometry(viewport.rotation, viewport.width, viewport.height)
            geometry = viewport
        }
        if (changed || world != state.world) {
            gl.resetForeground()
            streetMeter.reset()
            state.viewChanged()
            clock.invalidate()
            state.submit(world, null)
            if (world != state.world) {
                reference?.detach()
                reference = null
                world = state.world
            }
        }

        val frame = session.update()
        val now = System.nanoTime()
        glViewport(0, 0, viewport.width, viewport.height)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        stamp = frame.timestamp
        val camera = frame.camera
        if (debug.mode.value != OcclusionDiagnostics.View.OFF) {
            debug.tracking = "${camera.trackingState}/${camera.trackingFailureReason}"
            debug.anchor = reference?.trackingState?.name ?: "none"
        }
        if (!clock.accept(stamp, now)) return lose(null, TrackingStatus.UNAVAILABLE, clock.decision)
        // Transforming four corners also covers the first valid frame after a zero-timestamp update.
        frame.transformCoordinates2d(
            Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, gl.corners,
            Coordinates2d.TEXTURE_NORMALIZED, gl.uv,
        )
        if (camera.trackingState != TrackingState.TRACKING) {
            val hint = when (camera.trackingFailureReason) {
                TrackingFailureReason.INSUFFICIENT_LIGHT -> "Aim at a brighter part of the skyline to start tracking."
                TrackingFailureReason.EXCESSIVE_MOTION -> "Slow down and hold the phone steady."
                TrackingFailureReason.INSUFFICIENT_FEATURES -> "Include lit windows and roof edges. Reduce reflections."
                else -> null
            }
            return lose(gl, TrackingStatus.LIMITED, "camera", hint)
        }
        val pose = camera.displayOrientedPose
        if (!pose.validPose()) return lose(gl, TrackingStatus.LIMITED, "invalid pose")
        val anchor = reference ?: localReference(session, pose) ?: return lose(gl, TrackingStatus.LIMITED, "no anchor")
        if (anchor.trackingState != TrackingState.TRACKING) {
            if (anchor.trackingState == TrackingState.STOPPED && state.snapshot.value.modelCount == 0) {
                anchor.detach()
                reference = null
            }
            return lose(gl, TrackingStatus.RELOCALIZING, "anchor")
        }

        camera.getProjectionMatrix(skyline.projection, 0, NEAR_METERS, FAR_METERS)
        val calibration = skyline.calibrate(pose, anchor.pose, viewport) ?: return lose(gl, TrackingStatus.LIMITED, "calibration")
        val snapshot = state.trackedFrame(world, viewport, now) ?: run {
            gl.resetForeground()
            debug.publish(clock, stamp, "world changed", lost = true)
            return
        }
        // A resize can trigger a draw outside a display pulse. Camera timestamps
        // are used only for freshness, never mixed with the display clock.
        val tick = if (displayNs > 0 && now - displayNs in 0..FRAME_TIMEOUT_NS) displayNs else now
        val visibility = clock.visibility(true, tick)
        val seconds = tick / 1e9
        gl.prepareFigures(snapshot, state, world)
        val scan = if (snapshot.scanPhase != null) {
            if (clock.fresh) state.survey({ frame.surveyCamera(anchor.pose) }, frame::surveyImage)
            state.scanFrame(world, snapshot.alignmentRevision, calibration, seconds)
        } else null
        if (snapshot.modelCount == 0 || snapshot.aligning || scan?.showBuilding == false) {
            if (snapshot.aligning) streetMeter.reset()
            skyline.animation.pause()
            debug.publish(clock, stamp, "scan / alignment")
            if (scan != null) gl.scan(skyline, viewport, snapshot, scan, frame, debug) else {
                gl.resetForeground()
                gl.background()
            }
        } else {
            if (clock.fresh && snapshot.sphere != null) {
                val estimate = frame.lightEstimate
                val intensity = if (estimate.state == LightEstimate.State.VALID) estimate.pixelIntensity else Float.NaN
                // Switching selection invalidates taps, but the street is still the same.
                streetMeter.update(stamp, intensity, world)
            }
            skyline.prepare(snapshot, seconds, visibility, streetMeter.night)
            gl.building(skyline, viewport, snapshot, scan, frame, debug, pacing.sample(state.graphics.value, tick))
            debug.publish(clock, stamp, if (snapshot.automaticOcclusion) "mesh" else "automatic off", visibility)
        }
        state.submit(world, SubmittedCamera(calibration, viewport, clock.receivedNs, snapshot.alignmentRevision, scan))
    }

    private fun localReference(session: Session, pose: Pose): Anchor? = try {
        // Gravity-aligned at the eye. The 500 m scene exists only in our own projection.
        session.createAnchor(pose.extractTranslation()).also { reference = it }
    } catch (_: NotTrackingException) {
        null
    }

    private fun lose(gl: SkylineGl?, status: TrackingStatus, reason: String, hint: String? = null) {
        graphics?.resetForeground()
        debug.publish(clock, stamp, reason, lost = true)
        gl?.background()
        skyline.animation.pause()
        clock.visibility(false)
        state.loseTracking(status, hint)
    }
}
