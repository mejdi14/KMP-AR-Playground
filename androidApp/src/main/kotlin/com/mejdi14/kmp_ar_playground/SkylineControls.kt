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

private val Amber = Color(0xffffb34d)

private enum class Panel { HOME, SHOW, PRESET, CLEAN }
private enum class Confirm(val action: String) {
    CLEAR("Clear all models and restart scanning"), REMOVE("Remove selected model"),
    REPLACE("Replace saved skyline"), DELETE("Delete saved skyline")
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
        mutableStateOf(if (scene.scanPhase == BlueprintPhase.REVEALING) Panel.CLEAN else Panel.HOME)
    }
    var confirm by remember(scene.mode, scene.model) { mutableStateOf<Confirm?>(null) }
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
    fun center() = state.aimAt(0.5f, 0.5f, surface.currentViewport(), System.nanoTime(), scene.alignmentRevision)
    BackHandler(choosing || editing || scene.addingModel || panel != Panel.HOME || scene.mode == InteractionMode.ADJUSTING) {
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
    if (panel == Panel.SHOW) Text("+", Modifier.align(Alignment.Center), color = Color.Yellow)
    if (choosing || editing) {
        Box(Modifier.fillMaxSize().pointerInput(scene.mode, scene.alignmentRevision, scene.roofGuide, scene.selected, scene.spillGuide) {
            detectTapGestures {
                val viewport = surface.currentViewport()
                if (size.width == viewport.width && size.height == viewport.height) {
                    state.aimAt(it.x / size.width, it.y / size.height, viewport, System.nanoTime(), scene.alignmentRevision)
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
            key(panel, scene.mode, scene.model, scene.aligning, scene.roofGuide, scene.spillGuide) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (panel == Panel.HOME && !editing && !scene.aligning && scene.mode != InteractionMode.RECOVERING) {
                        ModelPicker(scene, state)
                    }
                    if (scene.tapFailed) Notice(
                        if (scene.mode == InteractionMode.AIMING && !scene.aligning)
                            "Couldn’t place there. Hold steady and tap the ground, below the horizon."
                        else "Couldn’t place there. Hold steady and try again."
                    )
                    when {
                        choosing -> {
                            Notice(if (scene.aligning) "Tap the original landmark."
                                else "Tap the ground to place ${scene.model.title}.")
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
                            Notice(scene.trackingHint ?: requireNotNull(scene.tracking.guidance()))
                            if (scene.addingModel || (scene.mode == InteractionMode.RECOVERING && scene.modelCount == 0)) {
                                Action("Cancel") { state.cancelEdit() }
                            }
                            if (scene.modelCount > 0) Action("Clear all") { confirm = Confirm.CLEAR }
                        }
                        scene.mode == InteractionMode.ADJUSTING -> PlacementControls(scene, state)
                        else -> {
                            val locked = scene.mode == InteractionMode.LOCKED
                            Notice(if (locked) "${scene.model.title} selected • Tap in clean view to return"
                                else "Choose a spot on the ground")
                            Actions {
                                if (locked) {
                                    Button(onClick = { panel = Panel.CLEAN }) { Text("Clean view") }
                                    Action(if (scene.model == SkylineModel.SPHERE) "Display" else "Graphics") { panel = Panel.SHOW }
                                    Action("Building in front") { state.guides(roof = true) }
                                    if (scene.model == SkylineModel.SPHERE) {
                                        Action("Façade") { state.guides(spill = SpillSurface.FACADE) }
                                        Action("Pavement") { state.guides(spill = SpillSurface.PAVEMENT) }
                                    }
                                    if (scene.modelCount == 1) Action("Realign") { state.align() }
                                    Action("Unlock") { state.update { if (selectedModel == scene.model) beginAdjusting() } }
                                    if (scene.modelCount > 1) {
                                        Action("Remove ${scene.model.title}") { confirm = Confirm.REMOVE }
                                    }
                                    Action("Clear all") { confirm = Confirm.CLEAR }
                                } else {
                                    Button(onClick = { state.rescan() }) { Text("Scan the buildings") }
                                    Action("Aim") { state.update { beginAiming() } }
                                }
                                if (scene.modelCount <= 1) Action("Preset") { panel = Panel.PRESET; fileAction() }
                                Action("ARCore privacy", click = onPrivacy)
                            }
                            if (scene.modelCount > 1) {
                                Text("Presets and realignment require a single model.", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
    confirm?.let { choice ->
        val action = if (choice == Confirm.REMOVE) "Remove ${scene.model.title}" else choice.action
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("$action?") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    when (choice) {
                        Confirm.REPLACE -> save()
                        Confirm.DELETE -> fileAction("Deleted.") { store.delete() }
                        Confirm.CLEAR -> state.resetWorld()
                        Confirm.REMOVE -> state.removeSelectedModel(scene.model)
                    }
                }) { Text("Confirm") }
            }, dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } })
    }
}

@Composable
private fun ModelPicker(scene: AndroidExperienceSnapshot, state: AndroidNightSphereState) {
    if (scene.mode == InteractionMode.ADJUSTING) {
        Text("Adjust ${scene.model.title}", style = MaterialTheme.typography.titleSmall)
    } else {
        Actions {
            for (model in SkylineModel.entries) {
                val label = when {
                    model in scene.failedModels && scene.placementFor(model) != null -> "Retry ${model.title}"
                    scene.modelCount == 0 || model == scene.model -> model.title
                    scene.placementFor(model) == null -> "Add ${model.title}"
                    else -> "Select ${model.title}"
                }
                FilterChip(selected = model == scene.model, onClick = { state.selectModel(model) },
                    label = { Text(label) })
            }
        }
    }
    if (scene.model == SkylineModel.UNIT01 || scene.placementFor(SkylineModel.UNIT01) != null) {
        Text("3D model by lefort on Sketchfab, CC BY 4.0", style = MaterialTheme.typography.labelSmall)
    }
    for (model in scene.failedModels) {
        Notice("Couldn’t load ${model.title}.")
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
    val report = scene.scanReport
    val choosing = phase == BlueprintPhase.CHOOSING || phase == BlueprintPhase.WEAK
    if (phase == BlueprintPhase.REVEALING) {
        Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onShowControls() } })
    }
    if (choosing) {
        Box(Modifier.fillMaxSize().pointerInput(state, surface, scene.alignmentRevision) {
            detectTapGestures { point ->
                val view = surface.currentViewport()
                if (size.width == view.width && size.height == view.height) {
                    state.aimAt(point.x / size.width, point.y / size.height, view, System.nanoTime(), scene.alignmentRevision)
                }
            }
        })
    }
    val ink = Color(0xff0a121f)
    Surface(Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(12.dp),
        shape = MaterialTheme.shapes.extraLarge, color = ink.copy(alpha = .72f)) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Notice(if (choosing && scene.tapFailed) "That’s above the horizon. Tap lower, on the ground." else report.status)
            if (report.readout.isNotEmpty()) Text(report.readout, color = Amber)
        }
    }
    if (phase == BlueprintPhase.REVEALING) return
    Surface(Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(10.dp).widthIn(max = 420.dp),
        color = ink.copy(alpha = .82f), shape = MaterialTheme.shapes.extraLarge) {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ModelPicker(scene, state)
            if (choosing) {
                Button(onClick = {
                    if (report.offersSpot) state.takeOffer(System.nanoTime() / 1e9, scene.alignmentRevision)
                    else state.aimAt(.5f, .5f, surface.currentViewport(), System.nanoTime(), scene.alignmentRevision)
                }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(Amber, ink)) {
                    Text(if (report.offersSpot) "Place here" else "Place at center")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Your floor · ${report.floor}")
                        Text(report.basis, style = MaterialTheme.typography.bodySmall)
                    }
                    for ((sign, step, label) in listOf(Triple("−", -1, "One floor lower"), Triple("+", 1, "One floor higher"))) {
                        TextButton(onClick = { state.correctFloor(report.floor + step) },
                            modifier = Modifier.semantics { contentDescription = label }) { Text(sign) }
                    }
                }
            }
            Actions {
                if (choosing) Action("Rescan") { state.rescan() }
                Action("Skip scan") { state.skipScan() }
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
    fun adjust(distance: Double = p.distanceMeters, diameter: Double = p.diameterMeters) {
        overlap = !state.update {
            if (selectedModel != scene.model) return@update false
            PlacementParameters.onGround(distance, diameter)?.let { placement?.adjusted(it) }
                ?.let(::updatePlacement) == true
        }
    }
    Actions {
        Button(onClick = { state.update { if (selectedModel == scene.model) lock() } }) { Text("Lock") }
        Action("Cancel") { state.cancelEdit() }
    }
    val size = if (scene.model == SkylineModel.SPHERE) "Diameter" else "Height"
    if (overlap) Notice("Try a greater distance or a smaller ${size.lowercase()}.")
    Control(size, p.diameterMeters, 5f..500f) { adjust(diameter = it) }
    Control("Distance", p.distanceMeters, 25f..2000f) { adjust(distance = it) }
}

