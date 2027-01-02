import CoreVideo
import Metal
import simd

/// Finds walls and window frames without trusting LiDAR alone. Depth over a distant city often
/// reads well under a meter, sometimes with high confidence. Each near reading is a proposal:
/// it counts only if the picture moves the way a surface at that distance would as the phone moves.
/// Unproven cells leave the sphere visible. The same pass completes a partly detected hand.
final class WallFilter {
    private struct Parameters {
        var toReference = simd_float3x3()
        var toRecent = simd_float3x3()
        var toPrevious = simd_float3x3()
        var referenceShift = SIMD3<Float>()
        var recentShift = SIMD3<Float>()
        var previousShift = SIMD3<Float>()
        var limit: Float = 0
        var elapsed: Float = 0
        var hasReference: UInt32 = 0
        var hasPrevious: UInt32 = 0
        var hasPeople: UInt32 = 0
        var step: Int32 = 1
        var older: UInt32 = 0
        var newer: UInt32 = 0
        var phase: UInt32 = 1
        var crop = SIMD4<Float>(0, 0, 1, 1)
    }

    private struct Grid {
        /// Luma of this frame and of two older views, one slice each. Keeping a view only renames its slice.
        let views: MTLTexture
        let slices: [MTLTexture]
        var current = 0, older = 1, newer = 2
        var history, next, filled, scratch, shown, eased, mask, last: MTLTexture
        let edges: MTLTexture
        var guide: MTLTexture { slices[current] }

        /// Verdicts are kept at half the resolution of the luma grid used for matching.
        init?(_ device: MTLDevice, _ width: Int, _ height: Int) {
            let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .rgba8Unorm, width: width,
                                                             height: height, mipmapped: false)
            d.storageMode = .private
            d.usage = [.shaderRead, .shaderWrite]
            d.textureType = .type2DArray
            d.arrayLength = 3
            guard let views = device.makeTexture(descriptor: d) else { return nil }
            self.views = views
            slices = (0..<3).compactMap {
                views.makeTextureView(pixelFormat: .rgba8Unorm, textureType: .type2D, levels: 0..<1, slices: $0..<($0 + 1))
            }
            d.textureType = .type2D
            d.arrayLength = 1
            d.width = width / 2
            d.height = height / 2
            let all = (0..<8).compactMap { _ in device.makeTexture(descriptor: d) }
            // One stretch of outline for every four by four cells.
            d.width = width / 8
            d.height = height / 8
            d.pixelFormat = .rgba16Float
            guard all.count == 8, slices.count == 3, let edges = device.makeTexture(descriptor: d) else { return nil }
            self.edges = edges
            (history, next, filled) = (all[0], all[1], all[2])
            (scratch, shown, eased) = (all[3], all[4], all[5])
            (mask, last) = (all[6], all[7])
        }

