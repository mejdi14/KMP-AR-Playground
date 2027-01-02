# Night Sphere geometry comparison

The Android and iOS apps use the original procedural sphere by default.
For comparison, both apps also bundle the mobile adaptation of
[Sphere by mputto](https://sketchfab.com/3d-models/sphere-d55593adb33349658ca5e2db0a735ff1)
under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).
Both packages include [the credit and adaptation notice](../iosApp/iosApp/Models/Sphere-Credits.txt).
Set `SphereProfile.USE_IMPORTED_MESH` to true and rebuild to try the imported
mesh. Placement, optics, controls and occlusion remain shared.

## Visual result

For image quality I prefer the original. At 600 m the new silhouette curves
inward toward a narrower base. The face is still legible and the light show
remains bright. At 240 m the original has a smoother outline and a projecting
rim with clearer bays. The imported silhouette has visible flat sections at
the crown and shoulders. The visor stripe undulates slightly. The blackout
view shows a simpler base without the original projecting ledge.

The full-resolution GLB shows the same faceting. Across six 1920 × 1080 GLES
frames, the largest full-frame mean absolute RGB difference between the
fitted source and the mobile mesh was 0.029 on a 0–255 scale. At most 342
pixels in any frame differed by more than five levels in any channel. A few
edge pixels changed substantially. These results cover the tested views only.

## Geometry and cost

| Geometry | Vertices | Triangles | Vertex and index bytes |
| --- | ---: | ---: | ---: |
| Procedural original | 10,082 | 19,840 | 280,352 |
| GLB as stored, including normal and UV splits | 1,183,401 | 958,974 | 49,376,520 |
| Mobile import including material seam | 1,325 | 2,390 | 35,540 |

The mobile import saves 88.0% of triangles and 87.3% of mesh buffer bytes
relative to the procedural original. Both use a single indexed draw per
surface pass. Extra depth or ordering draws still depend on the renderer.
Neither mesh requires a texture for the show.

A simulator profile sampled 61 light-show frames after five warmups at each
distance and tier. Wall times include encoding, submission and waiting for
completion. The medians below are milliseconds from one run. The smaller
mesh gave no clear frame-time advantage. Device GPU and thermal performance
remain unmeasured.

| Distance | Tier | Original median / p95 | Import median / p95 |
| --- | --- | ---: | ---: |
| 600 m | High | 2.36 / 2.71 | 2.37 / 3.16 |
| 600 m | Compact | 0.73 / 0.90 | 1.06 / 1.79 |
| 240 m | High | 1.36 / 1.46 | 1.42 / 1.68 |
| 240 m | Compact | 1.01 / 1.15 | 0.96 / 1.11 |

## Source and adaptation

The original download URL in the archive's macOS metadata includes the
[Sketchfab model ID](https://api.sketchfab.com/v3/models/d55593adb33349658ca5e2db0a735ff1).
The original Blender export has no embedded credit. The converter pins the
verified source/sphere.glb SHA-256 and checks 479,489 welded vertices and
958,974 triangles. The model contains one black, double-sided material and
no textures. It has no separate architectural base.

The source has extensive folded geometry. A first decimation produced holes.
The final converter extracts its convex hull and keeps extremal source
vertices, removing nearly coplanar subdivisions. This fills recesses and
increases volume by 0.157% before fitting. The source height-to-width ratio
is 0.858. Vertical scaling fits the existing 366/516 placement ratio while
preserving width, depth and the ground line. Both renderers use the same
display and facade shaders. The imported shell bypasses the procedural unit
sphere edge test, which would otherwise clip its upper shoulders.

The converter splits triangles at the existing −0.36 rim. After welding
the material seam the float32 output is closed, consistently wound and
free of degenerate faces. The little-endian file contains SPH1, uint32
vertex and index counts, float4 vertices (xyz in radius units, then −1 for
the imported display or 1 for the base), then uint16 indices. The procedural
display uses 0. Android and Xcode package the same
[asset](../iosApp/iosApp/Models/MputtoSphere.bin).

## Reproduce

The binary is included. Only regeneration and the optional full-resolution
reference need the original download. Keep the 32-bit reference under build.
The source and reference are excluded from the app packages.

```sh
python3.12 -m venv build/mesh-env
build/mesh-env/bin/python -m pip install numpy scipy trimesh shapely networkx
export SPHERE_REFERENCE="$PWD/build/full-sphere.bin"
build/mesh-env/bin/python -B tools/pack_sphere.py ~/Downloads/sphere.zip --reference "$SPHERE_REFERENCE"
```

Build the iOS simulator app following [the build guide](BUILD_CHECKS.md)
and boot one simulator. The review script uses macOS Arial fonts, NumPy
and Pillow. Leave SPHERE_REFERENCE unset for a regular replay.

```sh
./gradlew :androidApp:assembleDebug :androidApp:testDebugUnitTest
SIMCTL_CHILD_MTL_DEBUG_LAYER=1 iosApp/Tests/replay.sh
python3 -B androidApp/Tests/replay.py
python3 -B androidApp/Tests/shutter.py
python3 -B tools/sphere_review.py
# Optional timing run
SIMCTL_CHILD_SKYLINE_PROFILE=1 iosApp/Tests/replay.sh
```

Find GLES-comparison.png, Metal-comparison.png and the optional source-check.png
under build/skyline-replay. The synthetic camera uses a 1,200 px focal length,
160 m diameter, identical poses per pair, 0.35 bloom, no spill recipients
and the same show at 0.7, 19 and 60 seconds. Both window tests combine a
40 cm foreground strip and a roof trace. No private camera frames were used.

The ten-pose replays include pan-away and pixel-identical return checks.
GLES measured peak imported silhouette error of 0.484 px against projected
mesh bounds. The largest mean absolute GLES versus Metal difference for the
six imported views was 0.0105 RGB levels. Synthetic tests cannot establish
the quality of depth sensing or registration through a real window.
