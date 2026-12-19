import QuartzCore
import CoreVideo
import Foundation
import simd

/// Sensor basis is landscape, +Y up, looking along -Z. Never use displayed or composited pixels.
struct LandmarkPose {
    let rotation: simd_float3x3
    let position: SIMD3<Float>
    let intrinsics: simd_float3x3

    func pixel(_ ray: SIMD3<Float>) -> SIMD2<Float>? {
        let v = rotation.transpose * ray
        guard v.z < -0.5 else { return nil }
        let p = intrinsics * SIMD3(v.x, -v.y, -v.z)
        return SIMD2(p.x, p.y) / p.z
    }
}

private let up = SIMD3<Float>(0, 1, 0)
private let step: Float = 0.0014
private let radius = 5
private let search = 8
private let side = 2 * radius + 1
private let tileSide = side + 2 * search

/// Scoped to the read lock on a single luma plane. Bilinearly sample a small, gravity-aligned
/// tangent grid in the original world. Reprojecting every sample compensates camera roll and pan.
private struct Luma {
    let pixels: UnsafePointer<UInt8>
    let stride: Int
    let width: Int
    let height: Int
    let pose: LandmarkPose

    func tile(_ ray: SIMD3<Float>, right: SIMD3<Float>) -> [Float]? {
        var tile = [Float]()
        tile.reserveCapacity(tileSide * tileSide)
        let half = tileSide / 2
        for y in -half...half {
            let row = ray + (Float(y) * step) * up
            for x in -half...half {
                guard let p = pose.pixel(row + (Float(x) * step) * right),
                      p.x >= 0, p.y >= 0, p.x < Float(width - 1), p.y < Float(height - 1) else { return nil }
                let a = Int(p.x), b = Int(p.y)
                let i = b * stride + a
                let u = p.x - Float(a), v = p.y - Float(b)
                let top = Float(pixels[i]) * (1 - u) + Float(pixels[i + 1]) * u
                let bottom = Float(pixels[i + stride]) * (1 - u) + Float(pixels[i + stride + 1]) * u
                tile.append(top * (1 - v) + bottom * v)
            }
        }
        return tile
    }
}

private struct Patch {
    let ray: SIMD3<Float>
    let cell: SIMD2<Int>
    let weights: [Float]

    init?(tile: [Float], ray: SIMD3<Float>, cell: SIMD2<Int>) {
        self.ray = ray
        self.cell = cell
        var samples = [Float]()
        for y in search..<(search + side) {
            let start = y * tileSide + search
            samples.append(contentsOf: tile[start..<(start + side)])
        }
        let mean = samples.reduce(0, +) / Float(samples.count)
        let centered = samples.map { $0 - mean }
        let norm = sqrt(centered.reduce(0) { $0 + $1 * $1 })
        guard norm > 8 * Float(side), samples.filter({ $0 > 245 }).count < 8 else { return nil }
        weights = centered.map { $0 / norm }
        // Reject edges and repeated windows that also match a nearby offset.
        guard let peak = peak(in: tile), simd_length(peak) < 0.6 else { return nil }
    }

    /// Zero-mean normalized cross-correlation with an independent peak and sub-sample refinement.
    func peak(in tile: [Float]) -> SIMD2<Float>? {
        let n = 2 * search + 1
        var scores = [Float](repeating: -1, count: n * n)
        var best = 0
        for y in 0..<n {
            for x in 0..<n {
                var dot: Float = 0, sum: Float = 0, sum2: Float = 0
                for j in 0..<side {
                    let start = (j + y) * tileSide + x
                    for i in 0..<side {
                        let p = tile[start + i]
                        dot += p * weights[j * side + i]
                        sum += p
                        sum2 += p * p
                    }
                }
                let variance = sum2 - sum * sum / Float(side * side)
                if variance > 25 * Float(side * side) {
                    let k = y * n + x
                    scores[k] = dot / sqrt(variance)
                    if scores[k] > scores[best] { best = k }
                }
            }
        }
        let x = best % n, y = best / n, top = scores[best]
        guard top > 0.82, x > 0, y > 0, x < n - 1, y < n - 1 else { return nil }
        for k in scores.indices where abs(k % n - x) > 2 || abs(k / n - y) > 2 {
            if scores[k] > top - 0.10 { return nil }
        }
        func refine(_ delta: Int) -> Float? {
            let a = scores[best - delta], b = scores[best + delta]
            let curvature = 2 * top - a - b
            guard curvature > 0.05 else { return nil }
            return 0.5 * (b - a) / curvature
        }
        guard let dx = refine(1), let dy = refine(n) else { return nil }
        return SIMD2(Float(x - search) + dx, Float(y - search) + dy)
    }

