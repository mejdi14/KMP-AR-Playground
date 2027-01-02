import CoreVideo
import QuartzCore
import SharedLogic
import simd

/// The arguments of PlacementCamera.create, in the one place that both the scan and its recording read.
struct CameraNumbers {
    let origin: SIMD3<Double>
    let rotation: simd_quatd
    let width, height: Double
    let p00, p11, p02, p12: Double
    let near = Double(CameraSnapshot.near), far = Double(CameraSnapshot.far)

    /// In the order docs/SCAN_RECORDING.md gives them.
    var array: [Double] {
        let q = rotation.vector
        return [origin.x, origin.y, origin.z, q.x, q.y, q.z, q.w, width, height, p00, p11, p02, p12, near, far]
    }

    var camera: PlacementCamera? {
        guard let point = WorldPoint.companion.create(xMeters: origin.x, yMeters: origin.y, zMeters: origin.z) else {
            return nil
        }
        let q = rotation.vector
        return PlacementCamera.companion.create(
            origin: point, qx: q.x, qy: q.y, qz: q.z, qw: q.w, widthPixels: width, heightPixels: height,
            p00: p00, p11: p11, p02: p02, p12: p12, nearMeters: near, farMeters: far
        )
    }
}

/// Looks for buildings away from the main thread, one camera image at a time. Images are reduced,
/// read and dropped here. Only settled edges and the walls found in them survive.
final class SurveyFeed: @unchecked Sendable {
    private let queue = DispatchQueue(label: "Building survey", qos: .userInitiated)
    /// Main thread only.
    private var busy = false
    /// Queue only.
    private let surveyor = SiteSurveyor()

    /// The unrotated camera image, half size, with the lens and pose it was taken with.
    static func sensorCamera(pose: simd_float4x4, intrinsics k: simd_float3x3, width: Int, height: Int) -> CameraNumbers {
        let t = pose.columns.3, q = simd_quatf(pose).normalized.vector
        // Pixel centers are whole numbers in the intrinsics.
        let w = Double(width), h = Double(height), cx = Double(k.columns.2.x) + 0.5, cy = Double(k.columns.2.y) + 0.5
        return CameraNumbers(
            origin: SIMD3(Double(t.x), Double(t.y), Double(t.z)), rotation: simd_quatd(vector: SIMD4<Double>(q)),
            width: Double(width / 2), height: Double(height / 2),
            p00: 2 * Double(k.columns.0.x) / w, p11: 2 * Double(k.columns.1.y) / h,
            p02: 1 - 2 * cx / w, p12: 2 * cy / h - 1
        )
    }

    /// `copy` sees the very bytes that are returned.
    static func halfLuma(_ image: CVPixelBuffer, copy: ((UnsafeMutableBufferPointer<UInt8>) -> Void)? = nil) -> KotlinByteArray? {
        guard CVPixelBufferGetPlaneCount(image) == 2,
              CVPixelBufferLockBaseAddress(image, .readOnly) == kCVReturnSuccess else { return nil }
        defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddressOfPlane(image, 0) else { return nil }
        let width = CVPixelBufferGetWidthOfPlane(image, 0) / 2, height = CVPixelBufferGetHeightOfPlane(image, 0) / 2
        let stride = CVPixelBufferGetBytesPerRowOfPlane(image, 0)
        let source = base.assumingMemoryBound(to: UInt8.self)
        return withUnsafeTemporaryAllocation(of: UInt8.self, capacity: width * height) { half in
            for y in 0..<height {
                let a = source + 2 * y * stride, b = a + stride, row = half.baseAddress! + y * width
                for x in 0..<width {
                    let sum = UInt16(a[2 * x]) + UInt16(a[2 * x + 1]) + UInt16(b[2 * x]) + UInt16(b[2 * x + 1])
                    row[x] = UInt8(truncatingIfNeeded: (sum + 2) >> 2)
                }
            }
            copy?(half)
            return ScanBuffersKt.imageBytes(source: half.baseAddress!, count: Int32(width * height))
        }
    }

