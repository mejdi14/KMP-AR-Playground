package com.mejdi14.kmp_ar_playground

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private enum class Panel { HOME, SHOW, PRESET, CLEAN }
private enum class Confirm(val action: String) {
    CLEAR("Clear current skyline"), REPLACE("Replace saved skyline"), DELETE("Delete saved skyline")
}

@Composable
internal fun BoxScope.SkylineControls(
    scene: AndroidExperienceSnapshot,
    state: AndroidNightSphereState,
    surface: AndroidArSurface,
    onPrivacy: () -> Unit,
) {
    LaunchedEffect(state) {
        val scale = coroutineContext[MotionDurationScale]
        snapshotFlow { scale?.scaleFactor == 0f }.collect { state.reduceMotion(it) }
    }
    var panel by remember(scene.mode) {
        mutableStateOf(if (scene.scanPhase == ScanPhase.REVEALING) Panel.CLEAN else Panel.HOME)
    }
    var confirm by remember(scene.mode) { mutableStateOf<Confirm?>(null) }
    val context = LocalContext.current.applicationContext
    val store = remember(context) { AndroidPreset(context.noBackupFilesDir) }
    val scope = rememberCoroutineScope()
    var slot by remember { mutableStateOf<SavedScene?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun fileAction(success: String = "", operation: () -> Unit = {}) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                slot = withContext(Dispatchers.IO) {
                    operation()
                    store.read()
                }
                message = success
            } catch (_: java.io.IOException) {
                message = "Couldn’t access local storage. Try again."
                slot = null
            } finally {
                busy = false
            }
        }
    }
    fun save() {
        val preset = state.update { capturePreset() }
        if (preset == null) message = "Lock a landmark near the horizon first."
        else fileAction("Skyline saved on this device.") { store.save(preset) }
    }
    val editing = scene.roofGuide || scene.spillGuide != null
    val choosing = scene.aligning || scene.mode == InteractionMode.AIMING
    fun center() = state.aimAt(0.5f, 0.5f, surface.currentViewport(), System.nanoTime())
    BackHandler(choosing || editing || panel != Panel.HOME || scene.mode == InteractionMode.ADJUSTING) {
        when {
            editing -> state.guides()
            panel != Panel.HOME -> panel = Panel.HOME
            else -> state.cancelEdit()
        }
    }
    if (panel == Panel.CLEAN && scene.scanPhase == null) {
        Box(Modifier.fillMaxSize().semantics {
            onClick("Show controls") { panel = Panel.HOME; true }
        }.pointerInput(Unit) { detectTapGestures { panel = Panel.HOME } })
        return
    }
    if (scene.scanPhase != null && scene.tracking == TrackingStatus.TRACKING && panel != Panel.PRESET) {
        ScanControls(scene, state, surface, onShowControls = { panel = Panel.HOME }) {
            panel = Panel.PRESET
            fileAction()
        }
        return
    }
    if (choosing || editing) {
        Box(Modifier.fillMaxSize().pointerInput(scene.mode, scene.aligning, scene.roofGuide, scene.selected, scene.spillGuide) {
            detectTapGestures {
                val viewport = surface.currentViewport()
                if (size.width == viewport.width && size.height == viewport.height) {
                    state.aimAt(it.x / size.width, it.y / size.height, viewport, System.nanoTime())
                }
            }
        })
        Canvas(Modifier.align(Alignment.Center).size(28.dp)) {
            for (color in listOf(Color.Black, Color.White)) {
                val stroke = (if (color == Color.Black) 4.dp else 2.dp).toPx()
                drawLine(color, Offset(0f, center.y), Offset(size.width, center.y), stroke)
                drawLine(color, Offset(center.x, 0f), Offset(center.x, size.height), stroke)
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp)) {
        val landscape = maxWidth > maxHeight
        val dock = if (landscape) Modifier.align(Alignment.CenterEnd).widthIn(max = maxWidth * .42f)
            else Modifier.align(Alignment.BottomCenter).heightIn(max = maxHeight * .42f).widthIn(max = 440.dp)
        Surface(dock, color = Color(0xF2111824), shape = MaterialTheme.shapes.large) {
            key(panel, scene.mode, scene.aligning, scene.roofGuide, scene.spillGuide) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (scene.tapFailed) Notice("Couldn’t place there. Hold steady and try again.")
                    when {
                        choosing -> {
                            Notice(if (scene.aligning) "Tap the original landmark before any elevation adjustment."
                                else "Tap a skyline landmark to place the sphere.")
                            Actions {
                                Button(onClick = ::center) { Text("Use center") }
                                Action("Cancel") { state.cancelEdit() }
                            }
                        }
                        editing -> Editor(scene, state, ::center)
                        panel == Panel.PRESET -> {
                            Actions {
                                Action("Done") { panel = Panel.HOME }
                                if (slot == null && !busy) Action("Retry") { fileAction() }
                            }
                            Text("One local skyline • No camera images")
                            if (busy) Notice("Accessing local skyline…")
                            else {
                                if (message.isNotBlank()) Notice(message)
                                slot?.let { saved ->
                                    when {
                                        !saved.exists -> Text("No saved skyline")
                                        saved.preset == null -> Text("Unreadable or incompatible save")
                                        else -> Text("Restore by tapping your original landmark. This replaces the current scene.")
                                    }
                                    Actions {
                                        if (scene.mode == InteractionMode.LOCKED) {
                                            if (saved.exists) Action("Replace") { confirm = Confirm.REPLACE }
                                            else Action("Save") { save() }
                                        }
                                        saved.preset?.let {
                                            Action("Restore", scene.tracking == TrackingStatus.TRACKING) {
                                                if (state.align(it)) panel = Panel.HOME
                                            }
                                        }
                                        if (saved.exists) Action("Delete") { confirm = Confirm.DELETE }
                                    }
                                }
                            }
                        }
                        panel == Panel.SHOW -> ShowControls(scene, state) { panel = Panel.HOME }
                        scene.tracking != TrackingStatus.TRACKING -> {
                            Notice(requireNotNull(scene.tracking.guidance()))
                            if (scene.placement != null) Action("Clear placement") { confirm = Confirm.CLEAR }
                            else if (scene.mode == InteractionMode.RECOVERING) Action("Cancel") { state.cancelEdit() }
                        }
                        scene.mode == InteractionMode.ADJUSTING -> PlacementControls(scene, state)
                        else -> {
                            val locked = scene.mode == InteractionMode.LOCKED
                            Notice(if (locked) "Skyline locked • Tap in clean view to return" else "Choose a skyline location")
                            Actions {
                                if (locked) {
                                    Button(onClick = { panel = Panel.CLEAN }) { Text("Clean view") }
                                    Action("Display") { panel = Panel.SHOW }
                                    Action("Roofline") { state.guides(roof = true) }
                                    Action("Façade") { state.guides(spill = SpillSurface.FACADE) }
                                    Action("Pavement") { state.guides(spill = SpillSurface.PAVEMENT) }
                                    Action("Realign") { state.align() }
                                    Action("Unlock") { state.update { beginAdjusting() } }
                                    Action("Clear") { confirm = Confirm.CLEAR }
                                } else Button(onClick = { state.update { beginAiming() } }) { Text("Aim") }
                                Action("Preset") { panel = Panel.PRESET; fileAction() }
                                Action("ARCore privacy", click = onPrivacy)
                            }
                        }
                    }
                }
            }
        }
    }
    confirm?.let { choice ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(choice.action + "?") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    when (choice) {
                        Confirm.REPLACE -> save()
                        Confirm.DELETE -> fileAction("Deleted.") { store.delete() }
                        Confirm.CLEAR -> state.resetWorld()
                    }
                }) { Text("Confirm") }
            }, dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } })
    }
}

