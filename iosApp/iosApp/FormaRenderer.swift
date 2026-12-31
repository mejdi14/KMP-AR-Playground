import CoreVideo
import MetalKit
import SharedLogic
import UIKit

/// One retained sample. The camera and the model always describe the same exposure.
struct FormaFrame {
    let image: CVPixelBuffer
    let timestamp: Int64
    let rotation: Int32
    let pose: FormaPose?
}

private struct FormaMesh {
    let vertices: MTLBuffer
    let indices: MTLBuffer
    let count: Int
    let shadowRadius: Float

    static var layout: MTLVertexDescriptor {
        let layout = MTLVertexDescriptor()
        for (i, format) in [MTLVertexFormat.float3, .float3, .uchar4Normalized, .uchar4Normalized].enumerated() {
            layout.attributes[i].format = format
            layout.attributes[i].offset = [0, 12, 24, 28][i]
            layout.attributes[i].bufferIndex = 0
        }
        layout.layouts[0].stride = 32
        return layout
    }

    func draw(on encoder: MTLRenderCommandEncoder) {
        encoder.setVertexBuffer(vertices, offset: 0, index: 0)
        encoder.drawIndexedPrimitives(type: .triangle, indexCount: count, indexType: .uint16,
                                      indexBuffer: indices, indexBufferOffset: 0)
    }

    static func load(_ product: FormaProduct, part: String = "", on device: MTLDevice) throws -> FormaMesh {
        guard let url = FormaAssets.url(product.id + part, extension: "mesh"),
              let file = try? Data(contentsOf: url, options: .mappedIfSafe),
              file.count >= 16, file.starts(with: "FRM1".utf8) else { throw FormaRenderer.Failure.mesh }
        return try file.withUnsafeBytes { bytes in
            func field(_ offset: Int) -> Int {
                Int(UInt32(littleEndian: bytes.loadUnaligned(fromByteOffset: offset, as: UInt32.self)))
            }
            let vertices = field(4), indices = field(8)
            let start = 16 + vertices * 32
            guard field(12) == 32, (1...65536).contains(vertices),
                  indices > 0, indices.isMultiple(of: 3), file.count == start + indices * 2,
                  let base = bytes.baseAddress else { throw FormaRenderer.Failure.mesh }
            for offset in stride(from: start, to: file.count, by: 2) {
                guard bytes.loadUnaligned(fromByteOffset: offset, as: UInt16.self) < vertices else {
                    throw FormaRenderer.Failure.mesh
                }
            }
            guard let v = device.makeBuffer(bytes: base + 16, length: vertices * 32),
                  let i = device.makeBuffer(bytes: base + start, length: indices * 2) else {
                throw FormaRenderer.Failure.graphics
            }
            return FormaMesh(vertices: v, indices: i, count: indices, shadowRadius: product.shadowRadius)
        }
    }
}

private extension simd_float4x4 {
    init(_ array: KotlinFloatArray) {
        func column(_ start: Int32) -> SIMD4<Float> {
            SIMD4(array.get(index: start), array.get(index: start + 1),
                  array.get(index: start + 2), array.get(index: start + 3))
        }
        self.init(column(0), column(4), column(8), column(12))
    }

    // Scale around the mesh base, preserving the translation (including any photo lift).
    func scalingModel(by factor: Float) -> simd_float4x4 {
        simd_float4x4(columns.0 * factor, columns.1 * factor, columns.2 * factor, columns.3)
    }
}

/// Construct off the main thread once per session. Only the display delegate encodes frames.
final class FormaRenderer {
    enum Failure: Error { case graphics, mesh }

    private struct Transforms {
        let projection: simd_float4x4
        let board: simd_float4x4
        let model: simd_float4x4
    }

    private struct Placement {
        let productID: String
        let productName: String?
        let transforms: Transforms
        let shadowScale: Float
    }

    private let queue: MTLCommandQueue
    private let cache: CVMetalTextureCache
    private let preview: MTLRenderPipelineState
    private let fade: MTLRenderPipelineState
    private let shadow: MTLRenderPipelineState
    private let finish: MTLRenderPipelineState
    private let depth: MTLDepthStencilState
    private let island: Island
    private let meshes: [String: FormaMesh]
    private static let colorFormat = MTLPixelFormat.bgra8Unorm_srgb

    @MainActor static func configure(_ view: MTKView) {
        view.colorPixelFormat = colorFormat
        view.depthStencilPixelFormat = .depth32Float
        view.sampleCount = view.device?.supportsTextureSampleCount(4) == true ? 4 : 1
        view.preferredFramesPerSecond = 30
        (view.layer as? CAMetalLayer)?.colorspace = CGColorSpace(name: CGColorSpace.sRGB)
    }

