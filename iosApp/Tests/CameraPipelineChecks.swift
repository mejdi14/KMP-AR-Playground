import CoreVideo
import Metal
import simd

@main
struct CameraPipelineChecks {
    static func main() throws {
        checkLifecycle()
        let device = MTLCreateSystemDefaultDevice()!
        let queue = device.makeCommandQueue()!
        checkFrameLimit(queue)
        var expanded = try String(contentsOfFile: "iosApp/iosApp/Camera.metal", encoding: .utf8)
        for header in ["Scan.h", "StreetLight.h"] {
            let shader = try String(contentsOfFile: "shaders/\(header)", encoding: .utf8)
            expanded = expanded.replacingOccurrences(of: "#include \"../../shaders/\(header)\"", with: shader)
        }
        let pass = try CameraPass(device: device, library: device.makeLibrary(source: expanded, options: nil))
        let image = testImage()

        // Center-crop a 1920 × 1440 sensor to 1920 × 1080, then rotate.
        let transforms = [
            CGAffineTransform(a: 1, b: 0, c: 0, d: 4/3, tx: 0, ty: -1/6),
            CGAffineTransform(a: 0, b: 1, c: -4/3, d: 0, tx: 7/6, ty: 0),
            CGAffineTransform(a: -1, b: 0, c: 0, d: -4/3, tx: 1, ty: 7/6),
            CGAffineTransform(a: 0, b: -1, c: 4/3, d: 0, tx: -1/6, ty: 1),
        ]

        var peakError: Float = 0
        for (rotation, transform) in transforms.enumerated() {
            let landscape = rotation.isMultiple(of: 2)
            let width = landscape ? 1920 : 1080
            let height = landscape ? 1080 : 1920
            let view = simd_float4x4(simd_quatf(angle: -.pi / 2 * Float(rotation), axis: [0, 0, 1]))
            let near = Float(CameraSnapshot.near), far = Float(CameraSnapshot.far)
            let projection = simd_float4x4(diagonal: [2400 / Float(width), 2400 / Float(height), far / (near - far), 0])
            var p = projection
            p.columns.2.w = -1
            p.columns.3.z = near * p.columns.2.z
            let camera = CameraSnapshot(timestamp: Double(rotation), viewport: CGSize(width: width, height: height),
                                        view: view, projection: p, imageToDisplay: transform)

            let output = try render(image, pass, camera, queue)
            // Calibrated 1200 px focal length. Project each sensor tile center
            // and independently sample its expected YCbCr color on the GPU.
            for row in 2...9 {
                for col in 0...15 {
                    let x = Float(col * 120 + 60), y = Float(row * 120 + 60)
                    let ray = SIMD4<Float>((x - 960) / 1200, (720 - y) / 1200, -1, 1)
                    let clip = camera.projection * camera.view * ray
                    let uv = SIMD3<Float>((1 + clip.x / clip.w) / 2, (1 - clip.y / clip.w) / 2, 1)
                    let sensor = camera.displayToImage * uv
                    let error = simd_distance(SIMD2(sensor.x * 1920, sensor.y * 1440), SIMD2(x, y))
                    peakError = max(peakError, error)
                    precondition(error < 1)
                    let offset = (Int(uv.y * Float(height)) * width + Int(uv.x * Float(width))) * 4
                    let luma = Double(50 + col * 8 + row * 4)
                    let cb = Double(95 + col * 4 - 128), cr = Double(102 + row * 4 - 128)
                    let expected = [luma + 1.772 * cb, luma - 0.344136 * cb - 0.714136 * cr,
                                    luma + 1.402 * cr, 255]
                    for channel in 0...3 {
                        precondition(abs(Double(output[offset + channel]) - expected[channel]) <= 1)
                    }
                }
            }
        }
        print("Camera lifecycle and Metal checks passed. 512 color probes, max reprojection error \(peakError) px.")
    }

