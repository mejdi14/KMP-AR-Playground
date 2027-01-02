import ARKit
import AVFoundation
import Combine
import MetalKit
import SharedLogic

@MainActor
final class SkylineRenderer: NSObject, ObservableObject, @preconcurrency ARSessionDelegate, MTKViewDelegate {
    enum Issue { case interrupted, failed }
    @Published private(set) var issue: Issue?
    let placement = SkylinePlacement(presetStore: .local)

    @Published private(set) var notice = TrackingHealth.Notice(
        reason: .initializing, coverCamera: true, offerRecalibration: false
    )
    @Published private(set) var diagnostics: String?
    let lab = OcclusionLab()
    private var extraStreams = false
    private var useDepth = false
    private var matteGenerator: ARMatteGenerator?
    private let showDiagnostics = ProcessInfo.processInfo.arguments.contains("-SkylineTrackingDiagnostics")
    private let request4K = ProcessInfo.processInfo.arguments.contains("-Skyline4K")
    private var captureFormat = ""
    private var nextDiagnostic: TimeInterval = 0
    private var health = TrackingHealth(now: CACurrentMediaTime())
    private var session = ARSession()
    private var held: (lock: WorldLock, anchor: ARAnchor)?
    private var activity = CameraActivity()
    private weak var surface: MTKView?
    private var cameraPass: CameraPass?
    private var opticalPass: OpticalPass?
    private var displayed: (selection: DisplayedCamera, time: TimeInterval, registration: Int, alignment: Int, scan: BlueprintFrame?)?
    private var displayGeneration = 0
    private var queue: MTLCommandQueue?
    private let frames = CameraFrameQueue()
    private var ultraAllocationFailed = false
    private var figures = [SkylineModel: FigurePass]()
    private var loadingFigures = Set<SkylineModel>()
    private var daylight: Float = 1
    private var grain = ""
    /// How far the figure has sat down, and when that was last advanced.
    private var sitting: (amount: Float, time: TimeInterval)?
    private var pacing = FramePacing()
    private var displayClock = DisplayClock()
    private var thermal = ProcessInfo.ThermalState.nominal
    private let fixedQuality = OpticalPass.Quality.requested
    private let markLandmark = ProcessInfo.processInfo.arguments.contains("-SkylineLandmarkMarker")