    init(device: MTLDevice) throws {
        var cache: CVMetalTextureCache?
        let descriptor = MTLDepthStencilDescriptor()
        descriptor.depthCompareFunction = .less
        descriptor.isDepthWriteEnabled = true
        guard let queue = device.makeCommandQueue(), let library = device.makeDefaultLibrary(),
              let depth = device.makeDepthStencilState(descriptor: descriptor),
              CVMetalTextureCacheCreate(nil, nil, device, nil, &cache) == kCVReturnSuccess,
              let cache else { throw Failure.graphics }
        self.cache = cache
        self.queue = queue
        self.depth = depth
        enum Blend { case opaque, alpha, fade }
        func pipeline(_ vertex: String, _ fragment: String, layout: MTLVertexDescriptor? = nil,
                      blend: Blend = .opaque) throws -> MTLRenderPipelineState {
            let pipeline = MTLRenderPipelineDescriptor()
            pipeline.label = fragment
            pipeline.vertexFunction = library.makeFunction(name: vertex)
            pipeline.fragmentFunction = library.makeFunction(name: fragment)
            pipeline.vertexDescriptor = layout
            pipeline.depthAttachmentPixelFormat = .depth32Float
            pipeline.rasterSampleCount = device.supportsTextureSampleCount(4) ? 4 : 1
            let color = pipeline.colorAttachments[0]!
            color.pixelFormat = Self.colorFormat
            switch blend {
            case .opaque:
                break
            case .alpha:
                color.isBlendingEnabled = true
                color.sourceRGBBlendFactor = .sourceAlpha
                color.destinationRGBBlendFactor = .oneMinusSourceAlpha
                color.destinationAlphaBlendFactor = .oneMinusSourceAlpha
            case .fade:
                color.isBlendingEnabled = true
                color.sourceRGBBlendFactor = .oneMinusBlendAlpha
                color.destinationRGBBlendFactor = .blendAlpha
            }
            return try device.makeRenderPipelineState(descriptor: pipeline)
        }
        preview = try pipeline("formaPreview", "formaCamera")
        fade = try pipeline("formaPreview", "formaCamera", blend: .fade)
        shadow = try pipeline("formaShadow", "formaContact", blend: .alpha)
        finish = try pipeline("formaModel", "formaFinish", layout: FormaMesh.layout)
        meshes = try Dictionary(uniqueKeysWithValues: FormaCatalog.shared.products.map {
            ($0.id, try FormaMesh.load($0, on: device))
        })
        descriptor.isDepthWriteEnabled = false
        guard let readOnlyDepth = device.makeDepthStencilState(descriptor: descriptor),
              let product = FormaCatalog.shared.products.first(where: { $0.id == "island" }) else {
            throw Failure.graphics
        }
        island = try Island(
            boat: FormaMesh.load(product, part: "_boat", on: device),
            water: FormaMesh.load(product, part: "_water", on: device),
            glass: FormaMesh.load(product, part: "_glass", on: device),
            landPipeline: pipeline("formaIsland", "formaTerrain", layout: FormaMesh.layout),
            boatPipeline: pipeline("formaIsland", "formaBoat", layout: FormaMesh.layout),
            waterPipeline: pipeline("formaWaves", "formaWater", layout: FormaMesh.layout, blend: .alpha),
            glassPipeline: pipeline("formaWall", "formaGlass", layout: FormaMesh.layout, blend: .alpha),
            readOnlyDepth: readOnlyDepth
        )
    }

    private static func boundedScale(_ scale: Float) -> Float {
        scale.isFinite ? min(max(scale, 0.25), 4) : 1
    }

    @MainActor
    func encode(_ frame: FormaFrame, rotation: Int32, visibility: Float, scale: Float = 1,
                in view: MTKView) throws -> (commands: MTLCommandBuffer, productName: String?)? {
        try render(image: frame.image, rotation: rotation, visibility: visibility, in: view) { width, height in
            guard visibility > 0, frame.rotation == rotation, let pose = frame.pose,
                  pose.camera.rotationDegrees == rotation,
                  let projection = pose.camera.projection(viewWidth: width, viewHeight: height,
                                                          zeroToOneDepth: true) else { return nil }
            let factor = Self.boundedScale(scale)
            let transforms = Transforms(projection: simd_float4x4(projection),
                                        board: simd_float4x4(pose.boardToCamera),
                                        model: simd_float4x4(pose.modelToCamera).scalingModel(by: factor))
            return Placement(productID: pose.product.id, productName: pose.product.name,
                             transforms: transforms, shadowScale: factor)
        }
    }

