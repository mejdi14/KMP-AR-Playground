# Night Sphere

Place a luminous spherical building in the live nighttime skyline. The continuous **Blue Character** and the one-minute **Light Show** share the same locally tracked placement. iOS uses SwiftUI, ARKit and Metal. Android uses Jetpack Compose, ARCore and OpenGL ES. Kotlin Multiplatform shares placement, calibration, settings and animation in `sharedLogic`.

## Run on iPhone 15 Pro

1. On a Mac with Xcode and the Gradle toolchain, open `iosApp/iosApp.xcodeproj`. Use the `iosApp` scheme. The minimum deployment version is iOS 18.2. Live use requires a physical iPhone with ARKit world tracking and Metal.
2. Add your Apple account in Xcode. Set `TEAM_ID = YOUR_TEAM_ID` in the ignored `iosApp/Configuration/Local.xcconfig`, substituting your team ID. The target uses automatic signing. If your team needs a unique bundle identifier, set `PRODUCT_BUNDLE_IDENTIFIER` in that same file. Keep signing overrides and identities local.
3. Connect the iPhone, follow the device and Xcode prompts to trust and prepare it for development, select it as the run destination, and press **Run**. Xcode builds the Kotlin framework through the Gradle wrapper.
4. Choose **Allow Camera** and grant access. If you previously denied it, enable Camera for Night Sphere in iOS Settings, then return to the app. A simulator can display the unsupported-device screen and run the render replay.

## Run on Android

Use an ARCore-supported phone running Android 7.0 (API 24) or later with OpenGL ES 3 and Google Play Services for AR. The build uses Android SDK 37.1 and the Gradle wrapper's Azul Java 21 daemon toolchain. Configure the SDK with Android Studio or set `sdk.dir` in the ignored `local.properties`.

Connect the phone with USB debugging enabled and accept its debugging prompt. Run the Android app from Android Studio or install the debug-signed build from the repository root.

```sh
./gradlew :androidApp:installDebug -Pkotlin.compiler.execution.strategy=in-process
```

Open Night Sphere, choose **Open camera**, allow camera access and accept the AR service installation or update if prompted. If the permission prompt is unavailable, choose **Open Settings**, grant Camera access and return. If you canceled AR setup, choose **Try again**. An unsupported phone shows a fallback screen.

## Scan the skyline

1. Aim through clean glass with a strip of sky above detailed, lit buildings. Once tracking is ready, hold steady for the white sweep. The progress bar tracks the roughly 4.5-second scan.
2. Tap a numbered circle or its wireframe. The chosen site turns turquoise, grows and reveals the animated sphere. Pan away and back to check the lock. Reduce Motion shortens the scan and skips the sweep and growth.
3. Choose **Show Controls** at bottom right on iPhone, or tap the live view or press Back on Android. Use **Unlock** to adjust the estimated size, elevation and range. Use **Reset** on iPhone or **Clear** on Android to start over.
4. If the suggestions are unsuitable or offscreen, reframe and choose **Rescan**. Fewer than three supported sites triggers a retry prompt. Use **Manual** on iPhone or **Aim manually** on Android to pick your own point. If tracking is limited, follow the camera guidance first. Tracking loss discards unselected sites and preserves an existing lock in the same world.

The scan runs locally. It checks visible edges against a previous tracked frame and looks for quieter sky above textured features. Reflections, lit windows or other lines can still be mistaken for roof edges. The grid visualizes the sweep. The camera supplies directions, and a starting range of 500 m sets the scale. Diameter is chosen for the current framing. Treat range and size as estimates. The scanner stores no photos. Foreground masking and light receivers remain manual.

## Place manually and calibrate the sphere

1. Start with the room lights off and the lens close to clean glass. Block nearby reflections with a dark cloth held out of the camera's view. Move the phone slowly until tracking is ready. Choose a stationary, distinct roof corner near the horizon that you can find again, away from moving vehicles, changing signage and reflected indoor lights.
2. On iPhone, choose **Manual**, then tap the corner or use **Place at Center** with the reticle over it. On Android, choose **Aim manually**, then tap the corner or aim the crosshair and choose **Use center**. Estimate the distance to the chosen corner and set the distance slider. Set diameter and elevation, then choose **Lock**. The defaults are 160 m diameter at 500 m. For a first approximation of the reference framing, try 250 m at 500 m. That fills about one-third of the width in the 1920 × 1080 fixture at 1,200 px focal length. Actual framing depends on the lens, orientation and camera crop.
3. Pan away and come back to the same corner. Use **Unlock** to revise the dimensions or elevation. **Cancel** while editing restores the prior lock. In iOS **Clean View**, use **Show Controls** at bottom right. On Android, exit **Clean view** with a tap or Back.
4. Scroll the locked panel to reach calibration controls on iPhone. Open **Roofline** and mark the foreground roof corners in order. Extend the trace past both sides of the sphere's glow. Set the approximate range to that roof, then check the edge against a short sideways step. Use **Done** to hide the editor.
5. On iPhone, open **Lighting**. On Android, choose **Façade** or **Pavement** directly. Mark just the surface that would catch light, fit its width and height, and estimate its range. Tune spill and bloom independently in iPhone **Lighting** before choosing **Done**. On Android, choose **Done** to exit the editor, then adjust the strengths under **Display**. Run the **Light Show** from the display selector and compare the cyan and amber phases. For a contact shadow, extend the **Pavement** area to touch the foot of the sphere. The shadow assumes level ground. Leave that area empty when a building hides the ground. Keep each lighting region within its intended surface.

