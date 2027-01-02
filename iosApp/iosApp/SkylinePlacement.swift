import Combine
import SharedLogic
import UIKit
import simd

/// Calibration of the image that actually reached the screen. No ARFrame or drawable retained.
struct DisplayedCamera {
    let camera: CameraSnapshot
    let orientation: UIInterfaceOrientation
    let bounds: CGRect

    func placement(at point: CGPoint, orientation: UIInterfaceOrientation, bounds: CGRect,
                   drawableSize: CGSize, latestTimestamp: TimeInterval) -> SpherePlacement? {
        guard orientation == self.orientation, bounds == self.bounds,
              drawableSize == camera.viewport, bounds.contains(point),
              (0...0.2).contains(latestTimestamp - camera.timestamp),
              let calibration = camera.placementCamera else { return nil }

        return calibration.place(
            xPixels: (point.x - bounds.minX) * drawableSize.width / bounds.width,
            yPixels: (point.y - bounds.minY) * drawableSize.height / bounds.height,
            parameters: PlacementParameters.companion.DEFAULT
        )
    }
}

extension CameraSnapshot {
    var hasRigidView: Bool {
        let (x, y, z, t) = view.columns
        guard abs(x.w) < 1e-5, abs(y.w) < 1e-5, abs(z.w) < 1e-5, abs(t.w - 1) < 1e-5,
              t.x.isFinite, t.y.isFinite, t.z.isFinite else { return false }
        let rotation = simd_float3x3(SIMD3(x.x, x.y, x.z), SIMD3(y.x, y.y, y.z), SIMD3(z.x, z.y, z.z))
        return rotation.determinant > 0 &&
            simd_almost_equal_elements(rotation.transpose * rotation, matrix_identity_float3x3, 0.0001)
    }

    var hasValidPose: Bool {
        let (x, y, z, t) = projection.columns
        return hasRigidView && timestamp.isFinite && viewport.width.isFinite && viewport.height.isFinite &&
            viewport.width >= 1 && viewport.height >= 1 &&
            x.x.isFinite && x.x > 0 && y.y.isFinite && y.y > 0 &&
            z.x.isFinite && z.y.isFinite && z.z.isFinite && z.z <= -1 && t.z.isFinite && t.z < 0 &&
            abs(z.w + 1) < 1e-5 && abs(t.w) < 1e-5 &&
            abs(x.y) + abs(x.z) + abs(x.w) + abs(y.x) + abs(y.z) + abs(y.w) +
            abs(t.x) + abs(t.y) < 1e-5
    }

    /// Used for selection and scan reprojection. The GPU uses the same unmodified matrices.
    var placementCamera: PlacementCamera? { placementNumbers?.camera }

    var placementNumbers: CameraNumbers? {
        guard hasValidPose else { return nil }
        let pose = view.inverse
        let t = pose.columns.3, q = simd_quatf(pose).vector
        let p = projection.columns
        return CameraNumbers(
            origin: SIMD3(Double(t.x), Double(t.y), Double(t.z)), rotation: simd_quatd(vector: SIMD4<Double>(q)),
            width: viewport.width, height: viewport.height,
            p00: Double(p.0.x), p11: Double(p.1.y), p02: Double(p.2.x), p12: Double(p.2.y)
        )
    }
}

/// Native labels, credits and asset identifiers for the shared scene slots.
enum SkylineModel: String, CaseIterable {
    case sphere, unit01, shinji

    var slot: SceneModel {
        switch self {
        case .sphere: .sphere
        case .unit01: .unit01
        case .shinji: .shinji
        }
    }

    var title: String {
        switch self {
        case .sphere: "Sphere"
        case .unit01: "Unit-01"
        case .shinji: "Shinji"
        }
    }

    var credit: String? { self == .unit01 ? "3D model by lefort on Sketchfab, CC BY 4.0" : nil }
}

enum FigurePose: String, CaseIterable {
    case standing, sitting
}