    /// The camera's own half-size color plane, Cb and Cr in turn.
    static func tint(_ image: CVPixelBuffer, copy: ((UnsafeMutableBufferPointer<UInt8>) -> Void)? = nil) -> SurveyTint? {
        guard CVPixelBufferGetPlaneCount(image) == 2,
              CVPixelBufferLockBaseAddress(image, .readOnly) == kCVReturnSuccess else { return nil }
        defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddressOfPlane(image, 1) else { return nil }
        let width = CVPixelBufferGetWidthOfPlane(image, 1), height = CVPixelBufferGetHeightOfPlane(image, 1)
        let stride = CVPixelBufferGetBytesPerRowOfPlane(image, 1)
        let bytes = withUnsafeTemporaryAllocation(of: UInt8.self, capacity: 2 * width * height) { packed in
            for y in 0..<height { memcpy(packed.baseAddress! + 2 * y * width, base + y * stride, 2 * width) }
            copy?(packed)
            return ScanBuffersKt.imageBytes(source: packed.baseAddress!, count: Int32(2 * width * height))
        }
        return SurveyTint(bytes: bytes, width: Int32(width), height: Int32(height))
    }

    /// Ignored while the last image is still being read. With a recorder, `found` also gets the recorded image's number.
    @MainActor
    func offer(_ image: CVPixelBuffer, pose: simd_float4x4, intrinsics: simd_float3x3, cameraTime: TimeInterval = 0,
               recorder: ScanRecorder? = nil, found: @escaping @MainActor (SiteSurvey, Int?) -> Void) {
        let width = CVPixelBufferGetWidth(image), height = CVPixelBufferGetHeight(image)
        guard !busy else { return }
        let numbers = Self.sensorCamera(pose: pose, intrinsics: intrinsics, width: width, height: height)
        guard let camera = numbers.camera else { return }
        busy = true
        var pending: CVPixelBuffer? = image
        let tintWidth = CVPixelBufferGetWidthOfPlane(image, 1), tintHeight = CVPixelBufferGetHeightOfPlane(image, 1)
        queue.async { [surveyor] in
            // Hand the buffer back to ARKit before the slow part.
            let wanted = surveyor.needs(camera: camera)
            var bytes: Data?
            if wanted, let recorder, recorder.admitsView() { bytes = Data(capacity: width * height * 3 / 4) }
            let copy: ((UnsafeMutableBufferPointer<UInt8>) -> Void)? = bytes == nil ? nil : { bytes?.append(UnsafeBufferPointer($0)) }
            let luma = wanted ? pending.flatMap { Self.halfLuma($0, copy: copy) } : nil
            let tint = wanted && luma != nil ? pending.flatMap { Self.tint($0, copy: copy) } : nil
            pending = nil
            let began = CACurrentMediaTime()
            let survey = luma.flatMap {
                surveyor.survey(image: $0, width: Int32(width / 2), height: Int32(height / 2), camera: camera, tint: tint)
            }
            var view: Int?
            if let recorder {
                if luma != nil {
                    view = recorder.view(bytes, cameraTime: cameraTime, camera: numbers, width: width / 2, height: height / 2,
                                         tintWidth: tint == nil ? 0 : tintWidth, tintHeight: tint == nil ? 0 : tintHeight,
                                         milliseconds: (CACurrentMediaTime() - began) * 1000, survey: survey)
                } else if bytes != nil { recorder.releaseView() }
            }
            DispatchQueue.main.async {
                self.busy = false
                if let survey { found(survey, view) }
            }
        }
    }
}

extension BlueprintFrame {
    var shaderData: [Float] { (0..<uniforms.size).map { uniforms.get(index: $0) } }

    var drawing: BlueprintDrawing? {
        guard panels.size + lines.size > 0 else { return nil }
        return BlueprintDrawing(panels: Int(panels.size) / 12, lines: Int(lines.size) / 12) { self.doCopyDrawing(target: $0) }
    }
}
