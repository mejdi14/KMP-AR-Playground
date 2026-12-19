package com.mejdi14.kmp_ar_playground

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

@Composable
internal fun AndroidNightSphereScreen(
    phase: ArEntryPhase,
    surface: AndroidArSurface?,
    experience: AndroidExperienceSnapshot,
    onStartOrRetry: () -> Unit,
    onRequestCamera: () -> Unit,
    onOpenSettings: () -> Unit,
    onAim: () -> Unit,
    onTap: (Float, Float) -> Unit,
    onLock: () -> Unit,
    onAdjust: () -> Unit,
    onCancel: () -> Unit,
    onReset: () -> Unit,
) {
    var showPrivacy by rememberSaveable { mutableStateOf(false) }
    MaterialTheme(colorScheme = darkColorScheme()) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (phase == ArEntryPhase.LIVE && surface != null) {
                AndroidView(factory = { surface }, modifier = Modifier.fillMaxSize())
                if (experience.mode == InteractionMode.AIMING) {
                    Box(
                        Modifier.fillMaxSize().pointerInput(onTap) {
                            detectTapGestures { point ->
                                if (size.width > 0 && size.height > 0) {
                                    onTap(point.x / size.width, point.y / size.height)
                                }
                            }
                        },
                    )
                    Text("+", Modifier.align(Alignment.Center), color = Color.White)
                }

                Column(
                    Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Surface(color = Color.Black.copy(alpha = 0.78f), shape = MaterialTheme.shapes.medium) {
                        Column(
                            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(experience.statusText(), textAlign = TextAlign.Center)
                            PlacementControls(experience, onAim, onTap, onLock, onAdjust, onCancel, onReset)
                        }
                    }
                    TextButton(onClick = { showPrivacy = true }) { Text("ARCore privacy") }
                }
            } else {
                EntryScreen(
                    phase,
                    onStartOrRetry,
                    onRequestCamera,
                    onOpenSettings,
                    onPrivacy = { showPrivacy = true },
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }

        if (showPrivacy) ArPrivacyNotice(onDismiss = { showPrivacy = false })
    }
}

