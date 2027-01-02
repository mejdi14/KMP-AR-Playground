import CoreVideo
import Metal
import simd

/// How noisy the camera picture is at eight tones, from its flattest patches. Keeps no image.
struct CameraNoise {
    /// Recorded days, dark to bright. It fills in for tones that are missing or full of detail.
    private static let shape: [Float] = [1, 0.92, 0.72, 0.62, 0.54, 0.42, 0.22, 0.05]
    private static let steps = 32
    /// Patches seen lately, by tone and by variance in steps of a fifth of a doubling of the deviation.
    private var patches = [Float](repeating: 0, count: 8 * steps)
    private var time: TimeInterval?
    private var random: UInt32 = 1
    /// Deviation in 8-bit codes.
    private(set) var levels = shape.map { 0.6 * $0 }

    mutating func update(_ image: CVPixelBuffer, timestamp: TimeInterval) {
        let elapsed = time.map { Float(timestamp - $0) } ?? .infinity
        guard elapsed != 0, CVPixelBufferGetPlaneCount(image) == 2,
              CVPixelBufferLockBaseAddress(image, .readOnly) == kCVReturnSuccess else { return }
        defer { CVPixelBufferUnlockBaseAddress(image, .readOnly) }
        let width = CVPixelBufferGetWidthOfPlane(image, 0), height = CVPixelBufferGetHeightOfPlane(image, 0)
        guard width > 64, height > 64, let base = CVPixelBufferGetBaseAddressOfPlane(image, 0) else { return }
        time = timestamp
        let first = !(elapsed > 0 && elapsed < 2)
        let row = CVPixelBufferGetBytesPerRowOfPlane(image, 0), luma = base.assumingMemoryBound(to: UInt8.self)
        let fade = first ? 0 : exp(-elapsed / 0.6)
        for i in patches.indices { patches[i] *= fade }
        for _ in 0..<(first ? 2400 : 240) {
            random = random &* 1_664_525 &+ 1_013_904_223
            let x = (Int(random >> 16) * (width - 8)) >> 16
            random = random &* 1_664_525 &+ 1_013_904_223
            let y = (Int(random >> 16) * (height - 8)) >> 16
            // What is left of 8 x 8 pixels without their average and slope.
            var sum: Int32 = 0, square: Int32 = 0, across: Int32 = 0, down: Int32 = 0
            for j in 0..<8 {
                let line = luma + (y + j) * row + x
                var part: Int32 = 0
                for i in 0..<8 {
                    let v = Int32(line[i])
                    part += v
                    square += v * v
                    across += v * Int32(2 * i - 7)
                }
                sum += part
                down += part * Int32(2 * j - 7)
            }
            let a = Float(across), b = Float(down), s = Float(sum)
            let variance = max(0.001, (Float(square) - s * s / 64 - (a * a + b * b) / 1344) / 61)
            let step = min(Self.steps - 1, max(0, Int((log2(variance) + 5) * 2.5)))
            patches[Int(sum) / 2048 * Self.steps + step] += 1
        }
        // The flattest patches of each tone have next to no detail of their own.
        var found = [Float?](repeating: nil, count: 8)
        for tone in 0..<8 {
            let part = patches[tone * Self.steps..<(tone + 1) * Self.steps], total = part.reduce(0, +)
            guard total > 40 else { continue }
            var left = 0.05 * total
            for (step, count) in part.enumerated() {
                if count >= left, count > 0 {
                    // Rounding to 8 bits is no noise of the camera, and the flattest patches lie a little low.
                    let variance = step == 0 ? 0 : exp2((Float(step) + left / count) / 2.5 - 5)
                    found[tone] = 1.17 * max(0, variance - 1 / 12).squareRoot()
                    break
                }
                left -= count
            }
        }
        // Detail can only add to a tone, so the quieter tones tell the strength.
        let ratios = zip(found, Self.shape).prefix(7).compactMap { found, shape in found.map { $0 / shape } }.sorted()
        guard !ratios.isEmpty else { return }
        let strength = min(8, ratios[(ratios.count - 1) * 2 / 5]), ease = first ? 1 : 1 - exp(-elapsed / 0.3)
        for tone in 0..<8 {
            let usual = strength * Self.shape[tone]
            let level = found[tone].map { min(1.4 * usual, max(0.6 * usual, $0)) } ?? usual
            levels[tone] += (level - levels[tone]) * ease
        }
    }
}

