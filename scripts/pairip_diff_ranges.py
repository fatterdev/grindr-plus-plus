#!/usr/bin/env python3
"""Byte-range diff between two files (lab helper, no device)."""

from __future__ import annotations

import sys
from pathlib import Path


def ranges(a: bytes, b: bytes) -> list[tuple[int, int]]:
    n = min(len(a), len(b))
    out: list[tuple[int, int]] = []
    start = None
    for i in range(n):
        if a[i] != b[i]:
            if start is None:
                start = i
        elif start is not None:
            out.append((start, i))
            start = None
    if start is not None:
        out.append((start, n))
    return out


def main() -> int:
    if len(sys.argv) != 3:
        print("usage: diff_ranges.py <a> <b>", file=sys.stderr)
        return 2
    a = Path(sys.argv[1]).read_bytes()
    b = Path(sys.argv[2]).read_bytes()
    print(f"a={sys.argv[1]} {len(a)} bytes")
    print(f"b={sys.argv[2]} {len(b)} bytes")
    rs = ranges(a, b)
    total = sum(e - s for s, e in rs)
    print(
        f"diff ranges={len(rs)} total_bytes={total} ({100.0 * total / max(1, min(len(a), len(b))):.2f}%)"
    )
    for s, e in rs[:80]:
        print(f"  0x{s:08x}..0x{e:08x}  len=0x{e - s:x} ({e - s})")
    if len(rs) > 80:
        print(f"  ... +{len(rs) - 80} more")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
