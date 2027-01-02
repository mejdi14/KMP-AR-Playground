import MetalKit
import SharedLogic
import SwiftUI

/// A display style playing on a small round ball. Fills its square frame and stays clear around the ball.
struct DisplayOrb: View {
    private let style: NightSphereStyle
    private let stage: OrbStage
    private let playing: Bool
    private let reducedMotion: Bool
    @Environment(\.scenePhase) private var scenePhase

    /// Balls that share a stage also share its GPU resources and the clock of each style.
    init(style: NightSphereStyle, stage: OrbStage, playing: Bool = true, reducedMotion: Bool = false) {
        self.style = style
        self.stage = stage
        self.playing = playing
        self.reducedMotion = reducedMotion
    }

    var body: some View {
        OrbSurface(stage: stage, state: .init(style: style, playing: playing, reducedMotion: reducedMotion,
                                              active: scenePhase == .active))
            .aspectRatio(1, contentMode: .fit)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
    }
}

private struct OrbSurface: UIViewRepresentable {
    let stage: OrbStage
    let state: OrbView.State

    func makeUIView(context: Context) -> OrbView { OrbView(state: state) }

    func updateUIView(_ view: OrbView, context: Context) { view.show(state, on: stage) }

    static func dismantleUIView(_ view: OrbView, coordinator: ()) { view.leaveStage() }
}

/// Shared GPU resources and one clock per style. Cheap to create; loads in the background on first use.
/// One display link draws every visible ball into a single command buffer.
@MainActor
final class OrbStage {
    private enum Map {
        case loading, failed
        case ready(MTLTexture)
    }

    private var painter: OrbPainter?
    private var loading = false
    private var maps = [String: Map]()
    private var clocks = [NightSphereStyle: OrbClock]()
    private let orbs = NSHashTable<OrbView>.weakObjects()
    private var link: CADisplayLink?

    init() {}

    fileprivate func add(_ orb: OrbView) {
        orbs.add(orb)
        wake()
    }

    fileprivate func remove(_ orb: OrbView) { orbs.remove(orb) }

    /// Runs the display link only while a ball has something to draw.
    fileprivate func wake() {
        guard link == nil, orbs.allObjects.contains(where: hasWork) else { return }
        guard painter != nil else { return load() }
        let link = CADisplayLink(target: Ticker(stage: self), selector: #selector(Ticker.tick(_:)))
        link.preferredFrameRateRange = CAFrameRateRange(minimum: 30, maximum: 30, preferred: 30)
        link.add(to: .main, forMode: .common)
        self.link = link
    }

    private func hasWork(_ orb: OrbView) -> Bool {
        guard orb.wantsFrame else { return false }
        if let file = orb.state.style.globeMap, case .failed = maps[file] { return false }
        return true
    }

    /// Without Metal the balls keep their placeholder.
    private func load() {
        guard !loading else { return }
        loading = true
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let painter = OrbPainter()
            DispatchQueue.main.async {
                guard let self, let painter else { return }
                self.painter = painter
                self.wake()
            }
        }
    }

    /// True once the style can be drawn. Loads its globe map, if it has one.
    private func prepare(_ style: NightSphereStyle, _ painter: OrbPainter) -> Bool {
        guard let file = style.globeMap else { return true }
        switch maps[file] {
        case .ready: return true
        case .loading, .failed: return false
        case nil: break
        }
        maps[file] = .loading
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let texture = painter.globe(file)
            DispatchQueue.main.async { self?.maps[file] = texture.map(Map.ready) ?? .failed }
        }
        return false
    }

    fileprivate func isReady(_ style: NightSphereStyle) -> Bool {
        guard painter != nil else { return false }
        guard let file = style.globeMap else { return true }
        if case .ready = maps[file] { return true }
        return false
    }

    private func tick(_ link: CADisplayLink) {
        let waiting = orbs.allObjects.filter(hasWork)
        guard let painter, !waiting.isEmpty else {
            link.invalidate()
            self.link = nil
            return
        }
        let ready = waiting.filter { $0.isOnScreen && prepare($0.state.style, painter) }
        guard !ready.isEmpty, painter.reserve() else { return }
        painter.draw(ready.map { orb in
            let state = orb.state
            var clock = clocks[state.style] ?? OrbClock(style: state.style)
            var display = clock.display(at: link.targetTimestamp, moving: state.playing,
                                        reducedMotion: state.reducedMotion)
            clocks[state.style] = clock
            // The light show fades to black between its loops. Never hold a still ball there.
            if !state.playing { display.emission = 1 }
            var globe: MTLTexture?
            if let file = state.style.globeMap, case let .ready(texture) = maps[file] { globe = texture }
            return orb.frame(display, globe: globe, device: painter.device)
        })
    }

    /// The run loop holds the link, and the link holds its target. Neither may hold the stage.
    private final class Ticker: NSObject {
        private weak var stage: OrbStage?

        init(stage: OrbStage) { self.stage = stage }

        @MainActor @objc func tick(_ link: CADisplayLink) {
            guard let stage else { return link.invalidate() }
            stage.tick(link)
        }
    }
}

