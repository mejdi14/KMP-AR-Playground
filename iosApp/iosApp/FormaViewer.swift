import AVFoundation
import MetalKit
import SharedLogic
import SwiftUI

@MainActor
private final class FormaViewerController: NSObject, ObservableObject, MTKViewDelegate {
    enum Status: Equatable {
        case paused, requesting, starting, live(String?), denied, restricted, failed(String), closing

        var isLive: Bool {
            if case .live = self { return true }
            return false
        }
    }

    @Published private(set) var status = Status.paused
    private weak var surface: MTKView?
    private var capture: FormaCapture?
    private var renderer: FormaRenderer?
    private let frames = CameraFrameQueue()
    private var active = false
    private var requesting = false
    private var started: Int64 = 0

    func attach(_ view: MTKView) {
        surface = view
        view.isPaused = true
        view.delegate = self
        if active { DispatchQueue.main.async { [weak self] in self?.start() } }
    }

    func setActive(_ value: Bool) {
        guard status != .closing else { return }
        active = value
        if value { start() } else { stop(.paused) }
    }

    func close(_ action: @escaping @MainActor () -> Void) {
        guard status != .closing else { return }
        active = false
        stop(.closing)
        FormaCapture.afterRelease(action)
    }

    private func stop(_ next: Status) {
        surface?.isPaused = true
        capture?.stop()
        capture = nil
        renderer = nil
        surface?.releaseDrawables()
        status = next
    }

    func start() {
        guard active, capture == nil, let surface else { return }
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            break
        case .notDetermined:
            status = .requesting
            guard !requesting else { return }
            requesting = true
            Task { @MainActor [weak self] in
                _ = await AVCaptureDevice.requestAccess(for: .video)
                guard let self else { return }
                self.requesting = false
                guard self.active, self.capture == nil else { return }
                if AVCaptureDevice.authorizationStatus(for: .video) == .notDetermined {
                    self.status = .failed("Camera access is needed to scan a product.")
                } else {
                    self.start()
                }
            }
            return
        case .denied:
            status = .denied
            return
        default:
            status = .restricted
            return
        }

        guard let device = surface.device else {
            status = .failed(FormaCapture.Failure.graphics.message)
            return
        }
        status = .starting
        let run = FormaCapture()
        capture = run
        run.start(device: device) { [weak self, weak run] result in
            guard let self, let run, self.capture === run else { return }
            switch result {
            case .success(let renderer):
                self.renderer = renderer
                self.started = FormaCapture.now
                self.surface?.isPaused = false
            case .failure(let failure):
                self.stop(.failed(failure.message))
            }
        }
    }

    private func rotation(of view: MTKView) -> Int32? {
        guard let scene = view.window?.windowScene, scene.activationState == .foregroundActive else { return nil }
        let orientation: UIInterfaceOrientation
        if #available(iOS 26, *) {
            orientation = scene.effectiveGeometry.interfaceOrientation
        } else {
            orientation = scene.interfaceOrientation
        }
        switch orientation {
        case .landscapeRight: return 0
        case .portrait: return 90
        case .landscapeLeft: return 180
        case .portraitUpsideDown: return 270
        default: return nil
        }
    }

    func mtkView(_ view: MTKView, drawableSizeWillChange size: CGSize) {}

    func draw(in view: MTKView) {
        guard active, view === surface, let capture, let renderer, let rotation = rotation(of: view) else { return }
        let sample = capture.latest(rotation: rotation)
        let now = FormaCapture.now
        guard now - (sample?.timestamp ?? started) < 3000 else {
            stop(.failed(FormaCapture.Failure.interrupted.message))
            return
        }
        guard let sample else { return }
        // Keep drawing on display ticks even if capture stalls. Repaint the bare
        // preview as soon as the shared tracker's hold interval expires.
        let pose = sample.rotation == rotation && sample.pose?.isFresh(nowMillis: now) == true ? sample.pose : nil
        frames.submit {
            do {
                guard let commands = try renderer.encode(sample, rotation: rotation, pose: pose, in: view) else {
                    return nil
                }
                let next = Status.live(pose?.product.name)
                let update: @MainActor @Sendable (Bool) -> Void = { [weak self, weak capture] failed in
                    guard let self, let capture, self.capture === capture else { return }
                    if failed {
                        self.stop(.failed(FormaCapture.Failure.graphics.message))
                    } else if self.status != next {
                        self.status = next
                    }
                }
                commands.addCompletedHandler { buffer in
                    let failed = buffer.status == .error
                    DispatchQueue.main.async { update(failed) }
                }
                return commands
            } catch {
                stop(.failed(FormaCapture.Failure.graphics.message))
                return nil
            }
        }
    }
}

