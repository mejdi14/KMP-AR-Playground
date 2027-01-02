# Build checks

Run the commands from the repository root. This guide records the starter baseline at `05ad6fe` and the subsequent Night Sphere checks. See [the README](../README.md) for the first-run guide and final regression summary.

## Toolchain and targets

- Gradle Wrapper 9.9.3 uses the Azul Java 21 daemon toolchain declared in `gradle/gradle-daemon-jvm.properties`. On the baseline host, OpenJDK 26.0.1 launched the wrapper. The project pins Kotlin 2.5.0 and Android Gradle Plugin 9.3.1.
- Android builds use SDK 37.1, target API 37 and support API 24 and later. Set `sdk.dir` in the ignored `local.properties` if Gradle cannot find the SDK. Gradle can install missing SDK packages when licenses are accepted and the SDK directory is writable.
- The iOS app targets iOS 18.2 and later. The baseline host is Apple silicon with Xcode 26.6 (17F113) and iOS 26.5 device and simulator SDKs. Xcode exposes the `iosApp` scheme. The target's Gradle build phase runs `:sharedLogic:embedAndSignAppleFrameworkForXcode` to build and link the static `SharedLogic` framework for `iosArm64` or `iosSimulatorArm64`.
- For device signing, add `TEAM_ID = YOUR_TEAM_ID` to the optional, ignored `iosApp/Configuration/Local.xcconfig`. The unsigned simulator command needs no signing team. Keep provisioning profiles, signing keys and Android keystores local.

## Commands

```sh
./gradlew --version
xcodebuild -version
xcodebuild -showsdks
xcodebuild -project iosApp/iosApp.xcodeproj -list

./gradlew :androidApp:assembleDebug \
  :sharedLogic:testAndroidHostTest :sharedUI:testAndroidHostTest \
  :sharedLogic:iosSimulatorArm64Test --continue --console=plain

xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp \
  -configuration Debug -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath "$PWD/build/ios-baseline" \
  CODE_SIGNING_ALLOWED=NO DEVELOPMENT_TEAM= build

xcrun swiftc iosApp/iosApp/CameraAccessState.swift \
  iosApp/Tests/CameraAccessStateChecks.swift \
  -module-cache-path build/ios-baseline/CameraCheckModuleCache \
  -o build/ios-baseline/camera-access-checks
build/ios-baseline/camera-access-checks
```

On the baseline host, Gradle's default IPv4 route received a missing-resource response for the AGP 9.3.1 marker while IPv6 reached the published artifact. If that recurs on an IPv6-capable network, run `export JAVA_TOOL_OPTIONS='-Djava.net.preferIPv6Addresses=true'` in the build shell and retry with `--refresh-dependencies --no-daemon` once. The same environment variable reaches Gradle when running the Xcode command.

## Baseline results

- Android debug assembly produced `androidApp/build/outputs/apk/debug/androidApp-debug.apk`. The two Android host test tasks passed three tests total. The KMP iOS simulator task passed two tests. Gradle installed the previously missing SDK 37.1 platform during the successful run.
- The unsigned Xcode build produced `build/ios-baseline/Build/Products/Debug-iphonesimulator/KMPARPlayground.app` and linked the static arm64 simulator framework. The iOS startup change uses the bundle identifier `com.kmparplayground.nightsphere`.
- The restricted execution environment initially blocked the Gradle wrapper lock and simulator service access. Running with normal host access and the IPv6 setting above cleared those baseline build blockers without changing pinned dependencies.

## Device inventory

Use `xcrun simctl list devices available`, `xcrun devicectl list devices`, and `adb devices -l` locally. Keep device identifiers and personal names out of reports and source control. The baseline host had iOS 26.5 simulators for iPhone 17 Pro, iPhone 17e and iPad Pro 11-inch (M5), and one configured Android virtual device. The paired Apple device was disconnected and ADB listed no connected targets. Camera tracking and apartment validation remain pending on physical hardware.

## iOS camera pipeline

From the repository root on an Apple silicon Mac with Metal available, run the synthetic camera checks.

```sh
mkdir -p build/ios-baseline
xcrun swiftc -O iosApp/iosApp/CameraSnapshot.swift iosApp/iosApp/CameraPass.swift \
  iosApp/Tests/CameraPipelineChecks.swift \
  -module-cache-path build/ios-baseline/CameraCheckModuleCache \
  -o build/ios-baseline/camera-pipeline-checks
build/ios-baseline/camera-pipeline-checks
```

The check creates an in-memory 1920 × 1440 two-plane pixel buffer, uses the production Core Video texture bridge and Metal shader, and tests four orientations with a center crop to 16:9 or 9:16. It checks 512 projected colors, a subpixel sensor round trip, lifecycle transitions, and the two-frame GPU limit. The transforms are synthetic. On a device, compare projected landmarks against the camera image through rotation and check interruptions and permission changes.

