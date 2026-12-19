package com.mejdi14.kmp_ar_playground

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

class MainActivity : ComponentActivity() {
    private lateinit var arHost: AndroidArHost
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        arHost.refreshPermission()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        arHost = AndroidArHost(
            this,
            AndroidNightSphereState(),
            launchRequested = savedInstanceState?.getBoolean(LAUNCH_REQUESTED) == true,
            installPending = savedInstanceState?.getBoolean(INSTALL_PENDING) == true,
        )

        setContent {
            val experience by arHost.experience.snapshot.collectAsState()
            AndroidNightSphereScreen(
                phase = arHost.phase,
                surface = arHost.surface,
                experience = experience,
                onStartOrRetry = arHost::retry,
                onRequestCamera = ::requestCameraPermission,
                onOpenSettings = ::openAppSettings,
                onAim = { arHost.experience.update { beginAiming() } },
                onTap = { x, y ->
                    arHost.surface?.let {
                        arHost.experience.aimAt(x, y, it.currentViewport(), System.nanoTime())
                    }
                },
                onLock = { arHost.experience.update { lock() } },
                onAdjust = { arHost.experience.update { beginAdjusting() } },
                onCancel = { arHost.experience.update { cancel() } },
                onReset = arHost.experience::resetWorld,
            )
        }
    }

    override fun onResume() {
        super.onResume()
        arHost.resume()
    }

    override fun onPause() {
        arHost.pause()
        super.onPause()
    }

    override fun onDestroy() {
        arHost.destroy()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(LAUNCH_REQUESTED, arHost.launchRequested)
        outState.putBoolean(INSTALL_PENDING, arHost.installPending)
        super.onSaveInstanceState(outState)
    }

    private fun requestCameraPermission() {
        arHost.recordPermissionRequest()
        cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun openAppSettings() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private companion object {
        const val LAUNCH_REQUESTED = "night_sphere_launch_requested"
        const val INSTALL_PENDING = "night_sphere_install_pending"
    }
}