@Composable
private fun AnimationPicker(current: NightSphereStyle, onSelect: (NightSphereStyle) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) {
            Text(current.menuLabel)
            Spacer(Modifier.width(8.dp))
            Text("▾", Modifier.clearAndSetSemantics {})
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            NightSphereStyle.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.menuLabel) },
                    trailingIcon = {
                        if (current == option) Text("✓", Modifier.clearAndSetSemantics {})
                    },
                    modifier = Modifier.semantics { selected = current == option },
                    onClick = {
                        expanded = false
                        onSelect(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun ShowControls(scene: AndroidExperienceSnapshot, state: AndroidNightSphereState, done: () -> Unit) {
    val options = scene.settings
    val graphics by state.graphics.collectAsState()
    Text("Graphics")
    Actions {
        for (preset in GraphicsQuality.entries) {
            Action(if (graphics == preset) "✓ ${preset.label}" else preset.label) {
                state.graphics.value = preset
            }
        }
    }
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
        if (scene.model == SkylineModel.SPHERE) AnimationPicker(scene.style) { selection ->
            state.update { if (mode == InteractionMode.LOCKED) style = selection }
        }
    }
    if (scene.model == SkylineModel.SPHERE) {
        Actions {
            Action(if (scene.paused) "Resume" else "Pause") { state.setPaused(!scene.paused) }
            Action("Restart") { state.restart() }
        }
        LightingControls(scene) { finish, glass -> state.update { setMaterials(finish, glass) } }
        Control("Spill", options.spillStrength * 100, 0f..100f, "%") { settings(spill = it / 100) }
        Control("Bloom", options.bloomStrength * 100, 0f..100f, "%") { settings(bloom = it / 100) }
    }
    Actions {
        Text(if (scene.systemReducedMotion) "Reduced motion (system)" else "Reduced motion")
        Switch(options.reducedMotion || scene.systemReducedMotion, { settings(reduce = it) },
            Modifier.semantics { contentDescription = "Reduced motion" }, enabled = !scene.systemReducedMotion)
    }
    if (!scene.depthSupported) Text("Image-only occlusion")
    Actions {
        Text("Automatic occlusion")
        Switch(scene.automaticOcclusion, state::setAutomaticOcclusion,
            Modifier.semantics { contentDescription = "Automatic occlusion" })
    }
    if (scene.automaticOcclusion) {
        var calibrating by remember { mutableStateOf(false) }
        Actions {
            Action(if (calibrating) "Close calibration" else "Window bar") { calibrating = !calibrating }
            if (scene.bar != null) Action("Clear bar") { state.clearBar() }
        }
        if (calibrating) {
            var range by remember { mutableDoubleStateOf(120.0) }
            var width by remember { mutableDoubleStateOf(5.0) }
            Control("Range", range, 20f..500f, "cm") { range = it }
            Control("Bar width", width, 1f..40f, "cm") { width = it }
            Text("Aim the center at an upright bar. The strip spans the view vertically.")
            Action("Mark at center") { state.markBar(width, range, System.nanoTime()) }
        }
    }
    Text("Occlusion diagnostics")
    val debug by state.diagnostics.mode.collectAsState()
    Actions {
        for (view in OcclusionDiagnostics.View.entries) {
            Action(if (debug == view) "✓ $view" else view.name) { state.diagnostics.mode.value = view }
        }
    }
}

@Composable
private fun LightingControls(scene: AndroidExperienceSnapshot, onChange: (PavementFinish, Boolean) -> Unit) {
    Text("Pavement finish", style = MaterialTheme.typography.titleSmall)
    Actions {
        for (finish in PavementFinish.entries) {
            val label = when (finish) {
                PavementFinish.DRY -> "Dry"
                PavementFinish.DAMP -> "Damp"
                PavementFinish.WET -> "Wet"
            }
            FilterChip(selected = finish == scene.pavementFinish, label = { Text(label) },
                onClick = { onChange(finish, scene.glassWalls) })
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Glass walls", Modifier.weight(1f))
        Switch(scene.glassWalls, { onChange(scene.pavementFinish, it) },
            Modifier.semantics { contentDescription = "Glass walls" })
    }
    Text(when {
        scene.facade != null || scene.pavement != null ->
            "At night, a mark limits lighting and reflections to that patch of wall or ground. Remove it to restore automatic coverage."
        scene.hasSurveyedWalls ->
            "At night the show lights the ground and scanned walls. Mark a façade or pavement to limit the area."
        else -> "At night the show lights the ground. Scan buildings or mark a façade for glass reflections."
    }, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun Editor(scene: AndroidExperienceSnapshot, state: AndroidNightSphereState, center: () -> Unit) {
    val target = scene.spillGuide
    val line = scene.roofline
    val index = scene.selected
    val full = index < 0 && line.count == Roofline.MAX_POINTS
    Notice(when {
        target == SpillSurface.FACADE -> "Tap a façade to limit wall lighting to one area"
        target == SpillSurface.PAVEMENT -> "Tap the pavement to limit ground lighting to one area"
        index >= 0 -> "Tap to move corner ${index + 1} of ${line.count}"
        full -> "Outline full • Select a corner to edit"
        else -> "Trace the building in front, left to right • ${line.count} corners"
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
            Action("Clear outline", line.count > 0) { state.update { setRoofline(roofline.cleared()) }; select(-1) }
        }
        // Commit once per drag so Undo restores the previous range in a single step.
        var range by remember(line) { mutableStateOf(line.depthMeters) }
        Control("Building distance", range, 5f..2000f, finish = {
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
