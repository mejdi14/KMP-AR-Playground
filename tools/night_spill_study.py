"""Numerical reference for docs/NIGHT_SPILL_STUDY.md. Requires only NumPy."""
from pathlib import Path

import numpy as np

# Procedural SphereProfile and the widest ring in SphereMesh. Lengths in radii.
HEIGHT = 2 * 366 / 516 - 1
CUT = -0.36
BASE_RADIUS = np.sqrt(1 - CUT**2) + 0.054


def ground_transfer(ranges, resolution):
    """Outgoing radiance at a white Lambertian floor / uniform shell radiance.

    Midpoint quadrature over equal-area cells in (normal.y, longitude). Mirror
    symmetry halves the longitude range. Model the dark base as a solid cylinder.
    """
    u = (np.arange(resolution) + 0.5) / resolution
    ny = CUT + (1 - CUT) * u[:, None]
    y = HEIGHT + ny
    radius = np.sqrt(1 - ny**2)
    x = radius * np.cos(np.pi * u)
    z2 = (radius * np.sin(np.pi * u))**2
    top = (HEIGHT + CUT) / y

    def integral(r):
        # Receiver (r,0,0), source (x,y,z). Reject back faces and any segment
        # passing inside the cylinder between the floor and its top plane.
        horizontal2 = (r - x)**2 + z2
        distance2 = horizontal2 + y**2
        along = np.clip(r * (r - x) / horizontal2, 0, top)
        clear = (r + along * (x - r))**2 + along**2 * z2 >= BASE_RADIUS**2
        facing = np.maximum(0, r*x - HEIGHT*ny - 1)
        # Each cosine contributes one inverse distance. Area / pi = 2*(1-cut).
        return 2 * (1 - CUT) * np.mean(clear * facing * y / distance2**2)

    return np.array([integral(r) for r in ranges])


def compare_lookup():
    anchors = np.array([1, 1.05, 1.1, 1.25, 1.5, 2, 3, 4, 6, 8])
    fine = ground_transfer(anchors, 1024)
    coarse = ground_transfer(anchors, 512)
    print(f"Peak 512 vs 1024 absolute difference on anchors: {max(abs(coarse-fine)):.6f}")
    print("r/R    outgoing/shell   relative to 1.5 R")
    for r, value in zip(anchors, fine):
        print(f"{r:4.2f}      {value:8.6f}      {value/fine[4]:8.4f}")
    # A reciprocal-radius texture spends more samples near the base.
    u = (np.arange(512) + 0.5) / 512
    ranges = 1 / (1 - u * 7 / 8)
    reference = ground_transfer(ranges, 768)
    for count in (16, 32, 64):
        knots = np.linspace(0, 1, count)
        values = ground_transfer(1 / (1 - knots * 7 / 8), 512)
        estimate = np.interp(u, knots, values.astype(np.float16).astype(float))
        if count == 64:
            # Match the rounded table compiled into both the Metal and GLES composites.
            source = (Path(__file__).resolve().parents[1] / "shaders/StreetLight.h").read_text()
            table = source.split("float[64](", 1)[1].split("#endif", 1)[1].split("#ifdef", 1)[0]
            numbers = "".join(line.partition("//")[0] for line in table.splitlines())
            packed = np.fromstring(numbers, sep=",")
            np.testing.assert_allclose(packed, values.astype(np.float16), atol=5.1e-7, rtol=0)
        error = abs(estimate - reference)
        print(f"{count:2d} half floats, mean absolute {error.mean():.6f}, "
              f"max absolute {max(error):.6f}, max relative {max(error/reference):.2%}")
        assert np.isfinite(estimate).all() and (estimate >= 0).all()
    assert max(error) < 0.003 and max(abs(coarse-fine)) < 0.001


def reflection():
    """Front equator marker on a level mirror, with a fixed viewing direction."""
    for distance, radius, height in ((500, 80, 30), (50, 8, 10), (5, 0.8, 1.5)):
        panel = np.array([0, HEIGHT * radius, radius])
        mirror = panel * [1, -1, 1]
        eye = np.array([0.3, height, distance])
        hit = eye + (mirror - eye) * height / (height + panel[1])
        # Check the two physical directions against the mirror construction.
        incoming, outgoing = hit - panel, eye - hit
        np.testing.assert_allclose(incoming / np.linalg.norm(incoming) * [1, -1, 1],
                                   outgoing / np.linalg.norm(outgoing), atol=1e-12)
        assert abs(hit[1]) < 1e-10 and radius < hit[2] < distance
        pixels = 1200 * hit[0] / (distance - hit[2])
        # Angular difference from a patch aimed at the ground under the center,
        # measured at the original viewpoint, before the sideways step.
        pitch = np.arctan2(height + panel[1], distance - radius)
        delta = np.degrees(pitch - np.arctan2(height, distance))
        print(f"D={distance:g} m, R={radius:g} m, H={height:g} m, "
              f"hit x={hit[0]:.4f} m, z={hit[2]:.3f} m, offset={pixels:.3f} px, "
              f"initial pitch gap={delta:.2f} degrees")


if __name__ == "__main__":
    if not __debug__:
        raise RuntimeError("Run without -O so validation is enabled")
    compare_lookup()
    reflection()
