import SharedLogic
import SwiftUI

struct SkylinePlacementView<Camera: View>: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @ObservedObject var placement: SkylinePlacement
    @State private var cleanView = false
    @State private var confirmingReset = false
    @State private var editingSlider = false
    @State private var rejectedAdjustment = false

    var controlsAvailable = true
    var trackingGuidance: String?
    var recalibrate: (() -> Void)?
    let placeAtCenter: () -> Void
    @ViewBuilder let camera: () -> Camera

    private let accent = Color(red: 0.62, green: 0.87, blue: 1)
    private let ink = Color(red: 0.04, green: 0.07, blue: 0.12)

    var body: some View {
        ZStack {
            camera()
                .overlay {
                    if controlsAvailable && placement.mode == .aiming {
                        Image(systemName: "plus.viewfinder")
                            .font(.system(size: 46, weight: .light))
                            .foregroundStyle(.white)
                            .shadow(color: .black, radius: 2)
                            .allowsHitTesting(false)
                    }
                }
                .ignoresSafeArea()
                .accessibilityHidden(true)

            if controlsAvailable {
                if cleanView && placement.mode == .locked {
                    showControls
                } else {
                    controls
                }
            }
        }
        .transaction {
            if reduceMotion {
                $0.animation = nil
                $0.disablesAnimations = true
            }
        }
        .onChange(of: placement.mode) { _, mode in
            editingSlider = false
            rejectedAdjustment = false
            if mode != .locked && mode != .recovering { cleanView = false }
        }
        .onChange(of: controlsAvailable) { _, available in
            if !available { confirmingReset = false }
        }
        .onChange(of: recalibrate != nil) { _, _ in confirmingReset = false }
        .confirmationDialog(recalibrate == nil ? "Reset placement?" : "Recalibrate tracking?",
                            isPresented: $confirmingReset, titleVisibility: .visible) {
            Button(recalibrate == nil ? "Reset Placement" : "Recalibrate", role: .destructive) {
                cleanView = false
                if let recalibrate { recalibrate() } else { placement.reset() }
            }
            .accessibilityIdentifier("placement.confirmReset")
            Button("Cancel", role: .cancel) {}
        } message: {
            Text(recalibrate == nil ? "This removes your current placement so you can choose a new landmark."
                 : "This restarts tracking and removes any current placement. Choose your landmark again.")
        }
    }

    private var controls: some View {
        GeometryReader { geometry in
            let wide = geometry.size.width > geometry.size.height * 1.25
            let width = wide ? min(geometry.size.width * 0.45, 366) : 394
            panel(compact: wide && geometry.size.height < 380)
                .frame(maxWidth: width, maxHeight: wide ? .infinity : geometry.size.height * 0.45)
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: wide ? .trailing : .bottom)
                .padding(.horizontal, 16)
                .padding(.vertical, 8)
        }
    }

    private func panel(compact: Bool) -> some View {
        let spacing: CGFloat = compact ? 6 : 12
        return VStack(spacing: spacing) {
            ViewThatFits(in: .vertical) {
                panelContent(spacing: spacing).fixedSize(horizontal: false, vertical: true)
                ScrollView { panelContent(spacing: spacing) }
            }
            if placement.mode == .adjusting {
                pairedActions {
                    primary("Lock", icon: "lock.fill", id: "lock", action: placement.lock)
                        .accessibilityLabel("Lock Placement")
                } secondary: {
                    secondary("Cancel", id: "cancel", action: placement.cancel)
                        .accessibilityHint("Discards your placement edits.")
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, compact ? 10 : 16)
        .background {
            let outline = RoundedRectangle(cornerRadius: 22)
            outline.fill(ink.opacity(0.94))
            outline.strokeBorder(.white.opacity(0.18), lineWidth: 1)
        }
        .environment(\.colorScheme, .dark)
        .foregroundStyle(.white)
        .tint(accent)
    }

    private func panelContent(spacing: CGFloat) -> some View {
        VStack(alignment: .leading, spacing: spacing) {
            switch placement.mode {
            case .aiming:
                heading("Aim at the skyline", icon: "viewfinder")
                guidance("Tap a landmark or place at the center mark.")
                primary("Place at Center", icon: "plus", id: "center", action: placeAtCenter)
            case .adjusting:
                heading("Adjust placement", icon: "slider.horizontal.3")
                ForEach(PlacementAdjustment.allCases) { field in
                    slider(field)
                }
                if rejectedAdjustment && !editingSlider {
                    guidance("Try a greater distance or a smaller diameter.")
                }
            case .locked:
                heading("Placement locked", icon: "lock.fill")
                primary("Clean View", icon: "eye", id: "cleanView") { cleanView = true }
                pairedActions {
                    secondary("Unlock", id: "unlock", action: placement.beginAdjusting)
                        .accessibilityHint("Lets you edit the size, distance and elevation.")
                } secondary: {
                    resetButton
                }
            case .recovering:
                heading("Tracking paused", icon: "viewfinder")
                guidance(trackingGuidance ?? "Hold steady and return to your last view.")
                if recalibrate != nil {
                    recalibrationButton
                } else if placement.parameters != nil {
                    resetButton
                }
            default:
                heading("Finding the skyline", icon: "viewfinder")
                guidance(trackingGuidance ?? "Move your iPhone slowly to start tracking.")
                if recalibrate != nil { recalibrationButton }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var recalibrationButton: some View {
        secondary("Recalibrate", id: "recalibrate") { confirmingReset = true }
            .accessibilityHint("Opens a confirmation to restart tracking and remove the current placement.")
    }

    private var resetButton: some View {
        secondary("Reset", id: "reset") { confirmingReset = true }
            .accessibilityHint("Opens a confirmation to remove this placement.")
    }

    private var showControls: some View {
        Button {
            cleanView = false
        } label: {
            Label("Show Controls", systemImage: "slider.horizontal.3")
                .labelStyle(.iconOnly)
                .font(.body.weight(.semibold))
                .frame(minWidth: 48, minHeight: 48)
                .background(ink.opacity(0.94), in: Circle())
                .overlay { Circle().strokeBorder(.white.opacity(0.2)) }
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .foregroundStyle(accent)
        .accessibilityIdentifier("placement.showControls")
        .padding(16)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
    }

    private func heading(_ title: LocalizedStringKey, icon: String) -> some View {
        Label {
            Text(title)
        } icon: {
            Image(systemName: icon)
                .foregroundStyle(accent)
                .accessibilityHidden(true)
        }
        .font(.headline)
        .accessibilityAddTraits(.isHeader)
    }

    private func guidance(_ message: String) -> some View {
        Text(message)
            .font(.subheadline)
            .foregroundStyle(.white.opacity(0.84))
            .fixedSize(horizontal: false, vertical: true)
            .accessibilityIdentifier("placement.guidance")
    }

    private func primary(_ title: LocalizedStringKey, icon: String, id: String,
                         action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(title, systemImage: icon)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, minHeight: 44)
        }
        .buttonStyle(.borderedProminent)
        .foregroundStyle(ink)
        .accessibilityIdentifier("placement.\(id)")
    }

    private func secondary(_ title: LocalizedStringKey, id: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, minHeight: 44)
        }
        .buttonStyle(.bordered)
        .accessibilityIdentifier("placement.\(id)")
    }

    private func pairedActions<First: View, Second: View>(@ViewBuilder _ first: () -> First,
                                                          @ViewBuilder secondary second: () -> Second) -> some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) {
                first()
                second()
            }
            VStack(spacing: 8) {
                first()
                second()
            }
        }
    }

    private func slider(_ field: PlacementAdjustment) -> some View {
        let value = placement.parameters.map(field.value) ?? field.range.lowerBound
        let measurement = "\(value.formatted(.number.precision(.fractionLength(0)))) m"
        let binding = Binding {
            placement.parameters.map(field.value) ?? value
        } set: { newValue in
            guard let current = placement.parameters, newValue != field.value(in: current),
                  let revised = field.updating(current, to: newValue) else { return }
            rejectedAdjustment = !placement.adjust(revised)
        }
        return VStack(alignment: .leading, spacing: 2) {
            ViewThatFits(in: .horizontal) {
                HStack {
                    Text(field.title)
                    Spacer(minLength: 8)
                    Text(measurement).monospacedDigit()
                }
                VStack(alignment: .leading, spacing: 2) {
                    Text(field.title)
                    Text(measurement).monospacedDigit()
                }
            }
            .font(.subheadline)
            .accessibilityHidden(true)

            Slider(value: binding, in: field.range, step: field.step) {
                Text(field.title)
            } onEditingChanged: { editingSlider = $0 }
            .frame(minHeight: 44)
            .accessibilityValue(Text("\(value, specifier: "%.0f") meters"))
            .accessibilityIdentifier("placement.\(field.rawValue)")
        }
    }
}

