"""Cross-check StreetLight.h against the virtual-camera construction for flat glass."""
import ctypes as c
from pathlib import Path
import sys
import tempfile

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "androidApp/Tests"))
import replay
from replay import egl, gl, loc


def shader():
    # A black receiver isolates specular light. The probe texture encodes the
    # source normal as RGB, so a wrong longitude, latitude or turn is visible.
    vertex = """#version 300 es
    void main() {
        vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
        gl_Position = vec4(2. * p - 1., 0., 1.);
    }"""
    fragment = """#version 300 es
    precision highp float;
    precision highp sampler2D;
    uniform vec4 data[17], eye, info;
    uniform vec3 foot;
    uniform sampler2D art;
    out vec4 result;
    """ + (ROOT / 'shaders/StreetLight.h').read_text() + """
    void main() {
        result = vec4(streetShow(vec3(0), vec3(0), foot, eye, data, art, info, vec2(0)), 1.);
    }"""
    with tempfile.TemporaryDirectory() as folder:
        old = replay.OUT
        try:
            replay.OUT = Path(folder)
            (replay.OUT / "mirror.vert").write_text(vertex)
            (replay.OUT / "mirror.frag").write_text(fragment)
            return replay.program("mirror")
        finally:
            replay.OUT = old


def check():
    program = shader()
    gl.glUseProgram(program)
    v, u = np.mgrid[:64, :128]
    a = 2*np.pi*((u+.5)/128-.5)
    y = (v+.5)*1.36/64-.36
    r = np.sqrt(1-y*y)
    texels = np.stack((r*np.sin(a), y, r*np.cos(a), np.ones_like(y)), axis=-1)
    tex = c.c_uint()
    gl.glGenTextures(1, c.byref(tex))
    gl.glBindTexture(0xDE1, tex)
    gl.glTexImage2D(0xDE1, 0, 0x8058, 128, 64, 0, 0x1908, 0x1401,
                    np.rint(127.5*(texels+1)).astype(np.uint8).tobytes())
    gl.glTexParameteri(0xDE1, 0x2801, 0x2703)
    gl.glTexParameteri(0xDE1, 0x2803, 0x812F)
    gl.glGenerateMipmap(0xDE1)
    gl.glViewport(0, 0, 1, 1)
    data = np.zeros(68, '<f4')
    data[:10] = [1, 1, 1, 4, 1.5, 0, 1.5, 6, -.418605, 2]

    def render(eye, point, turn):
        z = (eye[1]-point[1])/(eye[1]+.41860465)
        x, _, y = point + (z-1)*eye
        gl.glUniform3fv(loc(program, 'foot'), 1, np.array([x, y, z], '<f4').tobytes())
        gl.glUniform4fv(loc(program, 'eye'), 1, np.array([*eye, 1], '<f4').tobytes())
        gl.glUniform4fv(loc(program, 'info'), 1, np.array([1, np.cos(turn), np.sin(turn), 1], '<f4').tobytes())
        gl.glUniform4fv(loc(program, 'data[0]'), 17, data.tobytes())
        gl.glDrawArrays(4, 0, 3)
        rgba = c.create_string_buffer(4)
        gl.glReadPixels(0, 0, 1, 1, 0x1908, 0x1401, rgba)
        assert gl.glGetError() == 0
        return np.frombuffer(rgba.raw, np.uint8)[:3]

    errors = []
    for eye in (np.array([0., 0., 6.25]), np.array([.4, .2, 5.2])):
        # Reflect the observer across x=1.5, then draw straight lines from
        # known LED locations to that virtual observer. No sphere ray solve.
        virtual = eye.copy()
        virtual[0] = 3-eye[0]
        for azimuth in (.15, .45, .8):
            for height in (-.18, 0., .45):
                r = np.sqrt(1-height**2)
                led = np.array([r*np.sin(azimuth), height, r*np.cos(azimuth)])
                p = led + (virtual-led)*(1.5-led[0])/(virtual[0]-led[0])
                cosine = (p[0]-eye[0])/np.linalg.norm(p-eye)
                gain = 2.8*(.055+.945*(1-cosine)**5)
                for turn in (0., np.pi/2, azimuth+np.pi):
                    local = np.array([r*np.sin(azimuth-turn), height, r*np.cos(azimuth-turn)])
                    expected = 127.5 * (1+local) * gain
                    actual = render(eye, p, turn)
                    errors.append(max(abs(actual-expected)))
    assert max(errors) < 2.0, max(errors)

    # A small blocker on the LED path misses the line from eye to pane.
    eye, p = np.array([0., 0., 6.25]), np.array([1.5, 0., 3.125])
    assert render(eye, p, 0).any()
    data[1] = 2
    data[12:18] = [.95, 1.8, .95, 2.15, -.4, .5]
    assert not render(eye, p, 0).any()
    print(f"{len(errors)} glass rays, maximum RGB error {max(errors):.2f} codes. Blocked ray passed.")


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run without -O so validation is enabled")
    display = replay.context()
    try:
        check()
    finally:
        egl.eglMakeCurrent(display, None, None, None)
        egl.eglTerminate(display)
