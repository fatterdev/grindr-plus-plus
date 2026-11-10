#!/usr/bin/env python3
"""Unit tests for tools/lab/grid_lab_analysis.py (stdlib unittest)."""

from __future__ import annotations

import json
import math
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from grid_lab_analysis import (  # noqa: E402
    Event,
    Observation,
    Session,
    Snapshot,
    anonymize_profile,
    build_snapshot,
    haversine_m,
    label_map,
    parse_distance_text,
    parse_jsonl,
    summarize,
    triangulate,
)


def event_line(**overrides) -> str:
    payload = {
        "type": "cascade_grid_item",
        "runId": "run-1",
        "seq": 1,
        "ts": 1000,
        "uiId": 111,
        "key": "profile:111",
        "name": "Alpha",
        "bottomText": "500 m",
    }
    payload.update(overrides)
    return json.dumps(payload)


class DistanceTextTest(unittest.TestCase):
    def test_metric(self):
        self.assertEqual(parse_distance_text("500 m"), 500.0)
        self.assertEqual(parse_distance_text("1.2 km"), 1200.0)
        self.assertEqual(parse_distance_text("1,2 km"), 1200.0)
        self.assertEqual(parse_distance_text("1 km 200 m"), 1200.0)
        self.assertEqual(parse_distance_text("0 m"), 0.0)

    def test_imperial(self):
        self.assertAlmostEqual(parse_distance_text("1 mile"), 1609.344)
        self.assertAlmostEqual(parse_distance_text("1000 ft"), 304.8)

    def test_invalid(self):
        self.assertIsNone(parse_distance_text(None))
        self.assertIsNone(parse_distance_text(""))
        self.assertIsNone(parse_distance_text("nearby"))


class ParsingTest(unittest.TestCase):
    def test_parse_header_and_events(self):
        lines = [
            json.dumps({"type": "session", "runId": "run-1", "lat": 1.0, "lon": 2.0}),
            event_line(seq=1),
            event_line(
                seq=2, ui_id=222, key="profile:222", name="Beta", bottom_text="1 km"
            ),
            "not json",
            event_line(type="cascade_ui_data", seq=3, profile_id="111", distance=480.0),
        ]
        header, events = parse_jsonl(lines)
        self.assertIsNotNone(header)
        self.assertEqual("run-1", header["runId"])
        self.assertEqual(3, len(events))
        self.assertEqual("cascade_grid_item", events[0].type)
        self.assertEqual("cascade_ui_data", events[2].type)

    def test_event_requires_core_fields(self):
        self.assertIsNone(Event.from_dict({"type": "x", "runId": "r", "seq": 1}))
        self.assertIsNone(Event.from_dict({"type": "x", "runId": "r", "ts": 1}))
        self.assertIsNone(Event.from_dict({"runId": "r", "seq": 1, "ts": 1}))


