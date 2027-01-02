"""Pack a single-mesh PBR GLB for FigurePass on iPhone. All processing is offline. Needs macOS, NumPy and Pillow.

    python3 tools/pack_figure.py model.glb iosApp/iosApp/Models/Unit01.bin

Little endian: "FIG2", vertex count, index count, zero. Then 52-byte vertices (position, u, normal, v, signed
tangent, two bones and the share of the second), 16-bit indices padded to 16 bytes, and three ASTC 4x4 mip chains: sRGB color and normal XY from 2048,
roughness and metalness from 1024. The figure stands on y = 0, one unit tall, facing +Z.
"""
import argparse
import io
import json
import struct
import subprocess
import tempfile
from pathlib import Path

import numpy as np
from PIL import Image

ENCODER = """
import Foundation
import ImageIO
for path in CommandLine.arguments.dropFirst() {
    let url = URL(fileURLWithPath: path)
    let image = CGImageSourceCreateImageAtIndex(CGImageSourceCreateWithURL(url as CFURL, nil)!, 0, nil)!
    let output = CGImageDestinationCreateWithURL(url.appendingPathExtension("astc") as CFURL,
                                                 "org.khronos.astc" as CFString, 1, nil)!
    CGImageDestinationAddImage(output, image, [kCGImageDestinationLossyCompressionQuality: 1] as CFDictionary)
    precondition(CGImageDestinationFinalize(output))
}
"""


def halve(a):
    return (a[::2, ::2] + a[1::2, ::2] + a[::2, 1::2] + a[1::2, 1::2]) / 4


def unit(a):
    return a / np.maximum(np.linalg.norm(a, axis=-1, keepdims=True), 1e-6)


def linear(c):
    return np.where(c <= .04045, c / 12.92, ((c + .055) / 1.055) ** 2.4)


def srgb(c):
    return np.where(c <= .0031308, c * 12.92, 1.055 * np.maximum(c, 1e-9) ** (1 / 2.4) - .055)


def compress(chains):
    """Encode (pixels, step, display) chains down to one pixel and return the raw blocks of every level."""
    with tempfile.TemporaryDirectory() as folder:
        paths = []
        for pixels, step, display in chains:
            while True:
                paths.append(f"{folder}/{len(paths)}.png")
                # ImageIO stores ASTC rows from the bottom up.
                Image.fromarray((display(pixels)[::-1].clip(0, 1) * 255 + .5).astype(np.uint8)).save(paths[-1])
                if len(pixels) == 1:
                    break
                pixels = step(pixels)
        script = Path(folder, "encode.swift")
        script.write_text(ENCODER)
        subprocess.run(["swift", str(script), *paths], check=True)
        files = [Path(p + ".astc").read_bytes() for p in paths]
    if any(f[:6] != b"\x13\xab\xa1\x5c\x04\x04" for f in files):
        raise ValueError("Expected ASTC 4x4 blocks")
    return b"".join(f[16:] for f in files)


def pieces(points, triangles):
    """Label every vertex with its connected piece, across texture seams."""
    _, weld = np.unique(np.round(points * 20000).astype(int), axis=0, return_inverse=True)
    weld = weld.ravel()
    corners, label = weld[triangles], np.arange(weld.max() + 1)
    while True:
        lowest, revised = label[corners].min(1), label.copy()
        for corner in corners.T:
            np.minimum.at(revised, label[corner], lowest)
        revised = np.minimum(revised, revised[label])
        revised = revised[revised]
        if (revised == label).all():
            return label[weld]
        label = revised


def rig(points, triangles):
    """Two bones and a blend per vertex, in the order of FigureRig.swift. Measured on this one model.

    0 body, 1 head, then left and right: thigh, half knee, shin, foot, half shoulder, arm, half elbow, forearm, hand.
    The half bones turn half way, which keeps a bent joint from pinching.
    """
    first, second, share = np.zeros(len(points), int), np.zeros(len(points), int), np.zeros(len(points))
    label = pieces(points, triangles)

    def blend(where, amount, bones):
        """Spread the vertices over a chain of bones, from the first at 0 to the last at 1."""
        step = amount.clip(0, 1) * (len(bones) - 1)
        low = np.minimum(step.astype(int), len(bones) - 2)
        chain = np.array(bones)
        first[where], second[where], share[where] = chain[low], chain[low + 1], step - low
    for piece in np.unique(label):
        where = np.flatnonzero(label == piece)
        p = points[where]
        low, high = p.min(0), p.max(0)
        side = 2 if low[0] + high[0] > 0 else 11
        x, y, z = np.abs(p[:, 0]), p[:, 1], p[:, 2]
        if low[1] < .01:  # A whole leg. The knee guard rises in front of the thigh.
            knee = np.where(z > .013, (.385 - y) / .001, (.344 - y) / .02)
            blend(where, knee, [side, side + 1, side + 2])
            below = y < .115
            blend(where[below], (.105 - y[below]) / .03, [side + 2, side + 3])
        elif high[1] > .86 and low[1] < .52:  # The suit under the armor, with both arms.
            arm = (x > .08) & (y < .87) & (y > .53)
            for s, half in ((2, p[:, 0] > 0), (11, p[:, 0] < 0)):
                upper = arm & half & (y > .73)
                blend(where[upper], (x[upper] - .086) / .02, [0, s + 4, s + 5])
                lower = arm & half & (y <= .73)
                blend(where[lower], (.715 - y[lower]) / .04, [s + 5, s + 6, s + 7])
        elif min(abs(low[0]), abs(high[0])) > .11 and high[1] < .7:
            first[where] = second[where] = side + (7 if high[1] > .6 else 8)
        elif low[2] + high[2] > .22 and low[1] > .76:
            first[where] = second[where] = 1
    return np.column_stack([first, second, np.round(share * 255), np.zeros(len(points))]).astype(np.uint8)


