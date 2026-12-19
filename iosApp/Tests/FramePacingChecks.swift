import Foundation

@main
struct FramePacingChecks {
    static func main() {
        var policy = FramePacing()
        var time = 0.0
        func tick(_ thermal: ProcessInfo.ThermalState = .nominal, camera: Int = 60,
                  sent: Bool = false, busy: Bool = false) {
            policy.tick(now: time, sent: sent, queueFull: busy, thermal: thermal, cameraFPS: camera)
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
        policy = FramePacing() // Same boundary as app resume.
        tick()
        windows(1)
        precondition(policy.rate == 60 && policy.skips == 0 && policy.tier == .full)
        tick(.critical)
        precondition(policy.fps == 30)
        policy = FramePacing()
        tick(camera: 30)
        precondition(policy.fps == 30)
        print("Pacing passed. GPU pressure, busy queue, hysteresis, thermal state, resume and 30 Hz input.")
    }
}