enum PlacementAdjustment: String, CaseIterable, Identifiable {
    case diameter, distance, elevation

    var id: String { rawValue }
    var title: LocalizedStringKey {
        switch self {
        case .diameter: "Diameter"
        case .distance: "Distance"
        case .elevation: "Elevation"
        }
    }

    var range: ClosedRange<Double> {
        let limits = PlacementParameters.companion
        switch self {
        case .diameter: return limits.MIN_DIAMETER_METERS...limits.MAX_DIAMETER_METERS
        case .distance: return limits.MIN_DISTANCE_METERS...limits.MAX_DISTANCE_METERS
        case .elevation: return limits.MIN_ELEVATION_OFFSET_METERS...limits.MAX_ELEVATION_OFFSET_METERS
        }
    }

    var step: Double { self == .elevation ? 1 : 5 }

    func value(in parameters: PlacementParameters) -> Double {
        switch self {
        case .diameter: parameters.diameterMeters
        case .distance: parameters.distanceMeters
        case .elevation: parameters.elevationOffsetMeters
        }
    }

    func updating(_ current: PlacementParameters, to value: Double) -> PlacementParameters? {
        PlacementParameters.companion.create(
            distanceMeters: self == .distance ? value : current.distanceMeters,
            diameterMeters: self == .diameter ? value : current.diameterMeters,
            elevationOffsetMeters: self == .elevation ? value : current.elevationOffsetMeters
        )
    }
}
