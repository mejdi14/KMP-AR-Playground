import ARKit
import AVFoundation
import Combine
import MetalKit
import SharedLogic

@MainActor
final class SkylineRenderer: NSObject, ObservableObject, @preconcurrency ARSessionDelegate, MTKViewDelegate {
    enum Issue { case interrupted, failed }
    @Published private(set) var issue: Issue?
    let placement = SkylinePlacement(presetStore: .local)

    @Published private(set) var notice = TrackingHealth.Notice(
        reason: .initializing, coverCamera: true, offerRecalibration: false
    )
    @Published private(set) var diagnostics: String?
    private let showDiagnostics = ProcessInfo.processInfo.arguments.contains("-SkylineTrackingDiagnostics")
    private let request4K = ProcessInfo.processInfo.arguments.contains("-Skyline4K")
    private var captureFormat = ""
    private var nextDiagnostic: TimeInterval = 0
    private var health = TrackingHealth(now: CACurrentMediaTime())
    private var session = ARSession()
    private var activity = CameraActivity()
    private weak var surface: MTKView?
    private var cameraPass: CameraPass?
    private var opticalPass: OpticalPass?
    private var displayed: (selection: DisplayedCamera, time: TimeInterval, registration: Int, alignment: Int, scan: ScanFrame?)?
    private var displayGeneration = 0
    private var queue: MTLCommandQueue?
    private let frames = CameraFrameQueue()
    private var pacing = FramePacing()
    private var cameraFPS = 60
    private var thermal = ProcessInfo.ThermalState.nominal
    private let fixedQuality = OpticalPass.Quality.requested
    private let markLandmark = ProcessInfo.processInfo.arguments.contains("-SkylineLandmarkMarker")

