# iPhone occlusion diagnostics

## First run

1. Install the iOS app from Xcode. Place a sphere and wait for the reveal to finish. Touch and hold the camera in Clean View to show the controls, pause playback and scroll down to **Occlusion diagnostics**. Keep **Automatic occlusion** on. No launch arguments are needed.
2. Start with **B8 · People + walls**, **Extra ARKit streams** off and **Fast burst** off. Use the same quality, lighting, landmark correction and viewing position for each comparison. Leave the manual roof empty for the first series. All baselines retain the manual roof.
3. Return to Clean View. The top bar shows the baseline, selected source, tracking state and tracking fade. Tap **Record 4s**. Start in clear sky, pan across the frame, hold briefly and return. The camera and sphere remain live. You can stop early.
4. Use **Share capture** or the top share icon to save the `.occlusion` file to Files or AirDrop it to a Mac. Name the copy with the baseline and subject. Back in the locked controls, delete the temporary capture before starting another. Files contain full camera imagery, including areas outside the displayed crop. They stay in the app's temporary directory until deleted or purged by iOS. Share only deliberately and keep captures outside Git.
5. Repeat with **B4**, **B5**, **B1** if available, then **B0**. Repeat the same route with a curtain, a moving hand and a hand held across the sphere, separately. Include clear-sky exposure changes and a fixed-phone control. Use a safe indoor opening to test without glass. Record whether a pane was present. A comparison between separate runs is sensitive to camera movement and light.
6. For a fast hand withdrawal, enable **Fast burst**. Start the motion just as you tap **Burst 1s**. The first 20 fresh frames can fill the image budget in about one third of a second at 60 Hz. The rest of the second still has timing and state records. Use B6 to separate temporal hold from continuing evidence.
7. For B2 on depth devices, enable **Extra ARKit streams**. This reapplies the same world-tracking session configuration without resetting tracking or removing anchors, clears foreground history and requests smoothed depth. People detection already runs by default where supported. Wait for normal tracking and a clear view. Check the streams listed and rerun B8 in this configuration for comparison. Missing options mean the combined configuration was unsupported. Turn diagnostics off to restore the normal sensor configuration and filter. The independent Automatic occlusion switch is preserved.

## Baselines

