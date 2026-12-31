"""Convert the pinned islandDiorama web export to four indexed Forma meshes."""

import argparse
import hashlib
import json
import struct
from pathlib import Path

import numpy as np
from fast_simplification import simplify
from scipy.ndimage import gaussian_filter
from scipy.sparse import coo_matrix
from scipy.sparse.csgraph import connected_components
from scipy.spatial import ConvexHull, KDTree
from scipy.spatial.transform import Rotation
from skimage.measure import marching_cubes

INPUTS = {
    "island.json": "16ef34dec390770c355cd572990605e08622d3ca1fbe2c6b38450a0a19d2c915",
    "static.bin": "0393b309af5a7dd04890b55981296706a3799e1005a68ed99c18ec3882bc3901",
    "terrain.bin": "2bf14d00482fb66e808dc6692ee3a3b48e8c88c4c16f659dc97251c6edb13f64",
}
OUTPUTS = ("androidApp/src/main/assets/forma", "iosApp/iosApp/FormaAssets")
HALF = 4.496
BOTTOM = -2.99
PALETTES = {
    "pebble": ("7d867a", "a3a796", "c2bba2"),
    "boulder": ("6f7d6a", "8f9784", "a9a28a"),
    "leaf": ("2c4a1a", "5a8428", "9db447"),
    "shrub": ("22401a", "466e24", "7f9c3a"),
    "fern": ("2f5a1c", "5f9a2e", "a8c454"),
    "ivy": ("1f3d17", "3f6b22", "7ea63c"),
    "grass": ("3b5a1d", "6f9330", "a9b54d"),
}


def rgb(hex_color):
    return np.array(list(bytes.fromhex(hex_color))) / 255


def linear(c):
    return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)


def srgb(c):
    c = np.clip(c, 0, 1)
    return np.where(c <= 0.0031308, 12.92 * c, 1.055 * c ** (1 / 2.4) - 0.055)


def mix(a, b, t):
    weight = np.clip(t, 0, 1)[..., None]
    return a * (1 - weight) + b * weight


def unit(v):
    return v / np.maximum(np.linalg.norm(v, axis=1, keepdims=True), 1e-12)


class Source:
    def __init__(self, path):
        self.buffers = {}
        for name, digest in INPUTS.items():
            data = (path / name).read_bytes()
            if hashlib.sha256(data).hexdigest() != digest:
                raise ValueError(f"{name} differs from islandDiorama at 47134655")
            self.buffers[name] = data
        manifest = json.loads(self.buffers["island.json"])
        self.meshes = {m["material"]: m for m in manifest["meshes"]}
        self.instances = manifest["instances"]
        self.tree_y = manifest["tree_base"][1]

    def read(self, d, width=3):
        dtype = {"f32": "<f4", "u32": "<u4", "i16": "<i2", "i8": "i1", "u8": "u1"}
        values = np.frombuffer(self.buffers[d["file"]], dtype[d["type"]], d["count"], d["offset"])
        return values.reshape(-1, width)


class Mesh:
    def __init__(self):
        self.count = 0
        self.parts = []
        self.faces = []

    def add(self, p, f, color, roughness, emission=0, normals=None, two_sided=False):
        a, b, c = p[f].transpose(1, 0, 2)
        cross = np.cross(b - a, c - a)
        keep = np.linalg.norm(cross, axis=1) > 1e-10
        f = f[keep]
        if normals is None:
            normals = np.zeros_like(p, dtype=float)
            for column in f.T:
                np.add.at(normals, column, cross[keep])
        used, index = np.unique(f.ravel(), return_inverse=True)
        index = index.reshape(-1, 3)
        if two_sided:  # Both native renderers cull back faces.
            index = np.vstack((index, index[:, ::-1]))
        self.faces.append(index + self.count)
        part = np.zeros(len(used), dtype="<3f4,3f4,8u1")
        part["f0"] = p[used]
        part["f1"] = unit(normals[used])
        finish = np.zeros((len(p), 8))
        finish[:, :3] = color
        finish[:, 3] = roughness
        finish[:, 4:7] = emission
        part["f2"] = np.rint(np.clip(finish[used], 0, 1) * 255)
        self.parts.append(part)
        self.count += len(part)

    def write(self, name):
        vertices = np.concatenate(self.parts)
        faces = np.vstack(self.faces)
        if self.count > 65536:
            raise ValueError(f"{self.count} vertices exceed UInt16 indexing")
        p = vertices["f0"]
        if not np.isfinite(p).all() or not np.allclose(np.linalg.norm(vertices["f1"], axis=1), 1):
            raise ValueError("Invalid position or normal")
        header = struct.pack("<4sIII", b"FRM1", self.count, faces.size, vertices.itemsize)
        data = header + vertices.tobytes() + faces.astype("<u2").tobytes()
        for directory in OUTPUTS:
            (Path(directory) / f"forma_{name}.mesh").write_bytes(data)
        print(name, self.count, "vertices,", len(faces), "triangles,", len(data), "bytes")
        print("Bounds", p.min(axis=0), p.max(axis=0))


