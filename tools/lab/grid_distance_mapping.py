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
    Observation,
    Snapshot,
    anonymize_profile,
    build_snapshot,
    label_map,
    load_session,
    parse_distance_text,
    summarize,
    triangulate_snapshots,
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

    def current_focus(self) -> str:
        output = self.shell(
            "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", check=False
        )
        return output

    def wait_for_package(self, package: str, timeout: int = 45) -> bool:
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

    def disable(self) -> None:
        self.device.remove(f"{self.root}/enabled")

    def clear_sessions(self) -> None:
        self.device.shell(f"rm -f '{self.root}'/session-*.jsonl", check=False)

    def write_request(self, request: dict[str, Any]) -> None:
        self.device.write_text(f"{self.root}/request.json", json.dumps(request))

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
        self.device.pull(remote, destination)
        return destination.is_file()

    def set_location(self, lat: float, lon: float) -> None:
        self.device.write_text(self.location_file, f"{lat},{lon}")

    def read_location(self) -> str | None:
        return self.device.read_text(self.location_file)

    def restore_location(self, original: str | None) -> None:
        if original is None:
            self.device.remove(self.location_file)
        else:
            self.device.write_text(self.location_file, original)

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
) -> list[Snapshot]:
    snapshots: list[Snapshot] = []
    paths = sorted(raw_dir.glob("*.jsonl"))
    if order:
        paths.sort(key=lambda path: order.get(path.stem, 10_000))
    for path in paths:
        session = load_session(str(path))
        snapshot = build_snapshot(
            session,
            first_n=first_n,
            columns=columns,
            rows=rows,
        )
        if snapshot is not None:
            snapshots.append(snapshot)
    return snapshots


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


def _write_report(
    path: Path,
    snapshots: Sequence[Snapshot],
    summary: dict[str, Any],
    triangulation: Sequence[dict[str, Any]],
    settings: RunSettings,
    out_dir: Path,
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
) -> dict[str, Any]:
    raw_dir = out_dir / "raw"
    if not raw_dir.is_dir():
        raise FileNotFoundError(f"raw directory not found: {raw_dir}")
    order: dict[str, int] = {}
    manifest_path = out_dir / "manifest.json"
    if manifest_path.is_file():
        try:
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            for entry in manifest.get("runs", []):
                run_id = entry.get("runId")
                sequence = entry.get("sequence")
                if isinstance(run_id, str) and isinstance(sequence, int):
                    order[run_id] = sequence
        except (OSError, ValueError):
            order = {}
    snapshots = _read_raw_sessions(raw_dir, first_n, columns, rows, order)
    if not snapshots:
        raise ValueError(f"no parseable sessions in {raw_dir}")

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
    }
    summary_json = {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "source": str(out_dir),
        "settings": asdict(settings),
        "unique_profiles": summary["unique_profiles"],
        "aggregate": aggregate,
        "runs": summary["runs"],
        "thresholds": summary["thresholds"],
        "profiles": profiles_out,
        "triangulation": triangulation,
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
    )
    print(
        f"Analyzed {len(snapshots)} runs, {summary['unique_profiles']} unique profiles"
    )
    print(f"  {out_dir / 'summary.json'}")
    print(f"  {out_dir / 'observations.csv'}")
    print(f"  {out_dir / 'triangulation.csv'}")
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

    analyze = subparsers.add_parser("analyze", help="analyze existing raw sessions")
    add_common(analyze, require_serial=False)
    analyze.add_argument("--dry-run", action="store_true")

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
    if args.command == "analyze":
        out_dir = Path(args.out) if args.out else Path("tmp-grid-lab")
        analyze_outputs(
            out_dir,
            first_n=args.first_n,
            columns=args.columns,
            rows=args.rows,
            anonymize=not args.no_anonymize,
            include_names=args.include_names,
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
