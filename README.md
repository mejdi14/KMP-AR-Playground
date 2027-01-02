# Night Sphere

Place a luminous spherical building in the live nighttime skyline. Choose from 18 animations while keeping the same placement. iOS uses SwiftUI, ARKit and Metal. Android uses Jetpack Compose, ARCore and OpenGL ES. Kotlin Multiplatform shares placement, calibration, settings and animation in `sharedLogic`.

## Graphics quality

Lock the placement. On Android open **Display → Graphics**. On iOS use **Graphics** beside the playback controls under **Placement locked**. The choice lasts for the session and leaves the saved skyline calibration unchanged.

| Preset | Sphere width and height relative to the drawable | Behavior |
| --- | --- | --- |
| Auto (default) | 67–100% | Starts at High. Android adapts to submitted frame rate. iOS uses frame pacing, GPU timing and thermal state. |
| Performance | 67% | Three bloom levels and the smallest sphere buffer |
| Balanced | 85% | Three bloom levels with more surface detail |
| High | 100% | Native resolution, four bloom levels and a coverage-aware lens filter |
| Ultra | 150% | Four-sample resolve of the supersampled sphere and a tighter bloom core |

The camera, roof and foreground masks stay at drawable resolution. The LED pattern fades with projected size to reduce shimmer. The tone mapper blends in a common RGB gain for bright colors before SDR output. Android uses half-float targets when supported and encoded RGBA8 otherwise.

Ultra shades up to 2.25 times as many sphere pixels as High. It falls back to High if the supersampled target exceeds 12 megapixels, exceeds the Android GPU dimension limit or fails allocation. The iOS frame-pacing fallback can temporarily force Performance at 30 fps. Use Auto for sustained sessions. The simulator and SwiftShader replays verify image output, while sustained frame rate and thermal behavior need physical devices.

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

## Scan and place

The sphere always stands on the ground. It cannot be placed on a roof or in the sky. Both apps start the Blueprint scan as soon as the camera tracks.

1. **Scanning the buildings.** Keep both corners, the roof and the ground in view. Slide the phone slowly sideways about 10 cm. Turning in place gives the scan no new viewpoint. If it’s too dark, try a better-lit wall. The picture dims. Each building that was measured rises as thin white lines, with its height and, when both ends are visible, its width in amber.
2. **Finding the ground.** A circle grows on open lawn between the buildings until the sphere fits. The readout compares the two, such as `10.0 m of open lawn ≥ 9 m sphere`. If the lawn is out of view, the scan says which way to turn. If it found none within seven seconds, it says so and you tap the ground yourself.
3. **Tap the ground.** A wireframe dome shows the sphere that fits. Tap it, choose **Place Here**, or tap any other ground. A tap at or above the horizon is refused with a hint.
4. **Locked.** The sphere fills with light from the ground up and the picture returns to normal. Dashed lines briefly show the distance to the nearest walls.

On iPhone Sphere starts 79 m wide, half its real 157 m. The others start at their real size: Unit-01 is 80 m tall and Shinji, seated and bowed, is 0.96 m tall. The Evas have no single official height. 80 m follows the films. The offered lawn still marks a clear spot, but Sphere can reach past it into the buildings. Closer than about 131 m for Sphere or 67 m for Unit-01, the model starts smaller still so you stay outside it. On a floor in reach those two start as miniatures. The model stays unlocked after the scan, so you can resize it before choosing **Lock**. **Real Size** brings the true size back.

**Rescan** starts over. **Skip Scan** goes straight to placing by hand, with a tap on the ground or the center mark. **Scan the Buildings** brings it back. While unlocked, adjust **Diameter** and **Distance**. The base stays on the tapped point. On iPhone, dragging slides it along the ground. Pan away and back to check the lock.

### Place several models

Both platforms support one each of **Sphere**, **Unit-01** and **Shinji** in the same scene. Choose the first model during the scan. To place Unit-01 beside a locked Sphere, open the controls, choose **Add Unit-01**, tap a second ground point, adjust **Height** and **Distance**, then choose **Lock**. Sphere stays in place and keeps playing. Add Shinji the same way.

- Select a placed model and choose **Unlock** to edit just its position and size. **Cancel** restores its last lock or discards an unfinished addition. If a figure fails to load, choose it again to retry.
- The models share tracking and the foreground outline. Each keeps its own ground point and size. Select Sphere for display, bloom and spill controls.
- With several models locked, **Remove** affects only the selection. To clear the scene and scan again, use **Reset All** on iPhone (**Reset** for one model) or **Clear all** on Android.

### What the numbers mean

