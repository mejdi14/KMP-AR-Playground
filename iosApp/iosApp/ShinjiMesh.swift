import MetalKit
import ModelIO
import simd

/// Static, Y-up USDZ. Model I/O expands the face-varying normals and UVs.
/// Flatten the figure and folding chair once, off the render thread.
struct ShinjiMesh {
    struct Part {
        let start: Int
        let count: Int
        // Textured resin uses a negative roughness. The other parts have constant materials.
        let finish: SIMD4<Float>
        let metallic: Float
    }

    private struct Vertex {
        let pointU: SIMD4<Float>
        let normalV: SIMD4<Float>
        var tangent = SIMD4<Float>(1, 0, 0, 1)
        var uv: SIMD2<Float> { [pointU.w, normalV.w] }
    }

    let vertices: MTLBuffer
    let textures: [MTLTexture]
    let parts: [Part]

    init(device: MTLDevice, url: URL) throws {
        let asset = MDLAsset(url: url)
        asset.loadTextures()
        let bounds = asset.boundingBox
        let height = bounds.maxBounds.y - bounds.minBounds.y
        guard height.isFinite, height > 0 else { throw SpherePass.Failure.resources }
        let loader = MTKTextureLoader(device: device)
        var maps = [MTLTexture]()
        var groups = [Part]()
        var points = [Vertex]()
        for case let mesh as MDLMesh in asset.childObjects(of: MDLMesh.self) {
            let transform = MDLTransform.globalTransform(with: mesh, atTime: 0)
            let rotation = simd_float3x3(transform.columns.0.xyz, transform.columns.1.xyz, transform.columns.2.xyz)
            guard let positions = mesh.vertexAttributeData(forAttributeNamed: MDLVertexAttributePosition, as: .float3),
                  let normals = mesh.vertexAttributeData(forAttributeNamed: MDLVertexAttributeNormal, as: .float3),
                  let submeshes = mesh.submeshes as? [MDLSubmesh] else { throw SpherePass.Failure.resources }
            let uv = mesh.vertexAttributeData(forAttributeNamed: MDLVertexAttributeTextureCoordinate, as: .float2)
            for part in submeshes {
                guard part.geometryType == .triangles, let material = part.material,
                      let color = material.propertyNamed("diffuseColor"),
                      let roughness = material.property(with: .roughness) else { throw SpherePass.Failure.resources }
                let finish: SIMD4<Float>
                if color.type == .texture {
                    guard uv != nil, let normal = material.propertyNamed("normal") else {
                        throw SpherePass.Failure.resources
                    }
                    for source in [color, normal, roughness] {
                        guard let image = source.textureSamplerValue?.texture else { throw SpherePass.Failure.resources }
                        let texture = try loader.newTexture(texture: image, options: [
                            .SRGB: source === color, .generateMipmaps: true, .origin: MTKTextureLoader.Origin.bottomLeft,
                        ])
                        // Model I/O may deliver raw RGBA even when sRGB was requested.
                        if source === color, texture.pixelFormat == .rgba8Unorm {
                            guard let srgb = texture.makeTextureView(pixelFormat: .rgba8Unorm_srgb) else {
                                throw SpherePass.Failure.resources
                            }
                            maps.append(srgb)
                        } else {
                            maps.append(texture)
                        }
                    }
                    finish = [0, 0, 0, -1]
                } else {
                    finish = SIMD4(color.float3Value, roughness.floatValue)
                }
                let metallic = material.property(with: .metallic)?.floatValue ?? 0
                groups.append(Part(start: points.count, count: part.indexCount, finish: finish, metallic: metallic))
                let indices = part.indexBuffer(asIndexType: .uInt32).map()
                let base = indices.bytes.assumingMemoryBound(to: UInt32.self)
                points.reserveCapacity(points.count + part.indexCount)
                for k in 0..<part.indexCount {
                    let i = Int(base[k])
                    guard i < mesh.vertexCount else { throw SpherePass.Failure.resources }
                    var p = (transform * SIMD4(positions.triple(i), 1)).xyz
                    p.y -= bounds.minBounds.y
                    let n = rotation * normals.triple(i)
                    let st = uv.map { $0.dataStart.loadUnaligned(fromByteOffset: i * $0.stride, as: SIMD2<Float>.self) } ?? .zero
                    points.append(Vertex(pointU: SIMD4(p / height, st.x), normalV: SIMD4(n, st.y)))
                }
                // The USDZ has no tangent stream. Derive a signed basis per UV triangle.
                if finish.w < 0 {
                    for j in stride(from: points.count - part.indexCount, to: points.count, by: 3) {
                        let a = points[j], b = points[j + 1], c = points[j + 2]
                        let ab = b.pointU.xyz - a.pointU.xyz, ac = c.pointU.xyz - a.pointU.xyz
                        let u = b.uv - a.uv, v = c.uv - a.uv
                        let sign: Float = u.x * v.y - u.y * v.x < 0 ? -1 : 1
                        let tangent = (ab * v.y - ac * u.y) * sign
                        for k in j...j + 2 {
                            let n = points[k].normalV.xyz
                            let t = tangent - n * simd_dot(tangent, n)
                            if simd_length_squared(t) > 1e-20 {
                                points[k].tangent = SIMD4(simd_normalize(t), sign)
                            }
                        }
                    }
                }
            }
        }
        guard maps.count == 3, !groups.isEmpty, !points.isEmpty,
              let buffer = device.makeBuffer(bytes: points, length: points.count * MemoryLayout<Vertex>.stride)
        else { throw SpherePass.Failure.resources }
        vertices = buffer
        textures = maps
        parts = groups
    }
}

private extension MDLVertexAttributeData {
    func triple(_ index: Int) -> SIMD3<Float> {
        let p = dataStart.advanced(by: index * stride).assumingMemoryBound(to: Float.self)
        return SIMD3(p[0], p[1], p[2])
    }
}

private extension SIMD4 where Scalar == Float {
    var xyz: SIMD3<Float> { SIMD3(x, y, z) }
}
