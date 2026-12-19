import Combine
import Metal
import SharedLogic
import UIKit
import simd

@main
struct WorldLockChecks {
    static let size = CGSize(width: 1920, height: 1080)
    static let bounds = CGRect(x: 0, y: 0, width: 640, height: 360)
    static let tap = CGPoint(x: 392, y: 156)
    static let home = SIMD3<Float>(2, 1, -3)

    @MainActor static func main() throws {
        let start = snapshot()
        let display = DisplayedCamera(camera: start, orientation: .landscapeLeft, bounds: bounds)
        func select(_ point: CGPoint = tap, _ orientation: UIInterfaceOrientation = .landscapeLeft,
                    _ rect: CGRect = bounds, _ viewport: CGSize = size, _ timestamp: Double = 1.03)
        -> SpherePlacement? {
            display.placement(at: point, orientation: orientation, bounds: rect,
                              drawableSize: viewport, latestTimestamp: timestamp)
        }
        precondition(select(tap, .landscapeRight) == nil)
        precondition(select(tap, .landscapeLeft, bounds.insetBy(dx: 4, dy: 2)) == nil)
        precondition(select(tap, .landscapeLeft, bounds, .zero) == nil)
        precondition(select(tap, .landscapeLeft, bounds, size, 1.3) == nil)
        precondition(select(CGPoint(x: -1, y: 0)) == nil)
        precondition(snapshot(translation: [.nan, 0, 0]).placementCamera == nil)
        func checkView(_ view: simd_float4x4) -> Bool {
            CameraSnapshot(timestamp: 1, viewport: size, view: view, projection: start.projection,
                           imageToDisplay: .identity).placementCamera != nil
        }
        var noisy = start.view
        noisy.columns.3.w = Float(1).nextUp
        precondition(checkView(noisy))
        noisy.columns.0 *= 1.01
        precondition(!checkView(noisy))

        let controller = SkylinePlacement()
        var changes = 0
        let observation = controller.objectWillChange.sink { changes += 1 }
        defer { observation.cancel() }
        let selection = select()!
        precondition(!controller.place(selection))
        controller.updateTracking(.tracking)
        precondition(controller.mode == .aiming && controller.place(selection))
        precondition(changes == 2)
        precondition(controller.mode == .adjusting)
        precondition(controller.parameters!.diameterMeters == 160 && controller.parameters!.distanceMeters == 500)
        controller.cancel()
        precondition(controller.mode == .aiming && controller.sphere == nil)
        precondition(controller.place(selection))
        let fixed = controller.sphere!
        controller.lock()
        precondition(controller.mode == .locked && !controller.place(select(.zero)!))
        let distance = PlacementAdjustment.distance.updating(controller.parameters!, to: 625)!
        precondition(!controller.adjust(distance))
        controller.beginAdjusting()
        let tooClose = PlacementAdjustment.distance.updating(controller.parameters!, to: 25)!
        precondition(!controller.adjust(tooClose) && controller.sphere == fixed)
        precondition(controller.adjust(distance))
        let diameter = PlacementAdjustment.diameter.updating(controller.parameters!, to: 205)!
        precondition(controller.adjust(diameter))
        let elevation = PlacementAdjustment.elevation.updating(controller.parameters!, to: -12)!
        precondition(controller.adjust(elevation))
        precondition(PlacementAdjustment.elevation.updating(elevation, to: .infinity) == nil)
        let expected = home + (fixed.center - home) * 1.25 + SIMD3(0, -12, 0)
        precondition(simd_distance(expected, controller.sphere!.center) < 0.001 && controller.sphere!.radius == 102.5)
        controller.cancel()
        precondition(controller.mode == .locked && controller.sphere == fixed)
        controller.updateTracking(.limited)
        precondition(controller.mode == .recovering && controller.sphere == fixed)
        controller.updateTracking(.tracking)
        precondition(controller.mode == .locked && controller.sphere == fixed)

        let device = MTLCreateSystemDefaultDevice()!
        let queue = device.makeCommandQueue()!
        let source = try String(contentsOfFile: CommandLine.arguments[1], encoding: .utf8)
        let library = try device.makeLibrary(source: source, options: nil)
        let pass = try SpherePass(device: device, library: library)
        var peak: Float = 0
        var silhouettePeak = 0.0
        let sequence = [
            start, snapshot(yaw: 0.005, roll: -0.003, translation: [0.01, 0.02, 0]),
            snapshot(yaw: -0.012, roll: 0.007, translation: [-0.01, -0.015, 0.02]),
            snapshot(yaw: 0.24), snapshot(roll: -0.4), snapshot(translation: [0.30, 0, 0]),
            snapshot(yaw: 1.2), snapshot(yaw: .pi), start
        ]
        for (index, camera) in sequence.enumerated() {
            let sphere = controller.sphere!
            precondition(sphere == fixed)
            let pixels = render(pass, queue, camera, sphere)
            if index == 0, CommandLine.arguments.count > 2 {
                try pixels.withUnsafeBytes { bytes in
                    try Data(bytes).write(to: URL(fileURLWithPath: CommandLine.arguments[2]))
                }
            }
            let clip = sphere.clipTransform(camera: camera) * SIMD4<Float>(0, 0, 0, 1)
            guard let projection = camera.placementCamera!.projectSphere(placement: selection),
                  projection.center.inViewport else {
                precondition(index == 6 || index == 7)
                precondition(pixels.allSatisfy { $0 == 0 })
                continue
            }
            let center = SIMD2((1 + clip.x / clip.w) * 960, (1 - clip.y / clip.w) * 540)
            let reference = SIMD2(Float(projection.center.xPixels), Float(projection.center.yPixels))
            peak = max(peak, simd_distance(center, reference))
            if index == 0 || index == sequence.count - 1 {
                peak = max(peak, simd_distance(center, SIMD2(1176, 468)))
            }
            let error = edgeError(pixels, sphere, camera)
            silhouettePeak = max(silhouettePeak, error)
            precondition(peak <= 1 && error <= 1, "pose \(index), center \(peak), silhouette \(error)")
        }
        controller.reset()
        precondition(controller.sphere == nil && controller.mode == .scanning)
        controller.updateTracking(.tracking)
        precondition(controller.mode == .aiming && controller.place(selection))
        print("World lock passed. \(sequence.count) poses, max center error \(peak) px, silhouette \(silhouettePeak) px.")
    }