        /// Turns this frame's guide into the recent view. Retiring moves that one up first.
        mutating func keep(retiring: Bool) {
            if retiring { swap(&older, &newer) }
            swap(&newer, &current)
        }
    }

    private let guide, measure, fill, edge, outline: MTLComputePipelineState
    private var grid: Grid?
    private var previous: CameraSnapshot?
    private var reference: CameraSnapshot?
    private var recent: CameraSnapshot?
    private var odd = false
    /// The coverage belongs to the previous frame. False while proof is gathered with no sphere shown.
    private var covered = false

    init(device: MTLDevice, library: MTLLibrary) throws {
        func pipeline(_ name: String) throws -> MTLComputePipelineState {
            guard let function = library.makeFunction(name: name) else { throw SpherePass.Failure.resources }
            return try device.makeComputePipelineState(function: function)
        }
        guide = try pipeline("wallGuide")
        measure = try pipeline("wallMeasure")
        fill = try pipeline("wallFill")
        edge = try pipeline("wallEdge")
        outline = try pipeline("wallOutline")
    }

    func reset() {
        previous = nil
        reference = nil
        recent = nil
        covered = false
    }

    /// World point X maps to homogeneous sensor UV A·X + b, whose third component is
    /// the distance along the camera axis, the same quantity as an ARKit depth sample.
    private func projection(_ camera: CameraSnapshot) -> (simd_float3x3, SIMD3<Float>) {
        let clip = camera.projection * camera.view
        func column(_ p: SIMD4<Float>) -> SIMD3<Float> {
            camera.displayToImage * SIMD3((p.w + p.x) * 0.5, (p.w - p.y) * 0.5, p.w)
        }
        return (simd_float3x3(column(clip.columns.0), column(clip.columns.1), column(clip.columns.2)),
                column(clip.columns.3))
    }

    /// Returns luma in red and wall or completed hand coverage in alpha, in sensor UVs.
    /// With no sphere to hide it only measures, so that the proof exists when one appears.
    @discardableResult
    func update(depth: MTLTexture, confidence: MTLTexture, people: MTLTexture?, luma: MTLTexture, chroma: MTLTexture,
                camera: CameraSnapshot, commands: MTLCommandBuffer, limit: Float, hiding: Bool = true) -> MTLTexture? {
        let width = (luma.width + 7) / 8 * 2, height = (luma.height + 7) / 8 * 2
        if grid?.guide.width != width || grid?.guide.height != height {
            reset()
            grid = Grid(commands.device, width, height)
        }
        guard var grid else { return nil }
        if let previous {
            let dt = camera.timestamp - previous.timestamp
            if dt == 0 && previous.viewport == camera.viewport && (covered || !hiding) { return covered ? grid.mask : nil }
            if dt < 0 || dt > 0.5 || previous.viewport != camera.viewport ||
                previous.imageToDisplay != camera.imageToDisplay { reset() }
        }

        let (a, b) = projection(camera), inverse = a.inverse
        func relative(_ other: CameraSnapshot) -> (simd_float3x3, SIMD3<Float>) {
            let (c, d) = projection(other)
            let turn = c * inverse
            return (turn, d - turn * b)
        }
        var params = Parameters()
        params.limit = limit
        // Skip the part of the sensor image that the screen crops away, apart from a small margin.
        let corners = [SIMD3<Float>(0, 0, 1), SIMD3(1, 0, 1), SIMD3(0, 1, 1), SIMD3(1, 1, 1)].map { camera.displayToImage * $0 }
        let xs = corners.map(\.x), ys = corners.map(\.y)
        params.crop = [xs.min()! - 0.06, ys.min()! - 0.06, xs.max()! + 0.06, ys.max()! + 0.06]
        params.hasPeople = people == nil ? 0 : 1
        if let previous {
            (params.toPrevious, params.previousShift) = relative(previous)
            params.elapsed = Float(camera.timestamp - previous.timestamp)
            params.hasPrevious = 1
        }
        // Compare with an older view, for enough sideways movement to tell near from far. A newer one
        // covers what has entered the picture since, which the older view cannot judge.
        var replace = recent == nil, retire = false
        if let recent {
            let older = reference ?? recent
            (params.toReference, params.referenceShift) = relative(older)
            (params.toRecent, params.recentShift) = relative(recent)
            params.hasReference = 1
            func left(_ view: CameraSnapshot, _ share: Float) -> Bool {
                let eye = camera.view.inverse.columns.3 - view.view.inverse.columns.3
                let center = relative(view).0 * SIMD3<Float>(0.5, 0.5, 1)
                return center.z <= 0 || abs(center.x / center.z - 0.5) > 0.2 * share ||
                    abs(center.y / center.z - 0.5) > 0.2 * share || simd_length(eye) > 0.03 * share ||
                    camera.timestamp - view.timestamp > 2 * Double(share)
            }
            // Take turns, so that one blurred or misplaced view cannot hold back the proof.
            params.older = UInt32(reference == nil ? grid.newer : grid.older)
            params.newer = UInt32(grid.newer)
            odd.toggle()
            if odd {
                swap(&params.older, &params.newer)
                swap(&params.toReference, &params.toRecent)
                swap(&params.referenceShift, &params.recentShift)
            }
            replace = left(recent, 0.5)
            retire = reference == nil ? replace : left(older, 1)
        }

        // One serial encoder runs its passes in order. A separate one for each would only add idle time between them.
        guard let encoder = commands.makeComputeCommandEncoder() else {
            reset()
            return nil
        }
        defer { encoder.endEncoding() }
        // Never capture `grid` in here. Swapping its textures below would then be an access conflict.
        func encode(_ kernel: MTLComputePipelineState, _ textures: [MTLTexture]) {
            let scale = kernel === guide ? 1 : kernel === edge ? 8 : 2
            // The edge search is long but covers few blocks, so spread it over many small groups.
            let tile = kernel === edge ? MTLSize(width: 8, height: 4, depth: 1) : MTLSize(width: 16, height: 16, depth: 1)
            let groups = MTLSize(width: (width / scale + tile.width - 1) / tile.width,
                                 height: (height / scale + tile.height - 1) / tile.height, depth: 1)
            encoder.setComputePipelineState(kernel)
            encoder.setBytes(&params, length: MemoryLayout<Parameters>.stride, index: 0)
            for (index, texture) in textures.enumerated() { encoder.setTexture(texture, index: index) }
            encoder.dispatchThreadgroups(groups, threadsPerThreadgroup: tile)
        }
        encode(guide, [luma, people ?? luma, grid.guide, chroma])
        encode(measure, [grid.guide, grid.views, depth, confidence, grid.history, grid.next])
        if hiding {
            // Spread proven evidence across plain surfaces. The history keeps measurements only,
            // so a filled area cannot grow from frame to frame.
            params.hasPrevious = covered ? 1 : 0
            var source = grid.next
            let steps: [Int32] = [16, 8, 4, 2, 1, 16, 16, 8, 4, 2, 1]
            for (index, step) in steps.enumerated() {
                params.step = step
                params.phase = index == 0 ? 1 : index == 4 ? 2 : index == steps.count - 1 ? 3 : 0
                let last = index == steps.count - 1
                encode(fill, [source, last ? grid.eased : grid.scratch, depth, confidence, grid.guide, grid.next, grid.shown])
                source = grid.scratch
                swap(&grid.scratch, &grid.filled)
            }
            swap(&grid.shown, &grid.eased)
            swap(&grid.mask, &grid.last)
            encode(edge, [grid.shown, luma, grid.guide, grid.edges])
            encode(outline, [grid.shown, grid.edges, grid.next, depth, grid.last, grid.guide, grid.mask])
        }
        swap(&grid.history, &grid.next)
        if replace || retire {
            grid.keep(retiring: retire)
            if retire { reference = recent }
            recent = camera
        }
        covered = hiding
        previous = camera
        self.grid = grid
        return hiding ? grid.mask : nil
    }
}
