package com.mejdi14.kmp_ar_playground

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal typealias SkylineModel = SceneModel

internal val SkylineModel.title: String
    get() = when (this) {
        SkylineModel.SPHERE -> "Sphere"
        SkylineModel.UNIT01 -> "Unit-01"
        SkylineModel.SHINJI -> "Shinji"
    }

internal val SkylineModel.file: String?
    get() = when (this) {
        SkylineModel.SPHERE -> null
        SkylineModel.UNIT01 -> "Unit01.glb"
        SkylineModel.SHINJI -> "Shinji-AR.glb"
    }

internal data class AndroidExperienceSnapshot(
    val mode: InteractionMode,
    val tracking: TrackingStatus,
    val placement: SpherePlacement?,
    val style: NightSphereStyle,
    val settings: NightSphereSettings,
    val roofline: Roofline,
    val facade: SpillRegion?,
    val pavement: SpillRegion?,
    val canUndoRoofline: Boolean,
    val paused: Boolean,
    val playbackRevision: Long,
    val systemReducedMotion: Boolean,
    val roofGuide: Boolean,
    val selected: Int,
    val spillGuide: SpillSurface?,
    val aligning: Boolean,
    val alignmentRevision: Long,
    val tapFailed: Boolean,
    val scanPhase: BlueprintPhase?,
    val scanReport: ScanReport,
    val trackingHint: String?,
    val automaticOcclusion: Boolean,
    val depthSupported: Boolean,
    val bar: WindowBar?,
    val model: SkylineModel,
    val addingModel: Boolean,
    val failedModels: Set<SkylineModel>,
    private val otherPlacements: Map<SkylineModel, SpherePlacement>,
    // Shared geometry is replaced on edits and read unchanged by the render thread.
    val streetLight: FloatArray? = null,
) {
    fun placementFor(choice: SkylineModel) = if (model == choice) placement else otherPlacements[choice]
    val sphere get() = placementFor(SkylineModel.SPHERE)
    val modelCount get() = otherPlacements.size + if (placement == null) 0 else 1
    val hasSurveyedWalls get() = (streetLight?.get(1) ?: 0f) > 0f
    private val materials get() = streetLight?.get(3)?.toInt() ?: 0
    val pavementFinish get() = PavementFinish.entries[materials and 3]
    val glassWalls get() = materials and 4 != 0

    // The GL surface can retain its last buffer across a pause. Limited and
    // relocalizing frames still carry fresh camera imagery for recovery.
    val coverCamera: Boolean
        get() = when (tracking) {
            TrackingStatus.INITIALIZING, TrackingStatus.INTERRUPTED, TrackingStatus.UNAVAILABLE -> true
            TrackingStatus.TRACKING, TrackingStatus.LIMITED, TrackingStatus.RELOCALIZING -> false
        }
}

/** What the scan says about itself around its drawing. */
internal data class ScanReport(
    val status: String = "",
    val readout: String = "",
    val basis: String = "",
    val offersSpot: Boolean = false,
    val floor: Int = 0,
)

internal class SubmittedCamera(
    val camera: PlacementCamera,
    val viewport: ArViewport,
    val receivedNs: Long,
    val alignmentRevision: Long,
    val scan: BlueprintFrame? = null,
) {
    fun matches(current: ArViewport, now: Long) =
        viewport == current && now - receivedNs in 0..FRAME_TIMEOUT_NS
}

private class AndroidAimPoint(val x: Float, val y: Float, val frame: SubmittedCamera)

/** Compose and the render thread share one serialized local world. */
internal class AndroidNightSphereState(initialModel: SkylineModel = SkylineModel.SPHERE) {
    private var failedModels = emptySet<SkylineModel>()

    fun selectModel(choice: SkylineModel) = update {
        if (aligning || roofGuide || spillGuide != null || scanPhase == BlueprintPhase.REVEALING ||
            !this.selectModel(choice)
        ) return@update false
        failedModels = failedModels - choice
        true
    }

