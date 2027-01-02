import Foundation

/// Smooth the jitter in MTKView callback arrival without filtering the camera pose.
/// Follow real elapsed time across missed ticks. Correct small phase errors gradually.
struct DisplayClock {
    private var last: TimeInterval?

    mutating func sample(now: TimeInterval, fps: Int) -> TimeInterval {
        guard let last else {
            self.last = now
            return now
        }
        guard now > last else { return last }
        let period = 1.0 / Double(fps)
        let ticks = ((now - last) / period).rounded()
        let predicted = last + ticks * period
        let error = now - predicted
        let result = ticks >= 1 && ticks <= 4 && abs(error) < 0.35 * period
            ? predicted + 0.15 * error : now
        self.last = result
        return result
    }
}

/// One-second windows of actual render submissions, including animation between captures.
/// The GPU timing is optional, e.g. unsupported by some simulator runtimes.
struct FramePacing {
    enum Tier { case full, compact, fallback }
    private(set) var tier = Tier.full
    var fps: Int { tier == .fallback ? 30 : 60 }
    private var start: TimeInterval?
    private var submitted = 0, busy = 0, samples = 0
    private var gpuTime = 0.0
    private var slow = 0, fast = 0
    /// Healthy seconds needed before speeding up. Grows when a faster tier proves unsustainable,
    /// since switching back and forth is more visible than a steady rate.
    private var patience = 10
    private var climbed: TimeInterval?
    private(set) var rate = 0.0, gpuMS = 0.0
    private(set) var skips = 0

    mutating func recordGPU(seconds: TimeInterval) {
        guard seconds.isFinite, seconds > 0 else { return }
        samples += 1
        gpuTime += seconds
    }

    mutating func tick(now: TimeInterval, sent: Bool, queueFull: Bool,
                       thermal: ProcessInfo.ThermalState) {
        if start == nil { start = now }
        if sent { submitted += 1 }
        if queueFull { busy += 1 }
        let elapsed = now - start!
        let previous = tier
        if thermal == .serious || thermal == .critical {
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
            fast = healthy && thermal == .nominal ? fast + 1 : 0
            if slow >= 2 {
                tier = tier == .full ? .compact : .fallback
                if let climbed, now - climbed < 60 { patience = min(160, patience * 4) }
                climbed = nil
            } else if fast >= patience && tier != .full {
                tier = tier == .fallback ? .compact : .full
                climbed = now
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
