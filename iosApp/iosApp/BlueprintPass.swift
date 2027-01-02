import Metal

/// One frame of the scan's drawing. The shared scan writes panels, then lines, twelve floats each.
struct BlueprintDrawing {
    let panels: Int
    let lines: Int
    let write: (UnsafeMutableRawPointer) -> Void
}

/// Draws over the finished camera image, inside its render pass.
final class BlueprintPass {
    private static let stride = 12 * MemoryLayout<Float>.stride

    private let panel: MTLRenderPipelineState
    private let line: MTLRenderPipelineState
    private let overlay: MTLDepthStencilState
    private let unmasked: MTLTexture
    /// One more than CameraFrameQueue has slots, so the GPU never reads what is being written.
    private var buffers = [MTLBuffer?](repeating: nil, count: 3)
    private var next = 0

    init(device: MTLDevice, library: MTLLibrary) throws {
        let one = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .r8Unorm, width: 1, height: 1, mipmapped: false)
        guard let overlay = device.makeDepthStencilState(descriptor: MTLDepthStencilDescriptor()),
              let unmasked = device.makeTexture(descriptor: one) else { throw SpherePass.Failure.resources }
        self.overlay = overlay
        self.unmasked = unmasked
        let d = MTLRenderPipelineDescriptor()
        d.label = "Blueprint scan"
        d.vertexFunction = library.makeFunction(name: "blueprintPanel")
        d.fragmentFunction = library.makeFunction(name: "blueprintFragment")
        d.depthAttachmentPixelFormat = CameraPass.depthFormat
        let color = d.colorAttachments[0]!
        color.pixelFormat = CameraPass.colorFormat
        color.isBlendingEnabled = true
        color.sourceRGBBlendFactor = .one
        color.destinationRGBBlendFactor = .oneMinusSourceAlpha
        color.sourceAlphaBlendFactor = .one
        color.destinationAlphaBlendFactor = .oneMinusSourceAlpha
        panel = try device.makeRenderPipelineState(descriptor: d)
        d.vertexFunction = library.makeFunction(name: "blueprintLine")
        line = try device.makeRenderPipelineState(descriptor: d)
    }

    func encode(_ drawing: BlueprintDrawing, camera: CameraSnapshot, encoder: MTLRenderCommandEncoder,
                mask: MTLTexture?) throws {
        let count = drawing.panels + drawing.lines
        guard count > 0 else { return }
        next = (next + 1) % buffers.count
        let length = count * Self.stride
        if buffers[next] == nil || buffers[next]!.length < length {
            buffers[next] = encoder.device.makeBuffer(length: length * 3 / 2, options: .storageModeShared)
        }
        guard let buffer = buffers[next] else { throw SpherePass.Failure.resources }
        drawing.write(buffer.contents())
        var size = SIMD2(Float(camera.viewport.width), Float(camera.viewport.height))
        var masked: UInt32 = mask == nil ? 0 : 1
        encoder.setDepthStencilState(overlay)
        encoder.setCullMode(.none)
        encoder.setVertexBytes(&size, length: MemoryLayout.size(ofValue: size), index: 1)
        encoder.setVertexBytes(&masked, length: 4, index: 2)
        encoder.setVertexTexture(mask ?? unmasked, index: 0)
        encoder.setFragmentBytes(&masked, length: 4, index: 0)
        encoder.setFragmentTexture(mask ?? unmasked, index: 0)
        // Both records have a 48-byte stride. Start the line instances after the panels
        // without moving the constant buffer off its required 256-byte alignment.
        encoder.setVertexBuffer(buffer, offset: 0, index: 0)
        for (pipeline, first, count) in [(panel, 0, drawing.panels), (line, drawing.panels, drawing.lines)]
        where count > 0 {
            encoder.setRenderPipelineState(pipeline)
            encoder.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4,
                                   instanceCount: count, baseInstance: first)
        }
    }
}
