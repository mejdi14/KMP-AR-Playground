import CoreVideo
import Metal
import simd

/// One tracked texture set on the renderer's serial command queue. Each frame
/// overwrites all samples to avoid trails when panning.
final class OpticalPass {
    enum Quality: String {
        case high, balanced, compact, off

        static var requested: Quality? {
            let args = ProcessInfo.processInfo.arguments
            guard let index = args.firstIndex(of: "-SkylineOptics"), index + 1 < args.count else { return nil }
            return Quality(rawValue: args[index + 1])
        }
    }

    private let spherePass: SpherePass
    private let roofPass: RoofPass
    private let composite: MTLRenderPipelineState
    private let reduce: MTLComputePipelineState
    private var building: MTLTexture?
    private var levels = [MTLTexture]()
    private var compactDepth: MTLTexture?
    var quality = Quality.requested ?? .high

    init(device: MTLDevice, library: MTLLibrary) throws {
        roofPass = try RoofPass(device: device, library: library)
        spherePass = try SpherePass(device: device, library: library)
        let descriptor = MTLRenderPipelineDescriptor()
        descriptor.label = "Camera and optical response"
        descriptor.vertexFunction = library.makeFunction(name: "cameraVertex")
        descriptor.fragmentFunction = library.makeFunction(name: "opticalComposite")
        descriptor.colorAttachments[0].pixelFormat = CameraPass.colorFormat
        descriptor.depthAttachmentPixelFormat = CameraPass.depthFormat
        composite = try device.makeRenderPipelineState(descriptor: descriptor)
        guard let kernel = library.makeFunction(name: "reduceGlow") else { throw SpherePass.Failure.resources }
        reduce = try device.makeComputePipelineState(function: kernel)
    }

