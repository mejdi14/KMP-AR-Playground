# Forma native assets

Run from the repository root with Node.js 20+ to regenerate the three studio meshes.
The original profiles, colors and transforms come from
`demos/product-ar/products.js` at `cd48797`. The conversion welds seams before
smoothing the fluted vase and cushions, preserves hard edges, discards
collapsed triangles and bakes the transforms into the vertex buffer.

```sh
npm install --prefix tools/forma --no-save --ignore-scripts three@0.180.0
node tools/forma/export.mjs
```

Only the offline conversion uses Three.js. The studio IDs are `halo`, `cove`
and `reed`. Each of these three products has one opaque, indexed mesh.
It is right-handed, Y up, front toward +Z, centered on X and Z, with minimum
Y zero and longest bounding-box side one. Apply a uniform scale for placement.

## Island diorama

Use the exported data from [Mejdi's islandDiorama](https://github.com/mejdi14/KMP-threeJS-Playground/tree/47134655b56e3b093bd312bd2ba3638651ff34c4/islandDiorama).
Prepare a local copy and a Python 3.13 environment once. From the Forma repo root,
with a fresh temporary directory, run

```sh
work=$(mktemp -d)
git init -q "$work/source"
git -C "$work/source" remote add origin https://github.com/mejdi14/KMP-threeJS-Playground.git
git -C "$work/source" fetch --depth 1 --filter=blob:none origin 47134655b56e3b093bd312bd2ba3638651ff34c4
git -C "$work/source" restore --source=FETCH_HEAD --worktree islandDiorama/src/jsMain/resources/data
python3.13 -m venv "$work/env"
"$work/env/bin/python" -m pip install bpy==5.2.6 numpy==2.5.5 scipy==1.18.1 scikit-image==0.26.0 fast-simplification==0.2.0
```

Both steps run offline. The exporter checks the three input hashes and writes
the same four FRM1 files to both platforms. The optional second command replaces
the existing catalog JPEG with a fresh still from those parts. Skip it to keep
the original tracking photo.

```sh
"$work/env/bin/python" tools/forma/island.py "$work/source/islandDiorama/src/jsMain/resources/data"
"$work/env/bin/python" tools/forma/render.py island
```

| File | Geometry in original Y-up units |
| --- | --- |
| `forma_island.mesh` | Opaque terrain, seabed, stones, tree, plants, jetty, rope and driftwood |
| `forma_island_boat.mesh` | Unposed local hull, seats and oars, all moving together |
| `forma_island_water.mesh` | Upward-facing 161 × 161 grid at Y = 0 |
| `forma_island_glass.mesh` | Four outward-facing walls at X or Z = ±4.496, from Y = −2.99 to 0 |

Use the boat pose from `IslandScene.kt` and displace the water in raw units.
The boat's resting transform is X rotation 0.03 radians followed by Y rotation
−12° and translation (3.25, −0.16, 0.45). For Island alone, transform every
posed position to product space with
`p = raw * 0.08463884 + (0.02854079, 0.25307013, 0.00355953)`.
Draw opaque geometry first. Blend the water and glass with depth writes off.
The shaders supply transparency and underwater lighting.

The export reduces the full limestone surface to fit UInt16 indices and
samples the source normals and baked sRGB albedo with ambient occlusion.
It retains all 90 boulders and the largest 20 pebbles of each prototype.
The tree keeps its trunk and main branches. A density surface from all
127,148 leaf positions fills the crown, with individual leaves around the
edges. Seeded plant sampling and simpler blades, fronds and shrubs bound the
vertex count. Thin foliage uses reversed index copies for native culling.

For a new still, the offline renderer poses the boat at rest, samples the
waves at time zero and approximates underwater attenuation along the fixed
camera direction. The transparent panels reveal the actual terrain. A new
render will differ from the original JPEG, which used baked water colors.

## FRM1 mesh layout

All multi-byte values are little-endian. The first 16 bytes are ASCII
`FRM1`, then three UInt32 values at offsets 4, 8 and 12 for vertex count V,
index count I and vertex stride 32. Upload the next 32 × V bytes as one vertex
buffer. Upload the final 2 × I bytes as one buffer of zero-based UInt16
triangle indices, counterclockwise from outside. Draw I elements.

| Offset within vertex | GPU attribute | Contents |
| --- | --- | --- |
| 0 | float3 | Position XYZ |
| 12 | float3 | Unit normal XYZ |
| 24 | unorm8x4 | sRGB base RGB, linear roughness |
| 28 | unorm8x4 | Linear emission RGB with intensity baked in, metalness |

Decode **only** the base RGB from sRGB before linear lighting. Both fourth
components describe finish, never alpha. Add emission after lighting. Use
GL_FLOAT and normalized GL_UNSIGNED_BYTE on GLES, or .float3 and
.uchar4Normalized with a Metal vertex descriptor. When reading with Swift,
avoid aligned SIMD3 fields in an ordinary struct, as they take 16 bytes each.

Android uses `assets.open("forma/forma_$id.mesh")`. On iOS the synchronized
`iosApp/iosApp/FormaAssets` files can be looked up with
`Bundle.main.url(forResource: "forma_\(id)", withExtension: "mesh")`.
If the folder is copied intact, also try `subdirectory: "FormaAssets"`.

## Catalog photographs

After exporting the meshes, run the renderer from the repository root in an
isolated Python 3.13 environment with Blender's Python module.

```sh
python3.13 -m venv /tmp/forma-renderer
/tmp/forma-renderer/bin/python -m pip install bpy==5.2.6 numpy==2.5.5
/tmp/forma-renderer/bin/python tools/forma/render.py
```

Append a single ID such as `cove` to the last command to render just one photo.
The script uses a new empty scene per product. It reads the Android mesh,
rotates the geometry and normals into Blender's Z-up coordinates, and maps
the packed finish values to Principled materials. The orthographic views
follow `demos/product-ar/catalog.js` at `cd48797`. A curved sand-colored sweep,
three area lights and Cycles provide the shadows and reflections. Each
1024 × 1024 JPEG is rendered once and copied to the other platform. Use
the same lookup as the meshes with extension `jpg`. Draw the two markers
separately over the upper left and lower right corners.
