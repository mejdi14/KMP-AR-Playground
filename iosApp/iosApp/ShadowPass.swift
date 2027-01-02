import Foundation
import Metal
import simd

/// How much light the placed object takes away. Every strength is here. OpticalPass scales the two
/// ground shadows by daylight, so nothing is darkened at night.
struct ShadowStrength {
    /// Where the object keeps the sky off the ground: at its feet and between its legs.
    /// 0 is none, 1 is what an even gray sky would leave. More makes the feet stand firmer.
    var contact: Float = 1.5
    /// The share of light lost in front of the sun. Low, because the light mostly comes from the clouds.
    var cast: Float = 0.42
    /// The share a figure can keep from itself, of the sun and of the sky.
    var sun: Float = 0.85
    var sky: Float = 0.55
}

/// The object's surface as bare positions, in standing heights (a sphere's diameter) above its ground line.
struct ShadowCaster {
    /// The first 12 bytes of every vertex format in use.
    struct Point {
        let x, y, z: Float
        var position: SIMD3<Float> { [x, y, z] }
    }

    fileprivate let points: MTLBuffer
    fileprivate let indices: MTLBuffer
    fileprivate let count: Int

    /// Merges points that share a small cell and the same bones, then drops the triangles that collapse.
    /// The layout matches ShadowPoint in Camera.metal.
    init(device: MTLDevice, corners: Int, corner: (Int) -> Int, point: (Int) -> (SIMD3<Float>, UInt32)) throws {
        struct Cell: Hashable { let at: SIMD3<Int16>, bones: UInt32 }
        let size: Float = 1 / 110
        var known = [Cell: UInt32](), sums = [SIMD4<Float>](), bones = [UInt32](), merged = [Int: UInt32]()
        func place(_ i: Int) -> UInt32 {
            if let index = merged[i] { return index }
            let (at, bone) = point(i)
            let cell = Cell(at: SIMD3<Int16>((at / size).rounded(.down)), bones: bone & 0xffff)
            let index = known[cell] ?? UInt32(sums.count)
            if index == sums.count { known[cell] = index; sums.append(.zero); bones.append(bone) }
            sums[Int(index)] += SIMD4(at, 1)
            merged[i] = index
            return index
        }
        var triangles = [UInt32]()
        for i in stride(from: 0, to: corners, by: 3) {
            let a = place(corner(i)), b = place(corner(i + 1)), c = place(corner(i + 2))
            if a != b, b != c, c != a { triangles += [a, b, c] }
        }
        let packed = zip(sums, bones).map { sum, bone -> SIMD4<Float> in
            let p = sum / sum.w
            return [p.x, p.y, p.z, Float(bitPattern: bone)]
        }
        guard !triangles.isEmpty, let points = device.makeBuffer(bytes: packed, length: packed.count * 16),
              let indices = device.makeBuffer(bytes: triangles, length: triangles.count * 4)
        else { throw SpherePass.Failure.resources }
        self.points = points
        self.indices = indices
        count = triangles.count
    }

    init(device: MTLDevice, sphere mesh: SphereMesh) throws {
        let ground = SphereMesh.defaultCut - SphereMesh.baseHeight
        try self.init(device: device, corners: mesh.indices.count, corner: { Int(mesh.indices[$0]) }) { i in
            let p = mesh.points[i]
            return (SIMD3(p.x, p.y - ground, p.z) / 2, 0)
        }
    }
}

/// Draws the object's shadow once and keeps it until the pose or the turn changes.
/// Nothing here depends on the camera, so the shadow cannot shimmer or slide.
final class ShadowPass {
    /// Seen from above and centered under the object. Red is hidden sky, green is hidden sun.
    let ground: MTLTexture
    /// Depth from the sun, then from straight above, for a figure's own shading.
    let depths: MTLTexture
    /// Half the width of the ground map, in standing heights.
    static let reach: Float = 1.25
    private static let skyRays = 40, sunRays = 40

    private let flatten: MTLRenderPipelineState
    private let deepen: MTLRenderPipelineState
    private let nearest: MTLDepthStencilState
    private let flatDepth: MTLTexture
    private var drawn: Pose?

    private struct Pose: Equatable {
        let points: ObjectIdentifier
        let seated: Float
        let sun: SIMD3<Float>
    }

