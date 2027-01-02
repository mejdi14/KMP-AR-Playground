import CoreVideo
import Metal
import simd

/// The light outside as the camera shows it: linear display values with the exposure already in them.
/// Never multiply them by a daylight level again.
struct SceneLight {
    /// What a surface receives from the sky, from the ground and from the soft sun.
    var sky, ground, sun: SIMD3<Float>
    /// What distance fades to.
    var air: SIMD3<Float>
    /// What the window pane adds to everything behind it, on top of the haze.
    var glare = SIMD3<Float>.zero
    /// The share of the street's own light in the picture. The rest is glare, which no shadow can darken.
    var clarity: Float = 1
    /// 0 in a dark scene, 1 by day. Judged from the view, not from the room.
    var day: Float
    /// Day already follows fresh camera images slowly. Reach a definite off
    /// state in daylight, and leave the glare on the window unlit.
    var streetNight: Float { (1 - Self.ramp(day, 0.05, 0.95)) * clarity }
    /// How bright a display of constant power looks at this exposure.
    var display: Float = 1
    /// Whether the view has been measured. Without it a sphere stays a plain display.
    var measured = false

    /// An overcast day, for when the view tells nothing. The level is ARKit's, measured in the room.
    init(level: Float) {
        sky = SIMD3(0.62, 0.70, 0.80) * level
        ground = SIMD3(0.13, 0.125, 0.11) * level
        sun = SIMD3(1.35, 1.25, 1.10) * level
        air = SIMD3(0.52, 0.56, 0.61) * level
        day = Self.ramp(level, 0.2, 0.7)
    }

    static func ramp(_ x: Float, _ from: Float, _ to: Float) -> Float {
        let t = min(1, max(0, (x - from) / (to - from)))
        return t * t * (3 - 2 * t)
    }

    static func luma(_ c: SIMD3<Float>) -> Float { simd_dot(c, [0.2126, 0.7152, 0.0722]) }
}

/// Which parts of the picture lie outside, one byte per cell of the display. It arrives a frame late,
/// so it remembers its camera and is asked by direction.
struct OutsideView {
    static let width = 36, height = 78
    let cells: [UInt8]
    let camera: CameraSnapshot
    private let toClip: simd_float4x4

    init(cells: [UInt8], camera: CameraSnapshot) {
        self.cells = cells
        self.camera = camera
        toClip = camera.projection * camera.view
    }

    func shows(_ direction: SIMD3<Float>) -> Bool {
        let p = toClip * SIMD4(direction, 0)
        guard p.w > 0 else { return false }
        let x = (p.x / p.w + 1) * 0.5 * Float(Self.width), y = (1 - p.y / p.w) * 0.5 * Float(Self.height)
        guard x >= 0, y >= 0, x < Float(Self.width), y < Float(Self.height) else { return false }
        return cells[Int(y) * Self.width + Int(x)] > 250
    }
}

/// Measures the outdoor light on the CPU from about 5000 pixels per camera image.
///
/// The view is kept as small patches of world directions. Comparing a patch with itself tells how the
/// camera's exposure moved, whatever else comes into view, and that is followed at once. The average over all
/// patches changes slowly. Panning, a hand or a wall therefore do not change the light, and the sky stays
/// known after it leaves the picture. It holds no camera image.
struct SceneLightEstimator {
    /// Colors and levels of today's recordings, where the fixed light was tuned.
    private static let usualSky: Float = 0.78, usualGround: Float = 0.14
    private static let columns = 72, rows = 36 // five degrees each
    private static let across = 54, down = 96

    private struct Patch {
        var color = SIMD3<Float>.zero // free of exposure
        var weight: Float = 0
    }

    /// Sky or ground.
    private struct Half {
        var patches = [Patch](repeating: Patch(), count: columns * rows)
        var exposure: Float = 1
        var color: SIMD3<Float>? // free of exposure
        var now: SIMD3<Float>? { color.map { $0 * exposure } }
    }

    private struct Sum {
        var color = SIMD3<Float>.zero
        var count: Float = 0, clipped: Float = 0

