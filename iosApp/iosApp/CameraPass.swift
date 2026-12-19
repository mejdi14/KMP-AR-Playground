import CoreVideo
import Metal

/// Skip a draw when the GPU is busy. Never queue a backlog of camera images.
final class CameraFrameQueue {
    private let slots = DispatchSemaphore(value: 2)

    func submit(_ encode: () -> MTLCommandBuffer?) {
        guard slots.wait(timeout: .now()) == .success else { return }
        guard let commands = encode() else {
            slots.signal()
            return
        }
        commands.addCompletedHandler { [slots] _ in slots.signal() }
        commands.commit()
    }
}

/// Shared by the live renderer and offscreen tests.
final class CameraPass {
    static let colorFormat = MTLPixelFormat.bgra8Unorm
    static let depthFormat = MTLPixelFormat.depth32Float

    private let pipeline: MTLRenderPipelineState
    private let cache: CVMetalTextureCache

    enum Failure: Error { case textureCache, format, plane }

    init(device: MTLDevice, library: MTLLibrary) throws {
        var cache: CVMetalTextureCache?
        guard CVMetalTextureCacheCreate(nil, nil, device, nil, &cache) == kCVReturnSuccess,
              let cache else { throw Failure.textureCache }
        self.cache = cache

        let descriptor = MTLRenderPipelineDescriptor()
        descriptor.label = "Camera image"
        descriptor.vertexFunction = library.makeFunction(name: "cameraVertex")
        descriptor.fragmentFunction = library.makeFunction(name: "cameraFragment")
        descriptor.colorAttachments[0].pixelFormat = Self.colorFormat
        descriptor.depthAttachmentPixelFormat = Self.depthFormat
        pipeline = try device.makeRenderPipelineState(descriptor: descriptor)
    }

    func encode(image: CVPixelBuffer, camera: CameraSnapshot,
                commands: MTLCommandBuffer, encoder: MTLRenderCommandEncoder,
                composite: MTLRenderPipelineState? = nil, scan: [Float]? = nil) throws {
        guard CVPixelBufferGetPixelFormatType(image) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
              CVPixelBufferGetPlaneCount(image) == 2 else { throw Failure.format }

        let luma = try plane(image, 0, .r8Unorm)
        let chroma = try plane(image, 1, .rg8Unorm)
        commands.addCompletedHandler { _ in
            // The Core Video wrappers must survive GPU execution.
            withExtendedLifetime((luma, chroma)) {}
        }

        var transform = camera.displayToImage
        encoder.setRenderPipelineState(composite ?? pipeline)
        encoder.setVertexBytes(&transform, length: MemoryLayout.size(ofValue: transform), index: 0)
        if let scan, scan.count == 60 {
            encoder.setFragmentBytes(scan, length: scan.count * MemoryLayout<Float>.stride, index: 3)
        } else {
            var inactive = SIMD4<Float>.zero
            encoder.setFragmentBytes(&inactive, length: MemoryLayout.size(ofValue: inactive), index: 3)
        }
        encoder.setFragmentTexture(luma.texture, index: 0)
        encoder.setFragmentTexture(chroma.texture, index: 1)
        encoder.drawPrimitives(type: .triangle, vertexStart: 0, vertexCount: 3)
    }

    private func plane(_ image: CVPixelBuffer, _ index: Int, _ format: MTLPixelFormat)
        throws -> (wrapper: CVMetalTexture, texture: MTLTexture) {
        var wrapper: CVMetalTexture?
        let status = CVMetalTextureCacheCreateTextureFromImage(
            nil, cache, image, nil, format,
            CVPixelBufferGetWidthOfPlane(image, index),
            CVPixelBufferGetHeightOfPlane(image, index), index, &wrapper
        )
        guard status == kCVReturnSuccess, let wrapper,
              let texture = CVMetalTextureGetTexture(wrapper) else { throw Failure.plane }
        return (wrapper, texture)
    }
}
