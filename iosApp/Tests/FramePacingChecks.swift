import Foundation

@main
struct FramePacingChecks {
    static func main() {
        var policy = FramePacing()
        var time = 0.0
        func tick(_ thermal: ProcessInfo.ThermalState = .nominal,
                  sent: Bool = false, busy: Bool = false) {
            policy.tick(now: time, sent: sent, queueFull: busy, thermal: thermal)
        }
        func windows(_ count: Int, gpu: Double = 0.007, busy: Int = 0) {
            for _ in 0..<count {
                let base = time
                let fps = policy.fps
                for index in 1...fps {
                    time = base + Double(index) / Double(fps)
                    policy.recordGPU(seconds: gpu)
                    tick(sent: index > busy, busy: index <= busy)
                }
            }
        }
        tick()
        windows(1, gpu: 0.021)
        windows(1)
        precondition(policy.tier == .full)
        windows(2, gpu: 0.018)
        precondition(policy.tier == .compact && policy.fps == 60)
        windows(2, busy: 6)
        precondition(policy.fps == 30 && policy.skips == 6)
        windows(9)
        precondition(policy.fps == 30)
        windows(1)
        precondition(policy.tier == .compact)
        windows(10, gpu: 0)
        precondition(policy.tier == .full && policy.gpuMS == 0)
        tick(.fair)
        precondition(policy.tier == .compact)
        tick(.serious)
        precondition(policy.fps == 30)
        time += 3600
        // A tier that only looks healthy at 30 fps must not bounce every few seconds.
        policy = FramePacing()
        tick()
        var switches = 0, previous = policy.fps
        for _ in 0..<120 {
            windows(1, gpu: policy.fps == 30 ? 0.007 : 0.016)
            if policy.fps != previous { switches += 1; previous = policy.fps }
        }
        precondition(switches <= 5, "frame rate bounced \(switches) times")
        policy = FramePacing() // Same boundary as app resume.
        tick()
        windows(1)
        precondition(policy.rate == 60 && policy.skips == 0 && policy.tier == .full)
        tick(.critical)
        precondition(policy.fps == 30)
        var clock = DisplayClock()
        var last = clock.sample(now: 0, fps: 60)
        var worst = 0.0
        for i in 1...120 {
            let arrival = Double(i) / 60 + (i.isMultiple(of: 2) ? 0.002 : -0.002)
            let tick = clock.sample(now: arrival, fps: 60)
            worst = max(worst, abs(tick - last - 1.0 / 60))
            last = tick
        }
        precondition(worst < 0.0004 && abs(last - 2) < 0.0004)
        precondition(abs(clock.sample(now: 2.05, fps: 60) - 2.05) < 0.0004)
        precondition(clock.sample(now: 4, fps: 30) == 4)
        precondition(clock.sample(now: 3, fps: 30) == 4)
        print("Pacing passed. Pressure, hysteresis, thermal state, resume, skipped ticks and callback jitter.")
    }
}