/// Makes drawn things as soft and as noisy as the camera picture around them.
final class CameraGrain {
    private static let side = 512
    private(set) var noise = CameraNoise()
    private let make, measure, copy: MTLComputePipelineState
    private let level: MTLBuffer
    private let tile: MTLTexture
    /// What the tile was made from. ARKit owns its texture.
    private weak var source: (any MTLTexture)?
    private var slice: UInt32?
    private var ready = false

    init(device: MTLDevice, library: MTLLibrary) throws {
        func kernel(_ name: String) throws -> MTLComputePipelineState {
            guard let function = library.makeFunction(name: name) else { throw SpherePass.Failure.resources }
            return try device.makeComputePipelineState(function: function)
        }
        make = try kernel("makeGrain")
        measure = try kernel("measureGrain")
        copy = try kernel("copyGrain")
        let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .r8Snorm, width: Self.side,
                                                         height: Self.side, mipmapped: false)
        d.storageMode = .private
        d.usage = [.shaderRead, .shaderWrite]
        guard let tile = device.makeTexture(descriptor: d),
              let level = device.makeBuffer(length: 8, options: .storageModePrivate) else { throw SpherePass.Failure.resources }
        self.tile = tile
        self.level = level
    }

    private static func readable(_ texture: MTLTexture) -> Bool {
        let formats: [MTLPixelFormat] = [.r8Unorm, .r8Snorm, .r16Unorm, .r16Snorm, .r16Float, .r32Float,
                                         .rg8Unorm, .rg8Snorm, .rg16Float, .rgba8Unorm, .rgba8Unorm_srgb, .rgba8Snorm,
                                         .bgra8Unorm, .bgra8Unorm_srgb, .rgba16Unorm, .rgba16Float, .rgba32Float]
        return texture.textureType == .type3D && formats.contains(texture.pixelFormat) &&
            (texture.usage.isEmpty || texture.usage.contains(.shaderRead)) && min(texture.width, texture.height) >= 16
    }

    /// Only the pattern comes from ARKit. Its strength comes from the picture, since ARKit does not tell its unit.
    func prepare(_ grain: (texture: MTLTexture, intensity: Float)?, image: CVPixelBuffer, timestamp: TimeInterval,
                 commands: MTLCommandBuffer) throws {
        noise.update(image, timestamp: timestamp)
        let texture = grain.flatMap { Self.readable($0.texture) ? $0.texture : nil }
        let amount = grain.map { $0.intensity.isFinite ? min(1, max(0, $0.intensity)) : 0 } ?? 0
        var wanted = texture.map { UInt32((amount * Float($0.depth - 1)).rounded()) }
        guard !ready || wanted != slice || texture !== source else { return }
        guard let encoder = commands.makeComputeCommandEncoder() else { throw SpherePass.Failure.resources }
        defer { encoder.endEncoding() }
        if let texture {
            encoder.setComputePipelineState(measure)
            encoder.setTexture(texture, index: 0)
            encoder.setBytes(&wanted, length: 4, index: 0)
            encoder.setBuffer(level, offset: 0, index: 1)
            encoder.dispatchThreadgroups(MTLSize(width: 1, height: 1, depth: 1),
                                         threadsPerThreadgroup: MTLSize(width: 1, height: 1, depth: 1))
            encoder.setComputePipelineState(copy)
            encoder.setTexture(texture, index: 1)
        } else {
            encoder.setComputePipelineState(make)
        }
        encoder.setTexture(tile, index: 0)
        encoder.dispatchThreadgroups(MTLSize(width: Self.side / 8, height: Self.side / 8, depth: 1),
                                     threadsPerThreadgroup: MTLSize(width: 8, height: 8, depth: 1))
        source = texture
        slice = wanted
        ready = true
    }

    /// `texel` is the size of one pixel of the drawn object on screen.
    func bind(_ encoder: MTLRenderCommandEncoder, image: CVPixelBuffer, camera: CameraSnapshot, texel: Float, width: Int, height: Int) {
        let size = SIMD2(Float(CVPixelBufferGetWidth(image)), Float(CVPixelBufferGetHeight(image)))
        // The lens and the enlarged picture, in square camera pixels. Fitted to distant edges in recordings.
        let across = camera.displayToImage.columns.0
        let enlarged = Float(camera.viewport.width) / max(1, simd_length(SIMD2(across.x, across.y) * size))
        let missing = max(0, 0.26 * enlarged * enlarged - texel * texel / 12)
        // Between pixels, linear reads soften by themselves.
        let spread = texel == 1 ? min(1, missing) : max(0, missing / (texel * texel) - 1.0 / 6).squareRoot()
        // Follow the camera images, not the screen: a repeated image keeps its noise.
        var seed = UInt64(bitPattern: Int64(camera.timestamp * 100_000)) &* 0x9E37_79B9_7F4A_7C15
        seed ^= seed >> 29
        seed = seed &* 0xBF58_476D_1CE4_E5B9
        seed ^= seed >> 32
        let shift = SIMD2(Float(seed & 511), Float(seed >> 9 & 511)) / Float(Self.side), tiles = size / Float(Self.side)
        let n = noise.levels.map { $0 / 255 }
        var look = (SIMD4(n[0], n[1], n[2], n[3]), SIMD4(n[4], n[5], n[6], n[7]),
                    SIMD4(shift.x, shift.y, tiles.x, tiles.y),
                    SIMD4(spread / Float(width), spread / Float(height), Float(seed >> 18 & 63) * 5.588238, 0))
        encoder.setFragmentBytes(&look, length: MemoryLayout.size(ofValue: look), index: 5)
        encoder.setFragmentTexture(tile, index: 6)
    }
}

