"""Pack the authorized Sketchfab GLB for both apps. All processing is offline."""
import argparse
import hashlib
import io
import zipfile
from pathlib import Path
import struct

import numpy as np
import trimesh
from scipy.spatial import ConvexHull

# Sketchfab original archive d55593adb33349658ca5e2db0a735ff1, source/sphere.glb.
# The Blender source export has no asset.extras. Pin the verified download.
SOURCE_SHA256 = "bf20a0c88494468069d913944a8eb31eb514715db6f96c63074b0ddac66f6304"
OUTPUT = Path(__file__).resolve().parents[1] / "iosApp/iosApp/Models/MputtoSphere.bin"
# Match SphereProfile. Both shaders expect the crown at +1 and the origin at the equator.
CUT = -0.36
GROUND = 1 - 2 * 366 / 516


def load_source(path):
    if path.suffix.lower() == ".zip":
        with zipfile.ZipFile(path) as archive:
            data = archive.read("source/sphere.glb")
    else:
        data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != SOURCE_SHA256:
        raise ValueError("Expected the verified original Sphere by mputto GLB")
    scene = trimesh.load_scene(io.BytesIO(data), file_type="glb", skip_materials=True, process=False)
    raw = scene.to_mesh()
    mesh = trimesh.Trimesh(raw.vertices, raw.faces, process=True)
    if (len(mesh.vertices), len(mesh.faces)) != (479489, 958974) or not mesh.is_volume:
        raise ValueError("Unexpected topology after welding UV and normal splits")
    return mesh


def exterior(source):
    # The opaque display needs the outer contour. Retain the GLB's extremal
    # vertices and discard internal folds and nearly coplanar subdivisions.
    points = np.asarray(source.convex_hull.vertices)
    ids = np.unique(np.r_[points.argmax(axis=0), points.argmin(axis=0)])
    while True:
        planes = ConvexHull(points[ids]).equations
        distances = points @ planes[:, :3].T + planes[:, 3]
        outside = distances.max(axis=0) >= 1e-5
        if not outside.any():
            break
        ids = np.unique(np.r_[ids, distances.argmax(axis=0)[outside]])
    shell = trimesh.convex.convex_hull(points[ids])
    print("Maximum exterior plane distance", distances.max())
    print("Volume change before scaling", shell.volume / source.volume - 1)
    return shell


def validate(mesh):
    print(len(mesh.vertices), "vertices,", len(mesh.faces), "triangles, watertight",
          mesh.is_watertight, "consistent winding", mesh.is_winding_consistent)
    if not mesh.is_volume or mesh.euler_number != 2 or not mesh.nondegenerate_faces().all():
        raise ValueError("Check shell closure, winding and degenerates before integration")


def fit(mesh):
    # glTF uses +Y up. Keep width and overall height fixed for the placement comparison.
    low, high = mesh.bounds
    if not np.isfinite(mesh.vertices).all() or min(mesh.extents) <= 0:
        raise ValueError("Invalid mesh dimensions")
    if abs(mesh.extents[0] / mesh.extents[2] - 1) > 0.05:
        raise ValueError("Inspect up axis and footprint")
    mesh.apply_translation(-(low + high) / 2)
    mesh.apply_scale(np.array([2, 1 - GROUND, 2]) / mesh.extents)
    mesh.apply_translation([0, (1 + GROUND) / 2, 0])


def split_materials(mesh):
    # Split crossing triangles at the actual rim. Duplicate that edge so the
    # material flag is constant over each face, including along the meridian.
    vertices, triangles = [], []
    offset = 0
    for base, sign in enumerate((1, -1)):
        piece = mesh.slice_plane([0, CUT, 0], [0, sign, 0])
        piece.merge_vertices()
        vertices.append(np.column_stack((piece.vertices, np.full(len(piece.vertices), 1 if base else -1))))
        triangles.append(piece.faces + offset)
        offset += len(piece.vertices)
    points = np.vstack(vertices).astype("<f4")
    faces = np.vstack(triangles)
    return points, faces


def pack(source):
    mesh = exterior(source)
    fit(mesh)
    validate(mesh)
    points, faces = split_materials(mesh)
    if len(points) > 65535 or faces.min() < 0 or faces.max() >= len(points):
        raise ValueError("Mesh does not fit one uint16 draw")
    # Verify the seam still closes after float32 quantization and welding.
    check = trimesh.Trimesh(points[:, :3], faces, process=True)
    validate(check)
    data = struct.pack("<4sII", b"SPH1", len(points), faces.size)
    data += points.tobytes() + faces.astype("<u2").tobytes()
    print("Packed", len(points), "vertices,", len(faces), "triangles,", len(data), "bytes")
    return data


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("glb", type=Path)
    parser.add_argument("--reference", type=Path, help="Optional 32-bit GLES replay file outside the app")
    args = parser.parse_args()
    source = load_source(args.glb)
    OUTPUT.write_bytes(pack(source))
    if args.reference:
        # Keep the entire fitted GLB for an offline comparison only.
        fit(source)
        points, faces = split_materials(source)
        data = struct.pack("<4sII", b"SPH4", len(points), faces.size)
        args.reference.write_bytes(data + points.tobytes() + faces.astype("<u4").tobytes())