/// All edits go through the shared experience. Cache only the small GPU payload between edits.
@MainActor
final class SkylinePlacement: ObservableObject {
    enum PresetStatus { case empty, available, unreadable }

    private enum Alignment {
        case current
        case preset(SkylinePreset)
    }

    private let experience = NightSphereExperience()
    /// Runs whenever the app has a tracked world and nothing is placed, unless the user skipped it.
    private(set) var scan: BlueprintScan?
    private var survey = SurveyFeed()
    private var skippedScan = false
    /// Height above the ground from the last scan, for taps after it was skipped.
    private var eyeHeight = SpherePlacement.companion.EYE_HEIGHT_METERS
    @Published private(set) var scanPhase: BlueprintPhase?
    @Published private(set) var scanReport = ScanReport()

    struct ScanReport: Equatable {
        var status = "", readout = "", basis = ""
        var offersSpot = false
        var floor: Int32 = 0
        var slide: SlideGuidance?
    }

    private static let recordKey = "SkylineRecordScans"
    /// Scans are recorded for a replay on a Mac. See docs/SCAN_RECORDING.md.
    @Published var recordScans = false {
        didSet {
            guard presetStore != nil, recordScans != oldValue else { return }
            UserDefaults.standard.set(recordScans, forKey: Self.recordKey)
            recordingProblem = nil
            if !recordScans { recorder?.finish(.switchedOff) }
        }
    }
    @Published private(set) var recording = false
    /// Why the last scan has no complete recording.
    @Published private(set) var recordingProblem: String?
    private var recorder: ScanRecorder?
    /// Since the previous scan started, because its last entry is what ended it.
    private var trackingChanges: [ScanRecorder.TrackingChange] = []
    private var trackingReason: String?

    private func startRecording() {
        let before = trackingChanges
        trackingChanges = []
        guard recordScans, presetStore != nil else { return }
        let next = ScanRecorder(model: model.slot, trackingBefore: before)
        next.changed = { [weak self, weak next] running, problem in
            guard let self, let next, self.recorder === next else { return }
            self.recording = running
            self.recordingProblem = problem
            if !running { self.recorder = nil }
        }
        recorder = next
    }

    /// Call before updateTracking, so a recording shows what ended it.
    func noteTracking(_ reason: String) {
        guard reason != trackingReason else { return }
        trackingReason = reason
        let change = ScanRecorder.TrackingChange(time: CACurrentMediaTime(), reason: reason)
        trackingChanges = trackingChanges.suffix(49) + [change]
        recorder?.tracking(change)
    }

    func rescan() {
        guard instances.isEmpty, !aligning else { return }
        recorder?.finish(.rescan)
        alignmentGeneration &+= 1
        cleanView = false
        skippedScan = false
        missedGround = false
        let scan = BlueprintScan()
        scan.model = model.slot
        self.scan = scan
        survey = SurveyFeed()
        scanReport = ScanReport(status: "Scanning the buildings", slide: SlideGuidance.companion.START)
        scanPhase = .scanning
        startRecording()
    }

    /// Keep any walls and ground scale already measured when skipping the rest of the scan.
    func manual() { leaveScan(.skipped) }

    private func leaveScan(_ reason: ScanRecorder.End) {
        skippedScan = true
        if let scan { experience.useSurvey(scan: scan) }
        endScan(reason)
    }

    private func endScan(_ reason: ScanRecorder.End) {
        guard let scan else { return }
        recorder?.finish(reason)
        alignmentGeneration &+= 1
        eyeHeight = scan.eyeHeightMeters
        self.scan = nil
        scanPhase = nil
    }

