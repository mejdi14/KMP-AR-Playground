import Accessibility
import SharedLogic
import SwiftUI
import UIKit

/// A floating right-edge arc of display styles over a subtly blurred live camera backdrop.
/// `orb` is asked again only when its style or `playing` changes. It should fill the square it is given.
struct StylePicker<Orb: View>: View {
    private let reducedMotion: Bool
    private let preview: (NightSphereStyle) -> Void
    private let choose: (NightSphereStyle) -> Void
    private let close: () -> Void
    private let orb: (NightSphereStyle, Bool) -> Orb

    @StateObject private var wheel: WheelMotion
    @State private var grab: (position: Double, translation: CGFloat)?
    @State private var lastPreviewed: NightSphereStyle
    @GestureState private var dragging = false

    private let glowAccent = Color(red: 0.72, green: 0.96, blue: 1.0)

    init(
        current: NightSphereStyle,
        reducedMotion: Bool,
        preview: @escaping (NightSphereStyle) -> Void = { _ in },
        choose: @escaping (NightSphereStyle) -> Void,
        close: @escaping () -> Void,
        @ViewBuilder orb: @escaping (_ style: NightSphereStyle, _ playing: Bool) -> Orb
    ) {
        let initial = WheelEntry.all.firstIndex { $0.style == current } ?? 0
        self.reducedMotion = reducedMotion
        self.preview = preview
        self.choose = choose
        self.close = close
        self.orb = orb
        _wheel = StateObject(wrappedValue: WheelMotion(step: initial))
        _lastPreviewed = State(initialValue: WheelEntry.at(initial).style)
    }

    var body: some View {
        ZStack {
            backdrop

            GeometryReader { geometry in
                let layout = ArcLayout(geometry.size)
                ZStack {
                    Color.clear
                        .contentShape(Rectangle())
                        .ignoresSafeArea()
                        .onTapGesture(perform: close)
                        .accessibilityHidden(true)

                    arc(layout)
                    labelPill(layout)
                    closeButton(layout)
                }
                .frame(width: geometry.size.width, height: geometry.size.height)
                .highPriorityGesture(drag(pitch: layout.pitch))
            }
        }
        .onChange(of: dragging) { _, active in
            // The system can end a touch without an onEnded.
            guard !active, grab != nil else { return }
            grab = nil
            wheel.settle(on: wheel.nearest, still: reducedMotion)
        }
        .onChange(of: wheel.nearest) { _, index in
            emitPreview(for: index)
        }
        .sensoryFeedback(.selection, trigger: wheel.nearest)
        .onAppear { AccessibilityNotification.ScreenChanged().post() }
        .onDisappear(perform: wheel.stop)
        .environment(\.colorScheme, .dark)
        .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        .accessibilityElement(children: .contain)
        .accessibilityAddTraits(.isModal)
        .accessibilityAction(.escape, close)
    }

    /// Gently blurs the live AR camera with a light dark tint so the skyline and sphere stay visible.
    private var backdrop: some View {
        SubtleBackdropBlur(intensity: 0.24)
            .overlay(Color.black.opacity(0.14))
            .ignoresSafeArea()
            .allowsHitTesting(false)
            .accessibilityHidden(true)
    }

