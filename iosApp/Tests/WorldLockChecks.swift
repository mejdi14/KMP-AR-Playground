import ARKit
import Combine
import Metal
import SharedLogic
import UIKit
import simd

@main
struct WorldLockChecks {
    static let size = CGSize(width: 1920, height: 1080)
    static let bounds = CGRect(x: 0, y: 0, width: 640, height: 360)
    static let tap = CGPoint(x: 392, y: 156)
    static let home = SIMD3<Float>(2, 1, -3)

    // Shared with Android. Camera-to-world orientation, top-left pixel coordinates.
    private struct Replay: Decodable {
        struct Frame: Decodable {
            let name: String
            let seconds: Double
            let position: SIMD3<Float>
            let xyzw: SIMD4<Float>
            let center: SIMD2<Float>?
        }
        let width, height: Int
        let fx, fy, cx, cy: Double
        let tap: SIMD2<Double>
        let distanceMeters, diameterMeters: Double
        let frames: [Frame]

        func snapshot(_ frame: Frame) -> CameraSnapshot {
            var pose = simd_float4x4(simd_quatf(vector: frame.xyzw))
            pose.columns.3 = SIMD4(frame.position, 1)
            let near = Float(CameraSnapshot.near), far = Float(CameraSnapshot.far)
            let w = Double(width), h = Double(height)
            var p = simd_float4x4(diagonal: [Float(2 * fx / w), Float(2 * fy / h), far / (near - far), 0])
            p.columns.2.x = Float(1 - 2 * cx / w)
            p.columns.2.y = Float(2 * cy / h - 1)
            p.columns.2.w = -1
            p.columns.3.z = near * p.columns.2.z
            return CameraSnapshot(timestamp: frame.seconds, viewport: CGSize(width: width, height: height),
                                  view: pose.inverse, projection: p, imageToDisplay: .identity)
        }
    }

