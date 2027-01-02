"""Compare the production GLES gaze filter with a 17-sample exposure in raw display RGB."""
import ctypes as c
import math

import numpy as np

from replay import H, W, context, egl, gl, loc, matrix, mesh, program, surface


def check_shutter():
    shader = program("sphere")
    gl.glUseProgram(shader)
    count = mesh()
    gl.glEnable(0x0B44)  # cull back faces
    gl.glEnable(0x0B71)  # depth test
    gl.glViewport(0, 0, W, H)
    gl.glUniform1i(loc(shader, "raw"), 1)
    gl.glUniformMatrix4fv(loc(shader, "clip"), 1, 0, matrix("optical.clip"))
    crop = (750, H - 700, 420, 380)
    pixels = c.create_string_buffer(crop[2] * crop[3] * 4)

    def render(face, motion):
        gl.glClear(0x4100)
        gl.glUniformMatrix3fv(loc(shader, "face"), 1, 0, face.astype("<f4").tobytes(order="F"))
        gl.glUniform4fv(loc(shader, "motion"), 1, motion.tobytes())
        gl.glDrawElements(4, count, 0x1403, None)
        gl.glReadPixels(*crop, 0x1908, 0x1401, pixels)
        assert gl.glGetError() == 0
        return np.frombuffer(pixels.raw, np.uint8).reshape(-1, 4)

    for time in (1.26, 4.77, 11.9, 18.1):
        data = surface(shader, time)
        face = data[32:].reshape(3, 3, order="F")
        motion = data[20:24]
        speed = float(motion[3])
        assert abs(speed) > 0.5, (time, speed)
        filtered = render(face, motion)
        motion[3] = 0
        # Isolate yaw. Keep the blink, pitch, roll, lighting and camera fixed.
        # The middle sample represents a renderer with zero exposure time.
        samples = []
        for i in range(-8, 9):
            angle = speed * i / (17 * 90)
            co, si = math.cos(angle), math.sin(angle)
            inverse_yaw = np.array([[co, 0, -si], [0, 1, 0], [si, 0, co]])
            samples.append(render(face @ inverse_yaw, motion))
        sharp = samples[8]
        assert np.array_equal(filtered[:, 3], sharp[:, 3]), "The building silhouette moved"
        assert np.array_equal(sharp, render(face, motion)), "An earlier frame left a trail"
        # Score edges swept through at least 16 RGB codes in one exposure.
        reference = np.mean(samples, axis=0)
        moving = np.ptp(samples, axis=0).max(axis=1) >= 16
        assert moving.sum() > 200, (time, moving.sum())

        def error(frame):
            return np.abs(frame[moving, :3] - reference[moving, :3]).mean()

        baseline, actual = error(sharp), error(filtered)
        print(f"{time:g} s at {speed:+.2f} rad/s, {moving.sum()} moving pixels, "
              f"mean RGB error {baseline:.2f} → {actual:.2f}")
        assert actual < 0.8 * baseline, time


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run without -O so validation is enabled")
    display = context()
    try:
        check_shutter()
    finally:
        egl.eglMakeCurrent(display, None, None, None)
        egl.eglTerminate(display)