    func attach(to view: MTKView) {
        if placement.sphere == nil { placement.rescan() }
        surface = view
        view.delegate = self
        view.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tapped(_:))))
        session.delegateQueue = .main
        session.delegate = self
    }

    @objc private func tapped(_ gesture: UITapGestureRecognizer) {
        guard let view = surface, gesture.view === view else { return }
        place(at: gesture.location(in: view))
    }

    func placeAtCenter() {
        guard let bounds = surface?.bounds else { return }
        place(at: CGPoint(x: bounds.midX, y: bounds.midY))
    }

    private func place(at point: CGPoint) {
        guard activity.rendering, placement.acceptingMarks,
              let view = surface,
              let orientation = orientation(of: view), let frame = session.currentFrame,
              case .normal = frame.camera.trackingState,
              let displayed, displayed.registration == placement.landmarks.generation,
              displayed.alignment == placement.alignmentGeneration,
              (0...0.2).contains(CACurrentMediaTime() - displayed.time),
              (0...0.2).contains(CACurrentMediaTime() - displayed.selection.camera.timestamp),
              let selection = displayed.selection.placement(
                at: point, orientation: orientation, bounds: view.bounds,
                drawableSize: view.drawableSize, latestTimestamp: frame.timestamp
              ) else { return }
        if placement.scan != nil, !placement.aligning {
            let bounds = view.bounds
            let pixel = CGPoint(x: (point.x - bounds.minX) * view.drawableSize.width / bounds.width,
                                y: (point.y - bounds.minY) * view.drawableSize.height / bounds.height)
            if let scan = displayed.scan, placement.choose(scan, pixel: pixel, seconds: frame.timestamp) {
                invalidateDisplay()
            }
        } else if placement.aligning {
            if placement.realign(selection) {
                invalidateDisplay()
            }
        } else if placement.roof.editing {
            placement.markRoof(selection)
        } else if placement.spill.editing != nil {
            placement.markRecipient(selection)
        } else if placement.place(selection) {
            invalidateDisplay()
        }
    }

    private func invalidateDisplay() {
        displayed = nil
        displayGeneration &+= 1
    }

    func setActive(_ active: Bool) {
        // SwiftUI may update this surface before the parent permission gate
        // has removed it following a trip to Settings.
        let authorized = AVCaptureDevice.authorizationStatus(for: .video) == .authorized
        apply(activity.setRequested(active && authorized && issue != .failed))
    }

    func recalibrate() {
        guard notice.offerRecalibration else { return }
        // A new ARSession gives an unambiguous world boundary, including for late delegates.
        session.delegate = nil
        session.pause()
        invalidateDisplay()
        placement.reset()
        activity = CameraActivity()
        session = ARSession()
        session.delegateQueue = .main
        session.delegate = self
        issue = nil
        setActive(true)
    }

    private func configureCapture(_ config: ARWorldTrackingConfiguration) {
        var mode = "Default"
        if request4K {
            if let format = ARWorldTrackingConfiguration.recommendedVideoFormatFor4KResolution {
                config.videoFormat = format
                mode = "4K"
            } else {
                mode = "4K unsupported · default"
            }
        }
        if showDiagnostics {
            captureFormat = "\n\(mode) · \(config.videoFormat.framesPerSecond) fps nominal"
        }
    }

    private func report(now: TimeInterval) {
        let current = health.poll(now: now)
        if current != notice {
            if current.reason != .normal { invalidateDisplay() }
            notice = current
        }
        placement.updateTracking(current.reason.status)
        if (showDiagnostics || placement.correctionEnabled) && now >= nextDiagnostic {
            nextDiagnostic = now + 0.5
            if placement.correctionEnabled { placement.landmarkStatus = placement.landmarks.status }
            guard showDiagnostics else { return }
            let sample = health.lastFrame.map { String(format: "%.3f s · %.0f ms old", $0, (now - $0) * 1000) }
            let quality = opticalPass?.quality.rawValue ?? "starting"
            let gpu = pacing.gpuMS > 0 ? String(format: "%.1f ms", pacing.gpuMS) : "n/a"
            let memory = (surface?.device?.currentAllocatedSize ?? 0) / 1_048_576
            let heat = switch thermal {
            case .nominal: "nominal"
            case .fair: "fair"
            case .serious: "serious"
            case .critical: "critical"
            @unknown default: "unknown"
            }
            var capture = captureFormat
            if health.lastFrame != nil, let frame = session.currentFrame {
                let image = frame.capturedImage
                let exposure = String(format: "%.2f ms", frame.camera.exposureDuration * 1000)
                capture += "\n\(CVPixelBufferGetWidth(image))×\(CVPixelBufferGetHeight(image)) · exposure \(exposure)"
            }
            diagnostics = current.reason.rawValue + " · " + (sample ?? "no frame") +
                "\n\(Int(pacing.rate.rounded()))/\(pacing.fps) sent/s · \(pacing.skips) busy · \(quality)" +
                "\nGPU \(gpu) · Metal \(memory) MiB · \(heat)" + capture
        }
    }

    private func awaitFreshFrame() {
        pacing = FramePacing()
        invalidateDisplay()
        let now = CACurrentMediaTime()
        health = TrackingHealth(now: now)
        report(now: now)
    }

    private func suspend(_ reason: TrackingHealth.Reason) {
        let now = CACurrentMediaTime()
        health.lose(reason, now: now)
        report(now: now)
    }

    private func apply(_ action: CameraActivity.Action) {
        switch action {
        case .run:
            awaitFreshFrame()
            if cameraPass == nil {
                guard let device = surface?.device, let queue = device.makeCommandQueue(),
                      let library = device.makeDefaultLibrary(),
                      let pass = try? CameraPass(device: device, library: library),
                      let optics = try? OpticalPass(device: device, library: library) else {
                    fail()
                    return
                }
                self.queue = queue
                cameraPass = pass
                opticalPass = optics
            }
            let configuration = ARWorldTrackingConfiguration()
            configuration.worldAlignment = .gravity
            configureCapture(configuration)
            cameraFPS = configuration.videoFormat.framesPerSecond
            session.run(configuration)
        case .pause:
            suspend(.interrupted)
            session.pause()
        case .none:
            break
        }
        surface?.isPaused = !activity.rendering
    }

    private func fail() {
        activity = CameraActivity()
        session.pause()
        surface?.isPaused = true
        suspend(.failed)
        issue = .failed
    }

    func session(_ session: ARSession, didFailWithError error: Error) {
        guard session === self.session else { return }
        fail()
    }

    func sessionWasInterrupted(_ session: ARSession) {
        guard session === self.session else { return }
        activity.interrupt()
        if activity.interrupted {
            suspend(.interrupted)
            surface?.isPaused = true
            issue = .interrupted
        }
    }

    func sessionInterruptionEnded(_ session: ARSession) {
        guard session === self.session, activity.interrupted else { return }
        if AVCaptureDevice.authorizationStatus(for: .video) != .authorized {
            setActive(false)
        }
        issue = nil
        apply(activity.resume())
        if activity.rendering { awaitFreshFrame() }
    }

    func sessionShouldAttemptRelocalization(_ session: ARSession) -> Bool {
        session === self.session && placement.sphere != nil
    }

    func mtkView(_ view: MTKView, drawableSizeWillChange size: CGSize) {
        invalidateDisplay()
        if placement.scan != nil { placement.rescan() }
    }

    private func orientation(of view: MTKView) -> UIInterfaceOrientation? {
        guard let scene = view.window?.windowScene,
              scene.activationState == .foregroundActive else { return nil }

        let orientation: UIInterfaceOrientation
        if #available(iOS 26, *) {
            orientation = scene.effectiveGeometry.interfaceOrientation
        } else {
            orientation = scene.interfaceOrientation
        }
        return orientation == .unknown ? nil : orientation
    }

    func draw(in view: MTKView) {
        guard activity.rendering, let orientation = orientation(of: view) else { return }
        thermal = ProcessInfo.processInfo.thermalState
        opticalPass?.quality = fixedQuality ?? (pacing.tier == .full ? .high : .compact)
        var busy = true
        var sent = false
        frames.submit {
            busy = false
            guard let commands = encode(in: view, orientation: orientation) else { return nil }
            sent = true
            commands.addCompletedHandler { [weak self, generation = displayGeneration] completed in
                let seconds = completed.gpuEndTime - completed.gpuStartTime
                DispatchQueue.main.async { [weak self] in
                    guard let self, self.displayGeneration == generation else { return }
                    self.pacing.recordGPU(seconds: seconds)
                }
            }
            return commands
        }
        pacing.tick(now: CACurrentMediaTime(), sent: sent, queueFull: busy, thermal: thermal, cameraFPS: cameraFPS)
        if view.preferredFramesPerSecond != pacing.fps { view.preferredFramesPerSecond = pacing.fps }
        report(now: CACurrentMediaTime())
    }

    private func encode(in view: MTKView, orientation: UIInterfaceOrientation) -> MTLCommandBuffer? {
        guard let cameraPass, let opticalPass, let queue,
              let frame = session.currentFrame, health.accepts(frame.timestamp, now: CACurrentMediaTime()),
              let descriptor = view.currentRenderPassDescriptor, let drawable = view.currentDrawable,
              let commands = queue.makeCommandBuffer() else { return nil }

        let viewport = CGSize(width: drawable.texture.width, height: drawable.texture.height)
        var camera = CameraSnapshot(
            timestamp: frame.timestamp, viewport: viewport,
            view: frame.camera.viewMatrix(for: orientation),
            projection: frame.camera.projectionMatrix(for: orientation, viewportSize: viewport,
                                                       zNear: CameraSnapshot.near, zFar: CameraSnapshot.far),
            imageToDisplay: frame.displayTransform(for: orientation, viewportSize: viewport)
        )

        var visible: SphereInstance?
        var scanFrame: ScanFrame?
        health.receive(.init(frame.camera.trackingState), camera: camera, now: CACurrentMediaTime())
        if health.reason == .normal && health.lastFrame == camera.timestamp {
            // Rebase playback on this first recovered image before sampling it.
            placement.updateTracking(.tracking)
            if placement.correctionEnabled {
                let pose = frame.camera.transform
                let t = pose.columns.3
                let sensor = LandmarkPose(rotation: simd_float3x3(simd_quatf(pose)),
                                          position: SIMD3(t.x, t.y, t.z), intrinsics: frame.camera.intrinsics)
                placement.landmarks.update(frame.capturedImage, pose: sensor, timestamp: camera.timestamp)
                camera = placement.landmarks.corrected(camera)
            }
            scanFrame = placement.scanFrame(camera, image: frame.capturedImage)
            if let sphere = placement.sphere, !placement.aligning, scanFrame?.showBuilding != false {
                visible = sphere
            }
            if visible == nil || placement.acceptingMarks {
                // The simulator SDK has neither live ARKit nor drawable presentation callbacks.
                #if !targetEnvironment(simulator)
                let selection = DisplayedCamera(camera: camera, orientation: orientation, bounds: view.bounds)
                // Submitted frames can be dropped, or still in flight when the user taps.
                let registration = placement.landmarks.generation
                let alignment = placement.alignmentGeneration
                // Keep the Kotlin scan session on the main actor. Metal only reports a timestamp.
                let record: @MainActor @Sendable (TimeInterval) -> Void = {
                    [weak self, generation = displayGeneration, scanFrame] time in
                    guard let self, self.displayGeneration == generation,
                          time > (self.displayed?.time ?? -.infinity) else { return }
                    self.displayed = (selection, time, registration, alignment, scanFrame)
                }
                drawable.addPresentedHandler { drawable in
                    let time = drawable.presentedTime
                    guard time > 0 else { return }
                    DispatchQueue.main.async { record(time) }
                }
                #endif
            }
        }
        do {
            try opticalPass.encode(image: frame.capturedImage, cameraPass: cameraPass, camera: camera,
                                   commands: commands, target: descriptor, sphere: visible,
                                   display: visible == nil ? SphereDisplay() : placement.display(at: camera.timestamp),
                                   visibility: health.visibility, bloomStrength: Float(placement.settings.bloomStrength),
                                   spill: placement.spill, roof: placement.roof,
                                   markerElevation: markLandmark ? placement.parameters.map { Float($0.elevationOffsetMeters) } : nil,
                                   scan: scanFrame?.shaderData)
        } catch {
            fail()
            return nil
        }
        commands.present(drawable)
        return commands
    }
}
