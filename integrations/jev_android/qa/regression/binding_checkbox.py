#!/usr/bin/env python3
"""Find the binding identity checkbox in a synthetic app's UI tree."""
from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET


def main() -> int:
    if len(sys.argv) != 2:
        return 2
    root = ET.parse(sys.argv[1]).getroot()
    for node in root.iter("node"):
        text = (node.get("text") or "") + (node.get("content-desc") or "")
        if not text.startswith("确认这是同一对象"):
            continue
        bounds = [int(v) for v in re.findall(r"-?\d+", node.get("bounds") or "")]
        if len(bounds) != 4:
            continue
        x1, y1, x2, y2 = bounds
        print(max(0, x1 - 55), (y1 + y2) // 2)
        return 0
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