/// One tracked texture set on the renderer's serial command queue. Each frame
/// overwrites all samples to avoid trails when panning.
final class OpticalPass {
    enum Quality: String {
        case ultra, high, balanced, compact, off

        func dimension(_ pixels: Int) -> Int {
            switch self {
            case .ultra: return pixels * 3 / 2
            case .balanced: return max(1, pixels * 85 / 100)
            case .compact: return max(1, pixels * 2 / 3)
            default: return pixels
            }
        }

        var compositeMode: Float {
            switch self {
            case .ultra: return 2
            case .high: return 1
            default: return -1
            }
        }

        /// Share of each glow level, finest first. They add up to one.
        var glow: [Float] {
            switch self {
            case .ultra: return [0.35, 0.05, 0.45, 0.15]
            case .high: return [0.15, 0.05, 0.6, 0.2]
            default: return [0.14, 0.82, 0.04]
            }
        }

        static var requested: Quality? {
            let args = ProcessInfo.processInfo.arguments
            guard let index = args.firstIndex(of: "-SkylineOptics"), index + 1 < args.count else { return nil }
            return Quality(rawValue: args[index + 1])
        }
    }

    private let spherePass: SpherePass
    private let roofPass: RoofPass
    private let blueprintPass: BlueprintPass
    private let foregroundFilter: ForegroundFilter
    func resetForeground() {
        foregroundFilter.reset()
        shadowPass.reset()
        lightMeter.turnedAround()
        outside.forget()
    }
    struct Figure {
        let pass: FigurePass
        let site: SphereInstance
        let seated: Float
    }