    /// Image, pose and lens are the sensor's own. The camera is the one on screen.
    func scanFrame(_ camera: CameraSnapshot, image: CVPixelBuffer?, pose: simd_float4x4, intrinsics: simd_float3x3,
                   seconds: TimeInterval, shot: ScanRecorder.Shot? = nil) -> BlueprintFrame? {
        guard let scan, !aligning, let numbers = camera.placementNumbers, let calibration = numbers.camera else { return nil }
        if let image, scan.wantsImages {
            survey.offer(image, pose: pose, intrinsics: intrinsics, cameraTime: camera.timestamp,
                         recorder: recorder) { [weak self, weak scan, weak recorder] result, view in
                guard let self, let scan, self.scan === scan else { return }
                if let view { recorder?.accept(view: view) }
                scan.accept(result: result)
            }
        }
        let still = systemReducedMotion || settings.reducedMotion
        let frame = scan.advance(camera: calibration, seconds: seconds, reducedMotion: still)
        recorder?.frame(frame, seconds: seconds, reducedMotion: still, camera: camera, numbers: numbers,
                        image: image, shot: shot)
        if frame.phase == .finished {
            endScan(.finished)
            return nil
        }
        let report = ScanReport(status: frame.status, readout: frame.readout, basis: frame.basis,
                                offersSpot: frame.offersSpot, floor: scan.floor?.int32Value ?? scan.likelyFloor, slide: frame.slide)
        if scanReport != report { scanReport = report }
        if scanPhase != frame.phase { scanPhase = frame.phase }
        return frame
    }

    /// The circle on screen or any other point on the ground.
    func choose(_ frame: BlueprintFrame, pixel: CGPoint, seconds: Double, shown: TimeInterval) -> Bool {
        guard mode == .aiming, !aligning, let scan, frame.phase == .choosing || frame.phase == .weak else { return false }
        let choice = scan.tap(frame: frame, x: pixel.x, y: pixel.y, seconds: seconds)
        recorder?.tap(pixel, seconds: seconds, shown: shown, placed: choice != nil)
        guard let choice else {
            missedGround = true
            return false
        }
        return settle(choice)
    }

    @discardableResult
    func takeOffer(seconds: Double) -> Bool {
        guard mode == .aiming, !aligning, let scan else { return false }
        let choice = scan.takeOffer(seconds: seconds)
        recorder?.offer(seconds: seconds, placed: choice != nil)
        return choice.map(settle) ?? false
    }

    private func settle(_ choice: SpherePlacement) -> Bool {
        guard place(choice) else {
            rescan()
            return false
        }
        if let scan { experience.useSurvey(scan: scan) }
        refreshLighting()
        finishPlacing()
        // The reveal plays on after the lock.
        scanPhase = .revealing
        return true
    }

    /// Nothing but the scene and one Change button. Touching and holding the camera brings the controls back.
    @Published var cleanView = false

    /// A sphere the user has just placed is done. Figures stay unlocked, so their controls follow.
    private func finishPlacing() {
        guard model == .sphere else { return }
        lock()
        cleanView = mode == .locked
    }

    /// Floors above the street, counted from zero. Everything measured scales with it.
    func correctFloor(_ floor: Int32) {
        guard let scan else { return }
        scan.correctFloor(value: floor)
        recorder?.floor(floor)
    }

    private static let modelKey = "SkylineModel"
    var model: SkylineModel {
        get {
            switch experience.selectedModel {
            case .unit01: .unit01
            case .shinji: .shinji
            default: .sphere
            }
        }
        set {
            guard newValue != model, !aligning, !roof.editing, spill.editing == nil,
                  experience.selectModel(model: newValue.slot) else { return }
            alignmentGeneration &+= 1
            if let scan {
                scan.model = newValue.slot
                recorder?.model(newValue.slot)
            }
            failedModels.remove(newValue)
            if addingModel {
                if newValue == .unit01 { previousPose = pose }
                setCorrection(false)
            }
            missedGround = false
            presetMessage = nil
            refresh()
        }
    }

    var addingModel: Bool { experience.addingModel }
    @Published private(set) var instances: [SkylineModel: SphereInstance] = [:]
    /// Geometry of the current selection, including its live adjustment preview.
    var sphere: SphereInstance? { instances[model] }
    private var turns: [SkylineModel: Double] = [:]
    @Published private(set) var failedModels: Set<SkylineModel> = []

