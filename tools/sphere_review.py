"""Lay out unscaled crops from the two synthetic rendering replays (Pillow + NumPy)."""
import os
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "build/skyline-replay"
ANDROID = ROOT / "androidApp/build/skyline-replay"
ASSET = ROOT / "iosApp/iosApp/Models/MputtoSphere.bin"
FONTS = Path("/System/Library/Fonts/Supplemental")
HEAD = ImageFont.truetype(str(FONTS / "Arial Bold.ttf"), 30)
LABEL = ImageFont.truetype(str(FONTS / "Arial.ttf"), 21)


def frame(model, key, backend):
    channels, folder, ext = (3, ANDROID, "rgb") if backend == "GLES" else (4, OUT, "bgra")
    path = folder / f"{model}.{key}.{ext}"
    if model == "mputto" and path.stat().st_mtime < ASSET.stat().st_mtime:
        raise ValueError(f"Stale render {path}. Run the replays again.")
    raw = np.fromfile(path, dtype=np.uint8).reshape(1080, 1920, channels)
    return raw if channels == 3 else raw[:, :, 2::-1]


def sheet(backend):
    columns = ["original", "mputto"]
    rows = [("600-0.7", "600 m    /    Opening    0.7 s", (480, 300, 1440, 700))]
    rows.append(("window", "600 m    /    Foreground and roof    0.7 s", (480, 300, 1440, 700)))
    rows.extend([("240-0.7", "240 m    /    Opening    0.7 s", (480, 60, 1440, 840)),
                 ("240-19.0", "240 m    /    Visor    19 s", (480, 60, 1440, 840)),
                 ("240-60.0", "240 m    /    Blackout    60 s", (480, 60, 1440, 840))])
    height = 130 + sum(60 + box[3] - box[1] for _, _, box in rows)
    sheet = Image.new("RGB", (984 * len(columns) + 24, height), "#10151d")
    draw = ImageDraw.Draw(sheet)
    draw.text((24, 18), f"Night Sphere    /    {backend}    /    Synthetic camera", font=HEAD, fill="white")
    for i, model in enumerate(columns):
        label = "Original" if model == "original" else "Sphere by mputto   ·   CC BY 4.0   ·   adapted mesh"
        draw.text((24 + i * 984, 66), label, font=LABEL, fill="#7fd8ff")
    y = 110
    for key, label, box in rows:
        draw.text((24, y), label, font=LABEL, fill="#c7d2df")
        y += 38
        for i, model in enumerate(columns):
            pixels = frame(model, key, backend)
            sheet.paste(Image.fromarray(pixels).crop(box), (24 + i * 984, y))
        y += box[3] - box[1] + 22
    sheet.save(OUT / f"{backend}-comparison.png")


def source_check():
    """Compare the app asset to the unsimplified offline render."""
    sheet = Image.new("RGB", (1992, 1410), "#10151d")
    draw = ImageDraw.Draw(sheet)
    draw.text((24, 18), "Sphere by mputto    /    CC BY 4.0    /    GLES", font=HEAD, fill="white")
    for x, label in [(24, "Fitted source    ·    All faces"), (1008, "Mobile    ·    Outer hull")]:
        draw.text((x, 65), label, font=LABEL, fill="#7fd8ff")
    for distance in (600, 240):
        for t in (0.7, 19.0, 60.0):
            key = f"{distance}-{t}"
            raw = frame("full", key, "GLES")
            mobile = frame("mputto", key, "GLES")
            error = np.abs(raw.astype(int) - mobile)
            changed = np.count_nonzero(error.max(axis=2) > 5)
            print(f"{key} full vs mobile mean {error.mean():.5f}, pixels over five codes {changed}")
            if t != (0.7 if distance == 600 else 19.0):
                continue
            y = 110 if distance == 600 else 570
            box = (480, 300, 1440, 700) if distance == 600 else (480, 60, 1440, 840)
            draw.text((24, y), f"{distance} m    /    {t} s", font=LABEL, fill="#c7d2df")
            for x, image in [(24, raw), (1008, mobile)]:
                sheet.paste(Image.fromarray(image).crop(box), (x, y + 38))
    sheet.save(OUT / "source-check.png")


if __name__ == "__main__":
    for backend in ("GLES", "Metal"):
        sheet(backend)
    if "SPHERE_REFERENCE" in os.environ:
        source_check()
    for model in ("original", "mputto"):
        for d in (600, 240):
            for t in (0.7, 19.0, 60.0):
                key = f"{d}-{t}"
                gles = frame(model, key, "GLES").astype(int)
                metal = frame(model, key, "Metal")
                error = np.abs(gles - metal).mean()
                print(f"{model} {key} cross-platform mean RGB difference {error:.4f}")
                if error >= 1:
                    raise ValueError("Check geometry, uniforms and render timestamps")