    func attach(to view: MTKView) {
        surface = view
        view.delegate = self
        view.addGestureRecognizer(UITapGestureRecognizer(target: self, action: #selector(tapped(_:))))
        let drag = UIPanGestureRecognizer(target: self, action: #selector(dragged(_:)))
        drag.maximumNumberOfTouches = 1
        view.addGestureRecognizer(drag)
        view.addGestureRecognizer(UIRotationGestureRecognizer(target: self, action: #selector(twisted(_:))))
        session.delegateQueue = .main
        session.delegate = self
    }

    @objc private func tapped(_ gesture: UITapGestureRecognizer) {
        guard let view = surface, gesture.view === view else { return }
        place(at: gesture.location(in: view))
    }

    /// Each event moves the model from where it is on screen now, so the phone may move during the drag.
    @objc private func dragged(_ gesture: UIPanGestureRecognizer) {
        guard let view = surface, gesture.view === view, view.bounds.width > 0 else { return }
        let end = gesture.location(in: view), step = gesture.translation(in: view)
        gesture.setTranslation(.zero, in: view)
        guard gesture.state == .changed, activity.rendering, let displayed,
              (0...0.2).contains(CACurrentMediaTime() - displayed.time) else { return }
        let camera = displayed.selection.camera, scale = camera.viewport.width / view.bounds.width
        placement.drag(from: CGPoint(x: (end.x - step.x) * scale, y: (end.y - step.y) * scale),
                       to: CGPoint(x: end.x * scale, y: end.y * scale), in: camera)
    }

    @objc private func twisted(_ gesture: UIRotationGestureRecognizer) {
        let step = Double(gesture.rotation) * 180 / .pi
        gesture.rotation = 0
        guard gesture.state == .changed, activity.rendering else { return }
        placement.setTurn(placement.turn + step)
    }

    func placeAtCenter() {
        guard let bounds = surface?.bounds else { return }
        place(at: CGPoint(x: bounds.midX, y: bounds.midY))
    }

    private func place(at point: CGPoint) {
        guard activity.rendering, placement.acceptingMarks,
              let view = surface,
              let orientation = orientation(of: view), let frame = session.currentFrame,
              case .normal = frame.camera.trackingState,
              let displayed, displayed.registration == placement.landmarks.generation,
              displayed.alignment == placement.alignmentGeneration,
              (0...0.2).contains(CACurrentMediaTime() - displayed.time),
              (0...0.2).contains(CACurrentMediaTime() - displayed.selection.camera.timestamp),
              let selection = displayed.selection.placement(
                at: point, orientation: orientation, bounds: view.bounds,
                drawableSize: view.drawableSize, latestTimestamp: frame.timestamp
              ) else { return }
        let choosing = placement.scan == nil || placement.scanPhase == .choosing || placement.scanPhase == .weak
        let surface = placement.mode == .aiming && !placement.aligning && choosing ? floor(under: selection, in: frame) : .none
        if case .floor(let distance) = surface {
            if placement.placeOnFloor(selection, distance: distance) { invalidateDisplay(keepWalls: true) }
        } else if case .furniture = surface {
            placement.refuseSurface()
        } else if placement.scan != nil, !placement.aligning {
            let bounds = view.bounds
            let pixel = CGPoint(x: (point.x - bounds.minX) * view.drawableSize.width / bounds.width,
                                y: (point.y - bounds.minY) * view.drawableSize.height / bounds.height)
            if let scan = displayed.scan, placement.choose(scan, pixel: pixel, seconds: CACurrentMediaTime(),
                                                             shown: displayed.selection.camera.timestamp) {
                invalidateDisplay(keepWalls: true)
            }
        } else if placement.aligning {
            if placement.realign(selection) {
                invalidateDisplay()
            }
        } else if placement.roof.editing {
            placement.markRoof(selection)
        } else if placement.spill.editing != nil {
            placement.markRecipient(selection)
        } else if placement.placeOnGround(selection) {
            invalidateDisplay(keepWalls: true)
        }
    }

    private enum Surface { case floor(Double), furniture, none }

    /// What the tap ray meets within reach. Without a measured floor the ground is assumed to be far below,
    /// and a model that is meant to stand in the room would slide along with the phone.
    private func floor(under tap: SpherePlacement, in frame: ARFrame) -> Surface {
        // Displayed taps live in the locked scene. ARKit planes and raycasts live in the corrected world.
        let transform = held?.lock.sceneToWorld ?? matrix_identity_float4x4
        func world(_ point: WorldPoint) -> SIMD3<Float> {
            let p = transform * SIMD4(Float(point.xMeters), Float(point.yMeters), Float(point.zMeters), 1)
            return SIMD3(p.x, p.y, p.z)
        }
        let origin = world(tap.origin)
        let aim = world(tap.center) - origin
        let direction = simd_normalize(aim)
        guard direction.y < 0 else { return .none }
        // Through a window ARKit can invent planes far away. A room ends sooner.
        func hits(_ target: ARRaycastQuery.Target) -> [(range: Float, plane: ARPlaneAnchor, point: SIMD4<Float>)] {
            session.raycast(ARRaycastQuery(origin: origin, direction: direction, allowing: target, alignment: .horizontal))
                .compactMap { hit in
                    guard let plane = hit.anchor as? ARPlaneAnchor else { return nil }
                    let point = hit.worldTransform.columns.3
                    let range = simd_length(SIMD3(point.x, point.y, point.z) - origin)
                    return (0.3...8).contains(range) ? (range, plane, point) : nil
                }
                .sorted { $0.range < $1.range }
        }
        func height(_ plane: ARPlaneAnchor) -> Float { (plane.transform * SIMD4(plane.center, 1)).y }
        let known = frame.anchors.compactMap { $0 as? ARPlaneAnchor }.filter { $0.classification == .floor }.map(height).min()
        func isFloor(_ hit: (range: Float, plane: ARPlaneAnchor, point: SIMD4<Float>)) -> Bool {
            switch hit.plane.classification {
            case .floor: true
            case .none: known.map { abs(hit.point.y - $0) < 0.15 } ?? (origin.y - hit.point.y > 0.6)
            default: false
            }
        }
        if let hit = hits(.existingPlaneGeometry).first { return isFloor(hit) ? .floor(Double(hit.range)) : .furniture }
        // ARKit has seen only part of the floor so far. Beyond that, the depth sensor has to agree.
        guard let depth = frame.sceneDepth?.depthMap,
              let hit = hits(.existingPlaneInfinite).first(where: { isFloor($0) && agrees($0.point, depth, frame.camera) })
        else { return .none }
        return .floor(Double(hit.range))
    }

    private func agrees(_ point: SIMD4<Float>, _ depth: CVPixelBuffer, _ camera: ARCamera) -> Bool {
        let p = camera.transform.inverse * point, k = camera.intrinsics
        guard p.z < 0, CVPixelBufferGetPixelFormatType(depth) == kCVPixelFormatType_DepthFloat32 else { return false }
        let u = (k.columns.2.x - k.columns.0.x * p.x / p.z) / Float(camera.imageResolution.width)
        let v = (k.columns.2.y + k.columns.1.y * p.y / p.z) / Float(camera.imageResolution.height)
        guard (0..<1).contains(u), (0..<1).contains(v),
              CVPixelBufferLockBaseAddress(depth, .readOnly) == kCVReturnSuccess else { return false }
        defer { CVPixelBufferUnlockBaseAddress(depth, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddress(depth) else { return false }
        let x = Int(u * Float(CVPixelBufferGetWidth(depth))), y = Int(v * Float(CVPixelBufferGetHeight(depth)))
        let measured = base.load(fromByteOffset: y * CVPixelBufferGetBytesPerRow(depth) + x * 4, as: Float.self)
        return abs(measured + p.z) < max(0.1, -0.1 * p.z)
    }

    /// The transform from the placed scene to ARKit's world, as this frame knows it.
    private func hold(_ frame: ARFrame) -> simd_float4x4 {
        guard let point = placement.anchorPoint else {
            if let held { session.remove(anchor: held.anchor) }
            held = nil
            return matrix_identity_float4x4
        }
        if let id = held?.anchor.identifier, let anchor = frame.anchors.first(where: { $0.identifier == id }) {
            held?.lock.follow(anchor.transform)
        }
        // Moved by hand: take a new anchor there once it is locked, without a jump.
        let moved = held.map { placement.mode == .locked && simd_distance($0.lock.home, point) > 0.05 } ?? true
        if moved {
            let lock = WorldLock(home: point, sceneToWorld: held?.lock.sceneToWorld ?? matrix_identity_float4x4)
            let anchor = ARAnchor(name: "Model", transform: lock.pose)
            session.add(anchor: anchor)
            if let held { session.remove(anchor: held.anchor) }
            held = (lock, anchor)
        }
        return held?.lock.sceneToWorld ?? matrix_identity_float4x4
    }

    /// Placing a sphere does not move the walls. Only a new or uncertain world makes their proof worthless.
    private func invalidateDisplay(keepWalls: Bool = false) {
        displayed = nil
        displayGeneration &+= 1
        if !keepWalls { opticalPass?.resetForeground() }
    }

    func setActive(_ active: Bool) {
        // SwiftUI may update this surface before the parent permission gate
        // has removed it following a trip to Settings.
        let authorized = AVCaptureDevice.authorizationStatus(for: .video) == .authorized
        apply(activity.setRequested(active && authorized && issue != .failed))
    }

    func recalibrate() {
        guard notice.offerRecalibration else { return }
        // A new ARSession gives an unambiguous world boundary, including for late delegates.
        session.delegate = nil
        session.pause()
        invalidateDisplay()
        placement.reset()
        activity = CameraActivity()
        held = nil
        session = ARSession()
        session.delegateQueue = .main
        session.delegate = self
        issue = nil
        setActive(true)
    }

    private func configureCapture(_ config: ARWorldTrackingConfiguration) {
        var mode = "Default"
        if request4K {
            if let format = ARWorldTrackingConfiguration.recommendedVideoFormatFor4KResolution {
                config.videoFormat = format
                mode = "4K"
            } else {
                mode = "4K unsupported · default"
            }
        }
        if showDiagnostics {
            captureFormat = "\n\(mode) · \(config.videoFormat.framesPerSecond) fps nominal"
        }
    }

    private func report(now: TimeInterval) {
        let current = health.poll(now: now)
        if current != notice {
            if current.reason != .normal { invalidateDisplay() }
            notice = current
        }
        placement.noteTracking(current.reason.rawValue)
        placement.updateTracking(current.reason.status)
        if (showDiagnostics || placement.correctionEnabled) && now >= nextDiagnostic {
            nextDiagnostic = now + 0.5
            if placement.correctionEnabled { placement.landmarkStatus = placement.landmarks.status }
            guard showDiagnostics else { return }
            let sample = health.lastFrame.map { String(format: "%.3f s · %.0f ms old", $0, (now - $0) * 1000) }
            let quality = opticalPass?.quality.rawValue ?? "starting"
            let gpu = pacing.gpuMS > 0 ? String(format: "%.1f ms", pacing.gpuMS) : "n/a"
            let memory = (surface?.device?.currentAllocatedSize ?? 0) / 1_048_576
            let heat = switch thermal {
            case .nominal: "nominal"
            case .fair: "fair"
            case .serious: "serious"
            case .critical: "critical"
            @unknown default: "unknown"
            }
            var capture = captureFormat
            if health.lastFrame != nil, let frame = session.currentFrame {
                let image = frame.capturedImage
                let exposure = String(format: "%.2f ms", frame.camera.exposureDuration * 1000)
                capture += "\n\(CVPixelBufferGetWidth(image))×\(CVPixelBufferGetHeight(image)) · exposure \(exposure)"
            }
            diagnostics = current.reason.rawValue + " · " + (sample ?? "no frame") +
                "\n\(Int(pacing.rate.rounded()))/\(pacing.fps) sent/s · \(pacing.skips) busy · \(quality)" +
                "\nGPU \(gpu) · Metal \(memory) MiB · \(heat)" + grain + capture
        }
    }

    private func awaitFreshFrame() {
        pacing = FramePacing()
        displayClock = DisplayClock()
        invalidateDisplay()
        let now = CACurrentMediaTime()
        health = TrackingHealth(now: now)
        report(now: now)
    }

    private func suspend(_ reason: TrackingHealth.Reason) {
        lab.trace?.event(["event": "suspend", "reason": reason.rawValue, "time": CACurrentMediaTime()])
        lab.stop()
        let now = CACurrentMediaTime()
        health.lose(reason, now: now)
        report(now: now)
    }

    private func apply(_ action: CameraActivity.Action) {
        switch action {
        case .run:
            awaitFreshFrame()
            if cameraPass == nil {
                guard let device = surface?.device, let queue = device.makeCommandQueue(),
                      let library = device.makeDefaultLibrary(),
                      let pass = try? CameraPass(device: device, library: library),
                      let optics = try? OpticalPass(device: device, library: library) else {
                    fail()
                    return
                }
                self.queue = queue
                cameraPass = pass
                opticalPass = optics
            }
            configureStreams()
        case .pause:
            suspend(.interrupted)
            session.pause()
        case .none:
            break
        }
        surface?.isPaused = !activity.rendering
    }

    private func configureStreams() {
        let config = ARWorldTrackingConfiguration()
        config.worldAlignment = .gravity
        config.planeDetection = .horizontal
        extraStreams = lab.enabled && lab.extra
        useDepth = ARWorldTrackingConfiguration.supportsFrameSemantics(.sceneDepth)
        if useDepth { config.frameSemantics = .sceneDepth }
        let withPeople = config.frameSemantics.union(.personSegmentation)
        if ARWorldTrackingConfiguration.supportsFrameSemantics(withPeople) { config.frameSemantics = withPeople }
        placement.occlusionAvailable = !config.frameSemantics.isEmpty
        if extraStreams, useDepth {
            let combined = config.frameSemantics.union(.smoothedSceneDepth)
            if ARWorldTrackingConfiguration.supportsFrameSemantics(combined) { config.frameSemantics = combined }
        }
        let smooth = config.frameSemantics.contains(.smoothedSceneDepth)
        let people = config.frameSemantics.contains(.personSegmentation)
        lab.available = OcclusionBaseline.allCases.filter {
            switch $0 {
            case .depth, .guided: return useDepth
            case .smooth: return smooth
            case .people: return people
            default: return true
            }
        }
        if !lab.available.contains(lab.selection) { lab.selection = .standard }
        lab.streams = (["Camera"] + (useDepth ? ["depth"] : []) +
                       (smooth ? ["smoothed"] : []) + (people ? ["people"] : [])).joined(separator: " + ")
        opticalPass?.resetForeground()
        configureCapture(config)
        session.run(config, options: [])
    }

    private func fail() {
        activity = CameraActivity()
        session.pause()
        surface?.isPaused = true
        suspend(.failed)
        issue = .failed
    }

    func session(_ session: ARSession, didUpdate frame: ARFrame) {
        // Recording only. The gap to encodeTime is how long a delivered image waits for our draw callback.
        guard session === self.session, let trace = lab.trace else { return }
        trace.event(["event": "delivered", "cameraTime": frame.timestamp, "time": CACurrentMediaTime()])
    }

    func session(_ session: ARSession, didFailWithError error: Error) {
        guard session === self.session else { return }
        fail()
    }

    func sessionWasInterrupted(_ session: ARSession) {
        guard session === self.session else { return }
        activity.interrupt()
        if activity.interrupted {
            suspend(.interrupted)
            surface?.isPaused = true
            issue = .interrupted
        }
    }

    func sessionInterruptionEnded(_ session: ARSession) {
        guard session === self.session, activity.interrupted else { return }
        if AVCaptureDevice.authorizationStatus(for: .video) != .authorized {
            setActive(false)
        }
        issue = nil
        apply(activity.resume())
        if activity.rendering { awaitFreshFrame() }
    }

    func sessionShouldAttemptRelocalization(_ session: ARSession) -> Bool {
        session === self.session && !placement.instances.isEmpty
    }

    func mtkView(_ view: MTKView, drawableSizeWillChange size: CGSize) {
        invalidateDisplay()
    }

    private func orientation(of view: MTKView) -> UIInterfaceOrientation? {
        guard let scene = view.window?.windowScene,
              scene.activationState == .foregroundActive else { return nil }

        let orientation: UIInterfaceOrientation
        if #available(iOS 26, *) {
            orientation = scene.effectiveGeometry.interfaceOrientation
        } else {
            orientation = scene.interfaceOrientation
        }
        return orientation == .unknown ? nil : orientation
    }

    func draw(in view: MTKView) {
        guard activity.rendering, let orientation = orientation(of: view) else { return }
        let now = CACurrentMediaTime()
        if extraStreams != (lab.enabled && lab.extra) { configureStreams() }
        let seconds = displayClock.sample(now: now, fps: pacing.fps)
        thermal = ProcessInfo.processInfo.thermalState
        let requested: OpticalPass.Quality
        switch placement.graphics {
        case .auto: requested = pacing.tier == .full ? .high : .compact
        case .performance: requested = .compact
        case .balanced: requested = .balanced
        case .high: requested = .high
        case .ultra:
            // Same 12 MP supersampled surface budget as Android.
            let pixels = view.drawableSize.width * view.drawableSize.height
            requested = !ultraAllocationFailed && pixels * 2.25 <= 12_000_000 ? .ultra : .high
        }
        opticalPass?.quality = fixedQuality ?? (pacing.tier == .fallback ? .compact : requested)
        var busy = true
        var sent = false
        frames.submit {
            busy = false
            guard let commands = encode(in: view, orientation: orientation, seconds: seconds) else { return nil }
            sent = true
            commands.addCompletedHandler { [weak self, generation = displayGeneration] completed in
                let seconds = completed.gpuEndTime - completed.gpuStartTime
                DispatchQueue.main.async { [weak self] in
                    guard let self, self.displayGeneration == generation else { return }
                    self.pacing.recordGPU(seconds: seconds)
                }
            }
            return commands
        }
        if !sent, let trace = lab.trace {
            trace.event(["event": "skip", "time": now, "busy": busy, "health": health.reason.rawValue])
        }
        pacing.tick(now: now, sent: sent, queueFull: busy, thermal: thermal)
        if view.preferredFramesPerSecond != pacing.fps { view.preferredFramesPerSecond = pacing.fps }
        report(now: CACurrentMediaTime())
    }

    private func encode(in view: MTKView, orientation: UIInterfaceOrientation, seconds: TimeInterval) -> MTLCommandBuffer? {
        guard let cameraPass, let opticalPass, let queue, let frame = session.currentFrame else { return nil }
        let now = CACurrentMediaTime()
        let fresh = health.accepts(frame.timestamp, now: now)
        let state = TrackingHealth.Reason(frame.camera.trackingState)
        guard fresh || (state == .normal && health.canRedraw(frame.timestamp, now: now)),
              let descriptor = view.currentRenderPassDescriptor, let drawable = view.currentDrawable,
              let commands = queue.makeCommandBuffer() else { return nil }

        let viewport = CGSize(width: drawable.texture.width, height: drawable.texture.height)
        let sceneToWorld = hold(frame), pose = sceneToWorld.inverse * frame.camera.transform
        var camera = CameraSnapshot(
            timestamp: frame.timestamp, viewport: viewport,
            view: frame.camera.viewMatrix(for: orientation) * sceneToWorld,
            projection: frame.camera.projectionMatrix(for: orientation, viewportSize: viewport,
                                                       zNear: placement.hasNearbyModel ? 0.05 : CameraSnapshot.near, zFar: CameraSnapshot.far),
            imageToDisplay: frame.displayTransform(for: orientation, viewportSize: viewport)
        )

        var visible = [SkylineModel: SphereInstance]()
        var scanFrame: BlueprintFrame?
        if fresh {
            health.receive(state, camera: camera, now: CACurrentMediaTime())
        } else if !camera.hasValidPose {
            return nil
        }
        if health.reason == .normal && health.lastFrame == camera.timestamp {
            placement.noteTracking(health.reason.rawValue)
            // Rebase playback on this first recovered image before sampling it.
            placement.updateTracking(.tracking)
            if fresh && placement.correctionEnabled {
                let t = pose.columns.3
                let sensor = LandmarkPose(rotation: simd_float3x3(simd_quatf(pose)),
                                          position: SIMD3(t.x, t.y, t.z), intrinsics: frame.camera.intrinsics)
                placement.landmarks.update(frame.capturedImage, pose: sensor, timestamp: camera.timestamp)
            }
            if placement.correctionEnabled { camera = placement.landmarks.corrected(camera) }
            let shot = ScanRecorder.Shot(orientation: orientation.rawValue, tracking: state.rawValue,
                                         exposure: frame.camera.exposureDuration,
                                         ev: Double(frame.camera.exposureOffset), thermal: thermal.rawValue)
            scanFrame = placement.scanFrame(camera, image: fresh ? frame.capturedImage : nil, pose: pose,
                                            intrinsics: frame.camera.intrinsics, seconds: seconds, shot: shot)
            for model in SkylineModel.allCases where model != .sphere {
                if placement.instances[model] != nil || placement.model == model {
                    loadFigure(model, commands.device)
                }
            }
            if !placement.aligning, scanFrame?.showBuilding != false {
                visible = placement.instances.filter { $0.key == .sphere || figures[$0.key] != nil }
            }
            if visible.isEmpty || placement.acceptingMarks || placement.mode == .adjusting {
                // The simulator SDK has neither live ARKit nor drawable presentation callbacks.
                #if !targetEnvironment(simulator)
                let selection = DisplayedCamera(camera: camera, orientation: orientation, bounds: view.bounds)
                // Submitted frames can be dropped, or still in flight when the user taps.
                let registration = placement.landmarks.generation
                let alignment = placement.alignmentGeneration
                // Keep the Kotlin scan session on the main actor. Metal only reports a timestamp.
                let record: @MainActor @Sendable (TimeInterval) -> Void = {
                    [weak self, generation = displayGeneration, scanFrame] time in
                    guard let self, self.displayGeneration == generation,
                          time > (self.displayed?.time ?? -.infinity) else { return }
                    self.displayed = (selection, time, registration, alignment, scanFrame)
                }
                drawable.addPresentedHandler { drawable in
                    let time = drawable.presentedTime
                    guard time > 0 else { return }
                    DispatchQueue.main.async { record(time) }
                }
                #endif
            }
        }
        let mode = placement.automaticOcclusion ? lab.mode : .off
        let trace = lab.trace
        let sample = trace?.begin(timestamp: frame.timestamp, fresh: fresh)
        var matte: MTLTexture?
        if (mode == .people || (mode == .standard && !visible.isEmpty) || sample?.detailed == true), frame.segmentationBuffer != nil {
            if matteGenerator == nil {
                matteGenerator = ARMatteGenerator(device: commands.device, matteResolution: .half)
            }
            matte = matteGenerator?.generateMatte(from: frame, commandBuffer: commands)
        }
        var foreground = visible.isEmpty ? nil : input(frame, mode, matte)
        let source: String
        switch foreground {
        case .depth: source = mode == .smooth ? "smoothed" : "depth"
        case .people: source = "segmentation"
        case .camera: source = "camera"
        case .matte: source = "matte"
        case let .layers(people, depth, _):
            source = [people == nil ? nil : "people", depth == nil ? nil : "depth"].compactMap { $0 }.joined(separator: "+")
        case nil: source = visible.isEmpty ? "no sphere" : mode == .off ? "off" : "missing"
        }
        if visible.isEmpty, mode == .standard, health.reason == .normal, !placement.aligning {
            // Prove the walls before the sphere appears. The small segmentation is enough to skip people here.
            var people: MTLTexture?
            if case let .people(mask) = cameraPass.textures(frame.segmentationBuffer.map(Foreground.people), commands: commands) {
                people = mask
            }
            foreground = .layers(people: people, depth: frame.sceneDepth?.depthMap, confidence: frame.sceneDepth?.confidenceMap)
        }
        if let sample {
            sample.fields["mode"] = mode.rawValue
            sample.fields["source"] = source
            sample.fields["tracking"] = state.rawValue
            sample.fields["health"] = health.reason.rawValue
            sample.fields["visibility"] = health.visibility
            sample.fields["sphereSubmitted"] = visible[.sphere] != nil && health.visibility > 0
            sample.fields["models"] = SkylineModel.allCases.filter { visible[$0] != nil }.map(\.rawValue)
            sample.fields["model"] = placement.model.rawValue
            sample.fields["pose"] = placement.pose.rawValue
            sample.fields["turn"] = placement.turn
            sample.fields["animationTime"] = seconds
            sample.fields["encodeTime"] = now
            sample.fields["sceneToWorld"] = sceneToWorld.array
            sample.fields["quality"] = opticalPass.quality.rawValue
            sample.fields["fps"] = pacing.fps
            sample.fields["thermal"] = thermal.rawValue
            sample.fields["correction"] = placement.correctionEnabled
            sample.fields["generation"] = displayGeneration
            sample.capture(frame, camera, orientation, placement.instances[.sphere], matte, cameraPass, commands)
        }
        let seat: Float = placement.pose == .sitting ? 1 : 0
        if let last = sitting, visible[.unit01] != nil, !placement.reducesMotion {
            let step = Float(min(0.1, max(0, now - last.time))) / 1.6
            sitting = (last.amount + min(step, max(-step, seat - last.amount)), now)
        } else {
            sitting = (seat, now)
        }
        let amount = sitting?.amount ?? seat
        let seated = amount * amount * (3 - 2 * amount)
        let draws = SkylineModel.allCases.compactMap { model -> OpticalPass.Figure? in
            guard let site = visible[model], let pass = figures[model] else { return nil }
            return OpticalPass.Figure(pass: pass, site: site, seated: model == .unit01 ? seated : 0)
        }
        let sphere = visible[.sphere]
        if fresh, let light = frame.lightEstimate {
            // 1000 is a well lit scene. Follow it slowly, because the camera adapts too.
            let level = min(1.15, max(0.12, Float(light.ambientIntensity) / 1000))
            if level.isFinite { daylight += (level - daylight) * 0.05 }
        }
        if showDiagnostics || sample != nil {
            let noise = opticalPass.grain.noise.levels, texture = frame.cameraGrainTexture
            let shape = texture.map { [$0.width, $0.height, $0.depth, Int($0.pixelFormat.rawValue), Int($0.textureType.rawValue)] } ?? []
            grain = "\nGrain \(shape) at \(String(format: "%.2f", frame.cameraGrainIntensity)) · noise \(String(format: "%.1f", noise[0]))"
            sample?.fields["grainTexture"] = shape
            sample?.fields["grainIntensity"] = frame.cameraGrainIntensity
            sample?.fields["cameraNoise"] = noise
        }
        do {
            try opticalPass.encode(image: frame.capturedImage, cameraPass: cameraPass, camera: camera,
                                   commands: commands, target: descriptor, sphere: sphere, figures: draws,
                                   display: sphere == nil ? SphereDisplay() : placement.display(at: seconds),
                                   visibility: health.visibility, bloomStrength: Float(placement.settings.bloomStrength),
                                   spill: placement.spill, roof: placement.roof,
                                   markerElevation: markLandmark ? placement.parameters.map { Float($0.elevationOffsetMeters) } : nil,
                                   markerSite: visible[placement.model],
                                   scan: scanFrame?.shaderData, drawing: scanFrame?.drawing, foreground: foreground, mode: mode,
                                   daylight: daylight,
                                   cameraGrain: frame.cameraGrainTexture.map { ($0, frame.cameraGrainIntensity) }, trace: sample)
        } catch SpherePass.Failure.resources where opticalPass.quality == .ultra && fixedQuality == nil {
            if let sample { trace?.cancel(sample) }
            // Discard the incomplete command buffer and retry at native size next tick.
            opticalPass.resetForeground()
            for item in draws { item.pass.shadows.reset() }
            ultraAllocationFailed = true
            return nil
        } catch {
            if let sample { trace?.cancel(sample) }
            fail()
            return nil
        }
        if lab.enabled {
            let rejected = sample?.fields["bound"] as? String == "textureRejected"
            lab.update(now: now, source: rejected ? "texture rejected" : source,
                       tracking: health.reason.rawValue, visibility: health.visibility)
        }
        if let trace, let sample {
            #if !targetEnvironment(simulator)
            drawable.addPresentedHandler { [id = sample.id] drawable in
                trace.event(["event": "present", "id": id, "time": drawable.presentedTime])
            }
            #endif
            sample.fields["commitTime"] = CACurrentMediaTime()
            trace.submit(sample, commands)
        }
        commands.present(drawable)
        return commands
    }

    /// Reading and uploading the figure takes longer than a frame, so keep it off the main thread.
    private func loadFigure(_ model: SkylineModel, _ device: MTLDevice) {
        guard figures[model] == nil, !placement.failedModels.contains(model),
              loadingFigures.insert(model).inserted else { return }
        let generation = placement.alignmentGeneration
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let url = model == .shinji ? Bundle.main.url(forResource: "Shinji-AR", withExtension: "usdz") : FigurePass.bundled
            let loaded = url.flatMap { file in
                device.makeDefaultLibrary().flatMap { try? FigurePass(device: device, library: $0, contentsOf: file) }
            }
            DispatchQueue.main.async {
                guard let self else { return }
                self.loadingFigures.remove(model)
                if let loaded { self.figures[model] = loaded }
                // Assets are reusable, but an old failure must never cancel a new placement.
                else if self.placement.alignmentGeneration == generation { self.placement.rejectModel(model) }
            }
        }
    }

    private func input(_ frame: ARFrame, _ mode: OcclusionBaseline, _ matte: MTLTexture?) -> Foreground? {
        switch mode {
        case .off: return nil
        case .standard:
            // Missing sensors leave the sphere visible. Image changes never hide it.
            guard matte != nil || frame.sceneDepth?.confidenceMap != nil else { return nil }
            return .layers(people: matte, depth: frame.sceneDepth?.depthMap, confidence: frame.sceneDepth?.confidenceMap)
        case .people: return matte.map(Foreground.matte)
        case .camera: return .camera
        default: break
        }
        let depth = mode == .smooth ? frame.smoothedSceneDepth : frame.sceneDepth
        if let depth, let confidence = depth.confidenceMap {
            return .depth(depth.depthMap, confidence: confidence)
        }
        if mode.isDirect || mode == .guided { return nil }
        // Depth devices keep the previous filter's original inputs for comparison.
        if !useDepth, let people = frame.segmentationBuffer {
            return .people(people)
        }
        return placement.occlusionAvailable ? .camera : nil
    }
}

private extension OcclusionSample {
    func capture(_ frame: ARFrame, _ camera: CameraSnapshot, _ orientation: UIInterfaceOrientation,
                 _ sphere: SphereInstance?, _ matte: MTLTexture?, _ pass: CameraPass, _ commands: MTLCommandBuffer) {
        fields["orientation"] = orientation.rawValue
        fields["viewport"] = [camera.viewport.width, camera.viewport.height]
        fields["displayToImage"] = camera.displayToImage.array
        fields["intrinsics"] = frame.camera.intrinsics.array
        fields["rawTransform"] = frame.camera.transform.array
        fields["view"] = camera.view.array
        fields["projection"] = camera.projection.array
        fields["cameraExposure"] = frame.camera.exposureDuration
        fields["cameraEV"] = frame.camera.exposureOffset
        if let sphere {
            fields["sphere"] = [sphere.center.x, sphere.center.y, sphere.center.z, sphere.radius]
        }
        var inputs = [String: [Int]]()
        var rejected = [String]()
        func plane(_ name: String, _ buffer: CVPixelBuffer?, _ format: MTLPixelFormat, _ index: Int = 0) {
            guard let buffer else { return }
            inputs[name] = [CVPixelBufferGetWidth(buffer), CVPixelBufferGetHeight(buffer),
                            Int(CVPixelBufferGetPixelFormatType(buffer))]
            guard detailed else { return }
            do {
                let item = try pass.plane(buffer, index, format)
                commands.addCompletedHandler { _ in withExtendedLifetime(item) {} }
                copy(name, item.texture, commands)
            } catch { rejected.append(name) }
        }
        plane("y", frame.capturedImage, .r8Unorm)
        plane("cbcr", frame.capturedImage, .rg8Unorm, 1)
        plane("depth", frame.sceneDepth?.depthMap, .r32Float)
        plane("confidence", frame.sceneDepth?.confidenceMap, .r8Unorm)
        plane("smooth", frame.smoothedSceneDepth?.depthMap, .r32Float)
        plane("smoothConfidence", frame.smoothedSceneDepth?.confidenceMap, .r8Unorm)
        plane("people", frame.segmentationBuffer, .r8Unorm)
        if let matte { copy("matte", matte, commands) }
        fields["inputs"] = inputs
        fields["rejectedInputs"] = rejected
    }
}
