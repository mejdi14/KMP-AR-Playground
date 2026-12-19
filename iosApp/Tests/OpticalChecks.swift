import CoreVideo
import Metal
import SharedLogic
import simd

/// Synthetic 1080p camera with a dark ramp and near-white lights at the limb.
@main
struct OpticalChecks {
    static let width = 1920, height = 1080
    static let sphere = SphereInstance(center: [0, 0, -500], radius: 80, origin: .zero)

    static func main() throws {
        let device = MTLCreateSystemDefaultDevice()!
        let queue = device.makeCommandQueue()!
        let source = try ["Camera", "Sphere"].map {
            try String(contentsOfFile: CommandLine.arguments[1] + "/" + $0 + ".metal", encoding: .utf8)
        }.joined(separator: "\n")
        let shader = try String(contentsOfFile: CommandLine.arguments[1] + "/../../shaders/Scan.h", encoding: .utf8)
        let expanded = source.replacingOccurrences(of: #"#include "../../shaders/Scan.h""#, with: shader)
        let library = try device.makeLibrary(source: expanded, options: nil)
        let cameraPass = try CameraPass(device: device, library: library)
        let pass = try OpticalPass(device: device, library: library)
        let image = testImage()
        let character = CharacterAnimation(seed: 14)
        character.update(timestampSeconds: 0)
        character.update(timestampSeconds: 0.7)
        let opening = SphereDisplay(character: character)
        let target = MTLRenderPassDescriptor()
        func texture(_ format: MTLPixelFormat, _ storage: MTLStorageMode, width: Int = width, height: Int = height) -> MTLTexture {
            let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: format, width: width,
                                                             height: height, mipmapped: false)
            d.storageMode = storage
            d.usage = .renderTarget
            return device.makeTexture(descriptor: d)!
        }
        let color = texture(CameraPass.colorFormat, .shared)
        target.colorAttachments[0].texture = color
        target.colorAttachments[0].storeAction = .store
        target.depthAttachment.texture = texture(CameraPass.depthFormat, .private)
        target.depthAttachment.loadAction = .clear
        target.depthAttachment.clearDepth = 1

        func render(_ name: String? = nil, quality: OpticalPass.Quality = .high, yaw: Float = 0,
                    strength: Float = 0.35, visibility: Float = 1,
                    display: SphereDisplay? = nil, spill: SpillLighting = SpillLighting(),
                    pose: CameraSnapshot? = nil, background: CVPixelBuffer? = nil,
                    roof: RoofMask = RoofMask(), marker: Float? = nil,
                    scan: ScanFrame? = nil, instance: SphereInstance? = sphere) throws -> [UInt32] {
            pass.quality = quality
            let commands = queue.makeCommandBuffer()!
            let camera = pose ?? snapshot(yaw: yaw)
            let width = Int(camera.viewport.width), height = Int(camera.viewport.height)
            let output: MTLTexture
            if width != color.width || height != color.height {
                output = texture(CameraPass.colorFormat, .shared, width: width, height: height)
                target.depthAttachment.texture = texture(CameraPass.depthFormat, .private, width: width, height: height)
            } else {
                output = color
                if target.depthAttachment.texture?.width != width {
                    target.depthAttachment.texture = texture(CameraPass.depthFormat, .private)
                }
            }
            target.colorAttachments[0].texture = output
            try pass.encode(image: background ?? image, cameraPass: cameraPass, camera: camera, commands: commands,
                            target: target, sphere: instance, display: display ?? opening,
                            visibility: visibility, bloomStrength: strength, spill: spill, roof: roof, markerElevation: marker,
                            scan: scan?.shaderData)
            commands.commit()
            commands.waitUntilCompleted()
            precondition(commands.status == .completed, "Frame \(name ?? quality.rawValue), roof \(roof.points.count), guide \(roof.editing), \(width) px. \(String(describing: commands.error))")
            var pixels = [UInt32](repeating: 0, count: width * height)
            output.getBytes(&pixels, bytesPerRow: width * 4, from: MTLRegionMake2D(0, 0, width, height), mipmapLevel: 0)
            if let name, CommandLine.arguments.count > 2 {
                try pixels.withUnsafeBytes {
                    try Data($0).write(to: URL(fileURLWithPath: CommandLine.arguments[2] + "." + name + ".bgra"))
                }
            }
            return pixels
        }

        if ProcessInfo.processInfo.environment["SKYLINE_PROFILE"] == "1" {
            try profile(device: device, queue: queue, image: image, cameraPass: cameraPass, pass: pass, target: target)
        }

        let scan = SkylineScan()
        let city = testImage(skyline: true)
        let pose = snapshot(yaw: 0)
        let calibration = PlacementCamera.companion.create(
            origin: WorldPoint.companion.create(xMeters: 0, yMeters: 0, zMeters: 0)!,
            qx: 0, qy: 0, qz: 0, qw: 1, widthPixels: Double(width), heightPixels: Double(height),
            p00: 2400 / Double(width), p11: 2400 / Double(height), p02: 0, p12: 0,
            nearMeters: 0.5, farMeters: 3000)!
        let sample = pose.scanLuma(city)!
        func step(_ t: Double) -> ScanFrame {
            scan.advance(camera: calibration, seconds: t, reducedMotion: false, luma: sample)
        }
        let plain = try render(background: city, instance: nil)
        _ = step(0)
        let pulse = try render("scan-wave", background: city, scan: step(2.1), instance: nil)
        precondition(pulse != plain && pulse.prefix(width * 380) == plain.prefix(width * 380))
        _ = step(4.6)
        let choices = step(5.7)
        precondition(choices.phase == .choosing)
        let circles = choices.shaderData
        let markers = try render("scan-sites", background: city, scan: choices, instance: nil)
        for j in [8, 12, 16] {
            let x = Int(circles[j]), top = Int(circles[j+1] - circles[j+2])
            precondition((top-2...top+2).contains { markers[$0 * width + x] & 255 > 155 })
        }
        let selected = scan.choose(frame: choices, x: Double(circles[12]), y: Double(circles[13]), seconds: 6)!
        let c = selected.center
        let building = SphereInstance(center: [Float(c.xMeters), Float(c.yMeters), Float(c.zMeters)],
                                      radius: Float(selected.parameters.diameterMeters / 2), origin: .zero)
        let grow = try render("scan-grow", background: city, scan: step(7.3), instance: nil)
        let reveal = try render("scan-reveal", background: city, scan: step(8.5), instance: building)
        precondition(grow != markers && reveal != grow && step(9.5).phase == .finished)
        print("Scan passed. Camera luma, pulse, three positions, selection, growth and reveal.")

        let camera = try render(visibility: 0)
        let raw = try render("off", quality: .off)
        let lit = try render("high")
        let balanced = try render("balanced", quality: .balanced)
        let compact = try render("compact", quality: .compact)
        let noGlow = try render("zero", strength: 0)
        let dark = try render("dark", display: SphereDisplay(emission: 0))
        let recovery = try render(visibility: 0.5)
        let moved = try render("pan", yaw: 0.53)
        let away = try render(yaw: 1.4)
        let back = try render()
        precondition(away == camera && back == lit)
        var clipped = 0, rawClipped = 0, covered = 0, whites = 0
        for i in camera.indices {
            let x = i % width, y = i / width
            if abs(x - 960) > 300 || abs(y - 540) > 300 {
                precondition(camera[i] == lit[i] && camera[i] == balanced[i] && camera[i] == compact[i])
            } else {
                precondition(camera[i] == moved[i])
            }
            guard raw[i] != camera[i] else {
                precondition(noGlow[i] == camera[i] && dark[i] == camera[i])
                continue
            }
            covered += 1
            precondition((lit[i] >> 16) & 255 < 255 && (lit[i] >> 8) & 255 < 255)
            if lit[i] & 255 == 255 { clipped += 1 }
            if raw[i] & 255 == 255 { rawClipped += 1 }
            if (lit[i] >> 16) & 255 > 230 { whites += 1 }
            if dark[i] & 255 >= 45 {
                // Only a partially covered tangent can show the bright wall
                // through a blackout. Interior pixels stay opaque.
                let radius = 1200 * 80 / sqrt(500.0 * 500 - 80 * 80)
                let distance = hypot(Double(x) + 0.5 - 960, Double(y) + 0.5 - 540)
                precondition(abs(distance - radius) < 1.5 && dark[i] & 255 <= camera[i] & 255)
            }
        }
        precondition(covered > 85000 && clipped < rawClipped && clipped == 0 && whites > 2500)
        // A shallow tangent must resolve into a ramp rather than one abrupt step.
        let edge = (960...982).map { Int(noGlow[346 * width + $0] & 255) }
        let jump = zip(edge, edge.dropFirst()).map { abs($1 - $0) }.max()!
        precondition(edge.first! > 190 && edge.last! < 20 && jump <= 50)
        print("Crown tangent passed. Largest adjacent blue change \(jump) codes.")
        let crown = 370 * width + 960, rim = 635 * width + 960
        precondition(lit[crown] & 255 > 190 && (lit[crown] >> 8) & 255 < 130)
        precondition((lit[rim] >> 8) & 255 > 190)
        let gradient = (350...430).map { Int((lit[$0 * width + 960] >> 8) & 255) }
        precondition(Set(gradient).count > 55)
        precondition(zip(gradient, gradient.dropFirst()).allSatisfy { abs($1 - $0) <= 4 })
        precondition(recovery[crown] & 255 > camera[crown] & 255 && recovery[crown] & 255 < lit[crown] & 255)
        let near = 540 * width + 1160, far = near + 24
        let peak = try render(strength: 1)
        precondition(peak[near] & 255 > lit[near] & 255 && lit[near] & 255 > lit[far] & 255)
        precondition(lit[far] & 255 > camera[far] & 255 && balanced[near] & 255 > camera[near] & 255)
        // Quarter-pixel pans through a downsample-cell boundary should not flash.
        var last = Int(lit[near] & 255)
        for step in 1...8 {
            let frame = try render(yaw: Float(step) * 0.25 / 1200)
            let current = Int(frame[near] & 255)
            precondition(abs(current - last) <= 3)
            last = current
        }
        let light = 550 * width + 1160
        precondition(abs(Int(peak[light] & 255) - Int(camera[light] & 255)) <= 1)
        print("Optics passed. Covered \(covered), blue clipping \(rawClipped) → \(clipped), bright eye samples \(whites).")
        print("Green gradient levels \(Set(gradient).count), near/far/sky \(lit[near]&255)/\(lit[far]&255)/\(camera[far]&255).")

        let origin = WorldPoint.companion.create(xMeters: 0, yMeters: 0, zMeters: 0)!
        func patch(_ x: Double, _ y: Double, _ w: Double, _ h: Double) -> SpillPatch {
            let center = WorldPoint.companion.create(xMeters: (x - 960) / 2.4, yMeters: (540 - y) / 2.4,
                                                     zMeters: -500)!
            return SpillPatch(SpillRegion.companion.create(origin: origin, center: center,
                                                          widthDegrees: w, heightDegrees: h)!)
        }
        let wall = patch(620, 600, 13, 6)
        let road = patch(960, 820, 23, 6)
        let spill = SpillLighting(facade: wall, pavement: road, strength: 0.65)
        let blue = try render("blue", spill: spill)
        let violet = try render("violet", display: SphereDisplay(palette: DisplayPalette.companion.VIOLET),
                                spill: spill)
        let amber = try render("amber", display: SphereDisplay(palette: DisplayPalette.companion.AMBER),
                               spill: spill)
        let blackout = try render("blackout", display: SphereDisplay(emission: 0), spill: spill)
        let half = try render(visibility: 0.5, spill: spill)
        let noBloom = try render(strength: 0, spill: spill)
        let dim = try render(display: SphereDisplay(emission: 0.45), spill: spill)
        precondition(blackout == dark)
        for i in [600 * width + 620, 820 * width + 960] {
            let base = lit[i] & 255
            let b = blue[i] & 255
            let v = (violet[i] >> 16) & 255
            let a = (amber[i] >> 16) & 255
            precondition(b > base + 15 && a > base + 15 && v > base + 8)
            precondition(b > (blue[i] >> 16) & 255 && a > amber[i] & 255 && v < violet[i] & 255)
            precondition(half[i] & 255 > base && half[i] & 255 < b && noBloom[i] == blue[i])
            precondition(dim[i] & 255 > base && dim[i] & 255 < b)
            print("Spill sample \(i): base \(base), blue B \(b), violet R \(v), amber R \(a).")
        }
        // Sky, distant building, bright lights and black gaps within each area.
        for i in [35 * width + 770, 590 * width + 330, 615 * width + 620,
                  800 * width + 960, 630 * width + 620, 840 * width + 960] {
            for frame in [blue, violet, amber, blackout] { precondition(frame[i] == camera[i]) }
        }
        precondition(blue[601 * width + 620] & 255 > blue[600 * width + 620] & 255)
        let overlap = SpillLighting(facade: patch(960, 540, 16, 16), strength: 1)
        let overShell = try render(spill: overlap)
        for i in camera.indices where noGlow[i] != camera[i] { precondition(overShell[i] == lit[i]) }
        // Isolate a moving wall over uniform gray. Check both sides of each
        // projected axis at the center, inside the feather and past its limit.
        let gray = testImage(uniform: true)
        // A flat receiver isolates the foot shadow from variations in the
        // camera pixels. At this pose the front of the plinth ends at y=665.
        let driveway = patch(960, 682, 24, 6)
        let ground = SpillLighting(pavement: driveway, strength: 0.8)
        let unlit = SphereDisplay(emission: 0)
        let contact = try render("contact", strength: 0, display: unlit, spill: ground, background: gray)
        let reflected = try render(strength: 0, spill: ground, background: gray)
        let disabled = try render(strength: 0, spill: SpillLighting(pavement: driveway), background: gray)
        let foot = 667 * width + 960, pool = 690 * width + 960
        precondition(contact[foot] & 255 < 40 && contact[pool] & 255 == 48)
        precondition(reflected[pool] & 255 > reflected[foot] & 255 + 25)
        precondition(disabled[foot] & 255 == 48 && disabled[pool] & 255 == 48)
        let rolled = try render(strength: 0, display: unlit, spill: ground,
                                pose: snapshot(yaw: 0, roll: .pi / 2), background: gray)
        precondition(rolled[540 * width + 832] & 255 < 40 && rolled[540 * width + 809] & 255 == 48)
        print("Footprint passed. Camera roll, shadow, grazing light and zero spill.")
        let wallOnly = SpillLighting(facade: wall, strength: 1)
        let home = try render(strength: 0, spill: wallOnly, background: gray)
        for pose in [snapshot(yaw: 0.17, roll: 0.37), snapshot(yaw: -0.10, roll: -0.45, lateral: 0.30)] {
            let rotated = try render(strength: 0, spill: wallOnly, pose: pose, background: gray)
            for axis in [wall.right, wall.up] {
                for offset: Float in [-1.04, -0.65, 0, 0.65, 1.04] {
                    let p = pose.projection * pose.view * SIMD4(wall.center + offset * axis, 1)
                    let x = Int((1 + p.x / p.w) * 960), y = Int((1 - p.y / p.w) * 540)
                    let value = rotated[y * width + x] & 255
                    precondition(abs(offset) < 1 ? value > 60 : value == 48)
                }
            }
        }
        let behind = try render(yaw: .pi, strength: 0, spill: wallOnly, background: gray)
        precondition(behind.allSatisfy { $0 & 255 == 48 })
        let returned = try render(strength: 0, spill: wallOnly, background: gray)
        precondition(returned == home)
        print("Spill passed. Palette, power, texture, protected pixels, shell coverage, roll, yaw and return.")
        let show = CharacterAnimation(seed: 14)
        show.style = .lightShow
        for time in [0.0, 0.7, 9.5, 11, 13.5, 19, 25, 26.75, 28, 29.5, 31, 35, 39, 43, 50, 54, 56.5, 59, 59.99, 60, 60.7] {
            show.update(timestampSeconds: time)
            let sample = SphereDisplay(character: show)
            let frame = try render("show-\(time)", display: sample, spill: spill)
            if time == 0 || time == 59.99 || time == 60 { precondition(frame == dark) }
            if time == 0.7 || time == 60.7 { precondition(frame == blue) }
            let wallPixel = frame[600 * width + 620]
            if time == 35 { precondition(wallPixel & 255 > (wallPixel >> 8) & 255) }
            if time == 39 { precondition(frame[600 * width + 620] == violet[600 * width + 620]) }
            if time == 43 { precondition(frame[600 * width + 620] == amber[600 * width + 620]) }
        }
        print("Minute show passed. Spill cues, dark seam and repeatable wake.")
        func trace(_ corners: [(Double, Double)], depth: Double = 50) -> RoofMask {
            var line = Roofline.companion.EMPTY.adjusted(depthMeters: depth)!
            for (x, y) in corners {
                let p = WorldPoint.companion.create(xMeters: (x - 960) / 2.4, yMeters: (540 - y) / 2.4,
                                                    zMeters: -500)!
                let tap = SpherePlacement(origin: origin, center: p, parameters: PlacementParameters.companion.DEFAULT)
                line = line.marked(index: line.count, selection: tap)!
            }
            return RoofMask(line)
        }
        let roof = trace([(-200, 600.5), (2150, 600.5)])
        let protected = try render(spill: ground, background: gray, roof: roof)
        precondition(protected[foot] & 255 == 48 && protected[pool] & 255 == 48)
        for quality: OpticalPass.Quality in [.off, .balanced, .high, .compact] {
            let frame = try render(quality: quality, spill: spill, roof: roof)
            let base = quality == .off ? raw : quality == .balanced ? balanced : quality == .compact ? compact : lit
            let boundary = 600 * width + 960
            precondition(frame[crown] == base[crown])
            precondition(frame[boundary] & 255 > camera[boundary] & 255 + 20)
            precondition(frame[boundary] & 255 + 20 < base[boundary] & 255)
            // Includes lit shell, plinth, lower halo, facade and road.
            precondition(frame[(601 * width)...].elementsEqual(camera[(601 * width)...]))
        }
        // A completely hidden display must not feed glow above the roof.
        let hidden = try render(strength: 1, roof: trace([(460, 330), (1460, 330)]))
        precondition(hidden == camera)
        let compactHidden = try render(quality: .compact, strength: 1, roof: trace([(460, 330), (1460, 330)]))
        precondition(compactHidden == camera)
        let halfHidden = try render(visibility: 0.5, spill: spill, roof: roof)
        precondition(halfHidden[(601 * width)...].elementsEqual(camera[(601 * width)...]))
        let wallEdge = trace([(960, 550), (1600, 550)])
        for (depth, expected) in [(50.0, 953), (100.0, 956)] {
            let relative = trace([(960, 550), (1600, 550)], depth: depth)
            let shifted = try render(strength: 0, pose: snapshot(yaw: 0, lateral: 0.30),
                                     background: gray, roof: relative)
            let start = (900...1010).first { shifted[610 * width + $0] & 255 == 48 }!
            precondition(abs(start - expected) <= 1)
        }
        let centered = try render(strength: 0, background: gray, roof: wallEdge)
        precondition(centered[610 * width + 959] & 255 > 180 && centered[610 * width + 960] & 255 == 48)
        let horizon = trace([(-250, 540), (2200, 540)])
        for angle: Float in [0.4, -0.5] {
            let rotated = try render(strength: 0, pose: snapshot(yaw: 0, roll: angle), background: gray, roof: horizon)
            for x in stride(from: 890, through: 1030, by: 10) {
                let y = 540 + (Float(x) + 0.5 - 960) * tan(angle)
                let edge = (480...610).first { rotated[$0 * width + x] & 255 == 48 }!
                precondition(abs(Float(edge) - y) <= 1)
            }
        }
        for quality: OpticalPass.Quality in [.high, .compact] {
            let portrait = try render(quality: quality, strength: 0, pose: snapshot(yaw: 0, width: height, height: width),
                                      background: gray, roof: horizon)
            precondition(portrait[959 * height + 540] & 255 > 180 && portrait[960 * height + 540] & 255 == 48)
        }
        // Place the world marker 80 m below the building. Under roll and yaw,
        // verify the hollow guide follows the calibrated ray at native resolution.
        for pose in [snapshot(yaw: 0.19, roll: -0.2), snapshot(yaw: 0, width: 1081, height: 1919)] {
            let frame = try render(quality: .compact, strength: 0, pose: pose,
                                   background: gray, roof: horizon, marker: 80)
            let p = pose.projection * pose.view * SIMD4<Float>(0, -80, -500, 1)
            let w = Int(pose.viewport.width), h = Int(pose.viewport.height)
            let cx = (1 + p.x / p.w) * Float(w) / 2, cy = (1 - p.y / p.w) * Float(h) / 2
            let ring = frame.indices.filter { frame[$0] == 0xffff00ff }
            precondition(ring.count > 80 && frame[Int(cy) * w + Int(cx)] & 255 == 48)
            let x = Float(ring.reduce(0) { $0 + $1 % w }) / Float(ring.count) + 0.5
            let y = Float(ring.reduce(0) { $0 + $1 / w }) / Float(ring.count) + 0.5
            precondition(hypot(x - cx, y - cy) < 1)
        }
        let homeAgain = try render(strength: 0, background: gray, roof: wallEdge)
        precondition(homeAgain == centered)
        var guide = wallEdge
        guide.editing = true
        guide.selected = 0
        let editing = try render(quality: .off, roof: guide)
        precondition(editing[550 * width + 960] & 255 < 40)
        let stepped = trace([(680, 648), (875, 648), (875, 607), (1000, 607), (1000, 636), (1260, 636)])
        _ = try render("roof", spill: spill, background: testImage(roof: true), roof: stepped)
        print("Roof passed. Fractional coverage, hidden energy, offscreen endpoints, roll, parallax, resize and editing.")
        print("Compact rendering passed. Portrait boundary, marker reprojection and return to high.")

    }