class SnapshotTest(unittest.TestCase):
    def _session(self, events: list[Event]) -> Session:
        return Session(run_id="run-1", lat=45.0, lon=9.0, label="center", events=events)

    def test_merges_numeric_distance_and_grid_order(self):
        events = [
            Event(
                type="cascade_ui_data",
                run_id="run-1",
                seq=1,
                ts=100,
                profile_id="111",
                display_name="Alpha",
                distance=480.0,
                distance_text="480 m",
            ),
            Event(
                type="cascade_ui_data",
                run_id="run-1",
                seq=2,
                ts=101,
                profile_id="222",
                display_name="Beta",
                distance=900.0,
                distance_text="900 m",
            ),
            Event(
                type="cascade_grid_item",
                run_id="run-1",
                seq=3,
                ts=102,
                ui_id=111,
                key="profile:111",
                name="Alpha",
                bottom_text="480 m",
            ),
            Event(
                type="cascade_grid_item",
                run_id="run-1",
                seq=4,
                ts=103,
                ui_id=222,
                key="profile:222",
                name="Beta",
                bottom_text="900 m",
            ),
            Event(
                type="cascade_grid_item",
                run_id="run-1",
                seq=5,
                ts=104,
                ui_id=111,
                key="profile:111",
                name="Alpha",
                bottom_text="480 m",
            ),
        ]
        snapshot = build_snapshot(self._session(events), first_n=2, columns=3, rows=1)
        self.assertIsNotNone(snapshot)
        self.assertEqual(
            ["111", "222"], [item.profile_key for item in snapshot.observations]
        )
        self.assertEqual(480.0, snapshot.observations[0].distance_m)
        self.assertEqual(
            (0, 0),
            (snapshot.observations[0].cell_row, snapshot.observations[0].cell_col),
        )
        self.assertEqual(
            (0, 1),
            (snapshot.observations[1].cell_row, snapshot.observations[1].cell_col),
        )
        self.assertTrue(snapshot.observations[0].in_first_n)
        self.assertTrue(snapshot.observations[1].in_viewport)
        self.assertEqual(900.0, snapshot.first_n_max_distance_m)
        self.assertEqual(1.0, snapshot.distance_monotonic_fraction)

    def test_falls_back_to_ui_data_order(self):
        events = [
            Event(
                type="cascade_ui_data",
                run_id="run-1",
                seq=2,
                ts=101,
                profile_id="222",
                display_name="Beta",
                distance=200.0,
            ),
            Event(
                type="cascade_ui_data",
                run_id="run-1",
                seq=1,
                ts=100,
                profile_id="111",
                display_name="Alpha",
                distance=100.0,
            ),
        ]
        snapshot = build_snapshot(self._session(events), first_n=1, columns=3, rows=1)
        self.assertIsNotNone(snapshot)
        self.assertEqual(
            ["111", "222"], [item.profile_key for item in snapshot.observations]
        )
        self.assertTrue(snapshot.observations[0].in_first_n)
        self.assertFalse(snapshot.observations[1].in_first_n)

    def test_profile_location_events_drive_order_and_distance(self):
        events = [
            Event(
                type="cascade_profile_location",
                run_id="run-1",
                seq=1,
                ts=100,
                profile_id="111",
                display_name="Alpha",
                fuzzed_lat=45.4742,
                fuzzed_lon=9.1900,
            ),
            Event(
                type="cascade_profile_location",
                run_id="run-1",
                seq=2,
                ts=101,
                profile_id="222",
                display_name="Beta",
                fuzzed_lat=45.4642,
                fuzzed_lon=9.2000,
            ),
            Event(
                type="cascade_grid_item",
                run_id="run-1",
                seq=3,
                ts=102,
                ui_id=111,
                key="111_page1",
                name="Alpha",
            ),
            Event(
                type="cascade_grid_item",
                run_id="run-1",
                seq=4,
                ts=103,
                ui_id=222,
                key="222_page1",
                name="Beta",
            ),
        ]
        session = Session(
            run_id="run-1",
            lat=45.4642,
            lon=9.1900,
            label="center",
            events=events,
        )
        snapshot = build_snapshot(session, first_n=2, columns=3, rows=1)
        self.assertIsNotNone(snapshot)
        self.assertEqual(
            ["111", "222"], [item.profile_key for item in snapshot.observations]
        )
        self.assertAlmostEqual(1112, snapshot.observations[0].distance_m, delta=10)
        self.assertAlmostEqual(785, snapshot.observations[1].distance_m, delta=10)
        self.assertEqual(45.4742, snapshot.observations[0].fuzzed_lat)

    def test_profile_data_exact_distance_wins(self):
        events = [
            Event(
                type="cascade_profile_data",
                run_id="run-1",
                seq=1,
                ts=100,
                profile_id="111",
                display_name="Alpha",
                distance=512.0,
                fuzzed_lat=45.4742,
                fuzzed_lon=9.1900,
            ),
            Event(
                type="cascade_grid_item",
                run_id="run-1",
                seq=2,
                ts=101,
                ui_id=111,
                key="111_page1",
                name="Alpha",
            ),
        ]
        session = Session(
            run_id="run-1",
            lat=45.4642,
            lon=9.1900,
            label="center",
            events=events,
        )
        snapshot = build_snapshot(session, first_n=1, columns=3, rows=1)
        self.assertIsNotNone(snapshot)
        self.assertEqual(512.0, snapshot.observations[0].distance_m)

    def test_drops_profile_detail_activity(self):
        events = [
            Event(
                type="cascade_grid_item",
                run_id="run-1",
                seq=1,
                ts=100,
                ui_id=111,
                name="Alpha",
                activity="com.grindrapp.android.ui.profileV2.ProfilesActivity",
            ),
            Event(
                type="cascade_grid_item",
                run_id="run-1",
                seq=2,
                ts=101,
                ui_id=222,
                name="Beta",
                activity="com.grindrapp.android.HomeActivityOriginal",
            ),
        ]
        snapshot = build_snapshot(self._session(events), first_n=24, columns=3, rows=3)
        self.assertIsNotNone(snapshot)
        self.assertEqual(["222"], [item.profile_key for item in snapshot.observations])


