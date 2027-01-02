import Foundation
import Metal
import simd

enum OcclusionBaseline: String, CaseIterable {
    case standard = "B8 · People + walls"
    case current = "B4 · Previous filter"
    case off = "B0 · Automatic off"
    case depth = "B1 · Depth only"
    case smooth = "B2 · Smoothed depth only"
    case guided = "B3 · Depth + edge guide"
    case noDifference = "B5 · No image differences"
    case noHold = "B6 · No temporal hold"
    case people = "B7 · People matte"
    case camera = "Image differences only"

    var isDirect: Bool { self == .depth || self == .smooth || self == .people }

    // Matches ForegroundParameters.flags. B3 uses the existing luma guide alone.
    var filterFlags: UInt32 {
        switch self {
        case .noDifference: return 1
        case .noHold: return 2
        case .guided: return 1 | 2 | 4
        default: return 0
        }
    }
}

extension simd_float3x3 {
    var array: [Float] { (0..<3).flatMap { i in [self[i].x, self[i].y, self[i].z] } }
}

extension simd_float4x4 {
    var array: [Float] { (0..<4).flatMap { i in [self[i].x, self[i].y, self[i].z, self[i].w] } }
}

/// Owned by the render thread until submit, then exclusively by the file queue.
/// GPU blits snapshot private textures before the next frame reuses them.
final class OcclusionSample: @unchecked Sendable {
    let id: Int
    let detailed: Bool
    var fields: [String: Any]
    private(set) var buffers: [MTLBuffer] = []
    private var planes: [[String: Any]] = []
    private var failed: [String] = []
    private var offset: MTLBuffer?
    private(set) var byteCount = 0

    init(id: Int, timestamp: Double, detailed: Bool) {
        self.id = id
        self.detailed = detailed
        fields = ["event": "frame", "id": id, "cameraTime": timestamp, "sampled": detailed]
    }

    private func reserve(_ name: String, _ width: Int, _ height: Int, _ stride: Int,
                         _ format: String, _ device: MTLDevice) -> MTLBuffer? {
        guard detailed else { return nil }
        let count = height * stride
        guard byteCount + count <= 32 * 1024 * 1024,
              let buffer = device.makeBuffer(length: count, options: .storageModeShared) else {
            failed.append(name)
            return nil
        }
        buffers.append(buffer)
        planes.append(["name": name, "width": width, "height": height, "stride": stride,
                       "format": format, "offset": byteCount])
        byteCount += count
        return buffer
    }

    func reserveStages(width: Int, height: Int, device: MTLDevice) -> MTLBuffer? {
        reserve("stages", width, height, width * 4, "rgba8", device)
    }

    func copyOffset(_ source: MTLBuffer, _ commands: MTLCommandBuffer) {
        guard detailed else { return }
        guard let buffer = commands.device.makeBuffer(length: 4, options: .storageModeShared),
              let blit = commands.makeBlitCommandEncoder() else { failed.append("offset"); return }
        blit.copy(from: source, sourceOffset: 0, to: buffer, destinationOffset: 0, size: 4)
        blit.endEncoding()
        offset = buffer
    }

    func copy(_ name: String, _ texture: MTLTexture, _ commands: MTLCommandBuffer) {
        guard detailed else { return }
        let layout: (String, Int)
        switch texture.pixelFormat {
        case .r8Unorm, .r8Uint: layout = ("r8", 1)
        case .rg8Unorm: layout = ("rg8", 2)
        case .rgba8Unorm: layout = ("rgba8", 4)
        case .r32Float: layout = ("f32", 4)
        case .r16Float: layout = ("f16", 2)
        default: failed.append(name + " format \(texture.pixelFormat.rawValue)"); return
        }
        let stride = texture.width * layout.1
        guard let blit = commands.makeBlitCommandEncoder() else { failed.append(name); return }
        defer { blit.endEncoding() }
        guard let buffer = reserve(name, texture.width, texture.height, stride, layout.0, commands.device) else { return }
        blit.copy(from: texture, sourceSlice: 0, sourceLevel: 0, sourceOrigin: MTLOrigin(),
                  sourceSize: MTLSize(width: texture.width, height: texture.height, depth: 1),
                  to: buffer, destinationOffset: 0, destinationBytesPerRow: stride,
                  destinationBytesPerImage: stride * texture.height)
    }

