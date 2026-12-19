"""Run after :androidApp:testDebugUnitTest. Uses NumPy and the SDK’s macOS SwiftShader libraries."""
import ctypes as c
import json
import math
import os
from pathlib import Path
import struct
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


def mesh():
    obj = c.c_uint()
    gl.glGenVertexArrays(1, c.byref(obj))
    gl.glBindVertexArray(obj)
    for name, target in (("points", 0x8892), ("indices", 0x8893)):
        data = (OUT / name).read_bytes()
        gl.glGenBuffers(1, c.byref(obj))
        gl.glBindBuffer(target, obj)
        gl.glBufferData(target, c.c_ssize_t(len(data)), data, 0x88E4)
    gl.glVertexAttribPointer(0, 4, 0x1406, 0, 0, None)
    gl.glEnableVertexAttribArray(0)
    return len(data) // 2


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
    for flare, drop in ((.054, .006), (.054, .020), (.039, .081), (.020, .095)):
        ring = radius * (math.sqrt(1 - .46 ** 2) + flare)
        for i in range(720):
            a = math.pi * i / 360
            u, h, d = transform(m[12] + ring * math.sin(a), m[13] - radius * (.46 + drop), m[14] + ring * math.cos(a))
            left, right = min(left, cx - fx * u/d), max(right, cx - fx * u/d)
            bottom = max(bottom, cy + fy * h/d)
    return left, top, right, bottom


def png(path, rgba, W=W, H=H):
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))

    header = struct.pack(">IIBBBBB", W, H, 8, 6, 0, 0, 0)
    rows = b"".join(b"\0" + rgba[i:i + 4*W] for i in range((H-1)*W*4, -1, -4*W))
    path.write_bytes(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))


