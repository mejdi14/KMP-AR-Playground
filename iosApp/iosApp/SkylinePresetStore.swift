import Foundation
import SharedLogic

struct SkylinePresetStore {
    enum Saved {
        case empty
        case available(SkylinePreset)
        case unreadable
    }

    static let local = Self(directory: URL.applicationSupportDirectory.appending(path: "SkylinePresets", directoryHint: .isDirectory))

    let directory: URL
    var file: URL { directory.appending(path: "skyline.json", directoryHint: .notDirectory) }

    func read() -> Saved {
        do {
            let input = try FileHandle(forReadingFrom: file)
            defer { try? input.close() }
            let limit = Int(SkylinePresetCodec.shared.MAX_BYTES)
            guard let data = try input.read(upToCount: limit + 1), data.count <= limit,
                  let text = String(data: data, encoding: .utf8),
                  let preset = SkylinePresetCodec.shared.decode(text: text) else { return .unreadable }
            return .available(preset)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return .empty
        } catch {
            return .unreadable
        }
    }

    func save(_ preset: SkylinePreset) throws {
        var localDirectory = directory
        try FileManager.default.createDirectory(at: localDirectory, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try localDirectory.setResourceValues(values)
        let text = SkylinePresetCodec.shared.encode(preset: preset)
        try Data(text.utf8).write(to: file, options: [.atomic, .completeFileProtection])
    }

    func delete() throws {
        do {
            try FileManager.default.removeItem(at: file)
        } catch let error as CocoaError where error.code == .fileNoSuchFile {
            // Deleting an already absent preset is successful.
        }
    }
}