/// Runs only while a ball shows its style, and carries on from the same moment after a gap.
private struct OrbClock {
    private let character = CharacterAnimation(seed: 14)
    private var last = -TimeInterval.infinity

    /// Starts past the fade from black and the opening eyes, so even a still ball has a full picture.
    init(style: NightSphereStyle) {
        character.style = style
        character.update(timestampSeconds: 0)
        character.update(timestampSeconds: 0.7)
    }

    mutating func display(at time: TimeInterval, moving: Bool, reducedMotion: Bool) -> SphereDisplay {
        character.reducedMotion = reducedMotion
        if moving {
            if time - last > 0.25 {
                character.pause()
                character.resume()
            }
            character.update(timestampSeconds: time)
            last = time
        }
        return SphereDisplay(character: character)
    }
}

private struct OrbFrame {
    let layer: CAMetalLayer
    let display: SphereDisplay
    let globe: MTLTexture?
    /// Called on the main thread with whether the picture reached the layer.
    let finished: (Bool) -> Void
}

/// Encodes away from the main thread, where waiting for a drawable cannot hold up the camera.
/// Safe to share, as it never changes and Metal allows these objects on any thread.
private final class OrbPainter: @unchecked Sendable {
    let device: MTLDevice
    private let commands: MTLCommandQueue
    private let pipeline: MTLRenderPipelineState
    private let seeds: MTLBuffer
    private let blank: MTLTexture
    private let slots = DispatchSemaphore(value: 2)
    private let queue = DispatchQueue(label: "display-orbs", qos: .userInteractive, autoreleaseFrequency: .workItem)

    /// Compiles the artwork, so call it off the main thread.
    init?() {
        guard let device = MTLCreateSystemDefaultDevice(), let commands = device.makeCommandQueue(),
              let library = device.makeDefaultLibrary(),
              let seeds = DisplayArtwork.seeds(device: device), let blank = DisplayArtwork.blank(device: device)
        else { return nil }
        let descriptor = MTLRenderPipelineDescriptor()
        descriptor.label = "Display ball"
        descriptor.vertexFunction = library.makeFunction(name: "showVertex")
        descriptor.fragmentFunction = library.makeFunction(name: "orbFragment")
        descriptor.colorAttachments[0].pixelFormat = CameraPass.colorFormat
        guard descriptor.vertexFunction != nil, descriptor.fragmentFunction != nil,
              let pipeline = try? device.makeRenderPipelineState(descriptor: descriptor) else { return nil }
        self.device = device
        self.commands = commands
        self.pipeline = pipeline
        self.seeds = seeds
        self.blank = blank
    }

    func globe(_ file: String) -> MTLTexture? {
        DisplayArtwork.globe(file, in: Bundle.main.bundleURL, loader: MTKTextureLoader(device: device))
    }

    /// Takes one of the frames in flight, or skips this one. Follow a success with draw.
    func reserve() -> Bool { slots.wait(timeout: .now()) == .success }

    func draw(_ frames: [OrbFrame]) {
        queue.async { [self] in
            guard let buffer = commands.makeCommandBuffer() else {
                slots.signal()
                DispatchQueue.main.async { frames.forEach { $0.finished(false) } }
                return
            }
            let drawn = frames.map { encode($0, buffer) }
            buffer.addCompletedHandler { [slots] buffer in
                slots.signal()
                let completed = buffer.status == .completed
                DispatchQueue.main.async {
                    for (frame, drawn) in zip(frames, drawn) { frame.finished(drawn && completed) }
                }
            }
            buffer.commit()
        }
    }

