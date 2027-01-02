import AVFoundation
import SharedLogic
import UIKit
import VideoToolbox

/// Everything one building scan saw and decided, in the format of docs/SCAN_RECORDING.md.
///
/// The main thread and the survey queue only hand over values. All file and video work happens on one
/// background queue, in the order it was handed over. A failure here ends the recording, never the scan.
final class ScanRecorder: @unchecked Sendable {
    enum End: String {
        case placed, finished, skipped, rescan, trackingLost, reset, suspended, timeLimit, switchedOff
        /// The recorder itself broke. The event says how.
        case failed
    }

    /// What only the renderer knows about a frame.
    struct Shot {
        let orientation: Int
        let tracking: String
        let exposure: Double
        let ev: Double
        let thermal: Int
    }

    struct TrackingChange {
        let time: TimeInterval
        let reason: String
    }

    static let longest: TimeInterval = 60
    private static let mostViews = 60
    private static let kept = 5
    private static let leastFreeBytes: Int64 = 1_000_000_000

    /// Running or not, and why not if something went wrong.
    @MainActor var changed: ((Bool, String?) -> Void)?

    // Main thread only.
    private let started = CACurrentMediaTime()
    private var finished = false
    private var lastVideo = -Double.infinity

    // Survey queue only.
    private var nextView = 0
    private var admittedViews = 0

    /// Camera buffers waiting to be scaled. Never more than two are kept from the camera.
    private let videoSlots = DispatchSemaphore(value: 2)
    /// Copied images waiting for the disk.
    private let viewSlots = DispatchSemaphore(value: 6)

    // File queue only, from here on.
    private let queue = DispatchQueue(label: "Scan recording", qos: .utility, autoreleaseFrequency: .workItem)
    private var directory: URL?
    private var events: FileHandle?
    private var images: FileHandle?
    private var video: ScanVideo?
    private var closing = false
    private var problem: String?
    private var imageOffset = 0
    private var frames = 0, views = 0, videoFrames = 0, videoDropped = 0, viewsOmitted = 0

    @MainActor
    init(model: SceneModel, trackingBefore: [TrackingChange]) {
        var system = utsname()
        uname(&system)
        let device = withUnsafeBytes(of: &system.machine) { String(decoding: $0.prefix { $0 != 0 }, as: UTF8.self) }
        let start: [String: Any] = [
            "event": "start", "time": started, "version": 1, "os": UIDevice.current.systemVersion, "device": device,
            "build": Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "unknown", "model": model.name,
            "trackingBefore": trackingBefore.filter(\.time.isFinite).map { ["time": $0.time, "reason": $0.reason] as [String: Any] }
        ]
        let now = Date()
        queue.async { self.open(now, start) }
        self.model(model)
    }

    // MARK: Main thread

    /// Call right after the scan advanced. A new image also goes to the video, unless that is behind.
    @MainActor
    func frame(_ result: BlueprintFrame, seconds: TimeInterval, reducedMotion: Bool, camera: CameraSnapshot,
               numbers: CameraNumbers, image: CVPixelBuffer?, shot: Shot?) {
        guard !finished else { return }
        let now = CACurrentMediaTime()
        guard now - started < Self.longest else { return finish(.timeLimit) }
        var fields: [String: Any] = [
            "event": "frame", "time": now, "cameraTime": camera.timestamp, "fresh": image != nil, "seconds": seconds,
            "camera": numbers.array, "displayToImage": camera.displayToImage.array.map(Double.init),
            "reducedMotion": reducedMotion, "phase": result.phase.name, "status": result.status,
            "readout": result.readout, "offersSpot": result.offersSpot, "walls": Int(result.panels.size) / 12
        ]
        if let shot {
            fields["orientation"] = shot.orientation
            fields["tracking"] = shot.tracking
            fields["exposure"] = shot.exposure
            fields["ev"] = shot.ev
            fields["thermal"] = shot.thermal
        }
        let time = camera.timestamp
        // A little early still counts as the next thirtieth, because camera times jitter.
        nonisolated(unsafe) var pending = image.flatMap { time - lastVideo >= 1.0 / 30 - 0.004 ? $0 : nil }
        let wanted = pending != nil
        let admitted = wanted && videoSlots.wait(timeout: .now()) == .success
        if admitted { lastVideo = time } else { pending = nil }
        queue.async { [self, fields] in
            var fields = fields
            let written = pending.map { film($0, time) } ?? false
            fields["video"] = !wanted ? "skipped" : written ? "written" : "dropped"
            // Back to the camera before the disk is touched.
            pending = nil
            if admitted { videoSlots.signal() }
            guard !closing else { return }
            if wanted && !written { videoDropped += 1 }
            frames += 1
            write(fields)
        }
    }