    func rejectModel(_ failed: SkylineModel) {
        guard model == failed || instances[failed] != nil else { return }
        failedModels.insert(failed)
        guard model == failed else { return }
        if addingModel { cancel() }
        else if mode == .aiming && !aligning { model = .sphere }
    }

    func retryModel(_ failed: SkylineModel) {
        failedModels.remove(failed)
    }

    func removeSelectedModel() {
        let removed = model
        guard !acceptingMarks, experience.removeSelectedModel() else { return }
        alignmentGeneration &+= 1
        failedModels.remove(removed)
        presetMessage = nil
        refresh()
    }

    private static let poseKey = "SkylinePose"
    private var previousPose: FigurePose?
    @Published var pose = FigurePose.standing {
        didSet {
            guard presetStore != nil, pose != oldValue else { return }
            UserDefaults.standard.set(pose.rawValue, forKey: Self.poseKey)
        }
    }

    private static let turnKey = "SkylinePresetTurn"
    private var turnBeforeAdjustment: Double?
    /// Degrees away from facing the viewer, clockwise from above.
    private(set) var turn: Double {
        get { turns[model] ?? 0 }
        set { turns[model] = newValue }
    }

    func setTurn(_ degrees: Double) {
        guard mode == .adjusting, scan == nil, degrees.isFinite else { return }
        turn = remainder(degrees, 360)
        refresh()
    }

    /// Slide the model along the ground by the angle between two touches.
    func drag(from start: CGPoint, to end: CGPoint, in camera: CameraSnapshot) {
        guard mode == .adjusting, scan == nil, let current = experience.placement, let calibration = camera.placementCamera else { return }
        let position = camera.view.inverse.columns.3
        let eye = simd_double3(Double(position.x), Double(position.y), Double(position.z))
        func ray(_ p: CGPoint) -> simd_double3? {
            calibration.pointAt(xPixels: min(camera.viewport.width, max(0, p.x)),
                                yPixels: min(camera.viewport.height, max(0, p.y)), distanceMeters: 1)
                .map { simd_normalize([$0.xMeters, $0.yMeters, $0.zMeters] - eye) }
        }
        // The elevation is added to the aimed point afterwards.
        let center = current.center, parameters = current.parameters, lift = parameters.elevationOffsetMeters
        let aimed = simd_double3(center.xMeters, center.yMeters - lift, center.zMeters) - eye
        guard let a = ray(start), let b = ray(end), simd_length(aimed) > 0.1 else { return }
        let direction = simd_quatd(from: a, to: b).act(simd_normalize(aimed))
        // Older presets can sit above the horizon. Those keep their distance.
        var distance = parameters.distanceMeters
        if -aimed.y > 1 || parameters.nearby {
            guard -direction.y >= SpherePlacement.companion.MIN_DESCENT else { return }
            distance = aimed.y / direction.y
        }
        // A measured floor and estimated ground have separate limits.
        guard (distance < PlacementParameters.companion.MIN_DISTANCE_METERS) == parameters.nearby else { return }
        guard let next = PlacementParameters.companion.create(
            distanceMeters: distance, diameterMeters: parameters.diameterMeters, elevationOffsetMeters: lift
        ) else { return }
        let moved = eye + direction * distance
        guard let origin = WorldPoint.companion.create(xMeters: eye.x, yMeters: eye.y, zMeters: eye.z),
              let target = WorldPoint.companion.create(xMeters: moved.x, yMeters: moved.y + lift, zMeters: moved.z),
              let spot = SpherePlacement(origin: origin, center: target, parameters: next).adjusted(parameters: next),
              experience.updatePlacement(placement: spot) else { return }
        refresh()
    }

    private let presetStore: SkylinePresetStore?
    @Published private(set) var presetStatus = PresetStatus.empty
    @Published private(set) var presetMessage: String?
    var hasPresetStore: Bool { presetStore != nil }
    @Published private(set) var spill = SpillLighting()