- The camera gives exact angles. Meters also need your height above the street, which no phone sensor measures. The scan estimates it from regular window rows, taking 2.7 m per storey. Expect errors of about 20%. Trees that hide the foot of a building make it read low.
- Set **Your floor** (the street is 0) to correct the scale. Every length and distance changes with it.
- Without a floor correction or repeated window rows the scan assumes 30 m and marks distances with **≈**. A single row of windows can help find a house but gives no scale.
- “Open lawn” means even, green ground in several views, in front of every measured wall. Paths, roads, hedges, bushes, benches and anything a curtain hid end the lawn. Something thin, such as a stake, can be missed.
- Only grass is offered. A quiet road, a flat roof and a paved yard look the same to the scan, so it never picks one. At night, under snow or in a street without a lawn, tap the ground yourself. A sphere placed by hand is not checked for obstacles, only made small enough to stay clear of the measured walls.
- The scan looks for repeating window rows or at least three pillars that run from roof to ground. It can also outline a low wall with two clear corners, a visible base, two aligned windows and either distinct eaves or both sides of a gable. Its height stops at the eaves. Trees hiding the base, reflections and blank façades can still prevent detection.
- Nothing is drawn or claimed unless it was found in several views from different positions. If no building is clear enough, the scan says so after nine seconds and you tap the ground yourself.

Moving the phone matters. The scan uses the small sideways shift to tell a window frame or curtain from a building. Losing tracking ends the scan, and it restarts when tracking returns. With Reduce Motion the outlines fade in without growing and the sphere fades in as a whole.

Images are read on the device and dropped straight away. Debug builds on iPhone are the exception: they record each scan and keep the newest five on the phone until you turn off **Record scans**. See [Recording a building scan](docs/SCAN_RECORDING.md).

See [Coordinates](docs/COORDINATES.md) for the geometry and the [building scan study](docs/BUILDING_SCAN_STUDY.md) for the detection limits and field comparison plan.

## Nearby objects and windows

