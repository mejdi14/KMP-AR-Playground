# Night Sphere through a window on Android

## What the phone needs to decide

The user placed the sphere roughly 600 m away. On Android a hand crossing the lens or a window frame crossing the view sometimes appears behind the sphere. At other times the whole sphere vanishes or only part remains. The exact handset, depth hardware and failure sequence are unknown. This report separates code observations from hypotheses that require a live trace.

**Recommendation.** Keep the existing perspective projection. Estimate the visible fraction of each pixel using the current camera image, measured depth with confidence, and a short history aligned to the current view. Track rigid structures and moving hands differently. Preserve the clear view through the pane. Profile the result against the existing renderer before expanding the algorithm.

## What the existing code can explain

Paths here are relative to [the Android renderer directory](../androidApp/src/main/kotlin/com/mejdi14/kmp_ar_playground/). The project currently pins ARCore 1.58.0.

| Symptom | Confirmed code path | What would distinguish it on the phone |
| --- | --- | --- |
| Sphere draws over the hand | `ForegroundDepth.update` returns false on acquisition failure, unsupported stride or a frame minus depth timestamp outside 0–50 ms. `SkylineGl.building` then immediately omits automatic masking. A zero or distant reading also leaves the pixel unmasked. | Compare acquisition result, timestamps, depth at the hand and the final mask on that frame. |
| Entire sphere vanishes | `AndroidArCameraRenderer.draw` checks frame freshness, camera and anchor before calling the depth renderer. `lose` stops drawing the sphere. `FrameClock.visibility` fades back over 220 ms. A large false patch of near depth could also blank the sphere while tracking remains normal. | Log the early return reason, camera and anchor states, tracking failure reason, fade, and fraction of the projected shell masked. Toggle automatic occlusion for comparison. |
| Fragments appear, holes flicker, a thin bar slips | `NightShaders.FOREGROUND` converts four depth taps into coverage using a cutoff, interpolates, then steepens the edge. It has no RGB edge guidance, raw confidence, motion check or cross-frame state. | Overlay the fresh RGB edge, dense depth, raw support and resulting mask separately while panning and while stationary. Check whether the edge is shifted, missing or stretched. |

In `SkylineGl.kt` the proposed front distance is clip W of the center minus the radius. `ForegroundDepth.kt` caps that value at 4 m. The current mask starts fading at 3.5 m for a distant sphere. Moving a centered 160 m diameter sphere from 500 m to 600 m changes its on-screen size while leaving that cutoff unchanged. A 40 cm hand **already passes** that distance test if a correct measurement arrives. Raising the cutoff alone risks hiding the skyline. The current [OpenGL replay](../androidApp/Tests/replay.py) supplies an ideal 400 mm strip and a fully covered frame. It verifies compositing and cannot establish what the sensor saw.

## Distance, size and visibility

### How the camera estimates distance

