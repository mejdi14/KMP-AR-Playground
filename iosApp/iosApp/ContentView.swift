import ARKit
import AVFoundation
import SharedLogic
import SwiftUI
import UIKit

struct ContentView: View {
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase
    @State private var cameraAccess = CameraAccessState.checking

    var body: some View {
        Group {
            if cameraAccess == .authorized {
                SkylineCameraView()
                    .ignoresSafeArea()
            } else {
                GeometryReader { geometry in
                    ScrollView {
                        accessNotice
                            .frame(maxWidth: .infinity, minHeight: geometry.size.height)
                    }
                }
            }
        }
        .onChange(of: scenePhase, initial: true) { _, phase in
            if phase == .active && cameraAccess != .requesting {
                cameraAccess = readCameraAccess()
            }
        }
    }

    @ViewBuilder
    private var accessNotice: some View {
        switch cameraAccess {
        case .checking, .authorized:
            ProgressView("Checking camera access…")
        case .requesting:
            ProgressView("Waiting for camera permission…")
        case .needsPermission, .retryPermission:
            ContentUnavailableView {
                Label("Camera access needed", systemImage: "camera")
            } description: {
                Text("Use your camera to view the skyline and place Night Sphere.")
            } actions: {
                Button(cameraAccess == .retryPermission ? "Try Again" : "Allow Camera", action: requestCameraAccess)
                    .buttonStyle(.borderedProminent)
                    .accessibilityIdentifier("camera.requestAccess")
            }
        case .denied:
            ContentUnavailableView {
                Label("Camera access is off", systemImage: "camera.fill")
            } description: {
                Text("Enable Camera in Settings, then return to Night Sphere.")
            } actions: {
                Button("Open Settings") {
                    if let url = URL(string: UIApplication.openSettingsURLString) {
                        openURL(url)
                    }
                }
                .buttonStyle(.borderedProminent)
                .accessibilityIdentifier("camera.openSettings")
            }
        case .restricted:
            ContentUnavailableView(
                "Camera access is restricted",
                systemImage: "lock",
                description: Text("Check this device’s restrictions to enable camera access.")
            )
        case .unsupported:
            ContentUnavailableView(
                "AR unavailable",
                systemImage: "arkit",
                description: Text("Use an iPhone or iPad that supports ARKit world tracking to view Night Sphere.")
            )
            .accessibilityIdentifier("camera.unsupported")
        }
    }

    private func readCameraAccess(requestCompleted: Bool = false) -> CameraAccessState {
        CameraAccessState(
            supportsWorldTracking: ARWorldTrackingConfiguration.isSupported,
            authorization: AVCaptureDevice.authorizationStatus(for: .video),
            requestCompleted: requestCompleted
        )
    }

    private func requestCameraAccess() {
        guard scenePhase == .active, cameraAccess != .requesting else { return }

        let current = readCameraAccess()
        guard current == .needsPermission else {
            cameraAccess = current
            return
        }

        cameraAccess = .requesting
        Task { @MainActor in
            _ = await AVCaptureDevice.requestAccess(for: .video)
            cameraAccess = readCameraAccess(requestCompleted: true)
        }
    }
}
