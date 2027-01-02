"""After :androidApp:testDebugUnitTest, replay the automatic street composite on SwiftShader."""
import ctypes as c

import numpy as np

from replay import Target, context, egl, floats, gl, loc, program


def check_street(compact):
    # Quarter resolution, same projection and camera as AndroidMaterialTest.
    w, h, focal = 480, 270, 300
    shader = program("composite")
    gl.glUseProgram(shader)
    gl.glUniform1i(loc(shader, "lowRange"), compact)
    gl.glUniform1i(loc(shader, "hasRoof"), 1)
    camera = Target(w, h)
    shell = Target(w, h, 0x8058 if compact else 0x881A)
    mask = Target(w, h)
    for i, (name, target) in enumerate((("camera", camera), ("building", shell), ("roof", mask))):
        target.sample(i)
        gl.glUniform1i(loc(shader, name), i)

    def clear(target, rgb, alpha=1):
        target.bind()
        gl.glClearColor(*map(c.c_float, (rgb, rgb, rgb, alpha)))
        gl.glClear(0x4000)

    def uniform(name, values):
        values = np.asarray(values, "<f4")
        gl.glUniform4fv(loc(shader, name), values.size // 4, values.tobytes())

    def matrix(name, values):
        gl.glUniformMatrix3fv(loc(shader, name), 1, 0, np.asarray(values, "<f4").tobytes())

    geometry = floats("street-light")
    eye = floats("street-eye")
    tint = floats("street-tint")
    footprint = floats("street-footprint")
    matrix("footprint", footprint)
    clear(camera, 48/255)
    clear(shell, 0, 0)
    clear(mask, 1)
    pixels = c.create_string_buffer(w * h * 4)

    def draw(data=geometry, night=eye[3], visibility=1, power=1, manual=False, reveal=None, color=tint):
        uniform("street[0]", data)
        uniform("streetEye", [*eye[:3], night])
        uniform("tint", [*(color[:3] * power), 1.65 if manual else 0])
        uniform("optics", [0, visibility, 0, 1])
        uniform("scan[0]", [w, h, 0, reveal, 0, 0, 0, 1] if reveal is not None else np.zeros(8))
        gl.glBindFramebuffer(0x8D40, 0)
        gl.glViewport(0, 0, w, h)
        gl.glDrawArrays(4, 0, 3)
        gl.glReadPixels(0, 0, w, h, 0x1908, 0x1401, pixels)
        assert gl.glGetError() == 0
        return np.frombuffer(pixels.raw, np.uint8).reshape(h, w, 4)[:, :, :3].astype(int)

    def point(x, y, z):
        # Bottom-left pixel coordinates. The viewer faces -Z from 6.25 radii away.
        scale = focal / (eye[2] - z)
        return int(h / 2 + scale * y), int(w / 2 + scale * x)

    base = draw(night=0)
    assert (base == 48).all()
    for off in (draw(power=0), draw(visibility=0), draw(reveal=0), draw(np.zeros(68))):
        assert np.array_equal(off, base)
    matrix("footprint", np.zeros(9))
    assert np.array_equal(draw(), base)
    matrix("footprint", footprint)

    ground = geometry.copy()
    ground[1:3] = 0
    floor = draw(ground)
    assert np.array_equal(floor[h//2:], base[h//2:])  # sky
    radii = [0, 1.1, 1.5, 2, 3]
    samples = [point(0, -.41860465, r) for r in radii]
    gain = [floor[p][2] - 48 for p in samples]
    assert gain[0] == 0 and gain[1] > gain[2] > gain[3] > gain[4] > 0, gain
    lit = draw()
    assert np.array_equal(lit[samples[1]], floor[samples[1]])
    assert np.array_equal(draw(reveal=1), lit)
    assert np.array_equal(draw(night=.5), draw(power=.5))
    assert 48 < draw(night=.5)[samples[1]][2] < lit[samples[1]][2]

    walls = geometry.copy()
    walls[0] = 0
    facade = draw(walls)
    # Catch divergent blocker loops dropping scanlines after switching receiver categories.
    for _ in range(5):
        assert np.array_equal(draw(walls), facade)
    center = point(1.4, .35, -1.5)
    assert facade[center][2] > 48 and np.array_equal(facade[center], lit[center])
    for p in (point(2.2, .35, -1.5), point(1.4, 1.1, -1.5), samples[1]):
        assert (facade[p] == 48).all()
    # The wall still hides ground when a manual façade takes over.
    disabled = geometry.copy()
    disabled[2] = 0
    behind = point(0, -.41860465, -2)
    assert floor[behind][2] > 48 and (draw(disabled)[behind] == 48).all()
    # A wall facing away from the source hides the lit wall behind it.
    blocked = walls.copy()
    blocked[1] = 2
    blocked[12:20] = [-2, 1.5, 2, 1.5, -.42, 1, 0, 0]
    assert (draw(blocked)[center] == 48).all()
    # A smaller blocker lies only on the source ray. Shortening it restores the light.
    blocked[12:20] = [.6, -.75, .85, -.75, -.42, .5, 0, 0]
    assert (draw(blocked)[center] == 48).all()
    blocked[17] = .05
    assert np.array_equal(draw(blocked)[center], facade[center])

    # A manual patch straddles both surfaces. Never sum two contributions.
    matrix("wall", np.diag([0, 0, 1]))
    uniform("wallResponse", [0, 0, .6, 0])
    manual = draw(night=0, manual=True)
    assert np.array_equal(draw(manual=True), np.maximum(manual, lit))
    clear(mask, 0)
    assert np.array_equal(draw(), base)
    clear(mask, 128/255)
    masked = draw()
    clear(mask, 1)
    assert np.max(abs(masked - draw(visibility=128/255))) <= 1

    def linear(rgb):
        return ((rgb / 255 + .055) / 1.055)**2.4

    expected = linear(base) + (linear(lit) - linear(base)) * (128/255)
    assert np.max(abs(masked - 255 * (1.055 * expected**(1/2.4) - .055))) <= 1.1
    clear(shell, .2, 1)
    assert np.array_equal(draw(), draw(night=0))
    clear(shell, 0, 0)
    clear(camera, 24/255)
    # OpticalChecks.checkStreet on Metal uses this wall and two 1080p pixel centers.
    # Shift the NDC origin to hit each exact ray on our quarter-size framebuffer.
    matched = np.zeros(68)
    matched[:12] = [1, 1, 1, 0, 1.3, -1.3, 2.4, -1.3, -.418605, 1.4, 0, 0]
    for x, y, expected in [(960, 640, 48), (1230, 500, 33)]:
        dx = ((x + .5) - 4 * (x//4 + .5)) * 2/1920
        dy = (4 * (y//4 + .5) - (y + .5)) * 2/1080
        corrected = footprint.copy()
        corrected[6:] += dx * footprint[:3] + dy * footprint[3:6]
        matrix("footprint", corrected)
        output = draw(data=matched, power=.25/.65)[h - 1 - y//4, x//4, 2]
        assert abs(output - expected) <= 1, (x, y, output, expected)
    matrix("footprint", footprint)
    blue = draw(power=.25/.65)
    amber = draw(power=.25/.65, color=floats("show-43.0")[28:31])
    for p in (center, samples[1]):
        assert blue[p][2] > blue[p][0] and amber[p][0] > amber[p][2]
    assert blue[samples[1]][2] > 35 and blue[center][2] > 27
    for code in (0, 6, 12, 197, 255):
        clear(camera, code/255)
        image = draw()
        if code == 12:
            assert image[center][2] > code and image[samples[1]][2] > code
        else:
            assert (image == code).all()
    print("RGBA8" if compact else "RGBA16F", "ground blue gain", list(map(int, gain)),
          "wall blue gain", int(facade[center][2] - 48), "passed")
    print("Blue at 25% spill from 24 to", int(blue[samples[1]][2]), "on ground and", int(blue[center][2]), "on wall")


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run without -O so validation is enabled")
    display = context()
    try:
        check_street(False)
        check_street(True)
    finally:
        egl.eglMakeCurrent(display, None, None, None)
        egl.eglTerminate(display)