**Automatic occlusion** starts on. Android compares the live view against a recent clear view and uses [ARCore depth](https://developers.google.com/ar/develop/java/depth/developer-guide) when available. Start with an unobstructed view, then move slightly sideways. For an upright window frame that depth misses, lock the sphere and use **Display → Window bar**. Set distance and width in centimeters, aim the crosshair at the middle of the bar and choose **Mark at center**. This optional strip stays in the current local world. It is omitted from saved presets. See [Android checks and measurements](docs/ANDROID_OCCLUSION_CHECKS.md) for diagnostic overlays, limits and field tests.

**Shinji** sits on his blue folding chair. His shoes and the chair feet share the ground level. The asset includes no floor. Android loads [the GLB](art/shinji/meshy-v2/ar/Shinji-AR.glb) with OpenGL ES. iOS loads [the USDZ](art/shinji/meshy-v2/ar/Shinji-AR.usdz) with Model I/O and Metal. Both use the skyline scale.

**Unit-01** stands on Android. On iPhone, **Standing / Sitting** changes its pose. While unlocked on iPhone, drag to move a model and twist or use **Turn** to rotate it. Unit-01 is a CC BY 4.0 model by lefort. See [the credit](iosApp/iosApp/Models/Unit01-Credits.txt).

On iPhone, **Automatic occlusion** hides the sphere behind hands and people using ARKit person segmentation. On LiDAR phones it also hides the sphere behind walls and window frames. LiDAR can report a distant city as less than a meter away, so a near reading alone never hides the sphere. The app compares recent camera images and accepts a wall only if it shifts the way a nearby surface should. Move the phone a couple of centimeters sideways to let it find one. LiDAR also completes a hand that person detection only partly recognizes. Image differences no longer hide the sphere by default. Phones without LiDAR mask people only.

If glass hides the sphere, turn off **Automatic occlusion** in the locked iPhone controls where supported or Android **Display** panel. This leaves your **Building in front** outline in place. Low light, fast movement, very close fingers, thin frames and reflections can leave gaps.

## Choose an animation

On iPhone, place the sphere and choose **Change** in **Clean View**. Scroll the wheel to an animation, then tap its ball or **Choose**. The close button leaves the animation as it was. On Android, open **Display** and tap the current animation name. Selecting another animation starts it from the beginning. Saving a preset remembers the selection.

| Animation | Loop | What to watch for |
| --- | ---: | --- |
| Blue Character | 12 s | A pair of eyes looks around, blinks and smiles. |
| Light Show | 1 min | A visor appears, spins into streaks and gives way to floating shapes. |
| Aurora | 24 s | Two curtains of light drift across a fixed star field. |
| Solar Flare | 20 s | Golden filaments twist and flare across a red sun. |
| Neon Tunnel | 12 s | Cyan and pink rings rush out from a moving vanishing point. |
| Prism Bloom | 16 s | Four layers of gold-edged petals turn in opposite directions. |
| Cosmic Eye | 10 s | A single iridescent eye scans the skyline, blinks and looks up. |
| Sunset Fox | 12 s | A golden fox tilts its head, winks and breaks into a grin. |
| Color Falls | 18 s | Bands of color spill out from the center, each casting a shadow on the next. |
| Golden Tide | 16 s | Waves of golden beads rise, roll and catch the light. |
| Liquid Ballet | 20 s | Glossy drops orbit, merge and pull apart. |
| Silk Current | 24 s | Fine streaks of color fold into larger swirls. |
| Signal Globe | 20 s | Pulses travel along arcs on a rotating grid. The routes are illustrative. |
| Giant Eye | 10 s | A blue and amber iris tracks the skyline as the pupil dilates. |
| Moon | 36 s | A moving shadow reveals craters on the Moon’s near side. |
| Earth | 48 s | Continents rotate under drifting clouds, with a glint of sunlight on the ocean. |
| Aquarium | 24 s | Schools of reef fish swim past pulsing jellyfish and rising bubbles. |
| Basketball | 16 s | A spinning ball catches light on the raised leather and recessed seams. |
| Plum Monster | 16 s | A three-eyed creature yawns, looks around, winks and laughs. |

Both platforms render the artwork locally with [the same shader](shaders/Displays.h). These are original interpretations inspired by [Sphere’s XO/Art program](https://www.thesphere.com/xo-art), [John Federico’s Exosphere eye](https://www.jsfdesign.net/work/sphere-eye), [NASA’s polar aurora overview](https://pwg.gsfc.nasa.gov/Education/waurora1.html) and [133 Days on the Sun](https://science.nasa.gov/svs/133-days-on-the-sun/). The app includes no Sphere show footage. Earth and Moon use bundled 2048 × 1024 [NASA surface maps](iosApp/iosApp/Models/Globe-Credits.txt). Each renderer loads a map the first time you choose that display.

## Motion and night rendering

The display can animate between camera images. The camera and projected building still use one tracked pose per image. Pause freezes the display while tracking continues. Reduce Motion limits the character’s gaze, disables the spin and keeps the colored forms still. All 17 displays from Aurora through Plum Monster hold a still image after the opening fade.

The [night scanning and motion study](docs/NIGHT_REALISM.md) explains the platform choices, links the measured comparisons and lists the remaining field checks.

## See the sphere light the street

Select **Sphere**, let **Blueprint** measure nearby buildings and place the sphere on the ground. In a dark view the ground around the base and the visible sides of confirmed walls facing the sphere catch the display color automatically. Try **Light Show** and watch the same wall through the blue, amber and blackout cues. The light follows the display as you pan. It fades in daylight.

- **Placement matters.** The pool assumes level ground through the base. Correct the floor number before placement if Blueprint's scale is off. Up to eight confirmed walls can receive and block light. Skipping the scan keeps measurements made so far. With no confirmed walls, only the ground lights up. A nearby measured floor also uses ground lighting alone.
- **Control the effect.** Adjust **Spill** in **Lighting** on iPhone or **Display** on Android. The default is 25%. Set it to zero to turn off the colored light. **Bloom** sets the halo separately.
- **Correct a missed surface.** Mark **Pavement** to limit the ground light to a patch, or **Façade** to replace automatic wall lighting with one patch. Clearing either mark restores automatic lighting for that surface. Use **Building in front** to mask a foreground obstruction. Unmeasured objects can still catch some of the projected pool.

If it's too dark to see the building edges, scan while there's still daylight and save a preset. After dark, restore it from the same viewpoint and tap the original landmark. The walls come back with the placement.

The [night lighting study](docs/NIGHT_SPILL_STUDY.md) describes the falloff model and the limits of estimating a street through glass.

## Place manually and calibrate the sphere

1. Start with the room lights off and the lens close to clean glass. Block nearby reflections with a dark cloth held out of the camera's view. Move the phone slowly until tracking is ready. Choose a stationary, distinct point on the ground that you can find again, such as a path corner, away from moving vehicles, changing signage and reflected indoor lights.
2. Tap that point, or choose **Skip Scan** and line it up with the center mark, then choose **Place at Center** on iPhone or **Use center** on Android. Estimate how far away it is and set **Distance**, then set **Diameter** and choose **Lock**. The sphere starts at the same apparent size at any distance, with a diameter 0.32 times the distance.
3. Pan away and come back to the same point. Use **Unlock** to revise the size or distance. **Cancel** while editing restores the prior lock. On iPhone, Sphere locks as soon as you place it and the app goes straight to **Clean View**. Choose **Change** there to pick another animation, or touch and hold the camera to bring back the controls, including **Unlock**. On Android, exit **Clean view** with a tap or Back.
4. Scroll the locked panel to reach calibration controls on iPhone. Open **Building in front** and mark the foreground roof corners in order. Extend the trace past both sides of the sphere's glow. Set the approximate range to that roof, then check the edge against a short sideways step. Use **Done** to hide the editor.
5. To override automatic lighting, open **Lighting** on iPhone or choose **Façade** or **Pavement** directly on Android. Mark the surface, fit its width and height, estimate its range and choose **Done**. On iPhone, each object casts a ground shadow automatically. On Android, extend a marked **Pavement** area to the sphere's foot for a contact shadow.

## Return to a saved view

Presets store one placement. Select the intended model before restoring because the preset omits the model name. With several models placed, remove the others to enable saving, restoring and manual realignment.

- **Save.** While locked, choose **Local Preset → Save Preset** on iPhone or **Preset → Save** on Android. Each app keeps one private, local preset excluded from backup. It contains placement, appearance, roofline, measured wall geometry and lighting calibration. It contains no camera images. On iPhone, optional landmark correction templates live only in memory.
- **Restore.** Stand near the original spot. Once tracking is ready, choose **Local Preset → Restore Preset** in the iPhone controls, or **Preset → Restore** on Android. Tap the original ground point using the same view as before. The new session uses that tap to restore and lock everything, including the original elevation. If the scene shifts during live use, use **Realign Landmark** on iPhone or **Realign** on Android and tap the same point again.
- **Remove.** Choose **Local Preset → Delete Preset** on iPhone or **Preset → Delete** on Android and confirm. The current placement stays in the scene.

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| Tracking pauses or the models disappear | Return to a detailed part of the original skyline, keep the phone steady and reduce reflections. If tracking cannot recover, use **Recalibrate** when iOS offers it, or **Clear all** and place again on Android. |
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
python3 -B androidApp/Tests/shutter.py
```

After the builds, run the focused nighttime checks with `SIMCTL_CHILD_MTL_DEBUG_LAYER=1 iosApp/Tests/replay.sh --street` and `python3 -B androidApp/Tests/street.py`. Run `python3 -B tools/night_spill_study.py` to compare the shared ground lookup table with the numerical model.

To check display motion separately from placement and camera tracking, run `SIMCTL_CHILD_MTL_DEBUG_LAYER=1 iosApp/Tests/replay.sh --artwork` with the simulator booted, then `python3 -B androidApp/Tests/replay.py --artwork`. Metal checks for a matching frame one full cycle later. SwiftShader checks movement at high and compact quality.

Use `-destination 'generic/platform=iOS'` for an unsigned device build. The optional Android replay uses Python 3, NumPy, Pillow and SwiftShader from the Android SDK Emulator package on macOS. FFmpeg is optional for generating the iOS review sheet and playing raw frames. On a signed iPhone, use Instruments for frame pacing, memory and GPU profiling. Keep private captures, traces and generated builds outside Git.

- [Build checks](docs/BUILD_CHECKS.md) records synthetic results and additional commands.
- [iPhone 15 Pro field check](docs/IPHONE_FIELD_CHECK.md) gives the pending handheld, reflection, tracking recovery and performance protocol.
- [Coordinates](docs/COORDINATES.md) describes the native camera and shared placement conventions.

## Delivery status and assets

The 18-animation build passed Android debug assembly and the unsigned iPhone build. All 165 test executions passed across the Android app, shared Android host and shared iOS simulator suites. The focused artwork replays passed on Metal and on SwiftShader at high and compact quality. The full replays still flag the iPhone camera response at the sphere edge and the cross-platform comparison of the placement scan.

The seven-animation build passed Android debug assembly, the iOS simulator build and an unsigned iPhone build. All 112 Gradle test executions passed across Android host and iOS simulator targets. Android lint completed with 0 errors, 11 warnings and 1 hint. The Metal and SwiftShader replays passed the 1920 × 1080 synthetic one-pixel lock target and returned to their initial unanimated frames after a pan. Both replays check the scan wave, three previews, growth and reveal on a synthetic skyline. Across ten matched frames of the five new loops, the largest mean absolute RGB difference in the sphere region was 0.138 on a 0–255 scale.

In an earlier device check, the Android update installed and launched, but the phone was dozing during the timing check. The signed iPhone build was left uninstalled. The expanded display collection still needs a live check on physical phones. Live camera alignment, handheld drift through the apartment glass, native permission dialogs, performance, thermal behavior and Android device compatibility remain to be tested. The sphere relies on local visual tracking, and repeat visits require a landmark tap.

The display animation and lighting were authored procedurally for this project. See the [globe map credits](iosApp/iosApp/Models/Globe-Credits.txt) and the model credits in [Models](iosApp/iosApp/Models). The Android launcher icons are inherited starter resources. The reference video and private skyline footage are excluded from the app and repo. Runtime AR depends on the platform camera and tracking services after setup.
