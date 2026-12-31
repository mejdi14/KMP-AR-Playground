import AVFoundation
import Metal
import SharedLogic
import os

enum FormaPhotoMode: String, CaseIterable, Sendable {
    case twoCodes = "Two codes"
    case oneCode = "One code"
    case screenLock = "Screen lock"

    var trackingMode: FormaTrackingMode {
        switch self {
        case .twoCodes: return .twoCodes
        case .oneCode: return .oneCode
        case .screenLock: return .screenLock
        }
    }
}

/// A fresh capture and tracker per activation. Session changes are serialized even
/// across quick retries. Only the serial sample delegate touches the tracker.
final class FormaCapture: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    enum Failure: Error {
        case camera, interrupted, graphics, mesh

        var message: String {
            switch self {
            case .camera: return "Couldn’t open the rear camera. Close other camera apps and try again."
            case .interrupted: return "The camera stopped. Check that the rear camera is available and try again."
            case .graphics: return "Couldn’t display the 3D view. Try starting the camera again."
            case .mesh: return "The product models are missing or damaged. Reinstall the app to restore them."
            }
        }
    }

    // A distinct selection even when the user switches away and back between samples.
    private final class Selection: Sendable {
        let mode: FormaPhotoMode
        let since = FormaCapture.now

        init(_ mode: FormaPhotoMode) { self.mode = mode }
    }

    private struct Mailbox {
        var selection: Selection
        var rotation: Int32 = 90
        var latest: FormaFrame?
        var stopped = false
    }

    private static let sessions = DispatchQueue(label: "forma.sessions", qos: .userInitiated)
    private let samples = DispatchQueue(label: "forma.frames", qos: .userInitiated)
    private let session = AVCaptureSession()
    private let output = AVCaptureVideoDataOutput()
    private let mailbox: OSAllocatedUnfairLock<Mailbox>
    private var observers: [NSObjectProtocol] = []
    private var fieldOfView = 0.0
    private var tracking: (selection: Selection, tracker: FormaTracker)?
    private var lastTimestamp: Int64 = -1
    private var lastRotation: Int32?

    static var now: Int64 {
        CMClockGetTime(CMClockGetHostTimeClock()).convertScale(1000, method: .roundTowardZero).value
    }

    init(mode: FormaPhotoMode) {
        mailbox = OSAllocatedUnfairLock(initialState: Mailbox(selection: Selection(mode)))
        super.init()
    }

    func select(_ mode: FormaPhotoMode) {
        mailbox.withLock {
            $0.selection = Selection(mode)
            $0.latest = nil
        }
    }

    func latest(rotation: Int32) -> FormaFrame? {
        mailbox.withLock { state in
            state.rotation = rotation
            return state.latest
        }
    }

    func start(device: MTLDevice, report: @escaping @MainActor (Result<FormaRenderer, Failure>) -> Void) {
        Self.sessions.async { [self] in
            guard !mailbox.withLock({ $0.stopped }) else { return }
            do {
                let renderer = try FormaRenderer(device: device)
                guard !mailbox.withLock({ $0.stopped }) else { return }
                try configureCamera()
                let events: [Notification.Name] = [AVCaptureSession.runtimeErrorNotification,
                                                   AVCaptureSession.wasInterruptedNotification]
                observers = events.map { event in
                    NotificationCenter.default.addObserver(forName: event, object: session, queue: nil) { _ in
                        DispatchQueue.main.async { report(.failure(.interrupted)) }
                    }
                }
                guard !mailbox.withLock({ $0.stopped }) else { return }
                session.startRunning()
                guard session.isRunning, !session.isInterrupted else { throw Failure.interrupted }
                DispatchQueue.main.async { report(.success(renderer)) }
            } catch {
                let failure: Failure
                switch error {
                case let problem as Failure: failure = problem
                case FormaRenderer.Failure.mesh: failure = .mesh
                default: failure = .graphics
                }
                DispatchQueue.main.async { report(.failure(failure)) }
            }
        }
    }

    func stop() {
        mailbox.withLock {
            $0.stopped = true
            $0.latest = nil
        }
        Self.sessions.async { [self] in
            for observer in observers { NotificationCenter.default.removeObserver(observer) }
            observers.removeAll()
            output.setSampleBufferDelegate(nil, queue: nil)
            session.stopRunning()
            samples.async { [self] in tracking = nil }
        }
    }

    /// Wait for camera release before enabling another camera role, including Night Sphere.
    static func afterRelease(_ action: @escaping @MainActor () -> Void) {
        sessions.async { DispatchQueue.main.async { action() } }
    }

    private func configureCamera() throws {
        guard AVCaptureDevice.authorizationStatus(for: .video) == .authorized,
              let camera = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
              let input = try? AVCaptureDeviceInput(device: camera) else { throw Failure.camera }
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        if session.canSetSessionPreset(.hd1280x720) { session.sessionPreset = .hd1280x720 }
        guard session.canAddInput(input) else { throw Failure.camera }
        session.addInput(input)
        guard session.canAddOutput(output) else { throw Failure.camera }
        session.addOutput(output)
        let format = kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
        guard output.availableVideoPixelFormatTypes.contains(format) else { throw Failure.camera }
        output.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: format]
        output.alwaysDiscardsLateVideoFrames = true
        guard let connection = output.connection(with: .video),
              connection.isVideoRotationAngleSupported(0) else { throw Failure.camera }
        connection.videoRotationAngle = 0
        if connection.isVideoMirroringSupported {
            connection.automaticallyAdjustsVideoMirroring = false
            connection.isVideoMirrored = false
        }
        if connection.isVideoStabilizationSupported { connection.preferredVideoStabilizationMode = .off }
        if connection.isCameraIntrinsicMatrixDeliverySupported {
            connection.isCameraIntrinsicMatrixDeliveryEnabled = true
        }
        fieldOfView = Double(camera.activeFormat.videoFieldOfView)
        output.setSampleBufferDelegate(self, queue: samples)
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sample: CMSampleBuffer,
                       from connection: AVCaptureConnection) {
        guard let (rotation, selection) = mailbox.withLock({ $0.stopped ? nil : ($0.rotation, $0.selection) }),
              let image = sample.imageBuffer,
              CVPixelBufferGetPixelFormatType(image) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
              CVPixelBufferGetPlaneCount(image) == 2,
              let clock = session.synchronizationClock else { return }
        let time = CMSyncConvertTime(sample.presentationTimeStamp, from: clock, to: CMClockGetHostTimeClock())
        guard time.isNumeric else { return }
        let timestamp = time.convertScale(1000, method: .roundTowardZero).value
        // A queued exposure may predate the change even if its delegate runs afterwards.
        guard timestamp > selection.since, timestamp > lastTimestamp else { return }
        if tracking?.selection !== selection {
            let tracker = FormaTrackerKt.formaTracker(mode: selection.mode.trackingMode, handheld: true)
            tracking = (selection, tracker)
        }
        guard let tracker = tracking?.tracker else { return }
        if lastRotation != rotation {
            tracker.reset()
            lastRotation = rotation
        }
        lastTimestamp = timestamp
        let camera = calibration(sample, width: Int32(CVPixelBufferGetWidthOfPlane(image, 0)),
                                 height: Int32(CVPixelBufferGetHeightOfPlane(image, 0)), rotation: rotation)
        let pose = track(image, tracker: tracker, camera: camera, timestamp: timestamp)
        // Core Video retains this read-only sample until the last GPU reference is released.
        mailbox.withLockUnchecked { state in
            guard !state.stopped, state.selection === selection, state.rotation == rotation else { return }
            state.latest = FormaFrame(image: image, timestamp: timestamp, rotation: rotation, pose: pose)
        }
    }

    private func track(_ image: CVPixelBuffer, tracker: FormaTracker, camera: FormaCamera,
                       timestamp: Int64) -> FormaPose? {
        guard CVPixelBufferLockBaseAddress(image, .readOnly) == kCVReturnSuccess else { return nil }
        defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
        guard let plane = CVPixelBufferGetBaseAddressOfPlane(image, 0) else { return nil }
        let stride = CVPixelBufferGetBytesPerRowOfPlane(image, 0)
        let luma = Data(bytesNoCopy: plane, count: stride * Int(camera.height), deallocator: .none)
        return tracker.trackData(luma: luma, rowStride: Int32(stride), pixelStride: 1, offset: 0,
                                 camera: camera, timestampMillis: timestamp)
    }

    private func calibration(_ sample: CMSampleBuffer, width: Int32, height: Int32, rotation: Int32) -> FormaCamera {
        if let data = CMGetAttachment(sample, key: kCMSampleBufferAttachmentKey_CameraIntrinsicMatrix,
                                      attachmentModeOut: nil) as? Data,
           data.count >= MemoryLayout<simd_float3x3>.size {
            let matrix = data.withUnsafeBytes { $0.loadUnaligned(as: simd_float3x3.self) }
            let fx = Double(matrix[0].x), fy = Double(matrix[1].y)
            let cx = Double(matrix[2].x), cy = Double(matrix[2].y)
            if fx.isFinite, fy.isFinite, fx > 0, fy > 0,
               (0...Double(width)).contains(cx), (0...Double(height)).contains(cy) {
                return FormaCamera(width: width, height: height, fx: fx, fy: fy, cx: cx, cy: cy,
                                   rotationDegrees: rotation)
            }
        }
        // Older formats may only provide a horizontal field of view.
        guard (1..<179).contains(fieldOfView) else {
            return FormaCamera.companion.approximate(width: width, height: height, rotationDegrees: rotation)
        }
        let focal = Double(width) / (2 * tan(fieldOfView * .pi / 360))
        return FormaCamera(width: width, height: height, fx: focal, fy: focal,
                           cx: Double(width) / 2, cy: Double(height) / 2, rotationDegrees: rotation)
    }
}
