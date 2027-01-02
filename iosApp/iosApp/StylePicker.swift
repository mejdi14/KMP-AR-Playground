import Accessibility
import SharedLogic
import SwiftUI

/// A wheel of display styles over the blurred camera. It knows nothing about how a ball is drawn.
/// `orb` is asked again only when its style or `playing` changes. It should fill the square it is given.
struct StylePicker<Orb: View>: View {
    private let reducedMotion: Bool
    private let choose: (NightSphereStyle) -> Void
    private let close: () -> Void
    private let orb: (NightSphereStyle, Bool) -> Orb

    @StateObject private var wheel: WheelMotion
    @State private var grab: (position: Double, translation: CGFloat)?
    @GestureState private var dragging = false
    @State private var chooseWidth: CGFloat = 84

    private let ink = Color(white: 0.07)

    init(current: NightSphereStyle, reducedMotion: Bool,
         choose: @escaping (NightSphereStyle) -> Void, close: @escaping () -> Void,
         @ViewBuilder orb: @escaping (_ style: NightSphereStyle, _ playing: Bool) -> Orb) {
        self.reducedMotion = reducedMotion
        self.choose = choose
        self.close = close
        self.orb = orb
        _wheel = StateObject(wrappedValue: WheelMotion(step: WheelEntry.all.firstIndex { $0.style == current } ?? 0))
    }

    var body: some View {
        GeometryReader { geometry in
            let layout = WheelLayout(geometry.size)
            ZStack {
                backdrop
                capsule(layout)
                rows(layout)
                chooseButton(layout)
                header(layout)
            }
            .frame(width: geometry.size.width, height: geometry.size.height)
            .highPriorityGesture(drag(pitch: layout.pitch))
        }
        .onChange(of: dragging) { _, active in
            // The system can end a touch without an onEnded.
            guard !active, grab != nil else { return }
            grab = nil
            wheel.settle(on: wheel.nearest, still: reducedMotion)
        }
        .sensoryFeedback(.selection, trigger: wheel.nearest)
        .onAppear { AccessibilityNotification.ScreenChanged().post() }
        .onDisappear(perform: wheel.stop)
        .foregroundStyle(ink)
        .environment(\.colorScheme, .light)
        .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        .accessibilityElement(children: .contain)
        .accessibilityAddTraits(.isModal)
        .accessibilityAction(.escape, close)
    }

    /// The white keeps dark text readable over a street at night.
    private var backdrop: some View {
        Rectangle()
            .fill(.regularMaterial)
            .overlay(.white.opacity(0.42))
            .ignoresSafeArea()
            .contentShape(Rectangle())
            .onTapGesture(perform: close)
            .accessibilityHidden(true)
    }

    private func header(_ layout: WheelLayout) -> some View {
        HStack {
            Text("Explore")
                .font(.title2.bold())
                .accessibilityAddTraits(.isHeader)
            Spacer()
            Button(action: close) {
                Image(systemName: "xmark")
                    .font(.footnote.weight(.bold))
                    .frame(width: 32, height: 32)
                    .background(.white.opacity(0.7), in: Circle())
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Close")
            .accessibilityIdentifier("stylePicker.close")
        }
        .frame(height: WheelLayout.header)
        .padding(.leading, layout.left + layout.edge)
        // The circle lines up with the capsule below. Its touch area is wider.
        .padding(.trailing, layout.left + layout.edge - 6)
        .frame(maxHeight: .infinity, alignment: .top)
    }

    private func capsule(_ layout: WheelLayout) -> some View {
        Capsule()
            .fill(.white.opacity(0.62))
            .overlay { Capsule().strokeBorder(.white.opacity(0.9), lineWidth: 1) }
            .shadow(color: .black.opacity(0.1), radius: 18, y: 8)
            .contentShape(Capsule())
            .onTapGesture(perform: chooseSelected)
            .frame(width: layout.capsule, height: 66 * layout.scale)
            .position(x: layout.left + layout.ballX + layout.capsule / 2, y: layout.size.height / 2)
            .accessibilityHidden(true)
    }

    private func chooseButton(_ layout: WheelLayout) -> some View {
        Button("Choose", action: chooseSelected)
            .buttonStyle(PillButtonStyle())
            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { chooseWidth = $0 }
            .accessibilityHint("Shows this animation on the sphere.")
            .accessibilityIdentifier("stylePicker.choose")
            .padding(.trailing, layout.left + layout.edge + WheelLayout.inset)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .trailing)
    }

