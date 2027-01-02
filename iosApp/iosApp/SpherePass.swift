import MetalKit
import SharedLogic
import simd

struct SphereInstance: Equatable {
    let center: SIMD3<Float>
    let radius: Float
    /// Local +Z faces the original viewer before the user turns the model.
    private let originalFront: SIMD3<Float>
    let front: SIMD3<Float>
    /// Unit vector toward the sun, in the world. Turning the model leaves it alone.
    let sun: SIMD3<Float>

    /// Turn is in radians around the vertical, counterclockwise from above. Zero faces the viewer.
    /// Without a sun, one stands over the left shoulder of a viewer at the origin.
    init(center: SIMD3<Float>, radius: Float, origin: SIMD3<Float>, turn: Float = 0, sun: SIMD3<Float>? = nil) {
        self.center = center
        self.radius = radius
        let horizontal = SIMD3(origin.x - center.x, 0, origin.z - center.z)
        let facing = simd_length_squared(horizontal) > 1e-8 ? simd_normalize(horizontal) : [0, 0, 1]
        originalFront = facing
        front = turn == 0 ? facing : simd_quatf(angle: turn, axis: [0, 1, 0]).act(facing)
        self.sun = sun ?? Self.axes(facing) * simd_normalize([-0.45, 0.75, 0.55])
    }

    private static func axes(_ front: SIMD3<Float>) -> simd_float3x3 {
        simd_float3x3([front.z, 0, -front.x], [0, 1, 0], front)
    }

    /// Rotation from the model to the world.
    var axes: simd_float3x3 { Self.axes(front) }

    /// Surveyed walls and the ground stay in the original placement's frame.
    var streetAxes: simd_float3x3 { Self.axes(originalFront) }

    var model: simd_float4x4 {
        let (right, up, front) = (axes * radius).columns
        return simd_float4x4(SIMD4(right, 0), SIMD4(up, 0), SIMD4(front, 0), SIMD4(center, 1))
    }

    func clipTransform(camera: CameraSnapshot) -> simd_float4x4 {
        camera.projection * camera.view * model
    }
}

/// A lathed profile in radius units. Wrap indices at the meridian and collapse the
/// two fans to single points. Duplicate the cut ring only to split the materials.
struct SphereMesh {
    static let defaultCut = SphereProfile.shared.CUT
    static let baseHeight = SphereProfile.shared.BASE_HEIGHT
    let cut: Float
    private(set) var points = [SIMD4<Float>]()
    private(set) var indices = [UInt16]()

    static var bundled: URL? {
        guard SphereProfile.shared.USE_IMPORTED_MESH else { return nil }
        return Bundle.main.bundleURL.appendingPathComponent("MputtoSphere.bin")
    }

    // SPH1 matches SphereMesh.decode on Android. Apple targets are little endian.
    init(contentsOf url: URL) throws {
        let data = try Data(contentsOf: url)
        guard data.count >= 12, data.prefix(4) == Data("SPH1".utf8) else { throw SpherePass.Failure.resources }
        let vertices = data.withUnsafeBytes { Int($0.loadUnaligned(fromByteOffset: 4, as: UInt32.self)) }
        let count = data.withUnsafeBytes { Int($0.loadUnaligned(fromByteOffset: 8, as: UInt32.self)) }
        let offset = 12 + vertices * 16
        guard (3...65535).contains(vertices), count > 0, count % 3 == 0,
              data.count == offset + count * 2 else { throw SpherePass.Failure.resources }
        cut = Self.defaultCut
        points = Array(repeating: .zero, count: vertices)
        indices = Array(repeating: 0, count: count)
        _ = points.withUnsafeMutableBytes { data.copyBytes(to: $0, from: 12..<offset) }
        _ = indices.withUnsafeMutableBytes { data.copyBytes(to: $0, from: offset..<data.count) }
        guard points.allSatisfy({ $0.x.isFinite && $0.y.isFinite && $0.z.isFinite && $0.w.isFinite }),
              indices.allSatisfy({ Int($0) < vertices }) else { throw SpherePass.Failure.resources }
    }