    fun removeSelectedModel(expected: SkylineModel) = update {
        if (selectedModel != expected || aligning || roofGuide || spillGuide != null ||
            !this.removeSelectedModel()
        ) return@update false
        failedModels = failedModels - expected
        true
    }

    /** A late decode must never replace a different model or undo a newer world. */
    fun rejectModel(choice: SkylineModel, expectedWorld: Long = world, revision: Long? = null) = update {
        if (world != expectedWorld || (revision != null && revision != alignmentRevision) ||
            choice == SkylineModel.SPHERE ||
            (choice != selectedModel && placementFor(choice) == null)
        ) return@update
        failedModels = failedModels + choice
        if (choice == selectedModel) {
            if (addingModel) cancel()
            else if (placement == null && !aligning) this.selectModel(SkylineModel.SPHERE)
        }
    }

    val graphics = MutableStateFlow(GraphicsQuality.AUTO)
    val diagnostics = OcclusionDiagnostics()
    private val lock = Any()
    private val experience = NightSphereExperience().apply { this.selectModel(initialModel) }
    @Volatile var world = 0L
        private set
    private var submitted: SubmittedCamera? = null
    private var aimPoint: AndroidAimPoint? = null
    private var aligning = false
    private var alignmentRevision = 0L
    private var restoring: SkylinePreset? = null
    private var tapFailed = false
    private var paused = false
    private var playbackRevision = 0L
    private var systemReducedMotion = false
    private var roofGuide = false
    private var selected = -1
    private var spillGuide: SpillSurface? = null
    // Runs whenever the world is tracked and empty, unless the user skipped it.
    private var scan: BlueprintScan? = null
    private var feed = SurveyFeed()
    private var scanPhase: BlueprintPhase? = null
    private var scanReport = ScanReport()
    private var skippedScan = false
    // Height above the ground from the last scan, for taps after it was skipped.
    private var eyeHeight = SpherePlacement.EYE_HEIGHT_METERS
    private var trackingHint: String? = null
    private var depthSupported = false
    private var automaticOcclusion = false
    private var bar: WindowBar? = null
    private val mutableSnapshot = MutableStateFlow(experience.snapshot())
    val snapshot = mutableSnapshot.asStateFlow()

    private fun startScan() {
        dropCamera()
        skippedScan = false
        scan = BlueprintScan()
        feed = SurveyFeed()
        scanPhase = BlueprintPhase.SCANNING
        scanReport = ScanReport(status = "Scanning the buildings")
    }

    private fun endScan() {
        val old = scan ?: return
        dropCamera()
        eyeHeight = old.eyeHeightMeters
        scan = null
        scanPhase = null
    }

    /** Taps on earlier frames no longer count. */
    private fun dropCamera() {
        aimPoint = null
        submitted = null
        tapFailed = false
        alignmentRevision++
    }

    fun rescan() = synchronized(lock) {
        if (experience.mode == InteractionMode.SCANNING && !aligning) {
            startScan()
            publish()
        }
    }

    /** Place by hand, keeping the height and walls already measured. */
    fun skipScan() = synchronized(lock) {
        if (scanPhase == null || scanPhase == BlueprintPhase.REVEALING) return@synchronized
        scan?.let(experience::useSurvey)
        endScan()
        skippedScan = true
        experience.beginAiming()
        publish()
    }

    /** A new viewport makes the last camera worthless. The scan is fixed to the world and carries on. */
    fun viewChanged() = synchronized(lock) {
        dropCamera()
        publish()
    }

    /** Offer this frame's camera image to the building survey. It is only read when needed. */
    fun survey(camera: () -> PlacementCamera?, image: () -> SurveyImage?) {
        val (scan, feed) = synchronized(lock) {
            (scan?.takeIf { it.wantsImages } ?: return) to feed
        }
        feed.offer(camera() ?: return, image) { result ->
            synchronized(lock) { if (this.scan === scan) scan.accept(result) }
        }
    }