    @MainActor
    func accept(view: Int) { event("accept", ["view": view]) }

    @MainActor
    func model(_ slot: SceneModel) { event("model", ["slot": slot.name]) }

    @MainActor
    func floor(_ value: Int32) { event("floor", ["value": Int(value)]) }

    /// The tap is judged against the frame on screen, which is older than the latest one.
    @MainActor
    func tap(_ pixel: CGPoint, seconds: Double, shown: TimeInterval, placed: Bool) {
        event("tap", ["x": Double(pixel.x), "y": Double(pixel.y), "seconds": seconds, "placed": placed, "cameraTime": shown])
    }

    @MainActor
    func offer(seconds: Double, placed: Bool) { event("offer", ["seconds": seconds, "placed": placed]) }

    @MainActor
    func tracking(_ change: TrackingChange) {
        guard !finished else { return }
        queue.async { self.write(["event": "tracking", "time": change.time, "reason": change.reason]) }
    }

    @MainActor
    private func event(_ name: String, _ fields: [String: Any]) {
        guard !finished else { return }
        let all = fields.merging(["event": name, "time": CACurrentMediaTime()]) { $1 }
        queue.async { self.write(all) }
    }

    /// Returns at once. Nothing is recorded afterwards, and the files close in the background,
    /// with time asked from the system in case the app is being suspended.
    @MainActor
    func finish(_ reason: End) {
        guard !finished else { return }
        finished = true
        let time = CACurrentMediaTime()
        let task = ClosingTime()
        queue.async { self.close(reason, time) { DispatchQueue.main.async { task.end() } } }
        changed?(false, nil)
    }

    // MARK: Survey queue

    /// Whether the next image should be copied. Each image that is surveyed gets a number either way.
    func admitsView() -> Bool {
        guard admittedViews < Self.mostViews, viewSlots.wait(timeout: .now()) == .success else { return false }
        admittedViews += 1
        return true
    }

    /// The image was not surveyed after all.
    func releaseView() {
        admittedViews -= 1
        viewSlots.signal()
    }

    /// One image the surveyor read, before its result reaches the main thread.
    /// `bytes` is the luminance followed by the color, or nil if it was not admitted.
    func view(_ bytes: Data?, cameraTime: TimeInterval, camera: CameraNumbers, width: Int, height: Int,
              tintWidth: Int, tintHeight: Int, milliseconds: Double, survey: SiteSurvey?) -> Int {
        let id = nextView
        nextView += 1
        guard let bytes else {
            queue.async { self.viewsOmitted += 1 }
            return id
        }
        var fields: [String: Any] = [
            "event": "view", "time": CACurrentMediaTime(), "id": id, "cameraTime": cameraTime, "camera": camera.array,
            "width": width, "height": height, "tintWidth": tintWidth, "tintHeight": tintHeight,
            "lumaBytes": width * height, "tintBytes": bytes.count - width * height,
            "milliseconds": milliseconds, "added": survey != nil
        ]
        if let survey {
            fields["samples"] = Int(survey.samples)
            fields["dark"] = survey.dark
        }
        queue.async { [self, fields] in
            defer { viewSlots.signal() }
            guard !closing, let images else { return }
            do {
                // The image comes first, so a line never points past the end of the file.
                try images.write(contentsOf: bytes)
                var fields = fields
                fields["offset"] = imageOffset
                imageOffset += bytes.count
                views += 1
                write(fields)
            } catch { fail(error) }
        }
        return id
    }

    // MARK: File queue

