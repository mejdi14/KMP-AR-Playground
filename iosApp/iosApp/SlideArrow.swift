import SharedLogic
import SwiftUI

/// Shows which way to slide the phone and how much the scan still needs. It fills only as the scan accepts views.
struct SlideArrow: View {
    let guidance: SlideGuidance
    @Environment(\.verticalSizeClass) private var verticalSize

    private let amber = Color(red: 1, green: 0.7, blue: 0.3)
    private let ink = Color(red: 0.04, green: 0.07, blue: 0.12)
    private let badge: CGFloat = 38
    /// The tip stays empty until the scan has enough.
    private let beforeTip = 0.93
    private var right: Bool { guidance.direction == .right }

    private var text: String {
        switch guidance.state {
        case .slowDown: "Keep sliding slowly"
        case .doNotTurn: "Slide the phone, don’t turn it"
        case .keepInView: "Keep the whole building in view"
        case .done: "Done"
        default: "Slide \(right ? "right" : "left") · \(guidance.centimeters) cm to go"
        }
    }

    var body: some View {
        // The smaller layouts are for landscape and large text.
        ViewThatFits(in: .vertical) {
            VStack(spacing: 12) { picture(height: 84); caption }
            VStack(spacing: 8) { picture(height: 52); caption }
            HStack(spacing: 12) {
                picture(height: 44).frame(maxWidth: 200)
                caption.lineLimit(1).minimumScaleFactor(0.4)
            }
        }
        .animation(.easeOut(duration: 0.3), value: guidance)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(text)
        .accessibilityIdentifier("scan.slide")
    }

    private var caption: some View {
        Text(text)
            .font(.headline.monospacedDigit())
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 16).padding(.vertical, 8)
            .background(ink.opacity(0.72), in: RoundedRectangle(cornerRadius: 20))
            .contentTransition(.identity)
    }

    private func picture(height: CGFloat) -> some View {
        ZStack {
            if guidance.state == .done {
                Image(systemName: "checkmark.circle.fill")
                    .resizable().scaledToFit()
                    .symbolRenderingMode(.palette)
                    .foregroundStyle(ink, amber)
                    .transition(.opacity)
            } else {
                arrow
                    .id(right)
                    .transition(.opacity)
            }
        }
        .frame(height: height)
        .frame(maxWidth: 340)
    }

    private var arrow: some View {
        GeometryReader { geometry in
            let size = geometry.size
            let shape = ArrowShape(right: right)
            let front = size.width * beforeTip * guidance.progress
            shape.fill(ink.opacity(0.6))
            shape.fill(amber)
                .mask(alignment: right ? .leading : .trailing) { Rectangle().frame(width: front) }
            shape.stroke(amber, style: StrokeStyle(lineWidth: 3, lineJoin: .round))
            Image(systemName: verticalSize == .compact ? "iphone.landscape" : "iphone")
                .font(.system(size: 20, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: badge, height: badge)
                .background(ink, in: Circle())
                .overlay { Circle().strokeBorder(amber, lineWidth: 2) }
                .position(x: right ? front : size.width - front, y: size.height / 2)
        }
        // Room for the phone at the tail and for the outline at the tip.
        .padding(right ? .leading : .trailing, badge / 2)
        .padding(right ? .trailing : .leading, 2)
        .padding(.vertical, 2)
    }
}

private struct ArrowShape: Shape {
    let right: Bool

    func path(in rect: CGRect) -> Path {
        let head = min(rect.height * 0.8, rect.width / 2)
        let shaft = rect.height * 0.24
        func point(_ fromTail: CGFloat, _ y: CGFloat) -> CGPoint {
            CGPoint(x: right ? rect.minX + fromTail : rect.maxX - fromTail, y: y)
        }
        let neck = rect.width - head
        var path = Path()
        path.addLines([
            point(0, rect.minY + shaft), point(neck, rect.minY + shaft), point(neck, rect.minY),
            point(rect.width, rect.midY),
            point(neck, rect.maxY), point(neck, rect.maxY - shaft), point(0, rect.maxY - shaft)
        ])
        path.closeSubpath()
        return path
    }
}

extension SlideGuidance {
    /// What VoiceOver says when the instruction changes. The centimeters are left to the arrow's own label.
    var announcement: String {
        switch state {
        case .slowDown: "Keep sliding slowly."
        case .doNotTurn: "Slide the phone, don’t turn it."
        case .keepInView: "Keep the whole building in view."
        case .done: "That’s enough sliding."
        default: "Slide the phone slowly to the \(direction == .right ? "right" : "left")."
        }
    }
}
