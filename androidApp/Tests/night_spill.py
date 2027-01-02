"""Probe the exported Android shaders in isolation. See docs/NIGHT_SPILL_STUDY.md."""
import ctypes as c

import numpy as np

from replay import H, W, OUT, Target, context, egl, floats, gl, loc, mesh, program, surface


def predict_blue(wall_gain, strength, confirmed=False):
    """Scalar CPU control for a neutral ramp, with an optional dark-material experiment."""
    v = np.arange(256) / 255
    linear = np.where(v <= .04045, v/12.92, ((v + .055)/1.055)**2.4)

    def smooth(a, b):
        x = np.clip((v - a)/(b - a), 0, 1)
        return x*x*(3 - 2*x)

    gate = smooth(6/255, 22/255) if confirmed else smooth(.026, .11)
    proxy = np.maximum(linear, .006) if confirmed else linear
    bounce = 8 * .76 * 1.18 * wall_gain * strength * gate * (1 - smooth(.38, .77)) * proxy
    rgb = linear + (1 - linear) * bounce / (1 + bounce)
    output = np.where(rgb <= .0031308, 12.92*rgb, 1.055*rgb**(1/2.4) - .055)
    return np.rint(255 * (output - v)).astype(int)


def wall_ramp():
    """Every sample is the center of the same façade, at a different camera gray."""
    shader = program("composite")
    gl.glUseProgram(shader)
    ramp = np.repeat(np.arange(256, dtype=np.uint8)[:, None], 4, axis=1)
    ramp[:, 3] = 255
    camera = Target(256, 1)
    gl.glTexSubImage2D(0xDE1, 0, 0, 0, 256, 1, 0x1908, 0x1401, ramp.tobytes())
    empty = Target(256, 1)
    gl.glClearColor(*map(c.c_float, (0, 0, 0, 0)))
    gl.glClear(0x4000)
    gl.glBindFramebuffer(0x8D40, 0)
    camera.sample(0)
    empty.sample(1)
    gl.glUniform1i(loc(shader, "building"), 1)

    def uniform(name, values):
        gl.glUniform4fv(loc(shader, name), 1, np.array(values, "<f4").tobytes())

    # Constant homogeneous (0,0,1). Other uniforms default to zero (no bloom or mask).
    gl.glUniformMatrix3fv(loc(shader, "wall"), 1, 0, np.diag([0, 0, 1]).astype("<f4").tobytes())
    wall = floats("wall")[9:]
    uniform("wallResponse", wall)
    uniform("optics", [0, 1, 0, 1])
    palette = floats("show-0.7")[12:15]
    pixels = c.create_string_buffer(256 * 4)
    codes = [0, 6, 8, 12, 16, 24, 32, 48, 96, 160, 197, 255]
    print("Camera gray", codes)
    for strength in (0, 0.25, 0.65, 1):
        uniform("tint", [*(palette * strength), 1 + strength if strength else 0])
        gl.glDrawArrays(4, 0, 3)
        gl.glReadPixels(0, 0, 256, 1, 0x1908, 0x1401, pixels)
        assert gl.glGetError() == 0
        delta = np.frombuffer(pixels.raw, np.uint8).reshape(256, 4).astype(int) - ramp
        print(f"Blue gain at {strength:g}", delta[codes, 2].tolist())
        assert np.max(abs(predict_blue(wall[2], strength) - delta[:, 2])) <= 1
        if strength == .25:
            trial = predict_blue(wall[2], strength, confirmed=True)
            print("CPU dark-material experiment", trial[codes].tolist())
            print("Output range for inputs 10 to 14, baseline and trial:",
                  *(np.ptp(np.arange(10, 15) + gain[10:15]) for gain in (delta[:, 2], trial)))
            assert not trial[:7].any() and not trial[197:].any()
        assert not delta[:7].any() and not delta[197:].any()
        if strength == 0:
            assert not delta.any()
        else:
            assert delta[48, 2] > 0


def side_views():
    """Compare equal-distance views from opposite sides, holding the artwork fixed."""
    shader = program("sphere")
    gl.glUseProgram(shader)
    count = mesh()
    Target(W, H, 0x881A, depth=True)  # linear RGBA16F before bloom or camera response
    gl.glBindTexture(0xDE1, 0)
    gl.glEnable(0x0B44)
    gl.glEnable(0x0B71)
    gl.glUniform2f(loc(shader, "texel"), c.c_float(1/W), c.c_float(1/H))
    clip = floats("optical.clip").reshape(4, 4, order="F")
    # Crop above the plinth. Only fully covered samples contribute.
    crop = (W//2 - 200, H//2 - 55, 400, 260)
    pixels = c.create_string_buffer(4 * 4 * crop[2] * crop[3])

    def mean_rgb(sign, distance):
        rotation = np.array([[0, 0, -sign, 0], [0, 1, 0, 0],
                             [sign, 0, 0, 0], [0, 0, 0, 1]], "<f4")
        gl.glUniformMatrix4fv(loc(shader, "clip"), 1, 0, (clip @ rotation).tobytes(order="F"))
        viewer = np.array([sign * distance, 0, 0, 1], "<f4")
        gl.glUniform4fv(loc(shader, "viewer"), 1, viewer.tobytes())
        gl.glClear(0x4100)
        gl.glDrawElements(4, count, 0x1403, None)
        gl.glReadPixels(*crop, 0x1908, 0x1406, pixels)
        assert gl.glGetError() == 0
        rgba = np.frombuffer(pixels.raw, "<f4").reshape(-1, 4)
        rgb = rgba[rgba[:, 3] == 1, :3]
        assert len(rgb) > 50000 and np.isfinite(rgb).all()
        return rgb.mean(axis=0, dtype=np.float64)

    gaps = []
    for effect in (OUT / "artwork").read_text().splitlines():
        for time in (1.0, 4.0):
            data = surface(shader, f"art-{effect}-{time}")
            left, right = (mean_rgb(sign, data[2]) for sign in (-1, 1))
            gap = np.abs(left - right).max()
            print(f"Effect {effect:>2} at {time:g}s, -X {left.round(4)}, +X {right.round(4)}, gap {gap:.4f}")
            gaps.append(gap)
    print(f"{len(gaps)} pairs, median gap {np.median(gaps):.4f}, peak {max(gaps):.4f}")


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run without -O so validation is enabled")
    display = context()
    try:
        wall_ramp()
        side_views()
    finally:
        egl.eglMakeCurrent(display, None, None, None)
        egl.eglTerminate(display)