@Composable
private fun PlacementControls(
    experience: AndroidExperienceSnapshot,
    onAim: () -> Unit,
    onTap: (Float, Float) -> Unit,
    onLock: () -> Unit,
    onAdjust: () -> Unit,
    onCancel: () -> Unit,
    onReset: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        when (experience.mode) {
            InteractionMode.SCANNING ->
                Button(onClick = onAim, enabled = experience.tracking == TrackingStatus.TRACKING) { Text("Aim") }
            InteractionMode.AIMING -> {
                Button(onClick = { onTap(0.5f, 0.5f) }) { Text("Place at center") }
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
            InteractionMode.ADJUSTING -> {
                Button(onClick = onLock) { Text("Lock") }
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
            InteractionMode.LOCKED -> {
                Button(onClick = onAdjust) { Text("Unlock") }
                TextButton(onClick = onReset) { Text("Clear") }
            }
            InteractionMode.RECOVERING -> {
                if (experience.placement != null) {
                    TextButton(onClick = onReset) { Text("Clear placement") }
                } else {
                    TextButton(onClick = onCancel) { Text("Cancel aiming") }
                }
            }
            InteractionMode.RESETTING -> Unit
        }
    }
}

private fun AndroidExperienceSnapshot.statusText(): String = when {
    tracking == TrackingStatus.INITIALIZING -> "Starting tracking…"
    tracking == TrackingStatus.INTERRUPTED -> "Camera paused"
    tracking != TrackingStatus.TRACKING -> "Tracking limited. Move slowly toward a well-lit landmark."
    else -> when (mode) {
        InteractionMode.SCANNING -> "Choose a skyline location"
        InteractionMode.AIMING -> "Tap a landmark or place at the center"
        InteractionMode.ADJUSTING -> "Sphere positioned"
        InteractionMode.LOCKED -> "Sphere locked to the skyline"
        InteractionMode.RECOVERING -> "Recovering tracking…"
        InteractionMode.RESETTING -> "Clearing placement…"
    }
}

@Composable
private fun EntryScreen(
    phase: ArEntryPhase,
    onStartOrRetry: () -> Unit,
    onRequestCamera: () -> Unit,
    onOpenSettings: () -> Unit,
    onPrivacy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val message = when (phase) {
        ArEntryPhase.CHECKING_SUPPORT -> "Checking device support…"
        ArEntryPhase.UNSUPPORTED -> "This device cannot run the Night Sphere camera. A supported ARCore device is required."
        ArEntryPhase.SUPPORT_CHECK_FAILED -> "Could not check ARCore support. Check your connection and try again."
        ArEntryPhase.INTRO -> "Use the live camera to place Night Sphere in your skyline. Tracking uses Google Play Services for AR."
        ArEntryPhase.CAMERA_PERMISSION -> "Allow camera access to see the skyline and track its position as you move."
        ArEntryPhase.CAMERA_RATIONALE -> "Camera access was declined. Night Sphere uses the live view to keep the sphere fixed in the skyline."
        ArEntryPhase.CAMERA_SETTINGS -> "To open the AR camera, allow camera access for Night Sphere in Settings."
        ArEntryPhase.INSTALLING -> "Waiting for Google Play Services for AR…"
        ArEntryPhase.INSTALL_DECLINED -> "Night Sphere needs Google Play Services for AR. Try again when you’re ready to install it."
        ArEntryPhase.SERVICE_UNAVAILABLE -> "Google Play Services for AR needs to be installed or updated."
        ArEntryPhase.APP_UPDATE_REQUIRED -> "Update Night Sphere to work with this version of Google Play Services for AR."
        ArEntryPhase.CAMERA_UNAVAILABLE -> "The camera is unavailable. Close other apps that use it and try again."
        ArEntryPhase.SESSION_FAILED -> "The AR camera could not start. Try again."
        ArEntryPhase.LIVE -> "Starting the AR camera…"
    }
    Column(
        modifier.safeDrawingPadding().widthIn(max = 420.dp)
            .verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Night Sphere", style = MaterialTheme.typography.headlineMedium)
        Text(message, textAlign = TextAlign.Center)
        when (phase) {
            ArEntryPhase.INTRO -> Button(onClick = onStartOrRetry) { Text("Open camera") }
            ArEntryPhase.CAMERA_PERMISSION, ArEntryPhase.CAMERA_RATIONALE ->
                Button(onClick = onRequestCamera) { Text("Allow camera") }
            ArEntryPhase.CAMERA_SETTINGS -> Button(onClick = onOpenSettings) { Text("Open Settings") }
            ArEntryPhase.SUPPORT_CHECK_FAILED, ArEntryPhase.INSTALL_DECLINED,
            ArEntryPhase.SERVICE_UNAVAILABLE, ArEntryPhase.CAMERA_UNAVAILABLE, ArEntryPhase.SESSION_FAILED ->
                Button(onClick = onStartOrRetry) { Text("Try again") }
            else -> Unit
        }
        TextButton(onClick = onPrivacy) { Text("About ARCore and privacy") }
    }
}

@Composable
private fun ArPrivacyNotice(onDismiss: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ARCore privacy") },
        text = {
            Column {
                Text("Night Sphere uses Google Play Services for AR (ARCore) to process camera and motion data for tracking. Google provides ARCore under its privacy policy.")
                TextButton(onClick = { uriHandler.openUri("https://play.google.com/store/apps/details?id=com.google.ar.core") }) {
                    Text("Google Play Services for AR")
                }
                TextButton(onClick = { uriHandler.openUri("https://policies.google.com/privacy") }) {
                    Text("Google Privacy Policy")
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}
