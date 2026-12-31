import AVFoundation
import MetalKit
import SharedLogic
import SwiftUI

private extension FormaPhotoMode {
    var guidance: String {
        switch self {
        case .twoCodes: return "Frame both black codes on Phone 1. Move closer if needed."
        case .oneCode: return "Frame either code on Phone 1. One is enough."
        case .screenLock: return "Show both codes on Phone 1 and frame the whole photo."
        }
    }
}

@MainActor
private final class FormaViewerController: NSObject, ObservableObject, MTKViewDelegate {
    struct Product: Equatable {
        let id: String
        let name: String
        let markerCount: Int32
        let canHideCodes: Bool

        var source: String {
            switch markerCount {
            case 0: return "Tracking photo details"
            case 1: return "Tracking one code"
            default: return "Tracking two codes"
            }
        }
    }

    enum Status: Equatable {
        case paused, requesting, starting, live(Product?), table(String)
        case denied, restricted, failed(String), closing

        var isLive: Bool {
            switch self {
            case .live, .table: return true
            default: return false
            }
        }
    }

    @Published private(set) var status = Status.paused
    @Published private(set) var mode = FormaPhotoMode.twoCodes
    @Published private(set) var tableProduct: Product?
    @Published private(set) var scale: Float = 1
    private weak var surface: MTKView?
    private var capture: FormaCapture?
    private var table: FormaTableSession?
    private var renderer: FormaRenderer?
    private let frames = CameraFrameQueue()
    private var generation = 0
    private var active = false
    private var requesting = false
    private var started: Int64 = 0