def props(src, mesh, boat):
    for name, color, roughness in (
        ("bark", "564a3c", 0.9),
        ("wood", "8a7760", 0.85),
        ("drift", "a49c8f", 0.9),
        ("rope", "b59c6c", 0.9),
        ("boat", "ffffff", 0.6),
        ("boatwood", "9a7b55", 0.8),
    ):
        m = src.meshes[name]
        p, f = src.read(m["position"]), src.read(m["index"])
        tint = rgb(color)
        if name == "bark":
            # Tree_Wood consists of separate tubes. Drop the last generation
            # of four-sided, four-ring twigs hidden in the crown.
            graph = coo_matrix(
                (np.ones(f.size), (f.ravel(), np.roll(f, 1, axis=1).ravel())),
                shape=(len(p), len(p)),
            )
            _, group = connected_components(graph, directed=False)
            f = f[np.bincount(group)[group[f[:, 0]]] > 16]
        if m["flat"]:
            p = p[f.ravel()]
            f = np.arange(len(p)).reshape(-1, 3)
        if name == "boat":
            # The source's outer shell is wound toward the interior.
            f = f[:, ::-1]
            y = p[:, 1]
            paint = mix(np.array([0.20, 0.045, 0.025]), [0.79, 0.76, 0.66], (y - 0.05) / 0.03)
            tint = srgb(mix(paint, [0.03, 0.16, 0.24], np.minimum(y - 0.25, 0.33 - y) / 0.02))
        target = boat if name.startswith("boat") else mesh
        target.add(p, f, tint, roughness)


def oriented_hull(p):
    hull = ConvexHull(p)
    f = hull.simplices
    a, b, c = p[f].transpose(1, 0, 2)
    flip = (np.cross(b - a, c - a) * hull.equations[:, :3]).sum(axis=1) < 0
    f[flip] = f[flip, ::-1]
    return p, f


def reduce_surface(p, f, target):
    surface, faces = simplify(p, f, target_count=target)
    # A thin feature can collapse to two opposite copies of one face.
    _, group = np.unique(np.sort(faces, axis=1), axis=0, return_inverse=True)
    return surface, faces[np.bincount(group)[group] == 1]


def crown(mesh, origins, colors):
    # Reconstruct the leafy masses from all 127k placements. Keep some
    # individual cards along the silhouette, where they matter most.
    step = 0.075
    start = origins.min(axis=0) - 0.45
    cells = np.rint((origins - start) / step).astype(int)
    density = np.zeros(cells.max(axis=0) + 7)
    np.add.at(density, tuple(cells.T), 1)
    density = gaussian_filter(density, 1.05)
    p, f, _, _ = marching_cubes(density, 0.24, gradient_direction="ascent")
    p = start + step * p
    surface, faces = reduce_surface(p, f, 17200)
    # Keep the outer surface front-facing for the native CCW rasterizers.
    a, b, c = surface[faces].transpose(1, 0, 2)
    if np.sum(a * np.cross(b, c)) < 0:
        faces = faces[:, ::-1]
    nearest = KDTree(origins).query(surface)[1]
    # Darken the core under the individual leaves.
    mesh.add(surface, faces, colors[nearest] * 0.76, 0.62)
    return np.flatnonzero(density[tuple(cells.T)] < 0.55)


def plant_shape(kind, base):
    if kind in ("leaf", "ivy"):
        # Keep the tip, root and widest points of the folded leaf.
        return base[[0, 4, 1, 5]], np.array([[0, 2, 1], [0, 3, 2]])
    if kind == "shrub":
        return oriented_hull(base[::120])
    if kind == "grass":
        return np.array(
            [
                [-0.09, 0, 0],
                [0, 0, 0.04],
                [0.09, 0, 0],
                [-0.13, 0.26, 0],
                [0, base[:, 1].max(), -0.07],
                [0.12, 0.23, 0.07],
            ]
        ), np.array([[0, 1, 3], [0, 2, 4], [1, 2, 5]])
    # Preserve the spread of each exported fern with six arched fronds.
    p, f = [[0, 0, 0]], []
    for angle in np.arange(6) * np.pi / 3:
        direction = np.array([np.sin(angle), 0, np.cos(angle)])
        end = base[np.argmax(base @ direction)]
        mid = end * 0.55 + [0, 0.09, 0]
        side = np.cross(direction, [0, 0.075, 0])
        i = len(p)
        p.extend((mid - side, mid + side, end))
        f.extend(((0, i + 1, i), (i, i + 1, i + 2)))
    return np.array(p), np.array(f)


def fit_tank(p):
    # The source bed extends to ±4.5 and -3. Leave a small gap for the glass.
    return np.clip(p, [-HALF + 0.001, BOTTOM, -HALF + 0.001], [HALF - 0.001, np.inf, HALF - 0.001])


