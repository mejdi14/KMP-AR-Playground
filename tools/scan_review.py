#!/usr/bin/env python3
"""Explain building scans recorded on an iPhone.

Each recording is replayed through the app's own scan code. The results go next to it, in
<recording>.review: summary.md, timeline.csv, annotated.mp4, views.jpg and replay.jsonl.
The format of a recording is described in docs/SCAN_RECORDING.md.

Copy the recordings from the phone first. Connect it, unlock it and find its name with
"xcrun devicectl list devices". Then, with your own device and folder:

  xcrun devicectl device copy from --device <device> \\
    --domain-type appDataContainer --domain-identifier com.kmparplayground.nightsphere \\
    --source Documents/Scans --destination <folder>

  python3 tools/scan_review.py <folder>

Recordings show real places. Keep them out of Git.
"""
from __future__ import annotations

import argparse
import csv
import json
import math
import shutil
import subprocess
import sys
from bisect import bisect_right
from collections import Counter
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parents[1]
SOURCES = [ROOT / "sharedLogic/src/commonMain", ROOT / "sharedLogic/src/macosArm64Main"]
REPLAY = ROOT / "sharedLogic/build/bin/macosArm64/scanReplayReleaseExecutable/scanReplay.kexe"
TASK = ":sharedLogic:linkScanReplayReleaseExecutableMacosArm64"
FONTS = Path("/System/Library/Fonts/Supplemental")

# The scan gives up after nine seconds without a wall. Searches start at four views, can confirm a bright
# wall at six and a faint one at ten. These only word the report, the decisions come from the replay.
FIRST_SEARCH, FIRST_WALL, FAINT_WALL = 4, 6, 10
PATIENCE = 9.0
CELL = 0.0015

EDGE, REFUSED, ONCE, WALL, LAWN = "#4fc3f7", "#ff4d4d", "#ffc947", "#4cd964", "#7bd88f"

PERCENT, COUNT, SLOPE, NUMBER, METERS = "percent", "count", "slope", "number", "meters"

# Every WallCheck by name: what it means, with the measured value and its limit.
CHECKS = {
    "TOO_NARROW": ("The two upright edges are {v} grid columns apart, and {l} are needed", COUNT),
    "TOO_WIDE": ("The two upright edges are {v} grid columns apart, and at most {l} are allowed", COUNT),
    "FOOT_HIGH": ("The foot of a corner is too close to the horizon (slope {v}, at most {l})", SLOPE),
    "HEIGHTS_DIFFER": ("The two corners don't rise to one height (off by {v} of the eye height, at most {l})", PERCENT),
    "FOOT_HIDDEN": ("One foot would have to reach {v} times as low as it was seen, and less than {l} times is allowed", NUMBER),
    "EDGE_ON": ("The wall is seen nearly edge-on (its ends differ by a slope of {v}, at most {l})", SLOPE),
    "ROOFLINE_FAINT": ("A first look found the roofline along {v} of the wall, and {l} is needed", PERCENT),
    "FEW_UPRIGHTS": ("{v} upright edges lie between the corners, and {l} are needed", COUNT),
    "FEW_PILLARS": ("{v} tall uprights reach a faint roofline, and {l} are needed", COUNT),
    "ROOFLINE_BROKEN": ("The roofline was seen along {v} of the wall, and {l} is needed", PERCENT),
    "ROOFLINE_CROWDED": ("The roofline stands out from parallel lines by {v}, and {l} is needed", PERCENT),
    "PILLARS_APART": ("Without a roofline, {v} of the wall has no tall upright in one stretch, and at most {l} is allowed", PERCENT),
    "TOO_SHORT": ("The wall is {v} grid rows tall, and {l} are needed", COUNT),
    "NO_WINDOW_ROWS": ("No window rows repeat, and {v} uprights lie inside where {l} are needed", COUNT),
    "ROOFLINE_NEEDED": ("Without window rows the roofline has to be clear. It reached {v}, and {l} is needed", PERCENT),
    "FOOT_BROKEN": ("The line where the wall meets the ground was seen along {v}, and {l} is needed", PERCENT),
    "FOOT_CROWDED": ("The foot of the wall stands out from parallel lines by {v}, and {l} is needed", PERCENT),
    "FEW_JOINTS": ("{v} uprights join the roof to the ground, and {l} are needed", COUNT),
    "JOINTS_APART": ("The widest stretch without an upright is {v} of the wall, and at most {l} is allowed", PERCENT),
    "FITTED_FOOT_HIGH": ("After fitting, a foot is too close to the horizon (slope {v}, at most {l})", SLOPE),
    "FITTED_HEIGHTS_DIFFER": ("After fitting, the corners don't rise to one height (off by {v}, at most {l})", PERCENT),
    "FITTED_FOOT_HIDDEN": ("After fitting, one foot would have to reach {v} times as low, and less than {l} times is allowed", NUMBER),
    "CORNERS_BARE": ("The weaker corner is backed by an edge along {v} of its height, and {l} is needed", PERCENT),
    "WEAK_SCORE": ("All evidence adds up to {v} points, and {l} are needed", NUMBER),
    "HOUSE_WIDTH": ("As a low house it is {v} grid columns wide, outside the limit of {l}", COUNT),
    "HOUSE_HEIGHT": ("As a low house a corner is {v} grid rows tall, outside the limit of {l}", COUNT),
    "HOUSE_OUTSIDE": ("As a low house it runs off the measured area (cell {v}, limit {l})", COUNT),
    "HOUSE_FOOT_HIGH": ("As a low house its foot is {v} below the horizon, and a slope of {l} is needed", SLOPE),
    "HOUSE_EDGE_ON": ("As a low house it is seen nearly edge-on ({v} rows of slant, at most {l})", COUNT),
    "HOUSE_HEIGHTS_DIFFER": ("As a low house its corners don't rise to one height (off by {v}, at most {l})", PERCENT),
    "HOUSE_CORNERS_BARE": ("As a low house its weaker corner is upright along {v}, and {l} is needed", PERCENT),
    "HOUSE_FOOT_ENDS": ("The foot of the house was seen near {v} of its corners, and {l} are needed", COUNT),
    "HOUSE_FOOT_BROKEN": ("The foot of the house was seen along {v}, and {l} is needed", PERCENT),
    "HOUSE_FOOT_CROWDED": ("The foot of the house stands out from parallel lines by {v}, and {l} is needed", PERCENT),
    "HOUSE_FOOT_RUNS_ON": ("The line at the foot runs on past {v} corners, as a curb or terrace does, and only {l} is allowed", COUNT),
    "HOUSE_CLUTTERED": ("The face has {v} possible openings in one pass, and at most {l} are allowed", COUNT),
    "HOUSE_WINDOWS_FEW": ("{v} clear windows were found on the house, and {l} are needed", COUNT),
    "HOUSE_WINDOWS_CLOSE": ("The windows are {v} of the width apart, and {l} is needed", PERCENT),
    "HOUSE_WINDOWS_CONTRAST": ("One window is brighter than the wall and the other darker", COUNT),
    "HOUSE_WINDOWS_JOINED": ("The gap between the windows is {v} grid columns, and {l} are needed", COUNT),
    "HOUSE_WINDOWS_UNEVEN": ("The windows are {v} of the height out of line, and at most {l} is allowed", PERCENT),
    "HOUSE_WINDOWS_UNLIKE": ("One window is {v} times as wide as the other, past the limit of {l}", NUMBER),
    "HOUSE_ROOF_ENDS": ("The eaves were seen near {v} corners where {l} are needed, and no gable was found", COUNT),
    "HOUSE_ROOF_BROKEN": ("The eaves were seen along {v} where {l} is needed, and no gable was found", PERCENT),
    "HOUSE_ROOF_CROWDED": ("The eaves stand out from parallel lines by {v} where {l} is needed, and no gable was found", PERCENT),
    "HOUSE_WEAK_SCORE": ("All evidence for the house adds up to {v} points, and {l} are needed", NUMBER),
    "OVERLAPPED": ("A better outline covers the same place ({v} points against {l})", NUMBER),
    "TOO_MANY": ("There were already eight better walls ({v} points against {l})", NUMBER),
    "JOINED": ("It became part of a wider wall ({v} points, then {l})", NUMBER),
    "STACKED": ("It became the lower part of a taller wall ({v} points, then {l})", NUMBER),
    "BEHIND_LOWER": ("It stands behind a lower building, so the foot it was given is not its own ({v} points against {l})", NUMBER),
    "NOT_SEEN_BEFORE": ("It was found in {v} search, and {l} in a row are needed", COUNT),
    "NOT_SEEN_AGAIN": ("It was found in {v} search and not in the next, and {l} in a row are needed", COUNT),
    "SIDES_MOVED": ("Its sides didn't match the search before (slope {v}, limit {l})", SLOPE),
    "FOOT_MOVED": ("Its foot moved by a slope of {v} since the search before, and at most {l} is allowed", SLOPE),
    "TOP_MOVED": ("Its top moved by a slope of {v} since the search before, and at most {l} is allowed", SLOPE),
    "CROSSES_SEVERAL": ("It crosses {v} settled walls, and at most {l} is allowed", COUNT),
    "CROSSES_SETTLED": ("It crosses a settled wall and has {v} points, and {l} are needed to replace it", NUMBER),
    "EYE_HEIGHT": ("Its window rows put the viewer {v} up, outside the limit of {l}", METERS),
    "ROWS_DISAGREE": ("Its window rows give {v} times the distance its foot does, past the limit of {l}", NUMBER),
    "ROWS_WITHOUT_FOOT": ("It has window rows, but its foot was seen along {v} only, and {l} is needed", PERCENT),
    "LOW_METERS": ("It measures {v} tall, and {l} is needed", METERS),
    "NARROW_METERS": ("It measures {v} wide, and {l} is needed", METERS),
    "FAR_METERS": ("It is {v} away, and at most {l} is allowed", METERS),
}