    func attach(_ view: MTKView) {
        surface = view
        view.isPaused = true
        view.delegate = self
        view.isMultipleTouchEnabled = true
        let tap = UITapGestureRecognizer(target: self, action: #selector(place))
        let drag = UIPanGestureRecognizer(target: self, action: #selector(move))
        drag.maximumNumberOfTouches = 1
        tap.require(toFail: drag)
        view.addGestureRecognizer(tap)
        view.addGestureRecognizer(drag)
        view.addGestureRecognizer(UIPinchGestureRecognizer(target: self, action: #selector(pinch)))
        if active { DispatchQueue.main.async { [weak self] in self?.start() } }
    }

    func resize(to value: Float) {
        guard value.isFinite else { return }
        scale = min(4, max(0.25, value))
    }

    func selectMode(_ next: FormaPhotoMode) {
        guard case .live = status, let capture, next != mode else { return }
        // Cover the last drawable and ignore its GPU completion until a new sample is drawn.
        generation += 1
        status = .starting
        mode = next
        capture.select(next)
        started = FormaCapture.now
    }

    @objc private func pinch(_ gesture: UIPinchGestureRecognizer) {
        guard status.isLive, status != .live(nil) else { return }
        if gesture.state == .ended {
            // Keep the next button step and reset state consistent with the displayed value.
            resize(to: (scale * 100).rounded() / 100)
            return
        }
        guard gesture.state == .began || gesture.state == .changed else { return }
        resize(to: scale * Float(gesture.scale))
        gesture.scale = 1
    }

    @objc private func place(_ gesture: UITapGestureRecognizer) {
        guard case .table = status, gesture.state == .ended else { return }
        table?.tap(at: gesture.location(in: surface))
    }

    @objc private func move(_ gesture: UIPanGestureRecognizer) {
        guard case .table = status else { return }
        table?.pan(gesture)
    }

    func tryElsewhere(_ product: Product) {
        guard case .live(let current?) = status, current.id == product.id, FormaTableSession.isSupported else { return }
        tableProduct = product
        stop(.starting)
        start()
    }

    func backToCatalog() {
        guard tableProduct != nil, status != .closing else { return }
        tableProduct = nil
        stop(.starting)
        start()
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
        generation += 1
        surface?.isPaused = true
        surface?.gestureRecognizers?.forEach { $0.isEnabled = false }
        capture?.stop()
        capture = nil
        table?.stop()
        table = nil
        // Keep the selected mesh and pipelines across the camera handoff and table retries.
        if tableProduct == nil || next == .closing { renderer = nil }
        surface?.releaseDrawables()
        status = next
    }

    func start() {
        guard active, capture == nil, table == nil, let surface else { return }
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
                guard self.active, self.capture == nil, self.table == nil else { return }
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
        if tableProduct != nil {
            guard renderer != nil else {
                status = .failed(FormaCapture.Failure.graphics.message)
                return
            }
            let run = FormaTableSession()
            table = run
            FormaCapture.afterRelease { [weak self, weak run] in
                guard let self, let run, self.table === run, self.active else { return }
                run.start()
                if let failure = run.failure {
                    self.stop(.failed(failure))
                } else {
                    self.beginDrawing()
                }
            }
            return
        }
        let run = FormaCapture(mode: mode)
        capture = run
        run.start(device: device) { [weak self, weak run] result in
            guard let self, let run, self.capture === run else { return }
            switch result {
            case .success(let renderer):
                self.renderer = renderer
                self.started = FormaCapture.now
                self.beginDrawing()
            case .failure(let failure):
                self.stop(.failed(failure.message))
            }
        }
    }

    private func beginDrawing() {
        surface?.gestureRecognizers?.forEach { $0.isEnabled = table != nil || $0 is UIPinchGestureRecognizer }
        surface?.isPaused = false
    }

    private func orientation(of view: MTKView) -> UIInterfaceOrientation? {
        guard let scene = view.window?.windowScene, scene.activationState == .foregroundActive else { return nil }
        if #available(iOS 26, *) {
            return scene.effectiveGeometry.interfaceOrientation
        } else {
            return scene.interfaceOrientation
        }
    }

    func mtkView(_ view: MTKView, drawableSizeWillChange size: CGSize) {}

    func draw(in view: MTKView) {
        guard active, view === surface, let renderer, let orientation = orientation(of: view) else { return }
        if let table, let product = tableProduct {
            let frame = table.frame(orientation: orientation, viewport: view.bounds.size)
            if let failure = table.failure {
                stop(.failed(failure))
                return
            }
            guard let frame else {
                if status.isLive, status != .table(table.guidance) { status = .table(table.guidance) }
                return
            }
            submit {
                guard let commands = try renderer.encodeTable(
                    image: frame.image, orientation: orientation, projection: frame.projection,
                    boardToCamera: frame.boardToCamera, productID: product.id, scale: scale, in: view
                ) else { return nil }
                return (commands, .table(table.guidance))
            }
            return
        }
        guard let capture else { return }
        let rotation: Int32
        switch orientation {
        case .landscapeRight: rotation = 0
        case .portrait: rotation = 90
        case .landscapeLeft: rotation = 180
        case .portraitUpsideDown: rotation = 270
        default: return
        }
        let sample = capture.latest(rotation: rotation)
        let now = FormaCapture.now
        guard now - (sample?.timestamp ?? started) < 3000 else {
            stop(.failed(FormaCapture.Failure.interrupted.message))
            return
        }
        guard let sample else { return }
        // Age the last accepted observation on every display tick, even on a repeated frame.
        let visibility = sample.pose?.visibility(nowMillis: now) ?? 0
        submit {
            guard let (commands, name) = try renderer.encode(
                sample, rotation: rotation, visibility: visibility, scale: scale, in: view
            ) else { return nil }
            // Only offer the product actually drawn, even if a newer sample has already arrived.
            let product: Product?
            if let name, let pose = sample.pose {
                product = Product(id: pose.product.id, name: name, markerCount: pose.markerCount,
                                  canHideCodes: pose.canHideCodes(frameMillis: sample.timestamp, nowMillis: now))
            } else {
                product = nil
            }
            return (commands, .live(product))
        }
    }

    private func submit(_ encode: () throws -> (MTLCommandBuffer, Status)?) {
        frames.submit {
            do {
                guard let (commands, next) = try encode() else { return nil }
                let update: @MainActor @Sendable (Bool) -> Void = { [weak self, generation] failed in
                    guard let self, self.generation == generation else { return }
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
                    .allowsHitTesting(false)
            } else {
                FormaStyle.ink.ignoresSafeArea()
            }
            GeometryReader { proxy in
                VStack(spacing: 8) {
                    HStack {
                        if !typeSize.isAccessibilitySize {
                            if case .live = controller.status {
                                ViewThatFits(in: .horizontal) {
                                    HStack {
                                        FormaWordmark().allowsHitTesting(false)
                                        trackingPicker
                                    }.fixedSize()
                                    trackingPicker
                                }
                            } else {
                                FormaWordmark().allowsHitTesting(false)
                            }
                        }
                        Spacer()
                        action("Close") { controller.close(close) }
                            .layoutPriority(1)
                            .disabled(controller.status == .closing)
                            .accessibilityIdentifier("forma.camera.close")
                    }
                    Spacer(minLength: controller.status.isLive ? proxy.size.height * 0.3 : 0)
                    ViewThatFits(in: .vertical) {
                        panel.fixedSize(horizontal: false, vertical: true)
                        ScrollView { panel }
                    }
                    .multilineTextAlignment(.center)
                    if !controller.status.isLive { Spacer(minLength: 0) }
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
            }
        }
        .foregroundStyle(FormaStyle.paper)
        .preferredColorScheme(.dark)
        .onChange(of: scenePhase, initial: true) { _, phase in controller.setActive(phase == .active) }
        .onDisappear { controller.setActive(false) }
    }

    private var trackingPicker: some View {
        Picker("Photo tracking", selection: Binding(get: { controller.mode }, set: controller.selectMode)) {
            ForEach(FormaPhotoMode.allCases, id: \.self) { mode in
                Text(mode.rawValue).tag(mode)
            }
        }
        .pickerStyle(.menu)
        .labelsHidden()
        .tint(FormaStyle.paper)
        .frame(minHeight: 44)
        .padding(.horizontal, 8)
        .background(FormaStyle.ink.opacity(0.94), in: Capsule())
        .accessibilityHint(controller.mode.guidance)
        .accessibilityIdentifier("forma.camera.mode")
    }

    private var panel: some View {
        VStack(spacing: 10) {
            message
            if controller.tableProduct != nil, !controller.status.isLive, controller.status != .closing {
                action("Back to catalog") { controller.backToCatalog() }
            }
        }
    }

    @ViewBuilder private var message: some View {
        switch controller.status {
        case .paused:
            Text("Camera paused")
        case .requesting:
            Text("Allow camera access to scan the product photo.")
        case .starting, .closing:
            ProgressView().tint(FormaStyle.paper)
        case .live(let product):
            if typeSize.isAccessibilitySize { trackingPicker }
            if let product {
                if controller.mode == .screenLock && product.markerCount == 2 {
                    hint(product.canHideCodes
                         ? "Screen lock ready. Choose No codes on Phone 1."
                         : "Keep both codes visible. Hold steady and reduce glare.")
                }
                if !FormaTableSession.isSupported {
                    hint("Tabletop tracking isn’t available on this device.")
                }
                controls(product)
            } else {
                hint(controller.mode.guidance)
                    .accessibilityIdentifier("forma.camera.tracking")
            }
        case .table(let guidance):
            hint(guidance)
            if let product = controller.tableProduct {
                controls(product)
            }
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

    private func hint(_ text: String) -> some View {
        Text(text)
            .font(.subheadline.weight(.medium))
            .padding(.horizontal, 16).padding(.vertical, 10)
            .background(FormaStyle.ink.opacity(0.92), in: RoundedRectangle(cornerRadius: 20))
            .frame(maxWidth: 520)
            .allowsHitTesting(false)
    }

    private func controls(_ product: FormaViewerController.Product) -> some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 10) {
                selection(product)
                sizeControls
            }.fixedSize()
            VStack(spacing: 8) {
                selection(product)
                sizeControls
            }
        }
    }

    private func selection(_ product: FormaViewerController.Product) -> some View {
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(spacing: 6))
                                                  : AnyLayout(HStackLayout(spacing: 4))
        return layout {
            HStack(spacing: 8) {
                Circle().fill(FormaStyle.red).frame(width: 9, height: 9)
                VStack(alignment: .leading, spacing: 1) {
                    Text(product.name).font(.headline)
                    if controller.tableProduct == nil {
                        Text(product.source).font(.caption.weight(.medium))
                    }
                }
            }
            .padding(.horizontal, 14).padding(.vertical, 6)
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("forma.camera.tracking")
            .allowsHitTesting(false)
            if controller.tableProduct != nil {
                action("Back to catalog") { controller.backToCatalog() }
            } else if FormaTableSession.isSupported {
                action("Try elsewhere") { controller.tryElsewhere(product) }
                    .accessibilityHint("Scan a tabletop to place \(product.name) away from the photo.")
            }
        }
        .padding(4)
        .background(FormaStyle.ink.opacity(0.94), in: RoundedRectangle(cornerRadius: 28))
    }

    private var sizeControls: some View {
        let scale = controller.scale
        let value = scale.formatted(.number.precision(.fractionLength(0...2)))
        return HStack(spacing: 2) {
            sizeButton("minus", "Decrease size", disabled: scale <= 0.25) { controller.resize(to: scale - 0.25) }
            Text("\(value)×")
                .font(.headline.monospacedDigit())
                .lineLimit(1)
                .minimumScaleFactor(0.65)
                .frame(minWidth: 62)
                .accessibilityLabel("Product size")
                .accessibilityValue("\(value) times")
            sizeButton("plus", "Increase size", disabled: scale >= 4) { controller.resize(to: scale + 0.25) }
            Rectangle().fill(FormaStyle.paper.opacity(0.3)).frame(width: 1, height: 22)
            sizeButton("arrow.counterclockwise", "Reset to original size", disabled: scale == 1) {
                controller.resize(to: 1)
            }
        }
        .padding(5)
        .background(FormaStyle.ink.opacity(0.94), in: Capsule())
    }

    private func sizeButton(_ icon: String, _ label: String, disabled: Bool,
                            perform: @escaping () -> Void) -> some View {
        Button(action: perform) {
            Image(systemName: icon)
                .font(.body.bold())
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .frame(width: 44, height: 44)
                .background(FormaStyle.paper.opacity(0.12), in: Circle())
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
        .disabled(disabled)
        .opacity(disabled ? 0.45 : 1)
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