    @Published private(set) var roof = RoofMask()
    @Published var occlusionAvailable = false
    enum Graphics: String, CaseIterable {
        case auto, performance, balanced, high, ultra
    }
    @Published var graphics = Graphics.auto
    @Published var automaticOcclusion = false
    var roofline: Roofline { experience.roofline }
    var canUndoRoofline: Bool { experience.canUndoRoofline }
    let landmarks = LandmarkTracker()
    @Published private(set) var correctionEnabled = false
    @Published private var alignment: Alignment?
    private(set) var alignmentGeneration = 0
    var aligning: Bool { alignment != nil }
    var restoringPreset: Bool {
        if case .preset = alignment { return true }
        return false
    }
    @Published private(set) var alignmentFailed = false
    @Published var landmarkStatus = ""
    var acceptingMarks: Bool { mode == .aiming || spill.editing != nil || roof.editing || aligning }

    init(presetStore: SkylinePresetStore? = nil) {
        self.presetStore = presetStore
        if presetStore != nil, let saved = UserDefaults.standard.string(forKey: Self.modelKey) {
            _ = experience.selectModel(model: (SkylineModel(rawValue: saved) ?? .sphere).slot)
        }
        if presetStore != nil, let saved = UserDefaults.standard.string(forKey: Self.poseKey) {
            pose = FigurePose(rawValue: saved) ?? .standing
        }
        if presetStore != nil {
            #if DEBUG
            let usual = true
            #else
            let usual = false
            #endif
            recordScans = UserDefaults.standard.object(forKey: Self.recordKey) as? Bool ?? usual
        }
        _ = readPreset()
    }

    private func readPreset() -> SkylinePreset? {
        switch presetStore?.read() ?? .empty {
        case .empty: presetStatus = .empty
        case .unreadable: presetStatus = .unreadable
        case .available(let preset):
            presetStatus = .available
            return preset
        }
        return nil
    }

    func savePreset() {
        guard let presetStore, instances.count == 1, mode == .locked, !acceptingMarks else { return }
        guard let preset = experience.capturePreset() else {
            presetMessage = "Realign to a landmark near the horizon before saving."
            return
        }
        do {
            try presetStore.save(preset)
            UserDefaults.standard.set(turn, forKey: Self.turnKey)
            presetStatus = .available
            presetMessage = "Preset saved on this device."
        } catch {
            _ = readPreset()
            presetMessage = "Couldn’t save the preset. Try again."
        }
    }

    func beginRestoringPreset() {
        guard (mode == .aiming || mode == .locked), !addingModel, instances.count <= 1,
              !aligning, !roof.editing, spill.editing == nil else { return }
        guard let preset = readPreset() else {
            presetMessage = presetStatus == .empty ? "There’s no saved preset." : "This preset can’t be read."
            return
        }
        setCorrection(false)
        presetMessage = nil
        if scan != nil { manual() }
        setAlignment(.preset(preset))
    }

    func deletePreset() {
        guard let presetStore else { return }
        do {
            try presetStore.delete()
            if restoringPreset { setAligning(false) }
            presetStatus = .empty
            presetMessage = "Saved preset deleted."
        } catch {
            _ = readPreset()
            presetMessage = "Couldn’t delete the saved preset. Try again."
        }
    }

    func setCorrection(_ enabled: Bool) {
        guard correctionEnabled != enabled, !enabled || (mode == .locked && !aligning) else { return }
        landmarks.reset()
        landmarkStatus = ""
        correctionEnabled = enabled
    }

    func setAligning(_ enabled: Bool) {
        guard aligning != enabled, !enabled || (mode == .locked && instances.count == 1 && !acceptingMarks) else { return }
        if enabled { setCorrection(false) }
        setAlignment(enabled ? .current : nil)
    }

    private func setAlignment(_ next: Alignment?) {
        alignmentFailed = false
        alignmentGeneration &+= 1
        alignment = next
        syncPlayback()
    }