GROUND = {
    "UNLIT": "too dark or too bright to judge", "ROUGH": "too uneven for grass",
    "NOT_GREEN": "not green enough", "PATCHY_GREEN": "green only in spots and dim",
}
PLACES = {
    "NO_WALLS": "no wall was measured", "NO_LAWN": "no ground was recognized as grass",
    "TOO_NEAR": "too near", "TOO_FAR": "too far to judge", "NOT_LAWN": "not grass", "INDOORS": "no scenery seen around it",
    "BEHIND_WALL": "behind a measured wall", "CRAMPED": "too little room",
}


def words(check, value, limit):
    text, kind = CHECKS.get(check, (check + ": {v}, limit {l}", NUMBER))

    def show(x):
        if x is None:
            return "unknown"
        if kind == PERCENT:
            return f"{100 * x:.0f}%" if abs(x - limit) >= .01 else f"{100 * x:.1f}%"
        if kind == SLOPE:
            return f"{x:.3f}"
        if kind == METERS:
            return f"{x:.1f} m"
        return f"{x:.0f}" if float(x).is_integer() else f"{x:.2f}"

    return text.format(v=show(value), l=show(limit))


def shortfall(r):
    """How far a refusal was from passing, as a share of its limit."""
    if r["value"] is None or r["limit"] is None:
        return math.inf
    return abs(r["value"] - r["limit"]) / abs(r["limit"] or 1)


# Reading

def read_lines(path):
    """Every object that can be read. A cut off or broken line is skipped, and the replay reports it."""
    found = []
    with open(path, encoding="utf-8", errors="replace") as file:
        for line in file:
            try:
                value = json.loads(line)
            except ValueError:
                continue
            if isinstance(value, dict):
                found.append(value)
    return found


def recordings(paths):
    found = []
    for path in paths:
        path = Path(path).expanduser().resolve()
        if (path / "events.jsonl").is_file():
            inside = [path]
        else:
            inside = sorted(p.parent for p in path.rglob("events.jsonl")) if path.is_dir() else []
        if not inside:
            print(f"No recording in {path}", file=sys.stderr)
        found += [p for p in inside if p not in found]
    return found


def build():
    newest = max(p.stat().st_mtime for folder in SOURCES for p in folder.rglob("*.kt"))
    if REPLAY.is_file() and REPLAY.stat().st_mtime >= newest:
        return
    print("Building the replay from the current scan code…", flush=True)
    if subprocess.run(["./gradlew", TASK, "--console=plain", "--quiet"], cwd=ROOT).returncode:
        sys.exit(f"The replay didn't build. Run ./gradlew {TASK} for details.")
    REPLAY.touch()