    init(cut: Float) {
        self.cut = cut.isFinite ? min(-0.25, max(-0.8, cut)) : Self.defaultCut
        let columns = 160, rows = 56
        let meridians = (0..<columns).map { index -> SIMD2<Float> in
            let angle = 2 * Float.pi * Float(index) / Float(columns)
            return [sin(angle), cos(angle)]
        }
        let edge = sqrt(1 - self.cut * self.cut)
        points.reserveCapacity(columns * (rows + 7) + 2)
        indices.reserveCapacity(columns * (rows + 6) * 6)

        // Counterclockwise from outside, from the underside up to the crown.
        func ring(_ radius: Float, _ y: Float, base: Bool, start: Bool = false) {
            let first = points.count
            let belowIsFan = first == 1
            let below = first - (belowIsFan ? 1 : columns)
            if radius == 0 {
                points.append([0, y, 0, base ? 1 : 0])
            } else {
                for direction in meridians {
                    points.append([radius * direction.x, y, radius * direction.y, base ? 1 : 0])
                }
            }
            guard !start else { return }
            for i in 0..<columns {
                let j = (i + 1) % columns
                let a = UInt16(below + i), b = UInt16(below + j)
                let c = UInt16(first + i), d = UInt16(first + j)
                if !belowIsFan { indices += [a, b, radius == 0 ? UInt16(first) : c] }
                if radius != 0 { indices += [belowIsFan ? 0 : b, d, c] }
            }
        }

        let bottom = self.cut - Self.baseHeight
        ring(0, bottom, base: true, start: true)
        ring(edge + 0.020, bottom, base: true)
        ring(edge + 0.039, bottom + 0.014, base: true)
        ring(edge + 0.039, self.cut - 0.026, base: true)
        ring(edge + 0.054, self.cut - 0.020, base: true)
        ring(edge + 0.054, self.cut - 0.006, base: true)
        ring(edge + 0.048, self.cut, base: true)
        ring(edge, self.cut, base: true)
        ring(edge, self.cut, base: false, start: true)
        let latitude = asin(self.cut)
        for row in 1..<rows {
            let angle = latitude + (.pi / 2 - latitude) * Float(row) / Float(rows)
            ring(cos(angle), sin(angle), base: false)
        }
        ring(0, 1, base: false)
    }
}

/// Independent of tracking visibility. Zero emission still draws a solid building.
struct SphereDisplay {
    private static let blue = vector(DisplayPalette.companion.BLUE)
    private static func vector(_ color: DisplayPalette) -> SIMD3<Float> {
        [color.red, color.green, color.blue]
    }

    var palette = SphereDisplay.blue
    var emission: Float = 1
    var effectId: Float = 0
    var globeMap: String?
    var effectPhase: Float = 0
    var face = matrix_identity_float3x3
    var eyes = SIMD4<Float>.zero
    var layers = SIMD4<Float>.zero
    var motion = SIMD4<Float>.zero

    init(emission: Float = 1, palette: DisplayPalette? = nil) {
        if let palette { self.palette = Self.vector(palette) }
        self.emission = emission
    }

    init(character: CharacterAnimation) {
        emission = character.emission
        effectId = Float(character.style.effectId)
        globeMap = character.style.globeMap
        effectPhase = character.effectPhase
        palette = [character.red, character.green, character.blue]
        layers = [character.visor, character.streaks, character.forms, character.monochrome]
        motion = [character.spinRadians, character.driftSeconds, character.reducedMotion ? 1 : 0, character.yawVelocity]
        let yaw = simd_quatf(angle: character.yaw, axis: [0, 1, 0])
        let pitch = simd_quatf(angle: -character.pitch, axis: [1, 0, 0])
        let roll = simd_quatf(angle: character.roll, axis: [0, 0, 1])
        face = simd_float3x3(yaw * pitch * roll).transpose
        eyes = [character.leftOpen, character.rightOpen, character.arch, character.eyeOpacity]
    }
}

