"""Measure changes in the landmark-to-marker offset in one local recording."""
import argparse
import csv
import math
import statistics

FIELDS = ["seconds", "width", "marker_x", "marker_y", "corner_x", "corner_y", "event"]


def measure(source):
    rows = csv.DictReader(source)
    if rows.fieldnames != FIELDS:
        raise ValueError(f"expected {','.join(FIELDS)}")
    errors = []
    returned = previous = None
    for row in rows:
        t, w, mx, my, x, y = (float(row[field]) for field in FIELDS[:-1])
        if (not all(math.isfinite(v) for v in (t, w, mx, my, x, y)) or
                min(t, mx, my, x, y) < 0 or max(mx, x) >= w or
                row["event"] not in ("", "return") or None in row):
            raise ValueError(f"invalid sample on line {rows.line_num}")
        if previous is None:
            start, width, dx, dy = t, w, mx - x, my - y
        elif w != width or t <= previous:
            raise ValueError("use one recording width and strictly increasing timestamps")
        previous = t
        error = math.hypot((mx - x) - dx, (my - y) - dy) * 1920 / w
        if row["event"] == "return":
            if returned is not None or not errors:
                raise ValueError("mark only the first visible frame after one pan")
            returned = error
        errors.append(error)
    if previous is None or previous - start < 60 or returned is None:
        raise ValueError("include at least 60 seconds and mark the first return")
    p95 = sorted(errors)[math.ceil(len(errors) * 0.95) - 1]
    return len(errors), previous - start, statistics.median(errors), p95, errors[-1], returned


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("samples", type=argparse.FileType("r"))
    args = parser.parse_args()
    try:
        count, duration, median, p95, drift, first = measure(args.samples)
    except (ValueError, TypeError, csv.Error) as exc:
        parser.error(str(exc))
    print(f"{count} visible samples over {duration:.2f} s, px at 1920 width")
    print(f"Median {median:.2f}  p95 {p95:.2f}  final drift {drift:.2f}  first return {first:.2f}")
