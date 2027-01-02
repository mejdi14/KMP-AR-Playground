import CoreVideo
import Metal
import simd

/// All textures use sensor UVs. Only the final visibility pass applies the display crop.
/// The serial Metal queue owns history, so no camera buffers or CPU readbacks survive a frame.
final class ForegroundFilter {
    enum Matte {
        case filtered(state: MTLTexture, luma: MTLTexture)
        case depth(MTLTexture, MTLTexture, Float)
        case people(MTLTexture)
        case layers(people: MTLTexture?, walls: MTLTexture?, luma: MTLTexture)
    }

    private struct Parameters {
        var toReference: simd_float3x3
        var toPrevious: simd_float3x3
        var limit: Float
        var elapsed: Float
        var sensor: UInt32
        var refresh: UInt32
        var flags: UInt32
    }

    private let exposure: MTLComputePipelineState
    private let classify: MTLComputePipelineState
    private let resolve: MTLComputePipelineState
    private let scratch: MTLBuffer
    private let offset: MTLBuffer
    private let unusedConfidence: MTLTexture

    private struct Grid {
        let evidence: MTLTexture
        var history: MTLTexture
        var next: MTLTexture
        var reference: MTLTexture
        var replacement: MTLTexture

        init?(device: MTLDevice, width: Int, height: Int) {
            let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .rgba8Unorm, width: width,
                                                             height: height, mipmapped: false)
            d.storageMode = .private
            d.usage = [.shaderRead, .shaderWrite]
            guard let evidence = device.makeTexture(descriptor: d),
                  let history = device.makeTexture(descriptor: d),
                  let next = device.makeTexture(descriptor: d),
                  let reference = device.makeTexture(descriptor: d),
                  let replacement = device.makeTexture(descriptor: d) else { return nil }
            self.evidence = evidence
            self.history = history
            self.next = next
            self.reference = reference
            self.replacement = replacement
        }
    }

    private let walls: WallFilter
    private var baseline = OcclusionBaseline.current
    private var grid: Grid?
    private var previous: CameraSnapshot?
    private var reference: CameraSnapshot?

    init(device: MTLDevice, library: MTLLibrary) throws {
        func pipeline(_ name: String) throws -> MTLComputePipelineState {
            guard let function = library.makeFunction(name: name) else { throw SpherePass.Failure.resources }
            return try device.makeComputePipelineState(function: function)
        }
        walls = try WallFilter(device: device, library: library)
        exposure = try pipeline("foregroundExposure")
        classify = try pipeline("foregroundEvidence")
        resolve = try pipeline("foregroundResolve")
        let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .r8Uint, width: 1, height: 1, mipmapped: false)
        guard let offset = device.makeBuffer(length: MemoryLayout<Float>.size, options: .storageModePrivate),
              let scratch = device.makeBuffer(length: 4, options: .storageModePrivate),
              let unused = device.makeTexture(descriptor: d) else { throw SpherePass.Failure.resources }
        self.scratch = scratch
        self.offset = offset
        unusedConfidence = unused
    }

    func reset() {
        walls.reset()
        previous = nil
        reference = nil
    }

    /// Map world directions to homogeneous sensor UVs. Ignoring translation aligns
    /// the distant skyline while retaining parallax from a nearby post or curtain.
    private func projection(_ camera: CameraSnapshot) -> simd_float3x3 {
        let clip = camera.projection * camera.view
        func column(_ p: SIMD4<Float>) -> SIMD3<Float> {
            SIMD3((p.w + p.x) * 0.5, (p.w - p.y) * 0.5, p.w)
        }
        return camera.displayToImage * simd_float3x3(column(clip.columns.0), column(clip.columns.1),
                                                     column(clip.columns.2))
    }

    func update(_ foreground: Foreground?, image: CVPixelBuffer, camera: CameraSnapshot,
                cameraPass: CameraPass, commands: MTLCommandBuffer, frontMeters: Float,
                mode: OcclusionBaseline = .current, trace: OcclusionSample? = nil) -> Matte? {
        if baseline != mode {
            reset()
            baseline = mode
        }
        if mode == .standard {
            return layers(foreground, image, camera, cameraPass, commands, frontMeters, trace)
        }
        let textures = cameraPass.textures(foreground, commands: commands)
        if let trace {
            trace.fields["frontMeters"] = frontMeters
            switch textures {
            case .depth: trace.fields["bound"] = "depth"
            case .people: trace.fields["bound"] = "people"
            case nil:
                switch foreground {
                case .depth, .people: trace.fields["bound"] = "textureRejected"
                case .camera: trace.fields["bound"] = "camera"
                default: trace.fields["bound"] = "none"
                }
            }
        }
        if mode == .off || mode.isDirect {
            reset()
            guard frontMeters > 0 else { return nil }
            switch (mode, textures) {
            case (.depth, .depth(let depth, let quality)), (.smooth, .depth(let depth, let quality)):
                return .depth(depth, quality, min(4, frontMeters))
            case (.people, .people(let mask)): return .people(mask)
            default: return nil
            }
        }
        guard foreground != nil, frontMeters > 0,
              let (luma, chroma) = cameraPass.guidance(image, commands: commands) else {
            reset()
            return nil
        }
        let width = (luma.width + 3) / 4, height = (luma.height + 3) / 4
        if grid?.history.width != width || grid?.history.height != height {
            reset()
            grid = Grid(device: commands.device, width: width, height: height)
        }
        guard var grid else { return nil }
        if let previous {
            let dt = camera.timestamp - previous.timestamp
            if dt < 0 || dt > 0.2 || previous.viewport != camera.viewport ||
                previous.imageToDisplay != camera.imageToDisplay {
                reset()
            } else if dt == 0 {
                trace?.fields["reused"] = true
                return .filtered(state: grid.history, luma: luma)
            }
        }

        let inverse = projection(camera).inverse
        let refresh = reference.map { camera.timestamp - $0.timestamp >= 0.6 } ?? true
        let detail = trace?.reserveStages(width: width, height: height, device: commands.device)
        var params = Parameters(toReference: reference.map { projection($0) * inverse } ?? simd_float3x3(),
                                toPrevious: previous.map { projection($0) * inverse } ?? simd_float3x3(),
                                limit: min(4, frontMeters),
                                elapsed: previous.map { Float(camera.timestamp - $0.timestamp) } ?? 0,
                                sensor: 0, refresh: refresh ? 1 : 0,
                                flags: mode.filterFlags | (detail == nil ? 0 : 8))
        var source = luma
        var confidence = unusedConfidence
        switch textures {
        case let .depth(depth, quality):
            source = depth
            confidence = quality
            params.sensor = 1
        case let .people(mask):
            source = mask
            params.sensor = 2
        case nil:
            break
        }

        if let trace {
            trace.fields["elapsed"] = params.elapsed
            trace.fields["refresh"] = refresh
            trace.fields["referenceTime"] = reference?.timestamp
            trace.fields["toReference"] = params.toReference.array
            trace.fields["toPrevious"] = params.toPrevious.array
            trace.fields["limit"] = params.limit
            if reference != nil { trace.copy("reference", grid.reference, commands) }
        }
        func encode(_ kernel: MTLComputePipelineState, _ textures: [MTLTexture]) -> Bool {
            guard let encoder = commands.makeComputeCommandEncoder() else { return false }
            encoder.setComputePipelineState(kernel)
            encoder.setBytes(&params, length: MemoryLayout<Parameters>.stride, index: 0)
            encoder.setBuffer(offset, offset: 0, index: 1)
            if kernel !== exposure { encoder.setBuffer(detail ?? scratch, offset: 0, index: 2) }
            for (index, texture) in textures.enumerated() { encoder.setTexture(texture, index: index) }
            let tile = MTLSize(width: 16, height: 16, depth: 1)
            let groups = kernel === exposure ? MTLSize(width: 1, height: 1, depth: 1)
                : MTLSize(width: (width + 15) / 16, height: (height + 15) / 16, depth: 1)
            encoder.dispatchThreadgroups(groups, threadsPerThreadgroup: tile)
            encoder.endEncoding()
            return true
        }
        guard encode(exposure, [luma, grid.reference]),
              encode(classify, [luma, chroma, source, confidence, grid.reference, grid.evidence]),
              encode(resolve, [grid.evidence, grid.history, grid.reference, grid.next, grid.replacement]) else {
            reset()
            return nil
        }
        trace?.copyOffset(offset, commands)
        trace?.copy("evidence", grid.evidence, commands)
        trace?.copy("resolved", grid.next, commands)
        swap(&grid.history, &grid.next)
        if refresh {
            swap(&grid.reference, &grid.replacement)
            reference = camera
        }
        previous = camera
        self.grid = grid
        return .filtered(state: grid.history, luma: luma)
    }

    /// No sphere is drawn yet. Walls take a moment to prove, so begin before one appears.
    func prepare(_ foreground: Foreground?, image: CVPixelBuffer, camera: CameraSnapshot,
                 cameraPass: CameraPass, commands: MTLCommandBuffer) {
        previous = nil
        reference = nil
        // Only the default mode has walls. Without this its first frame would count as a mode change.
        baseline = .standard
        guard case let .layers(people, depth?, confidence?) = foreground,
              let (luma, chroma) = cameraPass.guidance(image, commands: commands),
              case let .depth(z, quality) = cameraPass.textures(.depth(depth, confidence: confidence), commands: commands) else {
            reset()
            return
        }
        walls.update(depth: z, confidence: quality, people: people, luma: luma, chroma: chroma,
                     camera: camera, commands: commands, limit: 4, hiding: false)
    }

    /// People come from ARKit's matte. Depth can only add a wall that parallax has confirmed.
    private func layers(_ foreground: Foreground?, _ image: CVPixelBuffer, _ camera: CameraSnapshot,
                        _ cameraPass: CameraPass, _ commands: MTLCommandBuffer, _ frontMeters: Float,
                        _ trace: OcclusionSample?) -> Matte? {
        guard case let .layers(people, depth, confidence) = foreground, frontMeters > 0,
              let (luma, chroma) = cameraPass.guidance(image, commands: commands) else {
            reset()
            return nil
        }
        var mask: MTLTexture?
        if let depth, let confidence,
           case let .depth(z, quality) = cameraPass.textures(.depth(depth, confidence: confidence), commands: commands) {
            mask = walls.update(depth: z, confidence: quality, people: people, luma: luma, chroma: chroma,
                                camera: camera, commands: commands, limit: min(4, frontMeters))
        } else {
            walls.reset()
        }
        trace?.fields["frontMeters"] = frontMeters
        trace?.fields["bound"] = [people == nil ? nil : "people", mask == nil ? nil : "walls"]
            .compactMap { $0 }.joined(separator: "+")
        if let mask { trace?.copy("resolved", mask, commands) }
        return people == nil && mask == nil ? nil : .layers(people: people, walls: mask, luma: luma)
    }
}
