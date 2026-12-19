import CoreGraphics
import Foundation
import simd

/// Values for a single drawable. Never carries an ARFrame or a camera buffer.
struct CameraSnapshot {
    static let near: CGFloat = 0.5
    static let far: CGFloat = 3000

    let timestamp: TimeInterval
    let viewport: CGSize
    let view: simd_float4x4
    let projection: simd_float4x4
    let imageToDisplay: CGAffineTransform

    /// Top-left normalized display coordinates to top-left sensor coordinates.
    var displayToImage: simd_float3x3 {
        let t = imageToDisplay.inverted()
        return simd_float3x3(
            SIMD3(Float(t.a), Float(t.b), 0),
            SIMD3(Float(t.c), Float(t.d), 0),
            SIMD3(Float(t.tx), Float(t.ty), 1)
        )
    }
}

/// Interruptions implicitly pause ARKit. Calling pause() during one would
/// suppress its end notification. Defer any pending pause until the end.
struct CameraActivity {
    enum Action { case run, pause, none }

    private(set) var running = false
    private(set) var interrupted = false
    private var requested = false
    var rendering: Bool { running && !interrupted && requested }

    mutating func setRequested(_ value: Bool) -> Action {
        requested = value
        guard !interrupted, running != requested else { return .none }
        running = requested
        return running ? .run : .pause
    }

    mutating func interrupt() {
        interrupted = running
    }

    mutating func resume() -> Action {
        interrupted = false
        return setRequested(requested)
    }
}