    private func texture(_ device: MTLDevice, _ width: Int, _ height: Int, _ usage: MTLTextureUsage) throws -> MTLTexture {
        let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .rgba16Float, width: width,
                                                         height: height, mipmapped: false)
        d.storageMode = .private
        d.usage = [usage, .shaderRead]
        guard let texture = device.makeTexture(descriptor: d) else { throw SpherePass.Failure.resources }
        return texture
    }

    private func drawBuilding(_ sphere: SphereInstance, _ display: SphereDisplay, _ camera: CameraSnapshot,
                              _ depth: MTLTexture, _ commands: MTLCommandBuffer, _ mask: MTLTexture?) throws -> MTLTexture {
        // Scale only the expensive HDR building. The camera, roof, spill, UI,
        // placement rays and projection all stay at the original drawable size.
        let width = quality == .compact ? max(1, depth.width * 2 / 3) : depth.width
        let height = quality == .compact ? max(1, depth.height * 2 / 3) : depth.height
        if building?.width != width || building?.height != height || (compactDepth != nil) != (quality == .compact) {
            levels.removeAll()
            compactDepth = nil
            if quality == .compact {
                let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: depth.pixelFormat,
                                                                  width: width, height: height, mipmapped: false)
                d.usage = .renderTarget
                #if targetEnvironment(simulator)
                d.storageMode = .private
                #else
                d.storageMode = .memoryless
                #endif
                guard let smaller = commands.device.makeTexture(descriptor: d) else { throw SpherePass.Failure.resources }
                compactDepth = smaller
            }
            building = try texture(commands.device, width, height, .renderTarget)
        }
        guard let building else { throw SpherePass.Failure.resources }
        let target = MTLRenderPassDescriptor()
        target.colorAttachments[0].texture = building
        target.colorAttachments[0].loadAction = .clear
        target.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 0)
        target.colorAttachments[0].storeAction = .store
        target.depthAttachment.texture = compactDepth ?? depth
        target.depthAttachment.loadAction = .clear
        target.depthAttachment.clearDepth = 1
        target.depthAttachment.storeAction = .dontCare
        guard let encoder = commands.makeRenderCommandEncoder(descriptor: target) else {
            throw SpherePass.Failure.resources
        }
        if mask != nil {
            var texel = SIMD2(1 / Float(width), 1 / Float(height))
            encoder.setFragmentBytes(&texel, length: MemoryLayout.size(ofValue: texel), index: 2)
        }
        spherePass.encode(sphere: sphere, camera: camera, encoder: encoder, display: display, hdr: true, roof: mask)
        encoder.endEncoding()
        return building
    }

    private func bloom(_ source: MTLTexture, _ commands: MTLCommandBuffer) throws -> (MTLTexture, MTLTexture) {
        let count = quality == .high ? 4 : 3
        while levels.count < count {
            let scale = 4 << levels.count
            levels.append(try texture(commands.device, max(1, source.width / scale),
                                      max(1, source.height / scale), .shaderWrite))
        }
        guard let encoder = commands.makeComputeCommandEncoder() else { throw SpherePass.Failure.resources }
        encoder.setComputePipelineState(reduce)
        for i in 0..<count {
            let result = levels[i]
            var first: UInt32 = i == 0 ? 1 : 0
            encoder.setBytes(&first, length: 4, index: 0)
            encoder.setTexture(i == 0 ? source : levels[i - 1], index: 0)
            encoder.setTexture(result, index: 1)
            encoder.dispatchThreadgroups(MTLSize(width: (result.width + 7) / 8,
                                                 height: (result.height + 7) / 8, depth: 1),
                                         threadsPerThreadgroup: MTLSize(width: 8, height: 8, depth: 1))
        }
        encoder.endEncoding()
        return (levels[1], levels[count - 1])
    }

    func encode(image: CVPixelBuffer, cameraPass: CameraPass, camera: CameraSnapshot,
                commands: MTLCommandBuffer, target: MTLRenderPassDescriptor,
                sphere: SphereInstance?, display: SphereDisplay, visibility: Float,
                bloomStrength: Float, spill: SpillLighting = SpillLighting(),
                roof: RoofMask = RoofMask(), markerElevation: Float? = nil, scan: [Float]? = nil) throws {
        let visible = sphere != nil && visibility > 0
        let mask = visible ? try roofPass.visibility(roof, camera, commands) : nil
        var pipeline: MTLRenderPipelineState?
        var layers: (MTLTexture, MTLTexture, MTLTexture)?
        var optics = SIMD4<Float>.zero
        if let sphere, visibility > 0, quality != .off {
            guard let depth = target.depthAttachment.texture else { throw SpherePass.Failure.resources }
            let shell = try drawBuilding(sphere, display, camera, depth, commands, mask)
            let strength = bloomStrength.isFinite ? min(1, max(0, bloomStrength)) : 0
            let (tight, wide) = strength > 0 ? try bloom(shell, commands) : (shell, shell)
            layers = (shell, tight, wide)
            let center = camera.view * SIMD4(sphere.center, 1)
            let distance = simd_length(SIMD3(center.x, center.y, center.z))
            optics = [strength, min(1, visibility), 1 - exp(-0.00015 * distance), quality == .high ? 1 : (quality == .compact ? -1 : 0)]
            pipeline = composite
        }
        guard let encoder = commands.makeRenderCommandEncoder(descriptor: target) else {
            throw SpherePass.Failure.resources
        }
        defer { encoder.endEncoding() }
        if let layers, let sphere {
            var lighting = spill.uniforms(camera: camera, sphere: sphere, display: display)
            encoder.setFragmentBytes(&lighting, length: MemoryLayout.size(ofValue: lighting), index: 1)
            encoder.setFragmentBytes(&optics, length: MemoryLayout.size(ofValue: optics), index: 0)
            var hasRoof: UInt32 = mask == nil ? 0 : 1
            encoder.setFragmentBytes(&hasRoof, length: 4, index: 2)
            encoder.setFragmentTexture(mask ?? layers.0, index: 5)
            encoder.setFragmentTexture(layers.0, index: 2)
            encoder.setFragmentTexture(layers.1, index: 3)
            encoder.setFragmentTexture(layers.2, index: 4)
        }
        try cameraPass.encode(image: image, camera: camera, commands: commands,
                              encoder: encoder, composite: pipeline, scan: scan)
        if let sphere, quality == .off {
            spherePass.encode(sphere: sphere, camera: camera, encoder: encoder,
                              visibility: visibility, display: display, roof: mask)
        }
        if visible {
            roofPass.outline(roof, camera, encoder)
            if let sphere, let markerElevation {
                roofPass.marker(sphere.center - SIMD3(0, markerElevation, 0), camera, encoder)
            }
        }
    }
}
