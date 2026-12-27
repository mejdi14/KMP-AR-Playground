# Night demo field guide

For a repeatable demo, **save a daylight placement and start with default capture**. At night, first check whether tracking holds, then whether the scan found walls, then where the light lands. Increasing Spill before checking the wall outline can make an error more visible.

This study describes the iPhone Blueprint workflow and shared street shader in the development checkout. The dim-edge helper, shader and capture controls can be reviewed independently. A build also needs the Blueprint caller of `FaintEdges` and the camera composite that calls `streetShow` to exercise both visual changes. The older roof scan follows a different path. The numbers below are source thresholds and calculations. Field performance remains unmeasured.

## What to do at the window

| What you see | Likely explanation to check | Next move |
| --- | --- | --- |
| The scan starts over or the scene disappears | Tracking became limited, interrupted or stale. | Turn off room lights reflected in the pane. Hold a textured, lit corner in view until tracking is normal. Then slide slowly sideways. |
| Tracking holds but no outline appears | A turn supplied too little translation, or the roof, uprights and base lack consistent contrast. | Include the roof, windows and ground in one view. Slide the phone about a hand's breadth without retracing the same positions. |
| Walls appear with “No open lawn found” | The ground failed an independent color, texture or clearance check. | Keep the walls. Set **Your floor** and tap visible ground below the horizon. |
| The sphere sits at the wrong range | The assumed height or window spacing may be wrong. | Correct **Your floor** before placing. Street level is zero. Check the foot against a known corner. |
| Light crosses a roof or pools on the wrong surface | A missing or misaligned wall can expose the ground plane behind it. | Check the outline, realign the preset or mark the receiving area. Tune Spill last. |

**Fallback for a fixed viewpoint.** In daylight, scan from a repeatable spot, check the walls, correct the floor, lock the sphere and save the preset. Pick an unmistakable alignment landmark that stays visible after dark. From the same spot at night, wait for reliable tracking, choose **Restore Preset** and tap the original landmark again. Check a second corner before the show. The saved calibration can carry walls and finish settings. It needs a fresh alignment, and a changed viewpoint can introduce parallax. If no useful reference survives, place manually and limit lighting to surfaces you can identify.

## How a dim wall reaches the screen

