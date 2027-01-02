# Night Sphere field check · iPhone 15 Pro

Keep recordings, measurements and Instruments traces local, outside Git. Record the build, iOS version, phone orientation, lighting, reflections, landmark range, placement settings and correction state for each run. Keep both feet inside the room and the window closed.

## Live scan on both phones

- Scan three different views in portrait and landscape. Check that every outline sits on a real building and stays on it through a slow pan, a step and a turn away and back.
- Compare the numbers with a map: distance and length of the nearest building, height of a tower. Set **Your floor** and compare again.
- Check that the circle lies on open lawn, with no tree, post, path or furniture inside, and that the readout matches the lines. Repeat in sun, shade, dusk and in a street without grass, where nothing may be offered.
- Turn away from the offered lawn and follow the hint back to it.
- Tap the dome, other ground and the sky. Check the sphere against the same landmark through a pan, a return and a brief interruption.
- Try a blank wall, darkness, a phone held still, glass reflections and a covered lens. The scan must claim nothing and offer placing by hand.
- Rotate the phone and lose tracking during the scan. It should carry on after a rotation and restart after tracking returns. Repeat with Reduce Motion.
- Measure frame times and heat during the first ten seconds, when images are read.

## Scan recordings and the arrow on iPhone

Debug builds record every scan unless **Record scans** is off. To find the switch, skip a scan and look under **Scan the Buildings**. A red **REC** label shows while a scan is recorded. The phone keeps the newest five recordings and needs 1 GB free. See [Recording a building scan](SCAN_RECORDING.md) for the format.

1. Scan as usual, also when it fails. A recording ends with the scan, or after 60 seconds.
2. Connect and unlock the iPhone. Find its name with `xcrun devicectl list devices`, then copy the recordings to a folder outside the repository. Use your own bundle identifier if you changed it.

   ```bash
   xcrun devicectl device copy from --device "<device>" --domain-type appDataContainer --domain-identifier com.kmparplayground.nightsphere --source Documents/Scans --destination ~/NightSphereScans
   ```

3. Run the review from the repository. It needs NumPy and Pillow, and FFmpeg for the annotated video.

   ```bash
   python3 tools/scan_review.py ~/NightSphereScans
   ```

4. Open `summary.md` in the `.review` folder next to each recording. On the first one, check that the replay reports no difference. Then look at one portrait and one landscape image in `views.jpg`. The drawn edges should lie on real edges.

Check the arrow during the same scans:

- It starts pointing right at about 10 cm and fills only as the scan accepts views. Holding still or turning in place must not fill it.
- Slide left from the start. After about 1.5 cm it points left and keeps what was already filled.
- Slide fast, then turn the phone without sliding. It should say **Keep sliding slowly**, then **Slide the phone, don’t turn it**.
- At the end a checkmark shows for about a second. The arrow must not cover the status or the buttons in portrait, landscape or with large text.
- Rescan, and lose tracking during a scan. Each new scan starts with an empty arrow.
- With VoiceOver the direction is spoken after the status. Repeat with Reduce Motion.

## Nearby occlusion on both phones

For synchronized iPhone recordings, baseline selection and offline analysis, see [iPhone occlusion diagnostics](IOS_OCCLUSION_DIAGNOSTICS.md).

For the iPhone, start with an unobstructed view of the skyline. Pan both ways past a solid upright and a curtain, stopping midway for two seconds. Check for blue slivers on the upright, flickering gaps in the folds and persistent cutouts after the view clears. Spread two fingers in front of the sphere, hold still for two seconds, then move the hand close enough to cover the camera briefly. Check the gaps between fingers and the first clear frame after withdrawal. Repeat with a bright sky and a dark skyline. Log exposure changes and tracking interruptions separately.

Lock the sphere at 600 m. With **Automatic occlusion** on, sweep an open hand across the display at arm’s length, then pan across a window frame. Check portrait and landscape, with and without a roof trace. Watch the finger gaps, plinth, halo and spill. The camera should remain visible over detected foreground surfaces and the sphere should reappear as they clear. Record any delay, gaps or false masking of the glass. Switch automatic occlusion off and verify the manual roof still works. Repeat after pausing and resuming. Record the device's depth support separately from people detection.

## Tracking through glass

1. Add `-SkylineLandmarkMarker` and `-SkylineTrackingDiagnostics` to the Xcode scheme’s Run arguments. With room lights off and correction off, frame a bright, stationary corner near the horizon about 500 m away. Choose **Manual**, place at center, set distance to the estimated range, diameter 160 m and elevation +80 m, then lock. The hollow magenta ring marks the original tap in the same camera frame as the sphere. Start with the corner at its center. A large tap offset biases measurements during roll.
2. Record one fixed orientation locally. Hold naturally for 15 s, pan slowly with slight roll for 10 s, take a 30 cm sideways step and return over 10 s, pan quickly until the target leaves view and return by 45 s. Finish at the starting viewpoint after at least 60 s. Keep ordinary shake. Include street traffic and a bright area that changes exposure. Note tracking loss, time without matches, jumps, return delay and any missing samples. Never count an invisible target as zero error.
3. Repeat with correction on, then repeat both runs with room lights on. Recheck in portrait and landscape in separate recordings. In a separate recovery pass, rotate, background the app, resume and return to the landmark. Check that the sphere disappears during tracking loss and resumes without an offset. Record failed recovery or any manual realignment.
4. Sample the center of the ring and the **same real corner** in visible frames at a fixed cadence (aim for 4 Hz or more), plus the first visible frame on return. Use top-left pixels from the same uncropped recording. Include the initial and final frames. Keep one CSV per run. Use the header below, leave the event empty except for `return` once, and add all intermediate samples. These three example rows only illustrate the format.

```csv
seconds,width,marker_x,marker_y,corner_x,corner_y,event
0,1920,961,540,960,540,
43.08,1920,325,512,320,510,return
61,1920,957,544,955,544,
```

Run `python3 -B iosApp/Tests/landmark_residuals.py /path/to/run.csv`. The helper subtracts the starting marker-minus-corner offset from each observed offset and scales Euclidean distances by 1920 / recording width. Report sample count and gaps with the median, nearest-rank p95, final drift and first return. Engineering goals are median below 3 px, p95 below 8 px and return below 10 px. Sparse samples can miss short jumps. Range mismatch adds parallax during the step.

## Performance and appearance

Use a signed optimized build without screen recording. Run three minute-show loops with roof and spill, then repeat with a 350 m diameter at 500 m. Check 35–45 s closely. Watch the roof, cyan-to-amber wall, unrelated lights, blackout and return to blue. Note any softness, flicker or shift at tier changes.

Use Instruments Metal System Trace for presented intervals, GPU duration and missed presentations, and Allocations for memory growth over loops and background/resume. Record median/p95 frame time, drops, peak and ending memory, tracking gaps, thermal changes and time in each tier. Look for steady 16.7 ms or 33.3 ms intervals. Diagnostics report submitted frames per second versus target, busy-queue skips, mean GPU time when available, Metal allocation and thermal state. Only the presentation trace establishes displayed cadence. Repeat once with diagnostics removed.

## Android field pass

Repeat the 60-second route and reflection conditions on a supported ARCore phone with the same estimated range and orientation. Pause animation under **Display** and watch a consistent shell edge against the same skyline corner. Check the original framing again after the pan, then run the roof and lighting sequence and repeat the lifecycle checks. Record the device, OS, AR service version, tracking gaps, return delay and any manual **Realign**. Android has no landmark marker or automatic matching. Treat this as a visual field check. Report comparable residual statistics only if you separately label a repeatable point on the paused shell against the same real corner.