The camera pass expects [ARKit full-range YCbCr](https://developer.apple.com/documentation/arkit/arframe/capturedimage) and writes display-encoded RGB into a BGRA8Unorm drawable. Geometry should use the same `CameraSnapshot` and depth attachment. To check compilation for device hardware, repeat the unsigned Xcode command with `-destination 'generic/platform=iOS'`.

## Scan replay

`SiteSurveyTest` and `BlueprintScanTest` run the detector on a ray-traced street with a tower, a low building, two lawns with a road between and a window bar in front. They check sizes, that nothing else is claimed, that pieces of different things do not make a building, that the spot stays on the near lawn and off a bench, a road and grass under branches, the order of the scan, fixed outlines, taps, a weak scan, the floor correction and Reduce Motion.

`OpticalChecks.swift` and `androidApp/Tests/replay.py` draw [the same lines and panels](../fixtures/blueprint-drawing.json) through the production shaders and check dimming, lines, labels, an object in front and both reveals. The Android replay compares its frames with `optical.scan-blueprint`, `optical.scan-grow` and `optical.scan-fade` under `build/skyline-replay/` when the Metal check has written them, with a limit of one mean absolute RGB code.

## iOS world-lock and visual replay

On Apple silicon, build the iOS simulator app above, boot one iOS simulator, and run from the repository root.

```sh
SIMCTL_CHILD_MTL_DEBUG_LAYER=1 iosApp/Tests/replay.sh
```

This compiles and runs both the world-lock and optical checks against the production shaders. Set `SIMULATOR_UDID` if more than one simulator is booted. The runner passes `Sphere.metal`, the `first-frame.bgra` output path and `fixtures/skyline-replay.json` to the world-lock executable, in that order. All output stays under ignored `build/skyline-replay/`. With FFmpeg installed, open `review.png` for 16 native-resolution crops. Read each row left to right.

| Row | Contents |
| --- | --- |
| 1 | Unfiltered opening, gaze and blink, then the composited stepped roof |
| 2 | Visor and spin at 11, 19, 26.75 and 28 s |
| 3 | Forms at 31, 35, 39 and 43 s |
| 4 | Return to blue, fade, dark loop and wake at 54, 59, 60 and 60.7 s |

Both platforms can replay [the ten synthetic poses](../fixtures/skyline-replay.json) with the [shared conventions](COORDINATES.md). Use top-left drawable pixel intrinsics, monotonic seconds, world position in meters and camera-to-world quaternion `xyzw`. Place once at `tap` on frame one. The independent double-precision reference used a normalized pinhole ray and a 0.3 rad Y rotation for a fixed center of (−51.071069, 23.792165, −499.652775) m. For each pose subtract its position, undo the rotation and apply the pinhole equations. Compare with the stored `center` even outside the viewport. The behind-camera frame has a null center. Both away frames must be empty and the unanimated return must be byte-identical to the initial frame.

The check runs the Swift tap conversion, the shared placement flow including the control parameter updates, and the Metal pass. It verifies canceling the first placement, restoring a previous lock, refusing placement changes while locked, rejecting invalid adjustments and placing again after reset. It compares projected world centers, analytic shell tangents and projected base bounds with a 1 px tolerance through shake, yaw, roll, a 30 cm lateral move, a pan out of view and a return. It uses synthetic calibration. The iPhone presentation callback, live camera agreement and drift relative to real landmarks still require device tests.

The same command saves `first-frame.above.bgra`, `first-frame.below.bgra` and `first-frame.blackout.bgra` beside the initial frame. Inspect the continuous curved gradient, top edge of the projecting lip and closed underside. The check samples the blue crown, cyan edge and recessed facade, verifies opaque blackout coverage and tests uniform half-opacity during recovery from three elevations.

On the iOS 26.5 simulator with Metal validation enabled, the ten-pose replay measured a maximum center error of 0.002 px and maximum unfiltered silhouette error of 0.517 px (both rounded up). The return matched the initial frame byte for byte. The optical check reduced the number of clipped blue samples from 1,226 to zero and retained 67 green levels across the upper gradient. The high and balanced tiers now soften the inner edge of the spherical silhouette using the viewing ray's distance to the center. Across row 346, columns 960–982 with bloom disabled, the largest adjacent blue-channel step fell from 200 to 32 on the 0–255 scale. This is a deterministic rendering check. Live registration and frame pacing are separate device tests.

The shell uses local +Z toward the placement origin on the horizontal plane, +Y up and +X toward the original viewer's right. The shared SphereProfile sets the shell cut at −0.36 radii. The plinth extends another 0.0586 radii to give the entire building a height of 366/516 of its diameter. In `SpherePass.encode`, `SphereDisplay.emission` controls the light independently of tracking visibility. The default unfiltered draw uses one indexed mesh. Partial tracking fades add a depth-only draw so overlapping surfaces blend once.

## Blue character checks

The shared tests above sample `CharacterAnimation` at 24, 30, 60 and 120 fps with dropped frames, pauses, restarts and five loop boundaries. Each successful placement starts a 0.48 s wake. The 12 s gaze cycle continues at full brightness across the wrap. A session interruption freezes the last sample until the first usable camera frame after resume.

The world-lock command also compares the animated shell against the unlit silhouette, checks eye widths and heights, and compares the opening frame with the same pose three loops later. Look beside the original frame for these 1920 × 1080 BGRA8 outputs.

| Suffix | Seconds | Expected |
| --- | ---: | --- |
| `.open.bgra` | 0.70 | Rightward gaze, narrower far eye |
| `.blink.bgra` | 1.56 | Two short closed lids |
| `.happy.bgra` | 3.35 | Paired arches |
| `.front.bgra` | 4.10 | Nearly symmetric upright eyes |
| `.squint.bgra` | 5.20 | Tilt and unequal squint |
| `.turn.bgra` | 6.70 | Far eye hidden behind the curved shell |

For example, view the opening with `ffplay -f rawvideo -pixel_format bgra -video_size 1920x1080 -loop 0 build/skyline-replay/first-frame.open.bgra` if FFmpeg is installed. On hardware, watch the full cycle while panning and after an interruption. Only the expression should rotate in the building's frame. Confirm that adjusting or locking the placement keeps the animation running.

## iOS placement controls

Open the previews in `SkylinePlacementPreview.swift` for interactive synthetic aim, landscape adjustment, clean and large-text locked views. The previews run the same SwiftUI controls and shared placement state as the camera screen.

On iPhone, choose **Skip Scan**, wait for the reticle, then tap the ground or choose **Place at Center**. Sphere locks at once and opens **Clean View**, where only **Change** shows. After a scan, **Change** appears when the reveal ends. Verify that tapping elsewhere leaves the placement fixed. Choose **Change**, scroll the wheel, and check that **Choose** switches the animation while the close button and the empty background do not. Touch and hold the camera for 0.6 seconds to return to the controls. Choose **Unlock** to edit the placement and **Cancel** to restore the previous lock. Unit-01 and Shinji still wait for **Lock**. With only a figure placed, **Clean View** keeps **Show Controls** at the bottom right. Briefly cover the camera in **Clean View** and check that only the tracking guidance appears, then **Change** returns. Confirming **Reset** clears the placement and starts a fresh scan when tracking is ready.

Run the flow in portrait and landscape with VoiceOver, larger accessibility text and Reduce Motion. At large text sizes, scroll the adjustments while the Lock and Cancel buttons stay available. The placement controls use the `placement.` accessibility identifier prefix.

## iOS tracking and recovery

The world-lock command also exercises ARKit reason mapping, invalid camera matrices, out-of-order and stalled timestamps, darkness, interruption, relocalization, failure, reset and recovery opacity. Pass `-SkylineTrackingDiagnostics` as a launch argument to show the current reason, camera timestamp and frame age at up to two updates per second. Diagnostics are off by default.

On an iPhone, lock a landmark, then move quickly, aim at a blank dark area and return. Check that the camera continues during limited tracking, the sphere disappears and the guidance changes. Pause and resume the app at the same spot. Frame the original landmark to help ARKit relocalize. Confirm the lock returns at the same landmark. After eight seconds without reliable tracking, **Recalibrate** offers a fresh session. A session failure offers it immediately. Starting that session clears the placement and requires choosing the landmark again. The ordinary **Reset** control only removes the placement.

Verify live timestamp age, recovery time, projection and landmark drift on hardware. Synthetic camera samples exercise the recovery policy independently of real-world ARKit performance.

## iOS optical response

The camera uses full-range BT.601 conversion and treats the resulting SDR values as display sRGB. This is a working approximation, without per-device camera color calibration. The sphere's authored extended-sRGB palette is decoded to linear sRGB in an RGBA16Float target with independent coverage. Only the building feeds the soft-threshold bloom pyramid. The final pass applies lens softness, distance-dependent airlight and a soft shoulder to the building, combines glow and recovery in linear light and encodes once for the BGRA8Unorm drawable. Camera pixels outside the effect bypass the transfer functions. No frame history or automatic exposure is applied.

Automatic quality starts at high. Pin a tier for comparisons using a launch argument. `-SkylineOptics high` uses 1/8 and 1/32 scale bloom. `-SkylineOptics balanced` uses 1/8 and 1/16 and skips lens softness. `-SkylineOptics compact` uses the balanced filters with a two-thirds-size HDR building on each axis. `-SkylineOptics off` draws the unfiltered building directly for comparison. Shared bloom strength zero bypasses the pyramid while retaining highlight rolloff. Tracked textures are reused on one queue and resized with the depth target. Profile the actual cost on iPhone.

The replay script runs the production Metal passes on a synthetic 1920 × 1080 camera with an `optical` output prefix. To run just those passes after the simulator build with one simulator booted, use the following command.

```sh
xcrun --sdk iphonesimulator swiftc -Onone -target arm64-apple-ios18.2-simulator \
  -sdk "$(xcrun --sdk iphonesimulator --show-sdk-path)" \
  -F sharedLogic/build/bin/iosSimulatorArm64/debugFramework \
  -framework SharedLogic -framework UIKit -Xlinker -dead_strip \
  iosApp/iosApp/{CameraSnapshot,ScanCamera,ScanRecorder,BlueprintPass,CameraPass,SpherePass,SpillLighting,OcclusionTrace,ForegroundFilter,WallFilter,RoofMask,OpticalPass,FigurePass,FigureRig}.swift \
  iosApp/Tests/OpticalChecks.swift -o build/ios-baseline/optical-checks &&
xcrun simctl spawn booted "$PWD/build/ios-baseline/optical-checks" "$PWD/iosApp/iosApp" "$PWD/build/ios-baseline/t11"
```

This checks all four tiers, the gradient, clipping, bright camera lights, blackout, half recovery, quarter-pixel pans, a large pan and an exact return. The optional final path prefixes the `.off`, `.high`, `.balanced`, `.zero`, `.dark` and `.pan` BGRA8 files. Inspect them using the FFmpeg command above. Verify the glow width, edge stability and lens match on a real night scene separately.

`checkLayers` in the same file covers the automatic people and wall mask on synthetic pictures. It checks false near depth, exposure changes, wall parallax, walls proven before the sphere appears, turning back without a strip left over the city, plain sky against plain plaster, a straight frame edge from lumpy depth, a partly detected hand, fingers LiDAR is unsure about against garden and blue sky, and release after a held hand leaves. It needs only Metal, so it also runs as a native Mac program with stand-ins for the shared Kotlin types. Compile that with `-Onone -enforce-exclusivity=checked` and run it with `MTL_DEBUG_LAYER=1`. A pass does not establish how the mask behaves with live ARKit data on a phone.

## Local illumination

### Automatic nighttime lighting

After building the shared framework and running the Android unit tests, use an arm64 simulator and the Android SDK's SwiftShader installation.

```sh
SIMCTL_CHILD_MTL_DEBUG_LAYER=1 iosApp/Tests/replay.sh --street
python3 -B androidApp/Tests/street.py
python3 -B tools/night_spill_study.py
```

In the matched scene, a sphere 500 m away has an 80 m radius. The uniform camera image starts at code 24, spill is 25% and bloom is zero. The measured blue channel at the same two viewing rays was identical on Metal and both SwiftShader color formats.

| Sample in the 1920 × 1080 reference | Metal | GLES RGBA16F | GLES RGBA8 |
| --- | ---: | ---: | ---: |
| Ground at (960, 640) | 48 | 48 | 48 |
| Façade at (1230, 500) | 33 | 33 | 33 |

These are synthetic checks. On a phone, scan a wall with visible edges, place the sphere off to one side and set Bloom to zero. Compare Spill at 0% and 25% during the blue and amber cues. Pan, take a small sideways step, then return. Check for light leaking onto the sky, people, self-lit signs and buildings behind blockers. Repeat in daylight and after restoring a daylight preset at night. Check heat and frame time with multiple visible walls. The Android dusk thresholds (0.18–0.46 ARCore pixel intensity) and iOS scene-brightness response need field calibration.

### Manual adjustments

With the sphere locked, open **Lighting** on iPhone or choose **Façade** or **Pavement** directly on Android. Tap the surface or aim the reticle and use the center control. A second tap moves only the selected area. Scroll to adjust width and height in degrees and estimated distance in meters. Keep the outline inside the surface. Marking one surface replaces automatic lighting for that category. Clear the mark to restore automatic lighting. Choose **Done** to hide the outline. Spill and bloom are independent percentage controls. Reset clears the areas and retains strengths.

Each area uses a tangent plane normal to its original selection ray, with up derived from gravity. Its initial range matches the sphere's placement distance. Changing range keeps the original angular size while changing parallax. The GPU projects both axes and center, then inverts their X/Y/W matrix to locate each camera pixel in the patch. It rejects negative depth, feathers the edges, favors the side nearest the sphere, and takes the stronger response where areas overlap. Camera brightness and color approximate reflectance. Deep shadows and bright signs are protected. This is a manual approximation. It cannot recognize sky inside a misplaced region or reconstruct a sloping street.

The pavement also receives a soft contact shadow and a brighter reflection in front of the sphere. The renderer projects a horizontal plane through the base each frame and measures distance from the footprint in sphere radii. The marked pavement limits the effect. Moving the region does not move the building’s footprint. During blackout the emitted light disappears and the contact shadow remains. Set spill to zero to disable both. The Metal and OpenGL replays test this with a gray receiver and a foreground roof. The Metal test also checks a 90° camera roll.

The shared `DisplayPalette` supplies linear RGB. `SphereDisplay.palette` and `emission` drive the building and both patches in one frame. Blue is the live character default. The optical fixture above also writes `.blue`, `.violet`, `.amber` and `.blackout` BGRA8 files with the same marked synthetic wall and pavement at 65% spill. It checks protected pixels, existing texture, independent bloom, blackout, half visibility and a patch overlapping the opaque shell. A uniform background isolates the projected boundaries through yaw, roll, a 30 cm translation, a pan behind the camera and an exact return. The world-lock fixture checks the editing flow. On hardware, verify the outline follows real landmarks through rotation and a short step, including during tracking recovery, and tune the range before judging reflected color.

## Foreground roof calibration

Lock the sphere and choose **Roofline**. Tap corners in order from one end of the roof to the other, or pan to each corner and choose **Mark at Center**. The first point shows a marker. Each subsequent point adds a segment. Two taps at the same horizontal direction but different heights form a step. Only the span between traced corners hides the sphere, so extend the ends past its glow. Keep the trace on the actual foreground.

Choose a numbered point from **Edit** to highlight it in orange. Tap its new location or use **Remove Point**. A move returns to adding points. **Distance** sets the estimated range in meters for the whole trace when released. Walk a short distance sideways and adjust if the edge slides against the roof. **Undo** reverses up to 32 changes including **Clear Roof**. **Done** hides the guide. Tracking loss closes the editor and preserves the trace until tracking recovers. Reset and recalibration discard it.

The shared `NightSphereExperience.roofline` stores up to 32 ordered `RoofVertex` pairs of original tap origin and world position. Range defaults to 100 m and accepts 5–2000 m. It affects parallax only. This manual mask assumes the traced surface is in front, with no LiDAR requirement. A single range approximates a façade and will drift for multiple buildings at very different distances. For local presets, transform **both** points of each pair into the realigned world, validate with `RoofVertex.create` and `Roofline.create`, then use `setRoofline` while locked.

The GPU projects each segment with the world-down direction at infinity as its third vertex, then clips before perspective division. Four-sample coverage is resolved into a single-channel visibility texture. Hidden light is removed before bloom and the final pass gates the building, glow and spill together. Effects-off uses the same visibility with a depth prepass. There is no mask draw with fewer than two corners.

Run the shared, world-lock and optical checks above. The optical command writes a synthetic stepped roof to `build/ios-baseline/t11.roof.bgra` when given the example prefix. To check Metal API validation, prefix its `xcrun simctl spawn` command with `SIMCTL_CHILD_MTL_DEBUG_LAYER=1`. The checks cover partial pixels, hidden shell and bloom, protected foreground pixels, tracking fade, viewport crossings, roll, aspect change, a 30 cm translation, two proxy ranges and the editing guide. On a phone, also check a steep downward view, stepped roofs, panning away and back and recovery after interruption against real edges.

## Landmark alignment and optional drift correction

For a visible offset, choose **Realign Landmark** while locked. The building disappears to expose the original tap target. Tap that landmark again or choose **Use Center**. Cancel keeps the existing calibration. Entering this mode turns automatic correction off. Keep the camera close to the original viewpoint. A single tap cannot recover an unknown translation across a room. Check the roofline and spill after each move.

Shared `NightSphereExperience.calibration()` captures the placement, roofline and both light recipients. `SkylineCalibration.realigned(selection)` moves the original tap origin to the new eye, maps the original ray onto the selected ray using gravity to resolve roll, and reapplies the saved world-up elevation. It transforms every roof and spill origin and endpoint before returning a validated scene. A failed transform returns null. `NightSphereExperience.realign(selection)` applies it to a live lock and clears obsolete roof undo history. Use the same transform on saved data before showing a restored scene in a fresh session.

**Landmark correction · Beta** starts off. Enable it after locking and framing a broad, stationary skyline with the phone near level. Block indoor reflections. The initial reference assumes correct alignment. The status shows the number of agreeing patches and the magnitude of the applied offset in milliradians. Zero matches holds the last accepted correction. Turn the switch off to discard all templates and return to unmodified tracking. Unlocking, resetting or recalibrating also clears them.

The iOS tracker borrows one raw Y plane at most four times per second on a serial worker. It keeps only normalized patches in memory. It never uses the rendered building, saves camera images or queues AR frames. A gravity-aligned grid samples up to 24 areas near the horizon. Reprojecting each ray with the current sensor intrinsics and orientation compensates for pan and roll. Low contrast, clipping, indistinct correlation peaks and inconsistent movement reject patches. At least eight inliers spanning the grid and 60% of reference patches must agree. Two consistent measurements are required. The maximum yaw/pitch correction is 8 mrad total and 0.45 mrad per update. The current camera still responds every frame. All geometry and tap rays share the same corrected view.

Tracking loss, rapid rotation or stale results interrupt updates. Beyond 45 cm from the reference eye the estimate is held because the model assumes distant scenery. Repeated patterns, nearby surfaces or reflections dominating the whole view can still cause errors. There is no object classifier. Use manual realignment if the scene swims, stays offset or offers too few reliable patches.

Run the shared and world-lock checks above, plus the synthetic raw-frame check on macOS.

```sh
xcrun swiftc -O -module-cache-path build/ios-baseline/CameraCheckModuleCache \
  iosApp/iosApp/{LandmarkRegistration,CameraSnapshot}.swift iosApp/Tests/LandmarkChecks.swift \
  -o build/ios-baseline/landmark-checks
build/ios-baseline/landmark-checks
```

The test first measures a known injected pose error, then compares the same trajectory with registration. It renders a deterministic textured plane at infinity at 960 × 540 and samples 4 Hz for 60 s. It injects a gradual 6 mrad yaw bias, sinusoidal pitch bias, hand rotation, exposure changes, a moving strip and four seconds out of view. Each corrected error uses the **previous** result. The return is the first visible frame after the pan. Of 225 visible samples, 224 supplied accepted matches after the initial reference.

| Synthetic result, px at 1920 width | Median | 95th percentile | Return |
| --- | ---: | ---: | ---: |
| Injected error before correction | 5.56 | 7.91 | 8.96 |
| Optional correction | 0.17 | 0.27 | 1.23 |

Separate checks cover darkness, periodic texture, partial coverage, a reflection moving independently of the world, translation, dropped and stale work, reset and the rate limit. The world-lock suite checks the corrected view at a translated, rolled camera, displayed tap round trips and manual alignment cancellation.

Real apartment performance remains unverified. On iPhone 15 Pro repeat the same 60 s handheld route with correction off and on, first with interior lights off and then on. Measure the offset from a fixed feature beside the rim in each visible frame relative to the starting offset. Include a 30 cm step, ordinary shake, a rapid pan away and immediate return. Record the median, 95th percentile, final drift, first return error, time without matches and any visible jumps. Multiply pixel distances by 1920 divided by the observed frame width. Repeat after interruption and with passing traffic. Keep private captures local and outside Git.

## Local skyline preset

With the placement locked, open **Local Preset → Save Preset**. There is one slot. Saving over it asks for confirmation. The preset includes the original tap ray, placement dimensions, appearance, bloom and spill strengths, reduced-motion setting, roofline and both light recipients. The iOS app writes it atomically under its private Application Support directory and excludes that directory from backup. Camera imagery and landmark correction templates stay in memory.

On a repeat visit, stand near the original viewpoint and choose **Local Preset → Restore Preset** after tracking is ready. Tap the original landmark or aim at it and choose **Use Center**. The app waits for a new tracked camera frame and applies the saved calibration only after the tap succeeds. A successful tap locks the scene immediately. **Cancel** or a tracking interruption ends that restore and leaves the previous placement available. **Delete Preset** removes the saved copy after confirmation. The current lock remains available until reset. **Reset** clears the current scene and leaves the saved copy available.

`SkylinePresetCodec` owns the bounded version 1 JSON format. It rejects malformed and unsupported versions, including mismatched ranges in the placement or roof. Invalid files can be deleted or replaced. Native hosts store the UTF-8 data with an atomic replacement. Call `NightSphereExperience.capturePreset()` while locked and `restorePreset(preset, selection)` with a current, reliably tracked landmark selection. The shared restore also reapplies the saved appearance and settings. The manual alignment assumes a similar viewpoint and cannot recover a large translation from a single ray. Check the foreground edges and light recipients after returning.

Run the shared tests above and the preset suite after building the iOS simulator app.

```sh
xcrun --sdk iphonesimulator swiftc -Onone -target arm64-apple-ios18.2-simulator \
  -sdk "$(xcrun --sdk iphonesimulator --show-sdk-path)" \
  -F sharedLogic/build/bin/iosSimulatorArm64/debugFramework \
  -framework SharedLogic -framework UIKit -Xlinker -dead_strip \
  iosApp/iosApp/{CameraSnapshot,ScanCamera,ScanRecorder,BlueprintPass,CameraPass,LandmarkRegistration,OcclusionTrace,ForegroundFilter,WallFilter,RoofMask,SkylinePlacement,SkylinePresetStore,SpherePass,SpillLighting}.swift \
  iosApp/Tests/PresetChecks.swift -o build/ios-baseline/preset-checks
xcrun simctl spawn booted "$PWD/build/ios-baseline/preset-checks"
```

The simulator suite uses synthetic taps and an isolated temporary directory. It covers opening without a capture, loading in a new controller, cancellation and tracking loss during alignment, a new world origin, a partial staging write, successful replacement, malformed and old files, and deletion. Repeat the on-screen flow on an iPhone by closing the app after a save, reopening it, manually realigning from the same spot and verifying the roof and lighting on the actual skyline.

## Minute show and playback

Lock a placement. Open the **Blue Character** selector and choose **Light Show · 1 min**. Switching modes, restoring a preset or choosing **Restart** starts playback at the wake. **Pause** holds the display and its lighting while the camera continues tracking. **Resume** rebases on the next tracked display tick. A manual pause survives an app interruption. The preset stores the style and the app’s **Reduce Motion** choice. iPhone Reduce Motion always takes precedence. It restricts gaze, removes roll and spin, and uses static forms with color fades. The default **Blue Character** loops its gaze continuously after waking once.

Run the shared, world-lock and optical checks above. The world-lock suite compares alpha coverage with the dark shell, checks the rear meridian during the spin, and exercises playback and motion preferences. The optical suite writes additional 1920 × 1080 frames with names like `t11.show-29.5.bgra`. Compare the visor at 11, 19 and 25 seconds, the transition at 26.75, 28 and 29.5, the droplets at 31, 35, 39, 43 and 50, and the return at 54, 56.5, 59, 59.99, 60 and 60.7. The synthetic façade and pavement should change color in step. The blackout remains opaque, and 60.7 repeats the 0.7-second frame.

Both native renderers can sample the same `CharacterAnimation(seed = 14)` on the monotonic display timeline in seconds. Set `style` and `reducedMotion` on change. Each sample exposes the eye pose and opacity, visor/streak/form weights, monochrome weight, spin radians, drift seconds and linear RGB cue. Use the same RGB and emission for spill. The original procedural material uses three rotating distributions of spherical caps, with 42, 36 and 18 static seeds in one 1,536-byte Metal buffer. No movie frames, image textures or external assets are required. Check thermal load and frame pacing on hardware, especially with a large on-screen sphere during the overlapping forms.

## iPhone qualification

The iOS renderer requests 60 fps. Two consecutive one-second windows below 90% of the requested submissions, above two busy-queue skips or above 15 ms mean GPU work reduce the HDR building and blur cost. Another two overloaded windows request 30 fps. A fair thermal state selects compact rendering. Serious or critical heat goes straight to 30. A 30 Hz camera can still support 60 Hz sphere animation while its pose and image stay current. Ten healthy nominal windows restore one step at a time. Resuming clears old timing samples. Explicit `-SkylineOptics` overrides keep their quality while pacing still adapts. Camera, tap, roof and final composition remain at drawable resolution.

Run from the root after the simulator build. Keep Metal validation off for profiling.

```sh
xcrun swiftc -module-cache-path build/ios-baseline/CameraCheckModuleCache \
  iosApp/iosApp/FramePacing.swift iosApp/Tests/FramePacingChecks.swift -o build/ios-baseline/pacing
build/ios-baseline/pacing
python3 -B iosApp/Tests/test_landmark_residuals.py
SIMCTL_CHILD_SKYLINE_PROFILE=1 iosApp/Tests/replay.sh
```

**Observed locally.** Unsigned Debug simulator and iOS builds passed. The iOS 26.5 simulator ran the production shaders with Metal validation including full and compact roof boundaries, portrait resizing, a subpixel marker check and a return to high. Synthetic tests exercised interruption, recovery, timing pressure and thermal transitions. An optimized offscreen run measured 61 samples from 35–45 s after five warmups at 1920 × 1080 with a 350 m diameter at 500 m. Median / nearest-rank p95 elapsed time was 2.29 / 4.58 ms high and 0.91 / 0.99 ms compact. This includes shared animation, encoding and a synchronous GPU wait, excluding readback, ARKit and display. Simulator GPU timestamps and zero allocated-byte counters cannot establish phone performance.

**Pending on iPhone 15 Pro.** The latest local device build signed successfully. The iPhone was left unchanged. Live camera tests and apartment measurements remain pending. Follow [the field protocol](IPHONE_FIELD_CHECK.md) before treating frame rate, tracking or thermal behavior as verified.

## Android camera startup

The Android app is AR Required for Google Play device filtering. Sideloaded devices without compatible ARCore or OpenGL ES 3 show the unsupported screen. On supported devices, **Open camera** leads to the camera permission explanation. After an ordinary denial, **Allow camera** requests permission again. When Android suppresses the prompt, **Open Settings** opens the app’s permission settings. Returning with permission granted continues setup. ARCore can then prompt to install or update Google Play Services for AR. Declining returns to **Try again**. The notice screen links to Google’s privacy policy. [ARCore setup](https://developers.google.com/ar/develop/java/enable-arcore), [Android permission guidance](https://developer.android.com/training/permissions/requesting), [ARCore privacy requirements](https://developers.google.com/ar/develop/privacy-requirements)

```sh
JAVA_TOOL_OPTIONS='-Djava.net.preferIPv6Addresses=true' ./gradlew \
  :androidApp:assembleDebug :androidApp:testDebugUnitTest \
  :sharedLogic:testAndroidHostTest :sharedUI:testAndroidHostTest \
  -Pkotlin.compiler.execution.strategy=in-process --console=plain
```

The Android host tests exercise the permission decisions and the shared control flow through the native host state. On a device, start from a fresh install and check denial, repeated denial, Settings recovery, canceled service installation, background and foreground, and rotation after a lock. A host test run does not exercise Android’s system dialogs or the camera.

### Android world-lock replay

After the Android host tests above, run the following command on macOS with the Android SDK emulator package installed. Set `ANDROID_HOME` if the SDK lives outside `/opt/android-sdk`. This loads SwiftShader from `emulator/lib64/gles_angle` directly and requires no running emulator or camera.

```sh
python3 -B androidApp/Tests/replay.py
python3 -B androidApp/Tests/shutter.py
```

The JVM test reads `fixtures/skyline-replay.json` and exports the production mesh, matrices and GLSL under `androidApp/build/skyline-replay`. The runner links both shader pairs, draws the building offscreen with depth and back-face culling and writes `lock.png`. On the 1920 × 1080 fixture the ten poses passed with peak center error 0.004 px and silhouette error 0.541 px. The iOS checks measured 0.002 px and 0.517 px respectively against the same targets. Both away and behind views were empty. The unanimated return matched the initial pixels exactly. The Android tests also exercise a shifted and rotated reference, stale taps, reset, interrupted tracking and portrait projection.

Device checks remain pending. Verify camera crop and tap alignment in both orientations, including a 180° flip. Pan away and return, cover the lens, resume after backgrounding, clear the reference and repeat the motion and lighting route in the [field protocol](IPHONE_FIELD_CHECK.md#android-field-pass). The offscreen check links the external camera shader without sampling a live stream.

### Android materials and optical replay

The same Android host test and `python3 -B androidApp/Tests/replay.py` commands above export and replay the animation samples from `OpticalChecks.swift`. The replay now also needs NumPy. Run `iosApp/Tests/replay.sh` first on a booted iOS simulator for the optional Metal pixel comparison. Both use a synthetic 1920 × 1080 camera, 1,200 px focal length, 500 m range, 160 m diameter, seed 14, bloom 0.35 and spill 0.65. Inspect `androidApp/build/skyline-replay/review.png` in row order.

- The seven rows show 0, 0.7, 1.26, 1.55 / 3.4, 4.77, 9.5, 11 / 11.9, 13.5, 18.1, 19 / 25, 26.75, 28, 29.5 / 31, 35, 39, 43 / 50, 54, 56.5, 59 / 59.99, 60, 60.7 seconds and the opening behind a roof.
- The high tier matched 25 available Metal samples with worst per-frame mean absolute error 0.075 RGB codes in the 420 × 380 shell crop. Small differences are consistent with filtering and precision. The blink and smile are extra Android samples. The replay checks blackout opacity, loop equality, independent bloom, cyan and amber spill, protected pixels and the roof mask. Host tests exercise pause, restart, tracking interruption and editing state.
- At up to 1920 × 1080 pixels with renderable RGBA16F the renderer uses four bloom levels and lens softness. Larger drawables use two-thirds shell resolution and three levels. Devices without renderable half floats also use compact rendering and store square-root encoded radiance in RGBA8, with less precision and up to four times reference white. The camera, 4× multisampled roof, guide overlays and spill stay at display resolution. The camera texture supplies display-encoded RGB. Only the virtual display feeds bloom.

SwiftShader runs the exported production GLSL with a synthetic camera texture. Live external texture conversion, memory pressure, device-specific shader and framebuffer behavior, EGL recreation during interruptions, motion smoothness and sustained frame rates remain pending on ARCore hardware.

### Android controls and local recovery

Run the Android Gradle checks above. AndroidArHostTest covers support and permission decisions, rejected taps across rotation and timeout, editor changes, interrupted correction, fresh-world restore, replacement, partial writes, malformed data and deletion. The host tests simulate a fresh state holder and file, without launching an Activity or rendering Compose.

On a supported phone, choose **Aim manually**, tap a recognizable landmark or use the center crosshair, adjust the sliders and **Lock**. Verify that tapping the view leaves the lock unchanged. **Unlock** edits the dimensions and elevation. **Cancel** restores the last lock. **Realign** hides the scene until you tap the *original* landmark, before elevation changes. **Clean view** exits by tap or Back. Under **Display**, check both styles, pause, restart, system animation removal and separate bloom and spill.

Trace roof corners in order. **Previous** or **Next** selects one to move on the next tap, then tapping appends again. Set approximate range for parallax. Use **Façade** and **Pavement** to mark nearby surfaces and size their light patches. **Done** ends editing. The ARCore local reference is session-specific. There is no automatic landmark matching. **Preset** saves one private calibration with no images in the app’s no-backup directory. Restore requires a new tracked landmark tap. **Clear** resets the live world only. **Preset → Delete** removes the file.

Pending device checks include TalkBack, large fonts, portrait and landscape layouts, permission changes in Settings, unsupported-device screens, background interruption, process death with a saved skyline, and actual tracking and alignment outdoors or through glass.