## Return to a saved view

- **Save.** While locked, choose **Local Preset → Save Preset** on iPhone or **Preset → Save** on Android. Each app keeps one private, local preset excluded from backup. It contains placement, appearance, roofline and lighting calibration. It contains no camera images. On iPhone, optional landmark correction templates live only in memory.
- **Restore.** Stand near the original spot. Once tracking is ready, choose **Restore** during the iPhone scan, **Local Preset → Restore Preset** in the iPhone controls, or **Preset → Restore** on Android. Tap the original corner using the same view as before. For a suggested site, use the landmark under the center of the original base ring. The new session uses that tap to restore and lock everything, including the original elevation. If the scene shifts during live use, use **Realign Landmark** on iPhone or **Realign** on Android and tap the same corner again.
- **Remove.** Choose **Local Preset → Delete Preset** on iPhone or **Preset → Delete** on Android and confirm. Use **Reset** on iPhone or **Clear** on Android to remove the current placement separately.

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| Tracking pauses or the sphere disappears | Return to a detailed part of the original skyline, keep the phone steady and reduce reflections. If tracking cannot recover, use **Recalibrate** when iOS offers it, or **Clear** and place again on Android. |
| The sphere drifts against the skyline | First realign manually from the original viewpoint. iPhone also offers opt-in **Landmark correction · Beta**. Start from a good lock with a broad, stationary skyline and compare it with correction off. Android uses manual realignment. |
| Roof edge or spill slides during a step | Recheck the proxy range and the marked regions. A single range approximates each trace or patch, so different building depths remain a limit. |
| Build cannot resolve Android Gradle Plugin or access local build tools | See the IPv6 workaround, SDK setup and host access notes in [Build checks](docs/BUILD_CHECKS.md). |

## Reproduce the checks

Run from the repository root. Boot an arm64 iOS simulator for the Kotlin simulator tests and Metal replay.

```sh
./gradlew :androidApp:assembleDebug :androidApp:testDebugUnitTest :androidApp:lintDebug \
  :sharedLogic:testAndroidHostTest :sharedUI:testAndroidHostTest \
  :sharedLogic:iosSimulatorArm64Test -Pkotlin.compiler.execution.strategy=in-process

xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp \
  -configuration Debug -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath "$PWD/build/ios-baseline" CODE_SIGNING_ALLOWED=NO DEVELOPMENT_TEAM= build

SIMCTL_CHILD_MTL_DEBUG_LAYER=1 iosApp/Tests/replay.sh
python3 -B androidApp/Tests/replay.py
```

Use `-destination 'generic/platform=iOS'` for an unsigned device build. The optional Android replay uses Python 3, NumPy and SwiftShader from the Android SDK Emulator package on macOS. FFmpeg is optional for generating the iOS review sheet and playing raw frames. On a signed iPhone, use Instruments for frame pacing, memory and GPU profiling. Keep private captures, traces and generated builds outside Git.

- [Build checks](docs/BUILD_CHECKS.md) records synthetic results and additional commands.
- [iPhone 15 Pro field check](docs/IPHONE_FIELD_CHECK.md) gives the pending handheld, reflection, tracking recovery and performance protocol.
- [Coordinates](docs/COORDINATES.md) describes the native camera and shared placement conventions.

## Delivery status and assets

Unsigned iOS simulator and device builds passed, and the simulator reached the unsupported-camera screen. Android debug assembly passed. The Gradle results cover 90 passing test executions across Android host and iOS simulator targets. Android lint completed with 0 errors, 11 warnings and 1 hint. The Metal and SwiftShader replays passed the 1920 × 1080 synthetic one-pixel lock target and returned to their initial unanimated frames after a pan. Both replays also check the scan wave, three previews, growth and reveal on a synthetic skyline.

Physical iPhone installation is pending provisioning. No physical Android device run was performed. Live camera alignment, handheld drift through the apartment glass, native permission dialogs, performance, thermal behavior and Android device compatibility remain to be tested. The sphere relies on local visual tracking, and repeat visits require a landmark tap.

The geometry, eyes, animation and lighting were authored procedurally for this project. The Android launcher icons are inherited starter resources. There are no added third-party art assets or asset-specific license requirements. The reference video and private skyline footage are excluded from the app and repo. Runtime AR depends on the platform camera and tracking services after setup.
