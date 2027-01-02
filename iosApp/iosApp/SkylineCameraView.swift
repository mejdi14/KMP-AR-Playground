import MetalKit
import SwiftUI

struct SkylineCameraView: View {
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var renderer = SkylineRenderer()

    private var recalibrate: (() -> Void)? {
        guard renderer.notice.offerRecalibration else { return nil }
        return { renderer.recalibrate() }
    }

    var body: some View {
        ZStack {
            SkylinePlacementView(
                placement: renderer.placement,
                controlsAvailable: scenePhase == .active && renderer.issue == nil,
                lab: renderer.lab,
                trackingGuidance: renderer.notice.reason.guidance,
                recalibrate: recalibrate,
                placeAtCenter: { renderer.placeAtCenter() }
            ) {
                CameraSurface(renderer: renderer)
                    .overlay { if renderer.notice.coverCamera { Color.black } }
            }
            VStack {
                OcclusionBar(lab: renderer.lab, placement: renderer.placement)
                if let diagnostics = renderer.diagnostics {
                    Text(diagnostics)
                        .font(.caption.monospacedDigit())
                        .multilineTextAlignment(.center)
                        .padding(6)
                        .background(.black.opacity(0.8), in: RoundedRectangle(cornerRadius: 8))
                        .allowsHitTesting(false)
                        .accessibilityIdentifier("camera.trackingDiagnostics")
                }
                Spacer()
            }
            if scenePhase != .active {
                Color.clear.background(.black)
            } else if let issue = renderer.issue {
                ContentUnavailableView {
                    Label(issue == .interrupted ? "Camera interrupted" : "Camera unavailable",
                          systemImage: "camera")
                } description: {
                    Text(renderer.notice.reason.guidance ?? "")
                } actions: {
                    if issue == .failed {
                        Button("Recalibrate") { renderer.recalibrate() }
                            .buttonStyle(.borderedProminent)
                            .accessibilityIdentifier("camera.retrySession")
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(.black)
            }
        }
        .preferredColorScheme(.dark)
        .onChange(of: scenePhase, initial: true) { _, phase in
            renderer.setActive(phase == .active)
        }
        .onDisappear { renderer.setActive(false) }
    }
}

private struct CameraSurface: UIViewRepresentable {
    let renderer: SkylineRenderer

    func makeUIView(context: Context) -> MTKView {
        let view = MTKView(frame: .zero, device: MTLCreateSystemDefaultDevice())
        view.isPaused = true
        view.colorPixelFormat = CameraPass.colorFormat
        view.depthStencilPixelFormat = CameraPass.depthFormat
        view.clearDepth = 1
        (view.layer as? CAMetalLayer)?.colorspace = CGColorSpace(name: CGColorSpace.sRGB)
        view.preferredFramesPerSecond = 60
        view.accessibilityIdentifier = "camera.skyline"
        renderer.attach(to: view)
        return view
    }

    func updateUIView(_ uiView: MTKView, context: Context) {}

    static func dismantleUIView(_ uiView: MTKView, coordinator: ()) {
        uiView.isPaused = true
        uiView.delegate = nil
    }
}
