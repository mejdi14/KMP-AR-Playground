package com.mejdi14.kmp_ar_playground

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

@Composable
internal fun FormaViewer(activity: ComponentActivity, onBack: () -> Unit) {
    fun permitted() = activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(permitted()) }
    var requested by rememberSaveable { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var settingsUnavailable by remember { mutableStateOf(false) }
    var mode by rememberSaveable { mutableStateOf(FormaTrackingMode.TWO_CODES) }
    var tracked by remember { mutableStateOf<FormaTracking?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        failure = null
    }
    fun request() {
        requested = true
        permission.launch(Manifest.permission.CAMERA)
    }

    LaunchedEffect(Unit) { if (!granted && !requested) request() }
    DisposableEffect(activity) {
        val observer = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                val allowed = permitted()
                if (allowed != granted) failure = null
                granted = allowed
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }

    Box(Modifier.fillMaxSize().background(Ink)) {
        if (granted && failure == null) {
            AndroidView(
                factory = { context ->
                    FormaCameraView(
                        context, activity.lifecycle,
                        onTracking = { sourceMode, pose -> if (sourceMode == mode) tracked = pose },
                        onFailure = {
                            granted = permitted()
                            failure = it
                            tracked = null
                        },
                    )
                },
                modifier = Modifier.fillMaxSize(),
                update = { it.setTrackingMode(mode) },
            )
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(
                Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Ink.copy(alpha = 0.75f), Color.Transparent)))
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) { Wordmark(32, Paper) }
                CameraButton("Close", onBack)
            }
            if (!granted || failure != null) {
                Column(
                    Modifier.weight(1f).align(Alignment.CenterHorizontally).widthIn(max = 440.dp)
                        .verticalScroll(rememberScrollState()).padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                ) {
                    if (!granted) {
                        Announcement("Allow camera access to scan the product photo. Camera images stay on this phone.")
                        CameraButton("Allow camera", ::request)
                        if (settingsUnavailable) {
                            Announcement("Open this app’s permissions in Android Settings and allow the camera.")
                        } else {
                            CameraButton("Open settings") {
                                val uri = Uri.fromParts("package", activity.packageName, null)
                                try {
                                    activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
                                } catch (_: ActivityNotFoundException) {
                                    settingsUnavailable = true
                                }
                            }
                        }
                    } else {
                        Announcement(failure.orEmpty())
                        CameraButton("Try again") { failure = null }
                    }
                }
            } else {
                Box(
                    Modifier.weight(1f).fillMaxWidth().padding(16.dp),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Column(
                        Modifier.widthIn(max = 396.dp).fillMaxWidth()
                            .background(Ink.copy(alpha = 0.92f), RoundedCornerShape(24.dp))
                            .verticalScroll(rememberScrollState()).padding(10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Announcement(trackingMessage(mode, tracked))
                        FormaOptions(FormaTrackingMode.entries, mode, ::modeLabel, { next ->
                            if (next != mode) {
                                tracked = null
                                mode = next
                            }
                        }, dark = true)
                    }
                }
            }
        }
    }
}

private fun modeLabel(mode: FormaTrackingMode) = when (mode) {
    FormaTrackingMode.TWO_CODES -> "Two codes"
    FormaTrackingMode.ONE_CODE -> "One code"
    FormaTrackingMode.SCREEN_LOCK -> "Screen lock"
}

private fun trackingMessage(mode: FormaTrackingMode, pose: FormaTracking?): String {
    if (pose == null) return when (mode) {
        FormaTrackingMode.TWO_CODES -> "Frame both black codes on Phone 1."
        FormaTrackingMode.ONE_CODE -> "Frame either black code on Phone 1."
        FormaTrackingMode.SCREEN_LOCK -> "Show both codes on Phone 1 and frame the whole photo."
    }
    val source = when (pose.markerCount) {
        0 -> "Photo details"
        1 -> "One code"
        else -> "Two codes"
    }
    val status = "${pose.product.name} · $source"
    return if (mode == FormaTrackingMode.SCREEN_LOCK && pose.markerCount == 2) {
        if (pose.canHideCodes) {
            "$status. Screen lock ready. Choose No codes on Phone 1."
        } else {
            "$status. Keep both codes visible. Hold steady and reduce glare."
        }
    } else status
}

@Composable
private fun Announcement(message: String) {
    Text(
        message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = Paper, fontSize = 17.sp, textAlign = TextAlign.Center, lineHeight = 1.35.em,
    )
}

@Composable
private fun CameraButton(text: String, onClick: () -> Unit) {
    Box(
        Modifier.background(Paper, RoundedCornerShape(28.dp)).clickable(role = Role.Button, onClick = onClick)
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 20.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, lineHeight = 1.3.em)
    }
}