    private func rows(_ layout: WheelLayout) -> some View {
        let text = max(40, layout.column - layout.textX - layout.edge - WheelLayout.inset - chooseWidth - 8)
        return ZStack {
            // The wheel has no ends, so a row is known by how far it is from the first style.
            ForEach(wheel.nearest - 4...wheel.nearest + 4, id: \.self) { index in
                row(index, text: text, layout)
            }
        }
        .frame(width: layout.size.width, height: layout.size.height)
        .mask { edges(layout) }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Animation style")
        .accessibilityValue(WheelEntry.at(wheel.target).title)
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment: wheel.settle(on: wheel.target + 1, still: reducedMotion)
            case .decrement: wheel.settle(on: wheel.target - 1, still: reducedMotion)
            @unknown default: break
            }
        }
        .accessibilityIdentifier("stylePicker")
    }

    /// The whole row turns about the center of the arc. Only the ball turns back, so its picture stays upright.
    private func row(_ index: Int, text: CGFloat, _ layout: WheelLayout) -> some View {
        let entry = WheelEntry.at(index)
        let offset = Double(index) - wheel.position
        let tilt = Angle.degrees(-offset * WheelLayout.step)
        return HStack(spacing: layout.gap) {
            StyleBall(index: index, playing: layout.shows(offset), orb: orb)
                .equatable()
                .frame(width: layout.ball, height: layout.ball)
                .rotationEffect(-tilt)
            VStack(alignment: .leading, spacing: 3) {
                Text(entry.title).font(.headline.bold()).lineLimit(2)
                Text(entry.loop).font(.subheadline).foregroundStyle(ink.opacity(0.55)).lineLimit(1)
            }
            .minimumScaleFactor(0.7)
            .frame(width: text, alignment: .leading)
        }
        .contentShape(Rectangle())
        .onTapGesture {
            if index == wheel.target && abs(offset) < 0.25 { chooseSelected() }
            else { wheel.settle(on: index, still: reducedMotion) }
        }
        .padding(.leading, layout.ballX - layout.ball / 2)
        .frame(width: layout.column, height: layout.ball, alignment: .leading)
        .rotationEffect(tilt, anchor: UnitPoint(x: (layout.ballX + layout.radius) / layout.column, y: 0.5))
        .opacity(WheelLayout.strength(offset))
        .allowsHitTesting(layout.shows(offset))
        .position(x: layout.left + layout.column / 2, y: layout.size.height / 2)
    }

    private func edges(_ layout: WheelLayout) -> some View {
        VStack(spacing: 0) {
            Color.clear.frame(height: WheelLayout.header)
            LinearGradient(colors: [.clear, .black], startPoint: .top, endPoint: .bottom).frame(height: layout.fade)
            Color.black
            LinearGradient(colors: [.black, .clear], startPoint: .top, endPoint: .bottom).frame(height: layout.fade)
        }
    }

    private func chooseSelected() { choose(WheelEntry.at(wheel.target).style) }

    private func drag(pitch: CGFloat) -> some Gesture {
        DragGesture(minimumDistance: 6)
            .updating($dragging) { _, active, _ in active = true }
            .onChanged { value in
                // Take hold of the wheel where it is, even while it is still turning.
                let start = grab ?? (wheel.position, value.translation.height)
                grab = start
                wheel.follow(start.position - Double((value.translation.height - start.translation) / pitch))
            }
            .onEnded { value in
                grab = nil
                let velocity = -Double(value.velocity.height / pitch)
                let reach = min(5, max(-5, velocity * 0.22))
                wheel.settle(on: Int((wheel.position + reach).rounded()), velocity: velocity, still: reducedMotion)
            }
    }
}

/// White capsule shared by Change in the clean view and Choose in the picker.
struct PillButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.subheadline.weight(.semibold))
            .foregroundStyle(Color(white: 0.07))
            .lineLimit(1)
            .padding(.horizontal, 15)
            .padding(.vertical, 6)
            .frame(minHeight: 36)
            .background {
                Capsule()
                    .fill(Color(white: configuration.isPressed ? 0.88 : 1))
                    .overlay { Capsule().strokeBorder(.black.opacity(0.06), lineWidth: 0.5) }
                    .shadow(color: .black.opacity(0.1), radius: 2, y: 1)
                    .shadow(color: .black.opacity(0.18), radius: 14, y: 6)
            }
            .frame(minHeight: 44)
            .contentShape(Rectangle())
    }
}

