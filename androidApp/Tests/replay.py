"""Run after :androidApp:testDebugUnitTest. Uses the SDK's macOS SwiftShader libraries only."""
import ctypes as c
import json
import math
import os
from pathlib import Path
import struct
import zlib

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


def png(path, rgba):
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
    gl.glUniform1f(gl.glGetUniformLocation(sphere, b"visibility"), c.c_float(1))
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


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run without -O so validation is enabled")
    display = context()
    try:
        replay()
    finally:
        egl.eglMakeCurrent(display, None, None, None)
        egl.eglTerminate(display)
