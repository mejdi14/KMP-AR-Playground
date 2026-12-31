import ARKit
import AVFoundation
import UIKit

private extension SIMD4 where Scalar == Float {
    var xyz: SIMD3<Float> { SIMD3(x, y, z) }
}

/// The viewer releases FormaCapture before starting this camera owner.
@MainActor
final class FormaTableSession: NSObject, @preconcurrency ARSessionDelegate {
    static var isSupported: Bool { ARWorldTrackingConfiguration.isSupported }
    private static let scan = "Move slowly over a well-lit tabletop to find its surface."
    private static let placed = "Drag to move the product or tap to place it again."
    private static let maxAge: TimeInterval = 0.2

    private(set) var guidance = FormaTableSession.scan
    private(set) var failure: String?
    private var session: ARSession?
    private var lastFrame: TimeInterval = 0
    private var display: Display?
    private var placement: (anchor: ARAnchor, plane: UUID)?
    private var drag: (offset: CGPoint, board: simd_float4x4)?
    private var missUntil: TimeInterval = 0

    /// Keep the calibration of the submitted image without retaining an ARFrame.
    private struct Display {
        let orientation: UIInterfaceOrientation
        let viewport: CGSize
        let view: simd_float4x4
        let projection: simd_float4x4

        var cameraToWorld: simd_float4x4 { view.inverse }
        var eye: SIMD3<Float> { cameraToWorld.columns.3.xyz }

        func project(_ position: SIMD4<Float>) -> CGPoint? {
            let clip = projection * (view * position)
            guard clip.w > 0 else { return nil }
            return CGPoint(x: CGFloat(1 + clip.x / clip.w) * viewport.width / 2,
                           y: CGFloat(1 - clip.y / clip.w) * viewport.height / 2)
        }

        func direction(at point: CGPoint) -> SIMD3<Float>? {
            guard CGRect(origin: .zero, size: viewport).contains(point) else { return nil }
            let x = Float(2 * point.x / viewport.width - 1)
            let y = Float(1 - 2 * point.y / viewport.height)
            let camera = projection.inverse * SIMD4(x, y, 0.5, 1)
            let ray = simd_normalize((cameraToWorld * SIMD4(camera.xyz, 0)).xyz)
            // Near the horizon a tiny finger movement spans several meters.
            return ray.y < -0.08 ? ray : nil
        }
    }

    func start() {
        guard session == nil else { return }
        failure = nil
        guard Self.isSupported else {
            failure = "This device doesn’t support tabletop tracking."
            return
        }
        guard AVCaptureDevice.authorizationStatus(for: .video) == .authorized else {
            failure = "Allow camera access to place a product."
            return
        }
        let run = ARSession()
        session = run
        run.delegateQueue = .main
        run.delegate = self
        let configuration = ARWorldTrackingConfiguration()
        configuration.planeDetection = [.horizontal]
        configuration.worldAlignment = .gravity
        lastFrame = CACurrentMediaTime()
        run.run(configuration)
    }

    func stop() {
        session?.delegate = nil
        session?.pause()
        session = nil
        display = nil
        drag = nil
        placement = nil
        missUntil = 0
        guidance = Self.scan
    }

    private func fail(_ message: String) {
        stop()
        failure = message
    }

    func session(_ session: ARSession, didFailWithError error: Error) {
        guard session === self.session else { return }
        fail("Tabletop tracking stopped. Try scanning the table again.")
    }

    func sessionWasInterrupted(_ session: ARSession) {
        guard session === self.session else { return }
        // A resumed world may be misaligned if the phone moved during the interruption.
        fail("Camera interrupted. Scan the table again when the camera is available.")
    }

    func frame(orientation: UIInterfaceOrientation, viewport: CGSize)
        -> (image: CVPixelBuffer, projection: simd_float4x4, boardToCamera: simd_float4x4?)? {
        guard let session else { return nil }
        if display?.orientation != orientation || display?.viewport != viewport {
            display = nil
            drag = nil
        }
        guard orientation != .unknown, viewport.width > 0, viewport.height > 0,
              viewport.width.isFinite, viewport.height.isFinite else { return nil }
        let now = CACurrentMediaTime()
        guard let frame = session.currentFrame, frame.timestamp > lastFrame,
              (0...Self.maxAge).contains(now - frame.timestamp) else {
            if now - lastFrame > Self.maxAge {
                display = nil
                drag = nil
                guidance = "Waiting for a fresh camera image."
            }
            if now - lastFrame > 3 { fail("The camera stopped. Try scanning the table again.") }
            return nil
        }
        lastFrame = frame.timestamp
        let camera = frame.camera
        let projection = camera.projectionMatrix(for: orientation, viewportSize: viewport, zNear: 0.01, zFar: 20)
        guard case .normal = camera.trackingState else {
            display = nil
            drag = nil
            switch camera.trackingState {
            case .limited(.excessiveMotion): guidance = "Slow down and hold your phone steady."
            case .limited(.relocalizing): guidance = "Point back at the original table to recover tracking."
            default: guidance = Self.scan
            }
            return (frame.capturedImage, projection, nil)
        }

        let view = camera.viewMatrix(for: orientation)
        display = Display(orientation: orientation, viewport: viewport, view: view, projection: projection)
        if let id = placement?.anchor.identifier,
           let updated = frame.anchors.first(where: { $0.identifier == id }) {
            placement?.anchor = updated
        }
        if now >= missUntil {
            if placement != nil {
                guidance = Self.placed
            } else if frame.anchors.contains(where: { Self.table($0) != nil }) {
                guidance = "Tap the tabletop to place the product."
            } else {
                guidance = Self.scan
            }
        }
        let board = drag?.board ?? placement?.anchor.transform
        return (frame.capturedImage, projection, board.map { view * $0 })
    }