    init(device: MTLDevice, library: MTLLibrary) throws {
        let descriptor = MTLRenderPipelineDescriptor()
        descriptor.label = "Shadow on the ground"
        descriptor.vertexFunction = library.makeFunction(name: "groundShadowVertex")
        descriptor.fragmentFunction = library.makeFunction(name: "groundShadowFragment")
        descriptor.inputPrimitiveTopology = .triangle
        descriptor.depthAttachmentPixelFormat = .depth32Float
        let color = descriptor.colorAttachments[0]!
        color.pixelFormat = .rg16Float
        color.isBlendingEnabled = true
        color.destinationRGBBlendFactor = .one
        flatten = try device.makeRenderPipelineState(descriptor: descriptor)
        descriptor.label = "Shadow on the figure"
        descriptor.vertexFunction = library.makeFunction(name: "shadowDepthVertex")
        descriptor.fragmentFunction = nil
        color.isBlendingEnabled = false
        color.pixelFormat = .invalid
        deepen = try device.makeRenderPipelineState(descriptor: descriptor)
        let less = MTLDepthStencilDescriptor()
        less.depthCompareFunction = .less
        less.isDepthWriteEnabled = true

        func texture(_ format: MTLPixelFormat, _ size: Int, _ usage: MTLTextureUsage, slices: Int = 1, mipmapped: Bool = false,
                     memoryless: Bool = false) throws -> MTLTexture {
            let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: format, width: size, height: size, mipmapped: mipmapped)
            if slices > 1 { d.textureType = .type2DArray; d.arrayLength = slices }
            d.usage = usage
            d.storageMode = .private
            #if !targetEnvironment(simulator)
            if memoryless { d.storageMode = .memoryless }
            #endif
            guard let texture = device.makeTexture(descriptor: d) else { throw SpherePass.Failure.resources }
            return texture
        }
        ground = try texture(.rg16Float, 512, [.renderTarget, .shaderRead], mipmapped: true)
        flatDepth = try texture(.depth32Float, 512, .renderTarget, memoryless: true)
        depths = try texture(.depth32Float, 512, [.renderTarget, .shaderRead], slices: 2)
        guard let nearest = device.makeDepthStencilState(descriptor: less) else { throw SpherePass.Failure.resources }
        self.nearest = nearest
    }

    /// Call when a command buffer with fresh shadows never reached the GPU.
    func reset() { drawn = nil }

    /// Horizontal shift per unit of height, then how much hidden sky and hidden sun this ray stands for.
    private static func rays(_ sun: SIMD3<Float>) -> [SIMD4<Float>] {
        let golden: Float = 2.39996323
        var rays = [SIMD4<Float>]()
        // An overcast sky is three times brighter overhead than at the horizon.
        for i in 0..<skyRays {
            let across = sqrt((Float(i) + 0.5) / Float(skyRays)), up = sqrt(1 - across * across), angle = Float(i) * golden
            rays.append([-cos(angle) * across / up, -sin(angle) * across / up, 1 + 2 * up, 0])
        }
        let total = rays.reduce(0) { $0 + $1.z }
        for i in rays.indices { rays[i].z /= total }
        // Clouds spread the sun over a wide disk. The edge softens with the height of what casts it.
        let side = simd_normalize(simd_cross(sun, [0, 1, 0.01])), other = simd_cross(sun, side)
        for i in 0..<sunRays {
            let across = 0.24 * sqrt((Float(i) + 0.5) / Float(sunRays)), angle = Float(i) * golden
            let d = sun + across * (cos(angle) * side + sin(angle) * other)
            rays.append([-d.x / d.y, -d.z / d.y, 0, 1 / Float(sunRays)])
        }
        return rays
    }

    /// From standing heights to texture coordinates and depth, for the sun and for straight above.
    static func depthTransforms(_ sun: SIMD3<Float>) -> [simd_float4x4] {
        [sun, [0, 1, 0]].map { toward in
            let side = simd_normalize(simd_cross(toward, [0, 0.01, 1])), up = simd_cross(side, toward)
            let half: Float = 0.85, center = SIMD3<Float>(0, 0.5, 0)
            let rows = [side / (2 * half), -up / (2 * half), -toward / (2 * half)]
            let rotation = simd_float3x3(rows: rows)
            let offset = SIMD3<Float>(repeating: 0.5) - rotation * center
            let (x, y, z) = rotation.columns
            return simd_float4x4(SIMD4(x, 0), SIMD4(y, 0), SIMD4(z, 0), SIMD4(offset, 1))
        }
    }

    /// `sun` is in the object's own axes.
    func draw(_ caster: ShadowCaster, bones: [simd_float4x4], seated: Float, sun: SIMD3<Float>, shadesItself: Bool,
              commands: MTLCommandBuffer) throws {
        let pose = Pose(points: ObjectIdentifier(caster.points), seated: seated, sun: sun)
        guard pose != drawn else { return }
        func render(_ target: MTLRenderPassDescriptor, _ pipeline: MTLRenderPipelineState, copies: Int = 1,
                    _ setup: (MTLRenderCommandEncoder) -> Void) throws {
            guard let encoder = commands.makeRenderCommandEncoder(descriptor: target) else { throw SpherePass.Failure.resources }
            encoder.setRenderPipelineState(pipeline)
            encoder.setDepthStencilState(nearest)
            encoder.setVertexBuffer(caster.points, offset: 0, index: 0)
            encoder.setVertexBytes(bones, length: bones.count * MemoryLayout<simd_float4x4>.stride, index: 2)
            setup(encoder)
            encoder.drawIndexedPrimitives(type: .triangle, indexCount: caster.count, indexType: .uint32,
                                          indexBuffer: caster.indices, indexBufferOffset: 0, instanceCount: copies)
            encoder.endEncoding()
        }
        // Every ray flattens the whole object once. Later copies lie nearer, so each adds itself only once.
        let rays = Self.rays(sun)
        let flat = MTLRenderPassDescriptor()
        flat.colorAttachments[0].texture = ground
        flat.colorAttachments[0].loadAction = .clear
        flat.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 0)
        flat.colorAttachments[0].storeAction = .store
        flat.depthAttachment.texture = flatDepth
        flat.depthAttachment.loadAction = .clear
        flat.depthAttachment.clearDepth = 1
        flat.depthAttachment.storeAction = .dontCare
        try render(flat, flatten, copies: rays.count) {
            var shape = SIMD2(1 / Self.reach, 1 / Float(rays.count + 1))
            $0.setVertexBytes(rays, length: rays.count * 16, index: 1)
            $0.setVertexBytes(&shape, length: 8, index: 3)
        }
        guard let blit = commands.makeBlitCommandEncoder() else { throw SpherePass.Failure.resources }
        blit.generateMipmaps(for: ground)
        blit.endEncoding()
        if shadesItself {
            for (slice, transform) in Self.depthTransforms(sun).enumerated() {
                var transform = transform
                let target = MTLRenderPassDescriptor()
                target.depthAttachment.texture = depths
                target.depthAttachment.slice = slice
                target.depthAttachment.loadAction = .clear
                target.depthAttachment.clearDepth = 1
                target.depthAttachment.storeAction = .store
                try render(target, deepen) { $0.setVertexBytes(&transform, length: 64, index: 1) }
            }
        }
        drawn = pose
        // The GPU refuses work in the background. Draw again then.
        commands.addCompletedHandler { [weak self] buffer in
            guard buffer.status != .completed else { return }
            DispatchQueue.main.async { self?.reset() }
        }
    }

    /// Takes a fragment's NDC straight to the ground map, from -1 to 1. Zero hides the shadow.
    static func groundTransform(_ sphere: SphereInstance, camera: CameraSnapshot) -> simd_float3x3 {
        let model = (camera.projection * camera.view * sphere.model).columns
        func xyw(_ p: SIMD4<Float>) -> SIMD3<Float> { [p.x, p.y, p.w] }
        let foot = model.3 + model.1 * (SphereMesh.defaultCut - SphereMesh.baseHeight)
        // The model counts in radii, the map in diameters.
        let plane = simd_float3x3(xyw(model.0) * 2 * reach, xyw(model.2) * 2 * reach, xyw(foot))
        guard abs(plane.determinant) > 1e-5 else { return simd_float3x3(diagonal: .zero) }
        return plane.inverse
    }
}