class Camera:
    """The 15 numbers of PlacementCamera.create."""

    def __init__(self, n):
        self.origin = np.array(n[:3])
        q = np.array(n[3:7]) / np.linalg.norm(n[3:7])
        x, y, z, w = q
        # Columns are the camera's axes in the world.
        self.axes = np.array([
            [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
            [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
            [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)],
        ])
        self.width, self.height = n[7], n[8]
        self.fx, self.fy = .5 * self.width * n[9], .5 * self.height * n[10]
        self.cx, self.cy = .5 * self.width * (1 - n[11]), .5 * self.height * (1 + n[12])
        self.forward = -self.axes[:, 2]
        self.heading = math.atan2(self.forward[0], -self.forward[2])

    def project(self, directions):
        """Shares of the width and height for directions in the world. Not a number behind the camera."""
        local = directions @ self.axes
        depth = np.where(-local[:, 2] > .05, -local[:, 2], np.nan)
        return np.stack([(self.cx + self.fx * local[:, 0] / depth) / self.width,
                         (self.cy - self.fy * local[:, 1] / depth) / self.height], axis=1)


def camera_of(event):
    n = event.get("camera")
    if not isinstance(n, list) or len(n) != 15 or not all(isinstance(x, (int, float)) for x in n):
        return None
    return Camera(n) if np.linalg.norm(n[3:7]) > .5 else None


def directions(points):
    """Panorama azimuth and slope to directions in the world."""
    p = np.asarray(points, dtype=float).reshape(-1, 2)
    return np.stack([np.sin(p[:, 0]), p[:, 1], -np.cos(p[:, 0])], axis=1)


class Picture:
    """Where panorama points land on a sensor image that is turned upright and scaled by `scale`."""

    def __init__(self, camera, width, height, display_to_image=None):
        self.camera, self.width, self.height = camera, width, height
        self.transform = display_to_image
        self.turns = self.upright()
        self.scale, self.left, self.top = 1.0, 0.0, 0.0

    def sensor(self, points):
        p = self.camera.project(directions(points))
        if self.transform is not None:
            p = (np.column_stack([p, np.ones(len(p))]) @ self.transform.T)[:, :2]
        return p * (self.width, self.height)

    def upright(self):
        """Quarter turns counterclockwise that put the sky on top."""
        f = self.camera.forward
        flat = math.hypot(f[0], f[2])
        if flat < .2:
            return 0
        a, b = self.sensor([(self.camera.heading, f[1] / flat), (self.camera.heading, f[1] / flat + .1)])
        x, y = b - a
        if not (np.isfinite(x) and np.isfinite(y)):
            return 0
        if abs(y) >= abs(x):
            return 0 if y < 0 else 2
        return 1 if x > 0 else 3

    @property
    def size(self):
        return (self.height, self.width) if self.turns % 2 else (self.width, self.height)

    def points(self, panorama):
        p = self.sensor(panorama)
        x, y = p[:, 0], p[:, 1]
        if self.turns == 1:
            x, y = y, self.width - x
        elif self.turns == 2:
            x, y = self.width - x, self.height - y
        elif self.turns == 3:
            x, y = self.height - y, x
        return np.stack([x * self.scale + self.left, y * self.scale + self.top], axis=1)


class Scan:
    """One recording, its replay and everything measured from them."""

    def __init__(self, folder):
        self.folder = folder
        self.out = folder.with_name(folder.name + ".review")
        events = read_lines(folder / "events.jsonl")
        replay = read_lines(self.out / "replay.jsonl")
        self.events = events
        self.header = next((r for r in replay if r.get("kind") == "header"), {})
        self.result = next((r for r in replay if r.get("kind") == "summary"), {})
        self.lawns = [r for r in replay if r.get("kind") == "lawn"]
        self.accepts = [r for r in replay if r.get("kind") == "accept"]
        by_line = {r["line"]: r for r in replay if r.get("kind") == "frame"}

        # Line numbers count every line of the file, readable or not.
        lines = {}
        with open(folder / "events.jsonl", encoding="utf-8", errors="replace") as file:
            for number, line in enumerate(file, 1):
                try:
                    value = json.loads(line)
                except ValueError:
                    continue
                if isinstance(value, dict):
                    lines[number] = value

        self.start = self.first("start")
        self.end = self.first("end")
        self.video = self.first("video")
        self.frames, self.views = [], []
        accepted = {e.get("view"): e.get("time") for e in events if e.get("event") == "accept"}
        replayed = {r["id"]: r for r in replay if r.get("kind") == "view" and "id" in r}
        for number, e in lines.items():
            if e.get("event") not in ("frame", "view"):
                continue
            e = dict(e, shot=camera_of(e))
            if e["shot"] is None:
                continue
            if e["event"] == "frame":
                e["replay"] = by_line.get(number, {})
                self.frames.append(e)
            else:
                e["replay"] = replayed.get(e.get("id"), {})
                e["shown"] = accepted.get(e.get("id")) or e.get("time") or 0
                self.views.append(e)
        times = [e["time"] for e in events if isinstance(e.get("time"), (int, float)) and e.get("event") != "tracking"]
        self.zero = self.start.get("time") or min(times, default=0)
        self.duration = max(times, default=self.zero) - self.zero
        self.measure()

    def first(self, name):
        return next((e for e in self.events if e.get("event") == name), {})

    def at(self, time):
        return (time or self.zero) - self.zero

    def phase(self, frame):
        return frame["replay"].get("phase") or str(frame.get("phase", "")).upper()

    def measure(self):
        self.scanning = [f for f in self.frames if self.phase(f) == "SCANNING"]
        self.scan_time = self.at(self.scanning[-1].get("time")) - self.at(self.scanning[0].get("time")) if self.scanning else 0.0
        self.added = [v for v in self.views if v["replay"].get("added", v.get("added"))]
        self.searches = [v for v in self.added if v["replay"].get("searched")]
        self.move()

        spent = [v["milliseconds"] for v in self.views if isinstance(v.get("milliseconds"), (int, float))]
        self.view_ms = float(np.mean(spent)) if spent else None
        self.view_most = max(spent, default=None)
        self.busy = sum(spent) / 1000 / self.scan_time if self.scan_time > 0 else 0.0
        self.dark = sum(bool(v["replay"].get("dark", v.get("dark"))) for v in self.added)
        self.video_use = Counter(f.get("video", "unknown") for f in self.frames if f.get("fresh", True))

        self.tracking = [(self.at(e.get("time")), e.get("reason", "unknown")) for e in self.events if e.get("event") == "tracking"]
        self.tracking_before = [(self.at(e.get("time")), e.get("reason", "unknown")) for e in self.start.get("trackingBefore") or []]
        told = [f for f in self.frames if f.get("tracking")]
        self.untracked = sum(f["tracking"] != "normal" for f in told) / len(told) if told else 0.0

        last = self.added[-1]["replay"] if self.added else {}
        self.walls = last.get("walls", [])
        self.measured = self.accepts[-1].get("measured", []) if self.accepts else []
        self.spot = next((r["spot"] for r in reversed(self.lawns) if r.get("spot")), None)
        self.last_phase = self.phase(self.frames[-1]) if self.frames else "NONE"
        self.misses = self.near_misses()

    def move(self):
        """Sideways means across the direction the camera faces, level with the ground."""
        self.sideways = self.spread = self.turned = 0.0
        self.places = 0
        self.blur = self.exposure = None
        if not self.frames:
            return
        # The path of a hand is jittery. Count a step only once it is clearly more than that.
        anchor, total, places = self.frames[0]["shot"].origin, 0.0, []
        last = None
        for f in self.frames:
            c, time = f["shot"], f.get("cameraTime") or f.get("time") or 0
            step = c.origin - anchor
            if np.linalg.norm(step) >= .004:
                total += abs(step @ side(c.heading))
                anchor = c.origin
            f["sideways"] = total
            f["speed"] = f["spin"] = None
            if last is not None and time > last[1]:
                gap = time - last[1]
                f["speed"] = float(np.linalg.norm(c.origin - last[0].origin)) / gap
                f["spin"] = angle(last[0], c) / gap
            elif last is not None:
                f["speed"], f["spin"] = last[2], last[3]
            last = (c, time, f["speed"], f["spin"])
            if self.phase(f) == "SCANNING":
                self.sideways = total
                if len(places) < 60 and all(np.linalg.norm(c.origin - p) >= .008 for p in places):
                    places.append(c.origin)
            f["places"] = len(places)
        self.places = len(places)
        if self.scanning:
            cameras = [f["shot"] for f in self.scanning]
            headings = np.unwrap([c.heading for c in cameras])
            self.turned = math.degrees(float(np.ptp(headings)))
            self.spread = float(np.ptp(np.array([c.origin for c in cameras]) @ side(float(np.mean(headings)))))
        blur = [f["spin"] * f["exposure"] / CELL for f in self.scanning if f["spin"] is not None and f.get("exposure")]
        self.blur = float(np.median(blur)) if blur else None
        exposures = [f["exposure"] for f in self.scanning if f.get("exposure")]
        self.exposure = float(np.median(exposures)) if exposures else None

    def progress(self, r):
        """How far a pair of edges got through its checks, from 0 to 1."""
        names = [n for n in self.header.get("checks", []) if n.startswith("HOUSE_") == (r["stage"] == "house")]
        if r["stage"] != "house" and "WEAK_SCORE" in names:
            names = names[:names.index("WEAK_SCORE") + 1]
        return (names.index(r["check"]) + 1) / len(names) if r["check"] in names else 0.0

    def ranked(self, view):
        """The pairs of edges in one search that came closest to being a wall, without repeats."""
        if "ranked" in view:
            return view["ranked"]
        found = view["ranked"] = []
        rows = [r for r in view["replay"].get("closest", []) if r["stage"] in ("pair", "house") and None not in r["left"] + r["right"]]
        for r in sorted(rows, key=lambda r: (-self.progress(r), shortfall(r))):
            if not any(close(r, other) for other in found):
                found.append(r)
        return found

    def near_misses(self):
        """Refused walls over all searches. One that keeps coming back is more likely to be real."""
        groups = []
        for v in self.searches:
            for r in self.ranked(v):
                group = next((g for g in groups if close(g["best"], r)), None)
                if group is None:
                    groups.append({"best": r, "searches": {v["id"]}, "view": v["id"]})
                    continue
                group["searches"].add(v["id"])
                if (self.progress(r), -shortfall(r)) > (self.progress(group["best"]), -shortfall(group["best"])):
                    group["best"], group["view"] = r, v["id"]
        for g in groups:
            r = g["best"]
            g["size"] = (r["right"][0] - r["left"][0]) * max(0, r["left"][1] - r["left"][2])
            g["rank"] = self.progress(r) - min(1, shortfall(r)) * .3 + .25 * len(g["searches"]) / max(1, len(self.searches)) + \
                min(.1, 2 * g["size"])
        return sorted(groups, key=lambda g: -g["rank"])


def side(heading):
    return np.array([math.cos(heading), 0.0, math.sin(heading)])


def angle(a, b):
    return math.acos(max(-1.0, min(1.0, (float(np.trace(a.axes.T @ b.axes)) - 1) / 2)))


def close(a, b):
    return all(abs(a[k][0] - b[k][0]) < 8 * CELL for k in ("left", "right"))


# Cause

def diagnose(s):
    """Likely causes, strongest first, as (weight, short name, sentence)."""
    found = []

    def add(weight, name, text):
        found.append((weight, name, text))

    n, reason = len(s.added), s.end.get("reason")
    moved = f"The phone moved {1000 * s.sideways:.0f} mm sideways in all, {1000 * s.spread:.0f} mm from end to end"
    if s.measured and s.spot:
        add(100, "worked", f"The scan worked: {len(s.measured)} walls were measured and a place with {s.spot['clear']:.1f} m of open lawn was offered.")
    if reason == "trackingLost" and not s.spot:
        what = next((r for _, r in reversed(s.tracking) if r != "normal"), "no reason recorded")
        add(99, "tracking lost", f"Tracking was lost after {s.duration:.1f} s ({what}), and the scan ended with it.")
    elif s.untracked > .15:
        add(66, "poor tracking", f"Tracking was limited in {100 * s.untracked:.0f}% of the frames.")
    if not s.frames:
        slow = s.tracking_before[-1][1] if s.tracking_before else "no tracking change recorded"
        add(98, "never started", f"The scan never drew a frame. Before it: {slow}.")
    elif not n:
        add(96, "no images", f"No camera image was surveyed in {s.scan_time:.1f} s.")

    if s.measured and not s.spot and s.frames:
        add(90, *lawn(s))
    elif s.walls and not s.measured:
        r = next((c for a in reversed(s.accepts) for c in a.get("closest", [])), None)
        add(92, "scale", f"{len(s.walls)} walls were confirmed, but none could be measured in meters. " +
            (words(r["check"], r["value"], r["limit"]) + "." if r else ""))
    elif n and not s.walls:
        if n < FAINT_WALL:
            weight = 94 if n < FIRST_SEARCH else 88 if n < FIRST_WALL else 74
            needs = f"Only {n} views were read. A search needs {FIRST_SEARCH}, a bright wall {FIRST_WALL} and a faint one {FAINT_WALL}"
            if s.places <= max(n + 2, FIRST_WALL) or s.places < FAINT_WALL and s.busy < .7:
                add(weight, "too little movement", f"{moved}, which gave {s.places} places at least 8 mm apart. {needs}.")
            elif s.busy >= .5 or s.places >= 1.5 * n:
                add(weight, "slow processing", f"Each view took {s.view_ms or 0:.0f} ms and kept the survey busy for {100 * s.busy:.0f}% of the "
                    f"scan, so it read {n} views where the movement offered {s.places}. {needs}.")
            else:
                add(weight, "too few views", f"{needs}. {moved}.")
        if s.dark >= .5 * n:
            add(89, "darkness", f"{s.dark} of {n} views were dark: fewer than 2% of their cells were brighter than level 24 of 255.")
        elif s.dark:
            add(40, "partly dark", f"{s.dark} of {n} views were dark.")
        once = [c for v in s.searches for c in v["replay"].get("closest", []) if c["stage"] == "confirm"]
        if once:
            best = min(once, key=lambda c: (c["check"] in ("NOT_SEEN_BEFORE", "NOT_SEEN_AGAIN"), shortfall(c)))
            add(86, "not confirmed", f"A wall was found but never twice in a row. {words(best['check'], best['value'], best['limit'])}.")
        edges = max((v["replay"].get("edgeCount", 0) for v in s.added), default=0)
        if s.misses:
            g = s.misses[0]
            r, far = g["best"], s.progress(g["best"])
            narrow = far > .4 and shortfall(r) < .2
            text = f"The closest wall failed {r['check']}. {words(r['check'], r['value'], r['limit'])}. " \
                   f"It came back in {len(g['searches'])} of {len(s.searches)} searches, last best at view {g['view']}."
            add(84 if narrow else 60, "narrowly refused" if narrow else "refused", text)
        if s.searches and edges < 6:
            add(78, "few edges", f"At most {edges} upright edges settled in any view. The buildings were too faint, blurred or hidden to outline.")
        if s.blur and s.blur > 1.5:
            add(70, "motion blur", f"A typical frame smeared across {s.blur:.1f} grid cells. An edge is sharp below 1.")

    if s.scan_time and s.busy > .85 and all(name != "slow processing" for _, name, _ in found):
        add(50, "slow survey", f"The survey was busy {100 * s.busy:.0f}% of the scan, at {s.view_ms or 0:.0f} ms a view.")
    if reason in ("skipped", "rescan", "reset", "suspended", "timeLimit", "switchedOff") and s.last_phase == "SCANNING":
        early = s.scan_time < PATIENCE
        add(87 if early and not s.walls else 45, "ended early", f"The scan was still running when it ended after {s.scan_time:.1f} s ({reason}).")
    if not s.end:
        add(45, "cut short", f"The recording stops after {s.duration:.1f} s without an end.")
    if not found:
        add(1, "unclear", "Nothing stands out. Compare the annotated video with the refused walls below.")
    return sorted(found, key=lambda c: -c[0])


def lawn(s):
    """Why walls were measured but nothing was offered, as (short name, sentence)."""
    if not s.lawns:
        return "no lawn search", f"{len(s.measured)} walls were measured, but the scan ended before it looked for lawn."
    last = s.lawns[-1]
    refused = last.get("refused", {})
    if "NO_LAWN" in refused:
        ground = sum((Counter(v["replay"].get("groundRefused", {})) for v in s.added), Counter())
        if not any(v.get("tintBytes") for v in s.views):
            why = "The images had no color, and grass can't be told from a road without it"
        elif ground:
            name, count = ground.most_common(1)[0]
            why = f"Most ground was {GROUND.get(name, name)} ({100 * count / sum(ground.values()):.0f}% of the refused blocks)"
        else:
            why = "No block of ground was fully in view"
        return "no lawn", f"{len(s.measured)} walls were measured, but no ground was recognized as grass. {why}."
    if "CRAMPED" in refused:
        return "lawn too small", f"Lawn was found, but its widest clear circle was {last['widest']:.1f} m and at least {last['needed']:.1f} m is needed there."
    counts = Counter({k: n for k, n in refused.items() if k not in ("TOO_NEAR", "TOO_FAR", "NOT_LAWN")})
    name = counts.most_common(1)[0][0] if counts else "TOO_FAR" if "TOO_FAR" in refused else "NOT_LAWN"
    return "no usable lawn", f"Some ground looked like grass, but every place on it was ruled out, mostly as {PLACES[name]}."


# Report

def table(rows):
    head, *body = [[str(c).replace("|", "/") for c in row] for row in rows]
    return "\n".join("| " + " | ".join(r) + " |" for r in [head, ["---"] * len(head), *body])


def amount(value, unit, digits=0):
    return "unknown" if value is None else f"{value:.{digits}f} {unit}"


def place(r):
    left, right = math.degrees(r["left"][0]), math.degrees(r["right"][0])
    return f"{left:.1f}° to {right:.1f}°"


def summary(s, causes, files):
    replay = s.result
    matches = not replay.get("firstDifference") and not replay.get("problems")
    lines = [f"# {s.folder.name}", "", f"**Likely cause: {causes[0][1]}.** {causes[0][2]}", ""]
    if len(causes) > 1:
        lines += ["Also seen:", ""] + [f"- {name.capitalize()}: {text}" for _, name, text in causes[1:]] + [""]
    if replay.get("firstDifference"):
        lines += [f"The replay differs from the phone, so treat this with care. First difference: {replay['firstDifference']}.", ""]
    intervals = np.diff([v.get("cameraTime") or 0 for v in s.added]) if len(s.added) > 1 else []
    dropped = s.video_use["dropped"]
    lines += ["## Numbers", "", table([
        ["Measure", "Value"],
        ["Length", f"{s.duration:.1f} s, {s.scan_time:.1f} s of it scanning"],
        ["Ended", f"{s.end.get('reason', 'no end event')} while {s.last_phase.lower()}"],
        ["Last message", (s.frames[-1].get("status") or "none") if s.frames else "none"],
        ["Sideways travel", f"{1000 * s.sideways:.0f} mm in all, {1000 * s.spread:.0f} mm from end to end"],
        ["Places at least 8 mm apart", s.places],
        ["Turned", f"{s.turned:.0f}°"],
        ["Views read", f"{len(s.added)}, {len(s.searches)} with a search for walls"],
        ["Time per view", f"{amount(s.view_ms, 'ms')} on average, {amount(s.view_most, 'ms')} at most, busy {100 * s.busy:.0f}% of the scan"],
        ["Between views", amount(1000 * float(np.median(intervals)), "ms, median") if len(intervals) else "unknown"],
        ["Dark views", f"{s.dark} of {len(s.added)}"],
        ["Exposure", amount(None if s.exposure is None else 1000 * s.exposure, "ms, median", 1)],
        ["Motion blur", amount(s.blur, "grid cells, median", 2)],
        ["Walls", f"{len(s.walls)} confirmed, {len(s.measured)} measured"],
        ["Lawn", f"{s.spot['clear']:.1f} m clear" if s.spot else "nothing offered"],
        ["Video", f"{s.video_use['written']} frames written, {dropped} dropped, {s.video_use['skipped']} skipped on purpose"],
        ["Tracking changes", f"{len(s.tracking)} during the scan, {len(s.tracking_before)} before it, limited in {100 * s.untracked:.0f}% of the frames"],
        ["Phone", f"{s.start.get('device', 'unknown')}, iOS {s.start.get('os', 'unknown')}, build {s.start.get('build', 'unknown')}"],
    ] if s.frames or s.views else [["Measure", "Value"], ["Length", f"{s.duration:.1f} s, without frames or views"]]), ""]

    if s.misses:
        lines += ["## Closest refused walls", "", "Directions are compass angles in the scan's own world. A wall in several searches is more likely real.", "", table(
            [["Where", "Searches", "Check", "Why", "Best view"]] +
            [[place(g["best"]), len(g["searches"]), g["best"]["check"], words(g["best"]["check"], g["best"]["value"], g["best"]["limit"]), g["view"]]
             for g in s.misses[:12]]), ""]
    counts = Counter()
    for v in s.searches:
        for stage, checks in v["replay"].get("refused", {}).items():
            for check, n in checks.items():
                counts[(stage, check)] += n
    final = s.searches[-1]["replay"].get("refused", {}) if s.searches else {}
    if counts:
        order = s.header.get("checks", [])
        rows = sorted(counts.items(), key=lambda c: (c[0][0], order.index(c[0][1]) if c[0][1] in order else 0))
        lines += ["## All refusals", "", "Every pair of upright edges is tried, so large numbers are normal.", "", table(
            [["Stage", "Check", "All searches", "Last search"]] +
            [[stage, check, n, final.get(stage, {}).get(check, 0)] for (stage, check), n in rows]), ""]
    once = [(v["id"], c) for v in s.searches for c in v["replay"].get("closest", []) if c["stage"] == "confirm"]
    if once:
        lines += ["## Walls found but not confirmed", ""] + \
            [f"- View {i}, {place(c)}: {words(c['check'], c['value'], c['limit'])}." for i, c in once[:20]] + [""]
    if s.walls:
        lines += ["## Confirmed walls", "", table(
            [["Where", "Score", "Roofline", "Foot", "Kind"]] +
            [[place(w), w["score"], f"{100 * (w['roofline'] or 0):.0f}%", f"{100 * (w['footline'] or 0):.0f}%",
              "low house" if w["house"] else "window rows" if w["storey"] else "pillars"] for w in s.walls]), ""]
        scale = {(c["check"], words(c["check"], c["value"], c["limit"])) for a in s.accepts for c in a.get("closest", [])}
        lines += [f"- {check}: {text}." for check, text in sorted(scale)] + ([""] if scale else [])
    ground = sum((Counter(v["replay"].get("groundRefused", {})) for v in s.added), Counter())
    if s.lawns or ground:
        lines += ["## Lawn", ""]
        if s.lawns:
            lines += [f"- Last search: " + ", ".join(f"{n} {PLACES.get(k, k)}" for k, n in s.lawns[-1].get("refused", {}).items()) + "."]
        lines += [f"- {n} blocks of ground over all views were {GROUND.get(k, k)}." for k, n in ground.most_common()] + [""]
    changes = [(t, r, "before") for t, r in s.tracking_before] + [(t, r, "during") for t, r in s.tracking]
    if changes:
        lines += ["## Tracking", ""] + [f"- {t:+.1f} s, {r}" for t, r, _ in sorted(changes)] + [""]
    lines += ["## Replay", ""]
    lines += ["The replay gave the same phases, texts, samples and walls as the phone."] if matches else \
        [f"- {p}" for p in replay.get("problems", [])] + \
        ([f"- Differences: " + ", ".join(f"{k} {n}" for k, n in replay["differences"].items())] if replay.get("differences") else [])
    lines += ["", "## Files", ""] + [f"- `{name}`" for name in files] + [""]
    (s.out / "summary.md").write_text("\n".join(lines), encoding="utf-8")


def timeline(s):
    columns = ["time", "event", "phase", "status", "tracking", "views", "edges", "walls", "sideways_mm", "places", "speed_mm_s",
               "turn_deg_s", "exposure_ms", "ev", "thermal", "dark", "view_ms", "video", "detail"]
    frames = {id_of(f): f for f in s.frames}
    views = {v["id"]: v for v in s.views if "id" in v}
    count = edges = walls = 0
    rows = []

    def scaled(value, by, digits=1):
        return "" if value is None else round(value * by, digits)

    for e in s.events:
        name = e.get("event", "")
        row = {"time": round(s.at(e.get("time")), 4), "event": name}
        if name == "view" and e.get("id") in views:
            r = views[e["id"]]["replay"]
            count = r.get("samples", count)
            edges = r.get("edgeCount", edges)
            walls = len(r.get("walls", []))
            best = s.ranked(views[e["id"]])[:1] if r.get("searched") else []
            row.update(dark=r.get("dark", e.get("dark")), view_ms=scaled(e.get("milliseconds"), 1),
                       detail=f"view {e['id']}" + "".join(f", closest {b['check']} {b['value']} against {b['limit']}" for b in best))
        elif name == "frame" and id_of(e) in frames:
            f = frames[id_of(e)]
            row.update(phase=s.phase(f), status=e.get("status"), tracking=e.get("tracking"), sideways_mm=scaled(f["sideways"], 1000),
                       places=f["places"], speed_mm_s=scaled(f["speed"], 1000), turn_deg_s=scaled(f["spin"], 180 / math.pi),
                       exposure_ms=scaled(e.get("exposure"), 1000, 2), ev=e.get("ev"), thermal=e.get("thermal"), video=e.get("video"),
                       detail="" if e.get("fresh", True) else "same image again")
        elif name != "start":
            row["detail"] = ", ".join(f"{k} {v}" for k, v in e.items() if k not in ("event", "time") and not isinstance(v, (list, dict)))
        row.update(views=count, edges=edges, walls=walls)
        rows.append(row)
    for time, reason in s.tracking_before:
        rows.append({"time": round(time, 4), "event": "tracking", "detail": f"reason {reason}, before the scan"})
    rows.sort(key=lambda r: r["time"])
    with open(s.out / "timeline.csv", "w", newline="", encoding="utf-8") as file:
        writer = csv.DictWriter(file, columns, restval="")
        writer.writeheader()
        writer.writerows(rows)


def id_of(frame):
    return frame.get("time"), frame.get("seconds"), frame.get("cameraTime")


# Pictures

def font(size, bold=False):
    path = FONTS / ("Arial Bold.ttf" if bold else "Arial.ttf")
    return ImageFont.truetype(str(path), size) if path.is_file() else ImageFont.load_default()


class Ink:
    def __init__(self, image, picture, size=15):
        self.draw, self.picture, self.font = ImageDraw.Draw(image), picture, font(size)
        self.width, self.height = image.size

    def line(self, a, b, color, width=1):
        p = self.picture.points([a, b])
        if not np.isfinite(p).all() or np.abs(p).max() > 20000:
            return None
        self.draw.line([tuple(p[0]), tuple(p[1])], fill=color, width=width)
        return p

    def wall(self, w, color, width=2, text=None):
        (a, high, low), (b, top, foot) = w["left"], w["right"]
        if None in (a, high, low, b, top, foot):
            return
        edge = self.line((a, high), (b, top), color, width)
        for p, q in (((a, low), (b, foot)), ((a, high), (a, low)), ((b, top), (b, foot))):
            self.line(p, q, color, width)
        inside = edge is not None and edge[:, 0].max() > 0 and edge[:, 0].min() < self.width and \
            edge[:, 1].max() > 0 and edge[:, 1].min() < self.height
        if text and inside:
            x, y = np.clip(edge.mean(axis=0), 4, (self.width - 4, self.height - 20))
            box = self.draw.textbbox((x, y - 20), text, font=self.font)
            x -= max(0, box[2] - self.width + 4)
            y = max(22, y)
            box = self.draw.textbbox((x, y - 20), text, font=self.font)
            self.draw.rectangle((box[0] - 3, box[1] - 2, box[2] + 3, box[3] + 2), fill="#000000")
            self.draw.text((x, y - 20), text, font=self.font, fill=color)


def overlay(ink, s, view, search, most=4):
    """Edges and walls of the latest view, and what the latest search refused."""
    if view is None:
        return
    for a, high, low, _ in view["replay"].get("edges", []):
        ink.line((a, high), (a, low), EDGE)
    if search is not None:
        for r in reversed(s.ranked(search)[:most]):
            ink.wall(r, REFUSED, 2, f"{r['check']} {short(r['value'])} / {short(r['limit'])}")
        settled = view["replay"].get("walls", [])
        for w in search["replay"].get("candidates", []):
            if not any(close(w, known) for known in settled):
                ink.wall(w, ONCE, 2, "found once")
    for w in view["replay"].get("walls", []):
        ink.wall(w, WALL, 3, f"wall {short(w['score'])}")


def short(value):
    return "?" if value is None else f"{value:.3g}" if abs(value) < 10 else f"{value:.0f}"


def view_image(s, view, file):
    """The surveyed image in color, or in gray without it. Null if it is missing."""
    width, height, offset = view.get("width"), view.get("height"), view.get("offset")
    if file is None or not width or not height or offset is None:
        return None
    file.seek(offset)
    luma = np.frombuffer(file.read(width * height), np.uint8)
    if luma.size != width * height:
        return None
    luma = luma.reshape(height, width)
    tw, th = view.get("tintWidth") or 0, view.get("tintHeight") or 0
    tint = np.frombuffer(file.read(2 * tw * th), np.uint8) if view.get("tintBytes") == 2 * tw * th else np.empty(0)
    if not tw or tint.size != 2 * tw * th:
        return Image.fromarray(luma).convert("RGB")
    planes = [Image.fromarray(tint.reshape(th, tw, 2)[:, :, k].copy()).resize((width, height)) for k in (0, 1)]
    return Image.merge("YCbCr", [Image.fromarray(luma), *planes]).convert("RGB")


def turned(image, picture, box):
    """Turn the image upright, fit it in the box (left, top, width, height) and keep the drawing in step."""
    image = image.rotate(90 * picture.turns, expand=True) if picture.turns else image
    picture.scale = min(box[2] / image.width, box[3] / image.height)
    size = round(image.width * picture.scale), round(image.height * picture.scale)
    picture.left, picture.top = box[0] + (box[2] - size[0]) / 2, box[1] + (box[3] - size[1]) / 2
    return image.resize(size), (round(picture.left), round(picture.top))


def contact_sheet(s, file):
    if not s.views:
        return None
    across, wide, tall, text = 5, 400, 400, 46
    rows = -(-len(s.views) // across)
    sheet = Image.new("RGB", (across * wide, rows * (tall + text)), "#10151d")
    draw, label = ImageDraw.Draw(sheet), font(15)
    for i, v in enumerate(s.views):
        x, y = i % across * wide, i // across * (tall + text)
        r = v["replay"]
        tile = Image.new("RGB", (wide - 6, tall))
        picture = Picture(v["shot"], v.get("width") or v["shot"].width, v.get("height") or v["shot"].height)
        image = view_image(s, v, file)
        if image is not None:
            image, corner = turned(image, picture, (0, 0, *tile.size))
            tile.paste(image, corner)
            ink = Ink(tile, picture, 12)
            lawn_dots(ink, s, r)
            overlay(ink, s, v, v if r.get("searched") else None, most=2)
        else:
            ImageDraw.Draw(tile).text((12, 12), "image missing", font=label, fill=REFUSED)
        sheet.paste(tile, (x + 3, y))
        first = f"{v.get('id', '?')}   {s.at(v.get('time')):.1f} s   {r.get('edgeCount', 0)} edges   {len(r.get('walls', []))} walls"
        notes = [n for n, on in (("searched", r.get("searched")), ("dark", r.get("dark")), ("not used", r.get("added") is False)) if on]
        draw.text((x + 8, y + tall + 4), first, font=label, fill="white")
        draw.text((x + 8, y + tall + 23), "   ".join([f"{v.get('milliseconds') or 0:.0f} ms", *notes]), font=label, fill="#c7d2df")
    sheet.save(s.out / "views.jpg", quality=88)
    return "views.jpg"


def lawn_dots(ink, s, r):
    blocks = np.array(r.get("lawn", []), dtype=int)
    if not blocks.size or r.get("lawnLeft") is None:
        return
    step, block, across = s.header.get("step", CELL), s.header.get("block", 10), s.header.get("blocksAcross", 110)
    azimuth = r["lawnLeft"] + (blocks % across + .5) * block * step
    slope = s.header.get("top", .52) - (blocks // across + .5) * block * step
    for x, y in ink.picture.points(np.stack([azimuth, slope], axis=1)):
        if 0 <= x < ink.width and 0 <= y < ink.height:
            ink.draw.ellipse((x - 1.5, y - 1.5, x + 1.5, y + 1.5), fill=LAWN)


def probe(path):
    """Size and the time of every frame of a video, or nothing if it can't be read."""
    def ask(entries):
        done = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", entries, "-of", "csv=p=0", str(path)],
                              capture_output=True, text=True)
        return [line.strip().strip(",") for line in done.stdout.splitlines() if line.strip().strip(",")]

    try:
        width, height = (int(n) for n in ask("stream=width,height")[0].split(",")[:2])
        times = sorted(float(t) for t in ask("packet=pts_time") if t != "N/A")
    except (IndexError, ValueError):
        return None
    return (width, height, times) if times and width and height else None


def video_frames(s):
    """Camera pictures from the video, each with the frame event it belongs to."""
    path = s.folder / "camera.mov"
    found = probe(path) if path.is_file() and path.stat().st_size else None
    if found is None:
        return
    width, height, times = found
    size = 960, round(height * 960 / width / 2) * 2
    written = sorted((f for f in s.frames if f.get("video") == "written" and f.get("cameraTime") is not None), key=lambda f: f["cameraTime"])
    if not written:
        return
    zero = s.video.get("videoStart", written[0]["cameraTime"])
    clock = [f["cameraTime"] for f in written]
    decoder = subprocess.Popen(
        ["ffmpeg", "-v", "error", "-noautorotate", "-i", str(path), "-vf", f"scale={size[0]}:{size[1]}",
         "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", "rgb24", "-"], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE)
    try:
        for t in times:
            raw = decoder.stdout.read(size[0] * size[1] * 3)
            if len(raw) < size[0] * size[1] * 3:
                break
            i = bisect_right(clock, zero + t)
            f = min(written[max(0, i - 1):i + 1], key=lambda f: abs(f["cameraTime"] - zero - t))
            if abs(f["cameraTime"] - zero - t) > .02:
                continue
            m = f.get("displayToImage")
            transform = np.array(m, dtype=float).reshape(3, 3).T if isinstance(m, list) and len(m) == 9 else None
            picture = Picture(f["shot"], *size, transform) if transform is not None else None
            yield f.get("time") or 0, Image.frombytes("RGB", size, raw), picture, f
    finally:
        decoder.stdout.close()
        decoder.terminate()
        decoder.wait()


def view_frames(s, file):
    """Without a video, the surveyed images stand in for it."""
    clock = [f.get("time") or 0 for f in s.frames]
    for v in s.views:
        image = view_image(s, v, file)
        if image is not None:
            i = bisect_right(clock, v["shown"]) - 1
            yield v["shown"], image, Picture(v["shot"], image.width, image.height), s.frames[i] if i >= 0 else None


def annotate(s, file):
    """One video with everything on it. Returns its file name, or nothing without pictures."""
    source = video_frames(s)
    first = next(source, None)
    if first is None:
        source = view_frames(s, file)
        first = next(source, None)
        if first is None:
            return None
        print(f"{s.folder.name}: no readable camera.mov, so the video shows the surveyed images.")
    upright = first[2] is not None and first[2].turns % 2
    area = (720, 960) if upright else (960, 720)
    size = area[0] + 440, area[1]
    encoder = subprocess.Popen(
        ["ffmpeg", "-y", "-v", "error", "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", f"{size[0]}x{size[1]}", "-r", "30", "-i", "-",
         "-c:v", "libx264", "-preset", "veryfast", "-crf", "21", "-pix_fmt", "yuv420p", "-movflags", "+faststart",
         str(s.out / "annotated.mp4")], stdin=subprocess.PIPE)
    shown = [v["shown"] for v in s.added]
    searched = [v["shown"] for v in s.searches]
    begin, sent, canvas = first[0], 0, None
    try:
        item = first
        while item is not None:
            time, image, picture, frame = item
            # Hold the previous picture until this one is due.
            due = max(0, round((time - begin) * 30))
            if canvas is not None:
                while sent < due:
                    encoder.stdin.write(canvas)
                    sent += 1
            i, j = bisect_right(shown, time), bisect_right(searched, time)
            canvas = compose(s, time, image, picture, frame, s.added[i - 1] if i else None, s.searches[j - 1] if j else None, area, size)
            item = next(source, None)
        for _ in range(15):
            encoder.stdin.write(canvas)
    except BrokenPipeError:
        pass
    finally:
        source.close()
        try:
            encoder.stdin.close()
        except BrokenPipeError:
            pass
        failed = encoder.wait()
    if failed:
        print(f"{s.folder.name}: the annotated video couldn't be written.", file=sys.stderr)
        return None
    return "annotated.mp4"


def compose(s, time, image, picture, frame, view, search, area, size):
    canvas = Image.new("RGB", size, "#10151d")
    scene = Image.new("RGB", area)
    if picture is None:
        scene.paste(image.resize((area[0], round(image.height * area[0] / image.width))))
    else:
        image, corner = turned(image, picture, (0, 0, *area))
        scene.paste(image, corner)
        ink = Ink(scene, picture)
        if frame is not None and picture.transform is not None:
            drawn(ink, frame)
        overlay(ink, s, view, search)
    canvas.paste(scene, (0, 0))
    panel(canvas, s, time, frame, view, search, area[0] + 18)
    return canvas.tobytes()


def drawn(ink, frame):
    """What the app itself drew, in display pixels."""
    p, c = ink.picture, frame["shot"]
    for ax, ay, bx, by, opacity in frame["replay"].get("lines", []):
        ends = np.array([[ax / c.width, ay / c.height, 1], [bx / c.width, by / c.height, 1]]) @ p.transform.T
        x, y = ends[:, 0] * p.width, ends[:, 1] * p.height
        if p.turns == 1:
            x, y = y, p.width - x
        elif p.turns == 2:
            x, y = p.width - x, p.height - y
        elif p.turns == 3:
            x, y = p.height - y, x
        shade = round(90 + 120 * min(1, opacity))
        ink.draw.line([(x[0] * p.scale + p.left, y[0] * p.scale + p.top), (x[1] * p.scale + p.left, y[1] * p.scale + p.top)],
                      fill=(shade, shade, shade))


def panel(canvas, s, time, frame, view, search, left):
    draw, y = ImageDraw.Draw(canvas), 16

    def write(text, size=18, color="white", bold=False, gap=6):
        nonlocal y
        f, line = font(size, bold), ""
        for word in str(text).split():
            if line and draw.textlength(f"{line} {word}", font=f) > canvas.width - left - 12:
                draw.text((left, y), line, font=f, fill=color)
                y += size + 4
                line = word
            else:
                line = f"{line} {word}".strip()
        draw.text((left, y), line, font=f, fill=color)
        y += size + gap

    write(f"{s.at(time):.2f} s", 28, bold=True, gap=10)
    if frame is not None:
        write(s.phase(frame), 22, ONCE, bold=True)
        write(frame["replay"].get("status") or frame.get("status") or "", 17, "#c7d2df", gap=12)
        tracking = frame.get("tracking") or "unknown"
        write(f"Tracking: {tracking}", color="white" if tracking in ("normal", "unknown") else REFUSED)
    r = view["replay"] if view else {}
    write(f"Views: {r.get('samples', 0)} of {s.header.get('mostViews', 60)}", color=REFUSED if r.get("dark") else "white")
    if r.get("dark"):
        write("This view is dark", color=REFUSED)
    if frame is not None:
        write(f"Sideways: {1000 * frame['sideways']:.0f} mm, {frame['places']} places")
        if frame["speed"] is not None:
            write(f"Moving {1000 * frame['speed']:.0f} mm/s, turning {math.degrees(frame['spin']):.0f}°/s", 16, "#c7d2df")
        if frame.get("exposure"):
            write(f"Exposure {1000 * frame['exposure']:.1f} ms", 16, "#c7d2df", gap=14)
    write(f"Upright edges: {r.get('edgeCount', 0)}", color=EDGE)
    write(f"Confirmed walls: {len(r.get('walls', []))}", color=WALL, gap=14)
    if search is not None:
        write(f"Closest refusals, view {search.get('id', '?')}", 17, REFUSED, bold=True)
        for c in s.ranked(search)[:3]:
            write(words(c["check"], c["value"], c["limit"]), 15, "#ffb3b3", gap=8)


# Program

def review(folder, binary, video):
    out = folder.with_name(folder.name + ".review")
    done = subprocess.run([str(binary), str(folder), str(out)], capture_output=True, text=True)
    if done.returncode:
        print(f"{folder.name}: the replay failed. {done.stderr.strip()}", file=sys.stderr)
        return None
    s = Scan(folder)
    causes = diagnose(s)
    timeline(s)
    files = ["timeline.csv", "replay.jsonl"]
    path = folder / "views.bin"
    file = open(path, "rb") if path.is_file() else None
    try:
        files.append(contact_sheet(s, file))
        if video:
            files.append(annotate(s, file))
    finally:
        if file:
            file.close()
    summary(s, causes, [f for f in files if f])
    print(f"{folder.name}: {causes[0][1]}. {causes[0][2]}\n  {out / 'summary.md'}", flush=True)
    return s, causes


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("recordings", nargs="+", help="recordings, or folders that contain them")
    parser.add_argument("--no-video", action="store_true", help="leave out the annotated video, which takes longest")
    parser.add_argument("--replay", type=Path, help="use this replay program instead of building the current one")
    args = parser.parse_args()
    found = recordings(args.recordings)
    if not found:
        sys.exit(1)
    video = not args.no_video
    if video and not (shutil.which("ffmpeg") and shutil.which("ffprobe")):
        print("FFmpeg isn't installed, so there will be no annotated video.", file=sys.stderr)
        video = False
    if args.replay is None:
        build()
    results = [r for r in (review(f, (args.replay or REPLAY).resolve(), video) for f in found) if r]
    if len(results) > 1:
        print("\n" + table([["Recording", "Cause", "Ended", "Seconds", "Views", "Sideways mm", "ms per view", "Dark", "Untracked", "Dropped video",
                             "Walls", "Lawn", "Replay"]] + [[
            s.folder.name, causes[0][1], s.end.get("reason", "cut short"), f"{s.duration:.1f}", len(s.added), f"{1000 * s.sideways:.0f}",
            "?" if s.view_ms is None else f"{s.view_ms:.0f}", s.dark, f"{100 * s.untracked:.0f}%", s.video_use["dropped"], len(s.measured),
            f"{s.spot['clear']:.1f} m" if s.spot else "none",
            "differs" if s.result.get("firstDifference") else "incomplete" if s.result.get("problems") else "same",
        ] for s, causes in results]))
    sys.exit(0 if len(results) == len(found) else 1)


if __name__ == "__main__":
    main()
