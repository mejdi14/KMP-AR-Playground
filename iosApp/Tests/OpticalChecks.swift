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
        let source = try ["Camera", "Sphere", "Blueprint", "Figure"].map {
            try String(contentsOfFile: CommandLine.arguments[1] + "/" + $0 + ".metal", encoding: .utf8)
        }.joined(separator: "\n")
        var expanded = source
        for header in ["Scan.h", "Displays.h", "StreetLight.h"] {
            let path = "../../shaders/" + header
            let shader = try String(contentsOfFile: CommandLine.arguments[1] + "/" + path, encoding: .utf8)
            expanded = expanded.replacingOccurrences(of: "#include \"\(path)\"", with: shader)
        }
        let library = try device.makeLibrary(source: expanded, options: nil)
        let cameraPass = try CameraPass(device: device, library: library)
        let artworkOnly = CommandLine.arguments.dropFirst(2).first == "--artwork"
        let comparison = CommandLine.arguments.count > 3
        let file = comparison ? CommandLine.arguments[3] : "-"
        let maps = URL(fileURLWithPath: CommandLine.arguments[1] + "/Models")
        let pass = try OpticalPass(device: device, library: library,
                                   meshURL: file == "-" ? nil : URL(fileURLWithPath: file),
                                   mapDirectory: maps)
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
                    scan: [Float]? = nil, drawing: BlueprintDrawing? = nil, instance: SphereInstance? = sphere,
                    foreground: Foreground? = nil, mode: OcclusionBaseline = .current,
                    recorder: OcclusionTrace? = nil) throws -> [UInt32] {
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
            let sample = recorder?.begin(timestamp: camera.timestamp, fresh: true)
            if let sample {
                sample.fields["mode"] = mode.rawValue
                sample.fields["displayToImage"] = camera.displayToImage.array
                sample.fields["viewport"] = [width, height]
                sample.fields["sphere"] = [0, 0, -500, 80]
                sample.fields["view"] = camera.view.array
                sample.fields["projection"] = camera.projection.array
                let planes = cameraPass.guidance(background ?? image, commands: commands)!
                sample.copy("y", planes.0, commands)
                sample.copy("cbcr", planes.1, commands)
                if case let .depth(depth, confidence) = cameraPass.textures(foreground, commands: commands) {
                    sample.copy("depth", depth, commands)
                    sample.copy("confidence", confidence, commands)
                }
            }
            try pass.encode(image: background ?? image, cameraPass: cameraPass, camera: camera, commands: commands,
                            target: target, sphere: instance, display: display ?? opening,
                            visibility: visibility, bloomStrength: strength, spill: spill, roof: roof, markerElevation: marker,
                            scan: scan, drawing: drawing, foreground: foreground, mode: mode, trace: sample)
            if let sample { recorder?.submit(sample, commands) }
            commands.commit()
            commands.waitUntilCompleted()
            precondition(commands.status == .completed, "Frame \(name ?? quality.rawValue), roof \(roof.points.count), guide \(roof.editing), \(width) px. \(String(describing: commands.error))")
            var pixels = [UInt32](repeating: 0, count: width * height)
            output.getBytes(&pixels, bytesPerRow: width * 4, from: MTLRegionMake2D(0, 0, width, height), mipmapLevel: 0)
            if let name, !artworkOnly, CommandLine.arguments.count > 2 {
                try pixels.withUnsafeBytes {
                    try Data($0).write(to: URL(fileURLWithPath: CommandLine.arguments[2] + "." + name + ".bgra"))
                }
            }
            return pixels
        }

        func checkArtwork(blue: [UInt32], spill: SpillLighting) throws {
            let show = CharacterAnimation(seed: 14)
            for style in NightSphereStyle.entries where style.effectId != 0 {
                show.style = style
                show.update(timestampSeconds: 0)
                func artwork(_ seconds: Double, save: Bool = true) throws -> [UInt32] {
                    show.update(timestampSeconds: seconds)
                    let name = save ? "show-art-\(style.effectId)-\(seconds)" : nil
                    return try render(name, display: SphereDisplay(character: show), spill: spill)
                }
                let first = try artwork(1)
                let later = try artwork(4)
                let repeated = try artwork(Double(style.loopSeconds) + 1, save: false)
                precondition(first == repeated && first != later && first != blue, style.title)
            }
            print("Artwork passed. Each display animates and repeats at full brightness.")
        }
        if artworkOnly {
            try checkArtwork(blue: render(), spill: SpillLighting())
            return
        }

        func trace(_ corners: [(Double, Double)], depth: Double = 50) -> RoofMask {
            let origin = WorldPoint.companion.create(xMeters: 0, yMeters: 0, zMeters: 0)!
            var line = Roofline.companion.EMPTY.adjusted(depthMeters: depth)!
            for (x, y) in corners {
                let p = WorldPoint.companion.create(xMeters: (x - 960) / 2.4, yMeters: (540 - y) / 2.4,
                                                    zMeters: -500)!
                let tap = SpherePlacement(origin: origin, center: p, parameters: PlacementParameters.companion.DEFAULT)
                line = line.marked(index: line.count, selection: tap)!
            }
            return RoofMask(line)
        }
        func checkStreet() throws {
            pass.resetForeground()
            pass.lightMeter = SceneLightEstimator()
            let night = flatScene(24), unlit = SphereDisplay(emission: 0)
            let people = sensorMap(kCVPixelFormatType_OneComponent8) { x -> UInt8 in (76..<84).contains(x) ? 255 : 0 }
            let crown = 370 * width + 960, middle = 500 * width + 960
            let streetPixel = 640 * width + 960, face = 500 * width + 1230
            // A finite wall on the right, behind the sphere. Its upper part
            // crosses the horizon where the ground reciprocal changes sign.
            var data = SpillLighting.emptyStreet
            data[0...11] = [1, 1, 1, 0, 1.3, -1.3, 2.4, -1.3, -0.418605, 1.4, 0, 0]
            let auto = SpillLighting(strength: 0.25, street: data)
            let plain = try render(strength: 0, background: night)
            let shown = try render(strength: 0, spill: auto, background: night)
            precondition(pass.light.measured && pass.light.streetNight == 1)
            let roadBlue = shown[streetPixel] & 255, wallBlue = shown[face] & 255
            precondition(roadBlue > 35 && wallBlue > 27)
            precondition(roadBlue > shown[700 * width + 960] & 255)
            // Same angular size on an indoor floor and at skyline distances.
            var floor = SpillLighting.emptyStreet
            floor[0] = 1
            for distance: Float in [5, 50, 500] {
                let site = SphereInstance(center: [0, 0, -distance], radius: 0.16 * distance, origin: .zero)
                let road = try render(strength: 0, spill: SpillLighting(strength: 0.25, street: floor),
                                      background: night, instance: site)
                precondition(road[streetPixel] == shown[streetPixel] && road[face] == plain[face])
            }
            for i in [crown, middle, 260 * width + 1230, 500 * width + 1380, 400 * width + 960] {
                precondition(shown[i] == plain[i], "Light outside a receiver or over the shell")
            }
            let amber = try render(strength: 0, display: SphereDisplay(palette: DisplayPalette.companion.AMBER),
                                   spill: auto, background: night)
            for i in [streetPixel, face] {
                precondition((amber[i] >> 16) & 255 > amber[i] & 255 && shown[i] & 255 > (shown[i] >> 16) & 255)
            }
            let off = try render(strength: 0, spill: SpillLighting(street: data), background: night)
            let blackout = try render(strength: 0, display: unlit, spill: auto, background: night)
            let hidden = try render(strength: 0, spill: auto, background: night, scan: [1920, 1080, 0, 0, 0, 0, 0, 1])
            precondition(off == plain && blackout[streetPixel] == plain[streetPixel] && blackout[face] == plain[face])
            precondition(hidden[streetPixel] == plain[streetPixel] && hidden[face] == plain[face])

            let partial = try render(strength: 0, visibility: 0.5, spill: auto, background: night)
            let masked = try render(strength: 0, spill: auto, background: night,
                                    roof: trace([(460, 640.5), (1460, 640.5)]))
            precondition(partial[streetPixel] & 255 > 24 && partial[streetPixel] & 255 < roadBlue)
            precondition(abs(Int(masked[streetPixel] & 255) - Int(partial[streetPixel] & 255)) <= 1)
            precondition(masked[streetPixel + width] == plain[streetPixel + width])
            let hand = try render(strength: 0, spill: auto, background: night, foreground: .people(people))
            precondition(hand[streetPixel] == plain[streetPixel] && hand[face] == shown[face])
            for code: UInt8 in [0, 248] {
                let gaps = flatScene(24, strips: [940..<980, 1210..<1250], shade: code)
                let protected = try render(strength: 0, spill: auto, background: gaps)
                precondition(protected[streetPixel] & 255 == code && protected[face] & 255 == code)
                // A bright sign is still a bright sign while the Blueprint overlay dims it.
                let reveal: [Float] = [1920, 1080, 1, 0.6, 0, 0, 0, 1]
                let before = try render(strength: 0, background: gaps, scan: reveal)
                let during = try render(strength: 0, spill: auto, background: gaps, scan: reveal)
                precondition(before[streetPixel] == during[streetPixel] && before[face] == during[face])
            }

            // A manual facade may overlap the automatic pool. Take the stronger response once.
            let origin = WorldPoint.companion.create(xMeters: 0, yMeters: 0, zMeters: 0)!
            let center = WorldPoint.companion.create(xMeters: 0, yMeters: -41.875, zMeters: -500)!
            let region = SpillRegion.companion.create(origin: origin, center: center, widthDegrees: 8, heightDegrees: 6)!
            var manual = SpillLighting(facade: SpillPatch(region), strength: 0.25)
            let marked = try render(strength: 0, spill: manual, background: night)
            manual.street = data
            manual.street![2] = 0
            let both = try render(strength: 0, spill: manual, background: night)
            precondition(both[face] == plain[face] && marked[streetPixel] & 255 > 24)
            precondition(both[streetPixel] & 255 == max(roadBlue, marked[streetPixel] & 255))

            // A blocker on the light path, clear of the line of sight.
            var blocked = data
            blocked[1] = 2
            blocked[12...19] = [0.7, -0.65, 1.1, -0.65, -0.418605, 1, 0, 0]
            let stopped = try render(strength: 0, spill: SpillLighting(strength: 0.25, street: blocked), background: night)
            precondition(stopped[face] == plain[face] && stopped[streetPixel] == shown[streetPixel])
            // The camera sees the unlit side of a closer wall.
            var reversed = data
            reversed[4...7] = [0.92, 1.3, 1.6, 1.3]
            let away = try render(strength: 0, spill: SpillLighting(strength: 0.25, street: reversed), background: night)
            precondition(away[face] == plain[face])
            let turned = SphereInstance(center: sphere.center, radius: sphere.radius, origin: .zero, turn: .pi / 2)
            let rotated = try render(strength: 0, spill: auto, background: night, instance: turned)
            // Turning the artwork moves the white eyes away from the pool. The wall
            // and the footprint stay where they were surveyed.
            precondition(rotated[face] & 255 > 24 && rotated[streetPixel] & 255 > 24)
            precondition(rotated[500 * width + 1380] == plain[500 * width + 1380])
            precondition((rotated[streetPixel] >> 16) & 255 < (shown[streetPixel] >> 16) & 255)
            let shifted = snapshot(yaw: 0.07, roll: -0.2, lateral: 0.30)
            let moved = try render(strength: 0, spill: auto, pose: shifted, background: night)
            for (i, code) in [(streetPixel, roadBlue), (face, wallBlue)] {
                let depth: Float = i == face ? 500 + 1.3 * 80 : 1200 * 80 * 0.418605 / 100.5
                let x = (Float(i % width) + 0.5 - 960) * depth / 1200
                let y = (540 - Float(i / width) - 0.5) * depth / 1200
                let p = shifted.projection * shifted.view * SIMD4(x, y, -depth, 1)
                let pixel = Int((1 - p.y / p.w) * 540) * width + Int((1 + p.x / p.w) * 960)
                precondition(abs(Int(moved[pixel] & 255) - Int(code)) <= 2)
            }

            let model = URL(fileURLWithPath: CommandLine.arguments[1] + "/Models/Unit01.bin")
            pass.figure = try FigurePass(device: device, library: library, contentsOf: model)
            // Compare like for like after the figure's depth maps have been cached.
            _ = try render(strength: 0, background: night)
            let figure = try render(strength: 0, background: night)
            let figureWithStreet = try render(strength: 0, spill: auto, background: night)
            precondition(figure == figureWithStreet)
            pass.figure = nil

            let day = flatScene(180)
            _ = try render(strength: 0, spill: auto, background: day)
            precondition(pass.light.streetNight == 1, "A repeated camera timestamp changed the exposure")
            let camera = snapshot(yaw: 0)
            let next = CameraSnapshot(timestamp: camera.timestamp + 0.1, viewport: camera.viewport, view: camera.view,
                                      projection: camera.projection, imageToDisplay: .identity)
            _ = try render(strength: 0, spill: auto, pose: next, background: day)
            precondition(pass.light.streetNight > 0 && pass.light.streetNight < 1)
            pass.lightMeter = SceneLightEstimator()
            let daylight = try render(strength: 0, background: day)
            let daylightWithStreet = try render(strength: 0, spill: auto, background: day)
            precondition(pass.light.streetNight == 0 && daylight == daylightWithStreet)
            print("Automatic spill passed. Blue at 25% from 24 to \(roadBlue) on ground and \(wallBlue) on the wall.")
        }
        if CommandLine.arguments.dropFirst(2).first == "--street" {
            try checkStreet()
            return
        }
        func checkReflections() throws {
            try checkShowMap(queue: queue, library: library, maps: maps)
            pass.resetForeground()
            pass.lightMeter = SceneLightEstimator()
            let night = flatScene(24)
            // Reflect the sphere in the ground and a wall at x = 1.5 radii.
            // Its virtual center on the wall projects to (1536, 540).
            var data = SpillLighting.emptyStreet
            data[0...9] = [1, 1, 1, 0, 1.5, 1, 1.5, 4.8, -0.418605, 1.4]
            let auto = SpillLighting(strength: 0.6, street: data)
            let road = 750 * width + 960, pane = 540 * width + 1536
            let outside = 750 * width + 600, sky = 290 * width + 960, center = 540 * width + 960
            func frame(_ material: Float, _ display: SphereDisplay = opening, spill: SpillLighting = auto,
                       instance: SphereInstance = sphere, roof: RoofMask = RoofMask()) throws -> [UInt32] {
                var lighting = spill
                lighting.street?[3] = material
                return try render(strength: 0, display: display, spill: lighting, background: night,
                                  roof: roof, instance: instance)
            }
            func blue(_ pixel: UInt32) -> Int { Int(pixel & 255) }
            func red(_ pixel: UInt32) -> Int { Int((pixel >> 16) & 255) }
            let dry = try frame(0), damp = try frame(1), wet = try frame(2), both = try frame(6)
            precondition(blue(dry[road]) < blue(damp[road]) && blue(damp[road]) < blue(wet[road]))
            precondition(dry[pane] == wet[pane] && blue(both[pane]) > blue(wet[pane]) + 25)
            precondition(both[road] == wet[road])
            for i in [outside, sky, center] { precondition(both[i] == dry[i]) }

            // The palette is unchanged through the blink. The reflected eye should close.
            let blink = sample(.blueCharacter, 1.56)
            precondition(blink.palette == opening.palette)
            let closed = try frame(6, blink), blinkDry = try frame(0, blink)
            precondition(red(both[road]) > red(closed[road]) + 30)
            precondition(red(dry[640 * width + 960]) > red(blinkDry[640 * width + 960]))
            let turned = SphereInstance(center: sphere.center, radius: sphere.radius, origin: .zero, turn: .pi / 2)
            let rotated = try frame(6, instance: turned)
            precondition(red(both[road]) > red(rotated[road]) + 30)
            let again = try frame(6, sample(.blueCharacter, 12.7))
            precondition(again[road] == both[road] && again[pane] == both[pane])
            let forms = try frame(6, sample(.lightShow, 35)), later = try frame(6, sample(.lightShow, 37))
            precondition(forms[road] != later[road] && forms[pane] != later[pane])

            // Halving emission and halving Spill must have the same effect.
            var dim = opening, half = auto
            dim.emission *= 0.5
            half.strength *= 0.5
            let fade = try frame(6, dim), reduced = try frame(6, spill: half)
            let dark = try frame(6, SphereDisplay(emission: 0))
            let hidden = try frame(6, roof: trace([(200, 440), (1750, 440)]))
            for i in [road, pane] {
                precondition(fade[i] == reduced[i] && blue(fade[i]) < blue(both[i]))
                precondition(blue(dark[i]) == 24 && hidden[i] == dark[i])
            }

            // No automatic gains remain with two marks. Both marked surfaces should
            // still reflect the show, with no residual reflection beyond the marks.
            let origin = WorldPoint.companion.create(xMeters: 0, yMeters: 0, zMeters: 0)!
            func mark(_ x: Double, _ y: Double, _ depth: Double) -> SpillRegion {
                let center = WorldPoint.companion.create(xMeters: (x - 960) * depth / 1200,
                                                        yMeters: (540 - y) * depth / 1200, zMeters: -depth)!
                return SpillRegion.companion.create(origin: origin, center: center, widthDegrees: 5, heightDegrees: 5)!
            }
            let facade = mark(1536, 540, 250), pavement = mark(960, 750, 192)
            var marked = auto
            marked.facade = SpillPatch(facade)
            marked.pavement = SpillPatch(pavement)
            marked.street![0] = 0
            marked.street![2] = 0
            let limits = try frame(6, spill: marked)
            for i in [road, pane] {
                precondition(blue(limits[i]) > 50)
                precondition(blue(both[i + 100]) > 50 && blue(limits[i + 100]) == 24)
            }
            // Repeat without a scan, using the calibrated plane from the shared placement.
            let site = NightSphereExperience()
            let parameters = PlacementParameters.companion.create(distanceMeters: 500, diameterMeters: 160,
                                                                   elevationOffsetMeters: 0)!
            let point = WorldPoint.companion.create(xMeters: 0, yMeters: 0, zMeters: -500)!
            site.updateTracking(status: .tracking)
            precondition(site.beginAiming() && site.place(placement: SpherePlacement(
                origin: origin, center: point, parameters: parameters)) && site.lock())
            precondition(site.setRecipient(surface: .facade, region: facade))
            precondition(site.setRecipient(surface: .pavement, region: pavement))
            precondition(site.setMaterials(pavement: .wet, glass: true))
            let street = site.streetLight!
            marked.street = (0..<street.size).map { street.get(index: $0) }
            precondition(marked.streetData.prefix(4).elementsEqual([0, 0, 0, 6]))
            let calibrated = try frame(6, spill: marked), matte = try frame(2, spill: marked)
            precondition(blue(calibrated[pane]) > blue(matte[pane]) + 25 && calibrated[road] == limits[road])
            marked.facade = nil
            marked.street = SpillLighting.emptyStreet
            let roadOnly = try frame(2, spill: marked)
            precondition(roadOnly[road] == limits[road] && blue(roadOnly[pane]) == 24)
            marked.street = nil
            let fallback = try frame(2, spill: marked), fallbackBlink = try frame(2, blink, spill: marked)
            precondition(blue(fallback[road]) > 24 && fallback[road] == fallbackBlink[road])
            print("Reflection checks passed. Road blue codes \([dry, damp, wet].map { blue($0[road]) }), wall \(blue(wet[pane])) → \(blue(both[pane])).")
        }
        if CommandLine.arguments.dropFirst(2).first == "--reflections" {
            try checkReflections()
            return
        }
        if comparison {
            if ProcessInfo.processInfo.environment["SKYLINE_PROFILE"] == "1" {
                for distance in [600, 240] {
                    let model = SphereInstance(center: [0, 0, -Float(distance)], radius: 80, origin: .zero)
                    print("Mesh \(file == "-" ? "original" : "mputto") at \(distance) m")
                    try profile(device: device, queue: queue, image: image, cameraPass: cameraPass,
                                pass: pass, target: target, large: model)
                }
            }
            let show = CharacterAnimation(seed: 14)
            show.style = .lightShow
            for time in [0.0, 0.7, 19.0, 60.0] {
                show.update(timestampSeconds: time)
                if time == 0 { continue }
                let display = SphereDisplay(character: show)
                for distance in [600, 240] {
                    let model = SphereInstance(center: [0, 0, -Float(distance)], radius: 80, origin: .zero)
                    let pixels = try render("\(distance)-\(time)", display: display, instance: model)
                    precondition(pixels[540 * width + 960] != pixels[540 * width + 160])
                    if distance == 600 && time == 0.7 {
                        let map = sensorMap(kCVPixelFormatType_DepthFloat32) { x -> Float in
                            (76..<84).contains(x) ? 0.4 : 9
                        }
                        let confidence = sensorMap(kCVPixelFormatType_OneComponent8) { _ -> UInt8 in 1 }
                        let line = trace([(-200, 600.5), (2150, 600.5)])
                        let masked = try render("window", display: display, roof: line, instance: model,
                                                foreground: .depth(map, confidence: confidence))
                        let empty = try render(instance: nil)
                        for (x, y) in [(960, 500), (850, 620)] {
                            precondition(masked[y * width + x] == empty[y * width + x])
                        }
                        precondition(masked[500 * width + 850] != empty[500 * width + 850])
                    }
                }
            }
            return
        }

        if ProcessInfo.processInfo.environment["SKYLINE_PROFILE"] == "1" {
            try profile(device: device, queue: queue, image: image, cameraPass: cameraPass, pass: pass, target: target)
        }

        let pose = snapshot(yaw: 0)
        let city = testImage(skyline: true)
        func checkScan() throws {
            // Half-size luma. Each 2 x 2 block averages to its own row and column, whatever the stride.
            var fixture: CVPixelBuffer?
            precondition(CVPixelBufferCreate(nil, 100, 80, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                                             nil, &fixture) == kCVReturnSuccess)
            let plane = fixture!
            precondition(CVPixelBufferLockBaseAddress(plane, []) == kCVReturnSuccess)
            let bytes = CVPixelBufferGetBaseAddressOfPlane(plane, 0)!.assumingMemoryBound(to: UInt8.self)
            let rowBytes = CVPixelBufferGetBytesPerRowOfPlane(plane, 0)
            for y in 0..<80 {
                for x in 0..<100 { bytes[y * rowBytes + x] = UInt8(100 + x / 2 + y / 2 + (x % 2 == 0 ? 9 : -9)) }
            }
            CVPixelBufferUnlockBaseAddress(plane, [])
            let reduced = SurveyFeed.halfLuma(plane)!
            precondition(reduced.size == 50 * 40)
            for i in 0..<reduced.size {
                precondition(UInt8(bitPattern: reduced.get(index: i)) == UInt8(100 + i % 50 + i / 50))
            }

            let plain = try render(background: city, instance: nil)
            let data = try JSONSerialization.jsonObject(
                with: Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1] + "/../../fixtures/blueprint-drawing.json"))
            ) as! [String: Any]
            func floats(_ value: Any?) -> [Float] { (value as! [NSNumber]).map(\.floatValue) }
            let stages = data["uniforms"] as! [String: Any]
            let panels = (data["panels"] as! [Any]).flatMap(floats), lines = (data["lines"] as! [Any]).flatMap(floats)
            let drawing = BlueprintDrawing(panels: panels.count / 12, lines: lines.count / 12) { target in
                _ = (panels + lines).withUnsafeBytes { memcpy(target, $0.baseAddress!, $0.count) }
            }
            let dimmed = try render(background: city, scan: floats(stages["scan"]), instance: nil)
            let blueprint = try render("scan-blueprint", background: city, scan: floats(stages["scan"]), drawing: drawing, instance: nil)
            func red(_ pixels: [UInt32], _ x: Int, _ y: Int) -> UInt32 { (pixels[y * width + x] >> 16) & 255 }
            func row(_ pixels: [UInt32]) -> UInt32 { (0..<width).reduce(0) { $0 + red(pixels, $1, 800) } }
            precondition(row(dimmed) * 2 < row(plain))
            for (x, y) in [(300, 600), (620, 600), (460, 410), (660, 600), (720, 600)] {
                precondition(red(blueprint, x, y) > red(dimmed, x, y) + 60, "Missing line at \(x), \(y)")
            }
            precondition(red(blueprint, 460, 450) > red(dimmed, 460, 450))
            precondition(red(blueprint, 200, 600) == red(dimmed, 200, 600))
            // A post in front hides lines but never cuts a label in half.
            let post = sensorMap(kCVPixelFormatType_DepthFloat32) { x -> Float in (48..<89).contains(x) ? 0.4 : 9 }
            let sure = sensorMap(kCVPixelFormatType_OneComponent8) { _ -> UInt8 in 2 }
            let hidden = try render(background: city, scan: floats(stages["scan"]), drawing: drawing, instance: nil,
                                     foreground: .depth(post, confidence: sure), mode: .depth)
            precondition(red(hidden, 620, 600) == red(dimmed, 620, 600) && red(hidden, 300, 600) == red(blueprint, 300, 600))
            let label = (698..<743).map { red(hidden, $0, 600) }
            precondition(label.elementsEqual((698..<743).map { red(blueprint, $0, 600) })
                         || label.elementsEqual((698..<743).map { red(dimmed, $0, 600) }))
            let grow = try render("scan-grow", background: city, scan: floats(stages["grow"]))
            let fade = try render("scan-fade", background: city, scan: floats(stages["fade"]))
            let full = try render(background: city)
            // Lit from the ground up. Reduce Motion fades the whole sphere at once instead.
            let empty = try render(background: city, scan: floats(stages["grow"]), instance: nil)
            precondition(grow[400 * width + 960] == empty[400 * width + 960])
            precondition(grow[640 * width + 960] != plain[640 * width + 960])
            precondition(fade != full && fade != plain && fade[400 * width + 960] != plain[400 * width + 960])
            print("Scan passed. Sensor luma, dimming, lines, labels, foreground, growth and fade.")
        }
        try checkScan()

        let camera = try render(visibility: 0)
        let raw = try render("off", quality: .off)
        let lit = try render("high")
        let ultra = try render("ultra", quality: .ultra)
        precondition(ultra != lit && ultra != camera)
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
                precondition(camera[i] == ultra[i] && camera[i] == lit[i] && camera[i] == balanced[i] && camera[i] == compact[i])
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
        let crown = 370 * width + 960, rim = 614 * width + 960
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
        // camera pixels. At this pose the front of the plinth ends at y=635.
        let driveway = patch(960, 648, 24, 6)
        let ground = SpillLighting(pavement: driveway, strength: 0.8)
        let unlit = SphereDisplay(emission: 0)
        let contact = try render("contact", strength: 0, display: unlit, spill: ground, background: gray)
        let reflected = try render(strength: 0, spill: ground, background: gray)
        let disabled = try render(strength: 0, spill: SpillLighting(pavement: driveway), background: gray)
        let foot = 637 * width + 960, pool = 655 * width + 960
        precondition(contact[foot] & 255 < 40 && contact[pool] & 255 == 48)
        precondition(reflected[pool] & 255 > reflected[foot] & 255 + 25)
        precondition(disabled[foot] & 255 == 48 && disabled[pool] & 255 == 48)
        let rolled = try render(strength: 0, display: unlit, spill: ground,
                                pose: snapshot(yaw: 0, roll: .pi / 2), background: gray)
        precondition(rolled[540 * width + 862] & 255 < 40 && rolled[540 * width + 844] & 255 == 48)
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
        for time in [0.0, 0.7, 1.26, 4.77, 9.5, 11, 11.9, 13.5, 18.1, 19, 25, 26.75, 28, 29.5,
                     31, 35, 39, 43, 50, 54, 56.5, 59, 59.99, 60, 60.7] {
            show.update(timestampSeconds: time)
            let sample = SphereDisplay(character: show)
            let frame = try render("show-\(time)", display: sample, spill: spill)
            if [1.26, 4.77, 11.9, 18.1].contains(time) {
                precondition(abs(sample.motion.w) > 0.5)
                var sharp = sample
                sharp.motion.w = 0
                let instant = try render(display: sharp, spill: spill)
                precondition(frame != instant, "Moving contour filter is inactive")
            }
            if time == 0 || time == 59.99 || time == 60 { precondition(frame == dark) }
            if time == 0.7 || time == 60.7 { precondition(frame == blue) }
            let wallPixel = frame[600 * width + 620]
            if time == 35 { precondition(wallPixel & 255 > (wallPixel >> 8) & 255) }
            if time == 39 { precondition(frame[600 * width + 620] == violet[600 * width + 620]) }
            if time == 43 { precondition(frame[600 * width + 620] == amber[600 * width + 620]) }
        }
        print("Minute show passed. Spill cues, dark seam and repeatable wake.")
        try checkArtwork(blue: blue, spill: spill)
        let roof = trace([(-200, 600.5), (2150, 600.5)])
        // A 40 cm obstacle crosses the shell. Far, missing and low-confidence samples stay clear.
        let depth = sensorMap(kCVPixelFormatType_DepthFloat32) { x -> Float in
            switch x {
            case 76..<84: return 0.4
            case 84..<87: return .nan
            case 87..<90: return 0
            case 90..<94: return 0.5
            default: return 9
            }
        }
        let confidence = sensorMap(kCVPixelFormatType_OneComponent8) { x -> UInt8 in x >= 90 ? 0 : 1 }
        let obstacle = Foreground.depth(depth, confidence: confidence)
        let people = sensorMap(kCVPixelFormatType_OneComponent8) { x -> UInt8 in (76..<84).contains(x) ? 255 : 0 }
        let middle = 500 * width + 960
        let person = try render(foreground: .people(people))
        precondition(person[middle] == camera[middle] && person[500 * width + 825] != camera[500 * width + 825])
        let rotated = CameraSnapshot(timestamp: 1, viewport: pose.viewport, view: pose.view, projection: pose.projection,
                                     imageToDisplay: CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: 1, ty: 0))
        let turned = try render(pose: rotated, background: gray, foreground: obstacle)
        precondition(turned[540 * width + 825] & 255 == 48 && turned[420 * width + 960] & 255 > 80)
        let restored = try render()
        precondition(restored == lit)
        print("Foreground passed. Person mask, rotated depth and removal.")

        // Exercise the same Metal history as the live view with explicit camera times.
        func frame(_ time: Double, _ image: CVPixelBuffer, _ source: Foreground? = .camera,
                   yaw: Float = 0, mode: OcclusionBaseline = .current,
                   recorder: OcclusionTrace? = nil) throws -> [UInt32] {
            let p = snapshot(yaw: yaw)
            let shot = CameraSnapshot(timestamp: time, viewport: p.viewport, view: p.view,
                                      projection: p.projection, imageToDisplay: p.imageToDisplay)
            return try render(pose: shot, background: image, foreground: source, mode: mode, recorder: recorder)
        }
        let post = sensorMap(kCVPixelFormatType_DepthFloat32) { x -> Float in
            (76..<84).contains(x) ? 0.6 : 8
        }
        let gap = sensorMap(kCVPixelFormatType_OneComponent8) { x -> UInt8 in x == 80 ? 0 : 2 }
        let maskedPost = try frame(2, gray, .depth(post, confidence: gap))
        for x in 958...974 { precondition(maskedPost[500 * width + x] & 255 == 48, "post hole") }
        precondition(maskedPost[500 * width + 850] & 255 != 48)
        let redraw = try frame(2, gray)
        precondition(redraw[middle] == maskedPost[middle], "redraw aged the mask")
        let dropout = try frame(2.05, gray)
        precondition(dropout[middle] & 255 == 48, "short dropout")
        let expired = try frame(2.18, gray)
        precondition(expired[middle] & 255 != 48, "stale depth")

        let open = flatScene(190)
        let clear = try frame(3, open)
        let fingers = flatScene(190, strips: [895..<948, 972..<1022], shade: 51)
        let hand = try frame(3.016, fingers)
        let finger = 500 * width + 929
        precondition(hand[finger] & 255 == 51 && hand[500 * width + 985] & 255 == 51)
        // Neighboring fingers reduce bloom inside the gap. The eye should
        // stay close to its unobstructed color, well above the gray camera.
        for shift in [0, 8, 16] {
            let gap = Int((hand[middle] >> shift) & 255)
            let eye = Int((clear[middle] >> shift) & 255)
            precondition(gap > 210 && abs(gap - eye) <= 5, "finger gap")
        }
        for t in 1...8 {
            let held = try frame(3.016 + Double(t) / 10, fingers)
            precondition(held[finger] & 255 == 51, "absorbed stationary hand")
        }
        let handCleared = try frame(3.84, open)
        precondition(handCleared[finger] == clear[finger], "trailing hand")
        let veil = flatScene(190, strips: [910..<1011], shade: 153)
        let curtain = try frame(3.87, veil)
        precondition(curtain[middle] & 255 == 153 && curtain[500 * width + 885] & 255 != 190)
        let brighter = try frame(3.90, flatScene(226))
        precondition(brighter[middle] & 255 != 226, "exposure")
        let lensBlocked = try frame(3.93, flatScene(9))
        precondition(lensBlocked[middle] & 255 == 9, "covered lens")
        let wideCurtain = flatScene(190, strips: [0..<1280], shade: 149)
        let sweep = try frame(3.935, wideCurtain)
        precondition(sweep[middle] & 255 == 149, "large curtain mistaken for exposure")
        let disabledMask = try frame(3.94, fingers, nil)
        precondition(disabledMask[finger] & 255 != 51)
        let reenabled = try frame(3.95, fingers)
        precondition(reenabled[finger] == disabledMask[finger], "stale reference after toggle")
        // A distant vertical building edge moves right by 60 px under the yaw.
        let skylineA = flatScene(190, strips: [0..<960], shade: 60)
        let skylineB = flatScene(190, strips: [0..<1020], shade: 60)
        _ = try frame(5, skylineA)
        let pan = try frame(5.033, skylineB, yaw: atan(60.0 / 1200))
        precondition(pan[500 * width + 995] & 255 != 60, "pan mistaken for foreground")
        print("Foreground sequence passed. Holes, dropouts, moving edges, hand, exposure and pan.")

        // Baseline changes at the same camera timestamp must never reuse another mode's mask.
        let off = try frame(6, gray, obstacle, mode: .off)
        for baseline in [OcclusionBaseline.depth, .smooth, .guided, .noDifference, .people] {
            let input: Foreground = baseline == .people ? .people(people) : obstacle
            let blocked = try frame(6, gray, input, mode: baseline)
            precondition(blocked[middle] & 255 == 48 && blocked[middle - 120] & 255 != 48,
                         "baseline \(baseline) did not isolate the strip")
        }
        let missing = try frame(6, gray, nil, mode: .depth)
        precondition(missing == off, "missing depth must not inherit image occlusion")
        _ = try frame(7, gray, obstacle, mode: .noHold)
        let released = try frame(7.016, gray, mode: .noHold)
        precondition(released == off, "hold remained active")
        _ = try frame(8, open, mode: .noDifference)
        let changed = try frame(8.016, fingers, mode: .noDifference)
        precondition(changed[finger] != hand[finger], "difference remained active")
        let reset = try frame(8.016, fingers, mode: .current)
        precondition(reset == changed, "baseline change leaked old history")
        _ = try frame(9, open)
        let expected = try frame(9.016, fingers)
        let prefix = CommandLine.arguments.count > 2 ? CommandLine.arguments[2]
            : FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString).path
        let url = URL(fileURLWithPath: prefix + ".occlusion")
        if FileManager.default.fileExists(atPath: url.path) { try FileManager.default.removeItem(at: url) }
        let recorder = try OcclusionTrace(url: url, burst: true, metadata: ["test": true])
        recorder.event(["event": "invalidPoseTest", "invalid": [Float.nan]])
        _ = try frame(10, open, recorder: recorder)
        let recording = try frame(10.016, fingers, recorder: recorder)
        precondition(recording == expected, "diagnostics changed rendered pixels")
        _ = try frame(11, gray, obstacle, recorder: recorder)
        _ = try frame(11.016, gray, recorder: recorder)
        let finished = DispatchSemaphore(value: 0)
        recorder.finish { result in
            guard case .success(4) = result else { fatalError("capture failed \(result)") }
            finished.signal()
        }
        precondition(finished.wait(timeout: .now() + 10) == .success)
        print("Occlusion baselines, switch reset, capture and pixel parity passed.")

        try checkLayers(queue: queue, cameraPass: cameraPass) { try render(pose: $0, background: $1, foreground: $2, mode: $3) }
            prepare: { _ = try render(pose: $0, background: $1, instance: nil, foreground: $2) }

        let protected = try render(spill: ground, background: gray, roof: roof)
        precondition(protected[foot] & 255 == 48 && protected[pool] & 255 == 48)
        for quality: OpticalPass.Quality in [.off, .balanced, .high, .ultra, .compact] {
            let blocked = try render(quality: quality, spill: spill, roof: roof, foreground: obstacle)
            for y in 300..<800 {
                let band = (y * width + 922)..<(y * width + 998)
                precondition(blocked[band].elementsEqual(camera[band]))
            }
            for x in [825, 1020, 1060, 1100] {
                let sample = 500 * width + x
                precondition(blocked[sample] != camera[sample])
            }
            precondition(blocked[(601 * width)...].elementsEqual(camera[(601 * width)...]))
            let frame = try render(quality: quality, spill: spill, roof: roof)
            let base = quality == .off ? raw : quality == .balanced ? balanced : quality == .compact ? compact : quality == .ultra ? ultra : lit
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
        for quality: OpticalPass.Quality in [.high, .ultra, .compact] {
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

        try checkStreet()
        try checkReflections()
    }

    static func sample(_ style: NightSphereStyle, _ time: Double, reduced: Bool = false) -> SphereDisplay {
        let show = CharacterAnimation(seed: 14)
        show.style = style
        show.reducedMotion = reduced
        show.update(timestampSeconds: 0)
        show.update(timestampSeconds: time)
        return SphereDisplay(character: show)
    }

    /// Only the test reads back the private artwork texture. Verify the base level
    /// and final mip independently of any camera shading or reflected geometry.
    static func checkShowMap(queue: MTLCommandQueue, library: MTLLibrary, maps: URL) throws {
        let pass = try SpherePass(device: queue.device, library: library, meshURL: nil, mapDirectory: maps)
        let count = 128 * 64
        let buffer = queue.device.makeBuffer(length: count * 4 + 256, options: .storageModeShared)!
        func read(_ display: SphereDisplay) -> [SIMD4<UInt8>] {
            let commands = queue.makeCommandBuffer()!
            let map = pass.drawShow(display, commands: commands)!
            precondition(map.width == 128 && map.height == 64 && map.pixelFormat == .rgba8Unorm)
            precondition(map.mipmapLevelCount == 8 && map.storageMode == .private)
            let blit = commands.makeBlitCommandEncoder()!
            for level in [0, 7] {
                let size = MTLSize(width: 128 >> level, height: max(1, 64 >> level), depth: 1)
                let stride = max(256, size.width * 4)
                blit.copy(from: map, sourceSlice: 0, sourceLevel: level, sourceOrigin: MTLOrigin(),
                          sourceSize: size, to: buffer, destinationOffset: level == 0 ? 0 : count * 4,
                          destinationBytesPerRow: stride, destinationBytesPerImage: stride * size.height)
            }
            blit.endEncoding()
            commands.commit()
            commands.waitUntilCompleted()
            precondition(commands.status == .completed)
            let texels = buffer.contents().assumingMemoryBound(to: SIMD4<UInt8>.self)
            let base = Array(UnsafeBufferPointer(start: texels, count: count))
            for c in 0..<4 {
                let mean = base.reduce(0) { $0 + Int($1[c]) } / count
                precondition(abs(Int(texels[count][c]) - mean) <= 3, "Stale or incorrectly filtered mip")
            }
            return base
        }
        let gradient = read(SphereDisplay())
        precondition(gradient[64].y > 200 && gradient[63 * 128 + 64].y < 8)
        // A unit linear emitter rolls down to 0.875 before filtering.
        precondition((222...224).contains(gradient[63 * 128 + 64].z))
        precondition(read(SphereDisplay(emission: 0.2)) == gradient)
        let open = read(sample(.blueCharacter, 0.7)), blink = read(sample(.blueCharacter, 1.56))
        precondition(open[21 * 128 + 63].x > 180 && blink[21 * 128 + 63].x < 32)
        precondition(read(sample(.lightShow, 35)) != read(sample(.lightShow, 37)))
        for style in NightSphereStyle.entries where style.effectId > 0 {
            let first = read(sample(style, 1))
            precondition(first != read(sample(style, 4)), style.title)
            precondition(first == read(sample(style, Double(style.loopSeconds) + 1)), style.title)
        }
        precondition(read(sample(.earth, 1, reduced: true)) == read(sample(.earth, 4, reduced: true)))
        print("Metal artwork passed for all shows, including mip averages, blink, loop and reduced motion.")
    }

    /// Synchronize for measurement only. No drawable, ARKit, pixel readback or presentation.
    static func profile(device: MTLDevice, queue: MTLCommandQueue, image: CVPixelBuffer,
                        cameraPass: CameraPass, pass: OpticalPass, target: MTLRenderPassDescriptor,
                        large: SphereInstance = SphereInstance(center: [0, 0, -500], radius: 175, origin: .zero)) throws {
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

    static func sensorMap<T>(_ format: OSType, sample: (Int) -> T) -> CVPixelBuffer {
        let options: [CFString: Any] = [kCVPixelBufferMetalCompatibilityKey: true,
                                       kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any]]
        var image: CVPixelBuffer?
        precondition(CVPixelBufferCreate(nil, 160, 90, format, options as CFDictionary, &image) == kCVReturnSuccess)
        let buffer = image!
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        for y in 0..<90 {
            let row = CVPixelBufferGetBaseAddress(buffer)!.advanced(by: y * CVPixelBufferGetBytesPerRow(buffer))
            for x in 0..<160 { row.assumingMemoryBound(to: T.self)[x] = sample(x) }
        }
        return buffer
    }

    /// Reproduces a recording where LiDAR reported a distant city at 0.4 m with high confidence.
    static func checkLayers(queue: MTLCommandQueue, cameraPass: CameraPass,
                            render: (CameraSnapshot, CVPixelBuffer, Foreground?, OcclusionBaseline) throws -> [UInt32],
                            prepare: (CameraSnapshot, CVPixelBuffer, Foreground) throws -> Void) throws {
        func shade(_ x: Int, _ y: Int) -> Int { ((x / 14 &* 7919) ^ (y / 14 &* 104729)) % 97 }
        // Near surfaces move left by f·t/Z as the phone moves right. The city stays put.
        func scene(wall: Range<Int>? = nil, shift: Int = 0, hand: Range<Int>? = nil, gain: Int = 100) -> CVPixelBuffer {
            let image = testImage(uniform: true)
            CVPixelBufferLockBaseAddress(image, [])
            defer { CVPixelBufferUnlockBaseAddress(image, []) }
            let bytes = CVPixelBufferGetBaseAddressOfPlane(image, 0)!.assumingMemoryBound(to: UInt8.self)
            let stride = CVPixelBufferGetBytesPerRowOfPlane(image, 0)
            for y in 0..<height {
                for x in 0..<width {
                    var value = 40 + shade(x, y)
                    if let wall, wall.contains(x + shift) { value = 90 + shade(x + shift + 5000, y + 3000) }
                    if hand?.contains(x) == true { value = 30 }
                    bytes[y * stride + x] = UInt8(min(255, value * gain / 100))
                }
            }
            return image
        }
        func depth(_ sample: @escaping (Int) -> Float) -> CVPixelBuffer {
            sensorMap(kCVPixelFormatType_DepthFloat32) { sample($0 * 12 + 6) }
        }
        let confident = sensorMap(kCVPixelFormatType_OneComponent8) { _ in UInt8(2) }
        func pose(_ step: Int, start: Double, moved: Bool = true) -> CameraSnapshot {
            let p = snapshot(yaw: 0, lateral: moved ? Float(step) * 0.002 : 0)
            return CameraSnapshot(timestamp: start + Double(step) / 30, viewport: p.viewport, view: p.view,
                                  projection: p.projection, imageToDisplay: p.imageToDisplay)
        }
        let row = 500 * width
        func gray(_ pixels: [UInt32], _ x: Int, _ image: CVPixelBuffer) -> Bool {
            CVPixelBufferLockBaseAddress(image, .readOnly)
            defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
            let y = CVPixelBufferGetBaseAddressOfPlane(image, 0)!.assumingMemoryBound(to: UInt8.self)
            let value = Int(y[500 * CVPixelBufferGetBytesPerRowOfPlane(image, 0) + x])
            return abs(Int(pixels[row + x] & 255) - value) <= 1 && abs(Int((pixels[row + x] >> 16) & 255) - value) <= 1
        }

        let falseNear = Foreground.layers(people: nil, depth: depth { _ in 0.4 }, confidence: confident)
        /// Replay a sequence with nothing in front, then with depth. A mode change clears the filter's history,
        /// so the two runs must not alternate.
        func replay(_ frames: [(CameraSnapshot, CVPixelBuffer)],
                    check: (Int, _ shown: [UInt32], _ open: [UInt32]) -> Void) throws {
            let open = try frames.map { try render($0.0, $0.1, nil, .off) }
            for (step, frame) in frames.enumerated() {
                check(step, try render(frame.0, frame.1, falseNear, .standard), open[step])
            }
        }
        try replay((0...12).map { (pose($0, start: 100), scene(gain: $0 > 6 ? 130 : 100)) }) { step, shown, open in
            precondition(shown == open, "false near depth hid the sphere at step \(step)")
        }

        let wall = 840..<1080
        for step in 0...12 {
            let shift = step * 6
            let image = scene(wall: wall, shift: shift)
            let source = Foreground.layers(people: nil, depth: depth { _ in 0.4 }, confidence: confident)
            let shown = try render(pose(step, start: 200), image, source, .standard)
            precondition(!gray(shown, 1120, image), "city hid the sphere beside a wall")
            if step >= 8 {
                for x in stride(from: 850, through: 980, by: 10) {
                    precondition(gray(shown, x, image), "wall leak at \(x), step \(step)")
                }
            }
        }

        // Moving before a sphere is placed already proves the wall, so the very first frame with one is right.
        for step in 0...12 { try prepare(pose(step, start: 250), scene(wall: wall, shift: step * 6), falseNear) }
        let placed = scene(wall: wall, shift: 78)
        let first = try render(pose(13, start: 250), placed, falseNear, .standard)
        for x in stride(from: 850, through: 980, by: 10) {
            precondition(gray(first, x, placed), "wall leak at \(x) when the sphere appears")
        }
        precondition(!gray(first, 1120, placed), "city hid the sphere when it appeared")

        // The phone turns back and the frame uncovers city that the older views never saw, with depth still claiming
        // the frame is there. The city must return at once.
        func travel(_ step: Int) -> Int { step <= 12 ? step : 12 - 3 * (step - 12) }
        let reversal = (0...18).map { step -> (CameraSnapshot, CVPixelBuffer) in
            let p = pose(travel(step), start: 0)
            let camera = CameraSnapshot(timestamp: 500 + Double(step) / 30, viewport: p.viewport, view: p.view,
                                        projection: p.projection, imageToDisplay: p.imageToDisplay)
            return (camera, scene(wall: wall, shift: travel(step) * 6))
        }
        try replay(reversal) { step, shown, open in
            guard step > 12 else { return }
            let edges = (wall.lowerBound - travel(step) * 6, wall.upperBound - travel(step) * 6)
            for gap in stride(from: 40, through: 200, by: 8) {
                for x in [edges.0 - gap, edges.1 + gap] {
                    precondition(shown[row + x] == open[row + x], "city \(gap) px beside the frame stayed hidden, step \(step)")
                }
            }
            for x in stride(from: edges.0 + 24, through: edges.1 - 24, by: 8) {
                precondition(gray(shown, x, reversal[step].1), "wall leak at \(x) after turning back, step \(step)")
            }
        }

        // Cloud beside a frame and plaster inside it are equally plain and equally bright, with the same confident
        // depth. Only faint shading tells them apart: it stays put on the cloud and moves with the plaster.
        let plain = (0...12).map { step -> (CameraSnapshot, CVPixelBuffer) in
            let shift = step * 6, image = scene(wall: wall, shift: step * 6)
            CVPixelBufferLockBaseAddress(image, [])
            defer { CVPixelBufferUnlockBaseAddress(image, []) }
            let bytes = CVPixelBufferGetBaseAddressOfPlane(image, 0)!.assumingMemoryBound(to: UInt8.self)
            let stride = CVPixelBufferGetBytesPerRowOfPlane(image, 0)
            for y in 0..<height {
                for x in 0..<width where !wall.contains(x + shift) || (900..<1040).contains(x + shift) {
                    let u = Float(wall.contains(x + shift) ? x + shift : x), v = Float(y)
                    bytes[y * stride + x] = UInt8(190 + 5 * sin(u / 37 + v / 53) * cos(v / 29 - u / 61))
                }
            }
            return (pose(step, start: 600), image)
        }
        try replay(plain) { step, shown, open in
            guard step >= 8 else { return }
            for x in stride(from: 200, through: 1700, by: 20) where !(780..<1140).contains(x + step * 6) {
                precondition(shown[row + x] == open[row + x], "plain sky hid the sphere at \(x), step \(step)")
            }
            for x in stride(from: 910, through: 1030, by: 10) {
                precondition(gray(shown, x - step * 6, plain[step].1), "plain wall leak at \(x), step \(step)")
            }
        }

        // A plain frame with a detailed handle, against city that is as dark in places. Depth ends in lumps, up to
        // 40 px short of the edge or past it. The mask must follow the straight edge in the picture instead.
        let rail = 800..<1080
        let framed = (0...15).map { step -> (CameraSnapshot, CVPixelBuffer) in
            let shift = step * 6, image = scene(wall: rail, shift: shift)
            CVPixelBufferLockBaseAddress(image, [])
            defer { CVPixelBufferUnlockBaseAddress(image, []) }
            let bytes = CVPixelBufferGetBaseAddressOfPlane(image, 0)!.assumingMemoryBound(to: UInt8.self)
            let stride = CVPixelBufferGetBytesPerRowOfPlane(image, 0)
            for y in 0..<height {
                for x in 860..<rail.upperBound where !(920..<970).contains(x) || !(420..<640).contains(y) {
                    bytes[y * stride + x - shift] = UInt8(x < 1060 ? 78 + y % 300 / 100 : 38)
                }
            }
            return (pose(step, start: 700), image)
        }
        let lumps = depth { _ in 0.4 }
        CVPixelBufferLockBaseAddress(lumps, [])
        let cells = CVPixelBufferGetBaseAddress(lumps)!.assumingMemoryBound(to: Float.self)
        let cellStride = CVPixelBufferGetBytesPerRow(lumps) / 4, columns = CVPixelBufferGetWidth(lumps)
        for step in framed.indices {
            for y in 0..<CVPixelBufferGetHeight(lumps) {
                let end = rail.upperBound - step * 6 + [0, 40, -24, 16, -40, 24][y / 5 % 6]
                for x in 0..<columns { cells[y * cellStride + x] = x * width / columns < end ? 0.4 : 4.5 }
            }
            let shown = try render(framed[step].0, framed[step].1, .layers(people: nil, depth: lumps, confidence: confident), .standard)
            guard step >= 10 else { continue }
            let edge = rail.upperBound - step * 6
            var strays = 0, rows = 0
            for y in stride(from: 300, through: 780, by: 4) {
                func hidden(_ x: Int) -> Bool {
                    let pixel = shown[y * width + x]
                    return pixel & 255 == (pixel >> 16) & 255
                }
                for x in stride(from: edge - 200, through: edge - 48, by: 8) {
                    precondition(hidden(x), "spot in the frame \(edge - x) px from its edge, row \(y), step \(step)")
                }
                let last = (edge - 60..<edge + 90).last(where: hidden) ?? 0
                rows += 1
                if abs(last - edge) > 10 { strays += 1 }
            }
            // Following the depth instead would miss the edge in three rows of four.
            precondition(2 * strays < rows, "ragged frame edge in \(strays) of \(rows) rows, step \(step)")
        }
        CVPixelBufferUnlockBaseAddress(lumps, [])

        // Only one side of the hand is recognized. LiDAR completes it but not the city behind.
        let people = sensorMap(kCVPixelFormatType_OneComponent8) { x -> UInt8 in (75..<78).contains(x) ? 255 : 0 }
        let matte = try cameraPass.plane(people, 0, .r8Unorm)
        let handDepth = depth { (900..<1020).contains($0) ? 0.38 : 0.4 }
        _ = try render(pose(0, start: 300, moved: false), scene(), falseNear, .standard)
        let hand = scene(hand: 900..<1020)
        // Hold it long enough for any easing to build up.
        let held = try (1...6).map { try render(pose($0, start: 300, moved: false), hand,
                                                .layers(people: matte.texture, depth: handDepth, confidence: confident), .standard) }.last!
        for x in stride(from: 910, through: 1005, by: 5) { precondition(gray(held, x, hand), "hand hole at \(x)") }
        precondition(!gray(held, 1120, hand) && !gray(held, 820, hand), "hand spread into the city")
        let released = try render(pose(7, start: 300, moved: false), scene(), falseNear, .standard)
        let open = try render(pose(7, start: 300, moved: false), scene(), nil, .off)
        precondition(released == open, "hand left a trail")
        // LiDAR is unsure about the fingers and just as unsure about the depth it invents around them. Only the
        // picture separates them: garden and blue sky are as dark as the hand but cooler, the cloud is gray but brighter.
        let doubtful = sensorMap(kCVPixelFormatType_OneComponent8) { x -> UInt8 in (75..<80).contains(x) ? 2 : 0 }
        for (name, start, cb, cr) in [("garden", 400.0, UInt8(108), UInt8(132)), ("blue sky", 450.0, UInt8(160), UInt8(104))] {
            let backdrop = scene(hand: 0..<width)
            CVPixelBufferLockBaseAddress(backdrop, [])
            for (plane, bytes) in [(0, 1), (1, 2)] {
                let pixels = CVPixelBufferGetBaseAddressOfPlane(backdrop, plane)!.assumingMemoryBound(to: UInt8.self)
                let stride = CVPixelBufferGetBytesPerRowOfPlane(backdrop, plane)
                for y in 0..<CVPixelBufferGetHeightOfPlane(backdrop, plane) {
                    for x in 0..<width where !(900..<1020).contains(x) {
                        if plane == 0 { pixels[y * stride + x] = x < 900 ? 200 : 32 }
                        else if x >= 1020 { pixels[y * stride + x] = x % bytes == 0 ? cb : cr }
                    }
                }
            }
            CVPixelBufferUnlockBaseAddress(backdrop, [])
            let bare = try render(pose(0, start: start, moved: false), backdrop, nil, .off)
            let empty = try render(pose(6, start: start, moved: false), scene(), nil, .off)
            // Nothing may render in another mode from here on, because that would clear the filter's history.
            let fingers = try (0...5).map { try render(pose($0, start: start, moved: false), backdrop,
                                                       .layers(people: matte.texture, depth: depth { _ in 0.38 }, confidence: doubtful), .standard) }
            for (step, shown) in fingers.enumerated() {
                for x in stride(from: 910, through: 1005, by: 5) { precondition(gray(shown, x, backdrop), "finger hole at \(x), \(name), step \(step)") }
                for x in [800, 860, 1060, 1120, 1200] { precondition(shown[row + x] == bare[row + x], "fingers spread to \(x), \(name), step \(step)") }
            }
            let gone = try render(pose(6, start: start, moved: false), scene(), falseNear, .standard)
            precondition(gone == empty, "fingers left a trail, \(name)")
        }
        withExtendedLifetime(matte) {}
        print("People and walls passed. False near depth, exposure, wall parallax, early proof, turning back, plain sky, frame edge, partial hand, unsure fingers and release.")
    }

    static func flatScene(_ background: UInt8, strips: [Range<Int>] = [], shade: UInt8 = 0) -> CVPixelBuffer {
        let image = testImage(uniform: true)
        precondition(CVPixelBufferLockBaseAddress(image, []) == kCVReturnSuccess)
        defer { CVPixelBufferUnlockBaseAddress(image, []) }
        let bytes = CVPixelBufferGetBaseAddressOfPlane(image, 0)!
        let stride = CVPixelBufferGetBytesPerRowOfPlane(image, 0)
        for y in 0..<height {
            let row = bytes.advanced(by: y * stride)
            memset(row, Int32(background), width)
            for strip in strips { memset(row.advanced(by: strip.lowerBound), Int32(shade), strip.count) }
        }
        return image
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
