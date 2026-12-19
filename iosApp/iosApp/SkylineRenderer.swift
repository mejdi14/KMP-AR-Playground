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
    private var nextDiagnostic: TimeInterval = 0
    private var health = TrackingHealth(now: CACurrentMediaTime())
    private var session = ARSession()
    private var activity = CameraActivity()
    private weak var surface: MTKView?
    private var cameraPass: CameraPass?
    private var opticalPass: OpticalPass?
    private let character = CharacterAnimation(seed: 14)
    private var displayed: (selection: DisplayedCamera, time: TimeInterval, registration: Int, alignment: Int)?
    private var displayGeneration = 0
    private var queue: MTLCommandQueue?
    private let frames = CameraFrameQueue()

    func attach(to view: MTKView) {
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
        if placement.aligning {
            let restoring = placement.restoringPreset
            if placement.realign(selection) {
                if restoring { character.restart() }
                invalidateDisplay()
            }
        } else if placement.roof.editing {
            placement.markRoof(selection)
        } else if placement.spill.editing != nil {
            placement.markRecipient(selection)
        } else if placement.place(selection) {
            character.restart()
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
            diagnostics = current.reason.rawValue + " · " + (sample ?? "no frame")
        }
    }

    private func awaitFreshFrame() {
        character.resume()
        invalidateDisplay()
        let now = CACurrentMediaTime()
        health = TrackingHealth(now: now)
        report(now: now)
    }

    private func suspend(_ reason: TrackingHealth.Reason) {
        character.pause()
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
        frames.submit { encode(in: view, orientation: orientation) }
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
        health.receive(.init(frame.camera.trackingState), camera: camera, now: CACurrentMediaTime())
        if health.reason == .normal && health.lastFrame == camera.timestamp {
            if placement.correctionEnabled {
                let pose = frame.camera.transform
                let t = pose.columns.3
                let sensor = LandmarkPose(rotation: simd_float3x3(simd_quatf(pose)),
                                          position: SIMD3(t.x, t.y, t.z), intrinsics: frame.camera.intrinsics)
                placement.landmarks.update(frame.capturedImage, pose: sensor, timestamp: camera.timestamp)
                camera = placement.landmarks.corrected(camera)
            }
            if let sphere = placement.sphere, !placement.aligning {
                character.update(timestampSeconds: camera.timestamp)
                visible = sphere
            }
            if visible == nil || placement.acceptingMarks {
                // The simulator SDK has neither live ARKit nor drawable presentation callbacks.
                #if !targetEnvironment(simulator)
                let selection = DisplayedCamera(camera: camera, orientation: orientation, bounds: view.bounds)
                // Submitted frames can be dropped, or still in flight when the user taps.
                let registration = placement.landmarks.generation
                let alignment = placement.alignmentGeneration
                drawable.addPresentedHandler { [weak self, generation = displayGeneration] drawable in
                    let time = drawable.presentedTime
                    guard time > 0 else { return }
                    DispatchQueue.main.async { [weak self] in
                        guard let self, self.displayGeneration == generation,
                              time > (self.displayed?.time ?? -.infinity) else { return }
                        self.displayed = (selection, time, registration, alignment)
                    }
                }
                #endif
            }
        }
        do {
            try opticalPass.encode(image: frame.capturedImage, cameraPass: cameraPass, camera: camera,
                                   commands: commands, target: descriptor, sphere: visible,
                                   display: visible == nil ? SphereDisplay() : SphereDisplay(character: character),
                                   visibility: health.visibility, bloomStrength: Float(placement.settings.bloomStrength),
                                   spill: placement.spill, roof: placement.roof)
        } catch {
            fail()
            return nil
        }
        commands.present(drawable)
        return commands
    }
}
