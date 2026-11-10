#!/usr/bin/env python3
"""Drive a Grindr++ clone through spoofed coordinates and map grid distances.

The tool is intentionally host-side and dependency-free. It uses adb only; it
does not call Grindr endpoints or invent server APIs. Coordinates are written to
the Manager's forced-location file, then the clone is force-stopped and launched
so the module re-reads them at init.

See docs/lab/grid-distance-mapping.md for the method, operational definition of
"first available", and the device results.

Examples:
  python tools/lab/grid_distance_mapping.py run \
      --serial ZY22KG2HBG \
      --center 45.4642,9.1900 \
      --step 0.01 \
      --pattern 5point \
      --settle 20 --throttle 25 \
      --out tmp-grid-lab/razr-26161

  python tools/lab/grid_distance_mapping.py analyze \
      --out tmp-grid-lab/razr-26161 --first-n 24 --columns 3 --rows 3
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import re
import statistics
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable, Sequence

from grid_lab_analysis import (
    DEFAULT_ASSOCIATION_WINDOW_MS,
    CleanHoldoutCase,
    HoldoutCase,
    Observation,
    Snapshot,
    TwoPointResult,
    anonymize_profile,
    build_snapshot,
    evaluate_clean_holdout,
    evaluate_holdout,
    haversine_m,
    label_map,
    load_session,
    pair_observations,
    parse_distance_text,
    summarize,
    summarize_clean_holdout,
    summarize_holdout,
    triangulate_snapshots,
    two_point_pairs,
    two_point_snapshots,
)

ADB = os.environ.get("ADB", "adb")
DEFAULT_MANAGER_PACKAGE = "dev.fatter.gpp.morphe"
DEFAULT_PACKAGE = "com.grindrapp.android.plus"


@dataclass
class Coordinate:
    label: str
    lat: float
    lon: float


@dataclass
class RunSettings:
    first_n: int
    columns: int
    rows: int
    anonymize: bool
    include_names: bool


class AdbError(RuntimeError):
    pass


class Device:
    def __init__(self, serial: str, dry_run: bool = False) -> None:
        self.serial = serial
        self.dry_run = dry_run

    def _base(self) -> list[str]:
        return [ADB, "-s", self.serial]

    def run(
        self,
        *args: str,
        check: bool = True,
        timeout: int = 120,
        capture: bool = True,
    ) -> subprocess.CompletedProcess[str]:
        command = self._base() + list(args)
        if self.dry_run:
            print("DRY-RUN:", " ".join(command))
            return subprocess.CompletedProcess(command, 0, "", "")
        try:
            result = subprocess.run(
                command,
                check=False,
                text=True,
                capture_output=capture,
                timeout=timeout,
            )
        except FileNotFoundError as exc:
            raise AdbError(f"adb not found: {ADB}") from exc
        except subprocess.TimeoutExpired as exc:
            raise AdbError(f"adb timed out: {' '.join(command)}") from exc
        if check and result.returncode != 0:
            raise AdbError(
                f"adb failed ({result.returncode}): {' '.join(command)}\n"
                f"{result.stderr.strip() or result.stdout.strip()}"
            )
        return result

    def shell(self, command: str, check: bool = True, timeout: int = 60) -> str:
        return self.run("shell", command, check=check, timeout=timeout).stdout.strip()

    def push(self, local: Path | str, remote: str) -> None:
        self.run("push", str(local), remote, timeout=180)

    def pull(self, remote: str, local: Path | str) -> None:
        Path(local).parent.mkdir(parents=True, exist_ok=True)
        self.run("pull", remote, str(local), timeout=180)

    def pull_via_run_as(self, package: str, remote: str, local: Path | str) -> bool:
        """Read an app-private/external file via `run-as` (debuggable builds)."""
        if self.dry_run:
            return False
        destination = Path(local)
        destination.parent.mkdir(parents=True, exist_ok=True)
        command = self._base() + ["exec-out", "run-as", package, "cat", remote]
        try:
            with destination.open("wb") as handle:
                result = subprocess.run(
                    command,
                    stdout=handle,
                    stderr=subprocess.PIPE,
                    timeout=180,
                )
        except (FileNotFoundError, subprocess.TimeoutExpired):
            return False
        return result.returncode == 0 and destination.is_file()

    def exists(self, remote: str) -> bool:
        if self.dry_run:
            return False
        return self.shell(f"test -e '{remote}' && echo yes || echo no") == "yes"

    def mkdir(self, remote: str) -> None:
        self.shell(f"mkdir -p '{remote}'")

    def remove(self, remote: str) -> None:
        self.shell(f"rm -f '{remote}'", check=False)

    def read_text(self, remote: str) -> str | None:
        if self.dry_run:
            return None
        result = self.run("shell", f"cat '{remote}'", check=False)
        return result.stdout if result.returncode == 0 else None

    def write_text(self, remote: str, text: str) -> None:
        if self.dry_run:
            print(f"DRY-RUN: write {remote} = {text!r}")
            return
        with tempfile.NamedTemporaryFile("w", encoding="utf-8", delete=False) as handle:
            handle.write(text)
            temp_path = Path(handle.name)
        try:
            self.push(temp_path, remote)
        finally:
            temp_path.unlink(missing_ok=True)

    def force_stop(self, package: str) -> None:
        self.shell(f"am force-stop {package}")

    def resolve_launcher(self, package: str) -> str | None:
        output = self.shell(
            f"cmd package resolve-activity --brief -c android.intent.category.LAUNCHER {package}",
            check=False,
        )
        for line in reversed(output.splitlines()):
            line = line.strip()
            if "/" in line and line.startswith(package):
                return line
        return None

    def launch(self, package: str) -> None:
        component = self.resolve_launcher(package)
        if component:
            self.shell(f"am start -W -n {component}", timeout=60)
        else:
            self.shell(
                f"monkey -p {package} -c android.intent.category.LAUNCHER 1",
                timeout=60,
            )

    def launch_nowait(self, package: str) -> None:
        """Start the launcher without waiting, so two devices start together."""
        component = self.resolve_launcher(package)
        if component:
            self.shell(f"am start -n {component}", timeout=60)
        else:
            self.shell(
                f"monkey -p {package} -c android.intent.category.LAUNCHER 1",
                timeout=60,
            )

    def current_focus(self) -> str:
        output = self.shell(
            "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", check=False
        )
        return output

    def wait_for_package(self, package: str, timeout: int = 45) -> bool:
        if self.dry_run:
            return False
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            focus = self.current_focus()
            if package in focus:
                return True
            time.sleep(2)
        return False

    def uiautomator_dump(self, remote: str) -> None:
        self.shell(f"uiautomator dump '{remote}'", check=False, timeout=60)

    def screencap(self, remote: str) -> None:
        self.shell(f"screencap -p '{remote}'", check=False, timeout=60)


class GridLab:
    def __init__(self, device: Device, package: str, manager_package: str) -> None:
        self.device = device
        self.package = package
        self.manager_package = manager_package
        self.root = f"/sdcard/Android/data/{package}/files/grid-lab"
        self.location_file = (
            f"/sdcard/Android/data/{manager_package}/files/{package}.location"
        )

    def enable(self) -> None:
        self.device.mkdir(self.root)
        self.device.write_text(f"{self.root}/enabled", "")
        # Android 16 external storage can keep shell-created files unreadable
        # by the host app. The lab is local-only, so relax permissions on the
        # marker directory. Failures are harmless on older devices.
        parent = os.path.dirname(self.root)
        self.device.shell(
            f"chmod 777 '{parent}' '{self.root}' 2>/dev/null; "
            f"chmod 666 '{self.root}/enabled' 2>/dev/null",
            check=False,
        )

    def disable(self) -> None:
        self.device.remove(f"{self.root}/enabled")

    def clear_sessions(self) -> None:
        self.device.shell(f"rm -f '{self.root}'/session-*.jsonl", check=False)

    def write_request(self, request: dict[str, Any]) -> None:
        self.device.write_text(f"{self.root}/request.json", json.dumps(request))
        self.device.shell(
            f"chmod 666 '{self.root}/request.json' 2>/dev/null", check=False
        )

    def session_path(self, run_id: str) -> str:
        return f"{self.root}/session-{run_id}.jsonl"

    def session_size(self, run_id: str) -> int:
        if self.device.dry_run:
            return 0
        output = self.device.shell(
            f"wc -c < '{self.session_path(run_id)}' 2>/dev/null || echo 0",
            check=False,
        )
        try:
            return int(output.strip().splitlines()[-1])
        except (ValueError, IndexError):
            return 0

    def session_lines(self, run_id: str) -> int:
        if self.device.dry_run:
            return 0
        output = self.device.shell(
            f"wc -l < '{self.session_path(run_id)}' 2>/dev/null || echo 0",
            check=False,
        )
        try:
            return int(output.strip().splitlines()[-1])
        except (ValueError, IndexError):
            return 0

    def pull_session(self, run_id: str, destination: Path) -> bool:
        remote = self.session_path(run_id)
        if not self.device.exists(remote):
            return False
        try:
            self.device.pull(remote, destination)
        except AdbError:
            if not self.device.pull_via_run_as(self.package, remote, destination):
                return False
        return destination.is_file()

    def set_location(self, lat: float, lon: float) -> None:
        self.device.write_text(self.location_file, f"{lat},{lon}")
        manager_dir = os.path.dirname(self.location_file)
        self.device.shell(
            f"chmod 777 '{manager_dir}' 2>/dev/null; "
            f"chmod 666 '{self.location_file}' 2>/dev/null",
            check=False,
        )

    def read_location(self) -> str | None:
        return self.device.read_text(self.location_file)

    def restore_location(self, original: str | None) -> None:
        if original is None:
            self.device.remove(self.location_file)
        else:
            self.device.write_text(self.location_file, original)
            self.device.shell(
                f"chmod 666 '{self.location_file}' 2>/dev/null", check=False
            )

    def wait_for_stable(
        self,
        run_id: str,
        min_events: int,
        stable_seconds: int,
        timeout: int,
    ) -> tuple[bool, int]:
        deadline = time.monotonic() + timeout
        last_size = -1
        stable_since: float | None = None
        while time.monotonic() < deadline:
            size = self.session_size(run_id)
            if size > 0 and size == last_size:
                if stable_since is None:
                    stable_since = time.monotonic()
                elif time.monotonic() - stable_since >= stable_seconds:
                    lines = self.session_lines(run_id)
                    if lines >= min_events:
                        return True, lines
            else:
                stable_since = None
                last_size = size
            time.sleep(2)
        return False, self.session_lines(run_id)


def utc_stamp() -> str:
    return datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S")


def parse_center(value: str) -> tuple[float, float]:
    parts = [part.strip() for part in value.split(",")]
    if len(parts) != 2:
        raise argparse.ArgumentTypeError("center must be 'lat,lon'")
    try:
        lat, lon = float(parts[0]), float(parts[1])
    except ValueError as exc:
        raise argparse.ArgumentTypeError("center must contain numbers") from exc
    if not (-90.0 <= lat <= 90.0 and -180.0 <= lon <= 180.0):
        raise argparse.ArgumentTypeError("center out of range")
    return lat, lon


def parse_bounds(value: str) -> tuple[float, float, float, float]:
    parts = [part.strip() for part in value.split(",")]
    if len(parts) != 4:
        raise argparse.ArgumentTypeError(
            "bounds must be 'lat_min,lon_min,lat_max,lon_max'"
        )
    try:
        lat_min, lon_min, lat_max, lon_max = (float(part) for part in parts)
    except ValueError as exc:
        raise argparse.ArgumentTypeError("bounds must contain numbers") from exc
    if not (-90.0 <= lat_min <= 90.0 and -90.0 <= lat_max <= 90.0):
        raise argparse.ArgumentTypeError("bounds latitude out of range")
    if not (-180.0 <= lon_min <= 180.0 and -180.0 <= lon_max <= 180.0):
        raise argparse.ArgumentTypeError("bounds longitude out of range")
    if lat_min >= lat_max or lon_min >= lon_max:
        raise argparse.ArgumentTypeError("bounds min must be lower than max")
    return lat_min, lon_min, lat_max, lon_max


def _sanitize_label(label: str) -> str:
    cleaned = re.sub(r"[^A-Za-z0-9_.-]+", "-", label).strip("-")
    return cleaned or "point"


def generate_coordinates(
    center_lat: float,
    center_lon: float,
    step: float,
    pattern: str,
    custom_offsets: str | None,
) -> list[Coordinate]:
    if custom_offsets:
        offsets: list[tuple[str, float, float]] = []
        for index, raw in enumerate(custom_offsets.split(";")):
            parts = [part.strip() for part in raw.split(",")]
            if len(parts) != 2:
                raise ValueError("--offsets entries must be 'dlat,dlon'")
            offsets.append((f"custom{index + 1:02d}", float(parts[0]), float(parts[1])))
    elif pattern == "5point":
        offsets = [
            ("center", 0.0, 0.0),
            ("north", step, 0.0),
            ("east", 0.0, step),
            ("south", -step, 0.0),
            ("west", 0.0, -step),
        ]
    elif pattern == "cross":
        offsets = [
            ("center", 0.0, 0.0),
            ("north1", step, 0.0),
            ("east1", 0.0, step),
            ("south1", -step, 0.0),
            ("west1", 0.0, -step),
            ("north2", 2 * step, 0.0),
            ("east2", 0.0, 2 * step),
            ("south2", -2 * step, 0.0),
            ("west2", 0.0, -2 * step),
        ]
    elif pattern == "3x3":
        offsets = [
            ("center", 0.0, 0.0),
            ("north", step, 0.0),
            ("east", 0.0, step),
            ("south", -step, 0.0),
            ("west", 0.0, -step),
            ("northeast", step, step),
            ("southeast", -step, step),
            ("southwest", -step, -step),
            ("northwest", step, -step),
        ]
    else:
        raise ValueError(f"unknown pattern: {pattern}")

    coordinates = []
    for label, dlat, dlon in offsets:
        lat = center_lat + dlat
        lon = center_lon + dlon
        if not (-90.0 <= lat <= 90.0 and -180.0 <= lon <= 180.0):
            raise ValueError(f"coordinate out of range for {label}")
        coordinates.append(
            Coordinate(_sanitize_label(label), round(lat, 7), round(lon, 7))
        )
    return coordinates


def _dismiss_known_dialogs(device: Device, ui_dir: Path, run_id: str) -> None:
    """Dismiss only known onboarding modals; never blindly close Grindr."""
    remote = f"/sdcard/grid-lab-{run_id}-pre.xml"
    device.uiautomator_dump(remote)
    if not device.exists(remote):
        return
    local = ui_dir / f"{run_id}-pre.xml"
    device.pull(remote, local)
    device.remove(remote)
    text = local.read_text(encoding="utf-8", errors="ignore")
    if "Age Verification Required" in text:
        raise RuntimeError(
            "Age verification dialog detected; choose a non-UK coordinate for this lab"
        )
    if "Welcome Traveler" in text or "Adjust Settings" in text:
        device.shell("input keyevent KEYCODE_BACK", check=False)
        time.sleep(2)

    # The clone can restore the last tab (Interest/Profile); the grid only builds
    # on Home. Tap the Home tab when it is present.
    try:
        root = ET.parse(local).getroot()
    except ET.ParseError:
        return
    for node in root.iter("node"):
        if node.get("content-desc") == "Home Tab":
            bounds = node.get("bounds") or ""
            match = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
            if match:
                x1, y1, x2, y2 = (int(value) for value in match.groups())
                device.shell(
                    f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}", check=False
                )
                time.sleep(2)
            break


def run_sequence(args: argparse.Namespace) -> Path:
    device = Device(args.serial, dry_run=args.dry_run)
    lab = GridLab(device, args.package, args.manager_package)
    coordinates = generate_coordinates(
        args.center[0], args.center[1], args.step, args.pattern, args.offsets
    )
    out_dir = Path(args.out)
    raw_dir = out_dir / "raw"
    ui_dir = out_dir / "ui"
    screens_dir = out_dir / "screens"
    for directory in (raw_dir, ui_dir, screens_dir):
        directory.mkdir(parents=True, exist_ok=True)

    original_location = lab.read_location()
    stamp = utc_stamp()
    print(f"Grid lab: {len(coordinates)} coordinates, output {out_dir}")

    manifest = {
        "created_at": datetime.now(timezone.utc).isoformat(),
        "package": args.package,
        "manager_package": args.manager_package,
        "first_n": args.first_n,
        "columns": args.columns,
        "rows": args.rows,
        "runs": [],
    }
    (out_dir / "manifest.json").write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )

    lab.enable()
    lab.clear_sessions()
    try:
        for index, coordinate in enumerate(coordinates):
            run_id = f"{stamp}-{coordinate.label}"
            request = {
                "runId": run_id,
                "lat": coordinate.lat,
                "lon": coordinate.lon,
                "label": coordinate.label,
                "firstN": args.first_n,
                "columns": args.columns,
                "rows": args.rows,
            }
            print(
                f"[{index + 1}/{len(coordinates)}] {coordinate.label} "
                f"({coordinate.lat:.6f}, {coordinate.lon:.6f})"
            )
            manifest["runs"].append(
                {
                    "sequence": index + 1,
                    "runId": run_id,
                    "label": coordinate.label,
                    "lat": coordinate.lat,
                    "lon": coordinate.lon,
                }
            )
            (out_dir / "manifest.json").write_text(
                json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
            )
            lab.write_request(request)
            lab.set_location(coordinate.lat, coordinate.lon)
            settled = False
            lines = 0
            for attempt in range(args.relaunch_retries + 1):
                device.force_stop(args.package)
                device.launch(args.package)
                focused = device.wait_for_package(
                    args.package, timeout=args.launch_timeout
                )
                if not focused:
                    print("  warning: clone did not reach foreground; relaunching")
                    device.launch(args.package)
                    focused = device.wait_for_package(
                        args.package, timeout=args.launch_timeout
                    )
                if not args.no_dismiss_dialogs and focused:
                    _dismiss_known_dialogs(device, ui_dir, run_id)
                if args.settle > 0:
                    time.sleep(args.settle)
                settled, lines = lab.wait_for_stable(
                    run_id,
                    min_events=args.min_events,
                    stable_seconds=args.stable_seconds,
                    timeout=args.max_wait,
                )
                if settled:
                    break
                if attempt < args.relaunch_retries:
                    print(
                        f"  no stable capture; relaunch {attempt + 1}/{args.relaunch_retries}"
                    )
            if settled:
                print(f"  captured {lines} event lines")
            else:
                print(f"  warning: no stable capture (last line count: {lines})")

            destination = raw_dir / f"{run_id}.jsonl"
            if not lab.pull_session(run_id, destination):
                destination.write_text("", encoding="utf-8")
                print("  warning: session file missing")

            if args.ui_dump:
                ui_remote = f"/sdcard/grid-lab-{run_id}.xml"
                device.uiautomator_dump(ui_remote)
                ui_local = ui_dir / f"{run_id}.xml"
                if device.exists(ui_remote):
                    device.pull(ui_remote, ui_local)
                    device.remove(ui_remote)
            if args.screenshots:
                screen_remote = f"/sdcard/grid-lab-{run_id}.png"
                device.screencap(screen_remote)
                screen_local = screens_dir / f"{run_id}.png"
                if device.exists(screen_remote):
                    device.pull(screen_remote, screen_local)
                    device.remove(screen_remote)

            if index + 1 < len(coordinates) and args.throttle > 0:
                print(f"  throttle {args.throttle}s")
                time.sleep(args.throttle)
    finally:
        lab.restore_location(original_location)
        if not args.keep_marker:
            lab.disable()
        device.force_stop(args.package)

    if not args.skip_analyze:
        analyze_outputs(
            out_dir,
            first_n=args.first_n,
            columns=args.columns,
            rows=args.rows,
            anonymize=not args.no_anonymize,
            include_names=args.include_names,
        )
    return out_dir


def _read_raw_sessions(
    raw_dir: Path,
    first_n: int,
    columns: int,
    rows: int,
    order: dict[str, int] | None = None,
    metadata: dict[str, dict[str, Any]] | None = None,
) -> list[Snapshot]:
    snapshots: list[Snapshot] = []
    paths = sorted(raw_dir.rglob("*.jsonl"))
    if order:
        paths.sort(key=lambda path: order.get(path.stem, 10_000))
    for path in paths:
        session = load_session(str(path))
        meta = (metadata or {}).get(session.run_id, {})
        if session.device_id is None:
            parent = path.parent
            session.device_id = parent.name if parent != raw_dir else None
        if meta.get("deviceId"):
            session.device_id = str(meta["deviceId"])
        if meta.get("windowId"):
            session.window_id = str(meta["windowId"])
        if meta.get("clockSkewMs") is not None:
            try:
                session.clock_skew_ms = int(meta["clockSkewMs"])
            except (TypeError, ValueError):
                pass
        snapshot = build_snapshot(
            session,
            first_n=first_n,
            columns=columns,
            rows=rows,
        )
        if snapshot is not None:
            snapshots.append(snapshot)
    return snapshots


@dataclass
class PairWindow:
    label: str
    lat_a: float
    lon_a: float
    lat_b: float
    lon_b: float


def parse_pair_spec(value: str) -> list[PairWindow]:
    windows: list[PairWindow] = []
    for index, raw in enumerate(value.split(";")):
        raw = raw.strip()
        if not raw:
            continue
        parts = raw.split(":")
        if len(parts) != 3:
            raise ValueError("--pairs entries must be 'label:latA,lonA:latB,lonB'")
        label = _sanitize_label(parts[0])
        try:
            lat_a, lon_a = (float(item) for item in parts[1].split(","))
            lat_b, lon_b = (float(item) for item in parts[2].split(","))
        except ValueError as exc:
            raise ValueError("--pairs coordinates must be numeric") from exc
        for lat, lon in ((lat_a, lon_a), (lat_b, lon_b)):
            if not (-90.0 <= lat <= 90.0 and -180.0 <= lon <= 180.0):
                raise ValueError(
                    f"coordinate out of range in --pairs entry {index + 1}"
                )
        windows.append(PairWindow(label, lat_a, lon_a, lat_b, lon_b))
    if not windows:
        raise ValueError("--pairs produced no windows")
    return windows


def parse_window_prefixes(value: str | None) -> tuple[str, ...]:
    """Split a comma-separated list of window-label prefixes."""
    return tuple(part.strip() for part in str(value or "").split(",") if part.strip())


def generate_pair_windows(args: argparse.Namespace) -> list[PairWindow]:
    if args.pairs:
        return parse_pair_spec(args.pairs)
    baselines = [
        float(item.strip()) for item in str(args.baselines).split(",") if item.strip()
    ]
    if not baselines:
        baselines = [0.01]
    if args.center is None:
        raise ValueError("--center is required when --pairs is not used")
    center_lat, center_lon = args.center
    windows: list[PairWindow] = []
    for baseline in baselines:
        if baseline <= 0.0:
            raise ValueError("--baselines values must be positive")
        for repeat in range(max(1, args.repeat)):
            half = baseline / 2.0
            if args.axis == "lat":
                lat_a, lon_a = center_lat - half, center_lon
                lat_b, lon_b = center_lat + half, center_lon
            else:
                lat_a, lon_a = center_lat, center_lon - half
                lat_b, lon_b = center_lat, center_lon + half
            for lat, lon in ((lat_a, lon_a), (lat_b, lon_b)):
                if not (-90.0 <= lat <= 90.0 and -180.0 <= lon <= 180.0):
                    raise ValueError("generated coordinate out of range")
            windows.append(
                PairWindow(
                    label=f"baseline-{baseline:g}-r{repeat + 1}",
                    lat_a=round(lat_a, 7),
                    lon_a=round(lon_a, 7),
                    lat_b=round(lat_b, 7),
                    lon_b=round(lon_b, 7),
                )
            )
    return windows


def _wait_for_pair_stable(
    labs: Sequence[tuple[GridLab, str]],
    min_events: int,
    stable_seconds: int,
    timeout: int,
) -> dict[str, tuple[bool, int]]:
    if any(lab.device.dry_run for lab, _ in labs):
        return {run_id: (False, 0) for _, run_id in labs}
    deadline = time.monotonic() + timeout
    last_sizes = {run_id: -1 for _, run_id in labs}
    stable_since: dict[str, float | None] = {run_id: None for _, run_id in labs}
    result = {run_id: (False, 0) for _, run_id in labs}
    while time.monotonic() < deadline:
        all_stable = True
        for lab, run_id in labs:
            size = lab.session_size(run_id)
            if size > 0 and size == last_sizes[run_id]:
                if stable_since[run_id] is None:
                    stable_since[run_id] = time.monotonic()
                elif time.monotonic() - stable_since[run_id] >= stable_seconds:
                    lines = lab.session_lines(run_id)
                    result[run_id] = (lines >= min_events, lines)
                    if lines < min_events:
                        all_stable = False
                else:
                    all_stable = False
            else:
                stable_since[run_id] = None
                last_sizes[run_id] = size
                all_stable = False
        if all_stable and all(settled for settled, _ in result.values()):
            break
        time.sleep(2)
    for lab, run_id in labs:
        settled, lines = result[run_id]
        if not settled:
            result[run_id] = (False, lab.session_lines(run_id))
    return result


def _read_session_header(path: Path) -> dict[str, Any]:
    if not path.is_file():
        return {}
    try:
        with path.open(encoding="utf-8", errors="ignore") as handle:
            for line in handle:
                line = line.strip()
                if not line:
                    continue
                try:
                    raw = json.loads(line)
                except ValueError:
                    continue
                if isinstance(raw, dict) and raw.get("type") == "session":
                    return raw
    except OSError:
        return {}
    return {}


def run_pair_sequence(args: argparse.Namespace) -> Path:
    """Run two clients on a shared coordinate window and capture both sessions."""
    device_a = Device(args.serial_a, dry_run=args.dry_run)
    device_b = Device(args.serial_b, dry_run=args.dry_run)
    lab_a = GridLab(device_a, args.package_a, args.manager_package_a)
    lab_b = GridLab(device_b, args.package_b, args.manager_package_b)
    windows = generate_pair_windows(args)

    out_dir = Path(args.out)
    raw_a = out_dir / "raw" / args.device_id_a
    raw_b = out_dir / "raw" / args.device_id_b
    ui_dir = out_dir / "ui"
    screens_dir = out_dir / "screens"
    for directory in (raw_a, raw_b, ui_dir, screens_dir):
        directory.mkdir(parents=True, exist_ok=True)

    original_a = lab_a.read_location()
    original_b = lab_b.read_location()
    stamp = utc_stamp()
    manifest: dict[str, Any] = {
        "created_at": datetime.now(timezone.utc).isoformat(),
        "mode": "two-device",
        "devices": [
            {
                "id": args.device_id_a,
                "serial": args.serial_a,
                "package": args.package_a,
                "managerPackage": args.manager_package_a,
            },
            {
                "id": args.device_id_b,
                "serial": args.serial_b,
                "package": args.package_b,
                "managerPackage": args.manager_package_b,
            },
        ],
        "settings": {
            "firstN": args.first_n,
            "columns": args.columns,
            "rows": args.rows,
            "axis": args.axis,
            "baselines": args.baselines,
            "repeat": args.repeat,
            "throttleSeconds": args.throttle,
            "maxTimeDeltaMs": int(args.max_time_delta * 1000),
        },
        "windows": [],
        "runs": [],
    }
    (out_dir / "manifest.json").write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )
    print(f"Two-client grid lab: {len(windows)} windows, output {out_dir}")

    lab_a.enable()
    lab_b.enable()
    lab_a.clear_sessions()
    lab_b.clear_sessions()
    sequence = 0
    try:
        for index, window in enumerate(windows):
            window_id = f"{stamp}-{window.label}"
            run_a = f"{window_id}-{args.device_id_a}"
            run_b = f"{window_id}-{args.device_id_b}"
            host_started_ms = int(time.time() * 1000)
            request_a = {
                "runId": run_a,
                "lat": window.lat_a,
                "lon": window.lon_a,
                "label": f"{window.label}-A",
                "firstN": args.first_n,
                "columns": args.columns,
                "rows": args.rows,
                "deviceId": args.device_id_a,
                "windowId": window_id,
                "hostStartedAtMs": host_started_ms,
            }
            request_b = {
                "runId": run_b,
                "lat": window.lat_b,
                "lon": window.lon_b,
                "label": f"{window.label}-B",
                "firstN": args.first_n,
                "columns": args.columns,
                "rows": args.rows,
                "deviceId": args.device_id_b,
                "windowId": window_id,
                "hostStartedAtMs": host_started_ms,
            }
            print(
                f"[{index + 1}/{len(windows)}] {window.label}: "
                f"A=({window.lat_a:.6f}, {window.lon_a:.6f}) "
                f"B=({window.lat_b:.6f}, {window.lon_b:.6f})"
            )
            lab_a.write_request(request_a)
            lab_b.write_request(request_b)
            lab_a.set_location(window.lat_a, window.lon_a)
            lab_b.set_location(window.lat_b, window.lon_b)
            device_a.force_stop(args.package_a)
            device_b.force_stop(args.package_b)
            device_a.launch_nowait(args.package_a)
            launch_a_ms = int(time.time() * 1000)
            device_b.launch_nowait(args.package_b)
            launch_b_ms = int(time.time() * 1000)
            focused_a = device_a.wait_for_package(
                args.package_a, timeout=args.launch_timeout
            )
            focused_b = device_b.wait_for_package(
                args.package_b, timeout=args.launch_timeout
            )
            if not focused_a:
                print("  warning: device A did not reach foreground")
            if not focused_b:
                print("  warning: device B did not reach foreground")
            if not args.no_dismiss_dialogs:
                if focused_a:
                    _dismiss_known_dialogs(device_a, ui_dir, f"{run_a}-pre")
                if focused_b:
                    _dismiss_known_dialogs(device_b, ui_dir, f"{run_b}-pre")
            if args.settle > 0:
                time.sleep(args.settle)
            states = _wait_for_pair_stable(
                [(lab_a, run_a), (lab_b, run_b)],
                min_events=args.min_events,
                stable_seconds=args.stable_seconds,
                timeout=args.max_wait,
            )
            run_records = []
            for device, lab, package, run_id, device_id, lat, lon, launch_ms in (
                (
                    device_a,
                    lab_a,
                    args.package_a,
                    run_a,
                    args.device_id_a,
                    window.lat_a,
                    window.lon_a,
                    launch_a_ms,
                ),
                (
                    device_b,
                    lab_b,
                    args.package_b,
                    run_b,
                    args.device_id_b,
                    window.lat_b,
                    window.lon_b,
                    launch_b_ms,
                ),
            ):
                destination = (
                    raw_a if device is device_a else raw_b
                ) / f"{run_id}.jsonl"
                if not lab.pull_session(run_id, destination):
                    destination.write_text("", encoding="utf-8")
                    print(f"  warning: {device_id} session file missing")
                header = _read_session_header(destination)
                header_ts = header.get("ts")
                clock_skew = (
                    int(header_ts) - host_started_ms
                    if isinstance(header_ts, (int, float))
                    else None
                )
                settled, lines = states[run_id]
                print(
                    f"  {device_id}: {'stable' if settled else 'incomplete'} "
                    f"({lines} lines, observed offset {clock_skew} ms)"
                )
                run_records.append(
                    {
                        "deviceId": device_id,
                        "runId": run_id,
                        "label": f"{window.label}-{'A' if device is device_a else 'B'}",
                        "lat": lat,
                        "lon": lon,
                        "headerTs": header_ts,
                        "clockSkewMs": clock_skew,
                        "startedAtHostMs": host_started_ms,
                        "launchAtHostMs": launch_ms,
                        "settled": settled,
                        "eventLines": lines,
                    }
                )
                if args.ui_dump:
                    remote = f"/sdcard/grid-lab-{run_id}.xml"
                    device.uiautomator_dump(remote)
                    local = ui_dir / f"{device_id}-{run_id}.xml"
                    if device.exists(remote):
                        device.pull(remote, local)
                        device.remove(remote)
                if args.screenshots:
                    remote = f"/sdcard/grid-lab-{run_id}.png"
                    device.screencap(remote)
                    local = screens_dir / f"{device_id}-{run_id}.png"
                    if device.exists(remote):
                        device.pull(remote, local)
                        device.remove(remote)
                sequence += 1
                manifest["runs"].append(
                    {
                        "sequence": sequence,
                        "runId": run_id,
                        "label": f"{window.label}-{'A' if device is device_a else 'B'}",
                        "lat": lat,
                        "lon": lon,
                        "deviceId": device_id,
                        "windowId": window_id,
                        "clockSkewMs": clock_skew,
                    }
                )
            manifest["windows"].append(
                {
                    "windowId": window_id,
                    "label": window.label,
                    "latA": window.lat_a,
                    "lonA": window.lon_a,
                    "latB": window.lat_b,
                    "lonB": window.lon_b,
                    "startedAtHostMs": host_started_ms,
                    "complete": all(record["settled"] for record in run_records),
                    "runs": run_records,
                }
            )
            (out_dir / "manifest.json").write_text(
                json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
            )
            if index + 1 < len(windows) and args.throttle > 0:
                print(f"  throttle {args.throttle}s")
                time.sleep(args.throttle)
    finally:
        lab_a.restore_location(original_a)
        lab_b.restore_location(original_b)
        if not args.keep_marker:
            lab_a.disable()
            lab_b.disable()
        device_a.force_stop(args.package_a)
        device_b.force_stop(args.package_b)

    if not args.skip_analyze:
        analyze_outputs(
            out_dir,
            first_n=args.first_n,
            columns=args.columns,
            rows=args.rows,
            anonymize=not args.no_anonymize,
            include_names=args.include_names,
            max_time_delta_ms=int(args.max_time_delta * 1000),
            disambiguation=args.disambiguation,
            bounds=args.bounds,
            prior=args.prior,
            clean_pair_windows=parse_window_prefixes(args.pair_windows),
            clean_disambiguation_windows=parse_window_prefixes(
                args.disambiguation_windows
            ),
            clean_score_windows=parse_window_prefixes(args.score_windows),
            clean_disambiguation=args.clean_disambiguation,
        )
    return out_dir


def _median_or_none(values: Sequence[float]) -> float | None:
    return statistics.median(values) if values else None


def _format_m(value: float | None) -> str:
    if value is None:
        return "n/a"
    if value >= 1000.0:
        return f"{value / 1000.0:.2f} km"
    return f"{value:.0f} m"


def _format_fraction(value: float | None) -> str:
    return "n/a" if value is None else f"{value * 100:.0f}%"


def _write_observations(
    path: Path,
    snapshots: Sequence[Snapshot],
    settings: RunSettings,
) -> None:
    labels = label_map(snapshots)
    with path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        header = [
            "run_id",
            "label",
            "lat",
            "lon",
            "rank",
            "cell_row",
            "cell_col",
            "profile_key",
            "profile_label",
            "distance_m",
            "distance_text",
            "in_first_n",
            "in_viewport",
            "page_index",
            "first_seen_ts",
        ]
        if settings.include_names:
            header.insert(9, "display_name")
        writer.writerow(header)
        for snapshot in snapshots:
            for observation in snapshot.observations:
                key = (
                    anonymize_profile(observation.profile_key)
                    if settings.anonymize
                    else observation.profile_key
                )
                row = [
                    observation.run_id,
                    snapshot.label,
                    observation.lat,
                    observation.lon,
                    observation.rank,
                    observation.cell_row,
                    observation.cell_col,
                    key,
                    labels.get(observation.profile_key, ""),
                    observation.distance_m,
                    observation.distance_text,
                    observation.in_first_n,
                    observation.in_viewport,
                    observation.page_index,
                    observation.first_seen_ts,
                ]
                if settings.include_names:
                    row.insert(9, observation.display_name or "")
                writer.writerow(row)


def _write_triangulation(
    path: Path,
    snapshots: Sequence[Snapshot],
    settings: RunSettings,
) -> list[dict[str, Any]]:
    labels = label_map(snapshots)
    results = triangulate_snapshots(snapshots)
    rows = []
    with path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        header = [
            "profile_key",
            "profile_label",
            "obs_count",
            "est_lat",
            "est_lon",
            "residual_rms_m",
            "max_residual_m",
            "min_distance_m",
            "max_distance_m",
            "fuzzed_lat",
            "fuzzed_lon",
        ]
        if settings.include_names:
            header.insert(2, "display_name")
        writer.writerow(header)
        for result in results:
            key = (
                anonymize_profile(result.profile_key)
                if settings.anonymize
                else result.profile_key
            )
            row = [
                key,
                labels.get(result.profile_key, ""),
                result.obs_count,
                result.lat,
                result.lon,
                result.residual_rms_m,
                result.max_residual_m,
                result.min_distance_m,
                result.max_distance_m,
                result.fuzzed_lat,
                result.fuzzed_lon,
            ]
            if settings.include_names:
                row.insert(2, "")
            writer.writerow(row)
            rows.append(
                {
                    "profile_key": key,
                    "profile_label": labels.get(result.profile_key, ""),
                    "obs_count": result.obs_count,
                    "est_lat": result.lat,
                    "est_lon": result.lon,
                    "residual_rms_m": result.residual_rms_m,
                    "max_residual_m": result.max_residual_m,
                    "min_distance_m": result.min_distance_m,
                    "max_distance_m": result.max_distance_m,
                    "fuzzed_lat": result.fuzzed_lat,
                    "fuzzed_lon": result.fuzzed_lon,
                }
            )
    return rows


def _manifest_metadata(
    manifest: dict[str, Any],
) -> tuple[dict[str, dict[str, Any]], dict[str, int]]:
    metadata: dict[str, dict[str, Any]] = {}
    order: dict[str, int] = {}
    sequence = 0
    for entry in manifest.get("runs", []):
        run_id = entry.get("runId")
        if not isinstance(run_id, str):
            continue
        metadata[run_id] = entry
        entry_sequence = entry.get("sequence")
        if isinstance(entry_sequence, int):
            order[run_id] = entry_sequence
            sequence = max(sequence, entry_sequence)
        else:
            sequence += 1
            order[run_id] = sequence
    for window in manifest.get("windows", []):
        window_id = window.get("windowId")
        for entry in window.get("runs", []):
            run_id = entry.get("runId")
            if not isinstance(run_id, str):
                continue
            merged = dict(entry)
            if window_id:
                merged["windowId"] = window_id
            metadata[run_id] = merged
            if run_id not in order:
                sequence += 1
                order[run_id] = sequence
    return metadata, order


def _observation_ts(observation: Observation) -> int:
    if observation.ts_normalized is not None:
        return observation.ts_normalized
    return observation.first_seen_ts


def _two_point_rows(
    results: Sequence[TwoPointResult],
    labels: dict[str, str],
    anonymize: bool,
) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    for result in results:
        fit = result.fit
        first = fit.candidates[0] if fit.candidates else None
        second = fit.candidates[1] if len(fit.candidates) > 1 else None
        chosen = result.chosen
        left_ts = _observation_ts(result.observer_a)
        right_ts = _observation_ts(result.observer_b)
        rows.append(
            {
                "profile_key": anonymize_profile(result.profile_key)
                if anonymize
                else result.profile_key,
                "profile_label": labels.get(result.profile_key, ""),
                "window_id": result.observer_a.window_id or "",
                "device_a": result.observer_a.device_id or "",
                "device_b": result.observer_b.device_id or "",
                "status": fit.status,
                "baseline_m": fit.baseline_m,
                "along_m": fit.along_m,
                "offset_m": fit.offset_m,
                "spread_m": fit.spread_m,
                "candidate_a_lat": first.lat if first else None,
                "candidate_a_lon": first.lon if first else None,
                "candidate_b_lat": second.lat if second else None,
                "candidate_b_lon": second.lon if second else None,
                "chosen_side": chosen.side if chosen else None,
                "chosen_lat": chosen.lat if chosen else None,
                "chosen_lon": chosen.lon if chosen else None,
                "disambiguation": result.disambiguation.method,
                "residual_rms_m": fit.residual_rms_m,
                "max_residual_m": fit.max_residual_m,
                "gap_m": fit.gap_m,
                "time_delta_ms": abs(left_ts - right_ts),
            }
        )
    return rows


def _write_two_point(path: Path, rows: Sequence[dict[str, Any]]) -> None:
    header = [
        "profile_key",
        "profile_label",
        "window_id",
        "device_a",
        "device_b",
        "status",
        "baseline_m",
        "along_m",
        "offset_m",
        "spread_m",
        "candidate_a_lat",
        "candidate_a_lon",
        "candidate_b_lat",
        "candidate_b_lon",
        "chosen_side",
        "chosen_lat",
        "chosen_lon",
        "disambiguation",
        "residual_rms_m",
        "max_residual_m",
        "gap_m",
        "time_delta_ms",
    ]
    with path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=header)
        writer.writeheader()
        for row in rows:
            writer.writerow({key: row.get(key) for key in header})


def _holdout_rows(
    cases: Sequence[HoldoutCase],
    labels: dict[str, str],
    anonymize: bool,
) -> list[dict[str, Any]]:
    rows = []
    for case in cases:
        rows.append(
            {
                "profile_key": anonymize_profile(case.profile_key)
                if anonymize
                else case.profile_key,
                "profile_label": labels.get(case.profile_key, ""),
                "held_out_run_id": case.held_out_run_id,
                "fit_run_ids": "|".join(case.fit_run_ids),
                "baseline_m": case.baseline_m,
                "spread_m": case.spread_m,
                "status": case.status,
                "disambiguation": case.disambiguation_method,
                "chosen_error_m": case.chosen_error_m,
                "oracle_error_m": case.oracle_error_m,
                "worst_error_m": case.worst_error_m,
                "lm_error_m": case.lm_error_m,
                "lm3_error_m": case.lm3_error_m,
            }
        )
    return rows


def _write_holdout(path: Path, rows: Sequence[dict[str, Any]]) -> None:
    header = [
        "profile_key",
        "profile_label",
        "held_out_run_id",
        "fit_run_ids",
        "baseline_m",
        "spread_m",
        "status",
        "disambiguation",
        "chosen_error_m",
        "oracle_error_m",
        "worst_error_m",
        "lm_error_m",
        "lm3_error_m",
    ]
    with path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=header)
        writer.writeheader()
        for row in rows:
            writer.writerow({key: row.get(key) for key in header})


def _clean_holdout_rows(
    cases: Sequence[CleanHoldoutCase],
    labels: dict[str, str],
    anonymize: bool,
) -> list[dict[str, Any]]:
    rows = []
    for case in cases:
        rows.append(
            {
                "profile_key": anonymize_profile(case.profile_key)
                if anonymize
                else case.profile_key,
                "profile_label": labels.get(case.profile_key, ""),
                "pair_run_ids": "|".join(case.pair_run_ids),
                "disambiguation_run_id": case.disambiguation_run_id or "",
                "scored_run_id": case.scored_run_id,
                "baseline_m": case.baseline_m,
                "spread_m": case.spread_m,
                "status": case.status,
                "disambiguation": case.disambiguation_method,
                "off_baseline_m": case.off_baseline_m,
                "disambiguation_separation_m": case.disambiguation_separation_m,
                "chosen_side": case.chosen_side,
                "chosen_error_m": case.chosen_error_m,
                "oracle_error_m": case.oracle_error_m,
                "worst_error_m": case.worst_error_m,
                "lm_error_m": case.lm_error_m,
                "lm3_error_m": case.lm3_error_m,
                "chosen_to_lm_m": case.chosen_to_lm_m,
            }
        )
    return rows


def _write_clean_holdout(path: Path, rows: Sequence[dict[str, Any]]) -> None:
    header = [
        "profile_key",
        "profile_label",
        "pair_run_ids",
        "disambiguation_run_id",
        "scored_run_id",
        "baseline_m",
        "spread_m",
        "status",
        "disambiguation",
        "off_baseline_m",
        "disambiguation_separation_m",
        "chosen_side",
        "chosen_error_m",
        "oracle_error_m",
        "worst_error_m",
        "lm_error_m",
        "lm3_error_m",
        "chosen_to_lm_m",
    ]
    with path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=header)
        writer.writeheader()
        for row in rows:
            writer.writerow({key: row.get(key) for key in header})


def _write_report(
    path: Path,
    snapshots: Sequence[Snapshot],
    summary: dict[str, Any],
    triangulation: Sequence[dict[str, Any]],
    settings: RunSettings,
    out_dir: Path,
    two_point: Sequence[dict[str, Any]] = (),
    holdout: dict[str, Any] | None = None,
    association: dict[str, Any] | None = None,
    mode: str = "single-device",
    clean_holdout: dict[str, Any] | None = None,
    clean_cases: Sequence[dict[str, Any]] = (),
) -> None:
    labels = label_map(snapshots)
    lines: list[str] = []
    lines.append("# Grid distance mapping — generated report")
    lines.append("")
    lines.append(f"Generated: {datetime.now(timezone.utc).isoformat()}")
    lines.append(f"Source: `{out_dir}`")
    lines.append("")
    lines.append("## Method")
    lines.append("")
    lines.append(
        "Spoofed coordinates were written to the Manager forced-location file, the "
        "clone was force-stopped and relaunched, and the module observer captured "
        "`ProfileItemData` (profileId + distanceMeters + fuzzed coordinates), "
        "`CascadeProfileItemUiModel` (grid order/cell) and `CascadeProfileLocation` "
        "(fallback). The only server call is the existing v4 location update used by "
        "the in-app teleport command; no other endpoint is invented."
    )
    lines.append("")
    lines.append("## Operational definition")
    lines.append("")
    lines.append(
        f"First available = first {settings.first_n} profile cells in observed "
        f"cascade order; viewport = first {settings.columns * settings.rows} cells "
        f"({settings.columns} columns x {settings.rows} rows)."
    )
    lines.append("")
    overlaps = [
        run["overlap_previous"]
        for run in summary["runs"]
        if run.get("overlap_previous") is not None
    ]
    residuals = [item["residual_rms_m"] for item in triangulation]
    lines.append("## Summary")
    lines.append("")
    lines.append("| metric | value |")
    lines.append("|---|---|")
    lines.append(f"| runs | {len(summary['runs'])} |")
    lines.append(f"| mode | {mode} |")
    lines.append(f"| unique profiles | {summary['unique_profiles']} |")
    lines.append(
        f"| first-N boundary median | {_format_m(summary['thresholds']['first_n_boundary_median_m'])} |"
    )
    lines.append(
        f"| first-N boundary range | {_format_m(summary['thresholds']['first_n_boundary_min_m'])} – "
        f"{_format_m(summary['thresholds']['first_n_boundary_max_m'])} |"
    )
    lines.append(
        f"| entry / exit events | {sum(len(run['entries']) for run in summary['runs'])} / "
        f"{sum(len(run['exits']) for run in summary['runs'])} |"
    )
    lines.append(f"| overlap median | {_format_fraction(_median_or_none(overlaps))} |")
    lines.append(f"| triangulated profiles | {len(triangulation)} |")
    lines.append(
        f"| residual <= 150 m | {sum(1 for value in residuals if value <= 150.0)} |"
    )
    lines.append(f"| residual median | {_format_m(_median_or_none(residuals))} |")
    lines.append("")
    lines.append("## Runs")
    lines.append("")
    lines.append(
        "| run | label | lat | lon | profiles | first-N known | first-N max (known) | "
        "unknown first-N | all min | all max | distance-sorted | overlap prev |"
    )
    lines.append("|---|---|---|---|---|---|---|---|---|---|---|---|")
    for run in summary["runs"]:
        lines.append(
            "| {run_id} | {label} | {lat:.6f} | {lon:.6f} | {profile_count} | "
            "{first_n_known}/{first_n} | {first_n_max} | {first_n_unknown} | "
            "{all_min} | {all_max} | {monotonic} | {overlap} |".format(
                run_id=run["run_id"],
                label=run["label"],
                lat=run["lat"],
                lon=run["lon"],
                profile_count=run["profile_count"],
                first_n_known=run.get("first_n_known_count", 0),
                first_n=run.get("first_n", 0),
                first_n_max=_format_m(run["first_n_max_distance_m"]),
                first_n_unknown=run.get("first_n_unknown_count", 0),
                all_min=_format_m(run["all_min_distance_m"]),
                all_max=_format_m(run["all_max_distance_m"]),
                monotonic=_format_fraction(run["distance_monotonic_fraction"]),
                overlap=_format_fraction(run["overlap_previous"]),
            )
        )
    lines.append("")
    lines.append("## Entry / exit")
    lines.append("")
    lines.append("| run | entries | exit distances |")
    lines.append("|---|---|---|")
    for run in summary["runs"]:
        entries = (
            ", ".join(
                f"{labels.get(item['profile_key'], item['profile_key'])} "
                f"({_format_m(item['distance_m'])})"
                for item in run["entries"]
            )
            or "—"
        )
        exits = (
            ", ".join(
                f"{labels.get(item['profile_key'], item['profile_key'])} "
                f"({_format_m(item['distance_m'])})"
                for item in run["exits"]
            )
            or "—"
        )
        lines.append(f"| {run['label']} | {entries} | {exits} |")
    lines.append("")
    lines.append("## Thresholds")
    lines.append("")
    thresholds = summary["thresholds"]
    lines.append("| metric | value |")
    lines.append("|---|---|")
    for key, label in (
        ("first_n_boundary_min_m", "first-N boundary min"),
        ("first_n_boundary_median_m", "first-N boundary median"),
        ("first_n_boundary_max_m", "first-N boundary max"),
        ("entry_distance_min_m", "entry distance min"),
        ("entry_distance_median_m", "entry distance median"),
        ("entry_distance_max_m", "entry distance max"),
        ("exit_distance_min_m", "exit distance min"),
        ("exit_distance_median_m", "exit distance median"),
        ("exit_distance_max_m", "exit distance max"),
    ):
        lines.append(f"| {label} | {_format_m(thresholds.get(key))} |")
    lines.append("")
    lines.append("## Triangulation")
    lines.append("")
    if triangulation:
        lines.append(
            "| profile | observations | est lat | est lon | residual RMS | max residual |"
        )
        lines.append("|---|---|---|---|---|---|")
        for item in triangulation:
            lines.append(
                f"| {item['profile_label']} | {item['obs_count']} | "
                f"{item['est_lat']:.6f} | {item['est_lon']:.6f} | "
                f"{_format_m(item['residual_rms_m'])} | {_format_m(item['max_residual_m'])} |"
            )
    else:
        lines.append(
            "No profile had at least three distinct distance observations; "
            "multilateration requires >= 3 non-collinear coordinates."
        )
    lines.append("")
    lines.append("## Two-point triangulation (two observers)")
    lines.append("")
    if two_point:
        statuses = sorted({row["status"] for row in two_point})
        chosen_count = sum(1 for row in two_point if row.get("chosen_side") is not None)
        ambiguous_count = sum(
            1 for row in two_point if row.get("disambiguation") == "ambiguous"
        )
        lines.append("| metric | value |")
        lines.append("|---|---|")
        lines.append(f"| profile/window pairs | {len(two_point)} |")
        for status in statuses:
            lines.append(
                f"| status `{status}` | {sum(1 for row in two_point if row['status'] == status)} |"
            )
        lines.append(f"| disambiguated | {chosen_count} |")
        lines.append(f"| still ambiguous | {ambiguous_count} |")
        lines.append(
            f"| median baseline | {_format_m(_median_or_none([row['baseline_m'] for row in two_point]))} |"
        )
        lines.append(
            f"| median mirror spread | {_format_m(_median_or_none([row['spread_m'] for row in two_point]))} |"
        )
        lines.append("")
        lines.append(
            "| profile | window | status | baseline | spread | chosen side | method | residual RMS |"
        )
        lines.append("|---|---|---|---|---|---|---|---|")
        for row in two_point[:30]:
            lines.append(
                f"| {row['profile_label']} | {row['window_id']} | {row['status']} | "
                f"{_format_m(row['baseline_m'])} | {_format_m(row['spread_m'])} | "
                f"{row.get('chosen_side') if row.get('chosen_side') is not None else '—'} | "
                f"{row['disambiguation']} | {_format_m(row.get('residual_rms_m'))} |"
            )
        if len(two_point) > 30:
            lines.append("")
            lines.append(f"Only the first 30 of {len(two_point)} rows are shown.")
    else:
        lines.append(
            "No profile had two usable observations on two different devices/windows. "
            "Two-point trilateration requires two known observers and two distances."
        )
    lines.append("")
    lines.append("## Held-out prediction (2-point vs 3+ point)")
    lines.append("")
    if holdout and holdout.get("cases"):
        lines.append(
            "The 2-point model is fitted on two observations and predicts the distance "
            "to a third, independent observation. The LM model is fitted on all "
            "remaining observations (or exactly three for the `lm_three` row). "
            "`oracle` is the best mirror candidate and `worst` the other one; the gap "
            "between them is the cost of the ambiguity. Without ground truth these "
            "are prediction-consistency errors, not absolute accuracy."
        )
        lines.append("")
        lines.append("| model | cases | RMSE | MAE | median |")
        lines.append("|---|---:|---:|---:|---:|")
        for key, label in (
            ("two_point_chosen", "2-point, disambiguated"),
            ("two_point_oracle", "2-point, oracle candidate"),
            ("two_point_worst", "2-point, worst candidate"),
            ("lm_remaining", "LM, all remaining observations"),
            ("lm_three", "LM, three remaining observations"),
        ):
            stats = holdout.get(key, {})
            lines.append(
                f"| {label} | {stats.get('count', 0)} | "
                f"{_format_m(stats.get('rmse_m'))} | {_format_m(stats.get('mae_m'))} | "
                f"{_format_m(stats.get('median_m'))} |"
            )
        lines.append("")
        lines.append(
            f"Paired cases: {holdout.get('paired_cases', 0)}; "
            f"2-point wins {holdout.get('paired_wins_two_point', 0)}, "
            f"loses {holdout.get('paired_losses_two_point', 0)}, "
            f"ties {holdout.get('paired_ties', 0)} "
            f"(tie tolerance {holdout.get('tie_tolerance_m', 1.0):g} m). "
            f"Median mirror spread {_format_m(holdout.get('spread_median_m'))}, "
            f"median baseline {_format_m(holdout.get('baseline_median_m'))}."
        )
    else:
        lines.append(
            "Not enough profiles had three or more distinct observations for a "
            "held-out comparison. Collect more windows or more common profiles."
        )
    lines.append("")
    if clean_holdout is not None:
        lines.append("## Clean disambiguation hold-out (non-circular)")
        lines.append("")
        lines.append(
            "The 2-point pair, the disambiguation observation and the scored "
            "observation come from different windows/roles. The third observation "
            "is used only to choose the mirror side; the scored observation is "
            "never passed to the disambiguation step. `chosen` is therefore an "
            "out-of-sample distance-prediction error, while `oracle`/`worst` bound "
            "the cost of the mirror ambiguity."
        )
        lines.append("")
        lines.append("| metric | value |")
        lines.append("|---|---:|")
        lines.append(f"| cases | {clean_holdout.get('cases', 0)} |")
        lines.append(f"| profiles | {clean_holdout.get('profiles', 0)} |")
        lines.append(f"| disambiguated | {clean_holdout.get('disambiguated', 0)} |")
        lines.append(f"| still ambiguous | {clean_holdout.get('ambiguous', 0)} |")
        lines.append(f"| no third observation | {clean_holdout.get('no_third', 0)} |")
        lines.append(
            f"| median off-baseline third observation | "
            f"{_format_m(clean_holdout.get('off_baseline_median_m'))} |"
        )
        lines.append(
            f"| median candidate separation at third | "
            f"{_format_m(clean_holdout.get('separation_median_m'))} |"
        )
        lines.append(
            f"| median pair spread | {_format_m(clean_holdout.get('spread_median_m'))} |"
        )
        lines.append(
            f"| median baseline | {_format_m(clean_holdout.get('baseline_median_m'))} |"
        )
        lines.append("")
        lines.append("| model | cases | RMSE | MAE | median |")
        lines.append("|---|---:|---:|---:|---:|")
        for key, label in (
            ("two_point_chosen", "2-point, chosen by third observation"),
            ("two_point_oracle", "2-point, oracle candidate"),
            ("two_point_worst", "2-point, worst candidate"),
            ("lm_remaining", "LM, pair + third observation"),
            ("lm_three", "LM, three observations"),
        ):
            stats = clean_holdout.get(key, {})
            lines.append(
                f"| {label} | {stats.get('count', 0)} | "
                f"{_format_m(stats.get('rmse_m'))} | {_format_m(stats.get('mae_m'))} | "
                f"{_format_m(stats.get('median_m'))} |"
            )
        lines.append("")
        lines.append(
            f"Paired cases: {clean_holdout.get('paired_cases', 0)}; "
            f"2-point wins {clean_holdout.get('paired_wins_two_point', 0)}, "
            f"loses {clean_holdout.get('paired_losses_two_point', 0)}, "
            f"ties {clean_holdout.get('paired_ties', 0)} "
            f"(tie tolerance {clean_holdout.get('tie_tolerance_m', 1.0):g} m). "
            f"Median chosen-to-LM position distance "
            f"{_format_m(clean_holdout.get('chosen_to_lm_median_m'))}."
        )
        if clean_cases:
            lines.append("")
            lines.append(
                "| profile | scored window | method | off-baseline | spread | chosen err | "
                "oracle err | LM err |"
            )
            lines.append("|---|---|---|---|---|---|---|---|")
            for row in list(clean_cases)[:30]:
                lines.append(
                    f"| {row.get('profile_label', '')} | {row.get('scored_run_id', '')} | "
                    f"{row.get('disambiguation', '')} | "
                    f"{_format_m(row.get('off_baseline_m'))} | "
                    f"{_format_m(row.get('spread_m'))} | "
                    f"{_format_m(row.get('chosen_error_m'))} | "
                    f"{_format_m(row.get('oracle_error_m'))} | "
                    f"{_format_m(row.get('lm_error_m'))} |"
                )
            if len(clean_cases) > 30:
                lines.append("")
                lines.append(
                    f"Only the first 30 of {len(clean_cases)} clean cases are shown."
                )
    lines.append("")
    if association:
        lines.append("## Association")
        lines.append("")
        lines.append("| metric | value |")
        lines.append("|---|---|")
        lines.append(f"| two-device pairs | {association.get('pairs', 0)} |")
        lines.append(
            f"| profiles with a pair | {association.get('paired_profiles', 0)} |"
        )
        lines.append(
            f"| profiles on one client only | {association.get('single_client_profiles', 0)} |"
        )
        lines.append(f"| windows | {association.get('windows', 0)} |")
        clock_offset = association.get("max_clock_offset_ms")
        lines.append(
            "| max observed clock offset | "
            + (f"{clock_offset:.0f} ms" if clock_offset is not None else "n/a")
            + " |"
        )
        lines.append("")
    lines.append("## Profile distance ranges")
    lines.append("")
    lines.append("| profile | observations | min | max | entry | exit |")
    lines.append("|---|---|---|---|---|---|")
    for key, stats in sorted(
        summary["profiles"].items(),
        key=lambda item: labels.get(item[0], item[0]),
    ):
        lines.append(
            f"| {labels.get(key, key)} | {stats['observations']} | "
            f"{_format_m(stats['min_distance_m'])} | {_format_m(stats['max_distance_m'])} | "
            f"{_format_m(stats.get('entry_distance_min_m'))} | "
            f"{_format_m(stats.get('exit_distance_min_m'))} |"
        )
    lines.append("")
    lines.append("## Notes")
    lines.append("")
    lines.append(
        "- Distances are Grindr's internal/fuzzed values; residual RMS is the "
        "multilateration error, not a claim of exact profile coordinates."
    )
    lines.append(
        "- `distance-sorted` is the fraction of adjacent grid items whose distance "
        "is non-decreasing. Below 100% means server rank is not pure distance sort."
    )
    lines.append(
        "- Raw captures may contain profile IDs/names and stay local; this report "
        "uses stable Pxx labels and hashed keys."
    )
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def analyze_outputs(
    out_dir: Path,
    first_n: int,
    columns: int,
    rows: int,
    anonymize: bool,
    include_names: bool,
    max_time_delta_ms: int = DEFAULT_ASSOCIATION_WINDOW_MS,
    disambiguation: str = "auto",
    bounds: tuple[float, float, float, float] | None = None,
    prior: tuple[float, float] | None = None,
    clean_pair_windows: Sequence[str] = (),
    clean_disambiguation_windows: Sequence[str] = (),
    clean_score_windows: Sequence[str] = (),
    clean_disambiguation: str = "heldout",
) -> dict[str, Any]:
    raw_dir = out_dir / "raw"
    if not raw_dir.is_dir():
        raise FileNotFoundError(f"raw directory not found: {raw_dir}")
    manifest: dict[str, Any] = {}
    manifest_path = out_dir / "manifest.json"
    if manifest_path.is_file():
        try:
            loaded = json.loads(manifest_path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                manifest = loaded
        except (OSError, ValueError):
            manifest = {}
    metadata, order = _manifest_metadata(manifest)
    snapshots = _read_raw_sessions(raw_dir, first_n, columns, rows, order, metadata)
    if not snapshots:
        raise ValueError(f"no parseable sessions in {raw_dir}")

    nested = any(path.parent != raw_dir for path in raw_dir.rglob("*.jsonl"))
    mode = (
        "two-device"
        if manifest.get("mode") == "two-device"
        else ("multi-device" if nested else "single-device")
    )

    settings = RunSettings(
        first_n=first_n,
        columns=columns,
        rows=rows,
        anonymize=anonymize,
        include_names=include_names,
    )
    summary = summarize(snapshots)
    labels = label_map(snapshots)

    # Anonymize profile keys in the JSON summary while keeping labels.
    profiles_out = []
    for key, stats in summary["profiles"].items():
        profiles_out.append(
            {
                "profile_key": anonymize_profile(key) if anonymize else key,
                "profile_label": labels.get(key, ""),
                "display_name": stats["display_name"] if include_names else None,
                "observations": stats["observations"],
                "min_distance_m": stats["min_distance_m"],
                "max_distance_m": stats["max_distance_m"],
                "first_run": stats["first_run"],
                "last_run": stats["last_run"],
                "entry_distance_min_m": stats.get("entry_distance_min_m"),
                "entry_distance_max_m": stats.get("entry_distance_max_m"),
                "exit_distance_min_m": stats.get("exit_distance_min_m"),
                "exit_distance_max_m": stats.get("exit_distance_max_m"),
            }
        )

    observations_path = out_dir / "observations.csv"
    triangulation_path = out_dir / "triangulation.csv"
    _write_observations(observations_path, snapshots, settings)
    triangulation = _write_triangulation(triangulation_path, snapshots, settings)

    pairs = pair_observations(
        snapshots,
        max_time_delta_ms=max_time_delta_ms,
        require_cross_device=mode != "single-device",
    )
    if mode == "single-device":
        two_results = two_point_snapshots(
            snapshots, bounds=bounds, prior=prior, method=disambiguation
        )
    else:
        two_results = two_point_pairs(
            pairs, bounds=bounds, prior=prior, method=disambiguation
        )
    holdout_method = "fuzzed" if disambiguation == "heldout" else disambiguation
    holdout_cases = evaluate_holdout(
        snapshots,
        disambiguation=holdout_method,
        max_time_delta_ms=max_time_delta_ms,
        bounds=bounds,
        prior=prior,
    )
    holdout_summary = summarize_holdout(holdout_cases)
    two_point_rows = _two_point_rows(two_results, labels, anonymize)
    holdout_rows = _holdout_rows(holdout_cases, labels, anonymize)
    _write_two_point(out_dir / "two_point.csv", two_point_rows)
    _write_holdout(out_dir / "holdout.csv", holdout_rows)

    window_labels: dict[str, str] = {}
    for window in manifest.get("windows", []):
        window_id = window.get("windowId")
        label = window.get("label")
        if isinstance(window_id, str) and isinstance(label, str):
            window_labels[window_id] = label

    clean_summary: dict[str, Any] | None = None
    clean_rows: list[dict[str, Any]] = []
    if clean_pair_windows or clean_disambiguation_windows or clean_score_windows:
        clean_cases = evaluate_clean_holdout(
            snapshots,
            disambiguation=clean_disambiguation,
            max_time_delta_ms=max_time_delta_ms,
            pair_window_prefixes=clean_pair_windows,
            disambiguation_window_prefixes=clean_disambiguation_windows,
            score_window_prefixes=clean_score_windows,
            bounds=bounds,
            prior=prior,
            window_labels=window_labels,
        )
        clean_summary = summarize_clean_holdout(clean_cases)
        clean_rows = _clean_holdout_rows(clean_cases, labels, anonymize)
        _write_clean_holdout(out_dir / "clean_holdout.csv", clean_rows)
    else:
        clean_cases = []

    paired_profiles = {pair.profile_key for pair in pairs}
    all_profiles = {
        observation.profile_key
        for snapshot in snapshots
        for observation in snapshot.observations
    }
    clock_offsets = []
    for entry in metadata.values():
        value = entry.get("clockSkewMs")
        if isinstance(value, (int, float)):
            clock_offsets.append(abs(float(value)))
    association = {
        "pairs": len(pairs),
        "paired_profiles": len(paired_profiles),
        "single_client_profiles": len(all_profiles - paired_profiles),
        "windows": len(
            {snapshot.window_id for snapshot in snapshots if snapshot.window_id}
        ),
        "max_clock_offset_ms": max(clock_offsets) if clock_offsets else None,
    }

    overlaps = [
        run["overlap_previous"]
        for run in summary["runs"]
        if run.get("overlap_previous") is not None
    ]
    residuals = [item["residual_rms_m"] for item in triangulation]
    aggregate = {
        "runs": len(summary["runs"]),
        "unique_profiles": summary["unique_profiles"],
        "first_n_boundary_min_m": summary["thresholds"]["first_n_boundary_min_m"],
        "first_n_boundary_median_m": summary["thresholds"]["first_n_boundary_median_m"],
        "first_n_boundary_max_m": summary["thresholds"]["first_n_boundary_max_m"],
        "entry_count": sum(len(run["entries"]) for run in summary["runs"]),
        "exit_count": sum(len(run["exits"]) for run in summary["runs"]),
        "overlap_median": _median_or_none(overlaps),
        "triangulated_profiles": len(triangulation),
        "triangulation_low_residual_count": sum(
            1 for value in residuals if value <= 150.0
        ),
        "triangulation_median_residual_m": _median_or_none(residuals),
        "two_point_pairs": len(two_point_rows),
        "two_point_ambiguous": sum(
            1 for row in two_point_rows if row.get("disambiguation") == "ambiguous"
        ),
        "two_point_median_spread_m": _median_or_none(
            [row["spread_m"] for row in two_point_rows]
        ),
        "holdout_cases": holdout_summary.get("cases", 0),
        "holdout_two_point_mae_m": holdout_summary.get("two_point_chosen", {}).get(
            "mae_m"
        ),
        "holdout_lm_mae_m": holdout_summary.get("lm_remaining", {}).get("mae_m"),
        "clean_holdout_cases": clean_summary.get("cases", 0) if clean_summary else 0,
        "clean_holdout_disambiguated": clean_summary.get("disambiguated", 0)
        if clean_summary
        else 0,
        "clean_holdout_ambiguous": clean_summary.get("ambiguous", 0)
        if clean_summary
        else 0,
        "clean_holdout_two_point_mae_m": (
            clean_summary.get("two_point_chosen", {}).get("mae_m")
            if clean_summary
            else None
        ),
        "clean_holdout_lm_mae_m": (
            clean_summary.get("lm_remaining", {}).get("mae_m")
            if clean_summary
            else None
        ),
    }
    summary_json = {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "source": str(out_dir),
        "mode": mode,
        "devices": manifest.get("devices", []),
        "settings": asdict(settings),
        "unique_profiles": summary["unique_profiles"],
        "aggregate": aggregate,
        "association": association,
        "runs": summary["runs"],
        "thresholds": summary["thresholds"],
        "profiles": profiles_out,
        "triangulation": triangulation,
        "two_point": two_point_rows,
        "holdout": {
            "summary": holdout_summary,
            "cases": holdout_rows,
        },
        "clean_holdout": {
            "summary": clean_summary,
            "cases": clean_rows,
        },
    }
    (out_dir / "summary.json").write_text(
        json.dumps(summary_json, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    _write_report(
        out_dir / "report.md",
        snapshots,
        summary,
        triangulation,
        settings,
        out_dir,
        two_point=two_point_rows,
        holdout=holdout_summary,
        association=association,
        mode=mode,
        clean_holdout=clean_summary,
        clean_cases=clean_rows,
    )
    print(
        f"Analyzed {len(snapshots)} runs, {summary['unique_profiles']} unique profiles, "
        f"{len(two_point_rows)} two-point pairs, {len(holdout_cases)} held-out cases, "
        f"{len(clean_cases)} clean held-out cases"
    )
    print(f"  {out_dir / 'summary.json'}")
    print(f"  {out_dir / 'observations.csv'}")
    print(f"  {out_dir / 'triangulation.csv'}")
    print(f"  {out_dir / 'two_point.csv'}")
    print(f"  {out_dir / 'holdout.csv'}")
    if clean_summary is not None:
        print(f"  {out_dir / 'clean_holdout.csv'}")
    print(f"  {out_dir / 'report.md'}")
    return summary_json


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)

    def add_common(sub: argparse.ArgumentParser, require_serial: bool = True) -> None:
        sub.add_argument(
            "--serial",
            required=require_serial,
            default="" if not require_serial else None,
            help="adb serial (e.g. ZY22KG2HBG); not needed for offline analyze",
        )
        sub.add_argument(
            "--package", default=DEFAULT_PACKAGE, help="Grindr clone package"
        )
        sub.add_argument(
            "--manager-package",
            default=DEFAULT_MANAGER_PACKAGE,
            help="Manager/Alloy package that owns the forced-location file",
        )
        sub.add_argument("--out", default=None, help="output directory")
        sub.add_argument("--first-n", type=int, default=24, help="first-N definition")
        sub.add_argument("--columns", type=int, default=3, help="grid columns")
        sub.add_argument("--rows", type=int, default=3, help="visible rows")
        sub.add_argument(
            "--include-names",
            action="store_true",
            help="include display names in CSV/report (local use only)",
        )
        sub.add_argument(
            "--no-anonymize",
            action="store_true",
            help="keep raw profile keys in CSV/summary",
        )

    run = subparsers.add_parser("run", help="drive coordinates and capture sessions")
    add_common(run)
    run.add_argument("--center", required=True, type=parse_center, help="lat,lon")
    run.add_argument("--step", type=float, default=0.01, help="degrees per grid step")
    run.add_argument(
        "--pattern",
        choices=("5point", "cross", "3x3"),
        default="5point",
        help="coordinate pattern",
    )
    run.add_argument(
        "--offsets",
        default=None,
        help="custom 'dlat,dlon;dlat,dlon' offsets (overrides --pattern)",
    )
    run.add_argument("--settle", type=int, default=20, help="unused compatibility flag")
    run.add_argument("--throttle", type=int, default=30, help="seconds between runs")
    run.add_argument("--stable-seconds", type=int, default=6)
    run.add_argument("--min-events", type=int, default=4)
    run.add_argument("--max-wait", type=int, default=75)
    run.add_argument("--launch-timeout", type=int, default=45)
    run.add_argument(
        "--relaunch-retries",
        type=int,
        default=1,
        help="relaunch once when the first pass produces no grid events",
    )
    run.add_argument(
        "--no-dismiss-dialogs",
        action="store_true",
        help="do not send BACK after launch (Welcome Traveler etc.)",
    )
    run.add_argument(
        "--ui-dump", action="store_true", help="also capture uiautomator XML"
    )
    run.add_argument(
        "--screenshots", action="store_true", help="also capture PNG screenshots"
    )
    run.add_argument(
        "--keep-marker", action="store_true", help="leave the lab marker active"
    )
    run.add_argument("--skip-analyze", action="store_true")
    run.add_argument("--dry-run", action="store_true")

    pair = subparsers.add_parser(
        "run-pair",
        help="drive two clients on shared coordinate windows and capture both sessions",
    )
    pair.add_argument("--serial-a", required=True, help="adb serial for client A")
    pair.add_argument("--serial-b", required=True, help="adb serial for client B")
    pair.add_argument("--package-a", default=DEFAULT_PACKAGE)
    pair.add_argument("--package-b", default=DEFAULT_PACKAGE)
    pair.add_argument("--manager-package-a", default=DEFAULT_MANAGER_PACKAGE)
    pair.add_argument("--manager-package-b", default=DEFAULT_MANAGER_PACKAGE)
    pair.add_argument("--device-id-a", default="a", help="stable label for client A")
    pair.add_argument("--device-id-b", default="b", help="stable label for client B")
    pair.add_argument(
        "--center",
        type=parse_center,
        default=None,
        help="midpoint lat,lon (required unless --pairs is used)",
    )
    pair.add_argument(
        "--baselines",
        default="0.01",
        help="comma-separated baseline lengths in degrees (default 0.01)",
    )
    pair.add_argument(
        "--axis",
        choices=("lat", "lon"),
        default="lon",
        help="axis along which the two clients are separated",
    )
    pair.add_argument(
        "--repeat",
        type=int,
        default=1,
        help="repeat each baseline N times (default 1)",
    )
    pair.add_argument(
        "--pairs",
        default=None,
        help="explicit 'label:latA,lonA:latB,lonB;...' windows (overrides --center/--baselines)",
    )
    pair.add_argument("--out", default=None, help="output directory")
    pair.add_argument("--first-n", type=int, default=24)
    pair.add_argument("--columns", type=int, default=3)
    pair.add_argument("--rows", type=int, default=3)
    pair.add_argument("--include-names", action="store_true")
    pair.add_argument("--no-anonymize", action="store_true")
    pair.add_argument("--settle", type=int, default=5)
    pair.add_argument("--throttle", type=int, default=30)
    pair.add_argument("--stable-seconds", type=int, default=6)
    pair.add_argument("--min-events", type=int, default=4)
    pair.add_argument("--max-wait", type=int, default=75)
    pair.add_argument("--launch-timeout", type=int, default=45)
    pair.add_argument("--no-dismiss-dialogs", action="store_true")
    pair.add_argument("--ui-dump", action="store_true")
    pair.add_argument("--screenshots", action="store_true")
    pair.add_argument("--keep-marker", action="store_true")
    pair.add_argument("--skip-analyze", action="store_true")
    pair.add_argument("--dry-run", action="store_true")
    pair.add_argument(
        "--max-time-delta",
        type=float,
        default=DEFAULT_ASSOCIATION_WINDOW_MS / 1000.0,
        help="fallback timestamp tolerance in seconds when window IDs are absent",
    )
    pair.add_argument(
        "--disambiguation",
        choices=("auto", "fuzzed", "bounds", "prior", "heldout"),
        default="auto",
    )
    pair.add_argument("--bounds", type=parse_bounds, default=None)
    pair.add_argument("--prior", type=parse_center, default=None)
    pair.add_argument(
        "--pair-windows",
        default="",
        help="comma-separated window-label prefixes for the clean 2-point pair",
    )
    pair.add_argument(
        "--disambiguation-windows",
        default="",
        help="window-label prefixes used only to choose the mirror side",
    )
    pair.add_argument(
        "--score-windows",
        default="",
        help="window-label prefixes used only for the clean held-out score",
    )
    pair.add_argument(
        "--clean-disambiguation",
        choices=("heldout", "auto", "fuzzed", "bounds", "prior"),
        default="heldout",
    )

    analyze = subparsers.add_parser("analyze", help="analyze existing raw sessions")
    add_common(analyze, require_serial=False)
    analyze.add_argument("--dry-run", action="store_true")
    analyze.add_argument(
        "--max-time-delta",
        type=float,
        default=DEFAULT_ASSOCIATION_WINDOW_MS / 1000.0,
        help="fallback timestamp tolerance in seconds when window IDs are absent",
    )
    analyze.add_argument(
        "--disambiguation",
        choices=("auto", "fuzzed", "bounds", "prior", "heldout"),
        default="auto",
    )
    analyze.add_argument("--bounds", type=parse_bounds, default=None)
    analyze.add_argument("--prior", type=parse_center, default=None)
    analyze.add_argument(
        "--pair-windows",
        default="",
        help="comma-separated window-label prefixes for the clean 2-point pair",
    )
    analyze.add_argument(
        "--disambiguation-windows",
        default="",
        help="window-label prefixes used only to choose the mirror side",
    )
    analyze.add_argument(
        "--score-windows",
        default="",
        help="window-label prefixes used only for the clean held-out score",
    )
    analyze.add_argument(
        "--clean-disambiguation",
        choices=("heldout", "auto", "fuzzed", "bounds", "prior"),
        default="heldout",
    )

    cleanup = subparsers.add_parser(
        "cleanup", help="remove lab marker and forced location"
    )
    cleanup.add_argument("--serial", required=True)
    cleanup.add_argument("--package", default=DEFAULT_PACKAGE)
    cleanup.add_argument("--manager-package", default=DEFAULT_MANAGER_PACKAGE)
    cleanup.add_argument("--dry-run", action="store_true")

    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.command == "run":
        out_dir = Path(args.out) if args.out else Path("tmp-grid-lab") / utc_stamp()
        args.out = str(out_dir)
        run_sequence(args)
        return 0
    if args.command == "run-pair":
        out_dir = Path(args.out) if args.out else Path("tmp-grid-lab") / utc_stamp()
        args.out = str(out_dir)
        run_pair_sequence(args)
        return 0
    if args.command == "analyze":
        out_dir = Path(args.out) if args.out else Path("tmp-grid-lab")
        analyze_outputs(
            out_dir,
            first_n=args.first_n,
            columns=args.columns,
            rows=args.rows,
            anonymize=not args.no_anonymize,
            include_names=args.include_names,
            max_time_delta_ms=int(args.max_time_delta * 1000),
            disambiguation=args.disambiguation,
            bounds=args.bounds,
            prior=args.prior,
            clean_pair_windows=parse_window_prefixes(args.pair_windows),
            clean_disambiguation_windows=parse_window_prefixes(
                args.disambiguation_windows
            ),
            clean_score_windows=parse_window_prefixes(args.score_windows),
            clean_disambiguation=args.clean_disambiguation,
        )
        return 0
    if args.command == "cleanup":
        device = Device(args.serial, dry_run=args.dry_run)
        lab = GridLab(device, args.package, args.manager_package)
        lab.disable()
        lab.restore_location(None)
        device.force_stop(args.package)
        print("Grid lab marker and forced location removed")
        return 0
    parser.error("unknown command")
    return 2


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (AdbError, ValueError, FileNotFoundError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        raise SystemExit(1)
