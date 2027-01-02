package com.mejdi14.kmp_ar_playground

import android.content.Context
import android.hardware.display.DisplayManager
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.Surface
import com.google.ar.core.Session
import com.google.ar.core.exceptions.CameraNotAvailableException
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

internal data class ArViewport(val rotation: Int, val width: Int, val height: Int)

/** The renderer may only access the session inside the GL draw callback. */
internal class ArRenderSession(val session: Session, val resumeGeneration: Long)

/** Called on the GL thread. Recreate GL resources whenever the context is recreated. */
internal interface AndroidArRenderer {
    fun onSurfaceCreated()
    fun draw(running: ArRenderSession, viewport: ArViewport, displayNs: Long)
}

/** Sample whole refresh intervals. Typical 60, 90 and 120 Hz panels yield 60, 45 and 60 draws/s. */
internal class DisplayCadence {
    private var last = 0L

    fun due(now: Long): Boolean {
        // Allow a little timestamp jitter around 16.67 ms.
        if (last != 0L && now - last < 15_000_000L) return false
        last = now
        return true
    }
}

internal class AndroidArSurface(
    context: Context,
    private val renderer: AndroidArRenderer,
    private val onFailure: (ArRenderSession, Exception) -> Unit,
) : GLSurfaceView(context) {
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var running: ArRenderSession? = null
    @Volatile private var rotation = Surface.ROTATION_0
    private var viewport = ArViewport(Surface.ROTATION_0, 0, 0)
    private var failedGeneration: Long? = null
    private val choreographer = Choreographer.getInstance()
    private val cadence = DisplayCadence()
    @Volatile private var displayNs = 0L
    private val pulse = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (running == null || !isAttachedToWindow) return
            if (cadence.due(frameTimeNanos)) {
                displayNs = frameTimeNanos
                requestRender()
            }
            choreographer.postFrameCallback(this)
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (display?.displayId == displayId) updateRotation()
        }
    }

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        preserveEGLContextOnPause = true
        setRenderer(object : Renderer {
            override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
                renderer.onSurfaceCreated()
            }

            override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
                viewport = ArViewport(rotation, width, height)
                GLES30.glViewport(0, 0, width, height)
            }

            override fun onDrawFrame(gl: GL10?) {
                val current = running ?: return
                if (failedGeneration == current.resumeGeneration ||
                    viewport.width <= 0 || viewport.height <= 0
                ) return
                val displayRotation = rotation
                if (viewport.rotation != displayRotation) viewport = viewport.copy(rotation = displayRotation)
                try {
                    renderer.draw(current, viewport, displayNs)
                } catch (failure: CameraNotAvailableException) {
                    reportFailure(current, failure)
                } catch (failure: RuntimeException) {
                    reportFailure(current, failure)
                }
            }
        })
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateRotation()
        displayManager.registerDisplayListener(displayListener, mainHandler)
        if (running != null) startPulses()
    }

    override fun onDetachedFromWindow() {
        choreographer.removeFrameCallback(pulse)
        displayManager.unregisterDisplayListener(displayListener)
        super.onDetachedFromWindow()
    }

    fun currentViewport() = ArViewport(display?.rotation ?: rotation, width, height)

    fun resume(session: ArRenderSession) {
        updateRotation()
        displayNs = 0L
        running = session
        onResume()
        if (isAttachedToWindow) startPulses()
    }

    private fun startPulses() {
        choreographer.removeFrameCallback(pulse)
        choreographer.postFrameCallback(pulse)
    }

    /** onPause waits for the GL thread. The caller can then pause or close ARCore. */
    fun suspendRendering() {
        choreographer.removeFrameCallback(pulse)
        running = null
        onPause()
    }

    private fun updateRotation() {
        rotation = display?.rotation ?: rotation
    }

    private fun reportFailure(current: ArRenderSession, failure: Exception) {
        failedGeneration = current.resumeGeneration
        mainHandler.post { if (running === current) onFailure(current, failure) }
    }
}