    @MainActor static func main() throws {
        guard CommandLine.arguments.count == 4 else {
            print("Usage: world-lock Sphere.metal first-frame.bgra skyline-replay.json")
            exit(2)
        }
        let url = URL(fileURLWithPath: CommandLine.arguments[3])
        let replay = try JSONDecoder().decode(Replay.self, from: Data(contentsOf: url))
        let start = replay.snapshot(replay.frames[0])
        precondition(start.viewport == size && replay.frames[0].position == home)
        precondition(replay.tap == SIMD2(tap.x * 3, tap.y * 3))
        let display = DisplayedCamera(camera: start, orientation: .landscapeLeft, bounds: bounds)
        func select(_ point: CGPoint = tap, _ orientation: UIInterfaceOrientation = .landscapeLeft,
                    _ rect: CGRect = bounds, _ viewport: CGSize = size, _ timestamp: Double = 1.03)
        -> SpherePlacement? {
            display.placement(at: point, orientation: orientation, bounds: rect,
                              drawableSize: viewport, latestTimestamp: timestamp)
        }
        precondition(select(tap, .landscapeRight) == nil)
        precondition(select(tap, .landscapeLeft, bounds.insetBy(dx: 4, dy: 2)) == nil)
        precondition(select(tap, .landscapeLeft, bounds, .zero) == nil)
        precondition(select(tap, .landscapeLeft, bounds, size, 1.3) == nil)
        precondition(select(CGPoint(x: -1, y: 0)) == nil)
        precondition(snapshot(translation: [.nan, 0, 0]).placementCamera == nil)
        func checkView(_ view: simd_float4x4) -> Bool {
            CameraSnapshot(timestamp: 1, viewport: size, view: view, projection: start.projection,
                           imageToDisplay: .identity).placementCamera != nil
        }
        var noisy = start.view
        noisy.columns.3.w = Float(1).nextUp
        precondition(checkView(noisy))
        noisy.columns.0 *= 1.01
        precondition(!checkView(noisy))

        let correction = simd_float3x3(simd_quatf(angle: 0.006, axis: SIMD3<Float>(0, 1, 0)))
        let moved = snapshot(yaw: 0.006, roll: -0.3, translation: [0.30, -0.05, 0.2])
        let revised = moved.corrected(by: correction)
        let unbiased = snapshot(roll: -0.3, translation: [0.30, -0.05, 0.2])
        precondition(simd_almost_equal_elements(revised.view, unbiased.view, 1e-5))
        let revisedTap = DisplayedCamera(camera: revised, orientation: .landscapeLeft, bounds: bounds)
            .placement(at: tap, orientation: .landscapeLeft, bounds: bounds, drawableSize: size, latestTimestamp: 1.03)!
        let revisedPixel = revised.placementCamera!.projectSphere(placement: revisedTap)!
        precondition(abs(revisedPixel.center.xPixels - 1176) < 0.01 && abs(revisedPixel.center.yPixels - 468) < 0.01)
        precondition(simd_distance(moved.view.inverse.columns.3, revised.view.inverse.columns.3) < 1e-5)
        let controller = SkylinePlacement()
        var changes = 0
        let observation = controller.objectWillChange.sink { changes += 1 }
        defer { observation.cancel() }
        let selection = select()!
        checkTracking(start, selection)
        precondition(!controller.place(selection))
        controller.updateTracking(.tracking)
        precondition(changes > 0)
        controller.manual()
        let beforePlacement = changes
        precondition(controller.mode == .aiming && controller.place(selection))
        precondition(changes > beforePlacement)
        precondition(controller.mode == .adjusting)
        precondition(controller.spill.strength == 0.25 && controller.spill.street?.count == 68)
        precondition(controller.spill.streetData.prefix(4).elementsEqual([1, 0, 0, 0]))
        precondition(controller.parameters!.diameterMeters == replay.diameterMeters &&
                     controller.parameters!.distanceMeters == replay.distanceMeters)
        controller.cancel()
        precondition(controller.mode == .aiming && controller.sphere == nil && controller.spill.street == nil)
        precondition(controller.place(selection))
        let fixed = controller.sphere!
        controller.lock()
        precondition(controller.mode == .locked && !controller.place(select(.zero)!))
        let beforeAddition = changes
        let street = controller.spill.streetData
        let anchor = controller.anchorPoint
        controller.model = .unit01
        precondition(changes > beforeAddition && controller.model.credit != nil)
        precondition(controller.mode == .aiming && controller.addingModel && controller.sphere == nil)
        precondition(controller.instances[.sphere] == fixed && controller.anchorPoint == anchor)
        precondition(controller.place(select(.zero)!))
        controller.setTurn(35)
        controller.lock()
        let unit = controller.instances[.unit01]!
        precondition(unit.center != fixed.center && controller.instances[.sphere] == fixed)
        precondition(controller.spill.streetData == street && controller.anchorPoint == anchor)
        controller.setAligning(true)
        precondition(!controller.aligning)
        controller.model = .sphere
        precondition(controller.mode == .locked && controller.sphere == fixed && controller.turn == 0)
        controller.model = .unit01
        precondition(controller.sphere == unit && controller.turn == 35)
        controller.beginAdjusting()
        controller.setTurn(80)
        precondition(controller.sphere != unit && controller.instances[.sphere] == fixed)
        controller.cancel()
        precondition(controller.sphere == unit && controller.turn == 35)
        controller.model = .shinji
        precondition(controller.place(select(CGPoint(x: 120, y: 120))!))
        precondition(controller.instances.count == 3)
        controller.updateTracking(.limited)
        controller.updateTracking(.tracking)
        precondition(controller.mode == .adjusting && controller.instances[.unit01] == unit)
        controller.cancel()
        precondition(controller.model == .unit01 && controller.instances.count == 2)
        controller.removeSelectedModel()
        precondition(controller.model == .sphere && controller.instances.count == 1 && controller.sphere == fixed)
        controller.setStyle(.lightShow)
        precondition(controller.display(at: 10).emission == 0)
        let spin = controller.display(at: 38)
        precondition(spin.layers.y == 1 && spin.motion.x > 0)
        controller.updateTracking(.limited)
        controller.updateTracking(.relocalizing)
        controller.updateTracking(.tracking)
        precondition(controller.display(at: 46).motion == spin.motion)
        controller.setAligning(true)
        controller.setAligning(false)
        precondition(controller.display(at: 57).motion == spin.motion)
        controller.togglePlayback()
        controller.updateTracking(.interrupted)
        controller.updateTracking(.tracking)
        var paused = spin.motion
        precondition(paused.w > 0)
        paused.w = 0 // Freeze at the same spin phase with the shutter filter off.
        precondition(controller.playbackPaused && controller.display(at: 64).motion == paused)
        controller.togglePlayback()
        precondition(controller.display(at: 80).motion == spin.motion)
        precondition(controller.display(at: 87).layers.z == 1)
        controller.restartPlayback()
        precondition(controller.display(at: 90).emission == 0)
        controller.setSystemReducedMotion(true)
        precondition(controller.display(at: 118).motion.x == 0 && !controller.settings.reducedMotion)
        controller.setReducedMotion(true)
        controller.setSystemReducedMotion(false)
        precondition(controller.display(at: 118).motion.x == 0)
        controller.setReducedMotion(false)
        precondition(controller.display(at: 118).motion == spin.motion)
        controller.setStyle(.blueCharacter)
        precondition(controller.display(at: 119).emission == 0 && controller.display(at: 154).layers == .zero)
        precondition(controller.sphere == fixed)
        controller.markRecipient(select(.zero)!)
        precondition(controller.spill.facade == nil)
        controller.editLighting(.facade)
        controller.markRecipient(select(.zero)!)
        precondition(controller.spill.facade != nil && controller.sphere == fixed)
        controller.setStrengths(spill: 0.88, bloom: 0.13)
        controller.setStrengths(spill: .nan, bloom: 0.8)
        precondition(controller.spill.strength == 0.88 && controller.settings.bloomStrength == 0.13)
        controller.editLighting(.pavement)
        precondition(controller.selectedRegion == nil)
        controller.markRecipient(select()!)
        precondition(controller.spill.pavement != nil && controller.sphere == fixed)
        precondition(controller.spill.streetData[0] == 0)
        controller.updateRegion(nil)
        precondition(controller.spill.pavement == nil && controller.spill.facade != nil)
        precondition(controller.spill.streetData[0] == 1)
        controller.markRoof(selection)
        precondition(controller.roof.points.isEmpty)
        controller.editRoof(true)
        precondition(controller.spill.editing == nil && controller.acceptingMarks)
        controller.markRoof(select(.zero)!)
        controller.markRoof(selection)
        let points = controller.roof.points
        precondition(points.count == 2 && points[0] != points[1])
        controller.selectCorner(0)
        controller.markRoof(selection)
        precondition(controller.roof.points[0] == points[1] && controller.roof.selected == -1)
        controller.undoRoof()
        precondition(controller.roof.points == points)
        controller.updateRoof(controller.roofline.adjusted(depthMeters: 50))
        precondition(controller.roof.points != points && controller.roofline.depthMeters == 50)
        controller.updateRoof(controller.roofline.cleared())
        precondition(controller.roof.points.isEmpty)
        controller.undoRoof()
        controller.undoRoof()
        precondition(controller.roof.points == points && controller.sphere == fixed)
        controller.updateTracking(.limited)
        controller.markRoof(selection)
        precondition(!controller.roof.editing && !controller.acceptingMarks && controller.roof.points == points)
        controller.updateTracking(.tracking)
        controller.editRoof(true)
        let distance = PlacementAdjustment.distance.updating(controller.parameters!, to: 625)!
        precondition(!controller.adjust(distance))
        controller.beginAdjusting()
        precondition(controller.spill.editing == nil && !controller.roof.editing)
        let tooClose = PlacementAdjustment.distance.updating(controller.parameters!, to: 25)!
        precondition(!controller.adjust(tooClose) && controller.sphere == fixed)
        precondition(controller.adjust(distance))
        let diameter = PlacementAdjustment.diameter.updating(controller.parameters!, to: 205)!
        precondition(controller.adjust(diameter))
        precondition(PlacementAdjustment.diameter.updating(diameter, to: .infinity) == nil)
        // Resizing keeps the base standing on the tapped point.
        let lift = Float(102.5 * SphereProfile.shared.CENTER_ABOVE_GROUND)
        let expected = home + (fixed.center - home) * 1.25 + SIMD3(0, lift, 0)
        precondition(simd_distance(expected, controller.sphere!.center) < 0.001 && controller.sphere!.radius == 102.5)
        precondition(simd_distance(fixed.front, controller.sphere!.front) < 1e-6)
        controller.cancel()
        precondition(controller.mode == .locked && controller.sphere == fixed)
        controller.updateTracking(.limited)
        precondition(controller.mode == .recovering && controller.sphere == fixed)
        controller.updateTracking(.tracking)
        precondition(controller.mode == .locked && controller.sphere == fixed)

        let device = MTLCreateSystemDefaultDevice()!
        let queue = device.makeCommandQueue()!
        let source = try String(contentsOfFile: CommandLine.arguments[1], encoding: .utf8)
        let directory = URL(fileURLWithPath: CommandLine.arguments[1]).deletingLastPathComponent()
        let displays = try String(contentsOf: directory.appendingPathComponent("../../shaders/Displays.h"), encoding: .utf8)
        let expanded = source.replacingOccurrences(of: #"#include "../../shaders/Displays.h""#, with: displays)
        let library = try device.makeLibrary(source: expanded, options: nil)
        let pass = try SpherePass(device: device, library: library, meshURL: nil)
        let asset = directory.appendingPathComponent("Models/MputtoSphere.bin")
        let imported = try SpherePass(device: device, library: library, meshURL: asset)
        var importedInitial = [UInt32]()
        let hidden = render(pass, queue, start, fixed, visibility: 0)
        precondition(hidden.allSatisfy { $0 == 0 })
        try checkShell(pass, queue, fixed)
        try checkCharacter(pass, queue)
        var peak: Float = 0
        var silhouettePeak = 0.0
        var initial = [UInt32]()
        var health = TrackingHealth(now: 0)
        for (index, frame) in replay.frames.enumerated() {
            let camera = replay.snapshot(frame)
            precondition(health.accepts(camera.timestamp, now: frame.seconds))
            health.receive(.normal, camera: camera, now: frame.seconds)
            precondition(health.poll(now: frame.seconds).reason == .normal)
            let sphere = controller.sphere!
            precondition(controller.mode == .locked && sphere == fixed)
            let pixels = render(pass, queue, camera, sphere)
            let candidate = render(imported, queue, camera, sphere)
            precondition(candidate.allSatisfy { $0 == 0 } == pixels.allSatisfy { $0 == 0 })
            if index == 0 {
                precondition(candidate != pixels)
                importedInitial = candidate
                initial = pixels
                try pixels.withUnsafeBytes { bytes in
                    try Data(bytes).write(to: URL(fileURLWithPath: CommandLine.arguments[2]))
                }
            }
            if index == replay.frames.count - 1 {
                precondition(candidate == importedInitial, "Imported mesh moved on return")
                precondition(pixels == initial, "Pan return changed the unanimated frame")
            }

            let clip = sphere.clipTransform(camera: camera) * SIMD4<Float>(0, 0, 0, 1)
            let projection = camera.placementCamera!.projectSphere(placement: selection)
            guard let expected = frame.center else {
                precondition(clip.w < 0 && projection == nil && pixels.allSatisfy { $0 == 0 })
                continue
            }
            let center = SIMD2((1 + clip.x / clip.w) * 960, (1 - clip.y / clip.w) * 540)
            guard let projection else { preconditionFailure("Missing projection at \(frame.name)") }
            let shared = SIMD2(Float(projection.center.xPixels), Float(projection.center.yPixels))
            peak = max(peak, simd_distance(center, expected), simd_distance(shared, expected))
            precondition(clip.w > 0 && peak <= 1, "pose \(frame.name), center \(peak)")
            let visible = CGRect(origin: .zero, size: size).contains(CGPoint(x: CGFloat(expected.x), y: CGFloat(expected.y)))
            precondition(projection.center.inViewport == visible)
            guard visible else {
                precondition(pixels.allSatisfy { $0 == 0 })
                continue
            }
            let error = edgeError(pixels, sphere, camera, replay)
            silhouettePeak = max(silhouettePeak, error)
            precondition(error <= 1, "pose \(frame.name), silhouette \(error)")
        }
        precondition(!controller.correctionEnabled && !controller.acceptingMarks)
        controller.setCorrection(true)
        precondition(controller.correctionEnabled)
        controller.setAligning(true)
        precondition(controller.acceptingMarks && !controller.correctionEnabled)
        controller.updateTracking(.limited)
        precondition(!controller.aligning && !controller.realign(selection))
        controller.updateTracking(.tracking)
        controller.setAligning(true)
        controller.setAligning(false)
        precondition(controller.mode == .locked && controller.sphere == fixed && controller.roof.points == points)
        controller.setAligning(true)
        precondition(controller.realign(select(.zero)!))
        precondition(!controller.aligning && !controller.acceptingMarks && !controller.canUndoRoofline)
        precondition(controller.roof.points != points && controller.spill.facade != nil && controller.sphere != fixed)
        controller.setCorrection(true)
        controller.reset()
        precondition(!controller.correctionEnabled && !controller.aligning)
        precondition(controller.spill.street == nil)
        precondition(controller.spill.facade == nil && controller.settings.spillStrength == 0.88)
        precondition(controller.roof.points.isEmpty && !controller.canUndoRoofline)
        precondition(controller.sphere == nil && controller.mode == .scanning)
        controller.updateTracking(.tracking)
        precondition(controller.mode == .aiming && controller.place(selection))
        print("World lock passed. \(replay.frames.count) poses, max center error \(peak) px, silhouette \(silhouettePeak) px.")
    }

    private static func checkShell(_ pass: SpherePass, _ queue: MTLCommandQueue,
                                   _ fixed: SphereInstance) throws {
        let expected = simd_normalize(SIMD3(home.x - fixed.center.x, 0, home.z - fixed.center.z))
        precondition(simd_distance(expected, fixed.front) < 1e-6)
        let camera = snapshot()
        let c = camera.view.inverse * SIMD4<Float>(0, 0, -500, 1)
        let centered = SphereInstance(center: [c.x, c.y, c.z], radius: 80, origin: home)
        let lit = render(pass, queue, camera, centered)
        let dark = render(pass, queue, camera, centered, display: SphereDisplay(emission: 0))
        // Front meridian on a 500 m axis. The cut projects at y=605 and the foot at y=619.
        let upper = lit[365 * 1920 + 940]
        let cyan = lit[598 * 1920 + 940]
        let base = lit[612 * 1920 + 940]
        precondition(upper & 255 > 170 && (upper >> 8) & 255 < 145)
        precondition(cyan & 255 > 190 && (cyan >> 8) & 255 > 195)
        precondition(base >> 24 == 255 && base & 255 < 95 && lit[622 * 1920 + 940] == 0)
        for i in lit.indices {
            precondition(lit[i] >> 24 == dark[i] >> 24)
            precondition(dark[i] & 255 < 45 && (dark[i] >> 8) & 255 < 45 && (dark[i] >> 16) & 255 < 45)
        }
        let above = snapshot(translation: [0, 100, 0])
        let below = snapshot(translation: [0, -100, 0])
        for pose in [camera, above, below] {
            let pixels = render(pass, queue, pose, centered, visibility: 0.5)
            precondition(pixels.contains { $0 != 0 })
            precondition(pixels.allSatisfy { $0 == 0 || (127...128).contains($0 >> 24) })
        }
        let underside = render(pass, queue, below, centered)
        precondition(underside[360 * 1920 + 940] >> 24 == 255 && underside[360 * 1920 + 940] & 255 < 20)
        if CommandLine.arguments.count > 2 {
            let root = URL(fileURLWithPath: CommandLine.arguments[2]).deletingPathExtension()
            for (name, pixels) in [("blackout", dark), ("above", render(pass, queue, above, centered)),
                                   ("below", underside)] {
                try pixels.withUnsafeBytes { bytes in
                    try Data(bytes).write(to: root.appendingPathExtension(name + ".bgra"))
                }
            }
        }
        print("Shell passed. Fixed azimuth, gradient, opaque blackout, base, underside and recovery fade.")
    }

    private static func checkCharacter(_ pass: SpherePass, _ queue: MTLCommandQueue) throws {
        let camera = snapshot()
        let c = camera.view.inverse * SIMD4<Float>(0, 0, -500, 1)
        let sphere = SphereInstance(center: [c.x, c.y, c.z], radius: 80, origin: home)
        let animation = CharacterAnimation(seed: 14)
        let dark = render(pass, queue, camera, sphere, display: SphereDisplay(emission: 0))
        let show = CharacterAnimation(seed: 14)
        show.style = .lightShow
        for time in [0.0, 11, 19, 28, 29.5, 35, 54] {
            show.update(timestampSeconds: time)
            let sample = SphereDisplay(character: show)
            let frame = render(pass, queue, camera, sphere, display: sample)
            for i in dark.indices {
                precondition(frame[i] >> 24 == dark[i] >> 24, "Show moved silhouette at \(time)")
            }
            if time == 28 {
                // Place atan2's ±π crossing on the center column and scan across it.
                let reverse = SphereInstance(center: sphere.center, radius: sphere.radius,
                                             origin: 2 * sphere.center - home)
                let wrapped = render(pass, queue, camera, reverse, display: sample)
                for y in 410...596 {
                    let i = y * 1920 + 941
                    for shift in [0, 8, 16] {
                        let lhs = Int((wrapped[i - 1] >> shift) & 255)
                        let rhs = Int((wrapped[i] >> shift) & 255)
                        precondition(abs(lhs - rhs) <= 12, "Spin seam at row \(y)")
                    }
                }
            }
        }
        var opening = [UInt32]()
        for (name, time) in [("wake", 0.0), ("open", 0.7), ("blink", 1.56), ("happy", 3.35),
                             ("front", 4.1), ("squint", 5.2), ("turn", 6.7), ("loop", 36.7)] {
            animation.update(timestampSeconds: time)
            let display = SphereDisplay(character: animation)
            let pixels = render(pass, queue, camera, sphere, display: display)
            for i in pixels.indices {
                precondition(pixels[i] >> 24 == dark[i] >> 24, "Moving shell at \(name)")
            }
            if name == "wake" {
                precondition(pixels == dark)
                continue
            }
            if name == "open" {
                opening = pixels
                var off = display
                off.emission = 0
                precondition(render(pass, queue, camera, sphere, display: off) == dark)
            }
            if name == "loop" {
                precondition(pixels == opening)
                continue
            }

            // White eyes have both red and blue, unlike the cyan rim and warm base lights.
            var widths = [Int]()
            var previous = false
            var height = 0
            for x in 740...1140 {
                var count = 0
                for y in 335...625 {
                    let pixel = pixels[y * 1920 + x]
                    if (pixel >> 16) & 255 > 155 && pixel & 255 > 155 { count += 1 }
                }
                if count > 0 {
                    if !previous { widths.append(0) }
                    widths[widths.count - 1] += 1
                }
                previous = count > 0
                height = max(height, count)
            }
            precondition(widths.count == (name == "turn" ? 1 : 2), "\(name) eye widths \(widths)")
            switch name {
            case "open":
                precondition(widths[1] < widths[0] - 8 && height > 110)
            case "front":
                precondition(abs(widths[1] - widths[0]) < 3 && height > 110)
            case "blink": precondition((5...16).contains(height))
            case "happy": precondition((16...40).contains(height))
            case "squint": precondition((32...75).contains(height))
            default: break
            }
            if CommandLine.arguments.count > 2 {
                let root = URL(fileURLWithPath: CommandLine.arguments[2]).deletingPathExtension()
                try pixels.withUnsafeBytes { bytes in
                    try Data(bytes).write(to: root.appendingPathExtension(name + ".bgra"))
                }
            }
            print("\(name): widths \(widths), max column height \(height)")
        }
        print("Character passed. Fixed shell, expression, foreshortening, blackout and three loops.")
    }

    @MainActor private static func checkTracking(_ start: CameraSnapshot, _ selection: SpherePlacement) {
        typealias Reason = TrackingHealth.Reason
        let states: [(ARCamera.TrackingState, Reason)] = [
            (.normal, .normal), (.notAvailable, .unavailable),
            (.limited(.initializing), .initializing), (.limited(.excessiveMotion), .excessiveMotion),
            (.limited(.insufficientFeatures), .insufficientFeatures), (.limited(.relocalizing), .relocalizing)
        ]
        for (state, reason) in states {
            precondition(Reason(state) == reason && (reason == .normal) == (reason.guidance == nil))
        }
        let model = SkylinePlacement()
        var health = TrackingHealth(now: 0)
        func poll(_ now: Double) -> TrackingHealth.Notice {
            let notice = health.poll(now: now)
            model.updateTracking(notice.reason.status)
            return notice
        }
        @discardableResult
        func sample(_ reason: Reason, _ time: Double, view: simd_float4x4? = nil,
                    projection: simd_float4x4? = nil) -> TrackingHealth.Notice {
            let camera = CameraSnapshot(timestamp: time, viewport: size, view: view ?? start.view,
                                        projection: projection ?? start.projection, imageToDisplay: .identity)
            health.receive(reason, camera: camera, now: time)
            if reason == .normal && health.reason == .invalidPose { precondition(camera.placementCamera == nil) }
            return poll(time)
        }

        precondition(poll(0).coverCamera)
        sample(.normal, 1)
        precondition(model.place(selection))
        model.lock()
        let fixed = model.sphere!
        sample(.normal, 1.3)
        precondition(health.visibility == 1)
        precondition(health.canRedraw(1.3, now: 1.32))
        precondition(!health.canRedraw(1.3, now: 1.39))
        precondition(!health.canRedraw(1.29, now: 1.32))
        precondition(health.lastFrame == 1.3)
        for t in [Double.nan, .infinity, 1.1, 1.3, 1.6] {
            precondition(!health.accepts(t, now: 1.31))
        }
        precondition(!health.accepts(1.31, now: 1.6))
        precondition(poll(1.51).coverCamera && health.reason == .stalled)
        precondition(health.visibility == 0 && model.mode == .recovering && model.sphere == fixed)
        precondition(poll(9.6).offerRecalibration)
        precondition(!sample(.normal, 10).coverCamera && health.visibility == 0)
        sample(.normal, 10.11)
        precondition(abs(health.visibility - 0.5) < 0.001)
        sample(.normal, 10.23)
        precondition(health.visibility == 1 && model.mode == .locked && model.sphere == fixed)

        for scale: Float in [1.01, -1, .nan, .infinity] {
            var view = start.view
            view.columns.0 *= scale
            precondition(sample(.normal, health.lastFrame! + 0.05, view: view).reason == .invalidPose)
        }
        for (z, w): (Float, Float) in [(0, 0), (0, -0.5), (-1, 0), (-1, .nan), (.infinity, -1), (-1, 1)] {
            var projection = start.projection
            projection.columns.2.z = z
            projection.columns.3.z = w
            precondition(sample(.normal, health.lastFrame! + 0.05, projection: projection).reason == .invalidPose)
        }
        precondition(health.visibility == 0 && model.sphere == fixed)
        sample(.normal, 11)
        precondition(!sample(.excessiveMotion, 12).offerRecalibration)
        precondition(!sample(.insufficientFeatures, 19.9).offerRecalibration)
        let dark = sample(.insufficientFeatures, 20.1)
        precondition(dark.offerRecalibration && !dark.coverCamera && model.sphere == fixed)
        precondition(!sample(.normal, 21).offerRecalibration && model.mode == .locked)

        health.lose(.interrupted, now: 22)
        precondition(!health.canRedraw(health.lastFrame!, now: health.lastFrame!))
        precondition(poll(22).coverCamera && model.tracking == .interrupted)
        precondition(!health.accepts(22.1, now: 22.1))
        health = TrackingHealth(now: 23)
        precondition(!health.accepts(22.99, now: 23))
        sample(.relocalizing, 23.1)
        precondition(sample(.relocalizing, 31.2).offerRecalibration && model.tracking == .relocalizing)
        sample(.normal, 32)
        precondition(model.sphere == fixed && model.mode == .locked)
        health.lose(.failed, now: 33)
        precondition(poll(33).offerRecalibration && model.sphere == fixed && model.mode == .recovering)
        precondition(!health.accepts(33.1, now: 33.1))
        model.reset()
        health = TrackingHealth(now: 34)
        precondition(!health.accepts(33.99, now: 34))
        precondition(poll(42).offerRecalibration && model.sphere == nil)
        sample(.normal, 43)
        precondition(model.mode == .aiming && model.sphere == nil)
        print("Tracking passed. Loss, invalid pose, stalled frames, fade, interruption, relocalization and reset.")
    }

    private static func snapshot(yaw: Float = 0, roll: Float = 0, translation: SIMD3<Float> = .zero)
    -> CameraSnapshot {
        var pose = simd_float4x4(simd_quatf(angle: 0.3 + yaw, axis: [0, 1, 0])
                                 * simd_quatf(angle: roll, axis: [0, 0, 1]))
        pose.columns.3 = SIMD4(home + translation, 1)
        let near = Float(CameraSnapshot.near), far = Float(CameraSnapshot.far)
        var p = simd_float4x4(diagonal: [1200/960, 1200/540, far / (near - far), 0])
        p.columns.2.x = 0.02
        p.columns.2.y = -0.03
        p.columns.2.w = -1
        p.columns.3.z = near * p.columns.2.z
        return CameraSnapshot(timestamp: 1, viewport: size, view: pose.inverse, projection: p,
                              imageToDisplay: .identity)
    }

    // The test poses keep the top and side tangents above the cut. The lip can
    // extend past the sides during roll. Project the base profile independently.
    private static func edgeError(_ pixels: [UInt32], _ sphere: SphereInstance, _ camera: CameraSnapshot,
                                  _ lens: Replay) -> Double {
        var minX = 1920, minY = 1080, maxX = 0, maxY = 0
        for offset in pixels.indices where pixels[offset] != 0 {
            precondition(pixels[offset] >> 24 == 255)
            let x = offset % 1920, y = offset / 1920
            minX = min(minX, x)
            maxX = max(maxX, x + 1)
            minY = min(minY, y)
            maxY = max(maxY, y + 1)
        }
        let c = camera.view * SIMD4(sphere.center, 1)
        func tangent(_ axis: Double, _ principal: Double, _ focal: Double, _ sign: Double) -> Double {
            let depth = Double(-c.z)
            let angle = atan2(axis, depth)
            let extent = asin(Double(sphere.radius) / hypot(axis, depth))
            return principal + focal * tan(angle + sign * extent)
        }
        var left = tangent(Double(c.x), lens.cx, lens.fx, -1), right = tangent(Double(c.x), lens.cx, lens.fx, 1)
        let top = tangent(Double(-c.y), lens.cy, lens.fy, -1)
        var bottom = 0.0
        let cut = -0.36
        let height = 2 * 366.0 / 516.0 - 1 + cut
        let edge = sqrt(1 - cut * cut)
        let profile = [(0.054, 0.006), (0.054, 0.020), (0.039, height - 0.014), (0.020, height)]
        for (flare, drop) in profile {
            for i in 0..<720 {
                let angle = Double.pi * Double(i) / 360
                let ring = Float(edge + flare)
                let point = sphere.center + sphere.radius * SIMD3(ring * Float(sin(angle)), Float(cut - drop),
                                                                   ring * Float(cos(angle)))
                let p = camera.view * SIMD4(point, 1)
                let x = lens.cx - lens.fx * Double(p.x / p.z)
                left = min(left, x)
                right = max(right, x)
                bottom = max(bottom, lens.cy + lens.fy * Double(p.y / p.z))
            }
        }
        return max(abs(left - Double(minX)), abs(right - Double(maxX)),
                   abs(top - Double(minY)), abs(bottom - Double(maxY)))
    }

    private static func render(_ pass: SpherePass, _ queue: MTLCommandQueue, _ camera: CameraSnapshot,
                               _ sphere: SphereInstance, visibility: Float = 1,
                               display: SphereDisplay = SphereDisplay()) -> [UInt32] {
        let target = MTLRenderPassDescriptor()
        func texture(_ format: MTLPixelFormat, _ storage: MTLStorageMode) -> MTLTexture {
            let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: format, width: 1920,
                                                             height: 1080, mipmapped: false)
            d.storageMode = storage
            d.usage = .renderTarget
            return queue.device.makeTexture(descriptor: d)!
        }
        let color = texture(CameraPass.colorFormat, .shared)
        target.colorAttachments[0].texture = color
        target.colorAttachments[0].clearColor = MTLClearColorMake(0, 0, 0, 0)
        target.colorAttachments[0].loadAction = .clear
        target.colorAttachments[0].storeAction = .store
        target.depthAttachment.texture = texture(CameraPass.depthFormat, .private)
        target.depthAttachment.loadAction = .clear
        target.depthAttachment.clearDepth = 1
        let commands = queue.makeCommandBuffer()!
        let encoder = commands.makeRenderCommandEncoder(descriptor: target)!
        pass.encode(sphere: sphere, camera: camera, encoder: encoder, visibility: visibility, display: display)
        encoder.endEncoding()
        commands.commit()
        commands.waitUntilCompleted()
        precondition(commands.status == .completed)
        var pixels = [UInt32](repeating: 0, count: 1920 * 1080)
        color.getBytes(&pixels, bytesPerRow: 1920 * 4, from: MTLRegionMake2D(0, 0, 1920, 1080), mipmapLevel: 0)
        return pixels
    }
}