/// What showColor reads in Sphere.metal. Shared by the building and the small balls.
enum DisplayArtwork {
    /// Three evenly distributed, staggered layers. Index is also the stable shape and hue seed.
    /// The gold angle prevents stacks of centers at the poles. Generated once, never per frame.
    private static func formSeeds() -> [SIMD4<Float>] {
        var result = [SIMD4<Float>]()
        for (count, radius) in [(42, Float(0.344)), (36, 0.238), (18, 0.313)] {
            for i in 0..<count {
                let y = 1 - 2 * (Float(i) + 0.5) / Float(count)
                let angle = Float(result.count) * 2.39996323
                let r = sqrt(1 - y * y)
                result.append([r * sin(angle), y, r * cos(angle), radius])
            }
        }
        return result
    }

    static func seeds(device: MTLDevice) -> MTLBuffer? {
        let seeds = formSeeds()
        return device.makeBuffer(bytes: seeds, length: seeds.count * MemoryLayout<SIMD4<Float>>.stride)
    }

    /// Stands in for the globe map in artwork without one.
    static func blank(device: MTLDevice) -> MTLTexture? {
        device.makeTexture(descriptor: .texture2DDescriptor(
            pixelFormat: .rgba8Unorm, width: 1, height: 1, mipmapped: false
        ))
    }

    /// Decodes the file before it returns.
    static func globe(_ file: String, in directory: URL, loader: MTKTextureLoader) -> MTLTexture? {
        try? loader.newTexture(URL: directory.appendingPathComponent(file), options: [
            .SRGB: false, .generateMipmaps: true, .origin: MTKTextureLoader.Origin.topLeft
        ])
    }

    static func bind(_ display: SphereDisplay, encoder: MTLRenderCommandEncoder, viewer: SIMD4<Float>,
                     emission: Float, cut: Float, seeds: MTLBuffer, globe: MTLTexture) {
        var uniforms = (viewer, SIMD4(emission, cut, SphereMesh.baseHeight, display.effectId),
                        display.face, display.eyes, SIMD4(display.palette, display.effectPhase), display.layers, display.motion)
        encoder.setFragmentBytes(&uniforms, length: MemoryLayout.size(ofValue: uniforms), index: 0)
        encoder.setFragmentBuffer(seeds, offset: 0, index: 1)
        encoder.setFragmentTexture(globe, index: 4)
    }
}

final class SpherePass {
    private let pipeline: MTLRenderPipelineState
    private let masked: MTLRenderPipelineState
    /// Display alone, and in daylight.
    private let linear: [MTLRenderPipelineState]
    private let maskedLinear: [MTLRenderPipelineState]
    private let mixedLinear: [MTLRenderPipelineState]
    private let depthOnly: MTLRenderPipelineState
    private let depth: MTLDepthStencilState
    private let visibleSurface: MTLDepthStencilState
    private let vertices: MTLBuffer
    private let indices: MTLBuffer
    private let indexCount: Int
    private let seeds: MTLBuffer
    private let mapDirectory: URL
    private let loader: MTKTextureLoader
    private let untextured: MTLTexture
    private var globeMaps = [String: MTLTexture]()
    private let showPipeline: MTLRenderPipelineState?
    private var showMap: MTLTexture?

    // The Metal shader always declares this texture. Non-planet artwork binds one dummy texel.
    private func globe(_ file: String?) -> MTLTexture {
        guard let file else { return untextured }
        if let texture = globeMaps[file] { return texture }
        guard let texture = DisplayArtwork.globe(file, in: mapDirectory, loader: loader) else {
            assertionFailure("Could not load globe map \(file)")
            return untextured
        }
        globeMaps[file] = texture
        return texture
    }

    private let cut: Float

    enum Failure: Error { case resources }

