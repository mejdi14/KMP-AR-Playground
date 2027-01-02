# Keeping a moving display sharp at night

The building should feel fixed while the luminous face moves around its surface. The original renderer already softened edges within a pixel, filtered distant panel lines and added glow in linear light. A fast eye could still cross several pixels in one frame. A tiny reflection on a rotating droplet could also pass between pixels and vanish. Increasing bloom would brighten the whole sphere without addressing either sampling problem.

## What changed on both platforms

The Metal and OpenGL ES materials now follow the same procedure.

1. The shared animation exposes its instantaneous yaw rate in radians per second. Both renderers send it through the existing fourth component of the motion uniform. Pause and Reduce Motion supply zero.
2. In face space the cross product of the surface direction and the building's up axis gives the change in direction per radian of yaw. Only travel perpendicular to an eye, visor or hinge edge contributes to its softness. A symmetric filter approximates a short 1/90 s exposure. Combining its width in quadrature with the existing pixel footprint keeps stationary eyes sharp. Travel is capped at 0.04 radians per side.
3. The light show's tiny white reflections broaden with the projected pixel footprint. The shader reduces peak brightness using the area of a circular smoothstep. This estimate becomes approximate once the blur exceeds the highlight radius.

The exposure is an artistic choice independent of frame rate. A smoothstep edge of half-width *w* has a filter variance of *w²/5*. A box shutter of duration *T* has variance *T²/12* in time. Matching these gives a half-width near *0.65 × T × speed*. The shader uses speed divided by 144. The approximation covers yaw only. Pitch, roll, blinks and the existing spun color streaks keep their own animation.

This approach applies the velocity-based reasoning of [McGuire et al., A Reconstruction Filter for Plausible Motion Blur](https://casual-effects.com/research/McGuire2012Blur/McGuire12Blur.pdf) directly to the procedural contours. The pixel footprints follow the filtering approach in [GPU Gems, High-Quality Filtering](https://developer.nvidia.com/gpugems/gpugems/part-iv-image-processing/chapter-24-high-quality-filtering). It requires no additional render target, camera image history, pose smoothing or full-screen pass. The physical silhouette, roof mask, camera and placement stay outside the shutter calculation.

## Measured effects

The Android host test exports the actual seed-14 poses and uniforms. [The SwiftShader test](../androidApp/Tests/shutter.py) renders each turn with and without the shutter term and compares both to 17 evenly spaced instantaneous yaw samples over 1/90 s. It holds the other controls fixed. The score is mean absolute error in raw 8-bit display RGB, before optical compositing, on pixels spanning at least 16 codes in any channel during that exposure.

| Light Show time | Yaw rate (rad/s) | Moving pixels | Instantaneous error | Filtered error |
|---|---:|---:|---:|---:|
| 1.26 s | −3.83 | 6,525 | 9.43 | 1.24 |
| 4.77 s | +2.50 | 4,342 | 7.78 | 0.91 |
| 11.9 s | +2.15 | 8,677 | 4.46 | 1.26 |
| 18.1 s | −1.58 | 9,990 | 2.72 | 1.24 |

The test requires at least a 20% improvement per turn, identical silhouette alpha and a byte-identical repeat of the center pose. The Metal optical replay also checks that all four turns reach the filter and change rendered pixels. The normal Android replay compares the two platforms' composited frames when the Metal outputs are available.

For a separate spatial check, the same SwiftShader mesh, transforms and light-show uniforms were rendered at 480 × 270 with the original shader from `2ed5223` and the revised shader. The reference averages each 4 × 4 pixel block of the original 1920 × 1080 render. On fully covered pixels where the two low-resolution outputs differed, mean absolute RGB error fell from 12.55 to 6.88 at 31 s, 9.55 to 6.77 at 35 s, 11.33 to 6.60 at 39 s and 11.76 to 6.99 at 43 s. These small regions contain 79–138 pixels per frame. This check informed the 0.65 footprint weight.

## Reproduce the turn checks

Run the [standard builds and Metal replay](../README.md#reproduce-the-checks) first. Use the Android SDK's macOS SwiftShader libraries and Python with NumPy.

```sh
./gradlew :androidApp:testDebugUnitTest -Pkotlin.compiler.execution.strategy=in-process
python3 -B androidApp/Tests/shutter.py
python3 -B androidApp/Tests/replay.py
```

These are synthetic checks. On a stationary phone at night, watch a fast glance, the side hinge, the floating highlights and a pause at both 30 and 60 Hz. Repeat with a small distant sphere, then with the sphere filling a third of the frame. Check for stepped motion, a bright halo left behind a glance, disappearing glints and a shifting base. Measure GPU time on each device. Raw RGB sample error alone cannot establish perceived smoothness, tracking stability or sustained frame rate.