1. **Tracking bounds the scan.** On iPhone, leaving normal tracking ends an active scan. Recovery while aiming starts a new one unless the user skipped scanning. An old survey callback cannot fill the new scan. A recent image may be redrawn for up to 83 ms, but only fresh images supply observations. A gap over 200 ms triggers the stall guard. These are app rules. ARKit itself depends on visible features and motion cues. [Apple, Understanding World Tracking](https://developer.apple.com/documentation/arkit/understanding-world-tracking)
2. **The survey takes a smaller image.** `SurveyFeed` averages each 2×2 group of camera luma samples, keeps half-resolution chroma for ground classification and processes one image at a time. `SurveyMap` projects the result with the sensor pose and intrinsics onto a fixed 1100×1060 grid of azimuth and vertical slope. A new origin must be at least 8 mm from every accepted origin in 3D. The cap is 60 views. A stationary pan and a return to the same point supply no extra positions.
3. **Contrast has two routes.** A view is dark when fewer than roughly 2% of visible cells exceed luma 24. Each axis step is twice the difference between two-cell means. In code units, `quiet` estimates the lower quartile of sampled absolute horizontal plus vertical steps. A gradient magnitude of at least `clamp(4 × quiet, 10, 28)` earns a full vote even in darkness. Internally these values carry a factor of 16. Below that cutoff, a coherent edge can earn half a vote.
4. **Dim edges need wider support.** The ordinary faint path needs a dominant step of at least `max(4, 2 × quiet)` and three profiles. It excludes bright islands in a dark view. For centers above 16 and at most 24, the new path adds two step units and checks nine adjacent profiles along the edge, allowing one weaker neighbor. It rejects missing or near-black taps, reversals, spikes and an unstable center. A sharp **18 → 21** boundary between two uniform regions has step 6. With `quiet = 2` it just earns half a vote. With `quiet = 3` it needs 8 and fails. The old faint path rejected both. Code 16 is a conservative heuristic for this path. ARKit supplies full-range YCbCr, so valid shadow detail can fall below that floor. [Apple, capturedImage](https://developer.apple.com/documentation/arkit/arframe/capturedimage)
5. **A vote is only the start.** Directional agreement must build to 3.4 units. Two consecutive misses clear an unsettled edge. The wall finder checks outline and structural support at views 4, 6, 8 and so on. A new wall must match in consecutive searches. For ideal aligned edges, four full votes permit confirmation at view 6. Seven half votes first reach a search at view 8 and can confirm at view 10. Noise, oblique edges and missing feet can delay or prevent this.

**No wall and no lawn have different outcomes.** After nine seconds with no measured walls the scan offers manual placement, reporting darkness first, then insufficient movement for fewer than six samples, otherwise missing building evidence. With settled walls, the scan can proceed without a lawn after seven seconds. A 10×10 ground block needs mean luma at least 25, relative standard deviation at most 12% and enough green in at least three views and 30% of its complete views. Outdoor visibility and clearance still matter. A dim lawn can fail even beside a valid wall. Floor correction uses `1.5 + 2.7 × floor` meters for eye height, overriding the window-row estimate or the 30 m fallback. It cannot supply missing walls.

## Why an already lit wall can glow too much

Camera brightness combines reflectance with existing illumination. Treating a streetlamp's bright patch as pale material gives it too much additional sphere light. Separating those quantities from one image is a research problem. [Bell, Bala and Snavely, Intrinsic Images in the Wild](https://opensurfaces.cs.cornell.edu/publications/intrinsic/)

The display-map path in `streetShow` keeps the shadow ramp from codes 6 to 22. It uses a fixed 0.009 lift and scales all material channels together by `1 / (1 + 20 × max(0, Y − 0.0181))`, where Y is the lifted material's linear luminance. This preserves the channel ratios at that stage and compresses the brightest response toward 0.05. It can also mute genuinely pale paint.

For a neutral sRGB input, decode to linear light, apply the 0.006 material floor and add the lift. The earlier lift faded smoothly from 0.009 at code 22 to zero at 63.75. The table compares the calculated diffuse material factor before source color, geometry, display power and compositing. Actual screen brightness depends on all four.

| Neutral code | Earlier factor | Revised factor | Relative change |
| ---: | ---: | ---: | ---: |
| 24 | 0.01807 | 0.01812 | +0.3% |
| 48 | 0.03243 | 0.02736 | −15.6% |
| 96 | 0.11697 | 0.03990 | −65.9% |

Three limitations matter when judging the picture.

- **Geometry.** The shader intersects ground and up to eight surveyed wall segments, with support for marked patches. Missing blockers can leak light. A single visibility ray to the sphere center makes hard diffuse shadows. A broad emitter would produce partial shadows, at the cost of more visibility work. [Physically Based Rendering, Area Lights](https://www.pbr-book.org/4ed/Light_Sources/Area_Lights)
- **Windows.** Added light fades as the largest camera channel rises from 0.38 to 0.77 and stops at 0.77. This protects many bright windows but cannot identify emitters. Dim windows can still take spill and bright paint can lose it.
- **Reflections.** Damp or wet pavement and glass use separate reflected rays to the emitting shell. Their finish settings, roughness and viewing angle still govern the highlights. The diffuse change leaves those rays and the palette fallback unchanged. Start dry with glass off.

## When to try 4K

Use the Xcode launch argument `-SkylineTrackingDiagnostics` for both runs. With no other capture argument the app leaves ARKit's choice intact. Add `-Skyline4K` for the comparison. If ARKit returns no recommended format, the label reads “4K unsupported · default”. Record the actual image dimensions and exposure time alongside nominal fps. The sent/s counter measures render submissions and can include redraws. [Apple, recommendedVideoFormatFor4KResolution](https://developer.apple.com/documentation/arkit/arconfiguration/recommendedvideoformatfor4kresolution)

Apple's iPhone 13 Pro example uses 2×2 sensor binning to reduce noise and workload at 1920×1440, up to 60 fps. The 3840×2160 example skips binning, changes the crop to 16:9 and runs at 30 fps. For tightly packed 8-bit 4:2:0, width × height × 1.5 gives 4.15 versus 12.44 MB per frame, or three times the payload before padding. At those nominal rates that is about 249 versus 373 MB/s of image data. These examples do not predict a device's memory bandwidth or delivered cadence. [Apple, Discover ARKit 6](https://developer.apple.com/videos/play/wwdc2022/10126/)

The app's own 2×2 average happens later in both modes. More source detail may help distant windows, but the survey grid stays fixed and processing larger buffers can cost views. Longer exposure can blur a slide, and overexposure can erase features needed for tracking. HDR adds processing and changes the tonal comparison. The switch leaves exposure and HDR under the existing configuration so the field comparison isolates the format choice.

## Matched field check

1. Mark the standing position and two real corners. Keep the same phone, orientation, window, room lights, model, show frame and Spill. Keep roof and ground inside both crops. At dusk and again after dark, alternate default and 4K for three paired attempts each. Exclude unsupported requests from the 4K group.
2. For each fresh scan, wait for normal tracking, slide slowly about 10–15 cm in one direction, then hold. Record tracking losses and restarts, seconds to first correct wall and to choice, false outlines, no-wall outcomes and lawn offers separately. Keep failures in the totals. Note dimensions, exposure, sent/s, busy skips, GPU time and thermal state. Compare success counts and median times for successful attempts.
3. Restore the same daylight preset. Check the second corner's offset in pixels before and after a slow pan back, using the same display size. With the show paused, compare Spill off and on at a dark wall, a lamp-lit patch, a bright window and a blocked area. Then enable wet pavement and glass separately. Record leaks and moving highlights. To isolate either code change, compare otherwise identical builds at the same capture setting with only that change varied.

**Expected signs to verify.** Coherent dim outlines may settle more often without new false walls. Deep shadow can still fail, and lawn offers may stay rare. Mid-bright surfaces should pick up less diffuse color while dark receivers retain similar response. A reflection should follow the viewing angle. Keep default capture unless 4K repeatedly improves usable detail or correct walls without more tracking losses, drift or sustained rendering pressure.

**Next priorities.** If resets dominate, address tracking conditions first. If tracking holds but surveys fail, expose accepted-view and confirmation counts before tuning thresholds. If valid walls still leak, improve receiver geometry and partial shadowing before increasing brightness.
