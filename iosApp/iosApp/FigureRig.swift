import simd

/// Joint angles for the figure. Bones match rig() in tools/pack_figure.py, in standing heights with the feet at zero.
enum FigureRig {
    /// Degrees. Positive bends forward for hips, shoulders and elbows, and back for knees.
    private struct Angles {
        var lean: Float = 0, neck: Float = 0
        var hip: Float = 0, spread: Float = 0, knee: Float = 0, ankle: Float = 0
        var shoulder: Float = 0, out: Float = 0, elbow: Float = 0, hand: Float = 0
    }

    // On the ground, knees up, soles flat (hip = knee + ankle) and forearms resting on the knees. Needs no seat, so it works on a roof or in a park.
    private static let sitting = Angles(lean: 8, neck: -12, hip: 126, spread: 8, knee: 55, ankle: 71,
                                        shoulder: 34, out: 2, elbow: 36, hand: 22)

    private static func turn(_ degrees: Float, _ axis: SIMD3<Float>, about p: SIMD3<Float>) -> simd_float4x4 {
        var m = simd_float4x4(simd_quatf(angle: degrees * .pi / 180, axis: axis))
        m.columns.3 = SIMD4(p - simd_float3x3(SIMD3(m.columns.0.x, m.columns.0.y, m.columns.0.z),
                                              SIMD3(m.columns.1.x, m.columns.1.y, m.columns.1.z),
                                              SIMD3(m.columns.2.x, m.columns.2.y, m.columns.2.z)) * p, 1)
        return m
    }

    static func bones(seated: Float) -> [simd_float4x4] {
        let s = min(1, max(0, seated)), a = sitting
        let x = SIMD3<Float>(1, 0, 0), z = SIMD3<Float>(0, 0, 1)
        let body = turn(a.lean * s, x, about: [0, 0.53, -0.055])
        var bones = [body, body * turn(a.neck * s, x, about: [0, 0.83, 0.09])]
        for side in [Float(1), -1] {
            func joint(_ px: Float, _ y: Float, _ z: Float) -> SIMD3<Float> { [side * px, y, z] }
            // The hips fold more than the body leans.
            let thigh = body * turn(-(a.hip + a.lean) * s, x, about: joint(0.055, 0.53, -0.055))
                * turn(side * a.spread * s, z, about: joint(0.055, 0.53, -0.055))
            let knee = joint(0.093, 0.334, -0.022)
            let shin = thigh * turn(a.knee * s, x, about: knee)
            let foot = shin * turn(a.ankle * s, x, about: joint(0.117, 0.075, -0.055))
            let shoulder = joint(0.112, 0.80, -0.005), elbow = joint(0.121, 0.695, 0.005)
            func raised(_ part: Float) -> simd_float4x4 {
                body * turn(-a.shoulder * s * part, x, about: shoulder) * turn(side * a.out * s * part, z, about: shoulder)
            }
            let arm = raised(1), forearm = arm * turn(-a.elbow * s, x, about: elbow)
            bones += [thigh, thigh * turn(a.knee * s / 2, x, about: knee), shin, foot,
                      raised(0.5), arm, arm * turn(-a.elbow * s / 2, x, about: elbow), forearm,
                      forearm * turn(a.hand * s, x, about: joint(0.137, 0.56, 0.06))]
        }
        // The feet rest on the ground; sitting, the angles above bring the seat down to it too. The placement stays under the feet, then under the middle.
        let heel = bones[5] * SIMD4<Float>(0.117, 0, -0.09, 1), toe = bones[5] * SIMD4<Float>(0.13, 0, 0.09, 1)
        let ankle = bones[5] * SIMD4<Float>(0.117, 0.075, -0.055, 1)
        let hip = bones[0] * SIMD4<Float>(0, 0.53, -0.055, 1)
        let middle = ankle.z + (hip.z - ankle.z) * s / 2
        var rest = matrix_identity_float4x4
        rest.columns.3 = [0, -min(heel.y, toe.y), -0.055 * (1 - s) - middle, 1]
        return bones.map { rest * $0 }
    }
}
