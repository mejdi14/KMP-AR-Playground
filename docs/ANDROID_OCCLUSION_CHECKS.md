# Night Sphere foreground checks on Android

## Reproduce the window test

1. Open the camera, aim at a well-lit textured scene and let tracking settle. Choose **Skip scan → Use center**. Set diameter to 160 m and distance to 600 m, then **Lock**. Keep the view clear for a second. If using the scan instead, tap the clean view to restore controls.
2. Open **Display**, scroll to **Occlusion diagnostics**, select **STATUS** and choose **Done**. Aim the yellow center cross at the object of interest. Check that the camera and local anchor both track, the label says **mesh** and fade reaches 100%. A stalled frame, invalid pose, paused camera or anchor loss hides the entire object before masking. The existing recovery fade takes 220 ms. A tracked mesh can also be outside the viewport.
3. Alternate **DENSE**, **RAW** and **FUSED** under **Display**. These replace the rendered scene with a camera overlay. Near samples appear orange, distant samples blue, missing samples uncolored. Raw opacity follows confidence. Green shows the resolved obstruction including any marked bar and roof. Compare a thin asymmetric feature with its image at each rotation. Look for shifts, inversion, edge smear and filled glass. **STATUS** restores the rendering with text. **OFF** hides diagnostics.
4. Keep the phone still. Move a spread hand into the sphere, pause for two seconds, close the gaps to cover the whole sphere, then withdraw it. Check the fingertips, gaps, full cover, glow and first clear frame. Repeat while panning slowly, then while stepping laterally. Repeat without glass and through the window. Try a change in lighting and a reflection separately. Return to **Display** to compare **Automatic occlusion** on and off. Off disables image, depth and bar masking. The roof remains independent.
5. For a missed vertical frame, enable automatic occlusion, choose **Window bar**, enter range and width in cm and aim at its center. Choose **Mark at center**. Check the strip during a sidestep. Re-mark with an adjusted range if it slides. **Clear bar** removes it. This models one upright strip extending vertically through the view, facing the original observer. Reset and successful realignment clear it.
6. Move to a blank area, return to the same landmark and test pause/resume. Check for tracking or anchor exits separately from masking. Repeat with a roof and a marked pavement, including a dark animation interval. Compare compact and high quality on suitable devices. Compact is selected above 1920 × 1080 pixels or without a renderable HDR target.

Diagnostics start off. No camera or depth images are saved or uploaded. For a local text-only trace on a debug APK, launch a fresh activity from the SDK platform tools, then choose **Open camera** on the phone. The launch flag only enables status and tagged diagnostic text. Stop the trace by choosing **OFF** and relaunch normally without the flag to clear the opt-in.

```sh
adb shell am start -n com.mejdi14.kmp_ar_playground/.MainActivity --ez occlusionDiagnostics true
adb shell logcat -d -s NightOcclusion:D NightSphereAR:W
```

The status display samples about every 150 ms and on changes of exit reason. Times are nanoseconds. The first stamp is the AR frame clock. Android gives the camera timestamp. Y, D, R and C denote camera luma, dense depth, raw depth and raw confidence. Each has a last outcome, repeat count (×) and rejection count (!). The crosshair reports the center grid sample in millimeters, raw confidence from 0 to 255 and automatic coverage M. Shell percentage estimates grid coverage over a projected cut disk before mesh ordering, edge refinement, manual strip and roof. Use **FUSED** to inspect actual final visibility. CPU time covers acquisition through upload. GPU time covers the automatic mask draw where disjoint timer queries work. It is an earlier available sample. Δ is the interval between processed images. These samples exclude display and sensor latency.

## Implementation and limits