    /// Synchronize for measurement only. No drawable, ARKit, pixel readback or presentation.
    static func profile(device: MTLDevice, queue: MTLCommandQueue, image: CVPixelBuffer,
                        cameraPass: CameraPass, pass: OpticalPass, target: MTLRenderPassDescriptor) throws {
        let large = SphereInstance(center: [0, 0, -500], radius: 175, origin: .zero)
        let pose = snapshot(yaw: 0)
        for tier: OpticalPass.Quality in [.high, .compact] {
            pass.quality = tier
            let show = CharacterAnimation(seed: 14)
            show.style = .lightShow
            show.update(timestampSeconds: 0)
            var wall = [Double](), gpu = [Double]()
            var initial = 0
            for index in -5...60 {
                try autoreleasepool {
                    let start = ProcessInfo.processInfo.systemUptime
                    show.update(timestampSeconds: 35 + Double(index) / 6)
                    let cmd = queue.makeCommandBuffer()!
                    try pass.encode(image: image, cameraPass: cameraPass, camera: pose, commands: cmd,
                                    target: target, sphere: large, display: SphereDisplay(character: show),
                                    visibility: 1, bloomStrength: 0.35)
                    cmd.commit()
                    cmd.waitUntilCompleted()
                    precondition(cmd.status == .completed)
                    if index == -1 { initial = device.currentAllocatedSize }
                    if index >= 0 {
                        wall.append(1000 * (ProcessInfo.processInfo.systemUptime - start))
                        if cmd.gpuEndTime > cmd.gpuStartTime { gpu.append(1000 * (cmd.gpuEndTime - cmd.gpuStartTime)) }
                    }
                }
            }
            func summary(_ samples: [Double]) -> String {
                guard !samples.isEmpty else { return "unavailable" }
                let sorted = samples.sorted()
                return String(format: "%.2f/%.2f", sorted[sorted.count / 2], sorted[Int(ceil(Double(sorted.count) * 0.95)) - 1])
            }
            print("Synthetic \(tier) · median/p95 ms · wall \(summary(wall)), GPU \(summary(gpu)), Metal bytes \(initial) → \(device.currentAllocatedSize)")
        }
    }

