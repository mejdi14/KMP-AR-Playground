import Foundation

/// One-second windows. Count distinct camera submissions, never repeated display ticks.
/// The GPU timing is optional, e.g. unsupported by some simulator runtimes.
struct FramePacing {
    enum Tier { case full, compact, fallback }
    private(set) var tier = Tier.full
    var fps: Int { tier == .fallback ? 30 : 60 }
    private var start: TimeInterval?
    private var submitted = 0, busy = 0, samples = 0
    private var gpuTime = 0.0
    private var slow = 0, fast = 0
    private(set) var rate = 0.0, gpuMS = 0.0
    private(set) var skips = 0

    mutating func recordGPU(seconds: TimeInterval) {
        guard seconds.isFinite, seconds > 0 else { return }
        samples += 1
        gpuTime += seconds
    }

    mutating func tick(now: TimeInterval, sent: Bool, queueFull: Bool,
                       thermal: ProcessInfo.ThermalState, cameraFPS: Int = 60) {
        if start == nil { start = now }
        if sent { submitted += 1 }
        if queueFull { busy += 1 }
        let elapsed = now - start!
        let previous = tier
        if cameraFPS < 60 || thermal == .serious || thermal == .critical {
            tier = .fallback
        } else if thermal == .fair && tier == .full {
            tier = .compact
        }
        let forced = previous != tier
        guard forced || elapsed >= 1 else { return }
        if !forced {
            rate = Double(submitted) / elapsed
            skips = busy
            gpuMS = samples > 0 ? 1000 * gpuTime / Double(samples) : 0
            let overloaded = rate < Double(fps) * 0.90 || skips > 2 || gpuMS > 15
            let healthy = rate >= Double(fps) * 0.96 && skips == 0 && gpuMS < 10
            slow = overloaded ? slow + 1 : 0
            fast = healthy && thermal == .nominal && cameraFPS >= 60 ? fast + 1 : 0
            if slow >= 2 {
                tier = tier == .full ? .compact : .fallback
            } else if fast >= 10 {
                tier = tier == .fallback ? .compact : .full
            }
        }
        if previous != tier { slow = 0; fast = 0 }
        start = now
        submitted = 0
        busy = 0
        gpuTime = 0
        samples = 0
    }
}