        mutating func add(_ color: SIMD3<Float>, _ clipped: Float) {
            self.color += color
            count += 1
            self.clipped += clipped
        }
    }

    private var sky = Half(), ground = Half()
    private var dark: SIMD3<Float>? // the darkest tones near the object, in ground exposure
    private var day: Float?
    private var last: CameraSnapshot?
    private var doubt: Float = 0 // seconds in a view that does not fit the patches

    private static let linear: [Float] = (0..<256).map {
        let v = Float($0) / 255
        return v <= 0.04045 ? v / 12.92 : pow((v + 0.055) / 1.055, 2.4)
    }

    /// World directions no longer mean the same. The light itself is kept.
    mutating func turnedAround() {
        for path in [\Self.sky, \Self.ground] {
            self[keyPath: path].patches = [Patch](repeating: Patch(), count: Self.columns * Self.rows)
        }
        last = nil
        doubt = 0
    }

    /// Without `outside`, only the surroundings of the object are believed: it was placed on a spot in view.
    mutating func update(_ image: CVPixelBuffer, camera: CameraSnapshot, outside: OutsideView?,
                         object: SphereInstance, level: Float) -> SceneLight {
        let dt = last.map { Float(camera.timestamp - $0.timestamp) } ?? .infinity
        if dt != 0 { read(image, camera, outside, object, dt: dt > 0 ? dt : .infinity) }
        return light(level: level)
    }

