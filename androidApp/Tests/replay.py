"""Run after :androidApp:testDebugUnitTest. Uses NumPy, Pillow and the SDK’s macOS SwiftShader libraries."""
import ctypes as c
import functools
import json
import math
import os
from pathlib import Path
import struct
import sys
import zlib

import numpy as np

APP = Path(__file__).resolve().parents[1]
OUT = APP / "build/skyline-replay"
REPLAY = json.loads((APP.parent / "fixtures/skyline-replay.json").read_text())
W, H = REPLAY["width"], REPLAY["height"]
SDK = Path(os.environ.get("ANDROID_HOME", "/opt/android-sdk"))
LIB = SDK / "emulator/lib64/gles_angle/libswiftshader_lib"
gl = c.CDLL(str(LIB) + "GLESv2.dylib")
egl = c.CDLL(str(LIB) + "EGL.dylib")


def context():
    def attrs(*items):
        return (c.c_int * (len(items) + 1))(*items, 0x3038)

    for fn in (egl.eglGetDisplay, egl.eglCreateContext, egl.eglCreatePbufferSurface):
        fn.restype = c.c_void_p
    display = c.c_void_p(egl.eglGetDisplay(None))
    assert egl.eglInitialize(display, None, None)
    config, count = c.c_void_p(), c.c_int()
    # Pbuffer with ES 3, RGBA8 and depth24.
    settings = attrs(0x3033, 1, 0x3040, 0x40, 0x3024, 8, 0x3023, 8, 0x3022, 8, 0x3021, 8, 0x3025, 24)
    assert egl.eglChooseConfig(display, settings, c.byref(config), 1, c.byref(count)) and count.value
    ctx = c.c_void_p(egl.eglCreateContext(display, config, None, attrs(0x3098, 3)))
    surface = c.c_void_p(egl.eglCreatePbufferSurface(display, config, attrs(0x3057, W, 0x3056, H)))
    assert egl.eglMakeCurrent(display, surface, surface, ctx), hex(egl.eglGetError())
    gl.glGetString.restype = c.c_char_p
    print(gl.glGetString(0x1F01).decode(), gl.glGetString(0x1F02).decode())
    return display


def program(name):
    result = gl.glCreateProgram()
    status, log = c.c_int(), c.create_string_buffer(4096)
    for ext, kind in ((".vert", 0x8B31), (".frag", 0x8B30)):
        shader = gl.glCreateShader(kind)
        source = c.c_char_p((OUT / (name + ext)).read_bytes())
        gl.glShaderSource(shader, 1, c.byref(source), None)
        gl.glCompileShader(shader)
        gl.glGetShaderiv(shader, 0x8B81, c.byref(status))
        gl.glGetShaderInfoLog(shader, len(log), None, log)
        assert status.value, (name, ext, log.value)
        gl.glAttachShader(result, shader)
        gl.glDeleteShader(shader)
    gl.glBindAttribLocation(result, 0, b"point")
    gl.glLinkProgram(result)
    gl.glGetProgramiv(result, 0x8B82, c.byref(status))
    gl.glGetProgramInfoLog(result, len(log), None, log)
    assert status.value, (name, log.value)
    return result


def mesh(packed=None, wide=False):
    stride = 4 if wide else 2
    if packed:
        blob = packed.read_bytes()
        magic, vertices, count = struct.unpack_from("<4sII", blob)
        assert magic == (b"SPH4" if wide else b"SPH1") and len(blob) == 12 + vertices * 16 + count * stride
        offset = 12 + vertices * 16
        buffers = {"points": blob[12:offset], "indices": blob[offset:]}
        assert np.frombuffer(buffers["indices"], "<u4" if wide else "<u2").max() < vertices

    obj = c.c_uint()
    gl.glGenVertexArrays(1, c.byref(obj))
    gl.glBindVertexArray(obj)
    for name, target in (("points", 0x8892), ("indices", 0x8893)):
        data = buffers[name] if packed else (OUT / name).read_bytes()
        gl.glGenBuffers(1, c.byref(obj))
        gl.glBindBuffer(target, obj)
        gl.glBufferData(target, c.c_ssize_t(len(data)), data, 0x88E4)
    gl.glVertexAttribPointer(0, 4, 0x1406, 0, 0, None)
    gl.glEnableVertexAttribArray(0)
    return len(data) // stride


def matrix(name):
    return (c.c_float * 16).from_buffer_copy((OUT / name).read_bytes())