    /// Solve dRay = (yaw * up + pitch * right) × ray after perspective division.
    func estimate(_ offset: SIMD2<Float>, right: SIMD3<Float>) -> SIMD2<Float> {
        let a = simd_normalize(ray)
        let d = simd_normalize(ray + step * (offset.x * right + offset.y * up)) - a
        let u = simd_cross(up, a), v = simd_cross(right, a)
        let uu = simd_dot(u, u), vv = simd_dot(v, v), uv = simd_dot(u, v)
        let du = simd_dot(d, u), dv = simd_dot(d, v)
        return SIMD2(vv * du - uv * dv, uu * dv - uv * du) / (uu * vv - uv * uv)
    }
}

/// Value state copied to one worker. Only normalized templates survive the frame.
struct LandmarkRegistration {
    private var right = SIMD3<Float>(1, 0, 0)
    private var home = SIMD3<Float>.zero
    private var patches = [Patch]()
    private var confirmed = false
    var hasReference: Bool { !patches.isEmpty }
    private var previous: SIMD2<Float>?
    private(set) var offset = SIMD2<Float>.zero
    private(set) var inliers = 0
    var correction: simd_float3x3 {
        simd_float3x3(simd_quatf(angle: offset.x, axis: up) * simd_quatf(angle: offset.y, axis: right))
    }

    mutating func lost() {
        previous = nil
        inliers = 0
        if !confirmed { patches.removeAll() }
    }

    mutating func read(_ image: CVPixelBuffer, pose: LandmarkPose) {
        guard CVPixelBufferGetPixelFormatType(image) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
              CVPixelBufferLockBaseAddress(image, .readOnly) == kCVReturnSuccess else { lost(); return }
        defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddressOfPlane(image, 0) else { lost(); return }
        process(Luma(pixels: base.assumingMemoryBound(to: UInt8.self), stride: CVPixelBufferGetBytesPerRowOfPlane(image, 0),
                     width: CVPixelBufferGetWidthOfPlane(image, 0), height: CVPixelBufferGetHeightOfPlane(image, 0),
                     pose: pose))
    }

    private func distributed(_ patches: [Patch]) -> Bool {
        guard patches.count >= 8 else { return false }
        let xs = patches.map(\.cell.x), ys = patches.map(\.cell.y)
        return xs.max()! - xs.min()! >= 3 && ys.max()! - ys.min()! >= 2
    }