    private mutating func read(_ image: CVPixelBuffer, _ camera: CameraSnapshot, _ outside: OutsideView?,
                               _ object: SphereInstance, dt: Float) {
        guard CVPixelBufferGetPixelFormatType(image) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
              CVPixelBufferLockBaseAddress(image, .readOnly) == kCVReturnSuccess else { return }
        defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
        guard let y = CVPixelBufferGetBaseAddressOfPlane(image, 0)?.assumingMemoryBound(to: UInt8.self),
              let c = CVPixelBufferGetBaseAddressOfPlane(image, 1)?.assumingMemoryBound(to: UInt8.self) else { return }
        last = camera
        let width = CVPixelBufferGetWidth(image), height = CVPixelBufferGetHeight(image)
        let rowY = CVPixelBufferGetBytesPerRowOfPlane(image, 0), rowC = CVPixelBufferGetBytesPerRowOfPlane(image, 1)
        let view = camera.view, p = camera.projection, toImage = camera.displayToImage
        let axes = simd_float3x3(SIMD3(view.columns.0.x, view.columns.0.y, view.columns.0.z),
                                 SIMD3(view.columns.1.x, view.columns.1.y, view.columns.1.z),
                                 SIMD3(view.columns.2.x, view.columns.2.y, view.columns.2.z)).transpose
        let place = view.inverse.columns.3, eye = SIMD3(place.x, place.y, place.z)
        let foot = object.center + SIMD3(0, object.radius * (SphereMesh.defaultCut - SphereMesh.baseHeight), 0) - eye
        let toward = simd_normalize(object.center - eye), away = simd_length(foot)
        guard away.isFinite, away > 1 else { return }

        var above = [Sum](repeating: Sum(), count: Self.columns * Self.rows), below = above
        var near = [(Float, SIMD3<Float>)]()
        for j in 0..<Self.down {
            for i in 0..<Self.across {
                let u = (Float(i) + 0.5) / Float(Self.across), v = (Float(j) + 0.5) / Float(Self.down)
                let ray = SIMD3((2 * u - 1 + p.columns.2.x) / p.columns.0.x, (1 - 2 * v + p.columns.2.y) / p.columns.1.y, -1)
                let d = simd_normalize(axes * ray)
                // Hills and towers cross the horizon, so leave a gap there.
                let isSky = d.y > 0.07
                guard isSky || d.y < -0.035 else { continue }
                let close = simd_dot(d, toward) > 0.966 // 15 degrees
                guard outside?.shows(d) ?? close else { continue }
                let uv = toImage * SIMD3(u, v, 1)
                let x = Int(uv.x * Float(width)), row = Int(uv.y * Float(height))
                guard x >= 0, row >= 0, x < width, row < height else { continue }
                let luma = Float(y[row * rowY + x]), at = row / 2 * rowC + x / 2 * 2
                let cb = Float(c[at]) - 128, cr = Float(c[at + 1]) - 128
                func channel(_ value: Float) -> Float { Self.linear[Int(min(255, max(0, value + 0.5)))] }
                let color = SIMD3(channel(luma + 1.402 * cr), channel(luma - 0.344136 * cb - 0.714136 * cr),
                                  channel(luma + 1.772 * cb))
                let column = Int((atan2(d.x, d.z) / (2 * .pi) + 0.5) * Float(Self.columns)) % Self.columns
                let patch = min(Self.rows - 1, Int((asin(d.y) / .pi + 0.5) * Float(Self.rows))) * Self.columns + column
                let clipped: Float = luma > 250 ? 1 : 0
                if isSky { above[patch].add(color, clipped) } else {
                    below[patch].add(color, clipped)
                    // Ground about as far away as the object, so that it carries the same haze.
                    let distance = foot.y / d.y
                    if close, distance > 0.6 * away, distance < 1.7 * away { near.append((SceneLight.luma(color), color)) }
                }
            }
        }

        let trust = Self.trust(toward)
        let changes = (Self.changes(sky, above, trust), Self.changes(ground, below, trust))
        // The phone brightens sky and ground differently, but never in opposite ways within one frame.
        // A lone jump in one of them is something else moving through the view.
        let all = changes.0 + changes.1, both = Self.quantile(all, 0.5)
        // Exposure moves everything alike. A hand over the lens turns bright and dark patches into one flat
        // tone, so they move apart. Keep the last light then. A view that has tones of its own is a new one.
        if let both, abs(both) > 0.25, let spread = Self.spread(all), spread > 1 {
            var tones = [(Float, Float)]()
            for sum in above + below where sum.count >= 6 {
                tones.append((log2(max(1e-4, SceneLight.luma(sum.color) / sum.count)), sum.count))
            }
            if let own = Self.spread(tones), own > 0.5 { doubt += dt }
            if doubt < 1.5 { return }
            turnedAround()
            last = camera
            return
        }
        doubt = 0
        func step(_ half: [(Float, Float)]) -> Float? {
            guard let both else { return nil }
            return min(both + 0.12, max(both - 0.12, Self.quantile(half, 0.5) ?? both))
        }
        Self.follow(&sky, above, step: step(changes.0), trust, dt, isSky: true)
        Self.follow(&ground, below, step: step(changes.1), trust, dt, isSky: false)
        if near.count >= 80 {
            near.sort { $0.0 < $1.0 }
            let few = near.prefix(max(3, near.count / 40))
            let color = few.reduce(SIMD3<Float>.zero) { $0 + $1.1 } / Float(few.count) / ground.exposure
            dark = dark.map { $0 + (color - $0) * Self.share(dt, 0.8) } ?? color
        }
        let seen = [sky.now.map { SceneLight.ramp(SceneLight.luma($0), 0.06, 0.35) },
                    ground.now.map { SceneLight.ramp(SceneLight.luma($0), 0.02, 0.08) }].compactMap { $0 }
        if let target = seen.max() { day = day.map { $0 + (target - $0) * Self.share(dt, 0.5) } ?? target }
    }

    /// How much of the way to go in `dt`, for a given time constant.
    private static func share(_ dt: Float, _ time: Float) -> Float { 1 - exp(-dt / time) }

    /// What stands far to the side of the object is more likely a wall than the view.
    private static func trust(_ toward: SIMD3<Float>) -> [Float] {
        let flat = simd_normalize(SIMD2(toward.x, toward.z) + SIMD2(repeating: 1e-6))
        let around = (0..<columns).map { column -> Float in
            let azimuth = ((Float(column) + 0.5) / Float(columns) - 0.5) * 2 * .pi
            return 0.05 + exp(-6 * (1 - sin(azimuth) * flat.x - cos(azimuth) * flat.y))
        }
        return (0..<rows).flatMap { row in
            let share = cos(((Float(row) + 0.5) / Float(rows) - 0.5) * .pi)
            return around.map { $0 * share }
        }
    }