    private static func table(_ anchor: ARAnchor?) -> ARPlaneAnchor? {
        guard let plane = anchor as? ARPlaneAnchor, plane.alignment == .horizontal,
              plane.classification != .floor, plane.classification != .ceiling else { return nil }
        return plane
    }

    private var input: Display? {
        let now = CACurrentMediaTime()
        guard let frame = session?.currentFrame, case .normal = frame.camera.trackingState,
              frame.timestamp >= lastFrame, (0...Self.maxAge).contains(now - lastFrame) else { return nil }
        return display
    }

    private func place(_ board: simd_float4x4, on plane: UUID) {
        guard let session else { return }
        if let placement { session.remove(anchor: placement.anchor) }
        let anchor = ARAnchor(transform: board)
        session.add(anchor: anchor)
        placement = (anchor, plane)
        missUntil = 0
        guidance = Self.placed
    }

    private func surface(at point: CGPoint, in display: Display) -> (origin: SIMD4<Float>, plane: UUID)? {
        guard let direction = display.direction(at: point) else { return nil }
        let query = ARRaycastQuery(origin: display.eye, direction: direction,
                                   allowing: .existingPlaneGeometry, alignment: .horizontal)
        guard let hit = session?.raycast(query).first, let plane = Self.table(hit.anchor),
              simd_distance(display.eye, hit.worldTransform.columns.3.xyz) <= 3 else { return nil }
        return (hit.worldTransform.columns.3, plane.identifier)
    }

    func tap(at point: CGPoint) {
        guard let display = input, drag == nil else { return }
        guard let (origin, plane) = surface(at: point, in: display) else {
            guidance = "No tabletop there. Scan the surface and tap closer to its center."
            missUntil = CACurrentMediaTime() + 2
            return
        }
        let up = SIMD3<Float>(0, 1, 0)
        var front = display.eye - origin.xyz
        front.y = 0
        if simd_length(front) < 0.01 {
            // Directly overhead, face the bottom of the oriented screen.
            front = -display.cameraToWorld.columns.1.xyz
            front.y = 0
            if simd_length(front) < 0.01 { front = SIMD3(0, 0, 1) }
        }
        let z = simd_normalize(front)
        let x = simd_cross(up, z)
        place(simd_float4x4(SIMD4(x, 0), SIMD4(up, 0), SIMD4(z, 0), origin), on: plane)
    }

    func pan(_ gesture: UIPanGestureRecognizer) {
        guard let placement, let display = input, let view = gesture.view,
              view.bounds.size == display.viewport,
              gesture.state == .began || gesture.state == .changed || gesture.state == .ended else {
            drag = nil
            return
        }
        let finger = gesture.location(in: view)
        if gesture.state == .began {
            // A touch on the top of a tall product can be above the horizon.
            // Preserve its screen offset and cast through the product's base.
            let board = placement.anchor.transform
            guard let base = display.project(board.columns.3) else { return }
            // ARKit can merge detected planes. Only adopt a replacement under
            // the existing base, before the drag starts, at the same height.
            if let anchors = session?.currentFrame?.anchors,
               !anchors.contains(where: { $0.identifier == placement.plane }) {
                guard let hit = surface(at: base, in: display),
                      simd_distance(hit.origin.xyz, board.columns.3.xyz) < 0.05 else {
                    guidance = "Scan the tabletop again and tap to reposition."
                    missUntil = CACurrentMediaTime() + 2
                    return
                }
                self.placement?.plane = hit.plane
            }
            drag = (CGPoint(x: base.x - finger.x, y: base.y - finger.y), board)
            return
        }
        guard let offset = drag?.offset else { return }
        defer {
            if gesture.state == .ended {
                if let drag { place(drag.board, on: placement.plane) }
                drag = nil
            }
        }
        // Hold the last valid pose at an edge, even if a floor is visible below.
        let target = CGPoint(x: finger.x + offset.x, y: finger.y + offset.y)
        guard let hit = surface(at: target, in: display), hit.plane == placement.plane,
              abs(hit.origin.y - placement.anchor.transform.columns.3.y) < 0.05 else { return }
        drag?.board.columns.3 = hit.origin
    }
}
