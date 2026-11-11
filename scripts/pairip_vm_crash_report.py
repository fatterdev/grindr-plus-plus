#!/usr/bin/env python3
"""Summarise a PairIP native crash from logcat/tombstone text.

Track F uses this to keep the 194910 and 187695 crash signatures comparable
without hand-copying registers.  It parses the Android crash_dump block:

    signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x...
    #00 pc 00000000000470f4  .../split_config.arm64_v8a.apk!libpairipcore.so (offset 0x140d000)
    x0 ... x1 ... x8 ... x13 ... x29 ...
    sp ... lr ... pc ...

and optionally searches a VM asset for the 8-byte little-endian x29 value
(194910 reads its pointer table straight out of ``assets/8aIgK4uyDE1ZHC20``).

Usage:
  python scripts/pairip_vm_crash_report.py tmp-grid-lab/.../logcat.txt \
      --asset tmp-grid-lab/.../8aIgK4uyDE1ZHC20.bin
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

SIGNAL_RE = re.compile(
    r"signal\s+(\d+)\s+\(([^)]+)\),\s+code\s+(\d+)\s+\(([^)]+)\),\s+"
    r"fault addr\s+(0x[0-9a-fA-F]+)"
)
FRAME_RE = re.compile(
    r"#00\s+pc\s+([0-9a-fA-F]+)\s+(.+?)(?:\s+\(offset\s+(0x[0-9a-fA-F]+)\))?\s*$"
)
REG_RE = re.compile(r"\b(x\d{1,2}|sp|lr|pc)\s+([0-9a-fA-F]{8,16})\b")


def parse_regs(lines: list[str]) -> dict[str, int]:
    regs: dict[str, int] = {}
    for line in lines:
        for name, value in REG_RE.findall(line):
            regs.setdefault(name, int(value, 16))
    return regs


def find_asset_hits(asset: Path, value: int) -> list[int]:
    data = asset.read_bytes()
    needle = value.to_bytes(8, "little", signed=False)
    hits: list[int] = []
    start = 0
    while True:
        idx = data.find(needle, start)
        if idx < 0:
            break
        hits.append(idx)
        start = idx + 1
    return hits


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path, help="logcat or tombstone text")
    parser.add_argument("--asset", type=Path, default=None, help="PairIP VM asset")
    parser.add_argument("--json", action="store_true", help="emit JSON")
    args = parser.parse_args()

    lines = args.log.read_text(encoding="utf-8", errors="replace").splitlines()
    signal = None
    frame = None
    for line in lines:
        if signal is None:
            m = SIGNAL_RE.search(line)
            if m:
                signal = {
                    "signal": int(m.group(1)),
                    "signal_name": m.group(2),
                    "code": int(m.group(3)),
                    "code_name": m.group(4),
                    "fault_addr": int(m.group(5), 16),
                }
        if frame is None:
            m = FRAME_RE.search(line)
            if m:
                frame = {
                    "pc": int(m.group(1), 16),
                    "module": m.group(2).strip(),
                    "map_offset": int(m.group(3), 16) if m.group(3) else None,
                }
        if signal and frame:
            break

    # Registers are spread over several lines; scan the whole crash block.
    block: list[str] = []
    capture = False
    for line in lines:
        if "F DEBUG" in line and "signal" in line:
            capture = True
        if capture:
            block.append(line)
        if capture and line.strip().startswith("backtrace:"):
            break
    regs = parse_regs(block)

    out: dict[str, object] = {"signal": signal, "frame": frame, "registers": regs}
    if args.asset and signal and regs.get("x29") is not None:
        out["asset_x29_hits"] = find_asset_hits(args.asset, regs["x29"])

    if args.json:
        print(json.dumps(out, indent=2))
        return 0

    if signal:
        print(
            f"signal {signal['signal']} ({signal['signal_name']}) "
            f"code {signal['code']} ({signal['code_name']}) "
            f"fault=0x{signal['fault_addr']:x}"
        )
    else:
        print("signal: not found")
    if frame:
        off = f" map_offset=0x{frame['map_offset']:x}" if frame["map_offset"] else ""
        print(f"#00 pc=0x{frame['pc']:x}{off} module={frame['module']}")
    else:
        print("#00: not found")
    for name in ("x0", "x1", "x8", "x9", "x10", "x11", "x13", "x29", "sp", "lr", "pc"):
        if name in regs:
            print(f"{name}=0x{regs[name]:x}")
    if "asset_x29_hits" in out:
        hits = out["asset_x29_hits"]
        print(f"x29 in asset: {[hex(h) for h in hits] if hits else 'not found'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
