import simd

/// Ties the placed scene to one ARKit anchor. ARKit keeps correcting its map, most visibly when a
/// known view comes back, and moves the anchor to match. The scene has to move with it.
struct WorldLock {
    /// Where the anchor stands in the scene.
    let home: SIMD3<Float>
    private(set) var sceneToWorld: simd_float4x4

    /// Replacing an anchor keeps the correction reached so far.
    init(home: SIMD3<Float>, sceneToWorld: simd_float4x4 = matrix_identity_float4x4) {
        self.home = home
        self.sceneToWorld = sceneToWorld
    }

    /// Where to add the anchor in the tracked world.
    var pose: simd_float4x4 {
        var pose = sceneToWorld
        pose.columns.3 = sceneToWorld * SIMD4(home, 1)
        return pose
    }

    /// Follow position and heading. Gravity is measured directly, so the scene never tilts.
    mutating func follow(_ anchor: simd_float4x4) {
        let (x, _, z, t) = anchor.columns
        let heading = SIMD2(x.x + z.z, z.x - x.z), length = simd_length(heading)
        guard length > 0.1, length.isFinite, t.x.isFinite, t.y.isFinite, t.z.isFinite else { return }
        let c = heading.x / length, s = heading.y / length
        var next = simd_float4x4([c, 0, -s, 0], [0, 1, 0, 0], [s, 0, c, 0], [0, 0, 0, 1])
        next.columns.3 = SIMD4(t.x, t.y, t.z, 1) - next * SIMD4(home, 0)
        sceneToWorld = next
    }
}
