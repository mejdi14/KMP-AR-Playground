#if DEBUG
import SharedLogic
import SwiftUI

struct SkylinePlacementPreview: View {
    @StateObject private var placement: SkylinePlacement
    private let selection: SpherePlacement

    init(mode: InteractionMode, clean: Bool = false) {
        let parameters = PlacementParameters.companion.DEFAULT
        let origin = WorldPoint.companion.create(xMeters: 0, yMeters: 0, zMeters: 0)!
        let center = WorldPoint.companion.create(xMeters: 0, yMeters: 0, zMeters: -parameters.distanceMeters)!
        let selection = SpherePlacement(origin: origin, center: center, parameters: parameters)
        let model = SkylinePlacement()
        model.updateTracking(.tracking)
        if mode == .adjusting || mode == .locked { model.place(selection) }
        if mode == .locked { model.lock() }
        model.cleanView = clean
        self.selection = selection
        _placement = StateObject(wrappedValue: model)
    }

    var body: some View {
        SkylinePlacementView(placement: placement, placeAtCenter: place) {
            GeometryReader { geometry in
                let width = geometry.size.width
                let height = geometry.size.height
                ZStack {
                    LinearGradient(colors: [
                        Color(red: 0.02, green: 0.05, blue: 0.11),
                        Color(red: 0.13, green: 0.17, blue: 0.26),
                        Color(red: 0.06, green: 0.08, blue: 0.13)
                    ], startPoint: .top, endPoint: .bottom)

                    if let parameters = placement.parameters, !placement.aligning {
                        let pixelsPerMeter = min(width, height) / parameters.distanceMeters
                        let diameter = parameters.diameterMeters * pixelsPerMeter
                        Circle()
                            .fill(RadialGradient(colors: [Color(white: 0.49), Color(white: 0.12)],
                                                 center: .topLeading, startRadius: 0, endRadius: diameter))
                            .frame(width: diameter, height: diameter)
                            .position(x: width * 0.5, y: height * 0.5 - parameters.elevationOffsetMeters * pixelsPerMeter)
                    }

                    Canvas { context, size in
                        for column in 0..<18 {
                            let width = size.width / 18
                            let height = Double((column * 13 + 19) % 38 + 17) * size.height / 220
                            let x = width * Double(column)
                            let y = size.height * 0.69 - height
                            let rect = CGRect(x: x, y: y, width: width - 2, height: size.height - y)
                            context.fill(Path(rect), with: .color(Color(white: Double(column % 3 + 2) * 0.021)))
                            for row in 0..<8 where (row + column * 3) % 5 != 0 {
                                let light = CGRect(x: x + width * 0.34, y: y + Double(row + 1) * 7,
                                                   width: 3, height: 2)
                                context.fill(Path(light), with: .color(Color(red: 0.72, green: 0.52, blue: 0.33)
                                    .opacity(0.26 + Double((column + row) % 3) * 0.18)))
                            }
                        }
                    }
                }
                .clipped()
                .contentShape(Rectangle())
                .onTapGesture(perform: place)
            }
        }
        .preferredColorScheme(.dark)
        .onChange(of: placement.mode) { _, mode in
            if mode == .scanning { placement.updateTracking(.tracking) }
        }
    }

    private func place() {
        if placement.aligning { placement.realign(selection) } else { placement.place(selection) }
    }
}

#Preview("Aim") {
    SkylinePlacementPreview(mode: .aiming)
}

#Preview("Adjust in landscape", traits: .landscapeLeft) {
    SkylinePlacementPreview(mode: .adjusting)
}

#Preview("Clean view") {
    SkylinePlacementPreview(mode: .locked, clean: true)
}

#Preview("Locked with large text") {
    SkylinePlacementPreview(mode: .locked)
        .dynamicTypeSize(.accessibility3)
}
#endif
