# Night Sphere coordinates

## From a frame to a tap

Use meters, radians and a gravity-aligned, right-handed local tracking world. World +Y is up. Horizontal axes belong to this session and have no required compass heading. The display camera looks along local −Z with +X right and +Y up. A positive rotation obeys the right-hand rule. For example, positive yaw around +Y turns the camera left and moves a stationary forward landmark right on screen.

Use column vectors and column-major storage. With view matrix V and projection P, clip coordinates are `P * V * [world, 1]`. The camera pose is `inverse(V)`. Translation is its fourth column. Its rotation sends display-camera directions into the world. Supply a unit quaternion in **x, y, z, w** order and the matching rear-camera perspective projection with clip w = −camera z. The factory normalizes small float errors. Reject stale, nonrigid or untracked poses on the native side before extracting the quaternion.

Use the same frame, orientation, aspect-fill viewport and clip distances as the renderer. Convert tap positions from view-local points to drawable pixels by scaling each axis by drawable size divided by view size. Use a continuous top-left coordinate system from (0, 0) to (width, height). Pixel centers fall on half-integers. Do not apply a second image rotation or crop to taps.

- **iOS** — use `ARCamera.viewMatrix(for:)` and `projectionMatrix(for:viewportSize:zNear:zFar:)` with the same interface orientation. Use `simd_quatf(V.inverse).vector` for rotation and the `.x`, `.y`, `.z` components of `V.inverse.columns.3` for translation. Reserve the frame display transform for the camera image. Compare against `ARCamera.projectPoint` when checking alignment.
- **Android** — set display geometry on resize or rotation. Use [ARCore Camera](https://developers.google.com/ar/reference/java/com/google/ar/core/Camera) display-oriented pose (inverse of the view matrix) and projection from the same frame. Physical sensor pose and uncropped image intrinsics can differ. Keep camera texture coordinates native.

Pass scalar Doubles to `PlacementCamera.companion.create(origin:qx:qy:qz:qw:widthPixels:heightPixels:p00:p11:p02:p12:nearMeters:farMeters:)` in Swift. Kotlin calls `PlacementCamera.create`. Use `WorldPoint.companion.create(xMeters:yMeters:zMeters:)` for the translation in Swift.

| Element (row, column) | Swift SIMD | Android float array, zero offset |
| --- | --- | --- |
| p00 | P.columns.0.x | P[0] |
| p11 | P.columns.1.y | P[5] |
| p02 | P.columns.2.x | P[8] |
| p12 | P.columns.2.y | P[9] |

For viewport W × H the focal lengths are `fx = W p00 / 2` and `fy = H p11 / 2`. The principal point is `cx = W (1 − p02) / 2`, `cy = H (1 + p12) / 2`. The signs differ because screen Y increases downward. This assumes zero skew and positive focal lengths.

## Blueprint scan

`SiteSurveyor` reads the unrotated sensor image with the lens and pose it was taken with, on a background queue. Android passes ARCore's image as it is and averages only images 1600 pixels wide or more by two. iPhone images are averaged by two. One image is read at a time and then dropped.

`SurveyMap` collects edges in a panorama aligned with gravity. A column is an azimuth and a row is a slope, 0.0015 per cell, so a plumb building corner is always a straight column. Each new camera origin must be at least 8 mm from every accepted origin. A slow 10 cm slide gives room for ten views. A pure turn or a return to the same spot adds no vote. Nearby frames and curtains tend to shift across cells during the slide.

Strong steps add a unit of signed direction. A faint step earns half a unit if two neighboring profiles along the edge agree and the area is bright and sharp enough. Direction is compared at full strength before weighting. Two consecutive misses clear an unsettled vote. Settled edges survive occlusion. The finder checks after four views and every two views thereafter. A wall must appear in two consecutive searches.

`WallFinder` looks for two plumb corners consistent with one wall on level ground. Towers can show repeating window rows. A columned wall needs an isolated roofline and foot with at least three uprights between them and no gap wider than 55% of the wall. A more complete wall can replace a weaker piece. A width is shown only when both ends are closed, meaning the scenery beside them was seen.

The [low-rise check](BUILDING_SCAN_STUDY.md) uses the original corner endpoints in cells, even below the horizon. Both corners must reach a distinct ground line. Two aligned windows need isolated eaves or two supported roof slopes. A foreground roof continuing past both corners rules out that foot. The outline ends at the eaves and supplies neither a storey period nor interior pillars.

With eye height `h` a foot at slope `s` is `h / −s` away. A floor correction `n` takes precedence and gives `2.7 n + 1.5` m, including 1.5 m at street level (floor 0). Otherwise repeating window rows on a tall façade can give `h` at 2.7 m per storey. Ambiguous half periods are doubled or ignored, and the median reading counts. Without either source the scan assumes 30 m and marks distances with ≈.

The same panorama is judged for grass in blocks of 10 × 10 cells, using the camera's color plane. A view votes for a block when `(−Cb − 1.5 Cr) / Y` is above 0.17 and its luminance varies by less than 12%. Three votes and 30% of the views make it lawn, because a sheer curtain washes the color out of some views. In the recordings, hedges, brambles, paving and roofs stay below 0.1. Bare trees over grass are as green as a lawn but vary by 12–22%, a clean lawn by 4–13%. Calmness alone does not work: roads and roofs are calmer than grass.

`SiteSurvey.spot` offers a circle only if every block it touches is lawn. It must lie in front of all measured walls, and within the range where a block spans at most 4 m of ground. Farther away, tree crowns blur into even green. A spot in view wins, then a near one over a big one.

`BlueprintScan` keeps walls, circle and dome as geometry around the viewer and projects them again for each frame. `BlueprintFrame` holds lines and panels as twelve floats each, in display pixels, for [Blueprint.metal](../iosApp/iosApp/Blueprint.metal) and `BlueprintGl.kt`. Its eight uniforms drive the dimming and reveal in [Scan.h](../shaders/Scan.h). Near objects hide lines per pixel. A label is shown whole or not at all, because half a number reads as another number.

## Nighttime lighting

When a scan is accepted or skipped, `NightSphereExperience.useSurvey` copies up to eight confirmed walls at the corrected survey scale, strongest detections first. Each wall has two horizontal endpoints, a floor elevation and a mean height in world meters. Editing the placement keeps the walls fixed. Realigning a saved landmark translates them with the sphere and rotates them about the vertical axis, so changing the tap pitch leaves walls upright. Older presets without the optional `walls` field still load.

[StreetLight.kt](../sharedLogic/src/commonMain/kotlin/com/mejdi14/kmp_ar_playground/StreetLight.kt) converts that geometry to sphere radii in the original placement axes. The center is the origin, +Y points up, +Z points horizontally toward the original observer and +X points right. The model's turn leaves these axes alone. A header holds ground enable, wall count, wall enable and a spare. Each pair of vectors that follows holds `(ax, az, bx, bz)` and `(bottom, top, 0, 0)`. Manual patches turn off the corresponding automatic surface. The measured walls still block light.

Both renderers invert the projected ground plane through the base. For homogeneous ground coordinates `(u, v, w)`, camera `E` and center height `h = 0.418605`, the viewing ray is parallel to `(u, −h w, v) − w E`. This construction also works for walls crossing the horizon. Only positive `w` gives a visible ground intersection. [StreetLight.h](../shaders/StreetLight.h) uses the nearest surface along this ray, then tests the segment back to the sphere center for blockers. The ground response comes from the integrated shell profile. The wall response uses the visible face's incidence angle and squared distance. Both contributions use the display palette and power once, before bloom. The night factor follows iOS scene brightness and window clarity or filtered Android ARCore ambient intensity.

## Placement and edits

At tap time call `camera.place(xPixels:yPixels:parameters:)`. The normalized camera direction is proportional to `[(x − cx) / fx, (cy − y) / fy, −1]`. Rotate into the world, then compute

```text
center = tapOrigin + distance * worldDirection + [0, elevationOffset, 0]
```

Distance is range along the selected ray before elevation. `pointAt` returns the unshifted target. The defaults are 500 m range and 160 m diameter. Save the placement in the experience and use its fixed center for rendering. Move the view each frame. A session reset invalidates these coordinates.

Use `placement.adjusted(parameters:)` for edits. This recovers the original ray from the stored origin, center, range and elevation. Keep the prior value on a null result. Diameter-only edits preserve the exact center. Placement rejects a shell enclosing or touching the tap origin. An invalid tap, malformed calibration or inconsistent source range also yields null.

## Projection and clipping

For camera-space (X, Y, Z), depth d = −Z. `project(point:)` returns `(cx + fx X/d, cy − fy Y/d)` and d within the inclusive depth planes. Outside that depth interval it returns null. Side clipping uses `inViewport` so clients can retain offscreen vertices. A center leaving the screen does not imply the entire shell has left.

`projectSphere(placement:)` reports the projected world center, angular diameter `2 asin(radius / currentRange)` in radians, and uncropped tangent widths and heights in pixels. Off axis, the projected world center can differ from the silhouette midpoint. The size estimate requires the whole sphere between the near and far planes. Let the GPU clip partially visible geometry. Keep native clip-space depth conventions in the renderer.

For this distant scene, 0.5 m near and 3000 m far leave room for the default and maximum placements at the tap origin (2000 m range + 250 m elevation + 250 m radius), with additional room for normal handheld motion and a base. Keep near as large as practical for depth precision. Recheck far against current depth plus radius and base extent if travel increases.

The common tests use independent full-HD pixel fixtures and a 0.30 m right step at 500 m, which moves the sightline left by about 0.03438°. These are synthetic checks only. Camera registration and physical tracking drift require separate measurements.

### Live iOS selection

On iPhone, the drawable's presentation callback records a value-only snapshot, orientation and view bounds for aiming. Accept a tap only while tracking is normal, the geometry still matches and the presentation and camera timestamps are each within 200 ms of their respective current times. A pause, interruption, tracking loss or resize invalidates pending selections. The tap commits one shared placement. Every subsequent draw uses that same world transform with the current frame's view and projection.

Observe `renderer.placement` directly for control updates. Normal tracking enters aiming with the scan active. Choose **Skip Scan** to dismiss it. A manual tap or `renderer.placeAtCenter()` enters adjusting. Use `adjust(_:)`, `lock()`, `beginAdjusting()`, `cancel()` and `reset()` for edits. Reset clears the selection and waits for a new tracking sample. It does not restart the session.

### Floors within reach

A tap first looks for a floor ARKit has measured within 8 m. `SpherePlacement.onFloor` then uses that range and keeps the default apparent size, 0.32 m of diameter per meter. Past the edge of the floor seen so far, the depth sensor must agree with it. Tables and seats are refused. Without a measured floor the height above the ground is estimated as before, 30 m unless the scan or your floor says otherwise. That is wrong indoors: a point 2.4 m away was stored at 52 m and slid along with the phone.

iPhone then applies `SpherePlacement.atStartingSize(model:)` to every new placement, including the scan's. It keeps the ground point and uses `SceneModel.realSizeMeters`, up to 1.2 m of size per meter of distance. On a floor in reach, a model too large for that keeps the default apparent size. `SceneModel.startScale` then multiplies the result. It is 0.5 for Sphere at every distance and 1 for the figures. Android leaves `BlueprintScan.model` null and keeps fitting the sphere to the open ground.

`PlacementParameters.nearby` marks these placements. They are always under 25 m, estimated ones always at least 25 m, and dragging never crosses that limit.

`WorldLock` ties the scene to one `ARAnchor`, at the foot of a nearby model or at the spot a distant one was aimed from. When ARKit corrects its map, the view matrix follows the anchor's position and heading but never tilts. Moving the model takes a new anchor on locking.

### Tracking visibility

Use the current accepted frame's view and projection directly. Only strictly newer frames can update tracking. Reject captures before the current run or resume boundary, future timestamps and frames older than 200 ms. For up to 83 ms after a normal capture, Metal can redraw that image and pose with a new animation sample. The redraw leaves the original capture time, tracking deadline, landmark registration and sample count intact. The camera remains visible during limited tracking. A stall beyond 200 ms covers the stale image. A lost pose invalidates tap calibration and suppresses world content immediately while keeping the placement. Recovery increases `TrackingHealth.visibility` from zero to one over 220 ms on fresh normal poses.

Pass this scalar through `SpherePass.encode(..., visibility:)` to the shell, base and related effects. The initial Metal pass uses fragment buffer 0 and straight-alpha blending. Preserve full opacity at steady tracking even when the display goes dark. Recalibration discards the placement before creating a new ARSession. Never project the old center into a new session.

### Live Android selection

On Android, set [session display geometry and the external camera texture](https://developers.google.com/ar/reference/java/com/google/ar/core/Session) before updating the session. For each usable image, transform the four OpenGL NDC corners to normalized texture coordinates. Use [the display-oriented camera pose and projection](https://developers.google.com/ar/reference/java/com/google/ar/core/Camera) from that same update. The background shader uses the external OES sampler. OpenGL clip depth uses −1 to +1.

Create one gravity-aligned reference at the eye when tracking begins. Express each camera in that reference using `reference.inverse().compose(displayPose)`. Use its inverse for the view. Keep the original center and orientation fixed in these local coordinates through later pose updates. This also applies to the roofline and light recipients. Google [recommends keeping anchored objects within eight meters](https://developers.google.com/ar/develop/anchors). The distant scene here is a mathematical projection. ARCore tracks only the near reference. Small angular errors in that reference can still produce large offsets at the apparent range.

A normalized tap captures the latest submitted display calibration. GLSurfaceView gives no confirmation of the exact frame visible on the panel. Validate viewport, rotation, tracking and age again before using that saved ray on the GL thread. [The ARCore timestamp has no defined clock origin](https://developers.google.com/ar/reference/java/com/google/ar/core/Frame). Compare timestamps for ordering and use local monotonic time since the last advance for the 200 ms timeout. Repeated images cannot extend the window. Absolute sensor latency remains unmeasured.

Loss hides the sphere and cancels pending taps. Valid tracked frames fade back in over 220 ms. A pause preserves the anchor and placement within the same session. Resume rebinds the texture and waits for a new timestamp. EGL context recreation rebuilds GL objects. Clearing the world invalidates the tap and placement immediately and detaches the old reference on the next GL draw. A permanently stopped reference with an existing placement needs a clear and fresh selection. Closing the session drops the entire world.
