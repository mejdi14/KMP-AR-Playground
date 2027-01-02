import Accessibility
import SharedLogic
import SwiftUI

/// Words and buttons around the scan's own drawing. The buildings, circle and dome are in the camera picture.
struct ScanControls<Models: View>: View {
    let phase: BlueprintPhase
    let report: SkylinePlacement.ScanReport
    let missedGround: Bool
    let canRestore: Bool
    let recording: Bool
    let correctFloor: (Int32) -> Void
    let placeHere: () -> Void
    let placeAtCenter: () -> Void
    let rescan: () -> Void
    let skip: () -> Void
    let restore: () -> Void
    @ViewBuilder let models: () -> Models

    private let amber = Color(red: 1, green: 0.7, blue: 0.3)
    private let ink = Color(red: 0.04, green: 0.07, blue: 0.12)
    private var choosing: Bool { phase == .choosing || phase == .weak }
    private var status: String {
        choosing && missedGround ? "There’s no ground there. Tap lower, on the ground or floor." : report.status
    }

    var body: some View {
        VStack(spacing: 12) {
            VStack(spacing: 4) {
                Label {
                    Text(status).fixedSize(horizontal: false, vertical: true)
                } icon: {
                    if phase == .revealing { Image(systemName: "checkmark") }
                }
                .font(.headline)
                .accessibilityIdentifier("scan.status")
                if !report.readout.isEmpty {
                    Text(report.readout).font(.subheadline.monospacedDigit()).foregroundStyle(amber)
                        .accessibilityIdentifier("scan.readout")
                }
            }
            .multilineTextAlignment(.center)
            .padding(.horizontal, 18).padding(.vertical, 10)
            .background(ink.opacity(0.72), in: RoundedRectangle(cornerRadius: 22))
            .accessibilityElement(children: .combine)
            // Below the status, which keeps its place and its announcements.
            if recording {
                HStack(spacing: 5) {
                    Circle().fill(.red).frame(width: 8, height: 8)
                    Text("REC").font(.caption2.bold())
                }
                .padding(.horizontal, 9).padding(.vertical, 4)
                .background(ink.opacity(0.72), in: Capsule())
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("Recording this scan")
                .accessibilityIdentifier("scan.recording")
            }
            slide
            if choosing { choice }
            if phase != .revealing { actions }
        }
        .foregroundStyle(.white)
        .tint(amber)
        .environment(\.colorScheme, .dark)
        .padding()
        .onChange(of: status) { _, text in AccessibilityNotification.Announcement(text).post() }
        .onChange(of: report.slide?.announcement, initial: true) { _, text in
            guard let text else { return }
            // Wait for the status instead of cutting it off.
            var spoken = AttributedString(text)
            spoken.accessibilitySpeechAnnouncementPriority = .low
            AccessibilityNotification.Announcement(spoken).post()
        }
    }

    /// Takes the free space between the status and the buttons, so it can't cover either.
    private var slide: some View {
        ZStack {
            if let guidance = report.slide { SlideArrow(guidance: guidance).transition(.opacity) }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .allowsHitTesting(false)
        .animation(.easeOut(duration: 0.25), value: report.slide == nil)
    }

    private var choice: some View {
        VStack(alignment: .leading, spacing: 10) {
            Button(action: report.offersSpot ? placeHere : placeAtCenter) {
                Label(report.offersSpot ? "Place Here" : "Place at Center", systemImage: "scope")
                    .frame(maxWidth: .infinity, minHeight: 36)
            }
            .buttonStyle(.borderedProminent).foregroundStyle(ink)
            .accessibilityIdentifier("scan.place")
            Stepper {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Your floor · \(report.floor)").font(.subheadline.monospacedDigit())
                    Text(report.basis).font(.caption).foregroundStyle(.white.opacity(0.8))
                        .fixedSize(horizontal: false, vertical: true)
                }
            } onIncrement: {
                correctFloor(report.floor + 1)
            } onDecrement: {
                correctFloor(report.floor - 1)
            }
            .accessibilityHint("Correct this to scale every distance. The street is floor zero.")
            .accessibilityIdentifier("scan.floor")
            models()
        }
        .padding(14)
        .frame(maxWidth: 380)
        .background(ink.opacity(0.82), in: RoundedRectangle(cornerRadius: 22))
    }

    private var actions: some View {
        HStack(spacing: 12) {
            if choosing { Button("Rescan", action: rescan).accessibilityIdentifier("scan.again") }
            Button("Skip Scan", action: skip).accessibilityIdentifier("scan.skip")
            if canRestore { Button("Restore Preset", action: restore).accessibilityIdentifier("scan.restore") }
        }
        .font(.subheadline)
        .buttonStyle(.bordered)
        .tint(.white)
        .background(ink.opacity(0.6), in: Capsule())
    }
}
