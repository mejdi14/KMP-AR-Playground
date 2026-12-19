import Metal
import simd

struct SphereInstance: Equatable {
    let center: SIMD3<Float>
    let radius: Float

    func clipTransform(camera: CameraSnapshot) -> simd_float4x4 {
        var model = simd_float4x4(diagonal: [radius, radius, radius, 1])
        model.columns.3 = SIMD4(center, 1)
        return camera.projection * camera.view * model
    }
}

/// One unit mesh shared by all camera poses and placement edits.
final class SpherePass {
    private let pipeline: MTLRenderPipelineState
    private let depth: MTLDepthStencilState
    private let vertices: MTLBuffer
    private let indices: MTLBuffer
    private let indexCount: Int

    enum Failure: Error { case resources }

    init(device: MTLDevice, library: MTLLibrary) throws {
        let descriptor = MTLRenderPipelineDescriptor()
        descriptor.label = "Anchored sphere"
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
        let depthDescriptor = MTLDepthStencilDescriptor()
        depthDescriptor.depthCompareFunction = .less
        depthDescriptor.isDepthWriteEnabled = true

        let rows = 64, columns = 128
        var points = [SIMD3<Float>]()
        var triangles = [UInt16]()
        for row in 0...rows {
            let latitude = Float.pi * (Float(row) / Float(rows) - 0.5)
            let ring = row == 0 || row == rows ? 0 : cos(latitude)
            for column in 0..<columns {
                let longitude = 2 * Float.pi * Float(column) / Float(columns)
                points.append([ring * sin(longitude), sin(latitude), ring * cos(longitude)])
                if row == rows { continue }
                let a = UInt16(row * columns + column)
                let b = UInt16(row * columns + (column + 1) % columns)
                let c = a + UInt16(columns), d = b + UInt16(columns)
                if row > 0 { triangles += [a, b, c] }
                if row + 1 < rows { triangles += [b, d, c] }
            }
        }
        guard let depth = device.makeDepthStencilState(descriptor: depthDescriptor),
              let vertices = device.makeBuffer(bytes: points, length: points.count * MemoryLayout<SIMD3<Float>>.stride),
              let indices = device.makeBuffer(bytes: triangles, length: triangles.count * MemoryLayout<UInt16>.stride)
        else { throw Failure.resources }
        self.depth = depth
        self.vertices = vertices
        self.indices = indices
        indexCount = triangles.count
    }

    func encode(sphere: SphereInstance, camera: CameraSnapshot, encoder: MTLRenderCommandEncoder,
                visibility: Float = 1) {
        guard visibility > 0 else { return }
        var opacity = min(visibility, 1)
        encoder.setFragmentBytes(&opacity, length: MemoryLayout<Float>.stride, index: 0)
        var clip = sphere.clipTransform(camera: camera)
        encoder.setRenderPipelineState(pipeline)
        encoder.setDepthStencilState(depth)
        encoder.setFrontFacing(.counterClockwise)
        encoder.setCullMode(.back)
        encoder.setVertexBuffer(vertices, offset: 0, index: 0)
        encoder.setVertexBytes(&clip, length: MemoryLayout.size(ofValue: clip), index: 1)
        encoder.drawIndexedPrimitives(type: .triangle, indexCount: indexCount, indexType: .uint16,
                                      indexBuffer: indices, indexBufferOffset: 0)
    }
}
