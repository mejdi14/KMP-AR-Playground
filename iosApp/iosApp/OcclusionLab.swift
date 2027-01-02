import SwiftUI
import Metal

@MainActor
final class OcclusionLab: ObservableObject {
    @Published var enabled = false {
        didSet {
            if !enabled {
                stop()
                extra = false
                selection = .standard
                live = ""
            }
        }
    }
    @Published var extra = false
    @Published var selection = OcclusionBaseline.standard
    @Published var available: [OcclusionBaseline] = [.standard, .current, .off]
    @Published var streams = ""
    @Published var live = ""
    @Published var burst = false
    @Published private(set) var trace: OcclusionTrace?
    @Published private(set) var saving = false
    @Published private(set) var status = ""
    @Published private(set) var export: URL?
    var busy: Bool { trace != nil || saving }
    var mode: OcclusionBaseline { enabled ? selection : .standard }
    private var nextUpdate = 0.0

    func update(now: Double, source: String, tracking: String, visibility: Float) {
        guard enabled, now >= nextUpdate else { return }
        nextUpdate = now + 0.2
        live = "\(source) · \(tracking) · fade \(Int(visibility * 100))%"
    }

    func record(automatic: Bool) {
        guard enabled, !busy, export == nil else { return }
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("Skyline-\(UUID().uuidString.prefix(8)).occlusion")
        do {
            let capture = try OcclusionTrace(url: url, burst: burst, metadata: [
                "os": UIDevice.current.systemVersion,
                "gpu": MTLCreateSystemDefaultDevice()?.name ?? "unknown",
                "build": Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "unknown",
                "streams": streams, "mode": (automatic ? mode : .off).rawValue
            ])
            trace = capture
            status = "Recording…"
            DispatchQueue.main.asyncAfter(deadline: .now() + (burst ? 1 : 4)) { [weak self, weak capture] in
                guard let capture, self?.trace === capture else { return }
                self?.stop()
            }
        } catch { status = error.localizedDescription }
    }

    func stop() {
        guard let trace else { return }
        self.trace = nil
        saving = true
        status = "Finishing capture…"
        trace.finish { [weak self] result in
            DispatchQueue.main.async {
                guard let self else { return }
                self.saving = false
                switch result {
                case let .success(count):
                    self.export = trace.url
                    self.status = "\(count) synchronized samples · share before leaving the app"
                case let .failure(error):
                    self.status = "Capture failed. \(error.localizedDescription)"
                    try? FileManager.default.removeItem(at: trace.url)
                }
            }
        }
    }

    func discard() {
        guard let export else { return }
        do {
            try FileManager.default.removeItem(at: export)
            self.export = nil
            status = ""
        } catch { status = error.localizedDescription }
    }
}

struct OcclusionControls: View {
    @ObservedObject var lab: OcclusionLab
    @Binding var automatic: Bool

    var body: some View {
        Toggle("Occlusion diagnostics", isOn: $lab.enabled)
            .accessibilityIdentifier("occlusion.enable")
        if lab.enabled {
            VStack(alignment: .leading, spacing: 10) {
                Toggle("Extra ARKit streams", isOn: $lab.extra)
                    .disabled(lab.busy)
                Text(lab.streams).font(.caption)
                if !automatic {
                    Text("Automatic occlusion is off. Only B0 is active.").font(.caption)
                }
                Picker("Baseline", selection: $lab.selection) {
                    ForEach(lab.available, id: \.self) { Text($0.rawValue).tag($0) }
                }
                .disabled(lab.busy || !automatic)
                .accessibilityIdentifier("occlusion.baseline")
                Toggle("Fast burst", isOn: $lab.burst).disabled(lab.busy)
                Text("Record in the top bar. Saves up to 20 camera images, sensor maps and masks locally (up to 256 MiB of image data). Share any capture you want to keep before deleting it.")
                    .font(.caption)
                if !lab.status.isEmpty { Text(lab.status).font(.caption) }
                if let url = lab.export {
                    HStack {
                        ShareLink(item: url) { Label("Share capture", systemImage: "square.and.arrow.up") }
                        Spacer()
                        Button("Delete", role: .destructive, action: lab.discard)
                    }.buttonStyle(.bordered)
                }
            }
        }
    }
}

struct OcclusionBar: View {
    @ObservedObject var lab: OcclusionLab
    @ObservedObject var placement: SkylinePlacement
    var body: some View {
        if lab.enabled {
            HStack {
                VStack(alignment: .leading) {
                    Text(placement.automaticOcclusion ? lab.mode.rawValue : OcclusionBaseline.off.rawValue).bold()
                    Text(lab.live)
                    if !lab.status.isEmpty { Text(lab.status) }
                }.font(.caption.monospacedDigit())
                if lab.trace != nil {
                    Button("Stop", action: lab.stop).tint(.red)
                } else if let url = lab.export {
                    ShareLink(item: url) { Image(systemName: "square.and.arrow.up") }
                } else {
                    Button(lab.burst ? "Burst 1s" : "Record 4s") {
                        lab.record(automatic: placement.automaticOcclusion)
                    }
                    .disabled(lab.saving || placement.sphere == nil)
                    .accessibilityIdentifier("occlusion.record")
                }
            }
            .buttonStyle(.borderedProminent)
            .padding(8)
            .background(.black.opacity(0.82), in: RoundedRectangle(cornerRadius: 12))
            .padding(.horizontal)
        }
    }
}