private struct FormaCameraSurface: UIViewRepresentable {
    let controller: FormaViewerController

    func makeUIView(context: Context) -> MTKView {
        let view = MTKView(frame: .zero, device: MTLCreateSystemDefaultDevice())
        FormaRenderer.configure(view)
        controller.attach(view)
        return view
    }

    func updateUIView(_ uiView: MTKView, context: Context) {}

    static func dismantleUIView(_ uiView: MTKView, coordinator: ()) {
        uiView.isPaused = true
        uiView.delegate = nil
        uiView.releaseDrawables()
    }
}

struct FormaViewer: View {
    let close: () -> Void
    @StateObject private var controller = FormaViewerController()
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.openURL) private var openURL
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        ZStack {
            FormaCameraSurface(controller: controller)
                .ignoresSafeArea().accessibilityHidden(true)
            if controller.status.isLive {
                LinearGradient(colors: [.black.opacity(0.65), .clear], startPoint: .top, endPoint: .center)
                    .ignoresSafeArea()
            } else {
                FormaStyle.ink.ignoresSafeArea()
            }
            VStack(spacing: 12) {
                HStack {
                    if !typeSize.isAccessibilitySize { FormaWordmark() }
                    Spacer()
                    action("Close") { controller.close(close) }
                        .disabled(controller.status == .closing)
                        .accessibilityIdentifier("forma.camera.close")
                }
                Spacer(minLength: 0)
                ViewThatFits(in: .vertical) {
                    message.fixedSize(horizontal: false, vertical: true)
                    ScrollView { message }
                }
                .frame(maxWidth: 430)
                .multilineTextAlignment(.center)
                if !controller.status.isLive { Spacer(minLength: 0) }
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 12)
        }
        .foregroundStyle(FormaStyle.paper)
        .preferredColorScheme(.dark)
        .onChange(of: scenePhase, initial: true) { _, phase in controller.setActive(phase == .active) }
        .onDisappear { controller.setActive(false) }
    }

    @ViewBuilder private var message: some View {
        switch controller.status {
        case .paused:
            Text("Camera paused")
        case .requesting:
            Text("Allow camera access to scan the product photo.")
        case .starting, .closing:
            ProgressView().tint(FormaStyle.paper)
        case .live(let name):
            HStack(spacing: 10) {
                if let name {
                    Circle().fill(FormaStyle.red).frame(width: 10, height: 10)
                    Text(name).font(.headline)
                } else {
                    Text("Frame both black squares on Phone 1. Move closer if needed.")
                }
            }
            .padding(.horizontal, 18).padding(.vertical, 14)
            .background(FormaStyle.ink.opacity(0.92), in: RoundedRectangle(cornerRadius: 24))
            .accessibilityIdentifier("forma.camera.tracking")
        case .denied:
            VStack(spacing: 16) {
                Text("Camera access is off").font(.title2.bold())
                Text("Enable Camera in Settings, then return to scan the photo on Phone 1.")
                action("Open Settings") {
                    if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                }
            }
        case .restricted:
            Text("Camera access is restricted. Check this device’s restrictions to use the AR camera.")
        case .failed(let reason):
            VStack(spacing: 16) {
                Text(reason)
                action("Try again") { controller.start() }
            }
        }
    }

    private func action(_ title: String, perform: @escaping () -> Void) -> some View {
        Button(action: perform) {
            Text(title).font(.headline)
                .padding(.horizontal, 20).padding(.vertical, 10)
                .frame(minHeight: 46)
                .foregroundStyle(FormaStyle.ink)
                .background(FormaStyle.paper, in: Capsule())
        }
        .buttonStyle(.plain)
    }
}