    fun scanFrame(world: Long, revision: Long, camera: PlacementCamera, seconds: Double) = synchronized(lock) {
        val scan = scan
        if (world != this.world || revision != alignmentRevision || scan == null ||
            experience.tracking != TrackingStatus.TRACKING
        ) return@synchronized null
        val frame = scan.advance(camera, seconds, systemReducedMotion || experience.settings.reducedMotion)
        if (frame.phase == BlueprintPhase.FINISHED) {
            // The sphere is locked. Its taps are not the scan's.
            eyeHeight = scan.eyeHeightMeters
            this.scan = null
            scanPhase = null
        } else {
            scanPhase = frame.phase
            scanReport = ScanReport(frame.status, frame.readout, frame.basis, frame.offersSpot, scan.floor ?: scan.likelyFloor)
        }
        publish()
        frame.takeUnless { scanPhase == null }
    }

    /** Stand the selected model on the spot the scan found. */
    fun takeOffer(seconds: Double, revision: Long? = null) = synchronized(lock) {
        if (revision != null && revision != alignmentRevision) return@synchronized
        if (experience.tracking != TrackingStatus.TRACKING) return@synchronized
        settle(scan?.takeOffer(seconds) ?: return@synchronized)
        publish()
    }

    /** Floors above the street, counted from zero. Everything measured scales with it. */
    fun correctFloor(floor: Int) = synchronized(lock) {
        scan?.correctFloor(floor)
    }

    private fun settle(choice: SpherePlacement): Boolean {
        val placed = experience.beginAiming() && experience.place(choice)
        if (placed) experience.useSurvey(checkNotNull(scan))
        if (!placed || !experience.lock()) {
            startScan()
            return false
        }
        scanPhase = BlueprintPhase.REVEALING
        restartPlayback()
        return true
    }

    fun loseTracking(status: TrackingStatus, hint: String?) = update {
        trackingHint = hint
        updateTracking(status)
    }

    fun <T> update(action: NightSphereExperience.() -> T): T = synchronized(lock) {
        val wasTracking = experience.tracking == TrackingStatus.TRACKING
        val oldMode = experience.mode
        val result = experience.action()
        // A scan belongs to one unbroken stretch of tracking in an empty world.
        if (wasTracking && experience.tracking != TrackingStatus.TRACKING ||
            oldMode == InteractionMode.SCANNING && experience.mode != oldMode
        ) endScan()
        if (oldMode != experience.mode && experience.mode == InteractionMode.SCANNING) dropCamera()
        if (experience.tracking != TrackingStatus.TRACKING) {
            if (wasTracking) dropCamera()
            if (aligning) endAlignment()
        }
        if (experience.mode != InteractionMode.LOCKED) {
            roofGuide = false
            selected = -1
            spillGuide = null
        }
        val previous = mutableSnapshot.value
        if (previous.mode != experience.mode || previous.roofline !== experience.roofline ||
            previous.facade !== experience.recipient(SpillSurface.FACADE) ||
            previous.pavement !== experience.recipient(SpillSurface.PAVEMENT)
        ) {
            aimPoint = null
            tapFailed = false
        }
        publish()
        result
    }

    fun setDepthSupported(supported: Boolean) = synchronized(lock) {
        depthSupported = supported
        publish()
    }

    fun setAutomaticOcclusion(enabled: Boolean) = synchronized(lock) {
        automaticOcclusion = enabled
        publish()
    }

    fun markBar(widthCm: Double, rangeCm: Double, now: Long) = synchronized(lock) {
        val frame = submitted ?: return@synchronized
        if (experience.tracking != TrackingStatus.TRACKING || experience.mode != InteractionMode.LOCKED ||
            frame.alignmentRevision != alignmentRevision || now-frame.receivedNs !in 0..FRAME_TIMEOUT_NS) return@synchronized
        val x = frame.viewport.width*.5
        val y = frame.viewport.height*.5
        val point = frame.camera.pointAt(x, y, rangeCm*.01) ?: return@synchronized
        val near = frame.camera.pointAt(x, y, rangeCm*.005) ?: return@synchronized
        val dx = point.xMeters-near.xMeters
        val dz = point.zMeters-near.zMeters
        val length = kotlin.math.hypot(dx,dz)
        if (length < .01) return@synchronized
        bar = WindowBar(point, (-dz/length*widthCm*.005).toFloat(), (dx/length*widthCm*.005).toFloat())
        publish()
    }

