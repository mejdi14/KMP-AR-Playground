import SharedLogic
import simd

/// Cached at edit time. Both axes stay in the original gravity-aligned world.
struct SpillPatch {
    let center: SIMD3<Float>
    let right: SIMD3<Float>
    let up: SIMD3<Float>

    init(_ region: SpillRegion) {
        func vector(_ point: WorldPoint) -> SIMD3<Float> {
            [Float(point.xMeters), Float(point.yMeters), Float(point.zMeters)]
        }
        center = vector(region.center)
        let normal = simd_normalize(vector(region.origin) - center)
        let horizontal = simd_normalize(simd_cross([0, 1, 0], normal))
        right = horizontal * Float(region.halfWidthMeters)
        up = simd_cross(normal, horizontal) * Float(region.halfHeightMeters)
    }

    /// Keep X, Y and W of the projected tangent plane. Inverting takes a
    /// fragment's NDC directly back to patch coordinates and reciprocal depth.
    func projected(_ clip: simd_float4x4, sphere: SphereInstance, guide: Bool) -> ProjectedPatch {
        func xyw(_ value: SIMD4<Float>) -> SIMD3<Float> { [value.x, value.y, value.w] }
        let transform = simd_float3x3(xyw(clip * SIMD4(right, 0)),
                                      xyw(clip * SIMD4(up, 0)),
                                      xyw(clip * SIMD4(center, 1)))
        guard abs(transform.determinant) > 1e-5 else { return ProjectedPatch() }
        let delta = sphere.center - center
        // Favor the side facing the source. Extended lights fall off gently
        // near their surface, then approximately as inverse distance squared.
        let range = max(sphere.radius, simd_length(delta))
        let direction = delta / range
        let ratio = range / sphere.radius
        let gain: Float = 1 / (1 + 0.085 * (ratio * ratio - 1))
        return ProjectedPatch(inverse: transform.inverse, response: [
            simd_dot(direction, simd_normalize(right)), simd_dot(direction, simd_normalize(up)),
            gain, guide ? 1 : 0
        ])
    }
}

struct ProjectedPatch {
    var inverse = matrix_identity_float3x3
    var response = SIMD4<Float>.zero
}

struct SpillLighting {
    var facade: SpillPatch?
    var pavement: SpillPatch?
    var strength: Float = 0
    var editing: SpillSurface?

    // A ray's intersection with the horizontal plane at the foot of the
    // building, in radius units. Never infer a ground surface from camera color.
    private func footprint(_ clip: simd_float4x4, _ sphere: SphereInstance) -> simd_float3x3 {
        guard pavement != nil, strength > 0 else { return simd_float3x3(diagonal: .zero) }
        let model = (clip * sphere.model).columns
        func xyw(_ p: SIMD4<Float>) -> SIMD3<Float> { [p.x, p.y, p.w] }
        let bottom = model.3 + model.1 * (SphereMesh.defaultCut - SphereMesh.baseHeight)
        let plane = simd_float3x3(xyw(model.0), xyw(model.2), xyw(bottom))
        guard abs(plane.determinant) > 1e-5 else { return simd_float3x3(diagonal: .zero) }
        return plane.inverse
    }

    func uniforms(camera: CameraSnapshot, sphere: SphereInstance, display: SphereDisplay)
    -> (ProjectedPatch, ProjectedPatch, SIMD4<Float>, simd_float3x3) {
        let power = strength * display.emission
        guard (facade != nil || pavement != nil), (strength > 0 || editing != nil) else {
            return (ProjectedPatch(), ProjectedPatch(), .zero, simd_float3x3(diagonal: .zero))
        }
        let clip = camera.projection * camera.view
        let wall = facade?.projected(clip, sphere: sphere, guide: editing == .facade)
        let road = pavement?.projected(clip, sphere: sphere, guide: editing == .pavement)
        let tint = display.palette * (power.isFinite ? min(1, max(0, power)) : 0)
        return (wall ?? ProjectedPatch(), road ?? ProjectedPatch(), SIMD4(tint, 1 + strength), footprint(clip, sphere))
    }
}