    private func encode(_ frame: OrbFrame, _ buffer: MTLCommandBuffer) -> Bool {
        guard let drawable = frame.layer.nextDrawable() else { return false }
        let target = MTLRenderPassDescriptor()
        target.colorAttachments[0].texture = drawable.texture
        target.colorAttachments[0].loadAction = .dontCare
        target.colorAttachments[0].storeAction = .store
        guard let encoder = buffer.makeRenderCommandEncoder(descriptor: target) else { return false }
        encoder.setRenderPipelineState(pipeline)
        let emission = frame.display.emission.isFinite ? min(1, max(frame.display.emission, 0)) : 1
        // The whole ball is a display, so its cut is at the lower pole.
        DisplayArtwork.bind(frame.display, encoder: encoder, viewer: .zero, emission: emission, cut: -1,
                            seeds: seeds, globe: frame.globe ?? blank)
        encoder.drawPrimitives(type: .triangle, vertexStart: 0, vertexCount: 3)
        encoder.endEncoding()
        buffer.present(drawable)
        return true
    }
}

/// Holds the picture of one ball, with a plain ball over it until the first frame arrives.
private final class OrbView: UIView {
    struct State: Equatable {
        var style: NightSphereStyle
        var playing: Bool
        var reducedMotion: Bool
        var active: Bool
    }

    private(set) var state: State
    private var stage: OrbStage?
    private let picture = CAMetalLayer()
    private let placeholder = CAGradientLayer()
    private var needsFrame = true
    private var pixels: CGFloat = 0
    /// Tells a late frame of the previous style from one of this style.
    private var revision = 0

    init(state: State) {
        self.state = state
        super.init(frame: .zero)
        isUserInteractionEnabled = false
        isAccessibilityElement = false
        accessibilityElementsHidden = true
        backgroundColor = .clear
        picture.pixelFormat = CameraPass.colorFormat
        picture.colorspace = CGColorSpace(name: CGColorSpace.sRGB)
        picture.isOpaque = false
        picture.framebufferOnly = true
        placeholder.type = .radial
        placeholder.colors = [UIColor(white: 0.86, alpha: 1).cgColor, UIColor(white: 0.60, alpha: 1).cgColor]
        placeholder.startPoint = CGPoint(x: 0.42, y: 0.34)
        placeholder.endPoint = CGPoint(x: 1.1, y: 1.02)
        placeholder.masksToBounds = true
        layer.addSublayer(picture)
        layer.addSublayer(placeholder)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError() }

    var wantsFrame: Bool {
        window != nil && state.active && pixels >= 1 && (state.playing || needsFrame)
    }

    /// A long list keeps rows beyond its edges. They need no frames.
    var isOnScreen: Bool {
        guard let window else { return false }
        return convert(bounds, to: nil).intersects(window.bounds)
    }

    func show(_ next: State, on stage: OrbStage) {
        let previous = state
        state = next
        if previous != next { needsFrame = true }
        if previous.style != next.style {
            revision += 1
            if !stage.isReady(next.style) { cover(true) }
        }
        if self.stage !== stage {
            self.stage?.remove(self)
            self.stage = stage
            stage.add(self)
        } else {
            stage.wake()
        }
    }

    func leaveStage() {
        stage?.remove(self)
        stage = nil
    }

    func frame(_ display: SphereDisplay, globe: MTLTexture?, device: MTLDevice) -> OrbFrame {
        if picture.device == nil { picture.device = device }
        needsFrame = false
        return OrbFrame(layer: picture, display: display, globe: globe) { [weak self, revision] drawn in
            guard let self else { return }
            if !drawn {
                needsFrame = true
                stage?.wake()
            } else if revision == self.revision {
                cover(false)
            }
        }
    }

    private func cover(_ covered: Bool) {
        let opacity: Float = covered ? 1 : 0
        guard placeholder.opacity != opacity else { return }
        CATransaction.begin()
        // Appear at once, then fade away over the first frame.
        CATransaction.setDisableActions(covered)
        placeholder.opacity = opacity
        CATransaction.commit()
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        guard window != nil else { return }
        needsFrame = true
        setNeedsLayout()
        stage?.wake()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let side = min(bounds.width, bounds.height)
        let scale = min(3, max(1, traitCollection.displayScale))
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        picture.frame = CGRect(x: bounds.midX - side / 2, y: bounds.midY - side / 2, width: side, height: side)
        // The ball leaves one clear pixel around itself.
        let inset = min(1 / scale, side / 2)
        placeholder.frame = picture.frame.insetBy(dx: inset, dy: inset)
        placeholder.cornerRadius = placeholder.bounds.width / 2
        picture.contentsScale = scale
        CATransaction.commit()
        let wanted = (side * scale).rounded()
        if pixels != wanted {
            pixels = wanted
            picture.drawableSize = CGSize(width: pixels, height: pixels)
            needsFrame = true
        }
        stage?.wake()
    }
}