    fun clearBar() = synchronized(lock) {
        bar = null
        publish()
    }

    fun setPaused(value: Boolean) = synchronized(lock) {
        if (experience.mode != InteractionMode.LOCKED || aligning) return@synchronized
        paused = value
        publish()
    }

    fun restart() = synchronized(lock) {
        if (experience.mode != InteractionMode.LOCKED || aligning) return@synchronized
        restartPlayback()
        publish()
    }

    private fun restartPlayback() {
        paused = false
        playbackRevision++
    }

    fun reduceMotion(value: Boolean) = synchronized(lock) {
        systemReducedMotion = value
        publish()
    }

    fun guides(roof: Boolean = false, selected: Int = -1, spill: SpillSurface? = null) = synchronized(lock) {
        if (experience.mode != InteractionMode.LOCKED || aligning) return@synchronized
        aimPoint = null
        tapFailed = false
        roofGuide = roof
        this.selected = selected
        spillGuide = spill
        publish()
    }

    // A restore into an empty world borrows AIMING. A live correction keeps the old
    // lock intact until every transformed vertex validates, so cancel is lossless.
    fun align(preset: SkylinePreset? = null) = synchronized(lock) {
        if (aligning || roofGuide || spillGuide != null || experience.addingModel ||
            mutableSnapshot.value.modelCount > 1
        ) return@synchronized false
        if (experience.mode != InteractionMode.LOCKED && (preset == null || !experience.beginAiming())) {
            return@synchronized false
        }
        aimPoint = null
        tapFailed = false
        endScan()
        aligning = true
        alignmentRevision++
        restoring = preset
        publish()
        true
    }

    private fun endAlignment() {
        aligning = false
        alignmentRevision++
        restoring = null
        aimPoint = null
        tapFailed = false
        if (experience.placement == null) {
            experience.cancel()
            dropCamera()
        }
    }

    fun cancelEdit() = update {
        if (aligning) endAlignment() else cancel()
    }

    fun submit(world: Long, frame: SubmittedCamera?) = synchronized(lock) {
        if (this.world != world) return@synchronized
        // A draw that started before the sphere was hidden can finish after
        // Realign. Neither that draw nor the previous lock is a valid tap target.
        if (frame != null && (frame.alignmentRevision != alignmentRevision ||
                frame.scan != null && scanPhase == null)
        ) return@synchronized
        submitted = frame
        if (frame == null) aimPoint = null
    }

    fun aimAt(x: Float, y: Float, viewport: ArViewport, now: Long, revision: Long? = null) = synchronized(lock) {
        if (revision != null && revision != alignmentRevision) return@synchronized
        if (experience.tracking != TrackingStatus.TRACKING ||
            !(scanPhase == BlueprintPhase.CHOOSING || scanPhase == BlueprintPhase.WEAK || experience.mode == InteractionMode.AIMING || aligning || roofGuide || spillGuide != null)
        ) return@synchronized
        val frame = submitted
        if (frame == null || frame.alignmentRevision != alignmentRevision ||
            !frame.matches(viewport, now) || x !in 0f..1f || y !in 0f..1f
        ) {
            aimPoint = null
            tapFailed = true
            publish()
            return@synchronized
        }
        aimPoint = AndroidAimPoint(x, y, frame)
    }

    /** Require continued tracking, but use the latest submitted camera at tap time. */
    fun trackedFrame(world: Long, viewport: ArViewport, now: Long): AndroidExperienceSnapshot? = synchronized(lock) {
        if (this.world != world) return@synchronized null
        experience.updateTracking(TrackingStatus.TRACKING)
        if (scan == null && !skippedScan && !aligning && experience.mode == InteractionMode.SCANNING) startScan()
        val point = aimPoint
        aimPoint = null
        if (point != null) {
            val x = point.x.toDouble() * viewport.width
            val y = point.y.toDouble() * viewport.height
            tapFailed = when {
                !point.frame.matches(viewport, now) || point.frame.alignmentRevision != alignmentRevision -> true
                scanPhase == BlueprintPhase.CHOOSING || scanPhase == BlueprintPhase.WEAK ->
                    point.frame.scan?.let { scan?.tap(it, x, y, now / 1e9) }?.let(::settle) != true
                else -> point.frame.camera.place(x, y, PlacementParameters.DEFAULT)?.let(::applyTap) != true
            }
        }
        publish()
        mutableSnapshot.value
    }

