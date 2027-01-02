"""Replay the Android show map and street composite after :androidApp:testDebugUnitTest."""
import ctypes as c

import numpy as np

from replay import OUT, Target, context, egl, floats, gl, loc, program, surface


def pixels(width, height):
    buffer = c.create_string_buffer(width * height * 4)
    gl.glReadPixels(0, 0, width, height, 0x1908, 0x1401, buffer)
    return np.frombuffer(buffer.raw, np.uint8).reshape(height, width, 4).astype(int)


def clear(target, gray, alpha=1):
    target.bind()
    gl.glClearColor(*map(c.c_float, (gray, gray, gray, alpha)))
    gl.glClear(0x4000)


def check_reflections():
    w, h = 480, 270
    shader = program("show-map")
    composite = program("composite")
    camera, mask, shell = Target(w, h), Target(w, h), Target(w, h)
    clear(camera, 48/255)
    clear(mask, 1)
    clear(shell, 0, 0)

    def art_target(width, height, levels):
        target = Target(width, height, mip_levels=levels)
        gl.glTexParameteri(0xDE1, 0x2801, 0x2703)  # trilinear
        gl.glTexParameteri(0xDE1, 0x2802, 0x2901)  # repeat longitude, clamp height
        return target

    unlit = art_target(2, 2, 2)
    for level, size in enumerate((2, 1)):
        gl.glTexSubImage2D(0xDE1, level, 0, 0, size, size, 0x1908, 0x1401, bytes(size*size*4))
    art = art_target(128, 64, 8)

    def show(time, blackout=False, omit_globe=False):
        art.bind()
        gl.glUseProgram(shader)
        camera.sample(0)
        camera.sample(1)  # placeholder until surface binds the actual globe
        data = surface(shader, time)
        gl.glUniform1i(loc(shader, "globe"), 0 if omit_globe else 1)
        if blackout:
            data[4] = 0
            gl.glUniform4fv(loc(shader, "material"), 1, data[4:8].tobytes())
        gl.glDrawArrays(4, 0, 3)
        gl.glBindFramebuffer(0x8D40, 0)
        art.sample(5)
        gl.glGenerateMipmap(0xDE1)
        art.bind()
        rgba = pixels(*art.size)
        assert (rgba[:, :, 3] == 255).all()
        return rgba[:, :, :3]

    blue = show("character-0.7")
    # Lower rim and crown on the back of the sphere. Linear RGB, soft knee above .75.
    assert np.max(abs(blue[[0, -1], 0] - [[91, 227, 232], [0, 3, 223]])) <= 2
    assert np.array_equal(blue, show("character-0.7", blackout=True))
    assert np.array_equal(blue, show("0.7"))
    assert np.array_equal(blue, show("60.7"))
    # The eyes shift from right to left with the animation, closing during the blink.
    eyes = [np.where(show(t)[:, :, 0] > 150)[1] for t in
            ("character-0.7", "character-1.55", "character-9.5")]
    assert eyes[0].mean() > 64 > eyes[2].mean() and len(eyes[1]) < len(eyes[0]) / 2
    for effect in (OUT / "artwork").read_text().splitlines():
        a = show(f"art-{effect}-1.0")
        b = show(f"art-{effect}-4.0")
        assert np.mean(abs(a - b)) > .2, effect
        if effect in ("13", "14"):
            assert np.mean(abs(b - show(f"art-{effect}-4.0", omit_globe=True))) > 5, effect

    frame = show("28.0")
    for level in range(1, 8):
        gl.glFramebufferTexture2D(0x8D40, 0x8CE0, 0xDE1, art.tex, level)
        mip = pixels(128 >> level, max(1, 64 >> level))
        assert np.max(abs(frame.mean((0, 1)) - mip[:, :, :3].mean((0, 1)))) < 4
    gl.glFramebufferTexture2D(0x8D40, 0x8CE0, 0xDE1, art.tex, 0)
    assert gl.glGetError() == 0

    geometry = floats("street-light")
    marked = floats("marked-light")
    eye = floats("street-eye")
    tint = floats("street-tint")
    gl.glUseProgram(composite)
    for i, name in enumerate(("camera", "building", "tight", "wide", "roof", "showMap")):
        gl.glUniform1i(loc(composite, name), i)
    gl.glUniform1i(loc(composite, "hasRoof"), 1)

    def uniform(name, values):
        data = np.asarray(values, "<f4")
        gl.glUniform4fv(loc(composite, name), data.size // 4, data.tobytes())

    def matrix(name, data):
        gl.glUniformMatrix3fv(loc(composite, name), 1, 0, data.tobytes())

    matrix("footprint", floats("street-footprint"))
    for name in ("wall", "road"):
        patch = floats("marked-" + name)
        matrix(name, patch[:9])
        uniform(name + "Response", patch[9:])

    def draw(finish, data=geometry, manual=False, ready=True, power=.65, night=1, visibility=1,
             color=tint, reveal=None):
        gl.glBindFramebuffer(0x8D40, 0)
        gl.glViewport(0, 0, w, h)
        gl.glUseProgram(composite)
        for i, target in enumerate((camera, shell, shell, shell, mask, art if ready else unlit)):
            target.sample(i)
        street = data.copy()
        street[3] = finish
        uniform("street[0]", street)
        uniform("streetEye", [*eye[:3], night])
        uniform("showInfo", [power, 1, 0, ready])
        uniform("tint", [*(color[:3] * power/.65), 1.65 if manual else 0])
        uniform("optics", [0, visibility, 0, 1])
        uniform("scan[0]", [w, h, 0, reveal, 0, 0, 0, 1] if reveal is not None else np.zeros(8))
        gl.glDrawArrays(4, 0, 3)
        return pixels(w, h)[:, :, :3]

    dry, damp, wet, glass, both = (draw(finish) for finish in (0, 1, 2, 4, 6))
    assert np.array_equal(both, np.maximum(wet, glass))
    assert (wet >= dry).all() and (glass >= dry).all()
    ground, wall = wet - dry, glass - dry
    assert ground.sum() > (damp - dry).sum() > 0
    assert ground.max() > 20 and wall.max() > 10
    assert not ground[h//2:].any() and not wall[:h//2-20].any()
    assert np.array_equal(both[:, :w//4], dry[:, :w//4])
    assert np.array_equal(both[:, -w//4:], dry[:, -w//4:])
    assert np.array_equal(draw(6, color=np.zeros(4)), both)
    assert np.array_equal(draw(6, power=.325), draw(6, night=.5))
    assert np.array_equal(draw(6, reveal=1), both)
    for off in (draw(6, power=0), draw(6, visibility=0), draw(6, night=0), draw(6, reveal=0)):
        assert (off == 48).all()
    fallback = draw(6, ready=False)
    assert np.array_equal(fallback, draw(0, ready=False)) and not np.array_equal(both, fallback)
    show("29.5")
    moved = draw(6)
    assert np.max(abs(draw(0) - dry)) > 5
    for region in (ground, wall):
        assert np.max(abs(moved - both)[region > 0]) > 10
    assert np.array_equal(draw(6, ready=False), fallback)
    assert np.array_equal(frame, show("28.0")) and np.array_equal(draw(6), both)
    clear(mask, 0)
    assert (draw(6) == 48).all()
    clear(mask, 128/255)
    partial = draw(6)
    clear(mask, 1)
    assert np.max(abs(partial - draw(6, visibility=128/255))) <= 1
    clear(shell, .2, 1)
    assert np.array_equal(draw(6), draw(6, night=0))
    clear(shell, 0, 0)
    clear(camera, 1)
    assert (draw(6) == 255).all()

    # On a black camera image only mirror rays contribute. Both patches are
    # manually marked, with no surveyed walls and no automatic coverage.
    clear(camera, 0)
    assert not draw(6, marked).any()
    assert not draw(0, marked, manual=True).any()
    road = draw(2, marked, manual=True)
    pane = draw(4, marked, manual=True)
    assert road.max() > 20 and pane.max() > 10
    assert np.array_equal(draw(6, marked, manual=True), np.maximum(road, pane))
    assert not road[h//2-25:].any() and not pane[:h//2-15].any()
    assert not road[:, :w//2-24].any() and not pane[:, w//2+24:].any()
    assert gl.glGetError() == 0
    print("Show maps, 8 mip levels, automatic and marked reflections passed.",
          "Peak wet and glass gains over dry:", ground.max(), wall.max())


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run without -O so validation is enabled")
    display = context()
    try:
        check_reflections()
    finally:
        egl.eglMakeCurrent(display, None, None, None)
        egl.eglTerminate(display)
