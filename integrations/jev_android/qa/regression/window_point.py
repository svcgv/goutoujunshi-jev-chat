#!/usr/bin/env python3
"""Read a deterministic synthetic-app control point from dumpsys window state."""
from __future__ import annotations

import re
import sys
from pathlib import Path


def bubble(
    text: str, screen_width: int = 1080, screen_height: int = 2340
) -> tuple[int, int] | None:
    # Start from a real overlay record. A synthetic chat window also has a
    # package id and can look like an overlay if the match crosses entries.
    pattern = re.compile(
        r"\b[0-9a-f]+ com\.goutoujunshi\.chat, frame=\[Rect\((\d+), (\d+) - (\d+), (\d+)\)\]"
        r"(?:(?!\b[0-9a-f]+ (?:[\w.]+/)?[\w.]+/)?,).*?contentSize=(\d+)x(\d+)",
        re.S,
    )
    for match in pattern.finditer(text):
        x1, y1, x2, y2 = map(int, match.group(1, 2, 3, 4))
        if not (0 <= x1 < x2 <= screen_width and 0 <= y1 < y2 <= screen_height):
            continue
        cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
        # A chat bubble must sit on its outer vertical edge. The input field has
        # no overlay record, so this is a real system image rather than a stale
        # remote-control position from another app.
        if cx < screen_width * 0.2 and 0.04 < cy / screen_height < 0.94:
            return cx, cy
    return None


def panel_swipe(text: str) -> tuple[int, int, int] | None:
    pattern = re.compile(
        r"\b[0-9a-f]+ com\.goutoujunshi\.chat, frame=\[Rect\((\d+), (\d+) - (\d+), (\d+)\)\]"
        r".*?contentSize=(\d+)x(\d+)",
        re.S,
    )
    for match in pattern.finditer(text):
        x1, y1, x2, y2 = map(int, match.group(1, 2, 3, 4))
        width, height = map(int, match.group(5, 6))
        if width >= 600:
            x = (x1 + x2) // 2
            start_y = y1 + int((y2 - y1) * 0.82)
            end_y = y1 + int((y2 - y1) * 0.18)
            return int(x), int(start_y), int(end_y)
    return None


def ocr_point(text: str, needle: str, occurrence: int) -> tuple[int, int] | None:
    matches: list[tuple[int, int, int]] = []
    for line in text.splitlines():
        parts = line.split("\t")
        if len(parts) != 2 or needle not in parts[0]:
            continue
        x, y, w, h = (float(value) for value in parts[1].split(", "))
        center_x = round((x + w / 2) * 1080)
        center_y = round((1 - y - h / 2) * 2340)
        matches.append((center_y, center_x, center_y))
    if occurrence < 1 or occurrence > len(matches):
        return None
    _, center_x, center_y = sorted(matches)[occurrence - 1]
    return center_x, center_y


def main() -> int:
    if len(sys.argv) < 3 or sys.argv[1] not in {"bubble", "panel-swipe", "ocr"}:
        return 2
    text = Path(sys.argv[2]).read_text(encoding="utf-8", errors="replace")
    if sys.argv[1] == "bubble":
        point = bubble(text)
        if point is None:
            return 1
        print(*point)
        return 0
    if sys.argv[1] == "ocr":
        if len(sys.argv) != 5:
            return 2
        point = ocr_point(text, sys.argv[3], int(sys.argv[4]))
        if point is None:
            return 1
        print(*point)
        return 0
    swipe = panel_swipe(text)
    if swipe is None:
        return 1
    print(*swipe)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