    private fun applyTap(selection: SpherePlacement): Boolean {
        val preset = restoring
        val surface = spillGuide
        return when {
            aligning -> {
                if (preset != null) {
                    if (!experience.restorePreset(preset, selection)) return false
                    restartPlayback()
                } else if (!experience.realign(selection)) return false
                bar = null
                endAlignment()
                true
            }
            roofGuide -> {
                val line = experience.roofline
                val next = line.marked(if (selected < 0) line.count else selected, selection) ?: return false
                selected = -1
                experience.setRoofline(next)
            }
            surface != null -> experience.markRecipient(surface, selection)
            else -> experience.place(selection.onGround(eyeHeight) ?: return false)
        }
    }

    fun resetWorld() = update {
        world++
        beginReset()
        finishReset()
        endScan()
        dropCamera()
        skippedScan = false
        failedModels = emptySet()
        eyeHeight = SpherePlacement.EYE_HEIGHT_METERS
    }

    private fun publish() {
        val previous = mutableSnapshot.value
        val model = experience.selectedModel
        if (previous.model != model || previous.addingModel != experience.addingModel ||
            previous.mode == InteractionMode.ADJUSTING && experience.mode == InteractionMode.AIMING
        ) dropCamera()
        if (experience.placement == null && !experience.addingModel) bar = null
        if (experience.tracking != TrackingStatus.LIMITED) trackingHint = null
        if (previous.style != experience.style ||
            previous.sphere != null && experience.placementFor(SkylineModel.SPHERE) == null
        ) {
            playbackRevision++
            paused = false
        }
        if (previous.model != model || previous.failedModels != failedModels ||
            previous.addingModel != experience.addingModel ||
            SkylineModel.entries.any { previous.placementFor(it) !== experience.placementFor(it) } ||
            previous.scanPhase != scanPhase || previous.scanReport != scanReport || previous.trackingHint != trackingHint ||
            previous.automaticOcclusion != automaticOcclusion || previous.depthSupported != depthSupported || previous.bar != bar ||
            previous.alignmentRevision != alignmentRevision ||
            previous.mode != experience.mode || previous.tracking != experience.tracking ||
            previous.style != experience.style ||
            previous.settings != experience.settings || previous.roofline !== experience.roofline ||
            previous.streetLight !== experience.streetLight ||
            previous.canUndoRoofline != experience.canUndoRoofline ||
            previous.facade !== experience.recipient(SpillSurface.FACADE) ||
            previous.pavement !== experience.recipient(SpillSurface.PAVEMENT) ||
            previous.paused != paused || previous.playbackRevision != playbackRevision ||
            previous.systemReducedMotion != systemReducedMotion || previous.roofGuide != roofGuide ||
            previous.selected != selected || previous.spillGuide != spillGuide ||
            previous.aligning != aligning || previous.tapFailed != tapFailed
        ) {
            mutableSnapshot.value = experience.snapshot()
        }
    }

    private fun NightSphereExperience.snapshot() =
        AndroidExperienceSnapshot(
            mode, tracking, placement, style, settings, roofline, recipient(SpillSurface.FACADE),
            recipient(SpillSurface.PAVEMENT), canUndoRoofline, paused, playbackRevision,
            systemReducedMotion, roofGuide, selected, spillGuide, aligning, alignmentRevision, tapFailed, scanPhase, scanReport, trackingHint,
            automaticOcclusion, depthSupported, bar, selectedModel, addingModel, failedModels,
            buildMap {
                for (choice in SkylineModel.entries) {
                    if (choice != selectedModel) placementFor(choice)?.let { put(choice, it) }
                }
            },
            streetLight,
        )
}
