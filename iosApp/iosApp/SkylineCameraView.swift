import SwiftUI

// The authorized camera surface will own the ARKit session and Metal renderer.
struct SkylineCameraView: View {
    var body: some View {
        ContentUnavailableView("Camera access enabled", systemImage: "camera")
    }
}
