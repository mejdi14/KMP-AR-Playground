import ARKit
import AVFoundation
import Combine
import MetalKit

@MainActor
final class SkylineRenderer: NSObject, ObservableObject, @preconcurrency ARSessionDelegate, MTKViewDelegate {
    enum Issue { case interrupted, failed }
    @Published private(set) var issue: Issue?

    private let session = ARSession()
    private var activity = CameraActivity()
    private weak var surface: MTKView?
    private var cameraPass: CameraPass?
    private var queue: MTLCommandQueue?
    private let frames = CameraFrameQueue()
    private var lastTimestamp = -Double.infinity

    func attach(to view: MTKView) {
        surface = view
        view.delegate = self
        session.delegateQueue = .main
        session.delegate = self
    }

    func setActive(_ active: Bool) {
        // SwiftUI may update this surface before the parent permission gate
        // has removed it following a trip to Settings.
        let authorized = AVCaptureDevice.authorizationStatus(for: .video) == .authorized
        apply(activity.setRequested(active && authorized && issue != .failed))
    }

    func retry() {
        issue = nil
        setActive(true)
    }

    private func apply(_ action: CameraActivity.Action) {
        switch action {
        case .run:
            if cameraPass == nil {
                guard let device = surface?.device, let queue = device.makeCommandQueue(),
                      let library = device.makeDefaultLibrary(),
                      let pass = try? CameraPass(device: device, library: library) else {
                    fail()
                    return
                }
                self.queue = queue
                cameraPass = pass
            }
            let configuration = ARWorldTrackingConfiguration()
            configuration.worldAlignment = .gravity
            lastTimestamp = session.currentFrame?.timestamp ?? -Double.infinity
            session.run(configuration)
        case .pause:
            session.pause()
        case .none:
            break
        }
        surface?.isPaused = !activity.rendering
    }

    private func fail() {
        issue = .failed
        apply(activity.setRequested(false))
    }

    func session(_ session: ARSession, didFailWithError error: Error) {
        activity = CameraActivity()
        fail()
    }

    func sessionWasInterrupted(_ session: ARSession) {
        activity.interrupt()
        if activity.interrupted {
            surface?.isPaused = true
            issue = .interrupted
        }
    }

    func sessionInterruptionEnded(_ session: ARSession) {
        guard activity.interrupted else { return }
        if AVCaptureDevice.authorizationStatus(for: .video) != .authorized {
            setActive(false)
        }
        lastTimestamp = session.currentFrame?.timestamp ?? lastTimestamp
        issue = nil
        apply(activity.resume())
    }

    func sessionShouldAttemptRelocalization(_ session: ARSession) -> Bool { true }

    func mtkView(_ view: MTKView, drawableSizeWillChange size: CGSize) {}

    func draw(in view: MTKView) {
        guard activity.rendering, let scene = view.window?.windowScene,
              scene.activationState == .foregroundActive else { return }

        let orientation: UIInterfaceOrientation
        if #available(iOS 26, *) {
            orientation = scene.effectiveGeometry.interfaceOrientation
        } else {
            orientation = scene.interfaceOrientation
        }
        guard orientation != .unknown else { return }
        frames.submit { encode(in: view, orientation: orientation) }
    }

    private func encode(in view: MTKView, orientation: UIInterfaceOrientation) -> MTLCommandBuffer? {
        guard let cameraPass, let queue, let frame = session.currentFrame, frame.timestamp > lastTimestamp,
              let descriptor = view.currentRenderPassDescriptor, let drawable = view.currentDrawable,
              let commands = queue.makeCommandBuffer(),
              let encoder = commands.makeRenderCommandEncoder(descriptor: descriptor) else { return nil }

        let viewport = CGSize(width: drawable.texture.width, height: drawable.texture.height)
        let camera = CameraSnapshot(
            timestamp: frame.timestamp, viewport: viewport,
            view: frame.camera.viewMatrix(for: orientation),
            projection: frame.camera.projectionMatrix(for: orientation, viewportSize: viewport,
                                                       zNear: CameraSnapshot.near, zFar: CameraSnapshot.far),
            imageToDisplay: frame.displayTransform(for: orientation, viewportSize: viewport)
        )

        do {
            try cameraPass.encode(image: frame.capturedImage, camera: camera,
                                  commands: commands, encoder: encoder)
        } catch {
            encoder.endEncoding()
            fail()
            return nil
        }
        encoder.endEncoding()
        commands.present(drawable)
        lastTimestamp = camera.timestamp
        return commands
    }
}