    /// Supply the projection and rigid, meter-based placement for the same oriented camera image.
    @MainActor
    func encodeTable(image: CVPixelBuffer, orientation: UIInterfaceOrientation,
                     projection: simd_float4x4, boardToCamera: simd_float4x4?,
                     productID: String, scale: Float, in view: MTKView) throws -> MTLCommandBuffer? {
        let rotation: Int32
        switch orientation {
        case .landscapeRight: rotation = 0
        case .portrait: rotation = 90
        case .landscapeLeft: rotation = 180
        case .portraitUpsideDown: rotation = 270
        default: return nil
        }
        return try render(image: image, rotation: rotation, visibility: 1, in: view) { _, _ in
            guard let boardToCamera else { return nil }
            // FRM1's longest side is one unit. The original shadows fit a 0.64-unit photo model.
            let meters = 0.15 * Self.boundedScale(scale)
            let transforms = Transforms(projection: projection, board: boardToCamera,
                                        model: boardToCamera.scalingModel(by: meters))
            return Placement(productID: productID, productName: nil, transforms: transforms,
                             shadowScale: meters / 0.64)
        }?.commands
    }

    @MainActor
    private func render(image: CVPixelBuffer, rotation: Int32, visibility: Float, in view: MTKView,
                        placement: (Int32, Int32) -> Placement?) throws
        -> (commands: MTLCommandBuffer, productName: String?)? {
        guard view.drawableSize.width > 0, view.drawableSize.height > 0,
              let pass = view.currentRenderPassDescriptor, let drawable = view.currentDrawable else { return nil }
        guard CVPixelBufferGetPixelFormatType(image) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
              CVPixelBufferGetPlaneCount(image) == 2 else { throw Failure.graphics }
        guard let commands = queue.makeCommandBuffer(),
              let encoder = commands.makeRenderCommandEncoder(descriptor: pass) else { throw Failure.graphics }
        let width = drawable.texture.width, height = drawable.texture.height
        let product = placement(Int32(width), Int32(height))
        try drawScene(image: image, rotation: rotation, visibility: visibility, placement: product,
                      width: width, height: height, commands: commands, encoder: encoder)
        commands.present(drawable)
        return (commands, product?.productName)
    }

    private func drawScene(image: CVPixelBuffer, rotation: Int32, visibility: Float, placement: Placement?,
                           width: Int, height: Int, commands: MTLCommandBuffer,
                           encoder: MTLRenderCommandEncoder) throws {
        defer { encoder.endEncoding() }
        func plane(_ index: Int, format: MTLPixelFormat) throws -> (CVMetalTexture, MTLTexture) {
            var wrapper: CVMetalTexture?
            let status = CVMetalTextureCacheCreateTextureFromImage(
                nil, cache, image, nil, format,
                CVPixelBufferGetWidthOfPlane(image, index), CVPixelBufferGetHeightOfPlane(image, index),
                index, &wrapper
            )
            guard status == kCVReturnSuccess, let wrapper,
                  let texture = CVMetalTextureGetTexture(wrapper) else { throw Failure.graphics }
            return (wrapper, texture)
        }
        let luma = try plane(0, format: .r8Unorm)
        let chroma = try plane(1, format: .rg8Unorm)
        commands.addCompletedHandler { _ in
            withExtendedLifetime((image, luma, chroma)) {}
        }

        // Both FormaCamera and ARKit project into a centered aspect-fill viewport.
        let w = Float(luma.1.width), h = Float(luma.1.height)
        let oriented = rotation % 180 == 0 ? SIMD2(w, h) : SIMD2(h, w)
        let screen = SIMD2(Float(width), Float(height))
        let scale = max(screen.x / oriented.x, screen.y / oriented.y)
        var crop = screen / (oriented * scale)
        var degrees = rotation
        let matrix = CVBufferCopyAttachment(image, kCVImageBufferYCbCrMatrixKey, nil) as? String
        var coefficients: SIMD4<Float> = matrix == kCVImageBufferYCbCrMatrix_ITU_R_709_2 as String
            ? SIMD4(1.5748, -0.187324, -0.468124, 1.8556)
            : SIMD4(1.402, -0.344136, -0.714136, 1.772)
        // The YCbCr matrix does not specify the transfer curve or RGB primaries.
        // Keep the existing sRGB interpretation for untagged SDR frames.
        let transfer = CVBufferCopyAttachment(image, kCVImageBufferTransferFunctionKey, nil) as? String
        let primaries = CVBufferCopyAttachment(image, kCVImageBufferColorPrimariesKey, nil) as? String
        var colorFlags = SIMD2<UInt32>(
            transfer == kCVImageBufferTransferFunction_ITU_R_709_2 as String ? 1 : 0,
            primaries == kCVImageBufferColorPrimaries_P3_D65 as String ? 1 : 0
        )
        func drawCamera(_ pipeline: MTLRenderPipelineState) {
            encoder.setRenderPipelineState(pipeline)
            encoder.setVertexBytes(&crop, length: MemoryLayout.size(ofValue: crop), index: 0)
            encoder.setVertexBytes(&degrees, length: MemoryLayout.size(ofValue: degrees), index: 1)
            encoder.setFragmentBytes(&coefficients, length: MemoryLayout.size(ofValue: coefficients), index: 0)
            encoder.setFragmentBytes(&colorFlags, length: MemoryLayout.size(ofValue: colorFlags), index: 1)
            encoder.setFragmentTexture(luma.1, index: 0)
            encoder.setFragmentTexture(chroma.1, index: 1)
            encoder.drawPrimitives(type: .triangle, vertexStart: 0, vertexCount: 3)
        }
        drawCamera(preview)
        guard let placement else { return }
        try product(placement, encoder: encoder)
        if visibility < 1 {
            // Fade the completed scene as a unit so hidden mesh surfaces stay hidden.
            encoder.setDepthStencilState(nil)
            encoder.setBlendColor(red: 0, green: 0, blue: 0, alpha: visibility)
            drawCamera(fade)
        }
    }