/// Comparing these keeps the live pictures out of every frame of a turning wheel.
private struct StyleBall<Orb: View>: View, Equatable {
    let index: Int
    let playing: Bool
    let orb: (NightSphereStyle, Bool) -> Orb

    nonisolated static func == (a: Self, b: Self) -> Bool { a.index == b.index && a.playing == b.playing }

    var body: some View {
        orb(WheelEntry.at(index).style, playing)
            .clipShape(Circle())
            .padding(2.5)
            .background {
                Circle().fill(.white).shadow(color: .black.opacity(0.18), radius: 10, y: 5)
            }
    }
}

private struct WheelEntry {
    let style: NightSphereStyle
    let title: String
    let loop: String

    static let all = NightSphereStyle.entries.map { style in
        let seconds = Int(style.loopSeconds)
        return WheelEntry(style: style, title: style.title,
                          loop: seconds % 60 == 0 ? "\(seconds / 60) minute loop" : "\(seconds) second loop")
    }

    static func at(_ index: Int) -> WheelEntry {
        let place = index % all.count
        return all[place < 0 ? place + all.count : place]
    }
}

/// Measured on a card 333 points wide.
private struct WheelLayout {
    static let step = 17.0
    static let header: CGFloat = 52
    static let inset: CGFloat = 12

    let size: CGSize
    let scale: CGFloat
    /// The wheel keeps to a centered column on iPad and in landscape.
    let column: CGFloat

    init(_ size: CGSize) {
        self.size = size
        scale = min(1.35, max(0.8, min(size.width / 333, size.height / 560)))
        column = max(1, min(size.width, 460 * scale))
    }

    var left: CGFloat { (size.width - column) / 2 }
    var edge: CGFloat { 18 * scale }
    var gap: CGFloat { 13 * scale }
    var ball: CGFloat { 88 * scale }
    var ballX: CGFloat { 60 * scale }
    var textX: CGFloat { ballX + ball / 2 + gap }
    var capsule: CGFloat { max(0, column - ballX - edge) }
    var radius: CGFloat { 390 * scale }
    /// How far a finger moves the wheel by one step.
    var pitch: CGFloat { radius * Self.step * .pi / 180 }
    var fade: CGFloat { min(110, size.height * 0.14) }

    func shows(_ offset: Double) -> Bool {
        guard abs(offset) < 3.5 else { return false }
        let y = size.height / 2 + radius * sin(offset * Self.step * .pi / 180)
        return y + ball / 2 > Self.header && y - ball / 2 < size.height
    }

    static func strength(_ offset: Double) -> Double {
        let steps = [1, 0.65, 0.4, 0.2, 0, 0], away = min(4, abs(offset)), near = Int(away)
        return steps[near] + (steps[near + 1] - steps[near]) * (away - Double(near))
    }
}

/// Where the wheel is, in steps from the first style. A touch can stop it at any moment without a jump.
@MainActor
private final class WheelMotion: ObservableObject {
    @Published private(set) var position: Double
    private(set) var target: Int
    private var velocity = 0.0
    private var link: CADisplayLink?
    private let spring = Spring(duration: 0.5, bounce: 0.1)

    var nearest: Int { Int(position.rounded()) }

    init(step: Int) {
        position = Double(step)
        target = step
    }

    func follow(_ next: Double) {
        stop()
        position = next
        target = nearest
    }

    /// Velocity is in steps per second. Without one the wheel keeps the speed it has.
    /// Reduce Motion goes straight there.
    func settle(on step: Int, velocity: Double? = nil, still: Bool) {
        if let velocity { self.velocity = velocity }
        target = step
        if still {
            stop()
            position = Double(step)
        } else if link == nil {
            let link = CADisplayLink(target: self, selector: #selector(advance(_:)))
            link.add(to: .main, forMode: .common)
            self.link = link
        }
    }

    func stop() {
        link?.invalidate()
        link = nil
        velocity = 0
    }

    @objc private func advance(_ link: CADisplayLink) {
        var next = position
        spring.update(value: &next, velocity: &velocity, target: Double(target),
                      deltaTime: min(0.05, link.targetTimestamp - link.timestamp))
        if abs(next - Double(target)) < 0.001 && abs(velocity) < 0.01 {
            stop()
            next = Double(target)
        }
        position = next
    }
}

#if DEBUG
#Preview("Styles") {
    StylePicker(current: .blueCharacter, reducedMotion: false, choose: { _ in }, close: {}) { _, playing in
        Circle().fill(playing ? .indigo : .gray)
    }
}
#endif