    func completedFields() -> [String: Any] {
        var result = fields
        result["planes"] = planes
        result["bytes"] = byteCount
        result["copyFailures"] = failed
        if let offset { result["exposureOffset"] = offset.contents().load(as: Float.self) }
        return result
    }
}

/// Each UTF-8 JSON line is followed by exactly "bytes" binary bytes, if present.
/// Separate presentation events are keyed by ID since a submitted drawable may never present.
final class OcclusionTrace: @unchecked Sendable {
    let url: URL
    private let file: FileHandle
    private let queue = DispatchQueue(label: "skyline.occlusion.write", qos: .utility)
    private let pending = DispatchGroup()
    private let slots = DispatchSemaphore(value: 3)
    private var closed = false
    private var error: Error?
    private var saved = 0
    private var bytes = 0
    private var serial = 0
    private var nextSample = -Double.infinity
    private var requested = 0
    private var skipped = 0
    private let burst: Bool

    init(url: URL, burst: Bool, metadata: [String: Any]) throws {
        self.url = url
        self.burst = burst
        try Data().write(to: url, options: .withoutOverwriting)
        file = try FileHandle(forWritingTo: url)
        write(["event": "start", "version": 1, "burst": burst, "metadata": metadata])
        if let error { throw error }
    }

    // All admissions happen on the renderer's main actor. Never wait for disk or the GPU.
    func begin(timestamp: Double, fresh: Bool) -> OcclusionSample {
        serial += 1
        let wants = fresh && requested < 20 && timestamp >= nextSample
        let detailed = wants && slots.wait(timeout: .now()) == .success
        if detailed {
            requested += 1
            nextSample = timestamp + (burst ? 0 : 0.195)
        } else if wants { skipped += 1 }
        let sample = OcclusionSample(id: serial, timestamp: timestamp, detailed: detailed)
        sample.fields["fresh"] = fresh
        sample.fields["backpressure"] = wants && !detailed
        return sample
    }

    func event(_ fields: [String: Any]) {
        queue.async { self.write(fields) }
    }

    func cancel(_ sample: OcclusionSample) {
        if sample.detailed { slots.signal() }
        event(["event": "cancel", "id": sample.id])
    }

    func submit(_ sample: OcclusionSample, _ commands: MTLCommandBuffer) {
        pending.enter()
        commands.addCompletedHandler { [self] completed in
            let status = completed.status
            let start = completed.gpuStartTime, end = completed.gpuEndTime
            queue.async { [self] in
                defer {
                    if sample.detailed { slots.signal() }
                    pending.leave()
                }
                var header = sample.fields
                if status == .completed && bytes + sample.byteCount <= 256 * 1024 * 1024 {
                    header = sample.completedFields()
                    if sample.byteCount > 0 { saved += 1 }
                    bytes += sample.byteCount
                } else {
                    header["omitted"] = status == .completed ? "sizeLimit" : "gpuFailure"
                }
                header["gpuStart"] = start
                header["gpuEnd"] = end
                write(header, buffers: header["bytes"] == nil ? [] : sample.buffers)
            }
        }
    }

    private func write(_ fields: [String: Any], buffers: [MTLBuffer] = []) {
        guard !closed, error == nil else { return }
        do {
            // Preserve the rest of a tracking-loss capture if ARKit supplies a nonfinite pose.
            var header = fields
            if !JSONSerialization.isValidJSONObject(fields) {
                let invalid = fields.keys.filter { !JSONSerialization.isValidJSONObject([fields[$0]!]) }
                for key in invalid { header.removeValue(forKey: key) }
                header["invalidFields"] = invalid.sorted()
            }
            var line = try JSONSerialization.data(withJSONObject: header)
            line.append(10)
            try file.write(contentsOf: line)
            for buffer in buffers {
                try file.write(contentsOf: Data(bytesNoCopy: buffer.contents(), count: buffer.length, deallocator: .none))
            }
        } catch { self.error = error }
    }

    func finish(_ done: @escaping (Result<Int, Error>) -> Void) {
        // Drain committed buffers and allow late presentation callbacks without waiting on dropped drawables.
        pending.notify(queue: queue) { [self] in
            queue.asyncAfter(deadline: .now() + 0.3) { [self] in
                write(["event": "end", "samples": saved, "backpressureSkips": skipped, "frames": serial])
                closed = true
                do { try file.close() } catch { self.error = error }
                if let error { done(.failure(error)) } else { done(.success(saved)) }
            }
        }
    }
}
