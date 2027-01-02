# How the sphere can light a nighttime street

**Start with a pool of colored light on the ground and a softer wash on the walls facing the sphere. Add a moving reflection only where the street is wet or the glass is reflective.** For the skyline viewed through an apartment window, the most valuable improvement is knowing where the pavement and walls are. A stronger halo alone will also brighten the sky.

**Implementation update.** [Automatic nighttime ground and building lighting](../README.md#see-the-sphere-light-the-street) is now implemented on iOS and Android. These are phases 1 and 2 of the rollout. Both use the current display palette. Directional sampling of the artwork, wet reflections and city reflections on the shell remain future work.

The original study below describes the camera composite before this change, including the manual workflow and the measurements that motivated automatic lighting. The light is visible in the AR view only.

[Try it now](#try-the-existing-effect-now) · [Current renderer](#what-the-app-already-does) · [Measurements](#four-experiments) · [Implementation](#recommended-implementation) · [Acceptance tests](#integration-and-acceptance) · [Reproduction](#reproduce-the-study)

**The main findings**

- **A dark street needs careful exposure handling.** On the test wall, raising spill from 25% to 100% added only one extra blue level to a near-black pixel and 42 extra levels to a mid-dark one. A global increase can overpower one surface while missing another.
- **The show can light opposite sides in different colors.** At four seconds in Liquid Ballet, the two halves viewed from opposite sides were predominantly blue and green. The current wall and road share one tint.
- **Dry light and a wet reflection can be hundreds of meters apart.** In the 500 m example the strongest modeled dry band is near the base. The front equatorial panel reflects much closer to the viewer. A pavement patch centered at the base can miss the reflection.

## What should be visible

| Surface or effect | What to look for as the phone moves |
| --- | --- |
| Dry asphalt, concrete or grass | A broad colored pool fixed to the ground. It follows the show, preserves texture, weakens quickly with distance and never forms a second sharp face. |
| Opaque wall | More light on exposed surfaces facing the sphere. A surface facing away can receive little or none. Preserve window frames, lit signs and existing shadows. |
| Wet road or puddle | A broken, softened, inverted image that slides according to viewing angle. A puddle away from the base can catch a bright reflection. |
| Reflective façade | Only panes with a plausible reflection path show the display. Individual panes can interrupt it. |
| Air and lens | A small halo around the bright silhouette. Bloom is independent of the light on the street. |
| Lights from the city on the sphere | Faint glints on dark housing, rails and plinth glass. The LEDs dominate when on. This is the reverse light path. |

### Try the existing effect now

Lock **Sphere** and run **Light Show**. On iPhone open **Lighting**. On Android use **Façade** and **Pavement** in the locked controls and adjust strengths under **Display**. Mark a visible piece of wall and a separate strip of ground extending out from the base. Keep both outlines inside those surfaces. Correct their distances with a small sideways step. If another building hides the ground, leave the pavement empty.

Set Bloom to zero, compare Spill at 0%, 25% and 50%, then bring Bloom back gradually. Look for the wall texture to change color during the cyan and amber phases. Pause and pan back to the original view. The glow should move with the building, the tint with the marked surface. A marked patch inside **Building in front** will also be masked. Dark glass, clipped blacks and bright signs make poor test targets.

## What the app already does

1. [CharacterAnimation](../sharedLogic/src/commonMain/kotlin/com/mejdi14/kmp_ar_playground/CharacterAnimation.kt) supplies a linear RGB palette and a separate power envelope. The full-surface pieces use authored spill colors. The Light Show fades through black. [NightSphereExperience](../sharedLogic/src/commonMain/kotlin/com/mejdi14/kmp_ar_playground/NightSphereExperience.kt) defaults to 25% spill and 35% bloom. It stores one façade and one pavement area, initially empty. That is why a newly placed sphere can glow without lighting the street.
2. [SpillRegion](../sharedLogic/src/commonMain/kotlin/com/mejdi14/kmp_ar_playground/SpillRegion.kt) stores an angular rectangle at a chosen distance. Both [Swift](../iosApp/iosApp/SpillLighting.swift) and [Kotlin](../androidApp/src/main/kotlin/com/mejdi14/kmp_ar_playground/DisplayLighting.kt) face the rectangle toward the original tap origin. They reproject it as the phone moves. This is useful as a selection boundary. Its normal generally differs from the physical wall or road normal.
3. For each patch the host evaluates `1 / (1 + 0.085 × (q² − 1))`, where `q = max(1, distance from patch center to sphere center / radius)`. A feathered boundary and a gradient favor the near side. The entire patch shares one central distance gain. Only the pavement additionally uses a horizontal plane through the base, in sphere-radius units.
4. [Camera.metal](../iosApp/iosApp/Camera.metal) and [NightShaders.kt](../androidApp/src/main/kotlin/com/mejdi14/kmp_ar_playground/NightShaders.kt) use the larger patch response in overlap, preserve deep gaps and bright lights, mix the camera texture toward gray, add color with a soft limit in linear space and then apply bloom. They protect the shell and gate the result with visibility, tracking and reveal. The pavement darkens at contact. Its streak `1 / (1 + 2.8 × localX²)` is fixed in building coordinates. No reflected ray selects which LED the viewer would see.
5. [SceneLight.swift](../iosApp/iosApp/SceneLight.swift) estimates outdoor brightness, exposure changes and window glare. [OpticalPass.swift](../iosApp/iosApp/OpticalPass.swift) already uses this information for the building and shadows. Its separate ground shadow fades with daylight and clarity. The marked spill tint uses the animation directly. [SkylineGl.kt](../androidApp/src/main/kotlin/com/mejdi14/kmp_ar_playground/SkylineGl.kt) currently reads ARCore pixel intensity in the figure branch. Neither sphere path samples a live city reflection map.

**A range mismatch matters indoors.** [SpherePlacement](../sharedLogic/src/commonMain/kotlin/com/mejdi14/kmp_ar_playground/SpherePlacement.kt) supports a measured floor below 25 m. [SkylineRenderer.swift](../iosApp/iosApp/SkylineRenderer.swift) has an ARKit floor hit path. [AndroidNightSphereState.kt](../androidApp/src/main/kotlin/com/mejdi14/kmp_ar_playground/AndroidNightSphereState.kt) uses estimated ground for ordinary manual placement. Both lighting editors and `SpillRegion` enforce 25–2,000 m. A correctly placed sphere at 5 m cannot have a manually calibrated 5 m patch. Changing the slider alone would leave validation, projection and saved calibration wrong.

## Four experiments

### 1. Why dark ground can look unlit

[Android probe](../androidApp/Tests/night_spill.py) renders a 256-step neutral ramp through the exported GLES composite on SwiftShader. Each pixel samples the center of the test façade, using its measured shader gain of 0.84044, the blue show palette at 0.7 seconds, full emission and visibility, an empty shell and no bloom, shadow or mask. Numbers are **added blue channel levels** on a 0–255 output. They measure a specific shader path, not illuminance.

| Input gray | 0 | 6 | 8 | 12 | 16 | 24 | 32 | 48 | 96 | 160 | 197 | 255 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Current, 25% | 0 | 0 | 0 | 2 | 7 | 16 | 21 | 27 | 41 | 17 | 0 | 0 |
| Current, 65% | 0 | 0 | 0 | 6 | 14 | 33 | 41 | 53 | 73 | 34 | 0 | 0 |
| Current, 100% | 0 | 0 | 1 | 8 | 20 | 43 | 54 | 69 | 88 | 44 | 0 | 0 |
| CPU trial for a confirmed dark material, 25% | 0 | 0 | 1 | 7 | 12 | 17 | 21 | 27 | 41 | 17 | 0 | 0 |

The shader gates the brightest encoded channel with a rising smoothstep from 0.026 to 0.11 and a falling one from 0.38 to 0.77. A dark surface then gets penalized again because its linear camera value is used as a reflectance estimate. At code 8, even maximum spill barely registers. Brightening everything would quickly overpower the midtones.

The CPU control matched the existing shader within one level across the ramp at all four strengths, including zero. The trial moved only the lower transition to 6–22 codes and imposed a 0.006 linear floor on the neutral reflectance proxy. It exposed a cost. Across input codes 10–14, the output blue range grew from 7 to 10 levels. A single-pixel gate can amplify sensor noise. Test a stable neighborhood estimate for the gate and keep the original camera detail for the final pixel. Apply the extra lift only to confirmed receivers. A black opening and black asphalt can have identical pixel values.

### 2. Can one color represent the whole sphere?

I rendered the 16 numbered artworks at 1 and 4 seconds each from opposite local X directions, at 6.25 radii. I rotated the projection and viewer together, leaving each animation pose fixed. I averaged fully covered linear RGBA16F shell pixels above the plinth before camera response, masking and bloom. These projected means include the artwork and material falloff. They measure directional differences rather than flux reaching a specific wall.

| Artwork at 4 s | Mean RGB viewed from −X | Mean RGB viewed from +X | Implication |
| --- | --- | --- | --- |
| Golden Tide | 0.2705, 0.1122, 0.0387 | 0.2727, 0.1131, 0.0388 | One cue works well here. |
| Liquid Ballet | 0.0268, 0.0548, 0.1408 | 0.1085, 0.2712, 0.1767 | One side is blue, the other green. |
| Moon | 0.4923, 0.4474, 0.4404 | 0.0092, 0.0143, 0.0384 | A uniform cue loses the dark hemisphere. |

Across the 32 pairs the median maximum absolute channel difference was 0.0624. Earth at 1 s reached 6.4788 in blue. [Displays.h](../shaders/Displays.h) deliberately allows extended highlights, including an atmospheric rim tied to the original viewing axis. Directly feeding unrestricted HDR peaks to nearby walls could flood them with blue. Bound the total power per style and use the artwork to distribute it.

### 3. How far should the dry pool extend?

The [numerical model](../tools/night_spill_study.py) uses the [procedural profile](../sharedLogic/src/commonMain/kotlin/com/mejdi14/kmp_ar_playground/SphereProfile.kt). With radius `R`, its center is `0.418605 R` above ground. The luminous shell ends at local `y = −0.36 R`. A full luminous ball would extend through the street. I modeled the plinth as an opaque cylinder as wide as its widest ring, about `0.987 R`. This overstates blockage near the bevels.

For a uniform emitter and a white matte ground, integrate over visible shell area, including both the emitter and receiver angles. The reference follows the [area light model](https://www.pbr-book.org/4ed/Light_Sources/Area_Lights) and [Lambertian reflection](https://www.pbr-book.org/4ed/Reflection_Models/Diffuse_Reflection).

```text
w = normalize(sourcePoint - groundPoint)
T = integral(visible × max(Nground·w, 0) × max(Nsource·−w, 0)
             / (pi × distance²) dArea)
```

| Horizontal distance from sphere axis | 1 R | 1.1 R | 1.5 R | 2 R | 3 R | 4 R | 6 R |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Ground radiance / shell radiance | .0752 | .2778 | .1299 | .0567 | .0172 | .0073 | .0022 |
| Relative to 1.5 R | 58% | 214% | 100% | 44% | 13% | 5.6% | 1.7% |

The modeled base blocks light right at the foot. The brightest sampled band is just outside it. Moving from 1.5 to 3 radii leaves about **13%** of the diffuse contribution. A large uniformly tinted rectangle will often look too flat. The profile assumes flat ground, no nearby blockers beyond the base, uniform outward radiance and a matte white surface. It gives a shape for falloff, with no measured LED power, pavement reflectance or camera exposure.

**Mobile approximation.** Store `T` in a 64 × 1 half-float texture, 128 bytes of raw values. In radius units sample `u = (1 − 1/r) / 0.875` over 1–8 R, using texel centers `(0.5 + 63u)/64`. Reject points under the base and taper the very weak tail to zero. A 512 × 512 midpoint integral generated each entry. At 512 independent test radii against a 768 × 768 integration, maximum absolute errors were 0.039799, 0.009438 and 0.002426 for 16, 32 and 64 entries. The 64-entry maximum relative error was 1.32%. Rechecking ten anchor radii at 512 and 1,024 resolution changed the integral by at most 0.000425. These are errors against the simplified model before any artistic taper. Texture allocation, filtering and mobile frame time require device tests.

### 4. Where does a wet reflection actually appear?

For a flat mirror, reflect a panel below the plane and intersect the line from eye to virtual panel with the ground. [Specular reflection](https://www.pbr-book.org/4ed/Reflection_Models/Specular_Reflection_and_Transmission) fixes the location. Roughness spreads it. [Jensen, Legakis and Dorsey](https://graphics.ucsd.edu/~henrik/papers/rendering_wet_materials/) also show how wetness can darken a material or make it more reflective depending on angle.

Take the panel facing the initial viewer at the equator. Let `D` be horizontal distance to the axis, `H` eye height and `h = 0.418605 R` panel height. The reflection falls `(D − R) H / (H + h)` horizontally from the original viewer toward the sphere. A sideways step `s` moves the world hit by `s h / (H + h)`. The following test keeps the camera looking along −Z, with 1,200 px focal length and a 30 cm step.

| D / radius / eye height in meters | Initial angle below the aim at the base center | Offset from the fixed streak axis at the same depth |
| --- | ---: | ---: |
| 500 / 80 / 30 | 5.16° | 0.96 px |
| 50 / 8 / 10 | 6.32° | 2.87 px |
| 5 / 0.8 / 1.5 | 6.90° | 19.14 px |

In the skyline example this panel reflects about **198 m from the viewer**, well in front of the sphere. A default 5°-tall pavement patch centered at the base extends only 2.5° downward. It misses this panel entirely. Preview the expected hit when marking a wet region. Cover only road that actually exists there. If a roof hides that point, the reflection should disappear. The offsets concern one ideal marker and the current streak axis, not a measured error of the entire composited image.


## Recommended implementation

| Approach | Decision for this app |
| --- | --- |
| Increase bloom | Keep it as a camera effect. It cannot tell which way a wall faces or where a puddle is. |
| Mirror the visible sphere image across a horizontal screen line | Useful for a quick mock-up. Phone roll, perspective, offscreen panels and foreground objects break the illusion. |
| Render the sphere again with a mirrored camera | A useful high-quality reference for a single flat mirror. Each extra plane requires another view and clipping. Compare this with the analytic method for the optional imported mesh. |
| Intersect reflected rays with the known shell | Preferred for wet ground and glass. It works across multiple planes and can find panels outside the camera view. Limit work to selected pixels. |
| Area-light model with surface boundaries | Preferred for dry ground and walls. Precompute the expensive integral for the fixed shell profile. |
| Phone environment probes | Useful for city highlights on the sphere. They have no information about the light the virtual show adds to the street. |

### First release — a stable dry surface

**Select the surface.** Keep manual marking available. Add a preview for a ground polygon in the plane through the actual base, and a wall defined by two ground corners and a height. Use [SiteSurvey](../sharedLogic/src/commonMain/kotlin/com/mejdi14/kmp_ar_playground/SiteSurvey.kt) as a source of candidate wall endpoints, ground scale and lawn coverage. Carry accepted geometry into the locked calibration before scan state is discarded. Initial wall normals come from the edge crossed with world up. Orient the visible face toward the original observer, then test whether the sphere illuminates that face. Clip each shape at real boundaries. Offer corner corrections and an exclusion tool for sky gaps, openings and windows. Keep marked geometry fixed if the sphere moves, recomputing its lighting.

**Use evidence according to distance.**

- **Skyline through glass.** Use the [Blueprint geometry and scale assumptions](COORDINATES.md#blueprint-scan). Show when scale comes from floor number, window rows or the assumed 30 m height. Allow manual replacement when the night scan finds no lawn or reliable wall. Never infer wetness just because a region is dark. A conservative automatic mode can offer a preview limited to verified lawn or surveyed faces. Do not silently illuminate all pixels below the horizon.
- **Nearby floor.** Start with the accepted ARKit plane and its boundary. Add a matching Android floor selection path before promising parity. Check depth agreement in camera coordinates on supported devices. Ignore uncertain samples and limit the effect to confirmed floor. Apple describes [camera-plane depth](https://developer.apple.com/documentation/arkit/ardepthdata) and [lower confidence on reflective or absorbing materials](https://developer.apple.com/documentation/arkit/ardepthdata/confidencemap). Google identifies roughly 0.5–5 m as the most accurate range for [ARCore Depth](https://developers.google.com/ar/develop/depth). Neither provides reliable geometry for a particular façade hundreds of meters away through a pane.
- **No trustworthy geometry.** Preserve manual regions or leave spill off. Keep the existing brightness gate as a safeguard. A pixel’s brightness cannot establish surface identity, normal or visibility.

**Compute lighting at the surface.** The current `footprint` already produces local ground X and Z divided by radius after the homogeneous divide. Validate positive depth, downward ray and finite range before sampling the table. Use the actual base transform, including edits. Fix the current early dependence on a marked pavement region when an accepted floor exists. Treat the marked region as a boundary, and replace its center gain and streak in the new dry branch. Multiplying them into the table would count falloff twice.

For a matte wall, start with the center direction and `max(0, Nwall·L) × min(1, R²/d²)`, where `d` is distance from that wall point to the source center. This cheap distant approximation misses partial illumination around grazing angles. For close walls, use the same area integral on a small world-space grid, recomputed on edits, with a few weighted source sectors. Cull occluded sectors against confirmed intervening wall segments and their vertical bounds. Use the existing manual approximation when the wall orientation is unknown.

**Separate two kinds of visibility.** The camera-to-surface path protects people, near walls, masks and the sphere silhouette. The sphere-to-surface path decides whether a building blocks the light. The existing screen mask answers only the first question and is calibrated for the sphere. Keep it as a conservative veto initially. Never clear a roof mask to make a wall glow. Supporting a foreground building that both hides the sphere and catches light later requires an explicit receiver ID and separate depth ordering. A hand covering the sphere in the camera should not turn off illumination on a different visible wall.

**Composite only the added contribution.** This adapts the differential rendering principle from [Debevec’s work on synthetic objects in real scenes](https://www.pauldebevec.com/Research/IBL/debevec-siggraph98.pdf). The following is proposed pseudocode for affected background pixels. `C` is the decoded linear camera pixel. `A` is a bounded diffuse color proxy. `T` includes geometry, incidence and source visibility. The `K` factors are calibration constants, not measured physical units.

```text
power = isSphere × spillSlider × animationEmission × exposureMatch
dry   = Kd × A × T × directionalColor
wet   = Ks × wetCoverage × Fresnel × filteredReflectedArtwork
X     = max(0, power × materialConfidence × (dry + wet))
base  = C × (1 − existingShadow)
lit   = base + (1 − base) × X / (1 + X)
```

Apply receiver coverage and camera visibility once, preserve the normal shell, bloom, tracking and reveal order and encode once. Use a single owning surface per pixel. Keep shadow independent of display power. At blackout the added colored light disappears while the object stays solid. Check the figure branch explicitly on iOS, where zero emission can still leave the pavement contact uniform active. Disable the new path for both figures. Return original pixels when no effect applies.

Estimate `A` from local low-frequency brightness and desaturated camera color. Preserve real detail in `C`. Try the dark-material trial only where coverage is reliable. Retain the highlight shoulder and guard emissive signs. A dark puddle can reflect a bright panel, so specular energy should not be multiplied by the diffuse pavement color. For glare through glass, protect the glare contribution from darkening and attenuate the added light conservatively. Meter raw camera data before any virtual effect. Reuse the iOS outdoor estimator and port a small robust exposure statistic for Android. Use relative changes from stable patches, a bounded gain and a neutral fallback. Avoid applying exposure twice. Update only on fresh camera timestamps, freeze or reject stale estimates, reset after realignment and let show cues continue at display cadence. No pose smoothing or camera history is needed for the light path.

### Second release — light from the part of the show facing each surface

Start with the existing palette for all styles. For directional color, render a small, unoccluded display map in **building coordinates** using the same show time and shader functions. A 128 × 64 RGBA16F base level costs 64 KiB before mipmaps. Parameterize longitude and normal Y from the cut to the crown. Guard the seam and poles. Set filter widths from the map resolution. Exclude plinth lamps, housing, camera haze, virtual camera glare, UI and any screen mask. Separate full-power art from the power envelope so fading applies once. Use a soft per-style cap before averaging, especially for Earth.

Average linear RGB in eight azimuth sectors with two height bands as a first experiment. For a point on the street, weight the sectors by their projected contribution from that point. On level ground, precompute weights versus radius and azimuth relative to the receiver. Normalize them to sum to the scalar table result for constant artwork. On walls, bake sector weights into the wall grid. Interpolate cyclically. A cheaper option is to bake the sector colors over a loop offline for fixed shows. Test loop boundaries, reduced motion and blinking separately. Keep the palette path when unavailable. Avoid reading pixels back to the CPU each frame.

A camera-space copy of the glowing shell is a weak source. It loses the back side, changes as the camera turns, inherits foreground holes and may include the glow being computed. The directional map also works when the lit wall remains in view after part of the sphere leaves the frame.

### Third release — opt-in wet pavement and glass

Offer **Dry**, **Damp** and **Wet** on pavement, defaulting to Dry. Leave glass a separate wall option. Start with one dampness control affecting coverage and roughness. A reflected-ray intersection is affordable to prototype because the source geometry is known.

```text
V = normalize(eye − P)                   # surface to eye
w = reflect(−V, surfaceNormal)           # surface toward virtual source
q = P − sphereCenter
b = dot(q, w)
disc = b² − dot(q, q) + R²
if disc < 0: return noReflection
t = −b − sqrt(disc)                      # nearest hit from outside
if t <= 0: return noReflection
n = transpose(buildingAxes) × (q + t w) / R
```

Reject invalid planes, back-facing surfaces, negative discriminants, nonpositive distances, hits below the cut, intersections blocked by the plinth or another known wall, and pixels outside the wet region. Use the display map at `n`. A smooth mirror preserves source radiance along that ray. Do not apply the diffuse distance table to that reflected sample. Use angle-dependent Fresnel, bounded by the chosen material. For rough pavement, use a small stable set of perturbed directions or a prefiltered lookup with softened hit coverage. Preserve energy as the reflection broadens. Anchor imperfections to ground coordinates. Avoid fresh random noise per frame. [Microfacet theory](https://www.pbr-book.org/4ed/Reflection_Models/Roughness_Using_Microfacet_Theory) explains the directional spread. A simple mip filter is an approximation. Test polished pavement separately from a broken water film.

A flat wall uses the same ray construction with a wall normal and a pane mask. Small normal errors move a specular reflection substantially. When alignment is uncertain, fall back to a diffuse wash or leave the pane unchanged. The capture window in front of the phone is a separate optical surface. Do not use it as a shortcut for the skyline.

### Optional reverse path — city light on the sphere

The strongest cues belong on the plinth glazing, dark rails and unlit panels. In [Sphere.metal](../iosApp/iosApp/Sphere.metal) and [NightShaders.kt](../androidApp/src/main/kotlin/com/mejdi14/kmp_ar_playground/NightShaders.kt), derive normals from the static shell and the actual viewer. Transform reflected directions into the probe’s world basis. Keep the surface fixed when the face rotates. Sample a roughness-filtered environment, match exposure and color space, and bound highlights on already bright display pixels.

- **iOS.** Enable world-tracking environment texturing for the experiment and use [AREnvironmentProbeAnchor](https://developer.apple.com/documentation/arkit/arenvironmentprobeanchor) updates in the custom Metal renderer. Handle missing or old textures and tracking resets. A scalar ambient estimate cannot reproduce a line of windows.
- **Android.** [Environmental HDR](https://developers.google.com/ar/develop/java/lighting-estimation/developer-guide) provides main light, diffuse harmonics and a linear cubemap. Check validity and timestamp, upload changed faces and release acquired images. [LightEstimate](https://developers.google.com/ar/reference/java/com/google/ar/core/LightEstimate) returns zero from `getPixelIntensity()` outside ambient-intensity mode. Migrate or isolate the figure lighting before changing [AndroidArHost](../androidApp/src/main/kotlin/com/mejdi14/kmp_ar_playground/AndroidArHost.kt).
- **At skyline scale.** A probe inferred near the phone can contain the apartment and cannot establish the exact environment at the building. For a distant sphere, prefer a subtle horizon tint or broad, persistent exterior light directions. Reject near interior reflections and fade unsupported directions. A detailed mirror finish would expose the mismatch. Probe work is independent of the street-lighting milestone.


## Integration and acceptance

| Work | Where | Completion criterion |
| --- | --- | --- |
| Ground and wall geometry | [Shared calibration](../sharedLogic/src/commonMain/kotlin/com/mejdi14/kmp_ar_playground/SkylineCalibration.kt), [preset codec](../sharedLogic/src/commonMain/kotlin/com/mejdi14/kmp_ar_playground/SkylinePreset.kt), [iOS editor](../iosApp/iosApp/SkylinePlacementView.swift), [Android controls](../androidApp/src/main/kotlin/com/mejdi14/kmp_ar_playground/SkylineControls.kt) | Serialize bounded polygons and material choices, realign them with the saved tap and preserve the 16 KiB limit. Decode version 1 as legacy patches. Reconfirm a nearby floor on restore. Store no images, maps or transient depth. |
| Dry rendering | Both projection helpers, [AndroidSkyline](../androidApp/src/main/kotlin/com/mejdi14/kmp_ar_playground/AndroidSkyline.kt), both composites | One common function for the normalized falloff and material response where possible, following [Scan.h](../shaders/Scan.h). Preserve Metal top-left and GLES bottom-left conventions. Reject singular inverses, invalid homogeneous depth and near-horizon rays. |
| Direction and wetness | Both sphere materials, [SpherePass](../iosApp/iosApp/SpherePass.swift), [OpticalPass](../iosApp/iosApp/OpticalPass.swift), [SkylineGl](../androidApp/src/main/kotlin/com/mejdi14/kmp_ar_playground/SkylineGl.kt) | Bind a map only for active receivers. Test float and packed low-range paths. Use a scalar fallback for unsupported filtering or allocation failure. Avoid sampling the render target being written. Omit all added work when disabled. |
| Performance | [iOS pacing](../iosApp/iosApp/FramePacing.swift) and [Android quality](../androidApp/src/main/kotlin/com/mejdi14/kmp_ar_playground/GraphicsQuality.kt) | Start with a proposed incremental GPU budget of 1 ms at 1080p on target phones. Measure median and p95 against the same view with the new branch off. Degrade multi-tap wet shading first, then directional sampling, retaining matte spill and mask quality. |

**Proposed release checks**

1. Extend [OpticalChecks.swift](../iosApp/Tests/OpticalChecks.swift) and [GLES replay](../androidApp/Tests/replay.py) with the same neutral ramp, colored textures, black openings and signs. Compare effect-on minus effect-off with identical grain, no bloom and fixed shadow. Require zero changes outside selected surfaces, on fully covered shell pixels and behind fully opaque masks. Check fractional mask coverage once in linear space. Check zero power, pause, replay, reduced motion, model switch and restoration.
2. Use a synthetic two-color shell, a ground checkerboard, a front and back wall and a movable blocker. For a uniform shell reproduce the transfer table within 0.003 absolute before artistic scaling. For a smooth plane, require a marker reflection within one pixel of the mirror construction at 1080p, including roll and translation. Test 5, 50 and 500 m. Verify no specular image on Dry and no projected face on a wall facing away.
3. At night record paired observations from the same viewpoint with automatic exposure settled. Include dry pavement, a wet strip, a wall with bright windows, a dark lawn, a hand, glass with room lights on and off, a visible foreground roof and a street hidden behind it. Repeat at dusk. Use light and dark phases, a 30 cm step, pan away and return. Log false spill outside marked outlines, shadow duplication, edge drift, visible pulsing and tracking loss. Compare the paused effect against camera-only fluctuation. Use [the phone protocol](IPHONE_FIELD_CHECK.md) and [Android mask checks](ANDROID_OCCLUSION_CHECKS.md).
4. Run sustained 10-minute A/B sessions on a LiDAR iPhone, a non-LiDAR iPhone and Android devices with and without Depth. Record GPU cost, missed display deadlines, quality changes, thermal state and memory. Inspect the cheapest mode after fallback. There is no live performance or physical lighting accuracy claim in this study.

### Reproduce the study

Run the geometry checks anywhere with Python 3 and NumPy. The second probe uses the repository’s macOS Android Emulator SwiftShader libraries, Pillow, exported shaders and bundled globe maps. From the repository root run

```sh
python3 -B tools/night_spill_study.py

./gradlew :androidApp:testDebugUnitTest \
  --tests '*AndroidMaterialTest.exportOpticalChecksInputs' \
  --tests '*AndroidMaterialTest.exportArtworkLoops' \
  --tests '*AndroidSkylineTest.replayAndExportProductionInputs' \
  -Pkotlin.compiler.execution.strategy=in-process
python3 -B androidApp/Tests/night_spill.py
```

The three export tests passed offline. The ramp and 64 side renders ran on Google SwiftShader 4.6.6.6. The numerical lookup and reflection checks passed. Metal was reviewed in source. No full replay, live phone capture, field photometry or thermal measurement was performed for this study. The recommended first prototype is the dry pool plus a confirmed wall with the existing palette, behind a comparison switch. That isolates placement and exposure errors before adding moving reflections.