    @discardableResult
    func realign(_ selection: SpherePlacement) -> Bool {
        guard let alignment else { return false }
        let aligned: Bool
        // The scene turns to match the corrected world, and the sun turns with it.
        let before = sphere
        switch alignment {
        case .current:
            aligned = experience.realign(selection: selection)
        case .preset(let preset):
            aligned = experience.restorePreset(preset: preset, selection: selection)
            if aligned {
                turn = presetStore == nil ? 0 : UserDefaults.standard.double(forKey: Self.turnKey)
                restartPlayback()
                presetMessage = "Preset restored and locked."
                cleanView = model == .sphere
            }
        }
        guard aligned else {
            alignmentFailed = true
            return false
        }
        setAligning(false)
        refreshRoof()
        instances = [:]
        refresh()
        if case .current = alignment, let before, let after = sphere {
            refresh(alignedSun: after.axes * (before.axes.transpose * before.sun))
        }
        return true
    }

    func editRoof(_ editing: Bool) {
        guard mode == .locked || !editing else { return }
        if editing && spill.editing != nil { editLighting(nil) }
        roof.selected = -1
        roof.editing = editing
    }

    func selectCorner(_ index: Int32) {
        guard roof.editing, index >= -1, index < roofline.count else { return }
        roof.selected = index
    }

    func markRoof(_ selection: SpherePlacement) {
        guard roof.editing else { return }
        let index = roof.selected < 0 ? roofline.count : roof.selected
        updateRoof(roofline.marked(index: index, selection: selection))
    }

    func updateRoof(_ revised: Roofline?) {
        guard roof.editing, let revised, experience.setRoofline(value: revised) else { return }
        refreshRoof()
    }

    func undoRoof() {
        guard roof.editing, experience.undoRoofline() else { return }
        refreshRoof()
    }

    private func refreshRoof() {
        var next = RoofMask(roofline)
        next.editing = roof.editing
        roof = next
    }

    func editLighting(_ surface: SpillSurface?) {
        guard mode == .locked || surface == nil else { return }
        if surface != nil && roof.editing { editRoof(false) }
        spill.editing = surface
    }

    var selectedRegion: SpillRegion? {
        spill.editing.flatMap { experience.recipient(surface: $0) }
    }

    func markRecipient(_ selection: SpherePlacement) {
        guard let surface = spill.editing,
              experience.markRecipient(surface: surface, selection: selection) else { return }
        refreshLighting()
    }

    func updateRegion(_ region: SpillRegion?) {
        guard let surface = spill.editing, experience.setRecipient(surface: surface, region: region) else { return }
        refreshLighting()
    }

    // The survey header holds the pavement ordinal plus four for glass.
    // Read the published snapshot so resets and restored presets update both controls.
    var pavementFinish: PavementFinish {
        get {
            switch Int(spill.streetData[3]) & 3 {
            case 1: return .damp
            case 2: return .wet
            default: return .dry
            }
        }
        set {
            if experience.setMaterials(pavement: newValue, glass: glassFacades) { refreshLighting() }
        }
    }

    var glassFacades: Bool {
        get { spill.streetData[3] >= 4 }
        set {
            if experience.setMaterials(pavement: pavementFinish, glass: newValue) { refreshLighting() }
        }
    }

    func setStrengths(spill: Double, bloom: Double) {
        guard mode == .locked, let revised = NightSphereSettings.companion.create(
            bloomStrength: bloom, spillStrength: spill, reducedMotion: settings.reducedMotion
        ) else { return }
        experience.settings = revised
        self.spill.strength = Float(spill)
    }

    private func refreshLighting() {
        let street = experience.streetLight
        spill = SpillLighting(facade: experience.recipient(surface: .facade).map(SpillPatch.init),
                              pavement: experience.recipient(surface: .pavement).map(SpillPatch.init),
                              strength: Float(settings.spillStrength), editing: spill.editing,
                              street: street.map { data in (0..<data.size).map { data.get(index: $0) } })
    }

