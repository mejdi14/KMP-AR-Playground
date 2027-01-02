import Metal
import simd

/// A textured figure in daylight, drawn into the same HDR layer as the sphere. Loading takes a moment,
/// so create it away from the render loop. Each figure retains its own pose-dependent shadow maps.
final class FigurePass {
    static var bundled: URL { Bundle.main.bundleURL.appendingPathComponent("Unit01.bin") }

    private let pipeline: MTLRenderPipelineState
    private let mixedPipeline: MTLRenderPipelineState
    private let depth: MTLDepthStencilState
    let shadows: ShadowPass
    let caster: ShadowCaster
    private let vertices: MTLBuffer
    private let indices: MTLBuffer?
    private let parts: [ShinjiMesh.Part]
    private let indexCount: Int
    private let textures: [MTLTexture]

    /// Unit-01 uses the packed rig. Shinji uses the bundled USDZ directly.
    init(device: MTLDevice, library: MTLLibrary, contentsOf url: URL = FigurePass.bundled) throws {
        let descriptor = MTLRenderPipelineDescriptor()
        descriptor.label = "Anchored figure"
        let isStatic = url.pathExtension == "usdz"
        descriptor.vertexFunction = library.makeFunction(name: isStatic ? "shinjiVertex" : "figureVertex")
        descriptor.fragmentFunction = library.makeFunction(name: "figureFragment")
        descriptor.colorAttachments[0].pixelFormat = .rgba16Float
        descriptor.depthAttachmentPixelFormat = CameraPass.depthFormat
        descriptor.rasterSampleCount = 4
        pipeline = try device.makeRenderPipelineState(descriptor: descriptor)
        // Figures draw first. Only the sphere writes the second, emissive target.
        descriptor.colorAttachments[1].pixelFormat = .rgba16Float
        descriptor.colorAttachments[1].writeMask = []
        mixedPipeline = try device.makeRenderPipelineState(descriptor: descriptor)
        shadows = try ShadowPass(device: device, library: library)
        let nearest = MTLDepthStencilDescriptor()
        nearest.depthCompareFunction = .less
        nearest.isDepthWriteEnabled = true

        guard let depth = device.makeDepthStencilState(descriptor: nearest) else { throw SpherePass.Failure.resources }
        self.depth = depth
        if isStatic {
            let mesh = try ShinjiMesh(device: device, url: url)
            vertices = mesh.vertices
            textures = mesh.textures
            parts = mesh.parts
            let points = mesh.vertices.contents()
            caster = try ShadowCaster(device: device, corners: mesh.parts.reduce(0) { $0 + $1.count }, corner: { $0 }) {
                (points.loadUnaligned(fromByteOffset: $0 * 48, as: ShadowCaster.Point.self).position, 0)
            }
            indices = nil
            indexCount = 0
            return
        }
        parts = []
        let data = try Data(contentsOf: url, options: .mappedIfSafe)
        guard data.count > 16, data.prefix(4) == Data("FIG2".utf8) else { throw SpherePass.Failure.resources }
        let (points, count) = data.withUnsafeBytes {
            (Int($0.loadUnaligned(fromByteOffset: 4, as: UInt32.self)), Int($0.loadUnaligned(fromByteOffset: 8, as: UInt32.self)))
        }
        let start = 16 + points * 52, end = start + count * 2
        // Every ASTC 4x4 block takes 16 bytes.
        let chains: [(MTLPixelFormat, Int, Int)] = [(.astc_4x4_srgb, 2048, 12), (.astc_4x4_ldr, 2048, 12), (.astc_4x4_ldr, 1024, 11)]
        func bytes(_ size: Int, _ level: Int) -> (row: Int, all: Int) {
            let blocks = (max(1, size >> level) + 3) / 4
            return (blocks * 16, blocks * blocks * 16)
        }
        let blocks = chains.reduce(0) { sum, chain in sum + (0..<chain.2).reduce(0) { $0 + bytes(chain.1, $1).all } }
        guard (3...65535).contains(points), count > 0, count % 3 == 0, data.count == (end + 15) / 16 * 16 + blocks
        else { throw SpherePass.Failure.resources }
        indexCount = count
        var offset = (end + 15) / 16 * 16
        (vertices, indices, textures) = try data.withUnsafeBytes { raw in
            let base = raw.baseAddress!
            guard UnsafeRawBufferPointer(rebasing: raw[start..<end]).bindMemory(to: UInt16.self).allSatisfy({ Int($0) < points }),
                  let vertices = device.makeBuffer(bytes: base + 16, length: points * 52),
                  let indices = device.makeBuffer(bytes: base + start, length: count * 2) else { throw SpherePass.Failure.resources }
            let textures = try chains.map { format, size, levels -> MTLTexture in
                let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: format, width: size, height: size, mipmapped: true)
                d.usage = .shaderRead
                guard let texture = device.makeTexture(descriptor: d) else { throw SpherePass.Failure.resources }
                for level in 0..<levels {
                    let side = max(1, size >> level), length = bytes(size, level)
                    texture.replace(region: MTLRegionMake2D(0, 0, side, side), mipmapLevel: level,
                                    withBytes: base + offset, bytesPerRow: length.row)
                    offset += length.all
                }
                return texture
            }
            return (vertices, indices, textures)
        }
        caster = try data.withUnsafeBytes { raw in
            try ShadowCaster(device: device, corners: count,
                             corner: { Int(raw.loadUnaligned(fromByteOffset: start + $0 * 2, as: UInt16.self)) }) {
                (raw.loadUnaligned(fromByteOffset: 16 + $0 * 52, as: ShadowCaster.Point.self).position,
                 raw.loadUnaligned(fromByteOffset: 16 + $0 * 52 + 48, as: UInt32.self))
            }
        }
    }

    /// Unit-01 bends. Shinji always sits.
    func bones(seated: Float) -> [simd_float4x4] {
        indices == nil ? [matrix_identity_float4x4] : FigureRig.bones(seated: seated)
    }

    /// Rests on the site's ground line. All models in the scene share the encoder's depth buffer.
    func encode(_ site: SphereInstance, seated: Float, camera: CameraSnapshot, light: SceneLight, mask: MTLTexture?,
                shade: ShadowStrength, texel: SIMD2<Float>, mixed: Bool, encoder: MTLRenderCommandEncoder) {
        let ground = SphereMesh.defaultCut - SphereMesh.baseHeight
        let model = site.model * simd_float4x4(SIMD4(2, 0, 0, 0), SIMD4(0, 2, 0, 0), SIMD4(0, 0, 2, 0), SIMD4(0, ground, 0, 1))
        let view = camera.view * model
        let eye = view.inverse.columns.3
        let away = simd_length(SIMD3(view.columns.3.x, view.columns.3.y, view.columns.3.z))
        // Fitted to how the darkest tones of recorded streets fade with distance.
        let haze = 1 - exp(-0.00005 * away)
        let sun = site.axes.transpose * site.sun
        let lights = ShadowPass.depthTransforms(sun)
        var uniforms = (camera.projection * view, SIMD4(eye.x, eye.y, eye.z, haze),
                        SIMD4(texel.x, texel.y, 0, 0),
                        SIMD4(sun, 0), lights[0], lights[1], SIMD4<Float>(shade.sun, shade.sky, 0, 0),
                        SIMD4(light.sky, 0), SIMD4(light.ground, 0), SIMD4(light.sun, 0), SIMD4(light.air, 0), SIMD4(light.glare, 0))
        var hasMask: UInt32 = mask == nil ? 0 : 1
        encoder.setRenderPipelineState(mixed ? mixedPipeline : pipeline)
        encoder.setDepthStencilState(self.depth)
        encoder.setFrontFacing(.counterClockwise)
        encoder.setVertexBuffer(vertices, offset: 0, index: 0)
        encoder.setVertexBytes(&uniforms, length: MemoryLayout.size(ofValue: uniforms), index: 1)
        encoder.setFragmentBytes(&uniforms, length: MemoryLayout.size(ofValue: uniforms), index: 0)
        encoder.setFragmentBytes(&hasMask, length: 4, index: 1)
        for (i, texture) in textures.enumerated() { encoder.setFragmentTexture(texture, index: i) }
        encoder.setFragmentTexture(mask ?? textures[0], index: 5)
        encoder.setFragmentTexture(shadows.depths, index: 6)
        if let indices {
            let bones = bones(seated: seated)
            encoder.setVertexBytes(bones, length: bones.count * MemoryLayout<simd_float4x4>.stride, index: 2)
            var finish = SIMD4<Float>(0, 0, 0, -2) // packed roughness and metalness
            encoder.setFragmentBytes(&finish, length: 16, index: 2)
            var metallic: Float = 0
            encoder.setFragmentBytes(&metallic, length: 4, index: 3)
            encoder.drawIndexedPrimitives(type: .triangle, indexCount: indexCount, indexType: .uint16,
                                          indexBuffer: indices, indexBufferOffset: 0)
        } else {
            for part in parts {
                var finish = part.finish
                encoder.setFragmentBytes(&finish, length: 16, index: 2)
                var metallic = part.metallic
                encoder.setFragmentBytes(&metallic, length: 4, index: 3)
                encoder.drawPrimitives(type: .triangle, vertexStart: part.start, vertexCount: part.count)
            }
        }
    }
}