    private func arc(_ layout: ArcLayout) -> some View {
        let centerSnap = ArcLayout.focusStrength(Double(wheel.nearest) - wheel.position)
        let indices = (wheel.nearest - 4)...(wheel.nearest + 4)
        return ZStack {
            ambientHalo(layout, strength: centerSnap)

            // The wheel has no ends, so an orb is known by how far it is from the first style.
            ForEach(indices, id: \.self) { index in
                orbNode(index, layout)
            }
        }
        .frame(width: layout.size.width, height: layout.size.height)
        .mask { arcEdgeMask(layout) }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Animation style")
        .accessibilityValue(WheelEntry.at(wheel.target).title)
        .accessibilityHint("Swipe up or down to preview styles. Double tap to choose.")
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment:
                let next = wheel.target + 1
                wheel.settle(on: next, still: reducedMotion)
                if abs(next - wheel.nearest) <= 1 || reducedMotion {
                    emitPreview(for: next)
                }
            case .decrement:
                let next = wheel.target - 1
                wheel.settle(on: next, still: reducedMotion)
                if abs(next - wheel.nearest) <= 1 || reducedMotion {
                    emitPreview(for: next)
                }
            @unknown default:
                break
            }
        }
        .accessibilityAction(.default, chooseSelected)
        .accessibilityIdentifier("stylePicker")
    }

    private func ambientHalo(_ layout: ArcLayout, strength: Double) -> some View {
        let gradient = RadialGradient(
            colors: [glowAccent.opacity(0.28), glowAccent.opacity(0.09), Color.clear],
            center: .center,
            startRadius: layout.heroOrb * 0.34,
            endRadius: layout.heroOrb * 0.96
        )
        let haloSize = layout.heroOrb * 1.92
        return Circle()
            .fill(gradient)
            .frame(width: haloSize, height: haloSize)
            .opacity(0.55 + 0.45 * strength)
            .position(x: layout.centerOrbX, y: layout.centerY)
            .allowsHitTesting(false)
    }

    private func focusRing(_ layout: ArcLayout, focus: Double) -> some View {
        let ringGradient = LinearGradient(
            colors: [Color.white.opacity(0.95), glowAccent.opacity(0.85)],
            startPoint: .topLeading,
            endPoint: .bottomTrailing
        )
        return Circle()
            .strokeBorder(ringGradient, lineWidth: 1.5)
            .shadow(color: glowAccent.opacity(0.55), radius: 6)
            .frame(width: layout.ringDiameter, height: layout.ringDiameter)
            .opacity(focus)
            .allowsHitTesting(false)
    }

    private func orbNode(_ index: Int, _ layout: ArcLayout) -> some View {
        let offset = Double(index) - wheel.position
        let point = layout.position(for: offset)
        let scale = ArcLayout.orbScale(offset)
        let scaleRatio = scale / ArcLayout.heroScale
        let focus = ArcLayout.focusStrength(offset)
        let visible = layout.shows(offset)
        let hitSize = max(44, layout.baseOrb * scale + 6)

        return ZStack {
            StyleBall(index: index, playing: visible, orb: orb)
                .equatable()
                .frame(width: layout.heroOrb, height: layout.heroOrb)

            if focus > 0.01 {
                focusRing(layout, focus: focus)
            }
        }
        .scaleEffect(scaleRatio)
        .frame(width: hitSize, height: hitSize)
        .contentShape(Circle())
        .onTapGesture {
            if index == wheel.target && abs(offset) < 0.25 {
                chooseSelected()
            } else {
                wheel.settle(on: index, still: reducedMotion)
                if index == wheel.nearest {
                    emitPreview(for: index)
                }
            }
        }
        .opacity(ArcLayout.opacity(offset))
        .allowsHitTesting(visible)
        .zIndex(10 - abs(offset))
        .position(point)
    }

    private func labelPill(_ layout: ArcLayout) -> some View {
        let entry = WheelEntry.at(wheel.nearest)
        return HStack(spacing: 7) {
            Text(entry.title)
                .font(.subheadline.weight(.bold))
                .foregroundStyle(.white)
                .lineLimit(1)
                .minimumScaleFactor(0.75)

            Text(entry.loop)
                .font(.caption.weight(.medium).monospacedDigit())
                .foregroundStyle(.white.opacity(0.62))
                .lineLimit(1)
                .fixedSize()
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background {
            Capsule()
                .fill(.black.opacity(0.55))
                .overlay { Capsule().strokeBorder(.white.opacity(0.18), lineWidth: 0.75) }
                .shadow(color: .black.opacity(0.32), radius: 12, y: 4)
        }
        .contentShape(Capsule())
        .onTapGesture {
            if abs(Double(wheel.target) - wheel.position) < 0.25 {
                chooseSelected()
            } else {
                wheel.settle(on: wheel.nearest, still: reducedMotion)
            }
        }
        .frame(width: layout.maxPillWidth, alignment: .trailing)
        .position(x: layout.pillLeadingMargin + layout.maxPillWidth / 2, y: layout.centerY)
        .animation(reducedMotion ? nil : .easeOut(duration: 0.14), value: wheel.nearest)
        .accessibilityHidden(true)
    }

    private func closeButton(_ layout: ArcLayout) -> some View {
        Button(action: close) {
            Image(systemName: "xmark")
                .font(.system(size: 14, weight: .bold))
                .foregroundStyle(.white)
                .frame(width: 40, height: 40)
                .background {
                    Circle()
                        .fill(.black.opacity(0.52))
                        .overlay { Circle().strokeBorder(.white.opacity(0.22), lineWidth: 1) }
                        .shadow(color: .black.opacity(0.35), radius: 10, y: 4)
                }
                .frame(minWidth: 44, minHeight: 44)
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Close")
        .accessibilityIdentifier("stylePicker.close")
        .padding(.trailing, layout.closeTrailingPadding)
        .padding(.bottom, layout.closeBottomPadding)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
    }

    private func arcEdgeMask(_ layout: ArcLayout) -> some View {
        VStack(spacing: 0) {
            LinearGradient(colors: [.clear, .black], startPoint: .top, endPoint: .bottom)
                .frame(height: layout.edgeFade)
            Color.black
            LinearGradient(colors: [.black, .clear], startPoint: .top, endPoint: .bottom)
                .frame(height: layout.edgeFade)
            Color.clear.frame(height: layout.closeReserve)
        }
    }

    private func emitPreview(for index: Int) {
        let style = WheelEntry.at(index).style
        guard style != lastPreviewed else { return }
        lastPreviewed = style
        preview(style)
    }

    private func chooseSelected() {
        choose(WheelEntry.at(wheel.target).style)
    }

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

/// White capsule used by Change in the clean view.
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

/// Subtle GPU-safe blur over the live Metal camera using a paused UIViewPropertyAnimator.
private struct SubtleBackdropBlur: UIViewRepresentable {
    let intensity: CGFloat

    func makeUIView(context: Context) -> SubtleBlurView {
        SubtleBlurView(intensity: intensity)
    }

    func updateUIView(_ view: SubtleBlurView, context: Context) {
        view.setIntensity(intensity)
    }

    static func dismantleUIView(_ view: SubtleBlurView, coordinator: ()) {
        view.tearDown()
    }
}

private final class SubtleBlurView: UIView {
    private let effectView = UIVisualEffectView(effect: nil)
    private var intensity: CGFloat
    private var animator: UIViewPropertyAnimator?
    private var tornDown = false

    init(intensity: CGFloat) {
        self.intensity = min(1, max(0, intensity))
        super.init(frame: .zero)
        isUserInteractionEnabled = false
        isAccessibilityElement = false
        accessibilityElementsHidden = true
        backgroundColor = .clear
        effectView.isUserInteractionEnabled = false
        effectView.backgroundColor = .clear
        effectView.frame = bounds
        effectView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        addSubview(effectView)

        NotificationCenter.default.addObserver(
            self,
            selector: #selector(handleWillEnterForeground),
            name: UIApplication.willEnterForegroundNotification,
            object: nil
        )
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    deinit {
        NotificationCenter.default.removeObserver(self)
        if let animator {
            Self.stopAnimatorSafely(animator)
        }
    }

    func setIntensity(_ value: CGFloat) {
        let clamped = min(1, max(0, value))
        guard clamped != intensity else { return }
        intensity = clamped
        guard !tornDown, window != nil else { return }
        applyBlur(rebuild: false)
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil, !tornDown {
            applyBlur(rebuild: false)
        } else {
            stopAnimator()
        }
    }

    func tearDown() {
        tornDown = true
        NotificationCenter.default.removeObserver(self)
        stopAnimator()
        effectView.effect = nil
    }

    @objc private func handleWillEnterForeground() {
        guard !tornDown, window != nil else { return }
        applyBlur(rebuild: true)
    }

    private func applyBlur(rebuild: Bool) {
        if !rebuild, let animator, animator.state == .active {
            animator.fractionComplete = intensity
            return
        }
        stopAnimator()
        UIView.performWithoutAnimation {
            effectView.effect = nil
        }
        let next = UIViewPropertyAnimator(duration: 1, curve: .linear) { [weak self] in
            self?.effectView.effect = UIBlurEffect(style: .systemUltraThinMaterialDark)
        }
        next.pausesOnCompletion = true
        next.fractionComplete = intensity
        animator = next
    }

    private func stopAnimator() {
        guard let animator else { return }
        self.animator = nil
        Self.stopAnimatorSafely(animator)
    }

    private nonisolated static func stopAnimatorSafely(_ animator: UIViewPropertyAnimator) {
        MainActor.assumeIsolated {
            switch animator.state {
            case .active:
                animator.stopAnimation(true)
            case .stopped:
                animator.finishAnimation(at: .current)
            case .inactive:
                break
            @unknown default:
                animator.stopAnimation(true)
            }
        }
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
            .shadow(color: .black.opacity(0.45), radius: 10, y: 4)
    }
}

@MainActor
private struct WheelEntry {
    let style: NightSphereStyle
    let title: String
    let loop: String

    static let all = NightSphereStyle.entries.map { style in
        let seconds = Int(style.loopSeconds)
        return WheelEntry(
            style: style,
            title: style.title,
            loop: seconds % 60 == 0 ? "\(seconds / 60)m" : "\(seconds)s"
        )
    }

    static func at(_ index: Int) -> WheelEntry {
        let place = index % all.count
        return all[place < 0 ? place + all.count : place]
    }
}

/// Geometry for the right-edge curved arc across iPhone portrait, compact landscape, and iPad.
private struct ArcLayout {
    static let stepDegrees = 12.2
    static let heroScale: CGFloat = 1.34

    let size: CGSize
    let scale: CGFloat

    init(_ size: CGSize) {
        self.size = size
        scale = min(1.22, max(0.62, min(size.width / 390, size.height / 740)))
    }

    var trailingEdgePadding: CGFloat { min(24, max(0, (size.width - 430) * 0.04)) }
    var baseOrb: CGFloat { 58 * scale }
    var heroOrb: CGFloat { baseOrb * Self.heroScale }
    var ringDiameter: CGFloat { heroOrb + 7 }
    var radius: CGFloat { 420 * scale }
    var centerInsetFromRight: CGFloat { 66 * scale + trailingEdgePadding }
    var centerOrbX: CGFloat { size.width - centerInsetFromRight }
    var arcCenterX: CGFloat { centerOrbX + radius }
    var centerY: CGFloat { size.height < 480 ? size.height * 0.45 : size.height * 0.5 }

    /// How far a finger moves the wheel by one step.
    var pitch: CGFloat { radius * Self.stepDegrees * .pi / 180 }

    var pillLeadingMargin: CGFloat { 16 }
    var pillGap: CGFloat { 14 * scale }
    var maxPillWidth: CGFloat {
        max(96, centerOrbX - ringDiameter / 2 - pillGap - pillLeadingMargin)
    }

    var closeTrailingPadding: CGFloat { 16 + trailingEdgePadding }
    var closeBottomPadding: CGFloat { 12 }
    var closeReserve: CGFloat { 62 }
    var edgeFade: CGFloat { min(72, size.height * 0.12) }

    func position(for offset: Double) -> CGPoint {
        let angle = offset * Self.stepDegrees * .pi / 180
        let x = arcCenterX - radius * cos(angle)
        let y = centerY + radius * sin(angle)
        return CGPoint(x: x, y: y)
    }

    func shows(_ offset: Double) -> Bool {
        guard abs(offset) < 3.6 else { return false }
        let point = position(for: offset)
        let half = baseOrb * Self.orbScale(offset) / 2
        return point.y + half > 0
            && point.y - half < size.height - closeReserve
            && point.x - half < size.width + 4
    }

    /// Smoothly scales from ~1.34x at center down to ~0.79x–0.90x for neighboring orbs.
    static func orbScale(_ offset: Double) -> CGFloat {
        let d = abs(offset)
        let heroBoost = 0.44 * exp(-d * d * 2.4)
        let neighborBase = 0.90 - 0.14 * (1 - exp(-max(0, d - 0.4) * 0.65))
        return CGFloat(neighborBase + heroBoost)
    }

    /// Smooth 0...1 weight peaking at the centered orb for the luminous ring and glow halo.
    static func focusStrength(_ offset: Double) -> Double {
        let t = max(0, min(1, 1 - abs(offset) / 0.55))
        return t * t * (3 - 2 * t)
    }

    static func opacity(_ offset: Double) -> Double {
        let stops = [1.0, 0.86, 0.58, 0.22, 0.0, 0.0]
        let away = min(4.0, abs(offset))
        let near = Int(away)
        return stops[near] + (stops[near + 1] - stops[near]) * (away - Double(near))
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
    ZStack {
        LinearGradient(
            colors: [Color(red: 0.04, green: 0.06, blue: 0.14), Color(red: 0.08, green: 0.12, blue: 0.24)],
            startPoint: .top,
            endPoint: .bottom
        )
        .ignoresSafeArea()
        StylePicker(current: .blueCharacter, reducedMotion: false, preview: { _ in }, choose: { _ in }, close: {}) { _, playing in
            Circle().fill(playing ? .indigo : .gray)
        }
    }
}
#endif
