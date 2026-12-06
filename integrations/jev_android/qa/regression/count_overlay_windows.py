#!/usr/bin/env python3
"""Count actually visible overlay windows in Android dumpsys output."""
from __future__ import annotations

import sys


def main() -> int:
    text = sys.stdin.read()
    blocks = text.split("  Window #")[1:]
    count = sum(
        "package=com.goutoujunshi.chat appop=SYSTEM_ALERT_WINDOW" in block
        and "isVisible=true" in block
        for block in blocks
    )
    print(count)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