def pack(data):
    size = struct.unpack("<I", data[12:16])[0]
    gltf, start = json.loads(data[20:20 + size]), 28 + size
    views = [(start + v.get("byteOffset", 0), v["byteLength"], v.get("byteStride")) for v in gltf["bufferViews"]]

    def accessor(index):
        a = gltf["accessors"][index]
        kind = np.dtype({5123: "<u2", 5125: "<u4", 5126: "<f4"}[a["componentType"]])
        width = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4}[a["type"]]
        first, _, stride = views[a["bufferView"]]
        return np.ndarray((a["count"], width), kind, data, first + a.get("byteOffset", 0),
                          (stride or width * kind.itemsize, kind.itemsize)).copy()

    def image(slot):
        first, length, _ = views[gltf["images"][gltf["textures"][slot["index"]]["source"]]["bufferView"]]
        pixels = np.asarray(Image.open(io.BytesIO(data[first:first + length])).convert("RGB")) / np.float32(255)
        if pixels.shape != (4096, 4096, 3):
            raise ValueError("Expected 4096-pixel textures")
        return pixels

    if len(gltf["meshes"]) != 1 or len(gltf["meshes"][0]["primitives"]) != 1:
        raise ValueError("Expected one mesh with one material")
    part = gltf["meshes"][0]["primitives"][0]
    points, normals, tangents, uv = (accessor(part["attributes"][k]) for k in ("POSITION", "NORMAL", "TANGENT", "TEXCOORD_0"))
    indices = accessor(part["indices"]).astype("<u2")
    if len(points) > 65535:
        raise ValueError("Too many vertices for 16-bit indices")

    # Bake the node transforms, which turn a Z-up export upright.
    pose, node = np.eye(4), gltf["nodes"][gltf["scenes"][0]["nodes"][0]]
    while True:
        if "matrix" in node:
            pose = pose @ np.reshape(node["matrix"], (4, 4)).T
        if "mesh" in node:
            break
        node = gltf["nodes"][node["children"][0]]
    points, normals, tangents[:, :3] = (np.einsum("ij,nj->ni", pose[:3, :3], v) for v in (points, normals, tangents[:, :3]))
    height = np.ptp(points[:, 1])
    points[:, 1] -= points[:, 1].min()
    feet = points[points[:, 1] < .05 * height]
    points[:, [0, 2]] -= ((feet.min(0) + feet.max(0)) / 2)[[0, 2]]
    vertices = np.hstack([points / height, uv[:, :1], unit(normals), uv[:, 1:], unit(tangents[:, :3]), tangents[:, 3:]])

    material = gltf["materials"][part["material"]]
    pbr = material["pbrMetallicRoughness"]
    flat = np.array([1, 1, 0], np.float32)
    textures = compress([
        (halve(linear(image(pbr["baseColorTexture"]))), halve, srgb),
        (unit(halve(image(material["normalTexture"]) * 2 - 1)), lambda n: unit(halve(n)), lambda n: (n * .5 + .5) * flat),
        (halve(halve(image(pbr["metallicRoughnessTexture"]))), halve, lambda a: a[..., [1, 2, 0]] * flat),
    ])
    bones = rig(vertices[:, :3], indices.reshape(-1, 3))
    body = np.hstack([vertices.astype("<f4").view(np.uint8), bones]).tobytes() + indices.tobytes()
    return struct.pack("<4sIII", b"FIG2", len(points), indices.size, 0) + body + bytes(-len(body) % 16) + textures


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.write_bytes(pack(args.source.read_bytes()))
