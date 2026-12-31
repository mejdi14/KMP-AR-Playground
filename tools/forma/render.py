"""Render the packaged FRM1 meshes with the Forma catalog's orthographic views."""

import argparse
import math
import shutil
import struct
from pathlib import Path

import bpy
import numpy as np
from mathutils import Vector

ANDROID = Path("androidApp/src/main/assets/forma").resolve()
IOS = Path("iosApp/iosApp/FormaAssets").resolve()

# Width, Y-up camera offset and horizontal shift from catalog.js at cd48797.
VIEWS = {
    "halo": (1.56, (1.1, 0.55, 4), 0.0),
    "cove": (1.92, (2.4, 1.6, 4), 0.04),
    "reed": (1.46, (0.7, 0.85, 4), 0.0),
    "island": (1.58, (3.06, 2.5, 3.06), 0.0),
}


def put(name, data, location=(0, 0, 0)):
    obj = bpy.data.objects.new(name, data)
    bpy.context.scene.collection.objects.link(obj)
    obj.location = location
    return obj


def finish(name, values):
    material = bpy.data.materials.new(name)
    tree = material.node_tree
    shader = next(node for node in tree.nodes if node.type == "BSDF_PRINCIPLED")
    rgb = values[:3]
    linear = np.where(rgb <= 0.04045, rgb / 12.92, ((rgb + 0.055) / 1.055) ** 2.4)
    shader.inputs["Base Color"].default_value = (*linear, 1)
    shader.inputs["Roughness"].default_value = values[3]
    shader.inputs["Emission Color"].default_value = (*values[4:7], 1)
    shader.inputs["Emission Strength"].default_value = 1
    shader.inputs["Metallic"].default_value = values[7]
    if name == "cove" and values[3] > 0.9:
        # Fine cloth fibers catch grazing light on the wool and piping.
        shader.inputs["Sheen Weight"].default_value = 0.18
        noise = tree.nodes.new("ShaderNodeTexNoise")
        noise.inputs["Scale"].default_value = 230
        bump = tree.nodes.new("ShaderNodeBump")
        bump.inputs["Strength"].default_value = 0.35
        bump.inputs["Distance"].default_value = 0.001
        tree.links.new(noise.outputs["Fac"], bump.inputs["Height"])
        tree.links.new(bump.outputs["Normal"], shader.inputs["Normal"])
    return material


def island_material(mesh, packed):
    # Interpolate the terrain bake and the water gradient across triangles.
    # Each attribute's alpha stores the corresponding finish parameter.
    material = finish("island", np.zeros(8))
    tree = material.node_tree
    shader = next(node for node in tree.nodes if node.type == "BSDF_PRINCIPLED")
    for offset, color, scalar in ((0, "Base Color", "Roughness"), (4, "Emission Color", "Metallic")):
        values = packed[:, offset:offset + 4] / 255.0
        if offset == 0:
            rgb = values[:, :3]
            values[:, :3] = np.where(rgb <= 0.04045, rgb / 12.92, ((rgb + 0.055) / 1.055) ** 2.4)
        attr = mesh.color_attributes.new(name=color, type="FLOAT_COLOR", domain="POINT")
        attr.data.foreach_set("color", values.astype(np.float32).ravel())
        node = tree.nodes.new("ShaderNodeVertexColor")
        node.layer_name = attr.name
        tree.links.new(node.outputs["Color"], shader.inputs[color])
        tree.links.new(node.outputs["Alpha"], shader.inputs[scalar])
    mesh.materials.append(material)


def product(name):
    data = (ANDROID / f"forma_{name}.mesh").read_bytes()
    magic, count, elements, stride = struct.unpack_from("<4sIII", data)
    if magic != b"FRM1" or stride != 32:
        raise ValueError("Expected FRM1 mesh")
    vertices = np.frombuffer(data, dtype="<3f4,3f4,8u1", count=count, offset=16)
    faces = np.frombuffer(data, "<u2", elements, 16 + stride * count).reshape(-1, 3)
    if name == "island":
        # Cycles already shades both sides of each leaf. Drop reversed copies
        # used for native back-face culling to avoid coincident shadow casters.
        _, first = np.unique(np.sort(faces, axis=1), axis=0, return_index=True)
        faces = faces[np.sort(first)]
    # Rotate +90 degrees around X to change Y-up to Z-up.
    rotation = np.array([[1, 0, 0], [0, 0, 1], [0, -1, 0]], dtype=np.float32)
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata((vertices["f0"] @ rotation).tolist(), [], faces.tolist())
    mesh.shade_smooth()
    mesh.normals_split_custom_set_from_vertices((vertices["f1"] @ rotation).tolist())
    if name == "island":
        island_material(mesh, vertices["f2"])
        return put(name, mesh)
    finishes, slots = np.unique(vertices["f2"][faces[:, 0]], axis=0, return_inverse=True)
    for values in finishes:
        mesh.materials.append(finish(name, values / 255.0))
    mesh.polygons.foreach_set("material_index", slots.astype(np.int32))
    put(name, mesh)


