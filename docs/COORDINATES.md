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

## Skyline scan

Sample a 160 × 160 array in normalized, top-left display coordinates. Each cell averages four points on the luminance plane. ARKit uses the inverse display transform. ARCore maps three view corners into CPU image pixels and respects both plane strides. Native code releases the image before analysis. The GPU independently samples the current image for fine edges.

During mapping the shared scanner samples at intervals of at least 320 ms. It looks for a supported vertical change in luminance along a horizontal run with texture below it. A local height profile guides the white wave and helps suppress isolated foreground edges. Candidates must reproject near supported edges in the previous sample. Joint scoring favors three separated sites with room for their numbers. Without three matches the scan offers manual aim or a new scan.

Each ring marks a ray through the chosen cell center. The initial range is the manual default. The diameter targets about 52% of the smaller viewport dimension. A world-up offset of 0.555 radii accounts for the shell cut and plinth. The projected previews follow these saved world points on each tracked frame. Tap tests use the circles and number badges submitted with the displayed calibration, and commit the saved placement directly. The white grid carries no metric depth or occlusion data.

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

Observe `renderer.placement` directly for control updates. Normal tracking enters aiming with the scan active. Choose **Manual** to dismiss the scan. A manual tap or `renderer.placeAtCenter()` enters adjusting. Use `adjust(_:)`, `lock()`, `beginAdjusting()`, `cancel()` and `reset()` for edits. Reset clears the selection and waits for a new tracking sample. It does not restart the session.

### Tracking visibility

Use the current accepted frame's view and projection directly. Tracking rejects frames captured before the current run or resume boundary, repeated or backward timestamps, future frames and frames older than 200 ms. The camera remains visible during limited tracking. A stall beyond 200 ms covers the stale image. A lost pose invalidates tap calibration and suppresses world content immediately while keeping the placement. Recovery increases `TrackingHealth.visibility` from zero to one over 220 ms on fresh normal poses.

Pass this scalar through `SpherePass.encode(..., visibility:)` to the shell, base and related effects. The initial Metal pass uses fragment buffer 0 and straight-alpha blending. Preserve full opacity at steady tracking even when the display goes dark. Recalibration discards the placement before creating a new ARSession. Never project the old center into a new session.

### Live Android selection

On Android, set [session display geometry and the external camera texture](https://developers.google.com/ar/reference/java/com/google/ar/core/Session) before updating the session. For each usable image, transform the four OpenGL NDC corners to normalized texture coordinates. Use [the display-oriented camera pose and projection](https://developers.google.com/ar/reference/java/com/google/ar/core/Camera) from that same update. The background shader uses the external OES sampler. OpenGL clip depth uses −1 to +1.

Create one gravity-aligned reference at the eye when tracking begins. Express each camera in that reference using `reference.inverse().compose(displayPose)`. Use its inverse for the view. Keep the original center and orientation fixed in these local coordinates through later pose updates. This also applies to the roofline and light recipients. Google [recommends keeping anchored objects within eight meters](https://developers.google.com/ar/develop/anchors). The distant scene here is a mathematical projection. ARCore tracks only the near reference. Small angular errors in that reference can still produce large offsets at the apparent range.

A normalized tap captures the latest submitted display calibration. GLSurfaceView gives no confirmation of the exact frame visible on the panel. Validate viewport, rotation, tracking and age again before using that saved ray on the GL thread. [The ARCore timestamp has no defined clock origin](https://developers.google.com/ar/reference/java/com/google/ar/core/Frame). Compare timestamps for ordering and use local monotonic time since the last advance for the 200 ms timeout. Repeated images cannot extend the window. Absolute sensor latency remains unmeasured.

Loss hides the sphere and cancels pending taps. Valid tracked frames fade back in over 220 ms. A pause preserves the anchor and placement within the same session. Resume rebinds the texture and waits for a new timestamp. EGL context recreation rebuilds GL objects. Clearing the world invalidates the tap and placement immediately and detaches the old reference on the next GL draw. A permanently stopped reference with an existing placement needs a clear and fresh selection. Closing the session drops the entire world.