    private static func snapshot(yaw: Float = 0, roll: Float = 0, translation: SIMD3<Float> = .zero)
    -> CameraSnapshot {
        var pose = simd_float4x4(simd_quatf(angle: 0.3 + yaw, axis: [0, 1, 0])
                                 * simd_quatf(angle: roll, axis: [0, 0, 1]))
        pose.columns.3 = SIMD4(home + translation, 1)
        let near = Float(CameraSnapshot.near), far = Float(CameraSnapshot.far)
        var p = simd_float4x4(diagonal: [1200/960, 1200/540, far / (near - far), 0])
        p.columns.2.x = 0.02
        p.columns.2.y = -0.03
        p.columns.2.w = -1
        p.columns.3.z = near * p.columns.2.z
        return CameraSnapshot(timestamp: 1, viewport: size, view: pose.inverse, projection: p,
                              imageToDisplay: .identity)
    }

    // Compare the raster bounds with the two analytic tangent directions on each axis.
    private static func edgeError(_ pixels: [UInt32], _ sphere: SphereInstance, _ camera: CameraSnapshot) -> Double {
        var minX = 1920, minY = 1080, maxX = 0, maxY = 0
        for offset in pixels.indices where pixels[offset] != 0 {
            precondition(pixels[offset] >> 24 == 255)
            let x = offset % 1920, y = offset / 1920
            minX = min(minX, x)
            maxX = max(maxX, x + 1)
            minY = min(minY, y)
            maxY = max(maxY, y + 1)
        }
        let c = camera.view * SIMD4(sphere.center, 1)
        func error(_ axis: Double, _ principal: Double, _ low: Int, _ high: Int) -> Double {
            let depth = Double(-c.z)
            let angle = atan2(axis, depth)
            let extent = asin(Double(sphere.radius) / hypot(axis, depth))
            return max(abs(principal + 1200 * tan(angle - extent) - Double(low)),
                       abs(principal + 1200 * tan(angle + extent) - Double(high)))
        }
        return max(error(Double(c.x), 940.8, minX, maxX), error(Double(-c.y), 523.8, minY, maxY))
    }

    private static func render(_ pass: SpherePass, _ queue: MTLCommandQueue, _ camera: CameraSnapshot,
                               _ sphere: SphereInstance) -> [UInt32] {
        let target = MTLRenderPassDescriptor()
        func texture(_ format: MTLPixelFormat, _ storage: MTLStorageMode) -> MTLTexture {
            let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: format, width: 1920,
                                                             height: 1080, mipmapped: false)
            d.storageMode = storage
            d.usage = .renderTarget
            return queue.device.makeTexture(descriptor: d)!
        }
        let color = texture(CameraPass.colorFormat, .shared)
        target.colorAttachments[0].texture = color
        target.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 0)
        target.colorAttachments[0].loadAction = .clear
        target.colorAttachments[0].storeAction = .store
        target.depthAttachment.texture = texture(CameraPass.depthFormat, .private)
        target.depthAttachment.loadAction = .clear
        target.depthAttachment.clearDepth = 1
        let commands = queue.makeCommandBuffer()!
        let encoder = commands.makeRenderCommandEncoder(descriptor: target)!
        pass.encode(sphere: sphere, camera: camera, encoder: encoder)
        encoder.endEncoding()
        commands.commit()
        commands.waitUntilCompleted()
        precondition(commands.status == .completed)
        var pixels = [UInt32](repeating: 0, count: 1920 * 1080)
        color.getBytes(&pixels, bytesPerRow: 1920 * 4, from: MTLRegionMake2D(0, 0, 1920, 1080), mipmapLevel: 0)
        return pixels
    }
}
