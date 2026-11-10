#!/usr/bin/env python3
"""Unit tests for tools/lab/grid_distance_mapping.py (stdlib unittest)."""

from __future__ import annotations

import json
import math
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from grid_distance_mapping import (  # noqa: E402
    _manifest_metadata,
    _read_raw_sessions,
    analyze_outputs,
    parse_bounds,
    parse_pair_spec,
)


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    radius = 6_371_008.8
    phi1, phi2 = math.radians(lat1), math.radians(lat2)
    d_phi = math.radians(lat2 - lat1)
    d_lambda = math.radians(lon2 - lon1)
    a = (
        math.sin(d_phi / 2.0) ** 2
        + math.cos(phi1) * math.cos(phi2) * math.sin(d_lambda / 2.0) ** 2
    )
    return 2.0 * radius * math.asin(min(1.0, math.sqrt(a)))


def write_session(
    path: Path,
    run_id: str,
    lat: float,
    lon: float,
    target: tuple[float, float],
    profile_ids: list[str],
    *,
    device_id: str | None = None,
    window_id: str | None = None,
    ts: int = 1_700_000_000_000,
    header_extra: dict | None = None,
) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    header = {
        "type": "session",
        "runId": run_id,
        "lat": lat,
        "lon": lon,
        "label": run_id,
        "ts": ts,
    }
    if device_id:
        header["deviceId"] = device_id
    if window_id:
        header["windowId"] = window_id
    if header_extra:
        header.update(header_extra)
    lines = [json.dumps(header)]
    seq = 0
    for profile_id in profile_ids:
        distance = haversine_m(lat, lon, *target)
        seq += 1
        lines.append(
            json.dumps(
                {
                    "type": "cascade_profile_data",
                    "runId": run_id,
                    "seq": seq,
                    "ts": ts + seq,
                    "profileId": profile_id,
                    "displayName": f"Profile {profile_id}",
                    "distance": round(distance, 1),
                    "fuzzedLat": target[0],
                    "fuzzedLon": target[1],
                }
            )
        )
        seq += 1
        lines.append(
            json.dumps(
                {
                    "type": "cascade_grid_item",
                    "runId": run_id,
                    "seq": seq,
                    "ts": ts + seq,
                    "uiId": int(profile_id),
                    "key": f"profile:{profile_id}",
                    "name": f"Profile {profile_id}",
                    "bottomText": f"{round(distance)} m",
                    "contentType": "profile-item",
                }
            )
        )
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