    private func open(_ date: Date, _ start: [String: Any]) {
        do {
            let files = FileManager.default
            let documents = try files.url(for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
            let free = try documents.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
                .volumeAvailableCapacityForImportantUsage ?? 0
            guard free >= Self.leastFreeBytes else {
                closing = true
                return stop("Scans aren’t recorded with less than 1 GB free.")
            }
            var scans = documents.appendingPathComponent("Scans", isDirectory: true)
            try files.createDirectory(at: scans, withIntermediateDirectories: true)
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try scans.setResourceValues(values)

            let format = DateFormatter()
            format.locale = Locale(identifier: "en_US_POSIX")
            format.timeZone = TimeZone(identifier: "UTC")
            format.dateFormat = "yyyyMMdd-HHmmss-SSS"
            let folder = scans.appendingPathComponent("scan-" + format.string(from: date), isDirectory: true)
            try files.createDirectory(at: folder, withIntermediateDirectories: false)
            directory = folder
            events = try Self.create(folder.appendingPathComponent("events.jsonl"))
            images = try Self.create(folder.appendingPathComponent("views.bin"))
            write(start)

            // The names sort by time.
            let all = try files.contentsOfDirectory(atPath: scans.path).filter { $0.hasPrefix("scan-") }.sorted()
            for old in all.dropLast(Self.kept) { try? files.removeItem(at: scans.appendingPathComponent(old)) }
        } catch { return fail(error) }
        guard !closing else { return }
        DispatchQueue.main.async { if !self.finished { self.changed?(true, nil) } }
    }

    private static func create(_ url: URL) throws -> FileHandle {
        try Data().write(to: url, options: .withoutOverwriting)
        return try FileHandle(forWritingTo: url)
    }

    /// Each line goes straight to the system, so it survives a crash of the app.
    private func write(_ fields: [String: Any]) {
        guard !closing else { return }
        do { try append(fields) } catch { fail(error) }
    }

    private func append(_ fields: [String: Any]) throws {
        // JSON has no way to write a number that is not finite.
        let valid = JSONSerialization.isValidJSONObject(fields) ? fields
            : fields.filter { JSONSerialization.isValidJSONObject([$0.value]) }
        var line = try JSONSerialization.data(withJSONObject: valid)
        line.append(10)
        try events?.write(contentsOf: line)
    }

    private func film(_ image: CVPixelBuffer, _ time: TimeInterval) -> Bool {
        guard !closing, let directory else { return false }
        do {
            let film = try video ?? ScanVideo(directory.appendingPathComponent("camera.mov"), like: image, start: time)
            video = film
            guard let scaled = try film.scale(image), try film.append(scaled, time) else { return false }
            videoFrames += 1
            if videoFrames == 1 {
                write(["event": "video", "time": CACurrentMediaTime(), "videoStart": film.start,
                       "width": film.width, "height": film.height])
            }
            return true
        } catch {
            fail(error)
            return false
        }
    }

    private func fail(_ error: Error) {
        guard !closing else { return }
        let detail = error as NSError
        problem = "\(detail.localizedDescription) (\(detail.domain) \(detail.code))"
        close(.failed, CACurrentMediaTime()) {}
        stop("The last recording stopped. " + detail.localizedDescription)
    }

    /// Ended from here rather than by the scan.
    private func stop(_ message: String) {
        DispatchQueue.main.async {
            guard !self.finished else { return }
            self.finished = true
            self.changed?(false, message)
        }
    }

    private func close(_ reason: End, _ time: TimeInterval, _ done: @escaping @Sendable () -> Void) {
        guard !closing else { return done() }
        closing = true
        let complete: @Sendable () -> Void = { [self] in
            if problem == nil, let error = video?.error { problem = error.localizedDescription }
            video = nil
            var fields: [String: Any] = [
                "event": "end", "time": time, "reason": reason.rawValue, "frames": frames, "views": views,
                "videoFrames": videoFrames, "videoDropped": videoDropped, "viewsOmitted": viewsOmitted
            ]
            if let problem { fields["error"] = problem }
            try? append(fields)
            try? events?.close()
            try? images?.close()
            events = nil
            images = nil
            done()
        }
        // The movie closes first, so that its failure can still be written down.
        if let video { video.finish { self.queue.async(execute: complete) } } else { complete() }
    }
}

/// The camera picture in sensor orientation, small enough to watch. File queue only.
private final class ScanVideo {
    private enum Failure: LocalizedError {
        case unsupported, noBuffer, scaling(OSStatus)

        var errorDescription: String? {
            switch self {
            case .unsupported: "This iPhone can’t write the scan video."
            case .noBuffer: "No image buffer for the scan video."
            case .scaling(let status): "Couldn’t scale the camera image (\(status))."
            }
        }
    }

