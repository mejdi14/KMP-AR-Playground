import SwiftUI

@main
struct iOSApp: App {
    var body: some Scene {
        WindowGroup {
            PlaygroundHome()
        }
    }
}

private struct PlaygroundHome: View {
    private enum Screen { case chooser, catalog, camera, nightSphere }
    @State private var screen = Screen.chooser

    var body: some View {
        switch screen {
        case .chooser:
            FormaChooser(nightSphere: { screen = .nightSphere },
                         catalog: { screen = .catalog },
                         camera: { screen = .camera })
        case .catalog:
            FormaCatalogView { screen = .chooser }
        case .camera:
            FormaViewer { screen = .chooser }
        case .nightSphere:
            ContentView()
                .safeAreaInset(edge: .top, alignment: .leading, spacing: 0) {
                    Button { screen = .chooser } label: {
                        Label("Back", systemImage: "chevron.left")
                            .font(.subheadline.bold())
                            .foregroundStyle(.white)
                            .padding(.horizontal, 14)
                            .frame(minHeight: 44)
                            .background(.black.opacity(0.75), in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Back to demo selection")
                    .padding(.leading, 12)
                }
        }
    }
}
