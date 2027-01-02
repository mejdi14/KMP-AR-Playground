package com.mejdi14.kmp_ar_playground

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.FatalException
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableException
import com.google.ar.core.exceptions.UnavailableSdkTooOldException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException

internal enum class ArEntryPhase {
    CHECKING_SUPPORT,
    UNSUPPORTED,
    SUPPORT_CHECK_FAILED,
    INTRO,
    CAMERA_PERMISSION,
    CAMERA_RATIONALE,
    CAMERA_SETTINGS,
    INSTALLING,
    INSTALL_DECLINED,
    SERVICE_UNAVAILABLE,
    APP_UPDATE_REQUIRED,
    CAMERA_UNAVAILABLE,
    SESSION_FAILED,
    LIVE,
}

internal fun supportGate(renderer: Boolean, support: ArCoreApk.Availability?): ArEntryPhase? = when {
    !renderer || support == ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> ArEntryPhase.UNSUPPORTED
    support == null -> ArEntryPhase.CHECKING_SUPPORT
    !support.isSupported -> ArEntryPhase.SUPPORT_CHECK_FAILED
    else -> null
}

internal fun cameraPermissionPhase(
    granted: Boolean,
    showRationale: Boolean,
    requestedBefore: Boolean,
): ArEntryPhase? = when {
    granted -> null
    showRationale -> ArEntryPhase.CAMERA_RATIONALE
    requestedBefore -> ArEntryPhase.CAMERA_SETTINGS
    else -> ArEntryPhase.CAMERA_PERMISSION
}

