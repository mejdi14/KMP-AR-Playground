import Accessibility
import SharedLogic
import SwiftUI

struct SkylinePlacementView<Camera: View>: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @ObservedObject var placement: SkylinePlacement
    @State private var choosingStyle = false
    @State private var confirmingReset = false
    @State private var editingSlider = false
    @State private var draftDepth: Double?
    @State private var rejectedAdjustment = false
    @State private var presetConfirmation: PresetConfirmation?

    private enum PresetConfirmation { case replace, delete }

    var controlsAvailable = true
    var lab: OcclusionLab?
    var trackingGuidance: String?
    var recalibrate: (() -> Void)?
    let placeAtCenter: () -> Void
    @ViewBuilder let camera: () -> Camera

    private let accent = Color(red: 0.62, green: 0.87, blue: 1)
    private let ink = Color(red: 0.04, green: 0.07, blue: 0.12)

    /// A short tracking loss stays in the clean view. The panel returns once recalibration is the way out.
    private var clean: Bool {
        placement.cleanView && (placement.mode == .locked || placement.mode == .recovering && recalibrate == nil)
    }

    var body: some View {
        ZStack {
            camera()
                .overlay {
                    if controlsAvailable && placement.acceptingMarks && placement.scanPhase == nil {
                        Image(systemName: "plus.viewfinder")
                            .font(.system(size: 46, weight: .light))
                            .foregroundStyle(.white)
                            .shadow(color: .black, radius: 2)
                            .allowsHitTesting(false)
                    }
                }
                .ignoresSafeArea()
                .allowsHitTesting(!choosingStyle)
                .accessibilityHidden(true)

            if controlsAvailable {
                if choosingStyle {
                    stylePicker
                } else if clean {
                    cleanControls
                } else if let phase = placement.scanPhase, placement.tracking == .tracking {
                    scanControls(phase)
                } else {
                    controls
                }
            }
        }
        .onChange(of: reduceMotion, initial: true) { _, value in
            placement.setSystemReducedMotion(value)
        }
        .transaction {
            if reduceMotion || placement.settings.reducedMotion {
                $0.animation = nil
                $0.disablesAnimations = true
            }
        }
        .onChange(of: placement.mode) { _, mode in
            editingSlider = false
            rejectedAdjustment = false
            presetConfirmation = nil
        }
        .onChange(of: placement.cleanView) { _, clean in
            if !clean { choosingStyle = false }
        }
        .onChange(of: placement.scanReport.status) { _, status in
            // Nothing on screen says it during the sphere's reveal.
            if placement.cleanView, placement.scanPhase == .revealing {
                AccessibilityNotification.Announcement(status).post()
            }
        }
        .onChange(of: controlsAvailable) { _, available in
            if !available {
                choosingStyle = false
                confirmingReset = false
                presetConfirmation = nil
                placement.setAligning(false)
                if placement.spill.editing != nil { placement.editLighting(nil) }
                if placement.roof.editing { placement.editRoof(false) }
            }
        }
        .onChange(of: placement.roof.editing) { _, _ in draftDepth = nil }
        .onChange(of: recalibrate != nil) { _, _ in confirmingReset = false }
        .confirmationDialog(recalibrate == nil ? "Reset all models?" : "Recalibrate tracking?",
                            isPresented: $confirmingReset, titleVisibility: .visible) {
            Button(recalibrate == nil ? "Reset All" : "Recalibrate", role: .destructive) {
                if let recalibrate { recalibrate() } else { placement.reset() }
            }
            .accessibilityIdentifier("placement.confirmReset")
            Button("Cancel", role: .cancel) {}
        } message: {
            Text(recalibrate == nil ? "This removes all models so you can choose a new landmark."
                 : "This restarts tracking and removes any current placement. Choose your landmark again.")
        }
        .alert(presetConfirmation == .replace ? "Replace saved preset?" : "Delete saved preset?",
               isPresented: Binding(get: { presetConfirmation != nil }, set: { if !$0 { presetConfirmation = nil } })) {
            if presetConfirmation == .replace {
                Button("Replace", role: .destructive, action: placement.savePreset)
                    .accessibilityIdentifier("placement.preset.confirmReplace")
            } else {
                Button("Delete", role: .destructive, action: placement.deletePreset)
                    .accessibilityIdentifier("placement.preset.confirmDelete")
            }
            Button("Cancel", role: .cancel) {}
        }
    }

    private func scanControls(_ phase: BlueprintPhase) -> some View {
        ScanControls(phase: phase, report: placement.scanReport, missedGround: placement.missedGround,
                     canRestore: placement.presetStatus == .available, recording: placement.recording,
                     correctFloor: placement.correctFloor, placeHere: { placement.takeOffer(seconds: CACurrentMediaTime()) },
                     placeAtCenter: placeAtCenter, rescan: placement.rescan, skip: placement.manual,
                     restore: placement.beginRestoringPreset) { modelPicker }
    }

    @ViewBuilder private var modelPicker: some View {
        VStack(alignment: .leading, spacing: 4) {
            if placement.mode == .adjusting || placement.addingModel {
                Text(placement.model.title).font(.subheadline.bold())
            } else {
                Picker("Model", selection: $placement.model) {
                    ForEach(SkylineModel.allCases, id: \.self) { model in
                        let missing = placement.mode == .locked && placement.instances[model] == nil
                        Text(missing ? "Add \(model.title)" : model.title).tag(model)
                    }
                }
                .pickerStyle(.segmented)
                .accessibilityIdentifier("placement.model")
            }
            if placement.model == .unit01 {
                Picker("Pose", selection: $placement.pose) {
                    ForEach(FigurePose.allCases, id: \.self) { pose in
                        Text(pose.rawValue.capitalized).tag(pose)
                    }
                }
                .pickerStyle(.segmented)
                .accessibilityIdentifier("placement.pose")
            }
            if placement.model == .unit01 || placement.instances[.unit01] != nil, let credit = SkylineModel.unit01.credit {
                Text(credit).font(.caption2).foregroundStyle(.white.opacity(0.84))
            }
            ForEach(SkylineModel.allCases.filter { placement.failedModels.contains($0) }, id: \.self) { failed in
                HStack {
                    Text("Couldn’t load \(failed.title).").font(.caption)
                    Button("Retry") {
                        placement.retryModel(failed)
                        if placement.instances[failed] == nil { placement.model = failed }
                    }
                    .disabled(placement.instances[failed] == nil && (placement.mode == .adjusting || placement.addingModel))
                }
            }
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
            if placement.roof.editing {
                primary("Done", icon: "checkmark", id: "roof.done") { placement.editRoof(false) }
            } else if placement.spill.editing != nil {
                primary("Done", icon: "checkmark", id: "lighting.done") { placement.editLighting(nil) }
            } else if placement.mode == .adjusting {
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
            if placement.aligning {
                alignmentControls
            } else {
                modeControls
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    @ViewBuilder private var modeControls: some View {
        switch placement.mode {
        case .aiming:
            heading("Aim at the ground", icon: "viewfinder")
            guidance(placement.missedGround ? "There’s no ground there. Tap lower, on the ground or floor."
                     : "Tap the ground where it should stand, or place at the center mark.")
            modelPicker
            primary("Place at Center", icon: "plus", id: "center", action: placeAtCenter)
            if placement.addingModel {
                secondary("Cancel", id: "cancel", action: placement.cancel)
                    .accessibilityHint("Returns to the previously locked model.")
            } else {
                Button("Scan the Buildings", action: placement.rescan)
                    .accessibilityIdentifier("placement.scan")
                if placement.hasPresetStore { scanRecording }
                presetActions
            }
        case .adjusting:
            heading("Adjust placement", icon: "slider.horizontal.3")
            guidance("Drag to move along the ground. Twist with two fingers to turn.")
            modelPicker
            turnSlider
            // Drag to move it over a measured floor. Changing only the distance would lift it off.
            ForEach(placement.nearby ? [PlacementAdjustment.diameter] : PlacementAdjustment.allCases) { field in
                slider(field)
            }
            realSize
            if rejectedAdjustment && !editingSlider {
                guidance("Try a greater distance or a smaller model.")
            }
        case .locked:
            if placement.roof.editing {
                roofEditor
            } else if let surface = placement.spill.editing {
                lighting(surface)
            } else {
                lockedActions
            }
        case .recovering:
            heading("Tracking paused", icon: "viewfinder")
            guidance(trackingGuidance ?? "Hold steady and return to your last view.")
            if placement.addingModel {
                secondary("Cancel", id: "cancel", action: placement.cancel)
            }
            if recalibrate != nil {
                recalibrationButton
            } else if !placement.instances.isEmpty {
                resetButton
            }
        default:
            heading("Finding the skyline", icon: "viewfinder")
            guidance(trackingGuidance ?? "Move your iPhone slowly to start tracking.")
            if recalibrate != nil { recalibrationButton }
        }
    }

    private var scanRecording: some View {
        VStack(alignment: .leading, spacing: 4) {
            Toggle("Record scans", isOn: $placement.recordScans)
                .accessibilityIdentifier("placement.recordScans")
            Text(placement.recordingProblem ?? "Recordings keep camera images on this iPhone. Only the newest five stay.")
                .font(.caption).foregroundStyle(.white.opacity(0.84))
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private var alignmentControls: some View {
        Group {
            heading(placement.restoringPreset ? "Restore saved preset" : "Align landmark", icon: "scope")
            guidance(placement.alignmentFailed ? "That direction can’t be aligned. Try a point near the horizon." :
                     placement.restoringPreset ? "Return to the spot where you placed the model. Tap the original landmark to restore and lock." :
                     "Tap the original skyline landmark. The building in front and lighting will move with it.")
            primary("Use Center", icon: "scope", id: "align.center", action: placeAtCenter)
            secondary("Cancel", id: "align.cancel") { placement.setAligning(false) }
        }
    }

    @ViewBuilder private var lockedActions: some View {
        heading("Placement locked", icon: "lock.fill")
        modelPicker
        primary("Clean View", icon: "eye", id: "cleanView") { placement.cleanView = true }
        playback
        pairedActions {
            secondary("Unlock", id: "unlock", action: placement.beginAdjusting)
                .accessibilityHint("Lets you move, turn and resize it.")
        } secondary: {
            resetButton
        }
        if placement.instances.count > 1 {
            Button("Remove \(placement.model.title)", role: .destructive, action: placement.removeSelectedModel)
                .accessibilityIdentifier("placement.remove")
        }
        pairedActions {
            secondary("Building in Front", id: "roof") { placement.editRoof(true) }
        } secondary: {
            if placement.model == .sphere {
                secondary("Lighting", id: "lighting") { placement.editLighting(.facade) }
            }
        }
        if placement.occlusionAvailable {
            Toggle("Automatic occlusion", isOn: $placement.automaticOcclusion)
                .accessibilityIdentifier("placement.occlusion")
                .accessibilityHint("Turn off if reflections or glass hide the model.")
        }
        if let lab {
            OcclusionControls(lab: lab, automatic: $placement.automaticOcclusion)
        }
        if placement.instances.count == 1 {
            secondary("Realign Landmark", id: "align") { placement.setAligning(true) }
                .accessibilityHint("Turns off automatic correction so you can tap your original landmark again.")
            presetActions
        }
        Toggle("Landmark correction · Beta", isOn: Binding(
            get: { placement.correctionEnabled }, set: placement.setCorrection))
            .accessibilityIdentifier("placement.correction")
        if placement.correctionEnabled {
            guidance("Frame distant buildings with reflections blocked. Keep the phone near the starting spot.")
            Text(placement.landmarkStatus).font(.caption.monospacedDigit())
        }
    }

    @ViewBuilder private var playback: some View {
        Picker("Graphics", selection: $placement.graphics) {
            ForEach(SkylinePlacement.Graphics.allCases, id: \.self) { quality in
                Text(quality.rawValue.capitalized).tag(quality)
            }
        }
        .pickerStyle(.menu)
        .accessibilityIdentifier("placement.playback.graphics")
        // Only the sphere is a display.
        if placement.model == .sphere { display }
    }

    @ViewBuilder private var display: some View {
        Picker("Display", selection: Binding(get: { placement.style }, set: placement.setStyle)) {
            ForEach(NightSphereStyle.entries, id: \.self) { style in
                Text(style.menuLabel).tag(style)
            }
        }
        .pickerStyle(.menu)
        .accessibilityIdentifier("placement.playback.style")
        pairedActions {
            secondary(placement.playbackPaused ? "Resume" : "Pause", id: "playback.toggle",
                      action: placement.togglePlayback)
        } secondary: {
            secondary("Restart", id: "playback.restart", action: placement.restartPlayback)
        }
        Toggle("Reduce Motion", isOn: Binding(
            get: { reduceMotion || placement.settings.reducedMotion }, set: placement.setReducedMotion))
            .disabled(reduceMotion)
            .accessibilityIdentifier("placement.playback.reduceMotion")
        if reduceMotion { guidance("Reduce Motion is on in iPhone settings.") }
    }

    @ViewBuilder private var presetActions: some View {
        if placement.hasPresetStore && (placement.mode == .locked || placement.presetStatus != .empty) {
            Menu {
                if placement.mode == .locked {
                    Button("Save Preset") {
                        if placement.presetStatus == .empty { placement.savePreset() }
                        else { presetConfirmation = .replace }
                    }
                    .accessibilityIdentifier("placement.preset.save")
                }
                if placement.presetStatus == .available {
                    Button("Restore Preset", action: placement.beginRestoringPreset)
                        .accessibilityIdentifier("placement.preset.restore")
                }
                if placement.presetStatus != .empty {
                    Button("Delete Preset", role: .destructive) { presetConfirmation = .delete }
                        .accessibilityIdentifier("placement.preset.delete")
                }
            } label: {
                Label("Local Preset", systemImage: "bookmark")
                    .frame(minHeight: 44)
            }
            .menuStyle(.borderlessButton)
            .accessibilityIdentifier("placement.preset")
        }
        if let message = placement.presetMessage {
            Text(message).font(.caption).accessibilityIdentifier("placement.preset.status")
        } else if placement.presetStatus == .unreadable {
            Text("This preset can’t be read. You can delete it.").font(.caption)
                .accessibilityIdentifier("placement.preset.status")
        }
    }

    @ViewBuilder private var roofEditor: some View {
        let line = placement.roofline
        let limits = Roofline.companion
        let selected = placement.roof.selected
        let full = line.count >= limits.MAX_POINTS
        heading("Building in front", icon: "building.2")
        guidance(selected >= 0 ? "Tap to move the highlighted point."
                 : full ? "Point limit reached. Choose a point to move or remove."
                 : "Tap along the top of a building in front. Two points hide the model below the line.")
        if line.count > 0 {
            Picker("Edit", selection: Binding(get: { selected }, set: placement.selectCorner)) {
                Text("Add point").tag(Int32(-1))
                ForEach(0..<line.count, id: \.self) { i in
                    Text("Point \(i + 1)").tag(i)
                }
            }
            .pickerStyle(.menu)
            .accessibilityIdentifier("placement.roof.point")
        }
        secondary("Mark at Center", id: "roof.mark", action: placeAtCenter)
            .disabled(full && selected < 0)
        if selected >= 0 {
            secondary("Remove Point", id: "roof.remove") { placement.updateRoof(line.removing(index: selected)) }
        }
        let depth = draftDepth ?? line.depthMeters
        Text("Distance · \(Int(depth)) m").font(.subheadline.monospacedDigit()).accessibilityHidden(true)
        Slider(value: Binding(get: { log2(depth) }, set: { value in
            let meters = exp2(value).rounded()
            if draftDepth != nil { draftDepth = meters }
            else { placement.updateRoof(line.adjusted(depthMeters: meters)) }
        }), in: log2(limits.MIN_DEPTH)...log2(limits.MAX_DEPTH)) {
            Text("Building distance")
        } onEditingChanged: { editing in
            if editing {
                draftDepth = line.depthMeters
            } else if let value = draftDepth {
                placement.updateRoof(placement.roofline.adjusted(depthMeters: value))
                draftDepth = nil
            }
        }
        .frame(minHeight: 44)
        .accessibilityValue(Text("\(Int(depth)) meters"))
        .accessibilityIdentifier("placement.roof.depth")
        pairedActions {
            secondary("Undo", id: "roof.undo", action: placement.undoRoof).disabled(!placement.canUndoRoofline)
        } secondary: {
            secondary("Clear Outline", id: "roof.clear") { placement.updateRoof(line.cleared()) }
                .disabled(line.count == 0)
        }
    }

    @ViewBuilder private func lighting(_ surface: SpillSurface) -> some View {
        heading("Local lighting", icon: "lightbulb")
        VStack(alignment: .leading, spacing: 4) {
            Text("Pavement finish").font(.subheadline).accessibilityHidden(true)
            Picker("Pavement finish", selection: $placement.pavementFinish) {
                Text("Dry").tag(PavementFinish.dry)
                Text("Damp").tag(PavementFinish.damp)
                Text("Wet").tag(PavementFinish.wet)
            }
            .pickerStyle(.segmented)
            .accessibilityIdentifier("placement.lighting.finish")
        }
        Toggle("Glass façades", isOn: $placement.glassFacades)
            .accessibilityIdentifier("placement.lighting.glass")
        guidance("At night, damp and wet ground reflect the show. Glass adds reflections to scanned or marked walls.")
        heading("Limit coverage", icon: "scope")
        Picker("Surface", selection: Binding(get: { surface }, set: { placement.editLighting($0) })) {
            Text("Façade").tag(SpillSurface.facade)
            Text("Pavement").tag(SpillSurface.pavement)
        }
        .pickerStyle(.segmented)
        .accessibilityIdentifier("placement.lighting.surface")
        if placement.selectedRegion != nil {
            guidance("Light and reflections stay inside the marked area. Tap to move it or clear it for automatic coverage.")
        } else if surface == .pavement {
            guidance("The ground lights up automatically at night. Tap to limit the light to one area.")
        } else if placement.spill.hasSurveyedWalls {
            guidance("Scanned walls light up automatically at night. Tap to light just one façade.")
        } else {
            guidance("The ground lights up at night. No walls were measured. Tap a façade to light it.")
        }
        secondary("Mark at Center", id: "lighting.mark", action: placeAtCenter)
        if let region = placement.selectedRegion {
            let limits = SpillRegion.companion
            let angles = limits.MIN_DEGREES...limits.MAX_DEGREES
            let depths = PlacementParameters.companion
            lightingSlider("Width", "width", region.widthDegrees, angles, 0.5, "°") { width in
                resize(width: width)
            }
            lightingSlider("Height", "height", region.heightDegrees, angles, 0.5, "°") { height in
                resize(height: height)
            }
            lightingSlider("Distance", "distance", region.distanceMeters,
                           depths.MIN_DISTANCE_METERS...depths.MAX_DISTANCE_METERS, 5, " m") { depth in
                resize(depth: depth)
            }
            secondary("Clear Area", id: "lighting.clear") { placement.updateRegion(nil) }
        }
        lightingSlider("Spill", "spill", placement.settings.spillStrength * 100, 0...100, 1, "%") { value in
            placement.setStrengths(spill: value / 100, bloom: placement.settings.bloomStrength)
        }
        lightingSlider("Bloom", "bloom", placement.settings.bloomStrength * 100, 0...100, 1, "%") { value in
            placement.setStrengths(spill: placement.settings.spillStrength, bloom: value / 100)
        }
    }

    private func resize(width: Double? = nil, height: Double? = nil, depth: Double? = nil) {
        guard let region = placement.selectedRegion, let revised = region.adjusted(
            distanceMeters: depth ?? region.distanceMeters, widthDegrees: width ?? region.widthDegrees,
            heightDegrees: height ?? region.heightDegrees
        ) else { return }
        placement.updateRegion(revised)
    }

    private func lightingSlider(_ label: String, _ id: String, _ value: Double,
                                _ range: ClosedRange<Double>, _ step: Double, _ unit: String,
                                update: @escaping (Double) -> Void) -> some View {
        let amount = value.formatted(.number.precision(.fractionLength(0...1))) + unit
        return VStack(alignment: .leading, spacing: 2) {
            Text("\(label) · \(amount)").font(.subheadline.monospacedDigit()).accessibilityHidden(true)
            Slider(value: Binding(get: { value }, set: update), in: range, step: step) { Text(label) }
                .frame(minHeight: 44)
                .accessibilityValue(amount)
                .accessibilityIdentifier("placement.lighting.\(id)")
        }
    }

    private var recalibrationButton: some View {
        secondary("Recalibrate", id: "recalibrate") { confirmingReset = true }
            .accessibilityHint("Opens a confirmation to restart tracking and remove the current placement.")
    }

    private var resetButton: some View {
        secondary(placement.instances.count > 1 ? "Reset All" : "Reset", id: "reset") { confirmingReset = true }
            .accessibilityHint("Opens a confirmation to remove this placement.")
    }

    private var cleanControls: some View {
        ZStack {
            // Nothing may cover the reveal.
            if placement.scanPhase == nil {
                Color.clear
                    .contentShape(Rectangle())
                    .onLongPressGesture(minimumDuration: 0.6) { placement.cleanView = false }
                    .ignoresSafeArea()
                    .accessibilityHidden(true)
                if placement.mode == .recovering {
                    trackingHint.transition(.opacity)
                } else if placement.instances[.sphere] == nil {
                    showControls
                } else {
                    changeButton.transition(.opacity)
                }
            }
        }
        .animation(.easeOut(duration: 0.3), value: placement.scanPhase == nil)
        .animation(.easeOut(duration: 0.2), value: placement.mode == .recovering)
    }

    private var changeButton: some View {
        Button("Change") {
            withAnimation(.easeOut(duration: 0.3)) { choosingStyle = true }
        }
        .buttonStyle(PillButtonStyle())
        .dynamicTypeSize(...DynamicTypeSize.accessibility2)
        .accessibilityHint("Opens the list of animations.")
        .accessibilityAction(named: "Show Controls") { placement.cleanView = false }
        .accessibilityIdentifier("placement.change")
        .padding(.trailing, 16)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .trailing)
    }

    private var trackingHint: some View {
        Text(trackingGuidance ?? "Hold steady and return to your last view.")
            .font(.subheadline)
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 16).padding(.vertical, 8)
            .background(ink.opacity(0.72), in: RoundedRectangle(cornerRadius: 20))
            .foregroundStyle(.white)
            .allowsHitTesting(false)
            .accessibilityIdentifier("placement.guidance")
            .padding(16)
            .frame(maxWidth: 420, maxHeight: .infinity, alignment: .bottom)
    }

    private var stylePicker: some View {
        LiveStylePicker(current: placement.style,
                        reducedMotion: reduceMotion || placement.settings.reducedMotion,
                        choose: { style in
                            placement.setStyle(style)
                            closeStylePicker()
                        }, close: closeStylePicker)
            // It never shrinks below the screen, so the edges stay covered while it fades.
            .transition(.scale(scale: 1.04).combined(with: .opacity))
            .zIndex(1)
    }

    private func closeStylePicker() {
        withAnimation(.easeOut(duration: 0.25)) { choosingStyle = false }
    }

    /// Without a sphere there is no Change button, so the way back stays on screen.
    private var showControls: some View {
        Button {
            placement.cleanView = false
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

    private var turnSlider: some View {
        let degrees = placement.turn.rounded()
        return VStack(alignment: .leading, spacing: 2) {
            HStack {
                Text("Turn")
                Spacer(minLength: 8)
                Text("\(degrees, specifier: "%.0f")°").monospacedDigit()
            }
            .font(.subheadline)
            .accessibilityHidden(true)
            Slider(value: Binding(get: { placement.turn }, set: placement.setTurn), in: -180...180) { Text("Turn") }
                .frame(minHeight: 44)
                .accessibilityValue(Text("\(degrees, specifier: "%.0f") degrees"))
                .accessibilityIdentifier("placement.turn")
        }
    }

    @ViewBuilder private var realSize: some View {
        let size = placement.realSize
        let text = size.formatted(.number.precision(.fractionLength(size < 10 ? 2 : 0)))
        if let current = placement.parameters, abs(current.diameterMeters - size) > 0.005 * size {
            if let real = placement.parametersAtRealSize {
                secondary("Real Size · \(text) m", id: "realSize") { rejectedAdjustment = !placement.adjust(real) }
            } else {
                guidance("Real size is \(text) m. That doesn’t fit this close to you.")
            }
        }
    }

    private func slider(_ field: PlacementAdjustment) -> some View {
        let small = placement.nearby || (field == .diameter && placement.model == .shinji)
        let range = field.range(nearby: placement.nearby, model: placement.model)
        let value = placement.parameters.map(field.value) ?? range.lowerBound
        let title = field == .diameter && placement.model != .sphere ? "Height" : field.title
        let measurement = "\(value.formatted(.number.precision(.fractionLength(small ? 2 : 0)))) m"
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
                    Text(title)
                    Spacer(minLength: 8)
                    Text(measurement).monospacedDigit()
                }
                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                    Text(measurement).monospacedDigit()
                }
            }
            .font(.subheadline)
            .accessibilityHidden(true)

            Slider(value: binding, in: range, step: small ? 0.01 : field.step) {
                Text(title)
            } onEditingChanged: { editingSlider = $0 }
            .frame(minHeight: 44)
            .accessibilityValue(Text(measurement))
            .accessibilityIdentifier("placement.\(field.rawValue)")
        }
    }
}

enum PlacementAdjustment: String, CaseIterable, Identifiable {
    case diameter, distance

    var id: String { rawValue }
    var title: LocalizedStringKey {
        switch self {
        case .diameter: "Diameter"
        case .distance: "Distance"
        }
    }

    func range(nearby: Bool, model: SkylineModel) -> ClosedRange<Double> {
        let limits = PlacementParameters.companion
        if nearby && self == .diameter { return limits.NEARBY_MIN_DIAMETER_METERS...3 }
        switch self {
        case .diameter where model == .shinji: return 0.5...10
        case .diameter: return limits.MIN_DIAMETER_METERS...limits.MAX_DIAMETER_METERS
        case .distance: return limits.MIN_DISTANCE_METERS...limits.MAX_DISTANCE_METERS
        }
    }

    var step: Double { self == .diameter ? 1 : 5 }

    func value(in parameters: PlacementParameters) -> Double {
        switch self {
        case .diameter: parameters.diameterMeters
        case .distance: parameters.distanceMeters
        }
    }

    func updating(_ current: PlacementParameters, to value: Double) -> PlacementParameters? {
        PlacementParameters.companion.onGround(
            distanceMeters: self == .distance ? value : current.distanceMeters,
            diameterMeters: self == .diameter ? value : current.diameterMeters
        )
    }
}

/// Owns what the balls share for as long as the wheel is on screen, its closing fade included.
private struct LiveStylePicker: View {
    let current: NightSphereStyle
    let reducedMotion: Bool
    let choose: (NightSphereStyle) -> Void
    let close: () -> Void
    @State private var stage = OrbStage()

    var body: some View {
        StylePicker(current: current, reducedMotion: reducedMotion, choose: choose, close: close) { style, playing in
            DisplayOrb(style: style, stage: stage, playing: playing, reducedMotion: reducedMotion)
        }
    }
}