    private func product(_ placement: Placement, encoder: MTLRenderCommandEncoder) throws {
        guard let mesh = meshes[placement.productID] else { throw Failure.mesh }
        var transforms = placement.transforms
        var side = 2 * mesh.shadowRadius * placement.shadowScale
        encoder.setRenderPipelineState(shadow)
        encoder.setVertexBytes(&transforms, length: MemoryLayout<Transforms>.stride, index: 1)
        encoder.setVertexBytes(&side, length: MemoryLayout<Float>.size, index: 2)
        encoder.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4)

        encoder.setDepthStencilState(depth)
        if placement.productID == "island" {
            island.draw(land: mesh, on: encoder)
        } else {
            encoder.setRenderPipelineState(finish)
            mesh.draw(on: encoder)
        }
    }

    private struct Island {
        let boat: FormaMesh
        let water: FormaMesh
        let glass: FormaMesh
        let landPipeline: MTLRenderPipelineState
        let boatPipeline: MTLRenderPipelineState
        let waterPipeline: MTLRenderPipelineState
        let glassPipeline: MTLRenderPipelineState
        let readOnlyDepth: MTLDepthStencilState
        private let start = CACurrentMediaTime()

        private func boatPose(at seconds: Float) -> simd_float4x4 {
            // IslandScene's 30 fps Blender drivers, converted from Z-up to Y-up.
            let f = seconds * 30
            let bob = 0.018 * sin(f * 0.071) + 0.007 * sin(f * 0.19 + 1.3)
            let roll = 0.03 + 0.035 * sin(f * 0.055 + 0.7)
            let pitch = 0.02 * sin(f * 0.083 + 2.1)
            let yaw = -0.20943952 + 0.03 * sin(f * 0.021)
            let rotation = simd_quatf(angle: yaw, axis: [0, 1, 0])
                * simd_quatf(angle: -pitch, axis: [0, 0, 1])
                * simd_quatf(angle: roll, axis: [1, 0, 0])
            var pose = simd_float4x4(rotation)
            pose.columns.3 = SIMD4(3.25, -0.16 + bob, 0.45, 1)
            return pose
        }

        func draw(land: FormaMesh, on encoder: MTLRenderCommandEncoder) {
            var seconds = Float(CACurrentMediaTime() - start)
            var identity = matrix_identity_float4x4
            var pose = boatPose(at: seconds)
            // FRM1 triangles wind counterclockwise from outside, including the tank walls.
            encoder.setFrontFacing(.counterClockwise)
            encoder.setCullMode(.back)
            encoder.setFragmentBytes(&seconds, length: MemoryLayout<Float>.size, index: 2)
            encoder.setVertexBytes(&seconds, length: MemoryLayout<Float>.size, index: 2)
            encoder.setVertexBytes(&identity, length: MemoryLayout<simd_float4x4>.stride, index: 3)
            encoder.setRenderPipelineState(landPipeline)
            land.draw(on: encoder)
            encoder.setVertexBytes(&pose, length: MemoryLayout<simd_float4x4>.stride, index: 3)
            encoder.setRenderPipelineState(boatPipeline)
            boat.draw(on: encoder)

            encoder.setDepthStencilState(readOnlyDepth)
            encoder.setRenderPipelineState(waterPipeline)
            water.draw(on: encoder)
            encoder.setRenderPipelineState(glassPipeline)
            glass.draw(on: encoder)
            encoder.setCullMode(.none) // The camera fade is a full-screen triangle.
        }
    }
}