class MultiDeviceDatasetTest(unittest.TestCase):
    target = (45.4700, 9.1950)
    windows = [
        ("w1", 45.4642, 9.1900, 45.4642, 9.2000),
        ("w2", 45.4542, 9.1900, 45.4642, 9.2000),
    ]
    profiles = ["101", "102", "103", "104"]

    def _build(self, root: Path) -> None:
        runs = []
        for window_id, lat_a, lon_a, lat_b, lon_b in self.windows:
            for device_id, lat, lon in (
                ("a", lat_a, lon_a),
                ("b", lat_b, lon_b),
            ):
                run_id = f"{window_id}-{device_id}"
                write_session(
                    root / "raw" / device_id / f"session-{run_id}.jsonl",
                    run_id,
                    lat,
                    lon,
                    self.target,
                    self.profiles,
                    device_id=device_id,
                    window_id=window_id,
                )
                runs.append(
                    {
                        "sequence": len(runs) + 1,
                        "runId": run_id,
                        "label": f"{window_id}-{device_id}",
                        "lat": lat,
                        "lon": lon,
                        "deviceId": device_id,
                        "windowId": window_id,
                    }
                )
        manifest = {
            "mode": "two-device",
            "devices": [{"id": "a"}, {"id": "b"}],
            "windows": [
                {
                    "windowId": window_id,
                    "label": window_id,
                    "latA": lat_a,
                    "lonA": lon_a,
                    "latB": lat_b,
                    "lonB": lon_b,
                    "runs": [run for run in runs if run["windowId"] == window_id],
                }
                for window_id, lat_a, lon_a, lat_b, lon_b in self.windows
            ],
            "runs": runs,
        }
        (root / "manifest.json").write_text(
            json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
        )

    def test_nested_sessions_receive_device_and_window(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            self._build(root)
            manifest = json.loads((root / "manifest.json").read_text(encoding="utf-8"))
            metadata, order = _manifest_metadata(manifest)
            snapshots = _read_raw_sessions(root / "raw", 24, 3, 3, order, metadata)
            self.assertEqual(4, len(snapshots))
            self.assertEqual({"a", "b"}, {snapshot.device_id for snapshot in snapshots})
            self.assertEqual(
                {"w1", "w2"}, {snapshot.window_id for snapshot in snapshots}
            )
            self.assertEqual(
                {"a", "b"},
                {
                    observation.device_id
                    for snapshot in snapshots
                    for observation in snapshot.observations
                },
            )

    def test_analyze_outputs_writes_two_point_and_holdout(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            self._build(root)
            summary = analyze_outputs(
                root,
                first_n=24,
                columns=3,
                rows=3,
                anonymize=True,
                include_names=False,
            )
            self.assertEqual("two-device", summary["mode"])
            self.assertEqual(8, summary["association"]["pairs"])
            self.assertGreater(summary["aggregate"]["holdout_cases"], 0)
            self.assertTrue((root / "two_point.csv").is_file())
            self.assertTrue((root / "holdout.csv").is_file())
            self.assertIn(
                "Two-point triangulation",
                (root / "report.md").read_text(encoding="utf-8"),
            )
            two_point = (root / "two_point.csv").read_text(encoding="utf-8")
            self.assertIn("P01", two_point)
            # Raw profile IDs must not leak into the sanitized CSV.
            self.assertNotIn("101", two_point)

    def test_single_device_regression(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            observers = [
                ("run-1", 45.4642, 9.1900),
                ("run-2", 45.4742, 9.1900),
                ("run-3", 45.4642, 9.2000),
            ]
            for run_id, lat, lon in observers:
                write_session(
                    root / "raw" / f"session-{run_id}.jsonl",
                    run_id,
                    lat,
                    lon,
                    self.target,
                    ["201"],
                )
            summary = analyze_outputs(
                root,
                first_n=24,
                columns=3,
                rows=3,
                anonymize=True,
                include_names=False,
            )
            self.assertEqual("single-device", summary["mode"])
            self.assertEqual(1, summary["aggregate"]["triangulated_profiles"])
            self.assertTrue((root / "triangulation.csv").is_file())
            self.assertTrue((root / "two_point.csv").is_file())

    def test_legacy_manifest_runs_only(self):
        manifest = {
            "runs": [
                {"sequence": 1, "runId": "r1", "label": "center"},
                {"sequence": 2, "runId": "r2", "label": "north"},
            ]
        }
        metadata, order = _manifest_metadata(manifest)
        self.assertEqual(2, order["r2"])
        self.assertEqual("center", metadata["r1"]["label"])


class CleanPipelineTest(unittest.TestCase):
    target = (45.0100, 9.0050)
    windows = [
        ("pair-r1", 45.0, 9.0, 45.0, 9.01),
        ("disamb-n", 45.02, 9.005, None, None),
        ("holdout-s", 44.995, 9.0, None, None),
    ]

    def _build(self, root: Path) -> None:
        runs = []
        for window_id, lat_a, lon_a, lat_b, lon_b in self.windows:
            observers = [("a", lat_a, lon_a)]
            if lat_b is not None and lon_b is not None:
                observers.append(("b", lat_b, lon_b))
            for device_id, lat, lon in observers:
                run_id = f"{window_id}-{device_id}"
                write_session(
                    root / "raw" / device_id / f"session-{run_id}.jsonl",
                    run_id,
                    lat,
                    lon,
                    self.target,
                    ["301", "302"],
                    device_id=device_id,
                    window_id=window_id,
                )
                runs.append(
                    {
                        "sequence": len(runs) + 1,
                        "runId": run_id,
                        "label": f"{window_id}-{device_id}",
                        "lat": lat,
                        "lon": lon,
                        "deviceId": device_id,
                        "windowId": window_id,
                    }
                )
        manifest = {
            "mode": "two-device",
            "devices": [{"id": "a"}, {"id": "b"}],
            "windows": [
                {
                    "windowId": window_id,
                    "label": window_id,
                    "latA": lat_a,
                    "lonA": lon_a,
                    "latB": lat_b,
                    "lonB": lon_b,
                    "runs": [run for run in runs if run["windowId"] == window_id],
                }
                for window_id, lat_a, lon_a, lat_b, lon_b in self.windows
            ],
            "runs": runs,
        }
        (root / "manifest.json").write_text(
            json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
        )

    def test_clean_roles_pipeline(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            self._build(root)
            summary = analyze_outputs(
                root,
                first_n=24,
                columns=3,
                rows=3,
                anonymize=True,
                include_names=False,
                clean_pair_windows=("pair",),
                clean_disambiguation_windows=("disamb",),
                clean_score_windows=("holdout",),
                clean_disambiguation="heldout",
            )
            clean = summary["clean_holdout"]["summary"]
            self.assertIsNotNone(clean)
            self.assertGreaterEqual(clean["cases"], 1)
            self.assertGreaterEqual(clean["disambiguated"], 1)
            self.assertEqual(0, clean["ambiguous"])
            self.assertTrue((root / "clean_holdout.csv").is_file())
            self.assertIn(
                "Clean disambiguation hold-out",
                (root / "report.md").read_text(encoding="utf-8"),
            )
            csv_text = (root / "clean_holdout.csv").read_text(encoding="utf-8")
            self.assertIn("P01", csv_text)
            self.assertNotIn("301", csv_text)

    def test_clean_roles_are_optional(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            self._build(root)
            summary = analyze_outputs(
                root,
                first_n=24,
                columns=3,
                rows=3,
                anonymize=True,
                include_names=False,
            )
            self.assertIsNone(summary["clean_holdout"]["summary"])
            self.assertFalse((root / "clean_holdout.csv").is_file())


class PairSpecTest(unittest.TestCase):
    def test_parse_pair_spec(self):
        windows = parse_pair_spec("one:45.0,9.0:45.0,9.01;two:45.1,9.1:45.2,9.2")
        self.assertEqual(2, len(windows))
        self.assertEqual("one", windows[0].label)
        self.assertEqual(45.0, windows[0].lat_a)
        self.assertEqual(9.01, windows[0].lon_b)

    def test_parse_pair_spec_rejects_bad_input(self):
        with self.assertRaises(ValueError):
            parse_pair_spec("bad")
        with self.assertRaises(ValueError):
            parse_pair_spec("bad:1,2")

    def test_parse_bounds(self):
        self.assertEqual((1.0, 2.0, 3.0, 4.0), parse_bounds("1,2,3,4"))
        with self.assertRaises(Exception):
            parse_bounds("3,2,1,4")


if __name__ == "__main__":
    unittest.main()