    var settings: NightSphereSettings { experience.settings }
    var style: NightSphereStyle { experience.style }

    func setStyle(_ value: NightSphereStyle) {
        guard style != value else { return }
        objectWillChange.send()
        experience.style = value
        restartPlayback()
    }

    private let character = CharacterAnimation(seed: 14)
    var reducesMotion: Bool { character.reducedMotion }
    private var systemReducedMotion = false
    @Published private(set) var playbackPaused = false

    func setReducedMotion(_ enabled: Bool) {
        guard let next = NightSphereSettings.companion.create(
            bloomStrength: settings.bloomStrength, spillStrength: settings.spillStrength, reducedMotion: enabled
        ) else { return }
        objectWillChange.send()
        experience.settings = next
        character.reducedMotion = enabled || systemReducedMotion
    }

    func setSystemReducedMotion(_ enabled: Bool) {
        systemReducedMotion = enabled
        character.reducedMotion = enabled || settings.reducedMotion
    }

    func restartPlayback() {
        if playbackPaused { playbackPaused = false }
        character.style = style
        character.reducedMotion = systemReducedMotion || settings.reducedMotion
        character.restart()
    }

    func togglePlayback() {
        playbackPaused.toggle()
        syncPlayback()
    }

    // Hidden frames do not advance the show. Resume rebases the clock to the
    // next display tick while preserving a user's explicit pause.
    private func syncPlayback() {
        if playbackPaused || tracking != .tracking || aligning {
            character.pause()
        } else {
            character.resume()
        }
    }

    func display(at timestamp: TimeInterval) -> SphereDisplay {
        character.update(timestampSeconds: timestamp)
        return SphereDisplay(character: character)
    }

    var mode: InteractionMode { experience.mode }
    var tracking: TrackingStatus { experience.tracking }
    var parameters: PlacementParameters? { experience.placement?.parameters }

    func updateTracking(_ status: TrackingStatus) {
        guard tracking != status else { return }
        objectWillChange.send()
        experience.updateTracking(status: status)
        // A scan belongs to one unbroken stretch of tracking.
        if status != .tracking { endScan(status == .interrupted ? .suspended : .trackingLost) }
        syncPlayback()
        if mode != .locked {
            landmarks.suspend()
            setAligning(false)
        }
        if mode != .locked && spill.editing != nil { editLighting(nil) }
        if mode != .locked && roof.editing { editRoof(false) }
        if mode == .scanning { _ = experience.beginAiming() }
        if status == .tracking && mode == .aiming && !addingModel && scan == nil && !skippedScan { rescan() }
    }

    /// The last tap was at or above the horizon or on furniture, where there is no ground.
    @Published private(set) var missedGround = false

    @discardableResult
    func placeOnGround(_ selection: SpherePlacement) -> Bool {
        guard let spot = selection.onGround(eyeHeightMeters: eyeHeight) else {
            missedGround = mode == .aiming
            return false
        }
        guard place(spot.atStartingSize(model: model.slot)) else { return false }
        finishPlacing()
        return true
    }

    /// The floor ARKit measured at this range along the tap. No height has to be assumed here.
    @discardableResult
    func placeOnFloor(_ selection: SpherePlacement, distance: Double) -> Bool {
        guard mode == .aiming, !aligning, let spot = selection.onFloor(distanceMeters: distance) else { return false }
        leaveScan(.placed)
        guard place(spot.atStartingSize(model: model.slot)) else { return false }
        finishPlacing()
        return true
    }

    /// The tap landed on furniture.
    func refuseSurface() {
        missedGround = mode == .aiming
    }

    /// Stands on a floor in reach, so it needs that floor's real parallax.
    var nearby: Bool { experience.placement?.parameters.nearby ?? false }

    /// One shared world frame. Retain the original anchor while adding or selecting other models.
    private var anchorModel: SkylineModel?
    private(set) var anchorPoint: SIMD3<Float>?
    private(set) var hasNearbyModel = false