    /// Single-site callers can still use the sphere slot as a figure's transform.
    var figure: FigurePass?
    /// 0 stands, 1 sits, anything between is on the way.
    var seated: Float = 0
    /// Set these from the camera to follow the light of the scene.
    var shadow = ShadowStrength()
    var lightMeter = SceneLightEstimator()
    private(set) var light = SceneLight(level: 1)
    private let outside: OutsideReader
    private let shadowPass: ShadowPass
    private let sphereCaster: ShadowCaster
    let grain: CameraGrain
    private let composite: MTLRenderPipelineState
    private let figureComposite: MTLRenderPipelineState
    private let start: MTLComputePipelineState
    private let shrink: MTLComputePipelineState
    private let grow: MTLComputePipelineState
    private var building: MTLTexture?
    /// The glow shrinks down `levels`, then grows back up `sums`. The finest sum is the result.
    private var levels = [MTLTexture]()
    private var sums = [MTLTexture]()
    private var sceneDepth: MTLTexture?
    private var samples: MTLTexture?
    private var emissionSamples: MTLTexture?
    private var emission: MTLTexture?
    var quality = Quality.requested ?? .high

    init(device: MTLDevice, library: MTLLibrary, meshURL: URL? = SphereMesh.bundled,
         mapDirectory: URL = Bundle.main.bundleURL) throws {
        foregroundFilter = try ForegroundFilter(device: device, library: library)
        roofPass = try RoofPass(device: device, library: library)
        blueprintPass = try BlueprintPass(device: device, library: library)
        spherePass = try SpherePass(device: device, library: library, meshURL: meshURL, mapDirectory: mapDirectory)
        shadowPass = try ShadowPass(device: device, library: library)
        outside = try OutsideReader(device: device, library: library)
        grain = try CameraGrain(device: device, library: library)
        sphereCaster = try ShadowCaster(device: device, sphere: try meshURL.map { try SphereMesh(contentsOf: $0) }
                                            ?? SphereMesh(cut: SphereMesh.defaultCut))
        let descriptor = MTLRenderPipelineDescriptor()
        descriptor.label = "Camera and optical response"
        descriptor.vertexFunction = library.makeFunction(name: "cameraVertex")
        descriptor.colorAttachments[0].pixelFormat = CameraPass.colorFormat
        descriptor.depthAttachmentPixelFormat = CameraPass.depthFormat
        func compose(figure: Bool) throws -> MTLRenderPipelineState {
            var figure = figure
            let values = MTLFunctionConstantValues()
            values.setConstantValue(&figure, type: .bool, index: 0)
            descriptor.fragmentFunction = try library.makeFunction(name: "opticalComposite", constantValues: values)
            return try device.makeRenderPipelineState(descriptor: descriptor)
        }
        composite = try compose(figure: false)
        figureComposite = try compose(figure: true)
        func kernel(_ name: String) throws -> MTLComputePipelineState {
            guard let function = library.makeFunction(name: name) else { throw SpherePass.Failure.resources }
            return try device.makeComputePipelineState(function: function)
        }
        start = try kernel("startGlow")
        shrink = try kernel("shrinkGlow")
        grow = try kernel("growGlow")
    }

