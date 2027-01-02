import Foundation
import SharedLogic
import simd

@main
struct PresetChecks {
    @MainActor static func main() throws {
        let directory = FileManager.default.temporaryDirectory
            .appending(path: "SkylinePresetChecks-\(UUID().uuidString)", directoryHint: .isDirectory)
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = SkylinePresetStore(directory: directory)
        let source = SkylinePlacement(presetStore: store)
        precondition(source.presetStatus == .empty)
        source.savePreset()
        precondition(!FileManager.default.fileExists(atPath: store.file.path))
        source.updateTracking(.tracking)
        let original = tap(eye: [0, 0, 0], ray: [0, 0, -500])
        precondition(source.place(original))
        let parameters = PlacementParameters.companion.create(
            distanceMeters: 625, diameterMeters: 210, elevationOffsetMeters: -12
        )!
        precondition(source.adjust(parameters))
        source.pavementFinish = .wet
        precondition(source.pavementFinish == .dry && !source.glassFacades)
        source.lock()
        source.pavementFinish = .damp
        source.glassFacades = true
        precondition(source.pavementFinish == .damp && source.spill.streetData[3] == 5)
        source.pavementFinish = .wet
        precondition(source.glassFacades && source.spill.streetData[3] == 6)
        source.setStyle(.lightShow)
        source.setStrengths(spill: 0.8, bloom: 0.2)
        source.editRoof(true)
        source.markRoof(original)
        source.markRoof(tap(eye: [1, 0, 0], ray: [140, 0, -480]))
        source.updateRoof(source.roofline.adjusted(depthMeters: 50))
        source.editRoof(false)
        source.editLighting(.facade)
        source.markRecipient(original)
        source.editLighting(.pavement)
        source.markRecipient(tap(eye: [2, 0, 0], ray: [-140, 0, -480]))
        source.editLighting(nil)
        source.setCorrection(true)
        source.savePreset()
        precondition(source.presetStatus == .available)
        let first = try Data(contentsOf: store.file)

        // A partial staging file from an interrupted replacement never loads as a preset.
        try Data(first.prefix(12)).write(to: directory.appending(path: "skyline.json.in-progress"))
        let restore = SkylinePlacement(presetStore: store)
        precondition(restore.presetStatus == .available && restore.sphere == nil)
        restore.beginRestoringPreset()
        precondition(!restore.aligning && restore.sphere == nil)
        restore.updateTracking(.tracking)
        let generation = restore.alignmentGeneration
        restore.beginRestoringPreset()
        precondition(restore.restoringPreset && restore.acceptingMarks && restore.alignmentGeneration != generation)
        precondition(restore.sphere == nil && restore.roof.points.isEmpty && restore.spill.facade == nil)
        precondition(restore.style == .blueCharacter && !restore.place(original))
        restore.setAligning(false)
        precondition(!restore.aligning && restore.mode == .aiming && restore.sphere == nil)
        restore.beginRestoringPreset()
        restore.updateTracking(.limited)
        precondition(!restore.aligning && restore.sphere == nil && !restore.realign(original))
        restore.updateTracking(.tracking)
        restore.beginRestoringPreset()
        precondition(!restore.realign(tap(eye: [0, 0, 0], ray: [0, 500, 0])))
        precondition(restore.alignmentFailed && restore.restoringPreset && restore.sphere == nil)

        // A surveyed wall is still geometry when a manual patch owns the light.
        restore.setAligning(false)
        var surveyed = try JSONSerialization.jsonObject(with: first) as! [String: Any]
        surveyed["walls"] = [["ax": 105, "az": -730, "bx": 210, "bz": -730, "bottom": -54, "height": 105]]
        try JSONSerialization.data(withJSONObject: surveyed).write(to: store.file)
        restore.beginRestoringPreset()
        let aligned = tap(eye: [8, 3, 5], ray: [500, 0, 0])
        precondition(restore.realign(aligned) && restore.mode == .locked)
        precondition(restore.sphere!.center == [633, -9, 5] && restore.sphere!.radius == 105)
        precondition(restore.style == .lightShow && restore.settings.bloomStrength == 0.2)
        precondition(restore.roofline.depthMeters == 50 && restore.roof.points.count == 2 && !restore.canUndoRoofline)
        precondition(restore.roof.points[0] == [58, 3, 5, 1])
        precondition(restore.spill.facade?.center == [633, 3, 5] && restore.spill.pavement != nil)
        precondition(restore.spill.strength == 0.8 && !restore.correctionEnabled)
        precondition(restore.pavementFinish == .wet && restore.glassFacades)
        precondition(restore.spill.streetData.prefix(8).elementsEqual([0, 1, 0, 6, 1, -1, 2, -1]))
        restore.editLighting(.facade)
        restore.updateRegion(nil)
        restore.editLighting(nil)
        let wall = restore.spill.streetData
        precondition(wall[0] == 0 && wall[2] == 1)
        restore.beginAdjusting()
        restore.setTurn(90)
        precondition(restore.spill.streetData == wall)
        let resized = PlacementParameters.companion.create(
            distanceMeters: 625, diameterMeters: 105, elevationOffsetMeters: -12
        )!
        precondition(restore.adjust(resized) && restore.spill.streetData[4] == 2)
        restore.cancel()
        precondition(restore.spill.streetData == wall)

        let live = restore.sphere
        restore.setCorrection(true)
        restore.beginRestoringPreset()
        precondition(restore.restoringPreset && !restore.correctionEnabled)
        restore.setAligning(false)
        precondition(restore.sphere == live && restore.mode == .locked)
        restore.savePreset()
        let replacement = try Data(contentsOf: store.file)
        precondition(replacement != first)
        precondition(SkylinePlacement(presetStore: store).presetStatus == .available)
        restore.beginRestoringPreset()
        restore.deletePreset()
        precondition(!restore.aligning && restore.sphere == live && restore.presetStatus == .empty)
        restore.deletePreset()
        precondition(SkylinePlacement(presetStore: store).presetStatus == .empty)
        restore.reset()
        precondition(restore.sphere == nil && restore.spill.strength == 0.8)
        precondition(restore.pavementFinish == .dry && !restore.glassFacades)

        // Corruption, invalid UTF-8, an old version, and oversized input cannot publish a scene.
        let old = String(decoding: first, as: UTF8.self).replacingOccurrences(of: "\"version\":1", with: "\"version\":0")
        for invalid in [Data(first.prefix(12)), Data([0xff]), Data(old.utf8), Data(repeating: 32, count: 40_000)] {
            try invalid.write(to: store.file)
            let unreadable = SkylinePlacement(presetStore: store)
            precondition(unreadable.presetStatus == .unreadable)
            unreadable.updateTracking(.tracking)
            unreadable.beginRestoringPreset()
            precondition(!unreadable.aligning && unreadable.sphere == nil)
            unreadable.deletePreset()
            precondition(unreadable.presetStatus == .empty)
        }
        print("Preset storage, replacement, cancellation, fresh-world alignment, invalid data and deletion passed.")
    }

    private static func tap(eye: SIMD3<Double>, ray: SIMD3<Double>) -> SpherePlacement {
        func point(_ value: SIMD3<Double>) -> WorldPoint {
            WorldPoint.companion.create(xMeters: value.x, yMeters: value.y, zMeters: value.z)!
        }
        return SpherePlacement(origin: point(eye), center: point(eye + ray), parameters: PlacementParameters.companion.DEFAULT)
    }
}