/** Activity-thread owner. Resume ARCore before GL and drain GL before pausing or closing ARCore. */
internal class AndroidArHost(
    private val activity: ComponentActivity,
    val experience: AndroidNightSphereState,
    launchRequested: Boolean,
    installPending: Boolean,
) {
    private val arCore = ArCoreApk.getInstance()
    private val preferences = activity.getSharedPreferences("camera_permission", Context.MODE_PRIVATE)
    private var availability: ArCoreApk.Availability? = null
    private var checkingAvailability = false
    private var foreground = false
    private var destroyed = false
    private var retryWhenClosed = false
    private var sessionFailure: ArEntryPhase? = null
    private var closingSession = false
    private var session: Session? = null
    private var running: ArRenderSession? = null
    private var resumeGeneration = 0L
    private val supportsRenderer by lazy {
        val graphics = activity.getSystemService(ActivityManager::class.java).deviceConfigurationInfo
        graphics.reqGlEsVersion >= 0x30000 &&
            activity.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA)
    }

    var launchRequested = launchRequested
        private set
    var installPending = installPending
        private set
    var phase by mutableStateOf(ArEntryPhase.CHECKING_SUPPORT)
        private set
    var surface: AndroidArSurface? = null
        private set

    fun resume() {
        foreground = true
        if (closingSession && sessionFailure == null) retryWhenClosed = true
        advance()
    }

    fun pause() {
        foreground = false
        stopRendering()?.let(::fail)
    }

    fun destroy() {
        destroyed = true
        releaseSession()
        surface = null
    }

    fun retry() {
        if (phase == ArEntryPhase.SUPPORT_CHECK_FAILED) availability = null
        if (phase == ArEntryPhase.INTRO) launchRequested = true
        sessionFailure = null
        installPending = false
        if (closingSession) retryWhenClosed = true
        advance()
    }

    fun recordPermissionRequest() {
        preferences.edit().putBoolean(CAMERA_REQUESTED, true).apply()
    }

    fun refreshPermission() = advance()

    private fun advance() {
        if (!foreground || destroyed || running != null || closingSession) return
        sessionFailure?.let {
            phase = it
            return
        }
        supportGate(supportsRenderer, availability)?.let {
            phase = it
            if (it == ArEntryPhase.CHECKING_SUPPORT) checkAvailability()
            return
        }
        if (!launchRequested) {
            phase = ArEntryPhase.INTRO
            return
        }
        val permission = cameraPermissionPhase(
            granted = ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
            showRationale = ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA),
            requestedBefore = preferences.getBoolean(CAMERA_REQUESTED, false),
        )
        if (permission != null) {
            releaseSession(advanceWhenClosed = true)
            phase = permission
            return
        }
        startSession()
    }

    private fun checkAvailability() {
        if (checkingAvailability) return
        checkingAvailability = true
        phase = ArEntryPhase.CHECKING_SUPPORT
        arCore.checkAvailabilityAsync(activity) { result ->
            activity.runOnUiThread {
                checkingAvailability = false
                availability = result
                advance()
            }
        }
    }

    private fun startSession() {
        try {
            val current = session ?: run {
                when (arCore.requestInstall(activity, !installPending)) {
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {
                        installPending = true
                        phase = ArEntryPhase.INSTALLING
                        return
                    }
                    ArCoreApk.InstallStatus.INSTALLED -> {
                        installPending = false
                        Session(activity).also {
                            session = it
                            // Keep the camera's automatic exposure and native capture rate.
                            // The display can animate between captures without blocking on the sensor.
                            val config = it.config
                            config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                            config.lightEstimationMode = Config.LightEstimationMode.AMBIENT_INTENSITY
                            if (it.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                                config.depthMode = Config.DepthMode.AUTOMATIC
                            }
                            it.configure(config)
                            experience.setDepthSupported(config.depthMode == Config.DepthMode.AUTOMATIC)
                        }
                    }
                }
            }
            current.resume()
            val active = ArRenderSession(current, ++resumeGeneration)
            running = active
            experience.update { updateTracking(TrackingStatus.INITIALIZING) }
            val hostSurface = surface ?: AndroidArSurface(activity, AndroidArCameraRenderer(experience, activity.assets)) { failed, error ->
                if (running === failed) fail(error)
            }.also { surface = it }
            hostSurface.resume(active)
            phase = ArEntryPhase.LIVE
        } catch (failure: UnavailableException) {
            fail(failure)
        } catch (failure: CameraNotAvailableException) {
            fail(failure)
        } catch (failure: FatalException) {
            fail(failure)
        } catch (failure: SecurityException) {
            fail(failure)
        }
    }

    private fun stopRendering(): FatalException? {
        val active = running ?: return null
        running = null
        surface?.suspendRendering()
        try {
            active.session.pause()
            return null
        } catch (failure: FatalException) {
            return failure
        } finally {
            experience.update { updateTracking(TrackingStatus.INTERRUPTED) }
        }
    }

    private fun releaseSession(advanceWhenClosed: Boolean = false) {
        stopRendering()?.let { Log.w("NightSphereAR", "AR session could not pause", it) }
        val invalid = session ?: return
        session = null
        surface = null
        experience.resetWorld()
        closingSession = true
        // Closing the native session can block while it releases its resources.
        Thread({
            try {
                invalid.close()
            } catch (failure: FatalException) {
                Log.w("NightSphereAR", "AR session could not close", failure)
            } finally {
                activity.runOnUiThread {
                    closingSession = false
                    if (retryWhenClosed || advanceWhenClosed) {
                        retryWhenClosed = false
                        advance()
                    }
                }
            }
        }, "Night Sphere ARCore close").start()
    }

    private fun fail(error: Exception) {
        releaseSession()
        installPending = false
        Log.w("NightSphereAR", "AR session stopped", error)
        val failurePhase = when (error) {
            is UnavailableDeviceNotCompatibleException -> ArEntryPhase.UNSUPPORTED
            is UnavailableUserDeclinedInstallationException -> ArEntryPhase.INSTALL_DECLINED
            is UnavailableApkTooOldException, is UnavailableArcoreNotInstalledException ->
                ArEntryPhase.SERVICE_UNAVAILABLE
            is UnavailableSdkTooOldException -> ArEntryPhase.APP_UPDATE_REQUIRED
            is CameraNotAvailableException -> ArEntryPhase.CAMERA_UNAVAILABLE
            is SecurityException -> ArEntryPhase.CAMERA_SETTINGS
            else -> ArEntryPhase.SESSION_FAILED
        }
        // Settings can grant a missing permission. Other failures require an explicit retry.
        if (error !is SecurityException) sessionFailure = failurePhase
        phase = failurePhase
    }

    private companion object {
        const val CAMERA_REQUESTED = "requested"
    }
}