    init(device: MTLDevice, library: MTLLibrary, meshURL: URL? = SphereMesh.bundled,
         mapDirectory: URL = Bundle.main.bundleURL) throws {
        self.mapDirectory = mapDirectory
        loader = MTKTextureLoader(device: device)
        guard let blank = DisplayArtwork.blank(device: device) else { throw Failure.resources }
        untextured = blank
        let show = MTLRenderPipelineDescriptor()
        show.label = "Full-power display artwork"
        show.vertexFunction = library.makeFunction(name: "showVertex")
        show.fragmentFunction = library.makeFunction(name: "showFragment")
        show.colorAttachments[0].pixelFormat = .rgba8Unorm
        if show.vertexFunction != nil, show.fragmentFunction != nil {
            showPipeline = try? device.makeRenderPipelineState(descriptor: show)
        } else {
            showPipeline = nil
        }
        let descriptor = MTLRenderPipelineDescriptor()
        descriptor.label = "Anchored display and plinth"
        descriptor.vertexFunction = library.makeFunction(name: "sphereVertex")
        descriptor.fragmentFunction = library.makeFunction(name: "sphereFragment")
        descriptor.colorAttachments[0].pixelFormat = CameraPass.colorFormat
        let color = descriptor.colorAttachments[0]!
        color.isBlendingEnabled = true
        color.sourceRGBBlendFactor = .sourceAlpha
        color.destinationRGBBlendFactor = .oneMinusSourceAlpha
        color.destinationAlphaBlendFactor = .oneMinusSourceAlpha
        descriptor.depthAttachmentPixelFormat = CameraPass.depthFormat
        pipeline = try device.makeRenderPipelineState(descriptor: descriptor)
        descriptor.fragmentFunction = library.makeFunction(name: "sphereMasked")
        masked = try device.makeRenderPipelineState(descriptor: descriptor)
        color.isBlendingEnabled = false
        color.pixelFormat = .rgba16Float
        func pair(_ name: String) throws -> [MTLRenderPipelineState] {
            try [false, true].map { day in
                var day = day
                let values = MTLFunctionConstantValues()
                values.setConstantValue(&day, type: .bool, index: 1)
                descriptor.fragmentFunction = try library.makeFunction(name: name, constantValues: values)
                return try device.makeRenderPipelineState(descriptor: descriptor)
            }
        }
        linear = try pair("sphereLinear")
        maskedLinear = try pair("sphereLinearMasked")
        descriptor.rasterSampleCount = 4
        descriptor.colorAttachments[1].pixelFormat = .rgba16Float
        mixedLinear = try pair("sphereMixed")
        descriptor.rasterSampleCount = 1
        descriptor.colorAttachments[1].pixelFormat = .invalid
        color.pixelFormat = CameraPass.colorFormat
        descriptor.fragmentFunction = nil
        color.writeMask = []
        depthOnly = try device.makeRenderPipelineState(descriptor: descriptor)
        let depthDescriptor = MTLDepthStencilDescriptor()
        depthDescriptor.depthCompareFunction = .less
        depthDescriptor.isDepthWriteEnabled = true
        let surfaceDescriptor = MTLDepthStencilDescriptor()
        surfaceDescriptor.depthCompareFunction = .equal

        let mesh = try meshURL.map { try SphereMesh(contentsOf: $0) } ?? SphereMesh(cut: SphereMesh.defaultCut)
        guard let seeds = DisplayArtwork.seeds(device: device),
              let depth = device.makeDepthStencilState(descriptor: depthDescriptor),
              let visibleSurface = device.makeDepthStencilState(descriptor: surfaceDescriptor),
              let vertices = device.makeBuffer(bytes: mesh.points, length: mesh.points.count * MemoryLayout<SIMD4<Float>>.stride),
              let indices = device.makeBuffer(bytes: mesh.indices, length: mesh.indices.count * MemoryLayout<UInt16>.stride)
        else { throw Failure.resources }
        self.depth = depth
        self.visibleSurface = visibleSurface
        self.seeds = seeds
        self.vertices = vertices
        self.indices = indices
        self.cut = mesh.cut
        indexCount = mesh.indices.count
    }

    private func bindDisplay(_ display: SphereDisplay, encoder: MTLRenderCommandEncoder,
                             viewer: SIMD4<Float>, emission: Float) {
        DisplayArtwork.bind(display, encoder: encoder, viewer: viewer, emission: emission, cut: cut,
                            seeds: seeds, globe: globe(display.globeMap))
    }