    /// How much brighter each known patch looks than expected, in stops, and how much that counts.
    private static func changes(_ half: Half, _ sums: [Sum], _ trust: [Float]) -> [(Float, Float)] {
        var changes = [(Float, Float)]()
        for (index, sum) in sums.enumerated() where sum.count >= 6 && sum.clipped < 0.2 * sum.count {
            let patch = half.patches[index]
            let before = SceneLight.luma(patch.color) * half.exposure, now = SceneLight.luma(sum.color) / sum.count
            guard patch.weight > 0, before > 1e-4, now > 1e-4 else { continue }
            changes.append((min(8, max(-8, log2(now / before))), patch.weight * sum.count * trust[index]))
        }
        return changes
    }

    private static func spread(_ values: [(Float, Float)]) -> Float? {
        guard let low = quantile(values, 0.2), let high = quantile(values, 0.8) else { return nil }
        return high - low
    }

    /// Weighted, 0.5 is the median. Nil if too little is recognized.
    private static func quantile(_ changes: [(Float, Float)], _ share: Float) -> Float? {
        let total = changes.reduce(0) { $0 + $1.1 }
        guard changes.count >= 4, total > 6 else { return nil }
        var passed: Float = 0
        for (change, weight) in changes.sorted(by: { $0.0 < $1.0 }) {
            passed += weight
            if passed >= total * share { return change }
        }
        return nil
    }

    private static func follow(_ half: inout Half, _ sums: [Sum], step: Float?, _ trust: [Float], _ dt: Float,
                               isSky: Bool) {
        if let step {
            // A real change of exposure is matched within a few frames. The rest is noise and may take its time.
            let time = 0.2 + (0.015 - 0.2) * SceneLight.ramp(abs(step), 0.01, 0.08)
            half.exposure = min(16, max(1 / 64, half.exposure * exp2(step * share(dt, time))))
        }
        for (index, sum) in sums.enumerated() where sum.count >= 6 {
            let color = sum.color / sum.count / half.exposure, old = half.patches[index]
            // Something else stands there now. Believe it once it has stayed for a while.
            if old.weight > 0.05, abs(log2(max(1e-4, SceneLight.luma(color)) / max(1e-4, SceneLight.luma(old.color)))) > 1 {
                half.patches[index].weight *= exp(-min(dt, 1) / 1.5)
                continue
            }
            half.patches[index].color = old.weight > 0.05 ? old.color + (color - old.color) * share(dt, 3) : color
            // New patches enter the average gradually.
            half.patches[index].weight = min(1, old.weight + min(0.25, dt))
        }
        // Old patches count less, but never vanish on their own.
        let keep = exp(-min(dt, 1) / 40)
        var brightest: Float = 0, weights: Float = 0, total = SIMD3<Float>.zero
        for index in half.patches.indices where half.patches[index].weight > 0 {
            if sums[index].count == 0 { half.patches[index].weight *= keep }
            brightest = max(brightest, SceneLight.luma(half.patches[index].color))
        }
        for (index, patch) in half.patches.enumerated() where patch.weight > 0.001 {
            // Towers and trees reach into the sky.
            if isSky, SceneLight.luma(patch.color) < 0.55 * brightest { continue }
            let weight = patch.weight * trust[index]
            total += patch.color * weight
            weights += weight
        }
        guard weights > 0.3 else { return }
        let color = total / weights
        half.color = half.color.map { $0 + (color - $0) * share(dt, 0.7) } ?? color
    }

    /// Keeps a hue, but never a strong one.
    private static func tint(_ color: SIMD3<Float>, usual: SIMD3<Float>) -> SIMD3<Float> {
        let luma = SceneLight.luma(color), usual = usual / SceneLight.luma(usual)
        guard luma > 1e-4 else { return usual }
        let hue = simd_clamp(color / luma, SIMD3(0.65, 0.8, 0.45), SIMD3(1.4, 1.15, 1.6))
        return usual + (hue - usual) * SceneLight.ramp(luma, 0.01, 0.08)
    }

