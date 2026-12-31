package com.mejdi14.kmp_ar_playground

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceHolder
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** Camera access requires both a resumed viewer and a live surface. Callbacks belong to one capture. */
@SuppressLint("ViewConstructor") // Created exclusively by Compose AndroidView with the viewer's lifecycle.
internal class FormaCameraView(
    context: Context,
    private val lifecycle: Lifecycle,
    private val onTracking: (FormaTrackingMode, FormaPose?) -> Unit,
    private val onFailure: (String) -> Unit,
) : GLSurfaceView(context), DefaultLifecycleObserver, DisplayManager.DisplayListener {
    private val main = Handler(Looper.getMainLooper())
    private val displays = checkNotNull(context.getSystemService(DisplayManager::class.java))
    private var resumed = false
    private var ready = false
    private var mode = FormaTrackingMode.TWO_CODES
    @Volatile private var capture: FormaCapture? = null

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        preserveEGLContextOnPause = false
        setRenderer(Scene())
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        displays.registerDisplayListener(this, main)
        lifecycle.addObserver(this)
    }

    override fun onDetachedFromWindow() {
        lifecycle.removeObserver(this)
        displays.unregisterDisplayListener(this)
        resumed = false
        ready = false
        stop()
        super.onDetachedFromWindow()
    }

    override fun onResume(owner: LifecycleOwner) {
        resumed = true
        super<GLSurfaceView>.onResume()
        start()
    }

    override fun onPause(owner: LifecycleOwner) {
        resumed = false
        stop()
        super<GLSurfaceView>.onPause()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        super.surfaceCreated(holder)
        ready = true
        start()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        ready = false
        stop()
        super.surfaceDestroyed(holder)
    }

    override fun onDisplayAdded(displayId: Int) = Unit
    override fun onDisplayRemoved(displayId: Int) = Unit
    override fun onDisplayChanged(displayId: Int) {
        if (displayId == display?.displayId) {
            capture?.displayDegrees = rotationDegrees()
            requestRender()
        }
    }

    private fun rotationDegrees() = (display?.rotation ?: 0) * 90

    fun setTrackingMode(next: FormaTrackingMode) {
        if (mode == next) return
        mode = next
        capture?.select(next)
        onTracking(mode, null)
    }

    private fun start() {
        if (!resumed || !ready || capture != null) return
        lateinit var run: FormaCapture
        run = FormaCapture(context.applicationContext, mode, ::requestRender) { fail(run, it) }
        run.displayDegrees = rotationDegrees()
        capture = run
        keepScreenOn = true
        onTracking(mode, null)
        run.start()
        main.postDelayed(watchdog, 5000)
    }

    private val watchdog = object : Runnable {
        override fun run() {
            val current = capture ?: return
            if (SystemClock.elapsedRealtime() - current.lastFrameAt > 4000) {
                fail(current, "The camera stopped sending frames. Try again.")
            } else {
                main.postDelayed(this, 1000)
            }
        }
    }

    private fun stop() {
        main.removeCallbacks(watchdog)
        main.removeCallbacks(checkFreshness)
        val old = capture
        capture = null
        keepScreenOn = false
        old?.close()
        onTracking(mode, null)
    }

    private val checkFreshness = Runnable { if (capture != null) requestRender() }

    private fun fail(run: FormaCapture, message: String) {
        main.post {
            if (capture === run) {
                stop()
                onFailure(message)
            }
        }
    }

    private inner class Scene : Renderer {
        private var graphics: FormaGl? = null
        private var owner: FormaCapture.Selection? = null
        private var visible: FormaPose? = null
        private var w = 0
        private var h = 0

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            graphics = null
            glClearColor(0.13f, 0.12f, 0.10f, 1f)
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            glViewport(0, 0, width, height)
            w = width
            h = height
        }

        override fun onDrawFrame(gl: GL10?) {
            glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
            val run = capture ?: return
            if (w <= 0 || h <= 0) return
            try {
                val scene = graphics ?: FormaGl(context.assets).also { graphics = it }
                val selection = run.selection
                if (owner !== selection) {
                    owner = selection
                    scene.resetPreview()
                    visible = null
                }
                val next = scene.draw(run, selection, w, h)
                check(glGetError() == GL_NO_ERROR)
                if (capture !== run || run.selection !== selection) {
                    // The mode or surface changed during the upload. Discard this draw before swap.
                    glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
                    return
                }
                if (visible?.product !== next?.product || visible?.markerCount != next?.markerCount) {
                    visible = next
                    main.post {
                        if (capture === run && run.selection === selection) onTracking(selection.mode, next)
                    }
                }
                // Continue checking isFresh even if no more images arrive. Idle after loss.
                main.removeCallbacks(checkFreshness)
                if (next != null) main.postDelayed(checkFreshness, 32)
            } catch (failure: Exception) {
                Log.w("Forma", "Scene failed", failure)
                fail(run, "Couldn’t load the 3D view. Try again.")
            }
        }
    }
}
