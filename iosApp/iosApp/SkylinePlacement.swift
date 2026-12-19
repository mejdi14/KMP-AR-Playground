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
    var placementCamera: PlacementCamera? {
        guard hasValidPose else { return nil }
        let pose = view.inverse
        let t = pose.columns.3
        guard let origin = WorldPoint.companion.create(
            xMeters: Double(t.x), yMeters: Double(t.y), zMeters: Double(t.z)
        ) else { return nil }
        let q = simd_quatf(pose).vector
        let p = projection.columns
        return PlacementCamera.companion.create(
            origin: origin, qx: Double(q.x), qy: Double(q.y), qz: Double(q.z), qw: Double(q.w),
            widthPixels: viewport.width, heightPixels: viewport.height,
            p00: Double(p.0.x), p11: Double(p.1.y), p02: Double(p.2.x), p12: Double(p.2.y),
            nearMeters: Self.near, farMeters: Self.far
        )
    }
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
    private(set) var scan: SkylineScan?
    @Published private(set) var scanPhase: ScanPhase?
    @Published private(set) var scanPercent: Int32 = 0

    func rescan() {
        guard sphere == nil, !aligning else { return }
        alignmentGeneration &+= 1
        scan = SkylineScan()
        scanPercent = 0
        scanPhase = .mapping
    }

    func manual() {
        alignmentGeneration &+= 1
        scan = nil
        scanPhase = nil
    }

    func scanFrame(_ camera: CameraSnapshot, image: CVPixelBuffer) -> ScanFrame? {
        guard let scan, scanPhase != .weak, !aligning, let calibration = camera.placementCamera else { return nil }
        let frame = scan.advance(camera: calibration, seconds: camera.timestamp,
                                 reducedMotion: systemReducedMotion || settings.reducedMotion,
                                 luma: scan.needsImage(seconds: camera.timestamp) ? camera.scanLuma(image) : nil)
        if frame.phase == .finished {
            manual()
            return nil
        }
        if scanPercent != frame.percent { scanPercent = frame.percent }
        if scanPhase != frame.phase { scanPhase = frame.phase }
        return frame
    }

    func choose(_ frame: ScanFrame, pixel: CGPoint, seconds: Double) -> Bool {
        guard mode == .aiming, !aligning,
              let choice = scan?.choose(frame: frame, x: pixel.x, y: pixel.y, seconds: seconds),
              place(choice) else { return false }
        lock()
        scanPhase = .revealing
        return true
    }

    private let presetStore: SkylinePresetStore?
    @Published private(set) var presetStatus = PresetStatus.empty
    @Published private(set) var presetMessage: String?
    var hasPresetStore: Bool { presetStore != nil }
    @Published private(set) var sphere: SphereInstance?
    @Published private(set) var spill = SpillLighting()

    @Published private(set) var roof = RoofMask()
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
        guard let presetStore, mode == .locked, !acceptingMarks else { return }
        guard let preset = experience.capturePreset() else {
            presetMessage = "Realign to a landmark near the horizon before saving."
            return
        }
        do {
            try presetStore.save(preset)
            presetStatus = .available
            presetMessage = "Preset saved on this device."
        } catch {
            _ = readPreset()
            presetMessage = "Couldn’t save the preset. Try again."
        }
    }

    func beginRestoringPreset() {
        guard (mode == .aiming || mode == .locked), !aligning, !roof.editing, spill.editing == nil else { return }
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
        guard aligning != enabled, !enabled || (mode == .locked && !acceptingMarks) else { return }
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
        switch alignment {
        case .current:
            aligned = experience.realign(selection: selection)
        case .preset(let preset):
            aligned = experience.restorePreset(preset: preset, selection: selection)
            if aligned {
                restartPlayback()
                presetMessage = "Preset restored and locked."
            }
        }
        guard aligned else {
            alignmentFailed = true
            return false
        }
        setAligning(false)
        refreshRoof()
        refreshLighting()
        refresh()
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

    func setStrengths(spill: Double, bloom: Double) {
        guard mode == .locked, let revised = NightSphereSettings.companion.create(
            bloomStrength: bloom, spillStrength: spill, reducedMotion: settings.reducedMotion
        ) else { return }
        experience.settings = revised
        self.spill.strength = Float(spill)
    }

    private func refreshLighting() {
        spill = SpillLighting(facade: experience.recipient(surface: .facade).map(SpillPatch.init),
                              pavement: experience.recipient(surface: .pavement).map(SpillPatch.init),
                              strength: Float(settings.spillStrength), editing: spill.editing)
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
    // next camera timestamp while preserving a user's explicit pause.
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
        if status != .tracking && scan != nil {
            if sphere == nil { rescan() } else { manual() }
        }
        syncPlayback()
        if mode != .locked {
            landmarks.suspend()
            setAligning(false)
        }
        if mode != .locked && spill.editing != nil { editLighting(nil) }
        if mode != .locked && roof.editing { editRoof(false) }
        if mode == .scanning { _ = experience.beginAiming() }
    }

    @discardableResult
    func place(_ selection: SpherePlacement) -> Bool {
        guard !aligning, experience.place(placement: selection) else { return false }
        restartPlayback()
        refresh()
        return true
    }

    @discardableResult
    func adjust(_ parameters: PlacementParameters) -> Bool {
        guard let revised = experience.placement?.adjusted(parameters: parameters),
              experience.updatePlacement(placement: revised) else { return false }
        refresh()
        return true
    }

    func lock() {
        if experience.lock() { refresh() }
    }

    func beginAdjusting() {
        if experience.beginAdjusting() {
            setAligning(false)
            setCorrection(false)
            if spill.editing != nil { editLighting(nil) }
            if roof.editing { editRoof(false) }
            refresh()
        }
    }

    func cancel() {
        if experience.cancel() { refresh() }
    }

    func reset() {
        guard experience.beginReset() else { return }
        setAligning(false)
        setCorrection(false)
        presetMessage = nil
        _ = experience.finishReset()
        spill = SpillLighting(strength: Float(settings.spillStrength))
        roof = RoofMask()
        refresh()
        rescan()
    }

    private func refresh() {
        sphere = experience.placement.map {
            let c = $0.center
            let origin = $0.origin
            return SphereInstance(center: [Float(c.xMeters), Float(c.yMeters), Float(c.zMeters)],
                                  radius: Float($0.parameters.diameterMeters * 0.5),
                                  origin: [Float(origin.xMeters), Float(origin.yMeters), Float(origin.zMeters)])
        }
    }
}