    private func texture(_ device: MTLDevice, _ width: Int, _ height: Int, _ usage: MTLTextureUsage) throws -> MTLTexture {
        let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .rgba16Float, width: width,
                                                         height: height, mipmapped: false)
        d.storageMode = .private
        d.usage = [usage, .shaderRead]
        guard let texture = device.makeTexture(descriptor: d) else { throw SpherePass.Failure.resources }
        return texture
    }

    private func drawScene(_ sphere: SphereInstance?, _ figures: [Figure], _ display: SphereDisplay,
                           _ camera: CameraSnapshot, _ depth: MTLTexture, _ commands: MTLCommandBuffer,
                           _ mask: MTLTexture?) throws -> MTLTexture {
        let width = quality.dimension(depth.width), height = quality.dimension(depth.height)
        let multisample = !figures.isEmpty, mixed = multisample && sphere != nil
        let count = multisample ? 4 : 1
        let ownDepth = multisample || width != depth.width || height != depth.height
        func attachment(_ format: MTLPixelFormat) throws -> MTLTexture {
            let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: format, width: width,
                                                             height: height, mipmapped: false)
            d.textureType = multisample ? .type2DMultisample : .type2D
            d.sampleCount = count
            d.usage = .renderTarget
            #if targetEnvironment(simulator)
            d.storageMode = .private
            #else
            d.storageMode = .memoryless
            #endif
            guard let texture = commands.device.makeTexture(descriptor: d) else { throw SpherePass.Failure.resources }
            return texture
        }
        if building?.width != width || building?.height != height {
            building = nil
            levels.removeAll()
            sums.removeAll()
            sceneDepth = nil
            samples = nil
            emissionSamples = nil
            emission = nil
            building = try texture(commands.device, width, height, .renderTarget)
        }
        guard let building else { throw SpherePass.Failure.resources }
        if !ownDepth { sceneDepth = nil }
        else if sceneDepth?.sampleCount != count { sceneDepth = try attachment(depth.pixelFormat) }
        if multisample && samples == nil { samples = try attachment(.rgba16Float) }
        if !mixed {
            emission = nil
            emissionSamples = nil
        } else if emission == nil {
            emissionSamples = try attachment(.rgba16Float)
            emission = try texture(commands.device, width, height, .renderTarget)
        }

        let target = MTLRenderPassDescriptor()
        func color(_ index: Int, _ result: MTLTexture, _ msaa: MTLTexture?) {
            let output = target.colorAttachments[index]!
            output.texture = msaa ?? result
            output.resolveTexture = msaa == nil ? nil : result
            output.loadAction = .clear
            output.clearColor = MTLClearColorMake(0, 0, 0, 0)
            output.storeAction = msaa == nil ? .store : .multisampleResolve
        }
        color(0, building, multisample ? samples : nil)
        if let emission { color(1, emission, emissionSamples) }
        target.depthAttachment.texture = sceneDepth ?? depth
        target.depthAttachment.loadAction = .clear
        target.depthAttachment.clearDepth = 1
        target.depthAttachment.storeAction = .dontCare
        guard let encoder = commands.makeRenderCommandEncoder(descriptor: target) else {
            throw SpherePass.Failure.resources
        }
        var texel = SIMD2(1 / Float(width), 1 / Float(height))
        for item in figures {
            item.pass.encode(item.site, seated: item.seated, camera: camera, light: light, mask: mask,
                             shade: shadow, texel: texel, mixed: mixed, encoder: encoder)
        }
        if let sphere {
            encoder.setFragmentBytes(&texel, length: MemoryLayout.size(ofValue: texel), index: 2)
            spherePass.encode(sphere: sphere, camera: camera, encoder: encoder, display: display, hdr: true,
                              roof: mask, light: light, mixed: mixed)
        }
        encoder.endEncoding()
        return building
    }

    private func bloom(_ source: MTLTexture, _ commands: MTLCommandBuffer) throws -> MTLTexture {
        let weights = quality.glow
        func level(_ index: Int) throws -> MTLTexture {
            let scale = 4 << index
            return try texture(commands.device, max(1, source.width / scale),
                               max(1, source.height / scale), .shaderWrite)
        }
        while levels.count < weights.count { levels.append(try level(levels.count)) }
        while sums.count < weights.count - 1 { sums.append(try level(sums.count)) }
        guard let encoder = commands.makeComputeCommandEncoder() else { throw SpherePass.Failure.resources }
        defer { encoder.endEncoding() }
        func run(_ step: MTLComputePipelineState, _ source: MTLTexture, _ result: MTLTexture) {
            encoder.setComputePipelineState(step)
            encoder.setTexture(source, index: 0)
            encoder.setTexture(result, index: 1)
            encoder.dispatchThreadgroups(MTLSize(width: (result.width + 7) / 8,
                                                 height: (result.height + 7) / 8, depth: 1),
                                         threadsPerThreadgroup: MTLSize(width: 8, height: 8, depth: 1))
        }
        run(start, source, levels[0])
        for i in 1..<weights.count { run(shrink, levels[i - 1], levels[i]) }
        var smaller = levels[weights.count - 1], gain = weights[weights.count - 1]
        for i in (0..<weights.count - 1).reversed() {
            var weight = SIMD2(weights[i], gain)
            encoder.setBytes(&weight, length: MemoryLayout.size(ofValue: weight), index: 0)
            encoder.setTexture(levels[i], index: 2)
            run(grow, smaller, sums[i])
            smaller = sums[i]
            gain = 1
        }
        return smaller
    }

    func encode(image: CVPixelBuffer, cameraPass: CameraPass, camera: CameraSnapshot,
                commands: MTLCommandBuffer, target: MTLRenderPassDescriptor,
                sphere site: SphereInstance?, figures placed: [Figure] = [], display: SphereDisplay, visibility: Float,
                bloomStrength: Float, spill: SpillLighting = SpillLighting(),
                roof: RoofMask = RoofMask(), markerElevation: Float? = nil, markerSite: SphereInstance? = nil,
                scan: [Float]? = nil, drawing: BlueprintDrawing? = nil,
                foreground: Foreground? = nil, mode: OcclusionBaseline = .current, daylight: Float = 1,
                cameraGrain: (texture: MTLTexture, intensity: Float)? = nil,
                trace: OcclusionSample? = nil) throws {
        var figures = placed
        let sphere: SphereInstance?
        if let figure, let site, placed.isEmpty {
            figures = [Figure(pass: figure, site: site, seated: seated)]
            sphere = nil
        } else {
            sphere = site
        }
        let primary = sphere ?? figures.first?.site
        let visible = primary != nil && visibility > 0
        var mask: MTLTexture?
        if visible || drawing != nil {
            // A shared foreground wall must be nearer than the closest model facing the camera.
            let sites = figures.map(\.site) + [sphere].compactMap { $0 }
            let front = sites.map { -(camera.view * SIMD4($0.center, 1)).z - $0.radius }
                .filter { $0 > 0 }.min() ?? 20
            let matte = foregroundFilter.update(foreground, image: image, camera: camera,
                                                cameraPass: cameraPass, commands: commands, frontMeters: front,
                                                mode: mode, trace: trace)
            mask = try roofPass.visibility(roof, camera, commands, foreground: matte)
            trace?.fields["automaticMask"] = matte != nil
            trace?.fields["roofVertices"] = roof.points.count
            if let mask { trace?.copy("visibility", mask, commands) }
            if let primary, visible {
                light = lightMeter.update(image, camera: camera, outside: outside.view(for: camera), object: primary, level: daylight)
                if let mask { outside.read(mask, camera: camera, commands: commands) }
            }
        } else {
            foregroundFilter.prepare(foreground, image: image, camera: camera, cameraPass: cameraPass, commands: commands)
        }
        var pipeline: MTLRenderPipelineState?
        var layers: (building: MTLTexture, halo: MTLTexture)?
        var optics = SIMD4<Float>.zero
        var lighting = SpillUniforms()
        var showMap: MTLTexture?
        var casters = [(site: SphereInstance, pass: ShadowPass)]()
        if let primary, visible, quality != .off || !figures.isEmpty {
            guard let depth = target.depthAttachment.texture else { throw SpherePass.Failure.resources }
            if let sphere {
                try shadowPass.draw(sphereCaster, bones: [matrix_identity_float4x4], seated: 0,
                                    sun: sphere.axes.transpose * sphere.sun, shadesItself: false, commands: commands)
                casters.append((sphere, shadowPass))
            }
            for item in figures {
                let pass = item.pass, sun = item.site.axes.transpose * item.site.sun
                try pass.shadows.draw(pass.caster, bones: pass.bones(seated: item.seated), seated: item.seated,
                                      sun: sun, shadesItself: true, commands: commands)
                casters.append((item.site, pass.shadows))
            }
            try grain.prepare(cameraGrain, image: image, timestamp: camera.timestamp, commands: commands)
            let shell = try drawScene(sphere, figures, display, camera, depth, commands, mask)
            let strength = sphere != nil && bloomStrength.isFinite ? min(1, max(0, bloomStrength)) : 0
            layers = (shell, strength > 0 ? try bloom(emission ?? shell, commands) : shell)
            let center = camera.view * SIMD4(primary.center, 1)
            let distance = simd_length(SIMD3(center.x, center.y, center.z))
            optics = [strength, min(1, visibility), 1 - exp(-0.00015 * distance), quality.compositeMode]
            pipeline = figures.isEmpty ? composite : figureComposite
            if let sphere {
                lighting = spill.uniforms(camera: camera, sphere: sphere, display: display, night: light.streetNight)
                if lighting.eye.w > 0, let map = spherePass.drawShow(display, commands: commands) {
                    showMap = map
                    lighting.showInfo.w = 1
                }
            }
        }
        guard let encoder = commands.makeRenderCommandEncoder(descriptor: target) else {
            throw SpherePass.Failure.resources
        }
        defer { encoder.endEncoding() }
        if let layers {
            encoder.setFragmentBytes(&lighting, length: MemoryLayout.size(ofValue: lighting), index: 1)
            // Metal requires a bound texture even on frames using the palette fallback.
            encoder.setFragmentTexture(showMap ?? layers.building, index: 7)
            let street = spill.streetData
            encoder.setFragmentBytes(street, length: street.count * MemoryLayout<Float>.stride, index: 6)
            encoder.setFragmentBytes(&optics, length: MemoryLayout.size(ofValue: optics), index: 0)
            let dim = light.day * light.clarity
            // Night has no sun and too little sky to hide. Glare lies over a shadow as over everything else.
            // Match the three GroundShadow entries in the composite, using a zero map for empty slots.
            struct GroundShadow {
                var map = simd_float3x3(diagonal: .zero)
                var strength = SIMD4<Float>.zero
            }
            var ground = [GroundShadow](repeating: GroundShadow(), count: 3)
            for (index, binding) in [4, 8, 9].enumerated() {
                let caster = index < casters.count ? casters[index] : nil
                encoder.setFragmentTexture(caster?.pass.ground ?? shadowPass.ground, index: binding)
                if let caster, light.day > 0 {
                    ground[index].map = ShadowPass.groundTransform(caster.site, camera: camera)
                    ground[index].strength = SIMD4(shadow.contact * dim, shadow.cast * dim, light.day, 0)
                }
            }
            encoder.setFragmentBytes(ground, length: ground.count * MemoryLayout<GroundShadow>.stride, index: 4)
            var hasRoof: UInt32 = mask == nil ? 0 : 1
            encoder.setFragmentBytes(&hasRoof, length: 4, index: 2)
            encoder.setFragmentTexture(mask ?? layers.building, index: 5)
            encoder.setFragmentTexture(layers.building, index: 2)
            encoder.setFragmentTexture(layers.halo, index: 3)
            grain.bind(encoder, image: image, camera: camera, texel: Float(camera.viewport.width) / Float(layers.building.width),
                       width: layers.building.width, height: layers.building.height)
        }
        try cameraPass.encode(image: image, camera: camera, commands: commands,
                              encoder: encoder, composite: pipeline, scan: scan)
        if let sphere, quality == .off, figures.isEmpty {
            spherePass.encode(sphere: sphere, camera: camera, encoder: encoder,
                              visibility: visibility, display: display, roof: mask)
        }
        if let drawing { try blueprintPass.encode(drawing, camera: camera, encoder: encoder, mask: mask) }
        if visible {
            roofPass.outline(roof, camera, encoder)
            if let marker = markerSite ?? primary, let markerElevation {
                roofPass.marker(marker.center - SIMD3(0, markerElevation, 0), camera, encoder)
            }
        }
    }
}
