import ARKit
import SharedLogic

/// Monotonic time, in seconds. Only the opacity changes on recovery, never the pose.
struct TrackingHealth {
    enum Reason: String {
        case normal, initializing, excessiveMotion, insufficientFeatures, relocalizing
        case unavailable, interrupted, invalidPose, stalled, failed

        init(_ state: ARCamera.TrackingState) {
            switch state {
            case .normal: self = .normal
            case .notAvailable: self = .unavailable
            case .limited(.initializing): self = .initializing
            case .limited(.excessiveMotion): self = .excessiveMotion
            case .limited(.insufficientFeatures): self = .insufficientFeatures
            case .limited(.relocalizing): self = .relocalizing
            @unknown default: self = .unavailable
            }
        }

        var status: TrackingStatus {
            switch self {
            case .normal: .tracking
            case .initializing: .initializing
            case .relocalizing: .relocalizing
            case .interrupted: .interrupted
            case .unavailable, .stalled, .failed: .unavailable
            case .excessiveMotion, .insufficientFeatures, .invalidPose: .limited
            }
        }

        var guidance: String? {
            switch self {
            case .normal: nil
            case .initializing: "Move slowly across a well-lit part of the skyline."
            case .excessiveMotion: "Slow down and hold your iPhone steady."
            case .insufficientFeatures: "Aim at lit windows or a roof edge. Reduce reflections in the glass."
            case .relocalizing: "Return to the same spot and frame the original landmark."
            case .unavailable, .invalidPose: "Hold still while tracking recovers."
            case .stalled: "Waiting for a fresh camera image."
            case .interrupted: "Waiting for camera access to resume."
            case .failed: "The camera stopped. Recalibration removes the current placement."
            }
        }
    }

    struct Notice: Equatable {
        let reason: Reason
        let coverCamera: Bool
        let offerRecalibration: Bool
    }

    private(set) var reason = Reason.initializing
    private(set) var lastFrame: TimeInterval?
    private let started: TimeInterval
    private var lostSince: TimeInterval?
    private var recoveredAt: TimeInterval?
    private(set) var visibility: Float = 0

    init(now: TimeInterval) {
        started = now
        lostSince = now
    }

    /// Reject frames predating the start/resume boundary, including the previous world's last image.
    func accepts(_ timestamp: TimeInterval, now: TimeInterval) -> Bool {
        reason != .failed && reason != .interrupted &&
            timestamp > (lastFrame ?? started) && (0...0.2).contains(now - timestamp)
    }

    /// A short repeat may carry a new animation sample. It cannot prove tracking,
    /// refresh a tap, extend the stall deadline or count as a second scan observation.
    func canRedraw(_ timestamp: TimeInterval, now: TimeInterval) -> Bool {
        reason == .normal && timestamp == lastFrame && (0...0.083).contains(now - timestamp)
    }

    mutating func receive(_ state: Reason, camera: CameraSnapshot, now: TimeInterval) {
        guard accepts(camera.timestamp, now: now) else { return }
        lastFrame = camera.timestamp
        guard state == .normal && camera.hasValidPose else {
            lose(state == .normal ? .invalidPose : state, now: now)
            return
        }
        if reason != .normal { recoveredAt = camera.timestamp }
        reason = .normal
        lostSince = nil
        let t = min(1, Float((camera.timestamp - (recoveredAt ?? camera.timestamp)) / 0.22))
        visibility = t * t * (3 - 2 * t)
    }

    mutating func lose(_ cause: Reason, now: TimeInterval) {
        reason = cause
        visibility = 0
        if lostSince == nil { lostSince = now }
    }

    /// Poll even if ARKit stops supplying frames or the GPU queue is full.
    mutating func poll(now: TimeInterval) -> Notice {
        if reason != .interrupted && reason != .failed && now - (lastFrame ?? started) > 0.2 {
            lose(.stalled, now: now)
        }
        let timedOut = lostSince.map { now - $0 >= 8 } ?? false
        return Notice(reason: reason,
                      coverCamera: lastFrame == nil || reason == .stalled || reason == .interrupted || reason == .failed,
                      offerRecalibration: reason == .failed || (timedOut && reason != .interrupted))
    }
}
