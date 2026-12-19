import CoreVideo
import Metal
import SharedLogic
import simd

/// Synthetic 1080p camera with a dark ramp and near-white lights at the limb.
@main
struct OpticalChecks {
    static let width = 1920, height = 1080
    static let sphere = SphereInstance(center: [0, 0, -500], radius: 80, origin: .zero)

    static func main() throws {
        let device = MTLCreateSystemDefaultDevice()!
        let queue = device.makeCommandQueue()!
        let source = try ["Camera", "Sphere"].map {
            try String(contentsOfFile: CommandLine.arguments[1] + "/" + $0 + ".metal", encoding: .utf8)
        }.joined(separator: "\n")
        let library = try device.makeLibrary(source: source, options: nil)
        let cameraPass = try CameraPass(device: device, library: library)
        let pass = try OpticalPass(device: device, library: library)
        let image = testImage()
        let character = CharacterAnimation(seed: 14)
        character.update(timestampSeconds: 0)
        character.update(timestampSeconds: 0.7)
        let opening = SphereDisplay(character: character)
        let target = MTLRenderPassDescriptor()
        func texture(_ format: MTLPixelFormat, _ storage: MTLStorageMode) -> MTLTexture {
            let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: format, width: width,
                                                             height: height, mipmapped: false)
            d.storageMode = storage
            d.usage = .renderTarget
            return device.makeTexture(descriptor: d)!
        }
        let color = texture(CameraPass.colorFormat, .shared)
        target.colorAttachments[0].texture = color
        target.colorAttachments[0].storeAction = .store
        target.depthAttachment.texture = texture(CameraPass.depthFormat, .private)
        target.depthAttachment.loadAction = .clear
        target.depthAttachment.clearDepth = 1

        func render(_ name: String? = nil, quality: OpticalPass.Quality = .high, yaw: Float = 0,
                    strength: Float = 0.35, visibility: Float = 1,
                    display: SphereDisplay? = nil) throws -> [UInt32] {
            pass.quality = quality
            let commands = queue.makeCommandBuffer()!
            let camera = snapshot(yaw: yaw)
            try pass.encode(image: image, cameraPass: cameraPass, camera: camera, commands: commands,
                            target: target, sphere: sphere, display: display ?? opening,
                            visibility: visibility, bloomStrength: strength)
            commands.commit()
            commands.waitUntilCompleted()
            precondition(commands.status == .completed)
            var pixels = [UInt32](repeating: 0, count: width * height)
            color.getBytes(&pixels, bytesPerRow: width * 4, from: MTLRegionMake2D(0, 0, width, height), mipmapLevel: 0)
            if let name, CommandLine.arguments.count > 2 {
                try pixels.withUnsafeBytes {
                    try Data($0).write(to: URL(fileURLWithPath: CommandLine.arguments[2] + "." + name + ".bgra"))
                }
            }
            return pixels
        }

        let camera = try render(visibility: 0)
        let raw = try render("off", quality: .off)
        let lit = try render("high")
        let balanced = try render("balanced", quality: .balanced)
        let noGlow = try render("zero", strength: 0)
        let dark = try render("dark", display: SphereDisplay(emission: 0))
        let recovery = try render(visibility: 0.5)
        let moved = try render("pan", yaw: 0.53)
        let away = try render(yaw: 1.4)
        let back = try render()
        precondition(away == camera && back == lit)
        var clipped = 0, rawClipped = 0, covered = 0, whites = 0
        for i in camera.indices {
            let x = i % width, y = i / width
            if abs(x - 960) > 300 || abs(y - 540) > 300 {
                precondition(camera[i] == lit[i] && camera[i] == balanced[i])
            } else {
                precondition(camera[i] == moved[i])
            }
            guard raw[i] != camera[i] else {
                precondition(noGlow[i] == camera[i] && dark[i] == camera[i])
                continue
            }
            covered += 1
            precondition((lit[i] >> 16) & 255 < 255 && (lit[i] >> 8) & 255 < 255)
            if lit[i] & 255 == 255 { clipped += 1 }
            if raw[i] & 255 == 255 { rawClipped += 1 }
            if (lit[i] >> 16) & 255 > 230 { whites += 1 }
            precondition(dark[i] & 255 < 45)
        }
        precondition(covered > 85000 && clipped < rawClipped && clipped == 0 && whites > 2500)
        let crown = 370 * width + 960, rim = 635 * width + 960
        precondition(lit[crown] & 255 > 190 && (lit[crown] >> 8) & 255 < 130)
        precondition((lit[rim] >> 8) & 255 > 190)
        let gradient = (350...430).map { Int((lit[$0 * width + 960] >> 8) & 255) }
        precondition(Set(gradient).count > 55)
        precondition(zip(gradient, gradient.dropFirst()).allSatisfy { abs($1 - $0) <= 4 })
        precondition(recovery[crown] & 255 > camera[crown] & 255 && recovery[crown] & 255 < lit[crown] & 255)
        let near = 540 * width + 1160, far = near + 24
        let peak = try render(strength: 1)
        precondition(peak[near] & 255 > lit[near] & 255 && lit[near] & 255 > lit[far] & 255)
        precondition(lit[far] & 255 > camera[far] & 255 && balanced[near] & 255 > camera[near] & 255)
        // Quarter-pixel pans through a downsample-cell boundary should not flash.
        var last = Int(lit[near] & 255)
        for step in 1...8 {
            let frame = try render(yaw: Float(step) * 0.25 / 1200)
            let current = Int(frame[near] & 255)
            precondition(abs(current - last) <= 3)
            last = current
        }
        let light = 550 * width + 1160
        precondition(abs(Int(peak[light] & 255) - Int(camera[light] & 255)) <= 1)
        print("Optics passed. Covered \(covered), blue clipping \(rawClipped) → \(clipped), bright eye samples \(whites).")
        print("Green gradient levels \(Set(gradient).count), near/far/sky \(lit[near]&255)/\(lit[far]&255)/\(camera[far]&255).")
    }

    static func snapshot(yaw: Float) -> CameraSnapshot {
        let view = simd_float4x4(simd_quatf(angle: -yaw, axis: [0, 1, 0]))
        let near = Float(CameraSnapshot.near), far = Float(CameraSnapshot.far)
        var p = simd_float4x4(diagonal: [1200/960, 1200/540, far / (near - far), 0])
        p.columns.2.w = -1
        p.columns.3.z = near * p.columns.2.z
        return CameraSnapshot(timestamp: 1, viewport: CGSize(width: width, height: height),
                              view: view, projection: p, imageToDisplay: .identity)
    }

    static func testImage() -> CVPixelBuffer {
        let options: [CFString: Any] = [kCVPixelBufferMetalCompatibilityKey: true,
                                       kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any]]
        var image: CVPixelBuffer?
        precondition(CVPixelBufferCreate(nil, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                        options as CFDictionary, &image) == kCVReturnSuccess)
        let buffer = image!
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        for plane in 0...1 {
            let bytes = CVPixelBufferGetBaseAddressOfPlane(buffer, plane)!.assumingMemoryBound(to: UInt8.self)
            let stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, plane)
            for y in 0..<CVPixelBufferGetHeightOfPlane(buffer, plane) {
                for x in 0..<width {
                    let light = abs(y - 550) < 4 && (abs(x - 1160) < 5 || abs(x - 960) < 5)
                    bytes[y * stride + x] = plane == 0 ? (light ? 248 : UInt8(8 + y / 64)) : 128
                }
            }
        }
        return buffer
    }
}