def replay():
    program("camera")  # Link the external image shader. No physical camera in this replay.
    sphere = program("sphere")
    gl.glUseProgram(sphere)
    count = mesh()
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
            png(OUT / "lock.png", data)
        if name == "return":
            assert initial == data
        alpha = data[3::4]
        assert alpha.count(255) > 0 and alpha.count(255) + alpha.count(0) == len(alpha)
        rows = [alpha[i:i+W] for i in range(0, len(alpha), W) if 255 in alpha[i:i+W]]
        bounds = (min(r.index(255) for r in rows), H - 1 - alpha.rindex(255) // W,
                  1 + max(r.rindex(255) for r in rows), H - alpha.index(255) // W)
        error = max(abs(a - b) for a, b in zip(bounds, expected_bounds(name)))
        assert error <= 1, (name, bounds, error)
        peak = max(peak, error)
    center = float((OUT / "center-error").read_text())
    print(f"{len(REPLAY['frames'])} poses passed. Peak center {center:.5f} px, silhouette {peak:.5f} px.")


def floats(name):
    return np.fromfile(OUT / name, dtype="<f4")


def loc(shader, name):
    return gl.glGetUniformLocation(shader, name.encode())


def surface(shader, time):
    data = floats(f"show-{time}")
    for i, key in enumerate(("viewer", "material", "eyes", "palette", "layers", "motion")):
        gl.glUniform4fv(loc(shader, key), 1, data[4*i:4*i+4].tobytes())
    gl.glUniform4fv(loc(shader, "seeds[0]"), 96, floats("seeds").tobytes())
    gl.glUniformMatrix3fv(loc(shader, "face"), 1, 0, data[32:].tobytes())
    return data


class Target:
    def __init__(self, width=W, height=H, fmt=0x8058, depth=False, samples=False):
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
            gl.glTexStorage2D(0xDE1, 1, fmt, width, height)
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


def optics(compact=False):
    sphere, roof, reduce, composite = map(program, ("sphere", "roof", "reduce", "composite"))
    count = mesh()
    camera = Target()
    original = synthetic_camera()
    gl.glTexSubImage2D(0xDE1, 0, 0, 0, W, H, 0x1908, 0x1401, np.pad(
        original[::-1], ((0, 0), (0, 0), (0, 1)), constant_values=255).tobytes())
    mask, samples = Target(fmt=0x8229), Target(fmt=0x8229, samples=True)
    fmt = 0x8058 if compact else 0x881A
    w, h = (W*2//3, H*2//3) if compact else (W, H)
    shell = Target(w, h, fmt, depth=True)
    levels = [Target(w//scale, h//scale, fmt) for scale in ((4, 8, 16) if compact else (4, 8, 16, 32))]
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

    def draw(time, edge=None, bloom=True, scan=None):
        if edge:
            samples.bind()
            gl.glClearColor(*map(c.c_float, (1, 1, 1, 1)))
            gl.glClear(0x4000)
            gl.glUseProgram(roof)
            gl.glUniform4fv(loc(roof, "corners[0]"), 2, floats(f"roof-{edge}").tobytes())
            gl.glUniformMatrix4fv(loc(roof, "clip"), 1, 0, matrix("roof.clip"))
            gl.glDrawArrays(4, 0, 3)
            gl.glBindFramebuffer(0x8CA9, mask.fbo)
            gl.glBlitFramebuffer(0, 0, W, H, 0, 0, W, H, 0x4000, 0x2600)
        shell.bind()
        gl.glClearColor(*map(c.c_float, (0, 0, 0, 0)))
        gl.glClear(0x4100)
        gl.glEnable(0x0B44)
        gl.glEnable(0x0B71)
        gl.glUseProgram(sphere)
        data = surface(sphere, time)
        gl.glUniformMatrix4fv(loc(sphere, "clip"), 1, 0, matrix("scan.clip" if scan else "optical.clip"))
        gl.glUniform2f(loc(sphere, "texel"), c.c_float(1/w), c.c_float(1/h))
        gl.glUniform1i(loc(sphere, "hasRoof"), bool(edge))
        mask.sample(0)
        gl.glDrawElements(4, count, 0x1403, None)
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
        for unit, target in enumerate((camera, shell, levels[1], levels[-1], mask)):
            target.sample(unit)
        if not bloom:
            data[24] = 0
        if compact:
            data[27] = -1
        payload = floats(scan) if scan else np.zeros(60, dtype="<f4")
        gl.glUniform4fv(loc(composite, "scan[0]"), 15, payload.tobytes())
        gl.glUniform4fv(loc(composite, "optics"), 1, data[24:28].tobytes())
        gl.glUniform4fv(loc(composite, "tint"), 1, data[28:32].tobytes())
        gl.glUniform1i(loc(composite, "hasRoof"), bool(edge))
        gl.glDrawArrays(4, 0, 3)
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

    upload(np.repeat(city[:, :, None].astype(np.uint8), 3, axis=2))
    for name in ("scan-wave", "scan-sites", "scan-grow", "scan-reveal"):
        pixels = draw("picked", scan=name)
        assert np.all(pixels[:100] == 5)
        assert np.max(pixels[:, :, 1]) > 200
        if name == "scan-sites":
            data = floats(name)
            for i in (8, 12, 16):
                cx, top = int(data[i]), int(data[i+1] - data[i+2])
                assert pixels[top-2:top+3, cx, 2].max() > 155
        if name == "scan-grow":
            assert np.max(pixels[:, :, 1].astype(int) - pixels[:, :, 0]) > 60
        ref = APP.parent / "build/skyline-replay" / ("optical." + name + ".bgra")
        if ref.exists():
            metal = np.fromfile(ref, dtype=np.uint8).reshape(H, W, 4)[:, :, 2::-1]
            error = abs(metal.astype(int) - pixels).mean()
            print(name, "mean absolute RGB error", round(error, 3))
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
    assert 60 < boundary[600, 960, 2] < 225
    # A constant exposure under the plinth isolates the world-space shadow.
    apply_patch("road", "driveway")
    camera.sample(0)
    gray = np.full((H, W, 4), 48, dtype=np.uint8)
    gray[:, :, 3] = 255
    gl.glTexSubImage2D(0xDE1, 0, 0, 0, W, H, 0x1908, 0x1401, gray.tobytes())
    shadow = draw(0.0, bloom=False)
    assert shadow[667, 960, 2] < 42 and shadow[690, 960, 2] == 48
    pool = draw(0.7, bloom=False)
    assert int(pool[690, 960, 2]) > int(pool[667, 960, 2]) + 25
    assert np.all(draw(0.7, 600.5)[601:] == 48)
    apply_patch("road", "road")
    camera.sample(0)
    gl.glTexSubImage2D(0xDE1, 0, 0, 0, W, H, 0x1908, 0x1401, np.pad(
        original[::-1], ((0, 0), (0, 0), (0, 1)), constant_values=255).tobytes())
    tier = "Compact RGBA8" if compact else "High RGBA16F"
    print(f"{tier} passed independent bloom, fractional roof and hidden energy checks.")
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
        replay()
        optics()
        optics(compact=True)
    finally:
        egl.eglMakeCurrent(display, None, None, None)
        egl.eglTerminate(display)