    private func light(level: Float) -> SceneLight {
        var light = SceneLight(level: level)
        guard sky.color != nil || ground.color != nil, let day else { return light }
        // Glare lies over the ground too. A clear view leaves about this much in the darkest tones.
        let street = ground.now ?? sky.now! * (Self.usualGround / Self.usualSky)
        let floor = SIMD3<Float>(repeating: 0.035)
        let glare = simd_clamp((dark ?? .zero) * ground.exposure - floor, .zero, SIMD3(repeating: 0.12))
        let own = simd_max(street - glare, street * 0.3)
        let heaven = sky.now ?? own * (Self.usualSky / Self.usualGround)
        // The camera lifts the ground and squeezes the sky, so the ground says more about the exposure of what stands on it.
        let exposure = min(1.7, max(0.12, pow(SceneLight.luma(heaven) / Self.usualSky, 0.35)
                                         * pow(SceneLight.luma(own) / Self.usualGround, 0.65)))
        // Without a sky in view its color stays the usual one.
        light.sky = Self.tint(sky.now ?? .zero, usual: light.sky) * 1.10 * exposure
        light.ground = Self.tint(own, usual: light.ground) * 0.24 * exposure
        light.sun = Self.tint(sky.now ?? .zero, usual: [1.35, 1.25, 1.10]) * 1.20 * exposure
        light.air = Self.tint(sky.now ?? .zero, usual: light.air) * 0.55 * exposure
        light.glare = glare
        // As the picture darkens, a display that shines by itself gains on what the daylight shows.
        light.display = 0.72 * pow(exposure, 0.6)
        light.clarity = SceneLight.luma(own) / max(1e-4, SceneLight.luma(street))
        light.day = day
        light.measured = true
        return light
    }
}

/// Copies the visibility of placed objects into a small grid the CPU can read once the GPU is done.
final class OutsideReader: @unchecked Sendable {
    private let pipeline: MTLComputePipelineState
    private let buffers: [MTLBuffer]
    private var next = 0
    private let lock = NSLock()
    private var latest: OutsideView?

    init(device: MTLDevice, library: MTLLibrary) throws {
        guard let function = library.makeFunction(name: "outsideGrid") else { throw SpherePass.Failure.resources }
        pipeline = try device.makeComputePipelineState(function: function)
        // One more than the frames in flight.
        buffers = (0..<3).compactMap { _ in
            device.makeBuffer(length: OutsideView.width * OutsideView.height * 4, options: .storageModeShared)
        }
        guard buffers.count == 3 else { throw SpherePass.Failure.resources }
    }

    /// The newest grid, unless it is too old to match this camera.
    func view(for camera: CameraSnapshot) -> OutsideView? {
        lock.lock()
        defer { lock.unlock() }
        guard let latest, abs(camera.timestamp - latest.camera.timestamp) < 0.5 else { return nil }
        return latest
    }

    func forget() {
        lock.lock()
        latest = nil
        lock.unlock()
    }

    func read(_ mask: MTLTexture, camera: CameraSnapshot, commands: MTLCommandBuffer) {
        guard let encoder = commands.makeComputeCommandEncoder() else { return }
        let buffer = buffers[next]
        next = (next + 1) % buffers.count
        encoder.setComputePipelineState(pipeline)
        encoder.setTexture(mask, index: 0)
        encoder.setBuffer(buffer, offset: 0, index: 0)
        encoder.dispatchThreadgroups(MTLSize(width: (OutsideView.width + 7) / 8, height: (OutsideView.height + 7) / 8, depth: 1),
                                     threadsPerThreadgroup: MTLSize(width: 8, height: 8, depth: 1))
        encoder.endEncoding()
        commands.addCompletedHandler { [weak self] _ in
            guard let self else { return }
            let count = OutsideView.width * OutsideView.height
            let values = buffer.contents().bindMemory(to: UInt32.self, capacity: count)
            let view = OutsideView(cells: (0..<count).map { UInt8(min(255, values[$0])) }, camera: camera)
            self.lock.lock()
            self.latest = view
            self.lock.unlock()
        }
    }
}