@Composable
private fun BoxScope.ScanControls(
    scene: AndroidExperienceSnapshot,
    state: AndroidNightSphereState,
    surface: AndroidArSurface,
    onShowControls: () -> Unit,
    onPreset: () -> Unit,
) {
    val phase = scene.scanPhase ?: return
    if (phase == ScanPhase.REVEALING) {
        Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onShowControls() } })
    }
    if (phase == ScanPhase.CHOOSING) {
        Box(Modifier.fillMaxSize().pointerInput(state, surface) {
            detectTapGestures { point ->
                val view = surface.currentViewport()
                if (size.width == view.width && size.height == view.height) {
                    state.aimAt(point.x / size.width, point.y / size.height, view, System.nanoTime())
                }
            }
        })
    }
    Surface(Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(12.dp),
        shape = MaterialTheme.shapes.extraLarge, color = Color.Black.copy(alpha = .55f)) {
        Column(Modifier.padding(14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            when (phase) {
                ScanPhase.MAPPING -> {
                    Text("Mapping skyline    " + scene.scanPercent + "%")
                    LinearProgressIndicator(progress = { scene.scanPercent / 100f },
                        modifier = Modifier.padding(top = 8.dp).width(185.dp), color = Color.White)
                }
                ScanPhase.WEAK -> Text("Frame more lit roof edges and hold steady, or place manually.")
                ScanPhase.REVEALING -> Text("✓  Position locked · Tap for controls", color = Color(0xff70ffdc))
                else -> Text(if (scene.tapFailed) "Tap a numbered circle or sphere" else "Tap a location")
            }
        }
    }
    if (phase != ScanPhase.REVEALING) {
        Surface(Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(10.dp),
            color = Color.Black.copy(alpha = .68f), shape = MaterialTheme.shapes.extraLarge) {
            Actions {
                Action("Rescan") { state.rescan() }
                Action("Aim manually") { state.update { beginAiming() } }
                Action("Preset", click = onPreset)
            }
        }
    }
}

