import QuartzCore
import CoreVideo
import Foundation
import simd

@main
struct LandmarkChecks {
    static let width = 960, height = 540
    static let focal: Float = 730
    static let target = SIMD3<Float>(0.12, -0.02, -1)
    static let up = SIMD3<Float>(0, 1, 0)
    static let right = SIMD3<Float>(1, 0, 0)
    static let forward = SIMD3<Float>(0, 0, -1)

    static func rotation(_ yaw: Float, _ pitch: Float, _ roll: Float = 0) -> simd_float3x3 {
        simd_float3x3(simd_quatf(angle: yaw, axis: up) * simd_quatf(angle: pitch, axis: right) *
                      simd_quatf(angle: roll, axis: forward))
    }

    static func project(_ pose: simd_float3x3) -> SIMD2<Float> {
        let v = pose.transpose * target
        return SIMD2(v.x, -v.y) * (-focal / v.z)
    }

    static func summary(_ name: String, _ errors: [Float]) {
        let sorted = errors.sorted()
        print(name, "n", sorted.count, "median", sorted[sorted.count / 2],
              "p95", sorted[Int(Double(sorted.count) * 0.95)], "return", errors.last!, "px @1920")
    }

    static let intrinsics = simd_float3x3(SIMD3(focal, 0, 0), SIMD3(0, focal, 0), SIMD3(480, 270, 1))