    /// Written and sampled on the same serial queue as the building. Only return a
    /// texture when this frame's art and all its filtered levels were encoded.
    func drawShow(_ display: SphereDisplay, commands: MTLCommandBuffer) -> MTLTexture? {
        guard let showPipeline else { return nil }
        if showMap == nil {
            let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .rgba8Unorm, width: 128,
                                                             height: 64, mipmapped: true)
            d.storageMode = .private
            d.usage = [.renderTarget, .shaderRead]
            showMap = commands.device.makeTexture(descriptor: d)
        }
        guard let showMap else { return nil }
        let target = MTLRenderPassDescriptor()
        target.colorAttachments[0].texture = showMap
        target.colorAttachments[0].loadAction = .dontCare
        target.colorAttachments[0].storeAction = .store
        guard let encoder = commands.makeRenderCommandEncoder(descriptor: target) else { return nil }
        encoder.setRenderPipelineState(showPipeline)
        bindDisplay(display, encoder: encoder, viewer: .zero, emission: 1)
        encoder.drawPrimitives(type: .triangle, vertexStart: 0, vertexCount: 3)
        encoder.endEncoding()
        guard let blit = commands.makeBlitCommandEncoder() else { return nil }
        blit.generateMipmaps(for: showMap)
        blit.endEncoding()
        return showMap
    }

    func encode(sphere: SphereInstance, camera: CameraSnapshot, encoder: MTLRenderCommandEncoder,
                visibility: Float = 1, display: SphereDisplay = SphereDisplay(), hdr: Bool = false,
                roof: MTLTexture? = nil, light: SceneLight = SceneLight(level: 0),
                mixed: Bool = false) {
        guard visibility > 0 else { return }
        let modelView = camera.view * sphere.model
        var clip = camera.projection * modelView
        let viewer = modelView.inverse.columns.3
        let distance = simd_length(SIMD3(viewer.x, viewer.y, viewer.z)) * sphere.radius
        let emission = display.emission.isFinite ? min(1, max(display.emission, 0)) : 0
        // Mild atmospheric extinction for an extended luminous surface.
        bindDisplay(display, encoder: encoder, viewer: SIMD4(viewer.x, viewer.y, viewer.z, min(visibility, 1)),
                    emission: emission * exp(-0.00012 * distance))
        let daytime = hdr && light.measured && light.day > 0
        // Always bound, because the shader declares it.
        var day = (SIMD4(light.sky, light.day), SIMD4(light.ground, 0), SIMD4(light.sun, 0),
                   SIMD4(sphere.axes.transpose * sphere.sun, light.display),
                   SIMD4(light.air, 1 - exp(-0.00005 * distance)), SIMD4(light.glare, 0))
        encoder.setFragmentBytes(&day, length: MemoryLayout.size(ofValue: day), index: 3)
        encoder.setDepthStencilState(depth)
        encoder.setFrontFacing(.counterClockwise)
        encoder.setCullMode(.back)
        encoder.setVertexBuffer(vertices, offset: 0, index: 0)
        encoder.setVertexBytes(&clip, length: MemoryLayout.size(ofValue: clip), index: 1)
        func draw() {
            encoder.drawIndexedPrimitives(type: .triangle, indexCount: indexCount, indexType: .uint16,
                                          indexBuffer: indices, indexBufferOffset: 0)
        }
        // During recovery, only blend the nearest surface where the lip and shell overlap.
        if (visibility < 1 || roof != nil) && !hdr {
            encoder.setRenderPipelineState(depthOnly)
            draw()
            encoder.setDepthStencilState(visibleSurface)
        }
        if mixed {
            var options = SIMD2<Float>(1 - exp(-0.00015 * distance), roof == nil ? 0 : 1)
            encoder.setFragmentBytes(&options, length: MemoryLayout.size(ofValue: options), index: 4)
            encoder.setFragmentTexture(roof ?? untextured, index: 5)
            encoder.setRenderPipelineState(mixedLinear[daytime ? 1 : 0])
        } else if let roof {
            encoder.setFragmentTexture(roof, index: 5)
            encoder.setRenderPipelineState(hdr ? maskedLinear[daytime ? 1 : 0] : masked)
        } else {
            encoder.setRenderPipelineState(hdr ? linear[daytime ? 1 : 0] : pipeline)
        }
        draw()
    }
}