@Composable
private fun Notice(value: String) {
    Text(value, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleSmall)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Actions(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), content = content)
}

@Composable
private fun Action(label: String, enabled: Boolean = true, click: () -> Unit) {
    TextButton(onClick = click, enabled = enabled) { Text(label) }
}

@Composable
private fun Control(label: String, value: Double, range: ClosedFloatingPointRange<Float>, unit: String = "m",
                    finish: (() -> Unit)? = null, change: (Double) -> Unit) {
    val reading = "${value.roundToInt()} $unit"
    Text("$label  $reading")
    val slider = remember(range) { SliderState(value.toFloat(), trackRange = range) }
    slider.value = value.toFloat()
    Slider(slider, { change(it.roundToInt().toDouble()) },
        Modifier.semantics { contentDescription = label; stateDescription = reading },
        onValueChangeFinished = finish)
}

@Composable
private fun PlacementControls(scene: AndroidExperienceSnapshot, state: AndroidNightSphereState) {
    val p = scene.placement!!.parameters
    var overlap by remember { mutableStateOf(false) }
    fun adjust(distance: Double = p.distanceMeters, diameter: Double = p.diameterMeters,
               elevation: Double = p.elevationOffsetMeters) {
        overlap = !state.update {
            PlacementParameters.create(distance, diameter, elevation)?.let { placement?.adjusted(it) }
                ?.let(::updatePlacement) == true
        }
    }
    Actions {
        Button(onClick = { state.update { lock() } }) { Text("Lock") }
        Action("Cancel") { state.cancelEdit() }
    }
    if (overlap) Notice("Try a greater distance or a smaller diameter.")
    Control("Diameter", p.diameterMeters, 5f..500f) { adjust(diameter = it) }
    Control("Distance", p.distanceMeters, 25f..2000f) { adjust(distance = it) }
    Control("Elevation", p.elevationOffsetMeters, -250f..250f) { adjust(elevation = it) }
}