Google describes [ARCore depth from motion](https://developers.google.com/ar/develop/depth) as combining multiple views and, where available, hardware such as time-of-flight. The following is the simplified rectified two-view model, not an assertion about Google's proprietary estimator. For a fixed point viewed from two parallel cameras separated laterally by baseline B, the [pinhole projection](https://docs.opencv.org/4.13.0/d9/d0c/group__calib3d.html) gives

```text
u₁ = cx + fx X/Z            u₂ = cx + fx (X − B)/Z
disparity d = u₁ − u₂ = fx B/Z
Z = fx B/d                  σZ ≈ Z² σd / (fx B)
```

Here Z is positive forward depth in meters and fx is focal length in pixels. The uncertainty follows by differentiating the [stereo equation](https://docs.opencv.org/4.0.0-alpha/dd/d53/tutorial_py_depthmap.html) for small errors with a known baseline. The approximation breaks down as disparity approaches the noise floor.

For an illustrative fx of 1,200 px and 2 cm of sideways camera movement after compensating rotation, the expected shifts are

| Fixed point | Expected displacement |
| --- | ---: |
| 0.5 m | 48 px |
| 1.2 m window frame | 20 px |
| 4 m wall | 6 px |
| 600 m skyline | 0.04 px |

Turning in place gives no translation baseline. A moving hand violates the fixed-point assumption. The virtual 600 m value is supplied by placement. It need never be recovered from camera images. With a stationary phone and ambiguous RGB, exact distance to an arbitrary object is underdetermined.

### Preserve the sphere's proportions

Use [the existing coordinates](COORDINATES.md), current projection, local reference and tracked pose. In display-oriented OpenGL camera coordinates, Z = −z_eye, u = cx + fx x_eye/Z and v = cy − fy y_eye/Z for top-left pixels. For a centered sphere of radius R at Zc > R, a tangent ray gives

```text
angular diameter = 2 asin(R/Zc)
projected horizontal diameter = 2 fx R / sqrt(Zc² − R²)
```

At 600 m, R = 80 m and fx = 1,200 px give about 323 px across. The center ray reaches the surface at 520 m. The tangent point has forward depth (Zc² − R²)/Zc ≈ 589.3 m. These are different quantities. Keep the existing off-axis mesh projection in production. Test that masking leaves all unoccluded geometry in its original place.

### Compare depths along the same ray

[ARCore's Android guide](https://developers.google.com/ar/develop/java/depth/developer-guide) defines depth along the camera axis. Convert valid D16 millimeters to meters once. For a real shell fragment in this perspective projection, clip W = −z_eye. Pass that positive value as a smooth perspective-correct varying or use the reciprocal of gl_FragCoord.w in the **mesh** pass. A fullscreen triangle's W has no scene depth. For a sampled standard OpenGL depth texture with near n, far f and sample h in [0,1], invert the projection as shown in [Google's sample shader](https://github.com/google-ar/arcore-android-sdk/blob/master/samples/hello_ar_java/app/src/main/assets/shaders/occlusion.frag).

```text
Zv = 2 n f / (f + n − (2 h − 1)(f − n))
Pcloser = smoothstep(−τ, +τ, Zv − Zreal)
```

τ is a positive uncertainty band in meters estimated from local error. Reject invalid or unsupported measurements before this test. Never compare metric depth to nonlinear buffer values. Never clip a 30 cm hand using the virtual near plane of 50 cm. For the distant case, if every credible nearby sample is closer than a conservative near bound of the mesh, skip per-fragment reconstruction. Use the actual mesh for close placements, including the cut and plinth. The sky has no measured return at 600 m. Interpreting every finite dense sample as a nearer opaque surface would erase the scene.

## Proposed real-time method

These are engineering recommendations to validate on the phone. The cited papers support individual techniques. None benchmarks this particular scene.

### 1. Measure the input before tuning

- Keep [AUTOMATIC mode](https://developers.google.com/ar/reference/java/com/google/ar/core/Config.DepthMode) where supported. It also exposes raw depth. The [Frame reference](https://developers.google.com/ar/reference/java/com/google/ar/core/Frame) documents a limited 16-bit range, possible older images, and failures with poor light, insufficient camera motion or obstruction. Normal capability detection does not prove a usable depth frame arrived.
- Use the existing per-frame NDC to TEXTURE_NORMALIZED transformation for camera and corresponding depth UVs. Verify it visually with asymmetric targets and all rotations. Derive CPU-image transforms separately for an image model. Use matched units and [display-oriented poses](https://developers.google.com/ar/reference/java/com/google/ar/core/Camera). Never mix the physical camera orientation with the display projection.
- Expose a local debug overlay with tracking/anchor state, [failure reason](https://developers.google.com/ar/reference/java/com/google/ar/core/TrackingFailureReason), camera and depth timestamps, raw novelty, rejected-frame counts by reason, current source, masked fraction over the sphere and GPU/CPU timing. Include a selected-pixel probe. Distinguish stale camera, lost tracking, low confidence, unchanged capture and complete foreground cover. If tracking is invalid, keep the existing tracking safety behavior. Never pin the sphere to the screen to conceal pose loss.

### 2. Establish independent evidence

**Static window frame.** Retain dense depth as a fast proposal. Pair raw D16 with its own Y8 confidence map at matching geometry and time. The [Raw Depth guide](https://developers.google.com/ar/develop/java/depth/raw-depth) distinguishes sparse measurements from interpolated full depth. Confidence belongs to raw pixels only. Compare successive raw timestamps to count new measurements. ARCore may already have reprojected repeated raw data. Never double-warp it or count it as a new independent observation. A missing raw sample means unknown. Use confident nearby inliers to seed connected support aligned with current RGB boundaries. Downweight inconsistent dense estimates. Require corroboration before a large, flat near patch can cover a previously visible skyline. Allow genuine full cover with supporting current evidence.

For a fixed bar, reproject the app's own trusted previous geometry using matched poses. In the following equations K and transforms use one consistent positive-forward, y-down camera basis. Convert both poses from OpenGL if using this convention.

```text
Xold = Zold Kold⁻¹ [u, v, 1]ᵀ
Xnow = Rnow←old Xold + tnow←old
pnow = project(Know Xnow)          project([x,y,z]) = [x/z,y/z]
```

Reject behind-camera, out-of-bounds, depth-inconsistent and newly exposed pixels. Use nearer depth on collisions. The far background approximately follows H∞ = Know Rnow←old Kold⁻¹. [Camera homographies](https://docs.opencv.org/4.13.0/d9/dab/tutorial_homography.html) permit a cheap rotation compensation. Verify residual movement with high-contrast frame edges, endpoints or patches across a translation. A single straight edge cannot constrain motion along itself. If no reliable estimate exists, prefer an optional world-anchored narrow strip calibrated from a marked frame at a known or measured range to guessing that every dark line is near. The existing downward roof mask cannot represent a finite bar.

**Moving hand.** Detect changes against an aligned, exposure-corrected recent clear view using current RGB in the projected region, including a margin. One possible residual is |Ynow − (a Ywarped + b)|, with robust gain and offset from stable pixels and a noise threshold measured on the background. Update the reference only in trustworthy uncovered regions. Reject disocclusions, global exposure steps and bad alignment. The [background matting study](https://openaccess.thecvf.com/content/CVPR2021/papers/Lin_Real-Time_High-Resolution_Background_Matting_CVPR_2021_paper.pdf) notes limits on handheld motion. A changed pixel alone does not establish a hand. Fuse coherent current contours with near-depth support or independent hand evidence. Retain a held hand without absorbing it into the background. Release it promptly when the background returns.

If depth is absent or persistently misses hands, [MediaPipe Hand Landmarker](https://ai.google.dev/edge/mediapipe/solutions/vision/hand_landmarker) can seed a localized foreground search asynchronously. Its 21 points do not supply a silhouette or absolute camera distance. Fit a palm and separate finger regions as seeds and refine against the current image. Preserve finger gaps. Avoid an opaque convex hull. Check results by capture time, pose and orientation, and discard stale results. A model must justify its performance and package cost. Google's [Scene Semantics](https://developers.google.com/ar/develop/scene-semantics) targets outdoor portrait use, making it a poor sole detector for an indoor hand and window.

**Glass.** Google lists [transparent and reflective surfaces](https://developers.google.com/ar/design/environment/definition) as problematic. Depth is geometric and does not encode optical opacity. A clean pane can be close and still transmit the skyline. Look for current distant structure consistent with the previously clear background, localized opaque edges and independent support before masking. Never use a blanket rule clearing every broad region or accepting every dark pixel. Uniform glass and complete obstruction can be ambiguous. Retain the user's automatic occlusion switch and manual roofline.

### 3. Refine edges and stabilize only aligned evidence

Run at a reduced resolution and refine transitions near the shell, glow and spill. A confidence-weighted variant of [joint bilateral upsampling](https://graphics.uni-konstanz.de/publikationen/Kopf2007JointBilateralUpsampling/Kopf2007JointBilateralUpsampling.pdf) filters coverage instead of interpolating meters across a discontinuity.

```text
w(p,q) = confidence(q) exp(−‖p−q‖²/(2σs²) − ‖I(p)−I(q)‖²/(2σI²))
Mnow(p) = Σq w(p,q) M(q) / Σq w(p,q)
```

Map both coordinates into the same pixel scale. I is current camera guidance before any sphere or bloom. If total support is negligible, mark unknown. Include reliable background samples with M = 0. Prevent a lone foreground seed from flooding the sky. A small fixed neighborhood or depth-resolution mask plus boundary-only refinement is a starting point.

For consistent history use M = (1−α) Mprevious_warped + α Mnow with α = 1−exp(−Δt/T). Derive Δt from distinct camera captures. Prefer current evidence immediately on moving boundaries or clear reveals. Use a short, bounded confidence decay for missing measurements only with verified alignment. Reset histories on tracking breaks, world changes, geometry discontinuities, resume, toggles and context loss. Do not accumulate evidence on duplicate display pulses. [Holynski and Kopf](https://ai.meta.com/research/publications/fast-depth-densification-for-occlusion-aware-augmented-reality/) motivate spatial and temporal consistency with sharp edges. [Watson et al.](https://arxiv.org/abs/2305.07014) motivate measuring the occlusion decision itself.

Combine compatible foreground masks with a conservative union such as max, then V = Vroof × (1 − M). Preserve the current pre-bloom removal of hidden energy and final gate on geometry, glow, spill and shadow. Maintain premultiplied color and avoid applying fractional coverage twice.

### 4. Measure cost and acceptance

A 60 Hz display has 16.67 ms per refresh, a 30 Hz camera provides a new image every 33.33 ms. A hand moving at 900 px/s travels 45 px during a 50 ms delay. A fixed age threshold alone cannot enforce edge alignment. Bound stale use by residual error after alignment and elapsed time. Start with a proposed incremental GPU budget of 2 ms p95 on the test phone, then measure. Reuse GPU textures, avoid synchronous readback and bound asynchronous work to one latest input. Watch [ARCore CPU contention and thermal behavior](https://developers.google.com/ar/develop/performance). Report actual device numbers separately from software replays.

| Test | Required observation |
| --- | --- |
| Clear skyline, glass reflection, near-depth blob with no opaque evidence, exposure step | No spurious full blackout. Report false masked area and longest false blackout in camera frames. |
| Open hand enters, stops, leaves and fully covers the shell | Camera pixels win inside the hand, gaps show the sphere, no lingering silhouette. Measure missed area and entry/clear delay. |
| Pan, rotate and sidestep past an off-center window bar | Occlusion tracks the bar while the visible shell stays registered. Measure boundary error in pixels, coverage flicker and scale stability. |
| Missing, stale, duplicated, noisy and reprojected samples | No spurious toggling on a single missing measurement when alignment remains good. No stale history after reset or disocclusion. |
| Tracking paused or anchor lost, then recovery | Correct diagnostic reason, existing safe suppression and recovery fade. Separate these frames from mask errors. |
| Roof, bloom, spill, blackout, high and compact tiers, switch off | Existing behavior survives. Hidden light does not cross the obstruction. |

Run synthetic time sequences with known alpha and timestamps against the old and new paths. Report false positives on background, false negatives on foreground, boundary error, motion-compensated flicker and latency. Suggested starting targets on deterministic fixtures are no false full blackout, no more than one new camera frame to reveal a cleared edge with strong RGB evidence, and no leaks inside fully masked pixels. Do not present targets as measured results.

On a real phone compare both modes under the same lighting. Start without glass, then repeat through the window with the same scene. Test a still phone, pure pan and lateral translation separately. A phone model and tracking trace will narrow the diagnosis. Keep diagnostics local and image-free by default. [ARCore recording and playback](https://developers.google.com/ar/develop/recording-and-playback) is optional with permission. Its depth visualization is a preview, not metric ground truth. Without physical hardware, clearly identify the outstanding field checks.
