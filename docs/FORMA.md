# Forma on two phones

Either phone can display the catalog. The other phone uses its rear camera
to place a model above the selected photo. The phones need no network
connection or pairing.

1. On Phone 1, choose **Open catalog**. Tap **View in 3D** under Halo
   (lamp), Cove (chair) or Reed (vase). Lay the phone flat, raise the screen
   brightness and avoid glare.
2. On Phone 2, choose **Start AR camera** and allow camera access. Frame the
   whole square photo, including the black squares at top left and bottom
   right. Move closer if the squares are small. Tilt the camera slightly
   to see the gap between the model and its shadow.
3. While tracking the photo, tap another product name on Phone 1 to
   switch models. **Collection** returns to the list. **Close** exits
   the viewer.

The chooser and catalog never request camera access. The Forma viewer processes
frames on the camera phone without saving or transmitting them. Closing it or
putting the app in the background stops capture. **Night Sphere** opens the
[skyline demo](../README.md) separately. Android diagnostics can still target
`com.mejdi14.kmp_ar_playground.MainActivity` directly.

## Choose a tracking mode

Phone 1 controls which codes appear over the photo. Phone 2 controls how
the camera tracks it. Set them separately. Both start with **Two codes**.
Changing the viewer mode clears the previous lock. Choosing another
product on Phone 1 restores both codes.

| Phone 2 viewer | Phone 1 catalog | What to expect |
| --- | --- | --- |
| **Two codes** | **Two codes** | Frame both codes together to start. One remaining code can keep the model moving briefly. Show both again to recover. |
| **One code** | **One code** | The top-left code alone can start and maintain tracking. Either corner works. If both are visible, the viewer uses the pair. |
| **Screen lock** | **Two codes**, then **No codes** | Keep both codes visible until Phone 2 says **Screen lock ready**. Hide the codes and keep the photo in view. The source should change to **Photo details**. |

The viewer shows which source last located the model. In **Screen lock**,
the model can appear from the pair before the photo is ready. The viewer
checks for matching details away from both code areas in a later frame.
If the cue stays off, hold steady, reduce glare or move closer while keeping
the whole square in view. Leave both codes visible if the photo lacks detail.
After losing the model, show both codes again and wait for a fresh cue.

## Resize and try elsewhere on iPhone

When the product name appears, pinch on the camera view or tap **−** and
**+** to resize the model. The buttons change the multiplier by 0.25×.
The range is 0.25× to 4×. Tap the circular arrow to reset to 1×. The
multiplier stays selected through tracking loss and mode changes until
you close the viewer.

1. With the desired product visible, tap **Try elsewhere** on the iPhone.
   The viewer keeps that product. You can move Phone 1 out of the way.
2. Move the iPhone slowly over a well-lit table. When prompted, tap near
   the center of the tabletop to place the model. At 1×, its longest
   dimension is **15 cm**. All three products use this preview size
   regardless of their actual dimensions.
3. Drag with one finger to slide the model along the table. Tap again
   to place it at another spot facing you. Pinch or use the same size
   controls to adjust it in place.
4. Tap **Back to catalog**. The viewer keeps the selected tracking mode.
   Show both codes again, or either one in **One code** mode.

Table placement requires ARKit world tracking. An unsupported iPhone
can still resize the photo preview. The Android viewer tracks the photo
at its default size. Either platform can display the catalog.

## Tracking limits

Motion blur, reflections and steep angles can interrupt tracking. Only a
new measurement extends visibility. The hold and fade times below apply
to all modes. The one-marker time limits apply only to **Two codes**.

- **iPhone viewer** — For up to 900 ms after the last pair, one matching
  marker can update position and make small tilt corrections while tracking
  remains active. Large jumps and poor fits are rejected. The model and
  shadow stay fully visible for 260 ms after the last accepted measurement,
  then fade together and disappear at 420 ms, even if camera frames stop.
  In **Two codes**, a single marker cannot restart tracking or extend
  the 900 ms window.