    private mutating func process(_ image: Luma) {
        if patches.isEmpty {
            let look = -image.pose.rotation.columns.2
            guard abs(look.y) < 0.23 else { return }
            right = simd_normalize(simd_cross(look, up))
            let forward = simd_cross(up, right)
            home = image.pose.position
            // Exclude the street and most of the sky. One vote per separated skyline cell.
            for x in 0..<6 {
                for y in 0..<4 {
                    let ray = forward + ((Float(x) - 2.5) * 0.124) * right + ((Float(y) - 1.5) * 0.069) * up
                    if let tile = image.tile(ray, right: right),
                       let patch = Patch(tile: tile, ray: ray, cell: SIMD2(x, y)) {
                        patches.append(patch)
                    }
                }
            }
            if !distributed(patches) { lost() }
            return
        }

        // Treat skyline rays as distant. A step away from the calibration viewpoint adds
        // parallax and makes nearby reflections particularly unreliable.
        guard simd_distance(home, image.pose.position) < 0.45 else { lost(); return }
        var votes = [(patch: Patch, angle: SIMD2<Float>)]()
        for patch in patches {
            guard let tile = image.tile(patch.ray, right: right), let offset = patch.peak(in: tile) else { continue }
            votes.append((patch, patch.estimate(offset, right: right)))
        }
        guard votes.count >= 8 else { lost(); return }
        let median = SIMD2(votes.map { $0.angle.x }.sorted()[votes.count / 2],
                           votes.map { $0.angle.y }.sorted()[votes.count / 2])
        let stable = votes.filter { simd_distance($0.angle, median) < 0.0008 }
        let retained = stable.map(\.patch)
        guard distributed(retained), stable.count * 5 >= patches.count * 3 else { lost(); return }
        let estimate = stable.reduce(SIMD2<Float>.zero) { $0 + $1.angle } / Float(stable.count)
        guard simd_length(estimate) <= 0.008 else { lost(); return }
        if !confirmed {
            guard simd_length(estimate) < 0.001 else { lost(); return }
            patches = retained
            confirmed = true
        }
        inliers = stable.count
        defer { previous = estimate }
        guard let previous, simd_distance(previous, estimate) < 0.0008 else { return }
        let delta = estimate - offset
        let size = simd_length(delta)
        if size > 0.00012 { offset += delta * min(0.42, 0.00045 / size) }
    }
}

/// ARKit owns the immutable input. Only read the plane while locked on the serial queue.
private struct ReadOnlyImage: @unchecked Sendable {
    let buffer: CVPixelBuffer
}

/// Holds at most one borrowed camera buffer, including across stops and restarts.
@MainActor
final class LandmarkTracker {
    private let queue = DispatchQueue(label: "skyline.landmarks", qos: .userInitiated)
    private var registration = LandmarkRegistration()
    private(set) var busy = false
    var hasReference: Bool { registration.hasReference }
    private var last = -Double.infinity
    private var prior: (time: Double, rotation: simd_float3x3)?
    private(set) var generation = 0

    var status: String { "\(registration.inliers) matches · \(String(format: "%.2f", simd_length(registration.offset) * 1000)) mrad" }

    func reset() {
        suspend()
        registration = LandmarkRegistration()
    }

    func suspend() {
        generation &+= 1
        registration.lost()
        prior = nil
    }

    func update(_ image: CVPixelBuffer, pose: LandmarkPose, timestamp: Double) {
        defer { prior = (timestamp, pose.rotation) }
        guard let prior, timestamp > prior.time, timestamp - prior.time < 0.2,
              simd_angle(simd_quatf(prior.rotation.transpose * pose.rotation)) < Float(timestamp - prior.time) * 1.2
        else {
            if prior != nil { suspend() }
            return
        }
        guard !busy, timestamp - last >= 0.25 else { return }
        busy = true
        last = timestamp
        let input = registration
        let stamp = generation
        let inputImage = ReadOnlyImage(buffer: image)
        queue.async { [weak self] in
            var next = input
            next.read(inputImage.buffer, pose: pose)
            DispatchQueue.main.async { [weak self, next] in
                guard let self else { return }
                self.busy = false
                guard self.generation == stamp else { return }
                guard (0...0.2).contains(CACurrentMediaTime() - timestamp) else {
                    self.registration.lost()
                    return
                }
                self.registration = next
            }
        }
    }

    func corrected(_ camera: CameraSnapshot) -> CameraSnapshot {
        guard registration.offset != .zero else { return camera }
        return camera.corrected(by: registration.correction)
    }
}

extension CameraSnapshot {
    /// Apply only the small world-space bias, around the current eye. Never interpolate ARKit poses.
    func corrected(by rotation: simd_float3x3) -> CameraSnapshot {
        var transform = simd_float4x4(simd_quatf(rotation))
        let eye = view.inverse.columns.3
        transform.columns.3 = eye - transform * eye
        transform.columns.3.w = 1
        return CameraSnapshot(timestamp: timestamp, viewport: viewport, view: view * transform,
                              projection: projection, imageToDisplay: imageToDisplay)
    }
}