def studio(eye):
    # Curve the warm sweep behind each product near the original horizon.
    front = Vector((eye.x, eye.y, 0)).normalized()
    right = Vector((-front.y, front.x, 0))
    up = Vector((0, 0, 1))
    depth = max(0.94, 0.17 * eye.length / eye.z)
    profile = [(5, 0)]
    for i in range(25):
        t = i * math.pi / 48
        profile.append((-depth - 0.32 * math.sin(t), 0.32 * (1 - math.cos(t))))
    profile.append((-depth - 0.32, 5))
    vertices = [front * y + right * x + up * z for y, z in profile for x in (-5, 5)]
    quads = [(i, i + 1, i + 3, i + 2) for i in range(0, len(vertices) - 2, 2)]
    sweep = bpy.data.meshes.new("Sweep")
    sweep.from_pydata(vertices, [], quads)
    sweep.shade_smooth()
    sweep.materials.append(finish("Sand", np.array([233, 215, 196, 220, 0, 0, 0, 0]) / 255))
    put("Sweep", sweep)

    def softbox(name, x, y, z, width, height, watts, tint):
        light = bpy.data.lights.new(name, "AREA")
        light.shape = "RECTANGLE"
        light.size, light.size_y = width, height
        light.energy, light.color = watts, tint
        lamp = put(name, light, right * x + front * y + up * z)
        lamp.rotation_euler = (up * 0.45 - lamp.location).to_track_quat("-Z", "Y").to_euler()

    softbox("Key", 1.75, 1.55, 2.65, 1.25, 1.85, 110, (1, 0.955, 0.89))
    softbox("Fill", -1.65, 2.0, 1.3, 1.65, 2.2, 47, (0.9, 0.95, 1))
    softbox("Rim", -1.55, -0.65, 2.1, 0.55, 1.65, 54, (1, 0.93, 0.85))


def photograph(name, width, offset, shift):
    # Run in a standalone bpy process, with a fresh scene for each product.
    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    scene.render.engine = "CYCLES"
    scene.cycles.samples = 96
    scene.cycles.adaptive_threshold = 0.015
    scene.cycles.use_denoising = True
    scene.cycles.sample_clamp_indirect = 5
    scene.view_settings.view_transform = "Khronos PBR Neutral"
    scene.world = bpy.data.worlds.new("Ambient")
    scene.world.color = (0.25, 0.25, 0.25)
    scene.render.resolution_x = scene.render.resolution_y = 1024
    scene.render.resolution_percentage = 100
    scene.render.image_settings.file_format = "JPEG"
    scene.render.image_settings.quality = 95

    eye = Vector((offset[0], -offset[2], offset[1]))
    camera = bpy.data.cameras.new("Catalog")
    camera.type = "ORTHO"
    camera.ortho_scale = width
    camera.shift_x = shift
    target_height = 0.425 if name == "island" else 0.5
    scene.camera = put("Catalog", camera, eye + Vector((0, 0, target_height)))
    scene.camera.rotation_euler = (-eye).to_track_quat("-Z", "Y").to_euler()
    product(name)
    studio(eye)
    output = ANDROID / f"forma_{name}.jpg"
    scene.render.filepath = str(output)
    if "FINISHED" not in bpy.ops.render.render(write_still=True):
        raise RuntimeError(f"Unable to render {name}")
    shutil.copyfile(output, IOS / output.name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("product", choices=VIEWS, nargs="?")
    selected = parser.parse_args().product
    for key in ([selected] if selected else VIEWS):
        photograph(key, *VIEWS[key])