class SummaryTest(unittest.TestCase):
    def _snapshot(self, run_id: str, ids: list[str], distances: list[float]):
        observations = [
            Observation(
                run_id=run_id,
                lat=45.0,
                lon=9.0,
                rank=index,
                profile_key=profile_id,
                profile_id=profile_id,
                display_name=profile_id,
                distance_m=distance,
                distance_text=f"{distance:.0f} m",
                cell_row=index // 3,
                cell_col=index % 3,
                in_first_n=index < 2,
                in_viewport=index < 2,
                first_seen_ts=index,
                first_seen_seq=index,
            )
            for index, (profile_id, distance) in enumerate(zip(ids, distances))
        ]
        return Snapshot(
            run_id=run_id,
            lat=45.0,
            lon=9.0,
            label=run_id,
            observations=observations,
            first_n=2,
            columns=3,
            rows=1,
            event_count=len(ids),
            distance_monotonic_fraction=1.0,
            first_n_max_distance_m=max(distances[:2]),
            all_min_distance_m=min(distances),
            all_max_distance_m=max(distances),
        )

    def test_entries_exits_and_overlap(self):
        first = self._snapshot("run-1", ["a", "b", "c"], [100.0, 200.0, 300.0])
        second = self._snapshot("run-2", ["b", "c", "a"], [150.0, 250.0, 350.0])
        summary = summarize([first, second])
        self.assertEqual(2, len(summary["runs"]))
        self.assertAlmostEqual(1 / 3, summary["runs"][1]["overlap_previous"])
        self.assertEqual(
            ["c"], [item["profile_key"] for item in summary["runs"][1]["entries"]]
        )
        self.assertEqual(
            ["a"], [item["profile_key"] for item in summary["runs"][1]["exits"]]
        )
        self.assertEqual(3, summary["unique_profiles"])

    def test_thresholds(self):
        first = self._snapshot("run-1", ["a", "b", "c"], [100.0, 200.0, 300.0])
        second = self._snapshot("run-2", ["b", "c", "a"], [150.0, 250.0, 350.0])
        summary = summarize([first, second])
        thresholds = summary["thresholds"]
        self.assertEqual(200.0, thresholds["first_n_boundary_min_m"])
        self.assertEqual(250.0, thresholds["first_n_boundary_max_m"])
        self.assertEqual(250.0, thresholds["entry_distance_max_m"])
        self.assertEqual(100.0, thresholds["exit_distance_max_m"])


class TriangulationTest(unittest.TestCase):
    def test_exact_synthetic_fix(self):
        true_lat, true_lon = 45.4642, 9.1900
        observers = [
            (45.4542, 9.1900),
            (45.4742, 9.1900),
            (45.4642, 9.1800),
            (45.4642, 9.2000),
        ]
        observations = []
        for index, (lat, lon) in enumerate(observers):
            distance = haversine_m(lat, lon, true_lat, true_lon)
            observations.append(
                Observation(
                    run_id=f"run-{index}",
                    lat=lat,
                    lon=lon,
                    rank=0,
                    profile_key="p1",
                    profile_id="1",
                    display_name="P1",
                    distance_m=distance,
                    distance_text=None,
                    cell_row=0,
                    cell_col=0,
                    in_first_n=True,
                    in_viewport=True,
                    first_seen_ts=index,
                    first_seen_seq=index,
                )
            )
        result = triangulate(observations)
        self.assertIsNotNone(result)
        assert result is not None
        self.assertAlmostEqual(true_lat, result.lat, places=4)
        self.assertAlmostEqual(true_lon, result.lon, places=4)
        self.assertLess(result.residual_rms_m, 5.0)

    def test_requires_three_points(self):
        observation = Observation(
            run_id="run-1",
            lat=45.0,
            lon=9.0,
            rank=0,
            profile_key="p1",
            profile_id="1",
            display_name="P1",
            distance_m=100.0,
            distance_text=None,
            cell_row=0,
            cell_col=0,
            in_first_n=True,
            in_viewport=True,
            first_seen_ts=0,
            first_seen_seq=0,
        )
        self.assertIsNone(triangulate([observation]))

    def test_noise_tolerance(self):
        true_lat, true_lon = 45.4642, 9.1900
        observers = [
            (45.4542, 9.1900, 30.0),
            (45.4742, 9.1900, -25.0),
            (45.4642, 9.1800, 20.0),
            (45.4642, 9.2000, -15.0),
            (45.4580, 9.1840, 10.0),
        ]
        observations = []
        for index, (lat, lon, noise) in enumerate(observers):
            observations.append(
                Observation(
                    run_id=f"run-{index}",
                    lat=lat,
                    lon=lon,
                    rank=0,
                    profile_key="p1",
                    profile_id="1",
                    display_name="P1",
                    distance_m=haversine_m(lat, lon, true_lat, true_lon) + noise,
                    distance_text=None,
                    cell_row=0,
                    cell_col=0,
                    in_first_n=True,
                    in_viewport=True,
                    first_seen_ts=index,
                    first_seen_seq=index,
                )
            )
        result = triangulate(observations)
        self.assertIsNotNone(result)
        assert result is not None
        self.assertLess(result.residual_rms_m, 30.0)
        self.assertLess(haversine_m(result.lat, result.lon, true_lat, true_lon), 100.0)


class AnonymizationTest(unittest.TestCase):
    def test_stable_hash_and_labels(self):
        self.assertEqual(anonymize_profile("123"), anonymize_profile("123"))
        self.assertNotEqual(anonymize_profile("123"), anonymize_profile("124"))
        self.assertEqual(12, len(anonymize_profile("123")))

    def test_labels_follow_first_appearance(self):
        first = SummaryTest()._snapshot("run-1", ["a", "b"], [1.0, 2.0])
        second = SummaryTest()._snapshot("run-2", ["c", "a"], [3.0, 4.0])
        labels = label_map([first, second])
        self.assertEqual("P01", labels["a"])
        self.assertEqual("P02", labels["b"])
        self.assertEqual("P03", labels["c"])


if __name__ == "__main__":
    unittest.main()
