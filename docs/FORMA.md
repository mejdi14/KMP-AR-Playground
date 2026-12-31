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
3. Tap another product name on Phone 1 to switch models. **Collection**
   returns to the list. **Close** exits the viewer.

The chooser and catalog never request camera access. The Forma viewer processes
frames on the camera phone without saving or transmitting them. Closing it or
putting the app in the background stops capture. **Night Sphere** opens the
[skyline demo](../README.md) separately. Android diagnostics can still target
`com.mejdi14.kmp_ar_playground.MainActivity` directly.

## Tracking limits

To acquire a photo or switch products, the camera must see both markers for
the same product in one frame. Motion blur, reflections and steep angles can
interrupt tracking. Reframe both markers to recover.

- **iPhone viewer** — For up to 900 ms after the last pair, one matching
  marker can update position and make small tilt corrections while tracking
  remains active. Large jumps and poor fits are rejected. The model and
  shadow stay fully visible for 260 ms after the last accepted measurement,
  then fade together and disappear at 420 ms, even if camera frames stop.
  A single marker cannot restart tracking or extend the 900 ms window.
- **Android viewer** — One matching marker can update position for up to
  450 ms after the last pair. The model disappears without a fade once the
  last valid measurement is more than 240 ms old.

Scale follows the displayed photo width. The model spans 64% of that width
along its longest dimension, with its base lifted 8.5% above the screen.
This gives a relative preview without measuring the actual furniture or room.
The apps use native camera and graphics APIs with a shared Kotlin tracker.
See the [asset guide](../tools/forma/README.md) for the offline export tools,
catalog photos and FRM1 mesh layout.

## Manual checks

Run once with Android displaying the catalog and iPhone viewing it, then
swap roles.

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