| Control | Automatic foreground path |
| --- | --- |
| B0 | Disabled. Any manual roof stays active. The independent Automatic occlusion switch also forces this mode when off. |
| B1 | Current scene depth with matched confidence, using the existing distance test directly on the native grid. |
| B2 | Same direct test on smoothed depth and its own confidence. |
| B3 | Current depth with the existing quarter-resolution mask and luma edge guide. No image differences, spatial filling or hold. |
| B4 | Previous production filter. It trusts near depth and image differences, so a distant city can hide the sphere. Kept for comparison. |
| B5 | B4 without reference-image difference evidence. Color-guided spatial support and history remain. |
| B6 | B4 without the temporal hold term. Reference comparisons and refresh remain active. |
| B7 | ARMatteGenerator half-resolution people alpha from the same frame, without depth gating. |
| B8 | Production filter and default. ARKit people matte, plus LiDAR surfaces confirmed by parallax between recent camera images. LiDAR also completes a partly detected hand. Unconfirmed depth leaves the sphere visible. The resolved panel shows this wall and hand mask. See [How B8 decides](#how-b8-decides). |
| Image differences only | Camera branch of B4 without depth or person input. |

Switching modes clears foreground history. B1, B2, B3 and B7 have no substitute input when a sensor is absent. B3 can produce an empty mask if texture binding fails. Depth is ARKit's fused estimate. “Depth only” excludes the app's RGB-based filter.

## How B8 decides

Depth alone never hides the sphere. LiDAR invents near readings over sky and city, even at full confidence.

- **Walls** need parallax. The filter keeps an older and a newer reference view, so a surface that has only just entered the picture still has something to compare against. It collects this proof while no sphere is on screen, and choosing or placing a sphere keeps it. Tracking loss, realignment or a new session clears it. Without sideways movement there is no proof, and the wall stays uncovered.
- **Plain surfaces** vote with faint shading. A plain sky that matches a distant view better than a near one stays clear.
- **Direction reversal.** A verdict no longer spreads across scenery that has just been uncovered. The 70 ms easing starts from the previous picture only where the surface was in view, so the city does not inherit a halo.
- **Hands.** Person detection has to find part of the hand. The mask may then grow into the lowest-confidence LiDAR readings, but only where brightness matches and the color is no cooler than gray. This keeps it out of gardens and blue sky. Gray cloud exactly as dark as the hand can still be mistaken for it. A cold white balance or a blue glove fails the color test and falls back to the detected part.
- **Edges.** Straight image edges near a proven wall set its outline. Hands keep their own outline.

Known gaps: a wall is uncovered for the first moments without movement, curtain folds can keep thin uncovered slits, and a small patch can survive beside a frame after a fast reversal. Night sky, clear blue sky and clipped sky have not been recorded yet.

## Review on the Mac

Run from the project root using Python 3 with NumPy and Pillow.

```sh
python3 -B iosApp/Tests/occlusion_review.py ~/Downloads/window-B4.occlusion
```

Open the adjacent `.review` directory. Each sampled frame has a PNG aligned to its original display crop. Compare the sensor, image change, spatial result, hold contribution, combined evidence, resolved mask and final blocked area. White indicates more occlusion in mask panels. The depth preview maps 0–5 m to white–black with invalid readings black. Check confidence independently. The final overlay uses red for blocked regions and cyan for the projected bounding sphere. That guide ignores the cut base, plinth and glow. The `proxyBlockedPct` column is a downsampled estimate over those projected bounds, not a leakage measurement.

Use `timeline.csv` to match a PNG number to the submission ID. Inspect `events.jsonl` for full metadata, cancellations, skips, interruptions and presentation callbacks. Timestamps are monotonic seconds. A repeat draw can have the same camera timestamp and a new submission ID. Empty presentation times mean no callback was observed before closing, not zero latency. GPU timing includes diagnostic work. Profile normal performance separately without recording.

To split the camera delay, take the frame records marked `fresh` and match each to the `delivered` event with the same `cameraTime`. `delivered.time - cameraTime` is ARKit's share. `encodeTime - delivered.time` is the wait for our draw callback. `commitTime` marks the end of our CPU work, and the `present` event minus `commitTime` is GPU work plus the display queue. `delivered` is written only while recording. Captures made before it was added cannot separate the first two.

- Check `health`, `visibility` (tracking fade) and `sphereSubmitted` before attributing a disappearance to masking.
- Compare `source` (selected input), `bound` (actual texture branch), `inputs`, `rejectedInputs`, `copyFailures`, `invalidFields` and `omitted`. A missing diagnostic copy does not establish that rendering missed that input.
- If the sensor is clear and the image-change panel lights up over sky, follow the same region through reference refreshes. Compare B5 and the camera-only path. Image change is recorded only where the shader evaluates it.
- If the sensor misses a bar, compare B1 with B3 and B4. If the sensor is correct, inspect spatial, hold and resolved coverage before blaming the sensor.
- If the current evidence has cleared but hold remains, compare B6. If only final coverage is wrong, check display alignment, edge refinement and manual roof geometry.
- Check B7 on a visible person, then a hand alone. Include completely missed detections.

## Capture format and checks

Version 1 uses newline-terminated JSON records followed immediately by the declared number of binary payload bytes (zero when absent). Every frame record carries its plane descriptors with relative offsets, dimensions, byte strides and little-endian formats. Matrices are column-major. Camera Y and CbCr, sensor maps and filter grids are in sensor orientation. The final visibility plane is in display orientation with 255 clear. The stages plane packs sensor coverage, evaluated image change, spatial strength and hold in RGBA order. Evidence and resolved textures contain Y, Cb, Cr and coverage. In B8, resolved coverage is still in alpha, but green holds the direction out of the wall edge as a fraction of a turn and blue the distance to it, with zero for no edge. The reference has the same color layout with validity in alpha and its own reprojection matrix.

Recording logs submissions at draw cadence, with detailed snapshots at about 5 Hz or as fast as admitted in burst mode. Bounds are 20 snapshots, 32 MiB per sample, 256 MiB total image payload and three outstanding detailed copies. Skipped captures and failed copies are reported. Snapshot textures are blitted before reuse on the render command buffer and written on a separate queue after GPU completion. No ARFrame is handed to the writer. Suspension stops capture. No automatic upload, microphone or screen recording is involved.

With a booted simulator and the existing simulator SharedLogic framework, run `SIMCTL_CHILD_MTL_DEBUG_LAYER=1 bash iosApp/Tests/replay.sh`. With NumPy and Pillow installed it also decodes the synthetic trace, checking stage channels, depth, confidence, hold and visibility. The replay compares rendered pixels with recording on and off. Live ARKit buffers, recognition, device timing and the share sheet still require physical testing.
