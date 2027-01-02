import Metal
import SharedLogic
import simd

/// Copy the immutable world corners only when the calibration changes.
struct RoofMask {
    let points: [SIMD4<Float>]
    var editing = false
    var selected: Int32 = -1

    init(_ line: Roofline = Roofline.companion.EMPTY) {
        points = (0..<line.count).compactMap { index in
            guard let p = line.vertex(index: index)?.position else { return nil }
            return SIMD4(Float(p.xMeters), Float(p.yMeters), Float(p.zMeters), 1)
        }
    }

    private func bind(_ camera: CameraSnapshot, _ encoder: MTLRenderCommandEncoder) {
        var clip = camera.projection * camera.view
        encoder.setVertexBytes(points, length: points.count * MemoryLayout<SIMD4<Float>>.stride, index: 0)
        encoder.setVertexBytes(&clip, length: MemoryLayout.size(ofValue: clip), index: 1)
    }

    func draw(_ camera: CameraSnapshot, _ encoder: MTLRenderCommandEncoder) {
        bind(camera, encoder)
        encoder.drawPrimitives(type: .triangle, vertexStart: 0, vertexCount: (points.count - 1) * 3)
    }

    func guide(_ camera: CameraSnapshot, _ encoder: MTLRenderCommandEncoder) {
        bind(camera, encoder)
        var highlight = selected
        encoder.setVertexBytes(&highlight, length: MemoryLayout.size(ofValue: highlight), index: 2)
        if points.count > 1 {
            encoder.drawPrimitives(type: .lineStrip, vertexStart: 0, vertexCount: points.count)
        }
        encoder.drawPrimitives(type: .point, vertexStart: 0, vertexCount: points.count)
    }
}

/// Single channel visibility, white where unobstructed. Multisampling the union
/// avoids cracks and over-blending at corners or overlapping curtains.
final class RoofPass {
    private let mask: MTLRenderPipelineState
    private let depthPass: MTLRenderPipelineState
    private let peoplePass: MTLRenderPipelineState
    private let layersPass: MTLRenderPipelineState
    private let foregroundPass: MTLRenderPipelineState
    private let overlay: MTLDepthStencilState
    private let guide: MTLRenderPipelineState
    private let ring: MTLRenderPipelineState
    private var samples: MTLTexture?
    private var resolved: MTLTexture?

    init(device: MTLDevice, library: MTLLibrary) throws {
        guard let overlay = device.makeDepthStencilState(descriptor: MTLDepthStencilDescriptor()) else {
            throw SpherePass.Failure.resources
        }
        self.overlay = overlay
        let d = MTLRenderPipelineDescriptor()
        d.vertexFunction = library.makeFunction(name: "roofVertex")
        d.fragmentFunction = library.makeFunction(name: "roofFragment")
        d.colorAttachments[0].pixelFormat = .r8Unorm
        d.rasterSampleCount = 4
        mask = try device.makeRenderPipelineState(descriptor: d)
        d.vertexFunction = library.makeFunction(name: "cameraVertex")
        d.fragmentFunction = library.makeFunction(name: "foregroundVisibility")
        foregroundPass = try device.makeRenderPipelineState(descriptor: d)
        d.fragmentFunction = library.makeFunction(name: "depthVisibility")
        depthPass = try device.makeRenderPipelineState(descriptor: d)
        d.fragmentFunction = library.makeFunction(name: "peopleVisibility")
        peoplePass = try device.makeRenderPipelineState(descriptor: d)
        d.fragmentFunction = library.makeFunction(name: "layeredVisibility")
        layersPass = try device.makeRenderPipelineState(descriptor: d)
        d.vertexFunction = library.makeFunction(name: "cornerVertex")
        d.fragmentFunction = library.makeFunction(name: "cornerFragment")
        d.colorAttachments[0].pixelFormat = CameraPass.colorFormat
        d.depthAttachmentPixelFormat = CameraPass.depthFormat
        d.rasterSampleCount = 1
        guide = try device.makeRenderPipelineState(descriptor: d)
        d.fragmentFunction = library.makeFunction(name: "landmarkFragment")
        ring = try device.makeRenderPipelineState(descriptor: d)
    }

