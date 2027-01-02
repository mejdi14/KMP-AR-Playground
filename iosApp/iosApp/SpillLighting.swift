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

/// Matches SpillLighting in Camera.metal. The fixed survey array is bound separately.
struct SpillUniforms {
    var facade = ProjectedPatch()
    var pavement = ProjectedPatch()
    var tint = SIMD4<Float>.zero
    var footprint = simd_float3x3(diagonal: .zero)
    var eye = SIMD4<Float>.zero
    var showInfo = SIMD4<Float>.zero
}

struct SpillLighting {
    var facade: SpillPatch?
    var pavement: SpillPatch?
    var strength: Float = 0
    var editing: SpillSurface?
    /// Header, then eight pairs of wall endpoints and height limits, in radii.
    var street: [Float]?
    static let emptyStreet = [Float](repeating: 0, count: 17 * 4)

    var hasSurveyedWalls: Bool { streetData[1] > 0 }

    var streetData: [Float] {
        guard let street, street.count == Self.emptyStreet.count else { return Self.emptyStreet }
        return street
    }

    func uniforms(camera: CameraSnapshot, sphere: SphereInstance, display: SphereDisplay, night: Float) -> SpillUniforms {
        var result = SpillUniforms()
        let power = strength * display.emission
        let data = streetData
        let marked = facade != nil || pavement != nil
        // Marking both surfaces disables both automatic gains, but the same
        // street coordinates still drive the artwork and the two mirrors.
        let streetLit = night > 0 && power.isFinite && power > 0 && street?.count == data.count &&
            (data[0] > 0 || (data[1] > 0 && data[2] > 0) || marked)
        guard streetLit || (marked && (strength > 0 || editing != nil)) else { return result }
        let clip = camera.projection * camera.view
        if let facade { result.facade = facade.projected(clip, sphere: sphere, guide: editing == .facade) }
        if let pavement { result.pavement = pavement.projected(clip, sphere: sphere, guide: editing == .pavement) }
        let tint = display.palette * (power.isFinite ? min(1, max(0, power)) : 0)
        result.tint = SIMD4(tint, 1 + strength)
        guard streetLit || (pavement != nil && strength > 0) else { return result }

        // Inverse ground projection gives (local X, local Z, 1) / clip W. Keep
        // the reciprocal even above the horizon so walls can cross it.
        let axes = sphere.streetAxes
        let (right, up, front) = (axes * sphere.radius).columns
        let bottom = sphere.center + up * (SphereMesh.defaultCut - SphereMesh.baseHeight)
        func xyw(_ p: SIMD4<Float>) -> SIMD3<Float> { [p.x, p.y, p.w] }
        let plane = simd_float3x3(xyw(clip * SIMD4(right, 0)), xyw(clip * SIMD4(front, 0)),
                                  xyw(clip * SIMD4(bottom, 1)))
        guard abs(plane.determinant) > 1e-5 else { return result }
        result.footprint = plane.inverse
        if streetLit {
            let origin = camera.view.inverse.columns.3
            let delta = SIMD3(origin.x, origin.y, origin.z) - sphere.center
            result.eye = SIMD4(axes.transpose * delta / sphere.radius, night)
            result.showInfo = [power, simd_dot(sphere.front, axes.columns.2), simd_dot(sphere.front, axes.columns.0), 0]
        }
        return result
    }
}