def instances(src, mesh):
    rng = np.random.default_rng(7919)
    # count per exported set, scale compensation, roughness
    settings = {
        "leaf": (1850, 2.25, 0.62),
        "ivy": (1650, 2.8, 0.55),
        "grass": (75, 1, 0.7),
        "fern": (34, 1, 0.6),
        "shrub": (16, 0.92, 0.7),
        "pebble": (20, 1, 0.75),
        "boulder": (None, 1, 0.75),
    }
    for entry in src.instances:
        kind = entry["kind"]
        if kind not in settings:
            continue
        count, scale, roughness = settings[kind]
        origins = src.read(entry["offset"])
        low, middle, high = [linear(rgb(c)) for c in PALETTES[kind]]
        t = rng.random(len(origins))
        if kind == "leaf":
            t = t * 0.7 + 0.4 * np.clip((origins[:, 1] - src.tree_y - 1.5) / 3, 0, 1)
        colors = mix(mix(low, middle, t / 0.55), high, (t - 0.55) / 0.45)
        if kind in ("leaf", "ivy"):
            autumn = rng.random(len(origins)) < 0.04
            colors[autumn] = mix(colors[autumn], linear(rgb("b7a34a")), 0.6)
        colors = srgb(colors)
        stone = kind in ("pebble", "boulder")
        scales = src.read(entry["scale"], 1)
        base = src.read(entry["base_position"])
        if stone:
            # Keep all boulders and the largest pebbles of each prototype.
            ids = np.argsort(scales[:, 0])[::-1][:count]
            base, faces = reduce_surface(base, src.read(entry["base_index"]), 20)
        else:
            pool = crown(mesh, origins, colors) if kind == "leaf" else np.arange(len(origins))
            ids = rng.choice(pool, min(count, len(pool)), replace=False)
            base, faces = plant_shape(kind, base)
        rotation = Rotation.from_quat(src.read(entry["quat"], 4)[ids] / 32767).as_matrix()
        p = base @ rotation.transpose(0, 2, 1)
        p *= scales[ids, None] * scale
        p += origins[ids, None]
        f = faces + np.arange(len(ids))[:, None, None] * len(base)
        tint = colors[ids, None] * np.ones((len(base), 1))
        if kind in ("fern", "grass", "shrub"):
            tint *= 0.7 + 0.35 * np.clip(base[:, 1:2] / base[:, 1].max(), 0, 1)
        if kind == "shrub":
            tint *= rng.uniform(0.65, 1.18, (*tint.shape[:2], 1))
            p += rng.normal(0, 0.035, p.shape)
        tint = tint.reshape(-1, 3)
        if stone:
            p = fit_tank(p)
        mesh.add(
            p.reshape(-1, 3),
            f.reshape(-1, 3),
            tint,
            roughness,
            emission=0 if stone else linear(tint) * 0.13,
            two_sided=not stone and kind != "shrub",
        )


def water():
    # Match the 160 segments per axis in IslandScene. The vertex shader
    # supplies both the wave displacement and normal in raw scene units.
    top = Mesh()
    n = 161
    span = np.linspace(-HALF, HALF, n)
    x, z = (axis.ravel() for axis in np.meshgrid(span, span))
    p = np.column_stack((x, np.zeros_like(x), z))
    i = np.arange(n * n).reshape(n, n)[:-1, :-1].ravel()
    f = (i[:, None] + [0, n, 1, 1, n, n + 1]).reshape(-1, 3)
    top.add(p, f, rgb("449e98"), 0.1)
    top.write("island_water")

    glass = Mesh()
    # Walk the rim counterclockwise as seen from above. Separate corners
    # give each pane its own outward normal.
    corners = [(-HALF, HALF), (HALF, HALF), (HALF, -HALF), (-HALF, -HALF)]
    for (x, z), (u, v) in zip(corners, corners[1:] + corners[:1]):
        p = np.array([[x, 0, z], [x, BOTTOM, z], [u, BOTTOM, v], [u, 0, v]])
        glass.add(p, np.array([[0, 1, 2], [0, 2, 3]]), rgb("bff0e6"), 0.05)
    glass.write("island_glass")


def export(path):
    src = Source(path)
    mesh, boat = Mesh(), Mesh()
    props(src, mesh, boat)
    instances(src, mesh)
    terrain = src.meshes["terrain"]
    p, f = src.read(terrain["position"]), src.read(terrain["index"])
    albedo = src.read(terrain["color"]) / 255
    # Simplify the whole closed bed, including the underwater cliffs, sides
    # and underside. Leave headroom for disconnected components.
    budget = 65536 - mesh.count
    surface, faces = reduce_surface(p, f, 2 * (budget - 64))
    nearest = KDTree(p).query(surface)[1]
    mesh.add(
        fit_tank(surface),
        faces,
        albedo[nearest],
        0.9,
        normals=src.read(terrain["normal"])[nearest] / 127,
    )
    print("Terrain", len(mesh.parts[-1]), "vertices")
    mesh.write("island")
    boat.write("island_boat")
    water()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("data", type=Path, help="islandDiorama/src/jsMain/resources/data")
    export(parser.parse_args().data)