def expected_bounds(name):
    # Same independent tangent and finely sampled base bounds as WorldLockChecks.swift.
    m, v = matrix("model"), matrix(name + ".view")
    radius = m[5]

    def transform(x, y, z):
        return [v[i] * x + v[i+4] * y + v[i+8] * z + v[i+12] for i in range(3)]

    x, y, z = transform(*m[12:15])
    cx, cy, fx, fy = (REPLAY[key] for key in ("cx", "cy", "fx", "fy"))

    def tangent(axis, sign):
        return math.tan(math.atan2(axis, -z) + sign * math.asin(radius / math.hypot(axis, z)))

    left, right = cx + fx * tangent(x, -1), cx + fx * tangent(x, 1)
    top, bottom = cy + fy * tangent(-y, -1), 0
    cut = -.36
    height = 2 * 366 / 516 - 1 + cut
    for flare, drop in ((.054, .006), (.054, .020), (.039, height - .014), (.020, height)):
        ring = radius * (math.sqrt(1 - cut ** 2) + flare)
        for i in range(720):
            a = math.pi * i / 360
            u, h, d = transform(m[12] + ring * math.sin(a), m[13] + radius * (cut - drop), m[14] + ring * math.cos(a))
            left, right = min(left, cx - fx * u/d), max(right, cx - fx * u/d)
            bottom = max(bottom, cy + fy * h/d)
    return left, top, right, bottom


def png(path, rgba, W=W, H=H):
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))

    header = struct.pack(">IIBBBBB", W, H, 8, 6, 0, 0, 0)
    rows = b"".join(b"\0" + rgba[i:i + 4*W] for i in range((H-1)*W*4, -1, -4*W))
    path.write_bytes(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))


