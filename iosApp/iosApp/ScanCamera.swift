import CoreVideo
import SharedLogic
import simd

extension CameraSnapshot {
    /// Four luminance samples per cell, in the same aspect-fill crop as the Metal camera.
    func scanLuma(_ image: CVPixelBuffer) -> KotlinByteArray? {
        guard CVPixelBufferGetPlaneCount(image) == 2,
              CVPixelBufferLockBaseAddress(image, .readOnly) == kCVReturnSuccess else { return nil }
        defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddressOfPlane(image, 0) else { return nil }
        let bytes = base.assumingMemoryBound(to: UInt8.self)
        let stride = CVPixelBufferGetBytesPerRowOfPlane(image, 0)
        let width = CVPixelBufferGetWidthOfPlane(image, 0)
        let height = CVPixelBufferGetHeightOfPlane(image, 0)
        let transform = displayToImage
        let n = Int(SkylineScan.companion.SIDE)
        let data = KotlinByteArray(size: Int32(n * n))
        let dx = transform.columns.0 / Float(n)
        let dy = transform.columns.1 / Float(n)
        func read(_ p: SIMD3<Float>) -> Int {
            let x = min(width - 1, max(0, Int(p.x * Float(width))))
            let y = min(height - 1, max(0, Int(p.y * Float(height))))
            return Int(bytes[y * stride + x])
        }
        for y in 0..<n {
            var p = transform.columns.2 + dy * (Float(y) + 0.25) + dx * 0.25
            for x in 0..<n {
                let sum = read(p) + read(p + dx * 0.5) + read(p + dy * 0.5) + read(p + (dx + dy) * 0.5)
                data.set(index: Int32(y * n + x), value: Int8(truncatingIfNeeded: sum / 4))
                p += dx
            }
        }
        return data
    }
}

extension ScanFrame {
    var shaderData: [Float] {
        let values = uniforms
        return (0..<values.size).map { values.get(index: $0) }
    }
}
