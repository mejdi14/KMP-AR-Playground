"""Read local Skyline captures. Requires NumPy and Pillow. No network or app access."""
import argparse
import csv
import json
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw


def records(path):
    with path.open("rb") as stream:
        while line := stream.readline():
            record = json.loads(line)
            size = record.get("bytes", 0)
            if not 0 <= size <= 32 * 1024**2:
                raise ValueError("Invalid sample size")
            data = stream.read(size)
            if len(data) != size:
                raise ValueError("Incomplete recording")
            planes = {}
            for plane in record.get("planes", []):
                name, fmt = plane["name"], plane["format"]
                channels = {"rg8": 2, "rgba8": 4}.get(fmt, 1)
                dtype = np.dtype({"f32": "<f4", "f16": "<f2"}.get(fmt, "u1"))
                shape = (plane["height"], plane["width"], channels)
                arr = np.ndarray(shape, dtype, data, offset=plane["offset"],
                                 strides=(plane["stride"], channels * dtype.itemsize, dtype.itemsize))
                planes[name] = arr if channels > 1 else arr[..., 0]
            yield record, planes


def render(frame, planes, folder):
    """Align the sensor grids with the same display crop as the camera. Only visibility is already cropped."""
    if "displayToImage" not in frame or "viewport" not in frame:
        return
    width, height = frame["viewport"]
    scale = 520 / max(width, height)
    w, h = round(width * scale), round(height * scale)
    v, u = np.mgrid[:h, :w]
    display = np.array([(u + .5) / w, (v + .5) / h, np.ones_like(u)]).reshape(3, -1)
    sensor = np.einsum("ji,jk->ik", np.reshape(frame["displayToImage"], (3, 3)), display)

    def aligned(name, uv=sensor):
        a = planes[name]
        y = np.clip((uv[1] * a.shape[0]).astype(int), 0, a.shape[0] - 1)
        x = np.clip((uv[0] * a.shape[1]).astype(int), 0, a.shape[1] - 1)
        return a[y, x].reshape((h, w) + a.shape[2:])

    tiles = {}
    if "y" in planes and "cbcr" in planes:
        cr = aligned("cbcr").astype(float) - 128
        rgb = aligned("y")[..., None] + cr @ np.array([[0, -.344136, 1.772], [1.402, -.714136, 0]])
        tiles["camera"] = np.clip(rgb, 0, 255).astype("u1")
    for key in ("depth", "smooth"):
        if key in planes:
            z = aligned(key)
            tiles[key + " (white = near)"] = np.where(np.isfinite(z) & (z > 0),
                                                      255 * np.clip(1 - z / 5, 0, 1), 0)
    for key in ("confidence", "smoothConfidence", "people", "matte"):
        if key in planes:
            a = aligned(key)
            tiles[key] = a * 127 if "confidence" in key.lower() else a * 255 if a.dtype.kind == "f" else a
    if "reference" in planes and "toReference" in frame:
        prior = np.einsum("ji,jk->ik", np.reshape(frame["toReference"], (3, 3)), sensor)
        valid = (prior[2] > 0) & (prior[:2] >= 0).all(0) & (prior[:2] < prior[2]).all(0)
        ref = aligned("reference", prior / np.maximum(prior[2], 1e-8))
        tiles["valid reference luma"] = np.where(valid.reshape(h, w) & (ref[..., 3] > 242), ref[..., 0], 0)
    if "stages" in planes:
        stages = aligned("stages")
        for idx, label in enumerate(("sensor", "image change", "spatial", "hold")):
            tiles[label] = stages[..., idx]
    for key in ("evidence", "resolved"):
        if key in planes:
            tiles[key] = aligned(key)[..., 3]
    if "camera" in tiles:
        # Project the bounding sphere even when tracking or a mask suppresses all shell pixels.
        # This is an analysis guide only. The actual mesh has a cut base and plinth.
        preview = tiles["camera"].copy()
        if "visibility" in planes:
            blocked = 255 - aligned("visibility", display)
            tiles["final blocked incl. roof"] = blocked
            alpha = .58 * blocked[..., None] / 255
            preview = preview * (1 - alpha) + alpha * [255, 0, 0]
        if all(frame.get(k) for k in ("sphere", "view", "projection")):
            sphere = frame["sphere"]
            center = np.reshape(frame["view"], (4, 4)).T @ [*sphere[:3], 1]
            projection = np.reshape(frame["projection"], (4, 4)).T
            clip = np.vstack([2 * display[0] - 1, 1 - 2 * display[1], np.ones((2, w * h))])
            if abs(np.linalg.det(projection)) > 1e-10:
                rays = np.einsum("ij,jk->ik", np.linalg.inv(projection)[:3], clip)
                rays /= np.linalg.norm(rays, axis=0)
                dot = np.einsum("i,ij->j", center[:3], rays)
                inside = ((dot > 0) & (dot**2 > np.sum(center[:3]**2) - sphere[3]**2)).reshape(h, w)
                if inside.any():
                    rim = np.zeros_like(inside)
                    rim[1:] |= inside[1:] != inside[:-1]
                    rim[:, 1:] |= inside[:, 1:] != inside[:, :-1]
                    preview[rim] = [0, 255, 255]
                    if "visibility" in planes:
                        frame["proxyBlockedPct"] = round(100 * blocked[inside].mean() / 255, 2)
        tiles["red blocked / cyan bounds"] = preview
    if "visibility" in planes and "camera" not in tiles:
        blocked = 255 - aligned("visibility", display)
        tiles["final blocked incl. roof"] = blocked
    if not tiles:
        return
    cols = min(4 if h > w else 3, len(tiles))
    sheet = Image.new("RGB", (cols * w, ((len(tiles) + cols - 1) // cols) * (h + 22)), "#11151d")
    draw = ImageDraw.Draw(sheet)
    for i, (name, data) in enumerate(tiles.items()):
        x, y = i % cols * w, i // cols * (h + 22)
        draw.text((x + 5, y + 4), name, fill="white")
        sheet.paste(Image.fromarray(data.astype("u1")), (x, y + 22))
    sheet.save(folder / f"frame-{frame['id']:04d}.png")


def check_replay(record, planes):
    """Validate actual synthetic Metal output, including channel order and history."""
    assert not record["copyFailures"]
    stages = planes["stages"]
    mid = stages.shape[0] // 2, stages.shape[1] // 2
    if record["id"] == 2:
        assert stages[mid[0], 232, 1] == 255 and stages[mid][1] == 0
        assert planes["visibility"][500, 929] == 0 and planes["visibility"][500, 960] == 255
        assert record["referenceTime"] == 10 and record["exposureOffset"] == 0
    if record["id"] == 3:
        assert abs(planes["depth"][45, 80] - .4) < .001 and planes["confidence"][45, 80] == 1
        assert tuple(stages[mid]) == (255, 0, 255, 0)
    if record["id"] == 4:
        assert tuple(stages[mid][:3]) == (0, 0, 0) and stages[mid][3] > 200
        assert planes["resolved"][mid][3] == stages[mid][3]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--check-replay", action="store_true")
    args = parser.parse_args()
    folder = args.out or args.capture.with_suffix(".review")
    folder.mkdir(exist_ok=True, parents=True)
    frames, presented = {}, {}
    end = None
    with (folder / "events.jsonl").open("w") as log:
        for record, planes in records(args.capture):
            print(json.dumps(record), file=log)
            event = record["event"]
            if event == "frame":
                frames[record["id"]] = record
                if planes:
                    if args.check_replay:
                        check_replay(record, planes)
                    render(record, planes, folder)
            elif event == "present":
                presented[record["id"]] = record["time"]
            elif event == "end":
                end = record
    if not end:
        raise ValueError("Missing completion record")
    if args.check_replay:
        assert len(frames) == end["samples"] == 4
    columns = ("id cameraTime fresh mode source bound tracking health visibility sphereSubmitted "
               "automaticMask proxyBlockedPct quality fps gpuMs presentTime cameraToPresentMs referenceAgeMs "
               "refresh exposureOffset cameraEV sampled bytes backpressure omitted invalidFields rejectedInputs copyFailures").split()
    with (folder / "timeline.csv").open("w", newline="") as output:
        writer = csv.DictWriter(output, columns, extrasaction="ignore")
        writer.writeheader()
        for key, row in sorted(frames.items()):
            row["gpuMs"] = round(1000 * (row["gpuEnd"] - row["gpuStart"]), 3)
            if presented.get(key, 0) > 0:
                row["presentTime"] = presented[key]
                row["cameraToPresentMs"] = round(1000 * (presented[key] - row["cameraTime"]), 3)
            if "referenceTime" in row:
                row["referenceAgeMs"] = round(1000 * (row["cameraTime"] - row["referenceTime"]), 3)
            writer.writerow(row)
    print(f"{len(frames)} submissions, {end['samples']} samples, {end['backpressureSkips']} busy samples. {folder}")


if __name__ == "__main__":
    main()