    static func frame(_ pose: simd_float3x3, gain: Float = 1, mode: String = "") -> CVPixelBuffer {
        var image: CVPixelBuffer?
        precondition(CVPixelBufferCreate(nil, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                         nil, &image) == kCVReturnSuccess)
        let buffer = image!
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        let base = CVPixelBufferGetBaseAddressOfPlane(buffer, 0)!.assumingMemoryBound(to: UInt8.self)
        let stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 0)
        // Bilinearly sampled, deterministic texture at infinity. Shift one strip for a moving object.
        func noise(_ x: Int, _ y: Int) -> Float {
            var n = UInt32(truncatingIfNeeded: x * 31237 + y * 137)
            n = (n ^ (n >> 15)) &* 0x846ca68b
            return Float((n ^ (n >> 16)) & 127)
        }
        for y in 0..<height {
            for x in 0..<width {
                let ray = pose * SIMD3(Float(x - 480) / focal, Float(270 - y) / focal, -1)
                var value: Float = 0
                if ray.z < -0.5 {
                    let p = SIMD2(ray.x, ray.y) * (-285 / ray.z) + 2000
                    let a = Int(p.x), b = Int(p.y), u = p.x - Float(a), v = p.y - Float(b)
                    let top = noise(a, b) * (1 - u) + noise(a + 1, b) * u
                    let bottom = noise(a, b + 1) * (1 - u) + noise(a + 1, b + 1) * u
                    value = 18 + gain * ((1 - v) * top + v * bottom)
                }
                if mode == "repeated" { value = (x / 3 + y / 3) % 2 == 0 ? 16 : 180 }
                if mode == "dark" || (mode == "partial" && x < 495) { value = 5 }
                if mode == "traffic" && x < 330 { value = noise(x, y) }
                base[y * stride + x] = UInt8(value)
            }
        }
        return buffer
    }

    @MainActor static func checkWorker(_ pose: LandmarkPose) async {
        let tracker = LandmarkTracker()
        let input = frame(pose.rotation)
        func submit(_ time: Double) {
            tracker.update(input, pose: pose, timestamp: time - 0.02)
            tracker.update(input, pose: pose, timestamp: time)
        }
        func waitForResult() async {
            precondition(tracker.busy)
            for _ in 0..<100 where tracker.busy { try? await Task.sleep(for: .milliseconds(5)) }
            precondition(!tracker.busy)
        }
        let start = CACurrentMediaTime()
        submit(start - 2)
        await waitForResult()
        precondition(!tracker.hasReference) // stale
        submit(CACurrentMediaTime())
        tracker.reset()
        await waitForResult()
        precondition(!tracker.hasReference) // generation changed before callback
        submit(start + 0.1)
        precondition(!tracker.busy) // limited to 4 Hz
        try? await Task.sleep(for: .milliseconds(270))
        submit(CACurrentMediaTime())
        await waitForResult()
        precondition(tracker.hasReference)
        tracker.reset()
        precondition(!tracker.hasReference)
    }

    @MainActor static func main() async {
        var tracker = LandmarkRegistration()
        var corrected = [Float]()
        var good = 0
        var baseline = [Float]()
        for index in 0...240 {
            let t = Float(index) * 0.25
            let away = (224..<240).contains(index)
            let pose = away ? rotation(1.7, 0) :
                rotation(0.06 * sin(t), 0.018 * sin(1.2 * t), 0.038 * sin(0.75 * t))
            let bias = rotation(0.006 * t / 60, 0.0025 * sin(0.059 * t))
            let reported = bias * pose
            if !away {
                corrected.append(2 * simd_distance(project(tracker.correction.transpose * reported), project(pose)))
                baseline.append(2 * simd_distance(project(reported), project(pose)))
            }
            tracker.read(frame(pose, gain: 1 + sin(t) * 0.3, mode: (80...100).contains(index) ? "traffic" : ""),
                         pose: LandmarkPose(rotation: reported, position: .zero, intrinsics: intrinsics))
            if tracker.inliers >= 8 { good += 1 }
            if away { precondition(tracker.inliers == 0) }
        }
        summary("AR pose only", baseline)
        summary("with registration", corrected)
        print("Good frames", good)
        let held = tracker.offset
        let camera = LandmarkPose(rotation: rotation(0, 0), position: .zero, intrinsics: intrinsics)
        for mode in ["dark", "partial", "repeated"] {
            tracker.read(frame(rotation(0, 0), mode: mode), pose: camera)
            precondition(tracker.inliers == 0 && tracker.offset == held)
        }
        // A reflection fixed to the phone cannot agree with a panning skyline.
        tracker.read(frame(rotation(0.13, 0)), pose: camera)
        precondition(tracker.inliers == 0 && tracker.offset == held)
        tracker.read(frame(rotation(0, 0)), pose: LandmarkPose(rotation: camera.rotation,
                                                             position: [1, 0, 0], intrinsics: intrinsics))
        precondition(tracker.inliers == 0 && tracker.offset == held)
        tracker.read(frame(rotation(0, 0)), pose: camera)
        precondition(tracker.inliers >= 8 && tracker.offset == held)
        tracker.lost()
        precondition(tracker.inliers == 0 && tracker.offset == held)
        tracker = LandmarkRegistration()
        precondition(tracker.offset == .zero)
        for _ in 0..<4 {
            tracker.read(frame(rotation(0, 0), mode: "repeated"), pose: camera)
            precondition(tracker.inliers == 0)
        }
        let clear = frame(rotation(0, 0))
        for _ in 0..<3 { tracker.read(clear, pose: camera) }
        precondition(tracker.inliers >= 8)
        let excessive = LandmarkPose(rotation: rotation(0.009, 0), position: .zero, intrinsics: intrinsics)
        for _ in 0..<3 { tracker.read(clear, pose: excessive) }
        precondition(tracker.inliers == 0 && tracker.offset == .zero)
        let shifted = LandmarkPose(rotation: rotation(0.006, 0), position: .zero, intrinsics: intrinsics)
        tracker.read(clear, pose: shifted)
        precondition(tracker.offset == .zero)
        tracker.read(clear, pose: shifted)
        precondition((0.00044...0.000451).contains(simd_length(tracker.offset)))
        await checkWorker(camera)
        precondition(good > 195 && corrected.sorted()[213] < 1 && corrected.last! < 1.5)
    }
}