    let start: TimeInterval
    let width = 1280, height: Int
    private let writer: AVAssetWriter
    private let input: AVAssetWriterInput
    private let adaptor: AVAssetWriterInputPixelBufferAdaptor
    private let transfer: VTPixelTransferSession
    private var appended = false

    var error: Error? { writer.status == .failed ? writer.error : nil }

    init(_ url: URL, like image: CVPixelBuffer, start: TimeInterval) throws {
        self.start = start
        // 960 for the camera's usual shape.
        height = (width * CVPixelBufferGetHeight(image) / CVPixelBufferGetWidth(image) + 1) / 2 * 2
        writer = try AVAssetWriter(outputURL: url, fileType: .mov)
        // Written out every second, so a recording that is cut short still plays.
        writer.movieFragmentInterval = CMTime(value: 1, timescale: 1)
        let settings: [String: Any] = [
            AVVideoCodecKey: AVVideoCodecType.hevc, AVVideoWidthKey: width, AVVideoHeightKey: height,
            AVVideoCompressionPropertiesKey: [
                AVVideoAverageBitRateKey: 10_000_000, AVVideoExpectedSourceFrameRateKey: 30,
                AVVideoMaxKeyFrameIntervalDurationKey: 1, AVVideoAllowFrameReorderingKey: false
            ] as [String: Any]
        ]
        guard writer.canApply(outputSettings: settings, forMediaType: .video) else { throw Failure.unsupported }
        input = AVAssetWriterInput(mediaType: .video, outputSettings: settings)
        input.expectsMediaDataInRealTime = true
        input.mediaTimeScale = 90_000
        // The camera's own format, full range included.
        adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: CVPixelBufferGetPixelFormatType(image),
            kCVPixelBufferWidthKey as String: width, kCVPixelBufferHeightKey as String: height,
            kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()
        ])
        var session: VTPixelTransferSession?
        let status = VTPixelTransferSessionCreate(allocator: nil, pixelTransferSessionOut: &session)
        guard let session else { throw Failure.scaling(status) }
        transfer = session
        VTSessionSetProperty(session, key: kVTPixelTransferPropertyKey_RealTime, value: kCFBooleanTrue)
        guard writer.canAdd(input) else { throw Failure.unsupported }
        writer.add(input)
        guard writer.startWriting() else { throw writer.error ?? Failure.unsupported }
        writer.startSession(atSourceTime: .zero)
    }

    deinit { VTPixelTransferSessionInvalidate(transfer) }

    /// Nil while the encoder is behind.
    func scale(_ image: CVPixelBuffer) throws -> CVPixelBuffer? {
        guard writer.status == .writing else { throw writer.error ?? Failure.unsupported }
        guard input.isReadyForMoreMediaData else { return nil }
        var buffer: CVPixelBuffer?
        guard let pool = adaptor.pixelBufferPool,
              CVPixelBufferPoolCreatePixelBuffer(nil, pool, &buffer) == kCVReturnSuccess, let buffer else {
            throw Failure.noBuffer
        }
        // Equal color tags on both sides, so only the size changes.
        CVBufferPropagateAttachments(image, buffer)
        let status = VTPixelTransferSessionTransferImage(transfer, from: image, to: buffer)
        guard status == noErr else { throw Failure.scaling(status) }
        return buffer
    }

    func append(_ image: CVPixelBuffer, _ time: TimeInterval) throws -> Bool {
        let shown = CMTime(seconds: time - start, preferredTimescale: 90_000)
        guard adaptor.append(image, withPresentationTime: shown) else {
            if writer.status == .failed { throw writer.error ?? Failure.unsupported }
            return false
        }
        appended = true
        return true
    }

    func finish(_ done: @escaping @Sendable () -> Void) {
        guard writer.status == .writing else { return done() }
        guard appended else {
            writer.cancelWriting()
            return done()
        }
        input.markAsFinished()
        writer.finishWriting(completionHandler: done)
    }
}

/// Keeps the app awake long enough to close the files.
@MainActor
private final class ClosingTime {
    private var id = UIBackgroundTaskIdentifier.invalid

    init() {
        id = UIApplication.shared.beginBackgroundTask(withName: "Scan recording") { [weak self] in
            MainActor.assumeIsolated { self?.end() }
        }
    }

    func end() {
        guard id != .invalid else { return }
        UIApplication.shared.endBackgroundTask(id)
        id = .invalid
    }
}