The renderer keeps the original display-oriented view, local reference, projection, shell and plinth. The detection grid has 160 cells on its long side. ARCore transforms NDC separately to image-normalized luma and texture-normalized depth. The buffers are sampled with their own dimensions, row and pixel strides, then closed individually. The image timestamp must agree within 1 ms with the Android capture clock. Dense data expires after 50 ms and raw after 120 ms. These are engineering limits. Only use raw confidence acquired from the same frame and geometry with a timestamp matching the measurement or its current reprojection. [ARCore Frame](https://developers.google.com/ar/reference/java/com/google/ar/core/Frame) describes the raw pair and the separate camera clock. A repeated raw timestamp cannot refresh history on its own.

A narrow rigid feature needs contrasting edges, aligned depth discontinuities and neighboring support along its length. Strong conflicting raw depth vetoes the measurement. Current geometry is projected forward with translation, nearer samples winning collisions. Image agreement bounds reuse during missing depth to 180 ms, with decay after 80 ms. A broad flat pane alone provides no contour evidence. Rotation aligns a clear luma reference. Median gain, offset and residual estimates compensate exposure. Spatially coherent changes can mask a hand independently of missing depth. The reference refreshes on clear frames after 400 ms and is bounded to 12 seconds. Large changes or insufficient overlap invalidate alignment. The automatic path cannot reliably distinguish reflections from motion, infer a stationary object in the initial image, recover an entire lens obstruction, or separate fingers that match the background or fall between samples. Very long holds, severe parallax or tracking resets can require clearing the view again.

The GPU weights neighboring coverage by current camera luma near boundaries. Axial D16 is converted to meters for ordering, packed in 4 cm increments. The enclosing 1.1-radius bound includes the lip. When it comes within 11 axial meters, the mesh pass compares each supported tap against reciprocal fragment W with an uncertainty band. Greater visibility wins overlaps to select the closest surface. Image-only motion assumes an obstructing near object when no usable metric sample exists. The automatic mask and manual roof gate energy before bloom. The final pass restores unmasked alpha before applying fractional visibility once to the composite, including glow, spill and contact shadow. Repeat display pulses reuse the resolved mask while the animation advances. No model, network service or synchronous GPU readback runs in the app.

## Deterministic results

Run from the root with the toolchain in [Build checks](BUILD_CHECKS.md).

```sh
./gradlew :androidApp:assembleDebug :androidApp:testDebugUnitTest :androidApp:lintDebug \
  :sharedLogic:testAndroidHostTest :sharedUI:testAndroidHostTest -Pkotlin.compiler.execution.strategy=in-process
python3 -B androidApp/Tests/replay.py
python3 -B androidApp/Tests/shutter.py
```

The JVM replay exports 40 timestamped steps, including two tracking resets. SwiftShader compares the production mask with a numerical reconstruction of the former four-tap 3.5–4 m shader on identical dense inputs. The 640 × 360 evaluation weights fractional errors inside a fixed cut-disk region at 600 m. The 160 × 90 labels and guidance are enlarged together, so this measures decisions on known synthetic boundaries. It does not measure optical registration or fine detail on a phone.

| Metric | Previous | Current |
| --- | ---: | ---: |
| Background area falsely masked | 9.730% | 0.000% |
| Foreground area missed | 96.718% | 1.156% |
| Lower-contrast hand alone missed | 100% | 25.75% |
| Longest false cover above 98% of clear shell | 2 frames | 0 frames |
| First hand frame exceeding 90% coverage | Never reached | Entry frame |
| Clear delay below 1% | 0 frames | 0 frames |
| Bar detected during pan, translation and missing depth | 4/5 | 5/5 |
| Max center-row edge error when detected | 0 px | 0 px |
| Mean absolute change in registered bar crop | 0.1250 | 0.0000 |

At 1920 × 1080 both high and compact passed roof union, finger gaps, complete obstruction, nearby mesh ordering, bloom, spill, shadow, blackout and removal checks. The ten-pose replay measured peak center error of 0.00396 px and silhouette error of 0.54063 px. These results do not establish the apartment outcome.

## Phone observations

The first diagnostic build ran on a phone with Android 13. Across 152 sampled mesh reports, all 152 dense timestamps equaled the camera image timestamp. Relative to the AR frame timestamp, 127 were ahead and 25 behind. The earlier one-sided age test would have rejected the 127 ahead. The first diagnostic build also rejected all 152 current luma samples by requiring exact equality with AR time. Raw confidence followed image time while raw measurement timestamps could be older. The trace separately contained camera pauses with insufficient features and anchor exits. These observations motivated the camera-clock and reprojection checks above. No labeled images were collected.

The observed image offsets ranged from −0.267461 to +0.699862 ms. Applying the revised 1 ms tolerance to the recorded offsets admits all 152. Of those, 105 raw measurements were within the new 120 ms age window. This checks timestamp eligibility only. It cannot verify confidence, image alignment, supported foreground or timing in the corrected build. In the first diagnostic build, the CPU measurement across 152 mesh reports had a median of 5.90 ms and p95 of 18.77 ms. The available GPU mask results across 151 reports had a median of 1.079 ms and p95 of 1.083 ms. The luma path was inactive because of the rejected timestamps. These are sampled diagnostics from the intermediate build, unsuitable as performance estimates for the final APK.


The final build passed 32 app tests, 43 shared logic tests and one shared UI host test. Lint reported zero errors, 11 warnings and one hint. The shutter replay passed at all four sampled times. Gradle installed the debug APK on the same phone and Android reported a successful cold launch in 891 ms. The remaining field checks are current image acceptance, raw support, final CPU and GPU cost under sustained load, camera/depth alignment through rotations, actual window transparency, finger gaps and stationary, pan and sidestep registration. Use the procedure above and keep test observations separate from the synthetic percentages.