    private static func checkFrameLimit(_ queue: MTLCommandQueue) {
        let frames = CameraFrameQueue()
        let gate = queue.device.makeSharedEvent()!
        var waiting: [MTLCommandBuffer] = []
        frames.submit { nil } // A failed drawable must return its slot.
        for _ in 0..<3 {
            frames.submit {
                let commands = queue.makeCommandBuffer()!
                commands.encodeWaitForEvent(gate, value: 1)
                waiting.append(commands)
                return commands
            }
        }
        gate.signaledValue = 1
        precondition(waiting.count == 2)
        waiting.forEach { $0.waitUntilCompleted() }
        var resumed = false
        frames.submit { resumed = true; return nil }
        precondition(resumed)
    }

    private static func checkLifecycle() {
        var activity = CameraActivity()
        precondition(activity.setRequested(false) == .none)
        precondition(activity.setRequested(true) == .run)
        precondition(activity.setRequested(true) == .none && activity.rendering)
        activity.interrupt()
        precondition(!activity.rendering && activity.setRequested(false) == .none)
        precondition(activity.resume() == .pause && !activity.rendering)
        precondition(activity.setRequested(true) == .run)
        activity.interrupt()
        precondition(activity.resume() == .none && activity.rendering)
        precondition(activity.setRequested(false) == .pause)
        activity.interrupt()
        precondition(activity.setRequested(true) == .run)
    }

    private static func testImage() -> CVPixelBuffer {
        let options: [CFString: Any] = [kCVPixelBufferMetalCompatibilityKey: true,
                                       kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any]]
        var image: CVPixelBuffer?
        precondition(CVPixelBufferCreate(nil, 1920, 1440, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                        options as CFDictionary, &image) == kCVReturnSuccess)
        let buffer = image!
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        for plane in 0...1 {
            let bytes = CVPixelBufferGetBaseAddressOfPlane(buffer, plane)!.assumingMemoryBound(to: UInt8.self)
            let stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, plane)
            for y in 0..<CVPixelBufferGetHeightOfPlane(buffer, plane) {
                let row = y / (plane == 0 ? 120 : 60)
                for x in 0..<1920 {
                    let col = x / 120
                    let luma = 50 + col * 8 + row * 4
                    let chroma = x.isMultiple(of: 2) ? 95 + col * 4 : 102 + row * 4
                    bytes[y * stride + x] = UInt8(plane == 0 ? luma : chroma)
                }
            }
        }
        return buffer
    }

    private static func render(_ image: CVPixelBuffer, _ pass: CameraPass,
                               _ camera: CameraSnapshot, _ queue: MTLCommandQueue) throws -> [UInt8] {
        let w = Int(camera.viewport.width), h = Int(camera.viewport.height)
        let color = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: CameraPass.colorFormat,
                                                           width: w, height: h, mipmapped: false)
        color.usage = .renderTarget
        color.storageMode = .shared
        let texture = queue.device.makeTexture(descriptor: color)!
        let depth = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: CameraPass.depthFormat,
                                                           width: w, height: h, mipmapped: false)
        depth.usage = .renderTarget
        depth.storageMode = .private
        let target = MTLRenderPassDescriptor()
        target.colorAttachments[0].texture = texture
        target.colorAttachments[0].storeAction = .store
        target.depthAttachment.texture = queue.device.makeTexture(descriptor: depth)!
        let commands = queue.makeCommandBuffer()!
        let encoder = commands.makeRenderCommandEncoder(descriptor: target)!
        try pass.encode(image: image, camera: camera, commands: commands, encoder: encoder)
        encoder.endEncoding()
        commands.commit()
        commands.waitUntilCompleted()
        precondition(commands.status == .completed)
        var bytes = [UInt8](repeating: 0, count: w * h * 4)
        texture.getBytes(&bytes, bytesPerRow: w * 4, from: MTLRegionMake2D(0, 0, w, h), mipmapLevel: 0)
        return bytes
    }
}