- **Android viewer** — One matching marker can update position for up to
  450 ms after the last pair. The model disappears without a fade once the
  last valid measurement is more than 240 ms old.

In photo mode at 1×, the model spans 64% of the displayed photo width
along its longest dimension, with its base lifted 8.5% above the screen.

In table mode, ARKit needs a detected horizontal surface within 3 m.
Glare, dim light and plain or transparent surfaces can make detection
unreliable. ARKit may also detect other horizontal surfaces. Dragging
stops at the detected boundary. Scan more of the table or tap again if
needed. After backgrounding or restarting an interrupted session, scan
and tap again to establish a fresh placement.

The apps use native camera and graphics APIs with a shared Kotlin tracker.
See the [asset guide](../tools/forma/README.md) for the offline export tools,
catalog photos and FRM1 mesh layout.

## Two-phone comparison

Run with Android displaying the catalog and iPhone viewing it, then swap
roles. Use the same product and camera angle for each mode.

1. **Two codes** — Start with both visible. Switch Phone 1 to **One code**
   for two seconds. Expect a brief follow, then loss. Restore both to recover.
2. **One code** — With just the top-left code visible, switch Phone 2 to
   **One code**. Expect tracking to start and continue beyond two seconds.
   Hide the last code until the model disappears. Restore one to recover.
3. **Screen lock** — Select it with no codes visible. Expect framing guidance.
   Show both codes. With the photo details obscured, the pair can still
   place the model, but the ready cue should stay off. Reveal the photo,
   wait for **Screen lock ready**, then select **No codes**.
   The square should stay fixed as the overlays change. Pan gently and check
   that the model follows the photo. Cover the photo for two seconds. The
   model should disappear and stay gone when only the photo returns. Restore
   both codes to recover.
4. With codes hidden and photo tracking active, switch viewer modes and
   back. Expect no previous model or ready cue until you frame both codes
   again. Try a different product and check the new name and source.

### Default mode and camera checks

Return both phones to **Two codes** for these checks.

- Start with camera permission unset. The chooser and collection should
  show plain photos without a permission prompt. Each **View in 3D** action
  should add exactly two markers to the selected square photo.
- Deny access in the viewer. Settings should offer a way to restore access.
  Return and frame both markers. The name and model should match the photo.
- Pan slowly, move closer and tilt the viewer. The shadow should stay on
  the photo with the model above it. On iPhone, briefly cover one marker
  while moving gently. With a clear view of the other marker, the model
  should keep following the photo. Keep one covered for two seconds and
  expect tracking to expire.
- Reframe both markers, then cover both. On iPhone, expect a short hold
  followed by a smooth fade of the model and shadow over the camera feed.
  The name should give way to framing guidance as the model disappears.
  Reveal one marker and expect no model. Reveal both to recover.
- Switch products with one marker covered. The new name and model should
  appear together only after both new markers are in view. Rotate the viewer
  and check that the preview stays upright and tracking recovers with both
  markers in frame.
- Background and resume the viewer. It should release the camera and acquire
  the target again on return. Close it and open **Night Sphere** to check
  that the camera is available to the skyline demo.

### iPhone viewer checks

- Resize with both buttons and a pinch. Check both limits, reset to 1×,
  then choose 1.5×. Cover and reframe the markers. Expect 1.5× and the
  same fade and recovery as before.
- Choose **Try elsewhere**. Switch products on Phone 1 and move it out
  of view. Expect a live camera with guidance, then the original product
  at 1.5× (about 22.5 cm) after tapping the table. Walk around it and
  check that its base stays in place. Drag to an edge, tap a new spot
  and resize. The shadow should stay under the base.
- Rotate in both modes and increase the system text size. Check that the
  controls remain reachable, the camera stays upright and gestures work
  in the open camera area. With VoiceOver, check the size and button labels.
- Background and resume in table mode. Expect the same product and size
  with a fresh scan. After a camera error, **Try again** should restart
  tracking. Repeat **Back to catalog** and **Try elsewhere** with different
  products. Expect each scan to pick up the current photo. Close during a
  switch and check that another camera session can start.
