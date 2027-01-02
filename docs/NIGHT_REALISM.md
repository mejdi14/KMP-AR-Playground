# Night skyline accuracy and believable motion

> The roof scan described here has been replaced by the [Blueprint scan](COORDINATES.md#blueprint-scan), and its code is gone. The rendering and motion results still apply.

The scanner now confirms a roof across several views, and both renderers can advance the show while waiting for the next camera image. This addresses two different failures. A convincing skyline needs an accurate point of contact. The artwork also needs a steady rhythm even when exposure or rendering costs change.

## Study results

| Question | Result in a controlled test | Further reading |
|---|---|---|
| Can a faint roof be found amid noise? | At façade contrast of +4, −4 and −6 luma codes with ±3 noise, all 96 scans found three correct sites. The previous scanner produced no triples. At +3, 24 of 32 scans met the same accuracy criterion. | [Night skyline scanning](NIGHT_SCAN_STUDY.md) |
| Could noise give a false sense of accuracy? | No placements in 320 noise-only trials. The revised detector also rejected three artificial glare pools, a bright stripe, isolated lights and stale support. | Detector tests |
| How far does a fast glance jump? | Across 32 seeds, peak horizontal marker travel at 60 Hz fell from 22.48 to 15.89 px per frame. At 30 Hz it fell from 44.85 to 31.72 px. | [Animation curves and motion study](SPHERE_MOTION_STUDY.md) |
| Do fast edges look like a short exposure? | Mean error on moving pixels fell by 54–88% against a 17-sample exposure reference in four turns. The silhouette was unchanged. | [Rendering study](SPHERE_RENDER_STUDY.md) |
| Do the platforms agree? | Over 25 matched sphere frames the highest per-frame mean absolute error in the test crop was 0.075 RGB codes on a 0–255 scale. Across four scan frames and both Android quality levels it was 0.168. | [Build and replay instructions](BUILD_CHECKS.md) |

The scan criterion requires every marker to fall on its intended building and less than 1.5 rows from the true boundary on the 160-row analysis grid. That amounts to about 10 pixels at 1080 pixels tall. The separate one-pixel projection check starts from a known anchor and measures rendering geometry. It cannot establish the real-world accuracy of a detected roof.

## Keep the camera and pose together

[ARKit world tracking](https://developer.apple.com/documentation/arkit/understanding-world-tracking) and [ARCore motion tracking](https://developers.google.com/ar/develop/fundamentals) combine visible features with motion sensors. Darkness, motion blur, moving lights and reflections can break that correspondence. Both apps use a tracked image with its own view and projection. Filtering the whole camera pose would make the sphere lag behind real buildings during a pan. Reusing an image with a predicted pose would create the same mismatch.

The scanner averages nine samples per cell, estimates noise in the upper view and checks the direction, sharpness and surroundings of each edge. It accumulates only small edge summaries. Android respects the CPU image's rotation, crop, row stride and pixel stride. iOS reuses row and column offsets for axis-aligned and rotated camera crops and retains a general transform path. The displayed video keeps its native exposure. Brightening a clipped image cannot supply missing detail, and forcing faster camera capture can reduce the time available for exposure.

At the default 500 m range the app estimates placement from a direction. [Google's depth guidance](https://developers.google.com/ar/develop/depth) identifies much closer distances for its most accurate depth estimates. Inferring a precise building range from these images would give false confidence. The existing controls retain manual scale, elevation, range, roof mask and light receivers. A textured reflection can still resemble a real roof. Block room reflections, include some clear sky and keep the phone steady for the scan. Use manual placement when the proposed base looks wrong.

## Separate motion from capture

**Android.** [ARCore's latest camera image mode](https://developers.google.com/ar/reference/java/com/google/ar/core/Config.UpdateMode) lets the GL thread return immediately when capture runs below display rate. The app requests draws on [Choreographer callbacks](https://developer.android.com/reference/android/view/Choreographer.FrameCallback) and coalesces them through GLSurfaceView. A 15 ms minimum interval between requests gives one draw per tick at 60 Hz and every second tick at 90 and 120 Hz under regular timing. The display timestamp drives animation. The [capture timestamp](https://developers.google.com/ar/reference/java/com/google/ar/core/Frame) only establishes image ordering. Repeated images add no scan votes and cannot reset the 200 ms stale-image deadline. The panel uses [ARCore's tracking failure reason](https://developers.google.com/ar/reference/java/com/google/ar/core/TrackingFailureReason) to distinguish insufficient light, excessive motion and missing detail.

**iOS.** [MTKView](https://developer.apple.com/documentation/metalkit/mtkview/preferredframespersecond) requests 60 Hz when possible. A recent normal pose and the same AR frame can be redrawn up to 83 ms after capture. Only new observations can update tracking, landmark registration and scan evidence. The animation clock follows elapsed time across skipped ticks and corrects 15% of small callback timing errors per tick. The existing two-command-buffer limit and thermal and GPU fallback stay in effect. The app can drop to 30 Hz under pressure. No frame-rate setting guarantees panel presentation.

Both apps keep pause, tracking loss, resume and Reduce Motion separate from the character's gaze. The shaders use instantaneous yaw velocity for a bounded exposure approximation on the moving contours. The rest of the city, the plinth and the roof mask receive no motion blur from the show.

## Verification and limits

- All 107 Gradle test executions passed, including 41 shared logic tests on each platform, 24 Android app tests and one shared UI test. Android debug assembly and lint passed with 11 warnings, one hint and zero errors. The simulator build and locally signed iOS device build succeeded.
- The Metal and SwiftShader replays used the same ten 1920 × 1080 camera poses. Maximum center errors were 0.002 and 0.004 px respectively, with silhouette errors below 0.55 px. The original unanimated image returned after panning away. Both replays also exercised the reveal, blackout, occlusion and selective spill.
- A 30 Hz simulated camera supplied 30 fresh images across 60, 45 and 60 scheduled Android draws on 60, 90 and 120 Hz displays. In a separate iOS clock test, alternating ±2 ms callback jitter produced less than 0.4 ms error per animation step at 60 Hz. These are scheduling tests.
- On the arm64 simulator, a 1440 × 1440 local still was sampled 42 times after warmup. Precomputing the row and column offsets cut median nine-tap sampling from 10.75 to 2.24 ms in unoptimized Swift and from 0.67 to 0.44 ms with Swift optimization. The debug Kotlin framework spent about 2.3 ms per detector update and 5.1 ms on the final update including selection. The repeated still returned three sites. It cannot measure handheld drift.
- An offline Metal run with validation enabled measured median and p95 elapsed encode-and-wait times of 2.55 and 3.92 ms at high quality, and 1.21 and 1.47 ms at compact quality. This covers 61 synthetic frames after five warmups. Simulator timings exclude AR tracking, live capture and presentation.
- Android installation and activity launch succeeded. The phone was dozing with no camera surface during the timing check. The signed iPhone build was left uninstalled. No live frame-rate or nighttime localization claim follows from these checks.

For field acceptance, follow the [phone protocol](IPHONE_FIELD_CHECK.md). Repeat the same view at dusk and night with and without room reflections. Measure both false placements and rejections. Compare the paused base against the same physical corner during a pan and return, then measure presentation intervals with the show active. Record heat and tracking interruptions separately, following [ARCore performance guidance](https://developers.google.com/ar/develop/performance). The main remaining uncertainty is whether the faintest real roof edges survive the camera's noise reduction and glass reflections.
