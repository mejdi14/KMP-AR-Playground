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

    /// Constructed only for a selection. The GPU uses the same unmodified matrices.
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
    private let experience = NightSphereExperience()
    @Published private(set) var sphere: SphereInstance?
    var settings: NightSphereSettings { experience.settings }
    var mode: InteractionMode { experience.mode }
    var tracking: TrackingStatus { experience.tracking }
    var parameters: PlacementParameters? { experience.placement?.parameters }

    func updateTracking(_ status: TrackingStatus) {
        guard tracking != status else { return }
        objectWillChange.send()
        experience.updateTracking(status: status)
        if mode == .scanning { _ = experience.beginAiming() }
    }

    @discardableResult
    func place(_ selection: SpherePlacement) -> Bool {
        guard experience.place(placement: selection) else { return false }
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
        if experience.beginAdjusting() { refresh() }
    }

    func cancel() {
        if experience.cancel() { refresh() }
    }

    func reset() {
        guard experience.beginReset() else { return }
        _ = experience.finishReset()
        refresh()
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