@Composable
private fun ShowControls(scene: AndroidExperienceSnapshot, state: AndroidNightSphereState, done: () -> Unit) {
    val options = scene.settings
    fun settings(bloom: Double = options.bloomStrength, spill: Double = options.spillStrength,
                 reduce: Boolean = options.reducedMotion) {
        state.update {
            if (mode == InteractionMode.LOCKED) {
                settings = NightSphereSettings.create(bloom, spill, reduce) ?: return@update
            }
        }
    }
    Actions {
        Action("Done", click = done)
        Action("Blue character", scene.style != NightSphereStyle.BLUE_CHARACTER) {
            state.update { if (mode == InteractionMode.LOCKED) style = NightSphereStyle.BLUE_CHARACTER }
        }
        Action("Light show", scene.style != NightSphereStyle.LIGHT_SHOW) {
            state.update { if (mode == InteractionMode.LOCKED) style = NightSphereStyle.LIGHT_SHOW }
        }
    }
    Notice(if (scene.style == NightSphereStyle.BLUE_CHARACTER) "Blue character" else "60-second light show")
    Actions {
        Action(if (scene.paused) "Resume" else "Pause") { state.setPaused(!scene.paused) }
        Action("Restart") { state.restart() }
    }
    Actions {
        Text(if (scene.systemReducedMotion) "Reduced motion (system)" else "Reduced motion")
        Switch(options.reducedMotion || scene.systemReducedMotion, { settings(reduce = it) },
            Modifier.semantics { contentDescription = "Reduced motion" }, enabled = !scene.systemReducedMotion)
    }
    Control("Bloom", options.bloomStrength * 100, 0f..100f, "%") { settings(bloom = it / 100) }
    Control("Spill", options.spillStrength * 100, 0f..100f, "%") { settings(spill = it / 100) }
    Text("Mark a façade or pavement to receive spill.")
}

@Composable
private fun Editor(scene: AndroidExperienceSnapshot, state: AndroidNightSphereState, center: () -> Unit) {
    val target = scene.spillGuide
    val line = scene.roofline
    val index = scene.selected
    val full = index < 0 && line.count == Roofline.MAX_POINTS
    Notice(when {
        target == SpillSurface.FACADE -> "Tap the center of the façade"
        target == SpillSurface.PAVEMENT -> "Tap the center of the pavement"
        index >= 0 -> "Tap to move corner ${index + 1} of ${line.count}"
        full -> "Roofline full • Select a corner to edit"
        else -> "Trace roof left to right • ${line.count} corners"
    })
    Actions {
        Action("Done") { state.guides() }
        Action("Use center", target != null || !full, center)
    }
    if (target == null) {
        fun select(i: Int) = state.guides(roof = true, selected = i)
        Actions {
            Action("Previous", line.count > 0) { select(if (index <= 0) line.count - 1 else index - 1) }
            Action("Next", line.count > 0) { select((index + 1) % line.count) }
            Action("Append", index >= 0) { select(-1) }
            Action("Remove", index >= 0) {
                state.update { roofline.removing(index)?.let(::setRoofline) }
                select(-1)
            }
            Action("Undo", scene.canUndoRoofline) { state.update { undoRoofline() }; select(-1) }
            Action("Clear roof", line.count > 0) { state.update { setRoofline(roofline.cleared()) }; select(-1) }
        }
        // Commit once per drag so Undo restores the previous range in a single step.
        var range by remember(line) { mutableStateOf(line.depthMeters) }
        Control("Roof distance", range, 5f..2000f, finish = {
            state.update { roofline.adjusted(range)?.let(::setRoofline) }
        }) { range = it }
    } else {
        val patch = (if (target == SpillSurface.FACADE) scene.facade else scene.pavement) ?: return
        fun adjust(distance: Double = patch.distanceMeters, width: Double = patch.widthDegrees,
                   height: Double = patch.heightDegrees) {
            state.update { patch.adjusted(distance, width, height)?.let { setRecipient(target, it) } }
        }
        Control("Width", patch.widthDegrees, 1f..35f, "°") { adjust(width = it) }
        Control("Height", patch.heightDegrees, 1f..35f, "°") { adjust(height = it) }
        Control("Surface distance", patch.distanceMeters, 25f..2000f) { adjust(distance = it) }
        Action("Remove region") { state.update { setRecipient(target, null) } }
    }
}