    @discardableResult
    func place(_ selection: SpherePlacement) -> Bool {
        guard !aligning, experience.place(placement: selection) else { return false }
        missedGround = false
        turn = 0
        turnBeforeAdjustment = nil
        if model == .sphere { restartPlayback() }
        refresh()
        return true
    }

    /// Width of the sphere, height of a figure.
    var realSize: Double { model.slot.realSizeMeters }

    /// Nil where the viewer would end up inside the model.
    var parametersAtRealSize: PlacementParameters? {
        guard let current = experience.placement, let parameters = PlacementParameters.companion.onGround(
            distanceMeters: current.parameters.distanceMeters, diameterMeters: realSize
        ), current.adjusted(parameters: parameters) != nil else { return nil }
        return parameters
    }

    @discardableResult
    func adjust(_ parameters: PlacementParameters) -> Bool {
        guard let revised = experience.placement?.adjusted(parameters: parameters),
              experience.updatePlacement(placement: revised) else { return false }
        refresh()
        return true
    }

    func lock() {
        guard experience.lock() else { return }
        previousPose = nil
        turnBeforeAdjustment = nil
        refresh()
    }

    func beginAdjusting() {
        if experience.beginAdjusting() {
            cleanView = false
            turnBeforeAdjustment = turn
            if model == .unit01 { previousPose = pose }
            setAligning(false)
            setCorrection(false)
            if spill.editing != nil { editLighting(nil) }
            if roof.editing { editRoof(false) }
            refresh()
        }
    }

    func cancel() {
        guard experience.cancel() else { return }
        alignmentGeneration &+= 1
        cleanView = false
        missedGround = false
        if let turnBeforeAdjustment { turn = turnBeforeAdjustment }
        if let previousPose { pose = previousPose }
        previousPose = nil
        turnBeforeAdjustment = nil
        refresh()
    }

    func reset() {
        guard experience.beginReset() else { return }
        alignmentGeneration &+= 1
        cleanView = false
        setAligning(false)
        setCorrection(false)
        presetMessage = nil
        _ = experience.finishReset()
        failedModels.removeAll()
        previousPose = nil
        missedGround = false
        turnBeforeAdjustment = nil
        spill.editing = nil
        roof = RoofMask()
        refresh()
        endScan(.reset)
        // The next tracked frame starts a new scan.
        skippedScan = false
    }

    private func refresh(alignedSun: SIMD3<Float>? = nil) {
        var next = [SkylineModel: SphereInstance]()
        var anchors = [SkylineModel: SIMD3<Float>]()
        hasNearbyModel = false
        for key in SkylineModel.allCases {
            guard let site = experience.placementFor(model: key.slot) else {
                turns[key] = nil
                continue
            }
            let c = site.center, origin = site.origin
            let center = SIMD3(Float(c.xMeters), Float(c.yMeters), Float(c.zMeters))
            let eye = SIMD3(Float(origin.xMeters), Float(origin.yMeters), Float(origin.zMeters))
            // A turn or drag must leave the sun fixed in world coordinates.
            next[key] = SphereInstance(center: center, radius: Float(site.parameters.diameterMeters * 0.5),
                                       origin: eye, turn: Float(-(turns[key] ?? 0) * .pi / 180),
                                       sun: alignedSun ?? instances[key]?.sun)
            let near = site.parameters.nearby
            hasNearbyModel = hasNearbyModel || near
            anchors[key] = near ? center - SIMD3(0, Float(site.parameters.elevationOffsetMeters), 0) : eye
        }
        if anchorModel.flatMap({ anchors[$0] }) == nil {
            anchorModel = SkylineModel.allCases.first { anchors[$0] != nil }
        }
        anchorPoint = anchorModel.flatMap { anchors[$0] }
        instances = next
        if presetStore != nil, !addingModel, mode != .adjusting,
           UserDefaults.standard.string(forKey: Self.modelKey) != model.rawValue {
            UserDefaults.standard.set(model.rawValue, forKey: Self.modelKey)
        }
        refreshLighting()
    }
}
