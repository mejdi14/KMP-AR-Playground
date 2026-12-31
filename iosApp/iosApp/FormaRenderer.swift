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

    static func load(_ product: FormaProduct, on device: MTLDevice) throws -> FormaMesh {
        guard let url = FormaAssets.url(product.id, extension: "mesh"),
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
        enum Blend { case opaque, shadow, fade }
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
            case .shadow:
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
        shadow = try pipeline("formaShadow", "formaContact", blend: .shadow)
        finish = try pipeline("formaModel", "formaFinish", layout: FormaMesh.layout)
        meshes = try Dictionary(uniqueKeysWithValues: FormaCatalog.shared.products.map {
            ($0.id, try FormaMesh.load($0, on: device))
        })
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

        encoder.setRenderPipelineState(finish)
        encoder.setDepthStencilState(depth)
        encoder.setVertexBuffer(mesh.vertices, offset: 0, index: 0)
        encoder.drawIndexedPrimitives(type: .triangle, indexCount: mesh.count, indexType: .uint16,
                                      indexBuffer: mesh.indices, indexBufferOffset: 0)
    }
}
