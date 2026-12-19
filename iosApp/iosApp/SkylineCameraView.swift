import MetalKit
import SwiftUI

struct SkylineCameraView: View {
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var renderer = SkylineRenderer()

    var body: some View {
        ZStack {
            CameraSurface(renderer: renderer)
            if scenePhase != .active {
                Color.black
            } else if let issue = renderer.issue {
                ContentUnavailableView {
                    Label(issue == .interrupted ? "Camera interrupted" : "Camera unavailable",
                          systemImage: "camera")
                } description: {
                    if issue == .interrupted {
                        Text("Waiting for camera access to resume.")
                    } else {
                        Text("Night Sphere couldn’t start the live view.")
                    }
                } actions: {
                    if issue == .failed {
                        Button("Try Again") { renderer.retry() }
                            .buttonStyle(.borderedProminent)
                            .accessibilityIdentifier("camera.retrySession")
                    }
                }
                .background(.black)
                .preferredColorScheme(.dark)
            }
        }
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