def replay(packed=None):
    program("camera")  # Link the external image shader. No physical camera in this replay.
    sphere = program("sphere")
    gl.glUseProgram(sphere)
    count = mesh(packed)
    if packed:
        blob = packed.read_bytes()
        n = struct.unpack_from("<I", blob, 4)[0]
        points = np.frombuffer(blob, "<f4", n * 4, 12).reshape(n, 4).copy()
        points[:, 3] = 1
    gl.glEnable(0x0B44)  # cull back faces
    gl.glEnable(0x0B71)  # depth test
    gl.glViewport(0, 0, W, H)
    gl.glUniform1i(gl.glGetUniformLocation(sphere, b"raw"), 1)
    surface(sphere, "0.7")
    clip = gl.glGetUniformLocation(sphere, b"clip")
    pixels = c.create_string_buffer(W * H * 4)
    peak = 0
    for frame in REPLAY["frames"]:
        name = frame["name"]
        gl.glClear(0x4100)
        gl.glUniformMatrix4fv(clip, 1, 0, matrix(name + ".clip"))
        gl.glDrawElements(4, count, 0x1403, None)
        gl.glReadPixels(0, 0, W, H, 0x1908, 0x1401, pixels)
        assert gl.glGetError() == 0
        data = pixels.raw
        if name in ("away", "behind"):
            assert not data.strip(b"\0"), name
            continue
        if name == "lock":
            initial = data
            png(OUT / ("lock-mputto.png" if packed else "lock.png"), data)
        if name == "return":
            assert initial == data
        alpha = data[3::4]
        assert alpha.count(255) > 0 and alpha.count(255) + alpha.count(0) == len(alpha)
        rows = [alpha[i:i+W] for i in range(0, len(alpha), W) if 255 in alpha[i:i+W]]
        bounds = (min(r.index(255) for r in rows), H - 1 - alpha.rindex(255) // W,
                  1 + max(r.rindex(255) for r in rows), H - alpha.index(255) // W)
        if packed:
            clip_points = points @ floats(name + ".clip").reshape(4, 4)
            x, y = (clip_points[:, :2] / clip_points[:, 3:4]).T
            expected = ((1+x.min())*W/2, (1-y.max())*H/2, (1+x.max())*W/2, (1-y.min())*H/2)
        else:
            expected = expected_bounds(name)
        error = max(abs(a - b) for a, b in zip(bounds, expected))
        assert error <= 1, (name, bounds, error)
        peak = max(peak, error)
    center = float((OUT / "center-error").read_text())
    print(f"{len(REPLAY['frames'])} poses passed. Peak center {center:.5f} px, silhouette {peak:.5f} px.")


def floats(name):
    return np.fromfile(OUT / name, dtype="<f4")


def loc(shader, name):
    return gl.glGetUniformLocation(shader, name.encode())


@functools.lru_cache(maxsize=2)
def globe_texture(name):
    from PIL import Image
    with Image.open(APP.parent / "iosApp/iosApp/Models" / name) as image:
        assert image.size == (2048, 1024) and image.mode == "RGB"
        pixels = image.tobytes()
    texture = c.c_uint()
    gl.glGenTextures(1, c.byref(texture))
    gl.glBindTexture(0xDE1, texture)
    gl.glTexImage2D(0xDE1, 0, 0x8051, 2048, 1024, 0, 0x1907, 0x1401, pixels)
    gl.glTexParameteri(0xDE1, 0x2801, 0x2703)
    gl.glTexParameteri(0xDE1, 0x2803, 0x812F)
    gl.glGenerateMipmap(0xDE1)
    return texture


@functools.lru_cache(maxsize=1)
def globe_maps():
    return dict(line.split() for line in (OUT / "globe-maps").read_text().splitlines())


def surface(shader, time):
    data = floats(f"show-{time}")
    name = globe_maps().get(str(int(data[7])))
    if name:
        gl.glActiveTexture(0x84C1)
        gl.glBindTexture(0xDE1, globe_texture(name))
        gl.glActiveTexture(0x84C0)
    gl.glUniform1i(loc(shader, "globe"), 1 if name else 0)
    for i, key in enumerate(("viewer", "material", "eyes", "palette", "layers", "motion")):
        gl.glUniform4fv(loc(shader, key), 1, data[4*i:4*i+4].tobytes())
    gl.glUniform4fv(loc(shader, "seeds[0]"), 96, floats("seeds").tobytes())
    gl.glUniformMatrix3fv(loc(shader, "face"), 1, 0, data[32:].tobytes())
    return data


class Target:
    def __init__(self, width=W, height=H, fmt=0x8058, depth=False, samples=False, mip_levels=1):
        self.size = width, height
        self.fbo, self.tex = c.c_uint(), c.c_uint()
        gl.glGenFramebuffers(1, c.byref(self.fbo))
        self.bind()
        if depth or samples:
            rb = c.c_uint()
            gl.glGenRenderbuffers(1, c.byref(rb))
            gl.glBindRenderbuffer(0x8D41, rb)
            if samples:
                gl.glRenderbufferStorageMultisample(0x8D41, 4, fmt, width, height)
            else:
                gl.glRenderbufferStorage(0x8D41, 0x81A6, width, height)
            gl.glFramebufferRenderbuffer(0x8D40, 0x8CE0 if samples else 0x8D00, 0x8D41, rb)
        if not samples:
            gl.glGenTextures(1, c.byref(self.tex))
            self.sample(0)
            gl.glTexStorage2D(0xDE1, mip_levels, fmt, width, height)
            for key in (0x2800, 0x2801, 0x2802, 0x2803):
                gl.glTexParameteri(0xDE1, key, 0x2601 if key < 0x2802 else 0x812F)
            gl.glFramebufferTexture2D(0x8D40, 0x8CE0, 0xDE1, self.tex, 0)
        assert gl.glCheckFramebufferStatus(0x8D40) == 0x8CD5

    def bind(self):
        gl.glBindFramebuffer(0x8D40, self.fbo)
        gl.glViewport(0, 0, *self.size)

    def sample(self, unit):
        gl.glActiveTexture(0x84C0 + unit)
        gl.glBindTexture(0xDE1, self.tex)


def synthetic_camera():
    # OpticalChecks.swift's gray BT.601 test scene. Values are already display encoded.
    y, x = np.ogrid[:H, :W]
    image = np.where((abs(y-550) < 4) & ((abs(x-1160) < 5) | (abs(x-960) < 5)), 248, 8 + y//64)
    wall = np.where((x%48 < 4) | (y%20 == 1), 66, np.where(y%20 < 8, 39, 25))
    wall[(abs(y-615) < 3) & (x%100 < 26)] = 246
    wall[628:633] = 0
    image[510:691, 430:791] = wall[510:691, 430:791]
    road = 35 + (x*53 + y*31)%12
    road[(abs(y-800) < 3) & (x%60 < 10)] = 248
    road[838:843] = 0
    image[720:921, 680:1261] = road[720:921, 680:1261]
    image[365:701, 260:386] = np.where((x%18 < 5) & (y%19 < 6), 92, 21)[365:701, 260:386]
    return np.repeat(image[:, :, None].astype(np.uint8), 3, axis=2)


def timeline():
    """Use the production Kotlin capture decisions, including camera timestamps, in GLES."""
    result = []
    n = 160*90
    for line in (OUT / "occlusion.timeline").read_text().splitlines():
        stamp, name, tracked = line.split()
        data = (OUT / ("occ-" + stamp)).read_bytes()
        evidence = np.frombuffer(data[:4*n], np.uint8).reshape(90, 160, 4)
        truth = np.frombuffer(data[4*n:5*n], np.uint8).reshape(90, 160)
        dense = np.frombuffer(data[5*n:], "<u2").reshape(90, 160)
        result.append((int(stamp), name, int(tracked), evidence, truth, dense))
    return result


def foreground_pass(shader, evidence, texture, camera, width, height, guided=True):
    gl.glUseProgram(shader)
    gl.glActiveTexture(0x84C0)
    gl.glBindTexture(0xDE1, texture)
    for key in (0x2800, 0x2801):
        gl.glTexParameteri(0xDE1, key, 0x2600)
    gl.glTexImage2D(0xDE1, 0, 0x8058, 160, 90, 0, 0x1908, 0x1401, evidence.tobytes())
    camera.sample(1)
    gl.glUniform1i(loc(shader, "camera"), 1)
    gl.glUniform1i(loc(shader, "guided"), guided)
    gl.glUniform2f(loc(shader, "pixel"), c.c_float(1/width), c.c_float(1/height))
    gl.glDrawArrays(4, 0, 3)


def occlusion():
    program("diagnostic")
    shader = program("foreground")
    texture = c.c_uint()
    gl.glGenTextures(1, c.byref(texture))
    scale = 4
    w, h = 160*scale, 90*scale
    camera, mask = Target(w, h), Target(w, h)
    gl.glDisable(0x0B71)
    gl.glDisable(0x0B44)
    def up(a):
        return a.repeat(scale, 0).repeat(scale, 1)
    # Exact old shader: bilinear coverage followed by smoothstep(.2,.8).
    def smooth(a):
        a = np.clip(a, 0, 1)
        return a*a*(3-2*a)
    def legacy(d):
        a = (d > 0) * (1-smooth((d.astype(float)-3500)/500))
        for axis in (0, 1):
            n = a.shape[axis]
            pos = np.clip((np.arange(n*scale)+.5)/scale-.5, 0, n-1)
            t = (pos % 1).reshape((-1, 1) if axis == 0 else (1, -1))
            a = (1-t)*np.take(a, pos.astype(int), axis) + t*np.take(a, np.ceil(pos).astype(int), axis)
        return smooth((a-.2)/.6)

    y, x = np.ogrid[:h,:w]
    shell = ((x-w/2)**2+(y-h/2)**2 <= (16*scale)**2) & (y >= 39*scale)
    measurements = [[], []]
    last_time = 0
    for stamp, name, tracked, evidence, truth, dense in timeline():
        assert stamp > last_time
        last_time = stamp
        if not tracked:
            assert not evidence[:,:,0].any()
            continue
        rgb = np.clip((up(evidence[:,:,1]).astype(float)-16)/.859,0,255).astype(np.uint8)
        camera.sample(0)
        gl.glTexSubImage2D(0xDE1, 0, 0, 0, w, h, 0x1908, 0x1401, np.repeat(rgb[:,:,None],4,axis=2).tobytes())
        mask.bind()
        foreground_pass(shader, evidence, texture, camera, w, h)
        pixels = c.create_string_buffer(w*h*4)
        gl.glReadPixels(0,0,w,h,0x1908,0x1401,pixels)
        assert not gl.glGetError()
        current = 1 - np.frombuffer(pixels.raw,np.uint8).reshape(h,w,4)[:,:,0]/255.
        target = up(truth).astype(bool)
        for data, mask_values in zip(measurements, (legacy(dense), current)):
            data.append((name, mask_values, target))
        if name == "full":
            assert current[shell].min() == 1
        if name == "handHold":
            assert current[52*scale,70*scale] == 0 and current[52*scale,75*scale] == 1
    for label, rows in zip(("old", "new"), measurements):
        misses = false = fg = bg = run = blackout = 0
        edges, bars = [], []
        entry = clear = None
        for i, (name, a, truth) in enumerate(rows):
            inside = truth & shell
            outside = ~truth & shell
            misses += (1-a[inside]).sum()
            false += a[outside].sum()
            fg += inside.sum()
            bg += outside.sum()
            run = run+1 if not inside.any() and a[shell].mean() > .98 else 0
            blackout = max(blackout, run)
            if name == "dim":
                print(f"{label} lower contrast missed {100*(1-a[inside]).mean():.2f}%")
            if name == "dimExit":
                assert a[shell].max() == 0
            if name == "handEnter":
                start = i
            if name.startswith("hand") and entry is None and a[inside].mean() > .90:
                entry = i-start
            if name == "exit":
                clear = next((j for j, row in enumerate(rows[i:]) if row[1][shell].mean() < .01), None)
            if name.startswith("bar"):
                # Register the lateral displacement from the rasterized truth.
                origin = np.flatnonzero(truth[45*scale])[0] - 72*scale
                bars.append(np.roll(a,-origin,axis=1)[32*scale:60*scale,68*scale:80*scale])
                cols = np.flatnonzero(a[45*scale] > .5)
                ref = np.flatnonzero(truth[45*scale])
                if len(cols):
                    edges.extend([abs(cols[0]-ref[0]),abs(cols[-1]-ref[-1])])
        flicker = np.abs(np.diff(bars,axis=0)).mean()
        print(f"{label} shell FP {100*false/bg:.3f}% FN {100*misses/fg:.3f}% blackout {blackout} frames "
              f"entry {entry} exit {clear} frames, bar max edge {max(edges)} px at {w}x{h} "
              f"({len(edges)//2}/{len(bars)} detected), aligned flicker {flicker:.4f}")
        if label == "new":
            assert false/bg < .01 and misses/fg < .03 and blackout == 0
            assert entry == clear == 0 and len(edges) == 2*len(bars) and max(edges) <= 1
            assert flicker < .02


def draw_blueprint(fixture, mask, masked):
    shader = blueprint_program()
    gl.glUseProgram(shader)
    gl.glUniform2f(loc(shader, "size"), c.c_float(W), c.c_float(H))
    gl.glUniform1i(loc(shader, "masked"), masked)
    gl.glUniform1i(loc(shader, "visibility"), 0)
    mask.sample(0)
    old, vao, buffer = c.c_int(), c.c_uint(), c.c_uint()
    gl.glGetIntegerv(0x85B5, c.byref(old))
    gl.glGenVertexArrays(1, c.byref(vao))
    gl.glBindVertexArray(vao)
    gl.glGenBuffers(1, c.byref(buffer))
    gl.glBindBuffer(0x8892, buffer)
    gl.glEnable(0x0BE2)
    gl.glBlendFunc(1, 0x0303)
    for key in ("panels", "lines"):
        data = np.array(fixture[key], dtype="<f4")
        gl.glBufferData(0x8892, data.nbytes, data.tobytes(), 0x88E0)
        for i in range(3):
            gl.glEnableVertexAttribArray(i)
            gl.glVertexAttribPointer(i, 4, 0x1406, 0, 48, c.c_void_p(i*16))
            gl.glVertexAttribDivisor(i, 1)
        gl.glUniform1i(loc(shader, "panels"), key == "panels")
        gl.glDrawArraysInstanced(5, 0, 4, len(data))
    gl.glDisable(0x0BE2)
    gl.glBindBuffer(0x8892, 0)
    gl.glBindVertexArray(old)
    gl.glDeleteBuffers(1, c.byref(buffer))
    gl.glDeleteVertexArrays(1, c.byref(vao))


@functools.cache
def blueprint_program():
    return program("blueprint")


def optics(compact=False, comparison=None, ultra=False, balanced=False, artwork_only=False):
    sphere, roof, reduce, composite = map(program, ("sphere", "roof", "reduce", "composite"))
    foreground = program("foreground")
    ordering = program("ordering")
    depth_texture = c.c_uint()
    gl.glGenTextures(1, c.byref(depth_texture))
    wide = comparison is not None and comparison[0] == "full"
    count = mesh(comparison[1] if comparison else None, wide)
    index_type = 0x1405 if wide else 0x1403
    camera = Target()
    original = synthetic_camera()
    gl.glTexSubImage2D(0xDE1, 0, 0, 0, W, H, 0x1908, 0x1401, np.pad(
        original[::-1], ((0, 0), (0, 0), (0, 1)), constant_values=255).tobytes())
    mask, samples = Target(fmt=0x8229), Target(fmt=0x8229, samples=True)
    fmt = 0x8058 if compact else 0x881A
    w, h = (W*2//3, H*2//3) if compact else (W, H)
    if ultra:
        w, h = W*3//2, H*3//2
    if balanced:
        w, h = W*85//100, H*85//100
    shell = Target(w, h, fmt, depth=True)
    levels = [Target(w//scale, h//scale, fmt) for scale in ((4, 8, 16) if compact or balanced else (4, 8, 16, 32))]
    for shader in (sphere, reduce, composite):
        gl.glUseProgram(shader)
        gl.glUniform1i(loc(shader, "lowRange"), compact)
    for i, key in enumerate(("camera", "building", "tight", "wide", "roof")):
        gl.glUniform1i(loc(composite, key), i)
    gl.glUniformMatrix3fv(loc(composite, "footprint"), 1, 0, floats("footprint").tobytes())
    def apply_patch(key, name):
        patch = floats(name)
        gl.glUniformMatrix3fv(loc(composite, key), 1, 0, patch[:9].tobytes())
        gl.glUniform4fv(loc(composite, key+"Response"), 1, patch[9:].tobytes())

    apply_patch("wall", "wall")
    apply_patch("road", "road")

    def draw(time, edge=None, bloom=True, scan=None, evidence=None, guided=False, exact=False, drawing=None, projection="optical.clip", half_band=False):
        masked = bool(edge) or evidence is not None
        if evidence is not None:
            (samples if edge else mask).bind()
            foreground_pass(foreground, evidence, depth_texture, camera, W, H, guided)
            if exact:
                gl.glUseProgram(ordering)
                gl.glUniform1i(loc(ordering,"surfacePass"),1)
                gl.glUniform1i(loc(ordering,"camera"),1)
                gl.glUniform2f(loc(ordering,"pixel"),c.c_float(1/W),c.c_float(1/H))
                # Same silhouette, at 5 m instead of 500 m.
                clip = np.frombuffer(matrix("optical.clip"),"<f4").copy().reshape(4,4)
                clip[:,[0,1,3]] *= .01
                clip[:,2] = clip[:,3]*1.0003334
                clip[3,2] -= 1.0001667
                gl.glUniformMatrix4fv(loc(ordering,"clip"),1,0,clip.tobytes())
                gl.glEnable(0x0B44)
                gl.glEnable(0x0BE2)
                gl.glBlendEquation(0x8008)
                gl.glDrawElements(4,count,index_type,None)
                gl.glBlendEquation(0x8006)
                gl.glDisable(0x0BE2)
                gl.glDisable(0x0B44)
        elif edge:
            samples.bind()
            gl.glClearColor(*map(c.c_float, (1, 1, 1, 1)))
            gl.glClear(0x4000)
        if edge:
            gl.glUseProgram(roof)
            gl.glUniform4fv(loc(roof, "corners[0]"), 2, floats(f"roof-{edge}").tobytes())
            gl.glUniformMatrix4fv(loc(roof, "clip"), 1, 0, matrix("roof.clip"))
            gl.glDrawArrays(4, 0, 3)
            gl.glBindFramebuffer(0x8CA9, mask.fbo)
            gl.glBlitFramebuffer(0, 0, W, H, 0, 0, W, H, 0x4000, 0x2600)
        if half_band:
            # SwiftShader can resolve the half-pixel roof to a fully visible R8 row.
            # Exercise the compositor separately with known 50% coverage.
            mask.sample(0)
            gl.glTexSubImage2D(0xDE1, 0, 0, H-601, W, 9, 0x1903, 0x1401, bytes([128])*(9*W))
        shell.bind()
        gl.glClearColor(*map(c.c_float, (0, 0, 0, 0)))
        gl.glClear(0x4100)
        gl.glEnable(0x0B44)
        gl.glEnable(0x0B71)
        gl.glUseProgram(sphere)
        data = surface(sphere, time)
        gl.glUniformMatrix4fv(loc(sphere, "clip"), 1, 0, matrix(projection))
        gl.glUniform2f(loc(sphere, "texel"), c.c_float(1/w), c.c_float(1/h))
        gl.glUniform1i(loc(sphere, "hasRoof"), masked)
        mask.sample(0)
        gl.glDrawElements(4, count, index_type, None)
        gl.glDisable(0x0B44)
        gl.glDisable(0x0B71)
        gl.glUseProgram(reduce)
        for i, target in enumerate(levels if bloom else ()):
            target.bind()
            (levels[i-1] if i else shell).sample(0)
            gl.glUniform1i(loc(reduce, "first"), i == 0)
            gl.glDrawArrays(4, 0, 3)
        gl.glBindFramebuffer(0x8D40, 0)
        gl.glViewport(0, 0, W, H)
        gl.glUseProgram(composite)
        for unit, target in enumerate((camera, shell, levels[0 if ultra else 1], levels[-1], mask)):
            target.sample(unit)
        if not bloom:
            data[24] = 0
        data[27] = 2 if ultra else -1 if compact or balanced else 1
        payload = np.array(scan or [0]*8, dtype="<f4")
        gl.glUniform4fv(loc(composite, "scan[0]"), 2, payload.tobytes())
        gl.glUniform4fv(loc(composite, "optics"), 1, data[24:28].tobytes())
        gl.glUniform4fv(loc(composite, "tint"), 1, data[28:32].tobytes())
        gl.glUniform1i(loc(composite, "hasRoof"), masked)
        gl.glDrawArrays(4, 0, 3)
        if drawing:
            draw_blueprint(drawing, mask, masked)
        pixels = c.create_string_buffer(W*H*4)
        gl.glReadPixels(0, 0, W, H, 0x1908, 0x1401, pixels)
        assert gl.glGetError() == 0
        return np.frombuffer(pixels.raw, np.uint8).reshape(H, W, 4)[::-1, :, :3]

    gl.glDisable(0x0B44)
    gl.glDisable(0x0B71)
    y, x = np.ogrid[:H, :W]
    u, v = x * 160 // W, y * 160 // H
    city = np.where(v < 90, 5, np.where((v * 160 + u) % 7 < 3, 120, 48))
    def upload(rgb):
        camera.sample(0)
        rgba = np.pad(rgb[::-1], ((0, 0), (0, 0), (0, 1)), constant_values=255)
        gl.glTexSubImage2D(0xDE1, 0, 0, 0, W, H, 0x1908, 0x1401, rgba.tobytes())

    def check_artwork(tier):
        shell_area = np.s_[350:620, 765:1155]
        for effect in (OUT / "artwork").read_text().splitlines():
            frames = []
            for time in (1.0, 4.0):
                name = f"art-{effect}-{time}"
                frame = draw(name)[shell_area].copy()
                frames.append(frame)
                ref = APP.parent / "build/skyline-replay" / f"optical.show-{name}.bgra"
                if not compact and ref.exists():
                    metal = np.fromfile(ref, dtype=np.uint8).reshape(H, W, 4)[:, :, 2::-1]
                    error = abs(metal[shell_area].astype(int) - frame).mean()
                    print(name, "mean absolute RGB error", round(error, 3))
                    assert error < 1.0, name
            assert abs(frames[0].astype(int) - frames[1]).mean() > 5, (tier, effect)
        print(f"{tier} passed artwork motion checks.")

    if artwork_only:
        check_artwork("Compact RGBA8" if compact else "High RGBA16F")
        return

    if comparison:
        name, _ = comparison
        result = {}
        for distance in (600, 240):
            projection = f"mesh-{distance}.clip"
            for t in (0.7, 19.0, 60.0):
                key = f"{distance}-{t}"
                frame = draw("mesh-" + key, projection=projection)
                result[key] = frame
                assert not np.array_equal(frame, original)
                if name != "roundtrip":
                    frame.tofile(OUT / f"{name}.{key}.rgb")
            assert not np.array_equal(result[f"{distance}-0.7"], result[f"{distance}-19.0"])
        strip = np.zeros((90, 160, 4), np.uint8)
        strip[:, 76:84] = [255, 64, 10, 255]
        masked = draw("mesh-600-0.7", 600.5, evidence=strip, projection="mesh-600.clip")
        assert np.array_equal(masked[:, 922:998], original[:, 922:998])
        assert np.array_equal(masked[601:], original[601:])
        assert masked[500, 850, 2] > 80 and masked[500, 1070, 2] > 80
        result["window"] = masked
        if name != "roundtrip":
            masked.tofile(OUT / f"{name}.window.rgb")
        print(name, count // 3, "triangles, 600 m roof and foreground passed")
        return result

    upload(np.repeat(city[:, :, None].astype(np.uint8), 3, axis=2))
    fixture = json.loads((APP.parent / "fixtures/blueprint-drawing.json").read_text())
    stages = fixture["uniforms"]
    plain = draw(0.7, bloom=False)
    scans = {"blueprint": draw(0.7, scan=stages["scan"], drawing=fixture),
             "grow": draw(0.7, scan=stages["grow"]), "fade": draw(0.7, scan=stages["fade"])}
    dimmed = draw(0.7, scan=stages["scan"])
    lines = scans["blueprint"].astype(int) - dimmed
    assert dimmed[800, :, 0].mean() * 2 < plain[800, :, 0].mean()
    for x, y in ((300, 600), (620, 600), (460, 410), (660, 600), (720, 600)):
        assert lines[y, x, 0] > 60, (x, y)
    assert lines[450, 460, 0] > 0 and not lines[600, 200].any()
    post = np.zeros((90, 160, 4), np.uint8)
    post[:, 49:57] = [255, 64, 10, 255]
    covered = draw(0.7, scan=stages["scan"], drawing=fixture, evidence=post).astype(int)
    bare = draw(0.7, scan=stages["scan"], evidence=post)
    assert np.array_equal(covered[600, 600:660], bare[600, 600:660]) and lines[600, 620, 0] > 60
    label = covered[598:643, 698:743]
    assert np.array_equal(label, scans["blueprint"][598:643, 698:743]) or np.array_equal(label, bare[598:643, 698:743])
    assert np.array_equal(scans["grow"][400, 940:980], draw(0.7, scan=[*stages["grow"][:3], 0, *stages["grow"][4:]])[400, 940:980])
    for name, pixels in scans.items():
        ref = APP.parent / "build/skyline-replay" / ("optical.scan-" + name + ".bgra")
        if ref.exists() and not (compact or ultra or balanced):
            metal = np.fromfile(ref, dtype=np.uint8).reshape(H, W, 4)[:, :, 2::-1]
            error = abs(metal.astype(int) - pixels).mean()
            print("scan", name, "mean absolute RGB error", round(error, 3))
            assert error < 1.0
    upload(original)
    opening = draw(0.7)
    without = draw(0.7, bloom=False)
    assert np.array_equal(without[540, 1160], original[540, 1160])
    assert opening[540, 1160, 2] > without[540, 1160, 2]
    assert np.array_equal(opening[600, 620], without[600, 620])
    assert opening[370, 960, 2] > 190 and opening[600, 620, 2] > 54
    assert np.array_equal(opening[:240], original[:240])
    boundary = draw(0.7, 600.5)
    assert np.array_equal(draw(0.7, 330.0), original)
    assert np.array_equal(boundary[601:], original[601:])
    assert 60 < boundary[600, 960, 2] < int(opening[600, 960, 2]) - 10
    half = draw(0.7, 600.5, half_band=True)
    assert 150 < half[596, 960, 2] < 190
    assert np.array_equal(half[601:], original[601:])
    strip = np.zeros((90,160,4),np.uint8)
    strip[:,76:84] = [255,64,10,255]
    blocked = draw(0.7, 600.5, evidence=strip)
    assert np.array_equal(blocked[:,922:998], original[:,922:998])
    assert np.array_equal(blocked[601:],original[601:])
    assert blocked[500,825,2] > 80 and blocked[500,1040,2] > 80
    strip[:] = [255,64,10,255]
    assert np.array_equal(draw(0.7,evidence=strip),original)
    assert np.array_equal(draw(0.7,evidence=strip,exact=True),original)
    strip[:,:,2] = 112
    ordered = draw(0.7,evidence=strip,exact=True)
    assert ordered[540,960,2] > 80 and np.array_equal(ordered[540,1150],original[540,1150])
    frames = {row[1]: row[3] for row in timeline()}
    for name in ("pane","exit","resume"):
        value = draw(0.7,evidence=frames[name],guided=True)
        delta = np.abs(value.astype(int)-opening)
        # RGBA8 rounds low-range shell energy before the resolve.
        assert not frames[name][:,:,0].any() and delta.max() <= (3 if compact else 1) and delta.mean() < .001
    for name in ("full","handHold","barStep"):
        evidence = frames[name]
        rgb = np.clip((evidence[::-1,:,1].astype(float)-16)/.859,0,255).astype(np.uint8)
        image = np.repeat(rgb.repeat(12,0).repeat(12,1)[:,:,None],3,axis=2)
        upload(image)
        result = draw(.7,evidence=evidence,guided=True)
        if name == "full":
            assert np.array_equal(result[355:630,770:1150], image[355:630,770:1150])
        if name == "handHold":
            assert np.array_equal(result[470,910],image[470,910])
            assert result[470,950,2] > image[470,950,2]
        if name == "barStep":
            assert np.array_equal(result[510,894],image[510,894])
    upload(original)
    assert np.array_equal(draw(0.7),opening)
    print("Foreground passed ordering, temporal masks, roof union, full cover and removal.")
    # A constant exposure under the plinth isolates the world-space shadow.
    apply_patch("road", "driveway")
    camera.sample(0)
    gray = np.full((H, W, 4), 48, dtype=np.uint8)
    gray[:, :, 3] = 255
    gl.glTexSubImage2D(0xDE1, 0, 0, 0, W, H, 0x1908, 0x1401, gray.tobytes())
    shadow = draw(0.0, bloom=False)
    assert shadow[637, 960, 2] < 42 and shadow[655, 960, 2] == 48
    pool = draw(0.7, bloom=False)
    assert int(pool[655, 960, 2]) > int(pool[637, 960, 2]) + 25
    assert np.all(draw(0.7, 600.5)[601:] == 48)
    apply_patch("road", "road")
    camera.sample(0)
    gl.glTexSubImage2D(0xDE1, 0, 0, 0, W, H, 0x1908, 0x1401, np.pad(
        original[::-1], ((0, 0), (0, 0), (0, 1)), constant_values=255).tobytes())
    tier = "Compact RGBA8" if compact else "High RGBA16F"
    if ultra or balanced:
        tier = "Ultra" if ultra else "Balanced"
        ref = APP.parent / "build/skyline-replay" / f"optical.{tier.lower()}.bgra"
        if ref.exists():
            metal = np.fromfile(ref, dtype=np.uint8).reshape(H, W, 4)[:, :, 2::-1]
            area = np.s_[320:620, 750:1170]
            error = abs(metal[area].astype(int) - opening[area]).mean()
            print(tier, "mean absolute RGB error", round(error, 3))
            assert error < 1.0
        print(f"{tier} passed independent bloom, fractional roof and hidden energy checks.")
        return
    print(f"{tier} passed independent bloom, fractional roof and hidden energy checks.")
    check_artwork(tier)
    if compact:
        return
    diffs, tiles = [], []
    for filename in (OUT / "samples").read_text().splitlines():
        path = OUT / filename
        time = float(path.name[5:])
        frame = draw(time)
        if time == 0.0:
            dark = frame
            assert np.max(dark[550, 960]) < 45
            assert np.array_equal(dark[600, 620], original[600, 620])
        if time in (59.99, 60.0):
            assert np.array_equal(frame, dark)
        if time == 60.7:
            assert np.array_equal(frame, opening)
        if time in (35.0, 43.0):
            for x, y in ((620, 600), (960, 820)):
                assert (int(frame[y, x, 2]) > int(frame[y, x, 0])) == (time == 35.0)
            for x, y in ((620, 615), (620, 630), (960, 800), (960, 840), (330, 590)):
                assert np.array_equal(frame[y, x], original[y, x])
        ref = APP.parent / "build/skyline-replay" / ("optical." + path.name + ".bgra")
        if ref.exists():
            metal = np.fromfile(ref, dtype=np.uint8).reshape(H, W, 4)[:, :, 2::-1]
            error = abs(metal[320:700, 750:1170].astype(int) - frame[320:700, 750:1170])
            diffs.append(error.mean())
            print(path.name, round(error.mean(), 3), np.percentile(error, 99))
        tiles.append(frame[290:722, 480:1440].copy())
    if diffs:
        print(f"Compared {len(diffs)} Metal frames. Worst mean absolute RGB error {max(diffs):.3f}.")
        assert max(diffs) < 1.0
    tiles.append(boundary[290:722, 480:1440])
    review = np.vstack([np.hstack(tiles[i:i+4]) for i in range(0, len(tiles), 4)])
    png(OUT / "review.png", np.pad(review[::-1], ((0, 0), (0, 0), (0, 1)), constant_values=255).tobytes(),
        review.shape[1], review.shape[0])


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run without -O so validation is enabled")
    display = context()
    try:
        if sys.argv[1:] == ["--artwork"]:
            optics(artwork_only=True)
            optics(compact=True, artwork_only=True)
            sys.exit(0)
        replay()
        occlusion()
        optics()
        optics(compact=True)
        optics(ultra=True)
        optics(balanced=True)
        reference = optics(comparison=("original", None))
        packed = optics(comparison=("roundtrip", OUT / "baseline.bin"))
        assert all(np.array_equal(reference[k], packed[k]) for k in reference)
        asset = APP.parent / "iosApp/iosApp/Models/MputtoSphere.bin"
        replay(asset)
        optics(comparison=("mputto", asset))
        optics(compact=True, comparison=("mputto-compact", asset))
        if "SPHERE_REFERENCE" in os.environ:
            optics(comparison=("full", Path(os.environ["SPHERE_REFERENCE"])))
    finally:
        egl.eglMakeCurrent(display, None, None, None)
        egl.eglTerminate(display)
