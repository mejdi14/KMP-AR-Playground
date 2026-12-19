package com.mejdi14.kmp_ar_playground

import android.content.res.AssetManager
import android.opengl.GLES30.*
import com.google.ar.core.Anchor
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotTrackingException

/** One renderer per ARCore session. The local reference and playback survive an EGL context loss. */
internal class AndroidArCameraRenderer(private val state: AndroidNightSphereState, private val assets: AssetManager) : AndroidArRenderer {
    private val skyline = AndroidSkyline()
    private val clock = FrameClock()
    private var graphics: SkylineGl? = null
    private var generation = -1L
    private var geometry: ArViewport? = null
    private var reference: Anchor? = null
    private var world = -1L

    override fun onSurfaceCreated() {
        skyline.animation.pause()
        graphics = null
        generation = -1L
        state.submit(world, null)
        glClearColor(0f, 0f, 0f, 1f)
    }

    override fun draw(running: ArRenderSession, viewport: ArViewport) {
        val session = running.session
        val gl = graphics ?: assets.open("Scan.h").bufferedReader().use { SkylineGl(it.readText()) }
            .also { graphics = it }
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
            state.rescan()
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
        if (!clock.accept(frame.timestamp, now)) return lose(null, TrackingStatus.UNAVAILABLE)
        // Transforming four corners also covers the first valid frame after a zero-timestamp update.
        frame.transformCoordinates2d(
            Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, gl.corners,
            Coordinates2d.TEXTURE_NORMALIZED, gl.uv,
        )
        val camera = frame.camera
        if (camera.trackingState != TrackingState.TRACKING) return lose(gl, TrackingStatus.LIMITED)
        val pose = camera.displayOrientedPose
        if (!pose.validPose()) return lose(gl, TrackingStatus.LIMITED)
        val anchor = reference ?: localReference(session, pose) ?: return lose(gl, TrackingStatus.LIMITED)
        if (anchor.trackingState != TrackingState.TRACKING) {
            if (anchor.trackingState == TrackingState.STOPPED && state.snapshot.value.placement == null) {
                anchor.detach()
                reference = null
            }
            return lose(gl, TrackingStatus.RELOCALIZING)
        }

        camera.getProjectionMatrix(skyline.projection, 0, NEAR_METERS, FAR_METERS)
        val calibration = skyline.calibrate(pose, anchor.pose, viewport) ?: return lose(gl, TrackingStatus.LIMITED)
        val snapshot = state.trackedFrame(world, viewport, now) ?: return
        val visibility = clock.visibility(true)
        val seconds = clock.receivedNs / 1e9
        val scan = if (snapshot.scanPhase != null) {
            val luma = if (state.needsImage(seconds)) frame.scanLuma() else null
            state.scanFrame(world, snapshot.alignmentRevision, calibration, seconds, luma)
        } else null
        if (snapshot.placement == null || snapshot.aligning || scan?.showBuilding == false) {
            skyline.animation.pause()
            if (scan != null) gl.scan(viewport, scan) else gl.background()
        } else {
            skyline.prepare(snapshot, frame.timestamp / 1e9, visibility)
            gl.building(skyline, viewport, snapshot, scan)
        }
        state.submit(world, SubmittedCamera(calibration, viewport, clock.receivedNs, snapshot.alignmentRevision, scan))
    }

    private fun localReference(session: Session, pose: Pose): Anchor? = try {
        // Gravity-aligned at the eye. The 500 m scene exists only in our own projection.
        session.createAnchor(pose.extractTranslation()).also { reference = it }
    } catch (_: NotTrackingException) {
        null
    }

    private fun lose(gl: SkylineGl?, status: TrackingStatus) {
        gl?.background()
        skyline.animation.pause()
        clock.visibility(false)
        state.update { updateTracking(status) }
    }
}
