import Metal
import SharedLogic
import simd

struct SphereInstance: Equatable {
    let center: SIMD3<Float>
    let radius: Float
    /// Local +Z faces the original viewer. Gravity, not the current phone roll, sets +Y.
    let front: SIMD3<Float>

    init(center: SIMD3<Float>, radius: Float, origin: SIMD3<Float>) {
        self.center = center
        self.radius = radius
        let horizontal = SIMD3(origin.x - center.x, 0, origin.z - center.z)
        front = simd_length_squared(horizontal) > 1e-8 ? simd_normalize(horizontal) : [0, 0, 1]
    }

    var model: simd_float4x4 {
        let right = SIMD3(front.z, 0, -front.x)
        return simd_float4x4(SIMD4(right * radius, 0), [0, radius, 0, 0],
                             SIMD4(front * radius, 0), SIMD4(center, 1))
    }

    func clipTransform(camera: CameraSnapshot) -> simd_float4x4 {
        camera.projection * camera.view * model
    }
}

/// A lathed profile in radius units. Wrap indices at the meridian and collapse the
/// two fans to single points. Duplicate the cut ring only to split the materials.
struct SphereMesh {
    static let defaultCut: Float = -0.46
    static let baseHeight: Float = 0.095
    let cut: Float
    private(set) var points = [SIMD4<Float>]()
    private(set) var indices = [UInt16]()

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
        palette = [character.red, character.green, character.blue]
        layers = [character.visor, character.streaks, character.forms, character.monochrome]
        motion = [character.spinRadians, character.driftSeconds, character.reducedMotion ? 1 : 0, 0]
        let yaw = simd_quatf(angle: character.yaw, axis: [0, 1, 0])
        let pitch = simd_quatf(angle: -character.pitch, axis: [1, 0, 0])
        let roll = simd_quatf(angle: character.roll, axis: [0, 0, 1])
        face = simd_float3x3(yaw * pitch * roll).transpose
        eyes = [character.leftOpen, character.rightOpen, character.arch, character.eyeOpacity]
    }
}

final class SpherePass {
    private let pipeline: MTLRenderPipelineState
    private let linear: MTLRenderPipelineState
    private let masked: MTLRenderPipelineState
    private let maskedLinear: MTLRenderPipelineState
    private let depthOnly: MTLRenderPipelineState
    private let depth: MTLDepthStencilState
    private let visibleSurface: MTLDepthStencilState
    private let vertices: MTLBuffer
    private let indices: MTLBuffer
    private let indexCount: Int
    private let seeds: MTLBuffer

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
    private let cut: Float

    enum Failure: Error { case resources }

    init(device: MTLDevice, library: MTLLibrary, cut: Float = SphereMesh.defaultCut) throws {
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
        descriptor.fragmentFunction = library.makeFunction(name: "sphereLinear")
        linear = try device.makeRenderPipelineState(descriptor: descriptor)
        descriptor.fragmentFunction = library.makeFunction(name: "sphereLinearMasked")
        maskedLinear = try device.makeRenderPipelineState(descriptor: descriptor)
        color.pixelFormat = CameraPass.colorFormat
        descriptor.fragmentFunction = nil
        color.writeMask = []
        depthOnly = try device.makeRenderPipelineState(descriptor: descriptor)
        let depthDescriptor = MTLDepthStencilDescriptor()
        depthDescriptor.depthCompareFunction = .less
        depthDescriptor.isDepthWriteEnabled = true
        let surfaceDescriptor = MTLDepthStencilDescriptor()
        surfaceDescriptor.depthCompareFunction = .equal

        let mesh = SphereMesh(cut: cut)
        let seeds = Self.formSeeds()
        guard let seeds = device.makeBuffer(bytes: seeds, length: seeds.count * MemoryLayout<SIMD4<Float>>.stride),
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

    func encode(sphere: SphereInstance, camera: CameraSnapshot, encoder: MTLRenderCommandEncoder,
                visibility: Float = 1, display: SphereDisplay = SphereDisplay(), hdr: Bool = false,
                roof: MTLTexture? = nil) {
        guard visibility > 0 else { return }
        let modelView = camera.view * sphere.model
        var clip = camera.projection * modelView
        let viewer = modelView.inverse.columns.3
        let distance = simd_length(SIMD3(viewer.x, viewer.y, viewer.z)) * sphere.radius
        let emission = display.emission.isFinite ? min(1, max(display.emission, 0)) : 0
        // Mild atmospheric extinction for an extended luminous surface.
        var uniforms = (SIMD4(viewer.x, viewer.y, viewer.z, min(visibility, 1)),
                        SIMD4(emission * exp(-0.00012 * distance), cut, SphereMesh.baseHeight, 0),
                        display.face, display.eyes, SIMD4(display.palette, 0), display.layers, display.motion)
        encoder.setFragmentBytes(&uniforms, length: MemoryLayout.size(ofValue: uniforms), index: 0)
        encoder.setFragmentBuffer(seeds, offset: 0, index: 1)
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
        if let roof {
            encoder.setFragmentTexture(roof, index: 5)
            encoder.setRenderPipelineState(hdr ? maskedLinear : masked)
        } else {
            encoder.setRenderPipelineState(hdr ? linear : pipeline)
        }
        draw()
    }
}