    static func snapshot(yaw: Float, roll: Float = 0, lateral: Float = 0,
                         width: Int = width, height: Int = height) -> CameraSnapshot {
        var view = simd_float4x4(simd_quatf(angle: -roll, axis: [0, 0, 1]) *
                                 simd_quatf(angle: -yaw, axis: [0, 1, 0]))
        view.columns.3 = view * SIMD4(-lateral, 0, 0, 1)
        let near = Float(CameraSnapshot.near), far = Float(CameraSnapshot.far)
        var p = simd_float4x4(diagonal: [2400/Float(width), 2400/Float(height), far / (near - far), 0])
        p.columns.2.w = -1
        p.columns.3.z = near * p.columns.2.z
        return CameraSnapshot(timestamp: 1, viewport: CGSize(width: width, height: height),
                              view: view, projection: p, imageToDisplay: .identity)
    }

    static func testImage(uniform: Bool = false, roof: Bool = false, skyline: Bool = false) -> CVPixelBuffer {
        let options: [CFString: Any] = [kCVPixelBufferMetalCompatibilityKey: true,
                                       kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any]]
        var image: CVPixelBuffer?
        precondition(CVPixelBufferCreate(nil, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                        options as CFDictionary, &image) == kCVReturnSuccess)
        let buffer = image!
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        for plane in 0...1 {
            let bytes = CVPixelBufferGetBaseAddressOfPlane(buffer, plane)!.assumingMemoryBound(to: UInt8.self)
            let stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, plane)
            for y in 0..<CVPixelBufferGetHeightOfPlane(buffer, plane) {
                for x in 0..<width {
                    let light = abs(y - 550) < 4 && (abs(x - 1160) < 5 || abs(x - 960) < 5)
                    var value: UInt8 = light ? 248 : UInt8(8 + y / 64)
                    if (430...790).contains(x) && (510...690).contains(y) {
                        value = y % 20 < 8 ? 39 : 25
                        if x % 48 < 4 || y % 20 == 1 { value = 66 }
                        if abs(y - 615) < 3 && x % 100 < 26 { value = 246 }
                        if abs(y - 630) < 3 { value = 0 }
                    } else if (680...1260).contains(x) && (720...920).contains(y) {
                        value = UInt8(35 + (x * 53 + y * 31) % 12)
                        if abs(y - 800) < 3 && x % 60 < 10 { value = 248 }
                        if abs(y - 840) < 3 { value = 0 }
                    } else if (260...385).contains(x) && (365...700).contains(y) {
                        value = (x % 18 < 5 && y % 19 < 6) ? 92 : 21
                    }
                    if roof && (680..<1260).contains(x) {
                        let top = x < 875 ? 648 : x < 1000 ? 607 : 636
                        if y >= top {
                            value = y - top < 5 ? 49 : 22
                            if x % 40 < 17 && (y - top) % 32 > 16 {
                                value = (x / 40 + y / 32) % 7 == 0 ? 120 : 11
                            }
                        }
                    }
                    if skyline {
                        let u = x * 160 / width, v = y * 160 / height
                        value = v < 90 ? 5 : ((v * 160 + u) % 7 < 3 ? 120 : 48)
                    }
                    bytes[y * stride + x] = plane == 0 ? (uniform ? 48 : value) : 128
                }
            }
        }
        return buffer
    }
}