    func visibility(_ roof: RoofMask, _ camera: CameraSnapshot, _ commands: MTLCommandBuffer,
                    foreground: ForegroundFilter.Matte?) throws -> MTLTexture? {
        guard roof.points.count > 1 || foreground != nil else { return nil }
        let width = Int(camera.viewport.width), height = Int(camera.viewport.height)
        if resolved?.width != width || resolved?.height != height || samples == nil {
            let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .r8Unorm, width: width,
                                                             height: height, mipmapped: false)
            d.storageMode = .private
            d.usage = [.renderTarget, .shaderRead]
            resolved = commands.device.makeTexture(descriptor: d)
            d.textureType = .type2DMultisample
            d.sampleCount = 4
            d.usage = .renderTarget
            #if !targetEnvironment(simulator)
            d.storageMode = .memoryless
            #endif
            samples = commands.device.makeTexture(descriptor: d)
        }
        guard let samples, let resolved else { throw SpherePass.Failure.resources }
        let target = MTLRenderPassDescriptor()
        let color = target.colorAttachments[0]!
        color.texture = samples
        color.resolveTexture = resolved
        color.loadAction = foreground == nil ? .clear : .dontCare
        color.clearColor = MTLClearColorMake(1, 1, 1, 1)
        color.storeAction = .multisampleResolve
        guard let encoder = commands.makeRenderCommandEncoder(descriptor: target) else {
            throw SpherePass.Failure.resources
        }
        if let foreground {
            // Same display crop and rotation as the camera. Roof triangles can only hide more.
            var transform = camera.displayToImage
            encoder.setVertexBytes(&transform, length: MemoryLayout.size(ofValue: transform), index: 0)
            switch foreground {
            case let .filtered(state, luma):
                encoder.setRenderPipelineState(foregroundPass)
                encoder.setFragmentTexture(state, index: 0)
                encoder.setFragmentTexture(luma, index: 1)
            case let .depth(depth, confidence, limit):
                var limit = limit
                encoder.setRenderPipelineState(depthPass)
                encoder.setFragmentTexture(depth, index: 0)
                encoder.setFragmentTexture(confidence, index: 1)
                encoder.setFragmentBytes(&limit, length: MemoryLayout<Float>.size, index: 0)
            case let .people(mask):
                encoder.setRenderPipelineState(peoplePass)
                encoder.setFragmentTexture(mask, index: 0)
            case let .layers(people, walls, luma):
                var present = SIMD2<UInt32>(people == nil ? 0 : 1, walls == nil ? 0 : 1)
                encoder.setRenderPipelineState(layersPass)
                encoder.setFragmentTexture(people ?? luma, index: 0)
                encoder.setFragmentTexture(walls ?? luma, index: 1)
                encoder.setFragmentTexture(luma, index: 2)
                encoder.setFragmentBytes(&present, length: MemoryLayout.size(ofValue: present), index: 0)
            }
            encoder.drawPrimitives(type: .triangle, vertexStart: 0, vertexCount: 3)
        }
        if roof.points.count > 1 {
            encoder.setRenderPipelineState(mask)
            roof.draw(camera, encoder)
        }
        encoder.endEncoding()
        return resolved
    }

    /// Optional field-test marker uses the same clip transform and frame as the shell.
    func marker(_ point: SIMD3<Float>, _ camera: CameraSnapshot, _ encoder: MTLRenderCommandEncoder) {
        var corner = SIMD4(point, 1)
        var clip = camera.projection * camera.view
        var selected: Int32 = 0
        encoder.setRenderPipelineState(ring)
        encoder.setDepthStencilState(overlay)
        encoder.setVertexBytes(&corner, length: MemoryLayout.size(ofValue: corner), index: 0)
        encoder.setVertexBytes(&clip, length: MemoryLayout.size(ofValue: clip), index: 1)
        encoder.setVertexBytes(&selected, length: MemoryLayout.size(ofValue: selected), index: 2)
        encoder.drawPrimitives(type: .point, vertexStart: 0, vertexCount: 1)
    }

    func outline(_ roof: RoofMask, _ camera: CameraSnapshot, _ encoder: MTLRenderCommandEncoder) {
        guard roof.editing, !roof.points.isEmpty else { return }
        encoder.setRenderPipelineState(guide)
        encoder.setDepthStencilState(overlay)
        encoder.setCullMode(.none)
        roof.guide(camera, encoder)
    }
}
