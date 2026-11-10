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
    dedupe_observations,
    disambiguate_two_point,
    evaluate_clean_holdout,
    evaluate_holdout,
    fit_two_point,
    haversine_m,
    label_map,
    load_session,
    pair_observations,
    parse_distance_text,
    parse_jsonl,
    select_two_point_pair,
    summarize,
    summarize_clean_holdout,
    summarize_holdout,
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


def observation(
    profile_key: str,
    lat: float,
    lon: float,
    distance_m: float | None,
    *,
    device_id: str | None = None,
    window_id: str | None = None,
    ts: int = 0,
    fuzzed_lat: float | None = None,
    fuzzed_lon: float | None = None,
    run_id: str = "run-1",
) -> Observation:
    return Observation(
        run_id=run_id,
        lat=lat,
        lon=lon,
        rank=0,
        profile_key=profile_key,
        profile_id=profile_key,
        display_name=profile_key,
        distance_m=distance_m,
        distance_text=None,
        cell_row=0,
        cell_col=0,
        in_first_n=True,
        in_viewport=True,
        first_seen_ts=ts,
        first_seen_seq=0,
        fuzzed_lat=fuzzed_lat,
        fuzzed_lon=fuzzed_lon,
        device_id=device_id,
        window_id=window_id,
        ts_normalized=ts,
    )


def snapshot(
    observations: list[Observation],
    *,
    device_id: str | None = None,
    window_id: str | None = None,
    run_id: str = "run-1",
) -> Snapshot:
    return Snapshot(
        run_id=run_id,
        lat=observations[0].lat if observations else 0.0,
        lon=observations[0].lon if observations else 0.0,
        label=run_id,
        observations=observations,
        first_n=24,
        columns=3,
        rows=3,
        event_count=len(observations),
        distance_monotonic_fraction=1.0,
        first_n_max_distance_m=None,
        all_min_distance_m=None,
        all_max_distance_m=None,
        device_id=device_id,
        window_id=window_id,
    )


class TwoPointTest(unittest.TestCase):
    def test_exact_synthetic_returns_both_mirror_solutions(self):
        target_lat, target_lon = 45.4700, 9.1950
        a = (45.4642, 9.1900)
        b = (45.4642, 9.2000)
        fit = fit_two_point(
            observation("p1", *a, haversine_m(*a, target_lat, target_lon)),
            observation("p1", *b, haversine_m(*b, target_lat, target_lon)),
        )
        self.assertIsNotNone(fit)
        assert fit is not None
        self.assertEqual("ok", fit.status)
        self.assertEqual(2, len(fit.candidates))
        self.assertGreater(fit.spread_m, 0.0)
        closest = min(
            fit.candidates,
            key=lambda item: haversine_m(item.lat, item.lon, target_lat, target_lon),
        )
        self.assertLess(
            haversine_m(closest.lat, closest.lon, target_lat, target_lon), 2.0
        )
        self.assertLess(fit.residual_rms_m or 0.0, 1.0)

    def test_fuzzed_point_disambiguates_mirror(self):
        target_lat, target_lon = 45.0100, 9.0050
        a = (45.0000, 9.0000)
        b = (45.0000, 9.0100)
        fit = fit_two_point(
            observation("p1", *a, haversine_m(*a, target_lat, target_lon)),
            observation("p1", *b, haversine_m(*b, target_lat, target_lon)),
        )
        self.assertIsNotNone(fit)
        assert fit is not None
        self.assertEqual(2, len(fit.candidates))
        decision = disambiguate_two_point(
            fit, fuzzed_point=(target_lat, target_lon), method="fuzzed"
        )
        self.assertEqual("fuzzed", decision.method)
        self.assertIsNotNone(decision.chosen_index)
        chosen = fit.candidates[decision.chosen_index]  # type: ignore[index]
        self.assertLess(
            haversine_m(chosen.lat, chosen.lon, target_lat, target_lon), 2.0
        )

    def test_bounds_disambiguation(self):
        target_lat, target_lon = 45.0100, 9.0050
        a = (45.0000, 9.0000)
        b = (45.0000, 9.0100)
        fit = fit_two_point(
            observation("p1", *a, haversine_m(*a, target_lat, target_lon)),
            observation("p1", *b, haversine_m(*b, target_lat, target_lon)),
        )
        assert fit is not None
        decision = disambiguate_two_point(
            fit,
            bounds=(45.005, 9.0, 45.02, 9.01),
            method="bounds",
        )
        self.assertEqual("bounds", decision.method)
        chosen = fit.candidates[decision.chosen_index]  # type: ignore[index]
        self.assertGreater(chosen.lat, 45.005)

    def test_heldout_observation_disambiguates_when_off_baseline(self):
        target_lat, target_lon = 45.0100, 9.0050
        a = (45.0000, 9.0000)
        b = (45.0000, 9.0100)
        fit = fit_two_point(
            observation("p1", *a, haversine_m(*a, target_lat, target_lon)),
            observation("p1", *b, haversine_m(*b, target_lat, target_lon)),
        )
        assert fit is not None
        third = observation(
            "p1",
            45.0200,
            9.0050,
            haversine_m(45.0200, 9.0050, target_lat, target_lon),
            run_id="run-3",
        )
        decision = disambiguate_two_point(fit, held_out=[third], method="heldout")
        self.assertEqual("heldout", decision.method)
        chosen = fit.candidates[decision.chosen_index]  # type: ignore[index]
        self.assertGreater(chosen.lat, 45.005)

    def test_collinear_heldout_observation_stays_ambiguous(self):
        target_lat, target_lon = 45.0100, 9.0050
        a = (45.0000, 9.0000)
        b = (45.0000, 9.0100)
        fit = fit_two_point(
            observation("p1", *a, haversine_m(*a, target_lat, target_lon)),
            observation("p1", *b, haversine_m(*b, target_lat, target_lon)),
        )
        assert fit is not None
        third = observation(
            "p1",
            45.0000,
            9.0050,
            haversine_m(45.0000, 9.0050, target_lat, target_lon),
            run_id="run-3",
        )
        decision = disambiguate_two_point(fit, held_out=[third], method="heldout")
        self.assertIsNone(decision.chosen_index)
        self.assertEqual("ambiguous", decision.method)

    def test_degenerate_baseline(self):
        fit = fit_two_point(
            observation("p1", 45.0, 9.0, 100.0),
            observation("p1", 45.0, 9.0, 120.0),
        )
        self.assertIsNotNone(fit)
        assert fit is not None
        self.assertEqual("degenerate", fit.status)
        self.assertEqual([], fit.candidates)

    def test_disjoint_circles_have_no_intersection(self):
        a = (45.0000, 9.0000)
        b = (45.0000, 9.0100)
        fit = fit_two_point(
            observation("p1", *a, 100.0),
            observation("p1", *b, 100.0),
        )
        self.assertIsNotNone(fit)
        assert fit is not None
        self.assertEqual("no_intersection", fit.status)
        self.assertEqual([], fit.candidates)
        self.assertIsNotNone(fit.gap_m)
        self.assertGreater(fit.gap_m or 0.0, 500.0)

    def test_tangent_single_solution(self):
        a = (45.0000, 9.0000)
        b = (45.0000, 9.0100)
        baseline = haversine_m(*a, *b)
        fit = fit_two_point(
            observation("p1", *a, baseline / 2.0),
            observation("p1", *b, baseline / 2.0),
        )
        self.assertIsNotNone(fit)
        assert fit is not None
        self.assertEqual("tangent", fit.status)
        self.assertEqual(1, len(fit.candidates))
        self.assertEqual(0.0, fit.spread_m)

    def test_noise_tolerance(self):
        target_lat, target_lon = 45.4700, 9.1950
        a = (45.4642, 9.1900)
        b = (45.4642, 9.2000)
        fit = fit_two_point(
            observation(
                "p1",
                *a,
                haversine_m(*a, target_lat, target_lon) + 20.0,
                fuzzed_lat=target_lat,
                fuzzed_lon=target_lon,
            ),
            observation(
                "p1",
                *b,
                haversine_m(*b, target_lat, target_lon) - 20.0,
                fuzzed_lat=target_lat,
                fuzzed_lon=target_lon,
            ),
        )
        self.assertIsNotNone(fit)
        assert fit is not None
        decision = disambiguate_two_point(
            fit, fuzzed_point=(target_lat, target_lon), method="fuzzed"
        )
        chosen = fit.candidates[decision.chosen_index]  # type: ignore[index]
        self.assertLess(
            haversine_m(chosen.lat, chosen.lon, target_lat, target_lon), 50.0
        )

    def test_holdout_prediction_and_lm_comparison(self):
        target_lat, target_lon = 45.4700, 9.1950
        observers = [
            (45.4642, 9.1900),
            (45.4642, 9.2000),
            (45.4742, 9.1950),
            (45.4680, 9.1880),
        ]
        items = [
            observation(
                "p1",
                lat,
                lon,
                haversine_m(lat, lon, target_lat, target_lon),
                fuzzed_lat=target_lat,
                fuzzed_lon=target_lon,
                run_id=f"run-{index}",
            )
            for index, (lat, lon) in enumerate(observers)
        ]
        cases = evaluate_holdout([snapshot(items)], disambiguation="fuzzed")
        self.assertGreaterEqual(len(cases), 4)
        summary = summarize_holdout(cases)
        self.assertGreater(summary["two_point_chosen"]["count"], 0)
        self.assertLess(summary["two_point_chosen"]["mae_m"], 20.0)
        self.assertGreater(summary["lm_remaining"]["count"], 0)
        self.assertLess(summary["lm_remaining"]["mae_m"], 20.0)
        self.assertGreater(summary["paired_cases"], 0)

    def test_holdout_bounds_disambiguation_without_fuzzed_point(self):
        target_lat, target_lon = 45.4700, 9.1950
        observers = [
            (45.4642, 9.1900),
            (45.4642, 9.2000),
            (45.4742, 9.1950),
            (45.4680, 9.1880),
        ]
        items = [
            observation(
                "p1",
                lat,
                lon,
                haversine_m(lat, lon, target_lat, target_lon),
                run_id=f"run-{index}",
            )
            for index, (lat, lon) in enumerate(observers)
        ]
        cases = evaluate_holdout(
            [snapshot(items)],
            disambiguation="auto",
            bounds=(45.465, 9.18, 45.48, 9.21),
        )
        self.assertGreaterEqual(len(cases), 4)
        self.assertIn("bounds", {case.disambiguation_method for case in cases})
        chosen = [case for case in cases if case.chosen_error_m is not None]
        self.assertTrue(chosen)
        self.assertLess(max(case.chosen_error_m for case in chosen), 1.0)
        summary = summarize_holdout(cases)
        self.assertGreater(summary["two_point_chosen"]["count"], 0)
        self.assertLess(summary["two_point_chosen"]["mae_m"], 1.0)

    def test_select_pair_prefers_cross_device_same_window(self):
        items = [
            observation("p1", 45.0, 9.0, 100.0, device_id="a", window_id="w1"),
            observation("p1", 45.0, 9.01, 120.0, device_id="b", window_id="w1"),
            observation("p1", 45.0, 9.02, 140.0, device_id="a", window_id="w2"),
        ]
        pair = select_two_point_pair(items)
        self.assertIsNotNone(pair)
        assert pair is not None
        self.assertEqual({"a", "b"}, {pair[0].device_id, pair[1].device_id})
        self.assertEqual("w1", pair[0].window_id)


class MultiDeviceAssociationTest(unittest.TestCase):
    def test_pair_observations_across_devices(self):
        left = snapshot(
            [
                observation(
                    "p1", 45.0, 9.0, 500.0, device_id="a", window_id="w1", ts=1000
                ),
                observation(
                    "p2", 45.0, 9.0, 600.0, device_id="a", window_id="w1", ts=1000
                ),
            ],
            device_id="a",
            window_id="w1",
        )
        right = snapshot(
            [
                observation(
                    "p1", 45.0, 9.01, 700.0, device_id="b", window_id="w1", ts=1200
                )
            ],
            device_id="b",
            window_id="w1",
        )
        pairs = pair_observations([left, right])
        self.assertEqual(["p1"], [pair.profile_key for pair in pairs])
        self.assertEqual("w1", pairs[0].window_id)
        self.assertGreater(pairs[0].baseline_m, 700.0)

    def test_duplicate_observations_collapse_to_median(self):
        items = [
            observation("p1", 45.0, 9.0, 100.0, device_id="a", window_id="w1"),
            observation("p1", 45.0, 9.0, 120.0, device_id="a", window_id="w1"),
            observation("p1", 45.0, 9.0, 140.0, device_id="a", window_id="w1"),
        ]
        deduped = dedupe_observations(items)
        self.assertEqual(1, len(deduped))
        self.assertEqual(120.0, deduped[0].distance_m)

    def test_pair_observations_respects_time_window_without_window_id(self):
        left = snapshot(
            [observation("p1", 45.0, 9.0, 500.0, device_id="a", ts=1_000_000)]
        )
        near = snapshot(
            [observation("p1", 45.0, 9.01, 700.0, device_id="b", ts=1_010_000)]
        )
        far = snapshot(
            [observation("p1", 45.0, 9.01, 700.0, device_id="b", ts=2_000_000)]
        )
        self.assertEqual(
            1, len(pair_observations([left, near], max_time_delta_ms=30_000))
        )
        self.assertEqual(
            0, len(pair_observations([left, far], max_time_delta_ms=30_000))
        )

    def test_clock_skew_is_normalized_in_snapshot(self):
        session = Session(
            run_id="r",
            lat=45.0,
            lon=9.0,
            events=[
                Event(
                    type="cascade_grid_item",
                    run_id="r",
                    seq=1,
                    ts=1_000_000,
                    ui_id=111,
                    key="profile:111",
                    name="Alpha",
                    bottom_text="500 m",
                )
            ],
            device_id="a",
            window_id="w1",
            clock_skew_ms=5_000,
        )
        built = build_snapshot(session, first_n=24, columns=3, rows=3)
        self.assertIsNotNone(built)
        assert built is not None
        self.assertEqual(995_000, built.observations[0].ts_normalized)
        self.assertEqual("a", built.observations[0].device_id)
        self.assertEqual("w1", built.observations[0].window_id)

    def test_new_header_fields_are_parsed(self):
        import tempfile

        lines = [
            json.dumps(
                {
                    "type": "session",
                    "runId": "run-1",
                    "lat": 1.0,
                    "lon": 2.0,
                    "ts": 1_000_000,
                    "hostStartedAtMs": 900_000,
                    "deviceId": "a",
                    "windowId": "w1",
                }
            ),
            event_line(seq=1),
        ]
        with tempfile.NamedTemporaryFile(
            "w", suffix=".jsonl", delete=False, encoding="utf-8"
        ) as handle:
            handle.write("\n".join(lines) + "\n")
            path = handle.name
        try:
            session = load_session(path)
        finally:
            Path(path).unlink(missing_ok=True)
        self.assertEqual("a", session.device_id)
        self.assertEqual("w1", session.window_id)
        self.assertEqual(100_000, session.clock_skew_ms)

    def test_zero_host_start_does_not_create_bogus_skew(self):
        import tempfile

        lines = [
            json.dumps(
                {
                    "type": "session",
                    "runId": "run-1",
                    "lat": 1.0,
                    "lon": 2.0,
                    "ts": 1_000_000,
                    "hostStartedAtMs": 0,
                }
            ),
            event_line(seq=1),
        ]
        with tempfile.NamedTemporaryFile(
            "w", suffix=".jsonl", delete=False, encoding="utf-8"
        ) as handle:
            handle.write("\n".join(lines) + "\n")
            path = handle.name
        try:
            session = load_session(path)
        finally:
            Path(path).unlink(missing_ok=True)
        self.assertIsNone(session.clock_skew_ms)


class CleanHoldoutTest(unittest.TestCase):
    """The clean metric keeps pair, disambiguation and scoring independent."""

    target = (45.0100, 9.0050)

    def _window(
        self,
        window_id: str,
        observers: list[tuple[str, float, float]],
        *,
        profile: str = "p1",
        distance: float | None = None,
    ) -> Snapshot:
        items = [
            observation(
                profile,
                lat,
                lon,
                distance
                if distance is not None
                else haversine_m(lat, lon, *self.target),
                device_id=device_id,
                window_id=window_id,
                run_id=f"{window_id}-{device_id}",
                ts=index,
            )
            for index, (device_id, lat, lon) in enumerate(observers)
        ]
        return snapshot(
            items,
            device_id=observers[0][0],
            window_id=window_id,
            run_id=window_id,
        )

    def _cases(self, windows: list[Snapshot], **overrides):
        kwargs = {
            "min_observations": 4,
            "pair_window_prefixes": ("pair",),
            "disambiguation_window_prefixes": ("disamb",),
            "score_window_prefixes": ("holdout",),
        }
        kwargs.update(overrides)
        return evaluate_clean_holdout(windows, **kwargs)

    def test_off_baseline_third_chooses_side_and_scores_separately(self):
        windows = [
            self._window("pair-r1", [("a", 45.0, 9.0), ("b", 45.0, 9.01)]),
            self._window("disamb-n", [("a", 45.02, 9.005)]),
            self._window("holdout-s", [("b", 44.995, 9.0)]),
        ]
        cases = self._cases(windows)
        self.assertEqual(1, len(cases))
        case = cases[0]
        self.assertEqual("heldout", case.disambiguation_method)
        self.assertIsNotNone(case.chosen_error_m)
        self.assertLess(case.chosen_error_m, 1.0)
        self.assertNotEqual(case.disambiguation_run_id, case.scored_run_id)
        self.assertNotIn(case.disambiguation_run_id, case.pair_run_ids)
        self.assertNotIn(case.scored_run_id, case.pair_run_ids)
        self.assertGreater(case.off_baseline_m, 1000.0)
        summary = summarize_clean_holdout(cases)
        self.assertEqual(1, summary["disambiguated"])
        self.assertEqual(0, summary["ambiguous"])
        self.assertEqual(1, summary["two_point_chosen"]["count"])

    def test_collinear_third_stays_ambiguous(self):
        windows = [
            self._window("pair-r1", [("a", 45.0, 9.0), ("b", 45.0, 9.01)]),
            self._window("disamb-c", [("a", 45.0, 9.005)]),
            self._window("holdout-n", [("b", 45.02, 9.005)]),
        ]
        cases = self._cases(windows)
        self.assertEqual(1, len(cases))
        case = cases[0]
        self.assertEqual("ambiguous", case.disambiguation_method)
        self.assertIsNone(case.chosen_error_m)
        self.assertLess(case.off_baseline_m, 1.0)
        self.assertLess(case.oracle_error_m, 1.0)
        summary = summarize_clean_holdout(cases)
        self.assertEqual(0, summary["disambiguated"])
        self.assertEqual(1, summary["ambiguous"])

    def test_scoring_is_not_circular(self):
        # The scored observation carries the distance to the *wrong* mirror.
        # Using it as the disambiguator would pick that mirror and then score 0 m.
        wrong_lat, wrong_lon = 44.99, 9.005
        scored_lat, scored_lon = 45.03, 9.005
        pair_observations = [
            observation("p1", 45.0, 9.0, haversine_m(45.0, 9.0, *self.target)),
            observation("p1", 45.0, 9.01, haversine_m(45.0, 9.01, *self.target)),
        ]
        fit = fit_two_point(*pair_observations)
        assert fit is not None
        scored_observation = observation(
            "p1",
            scored_lat,
            scored_lon,
            haversine_m(scored_lat, scored_lon, wrong_lat, wrong_lon),
            run_id="holdout-n-b",
            window_id="holdout-n",
            device_id="b",
        )
        circular = disambiguate_two_point(
            fit, held_out=[scored_observation], method="heldout"
        )
        self.assertIsNotNone(circular.chosen_index)
        circular_candidate = fit.candidates[circular.chosen_index]  # type: ignore[index]
        circular_error = abs(
            haversine_m(
                circular_candidate.lat,
                circular_candidate.lon,
                scored_observation.lat,
                scored_observation.lon,
            )
            - float(scored_observation.distance_m)
        )
        self.assertLess(circular_error, 0.1)

        windows = [
            self._window("pair-r1", [("a", 45.0, 9.0), ("b", 45.0, 9.01)]),
            self._window("disamb-n", [("a", 45.02, 9.005)]),
            self._window(
                "holdout-n",
                [("b", scored_lat, scored_lon)],
                distance=haversine_m(scored_lat, scored_lon, wrong_lat, wrong_lon),
            ),
        ]
        cases = self._cases(windows)
        self.assertEqual(1, len(cases))
        case = cases[0]
        self.assertEqual("heldout", case.disambiguation_method)
        self.assertIsNotNone(case.chosen_error_m)
        # The clean metric honestly reports the inconsistent scored distance
        # instead of manufacturing a zero error.
        self.assertGreater(case.chosen_error_m, 2000.0)
        self.assertNotEqual(case.chosen_side, circular_candidate.side)
        self.assertNotEqual(case.disambiguation_run_id, case.scored_run_id)

    def test_missing_third_is_reported_not_faked(self):
        windows = [
            self._window("pair-r1", [("a", 45.0, 9.0), ("b", 45.0, 9.01)]),
            self._window("holdout-1", [("a", 45.02, 9.0)]),
            self._window("holdout-2", [("b", 45.0, 9.02)]),
        ]
        cases = self._cases(windows)
        self.assertEqual(2, len(cases))
        for case in cases:
            self.assertEqual("no_third", case.disambiguation_method)
            self.assertIsNone(case.chosen_error_m)
            self.assertIsNone(case.disambiguation_run_id)
        summary = summarize_clean_holdout(cases)
        self.assertEqual(2, summary["no_third"])
        self.assertEqual(0, summary["disambiguated"])

    def test_no_cross_device_pair_is_skipped(self):
        windows = [
            self._window("pair-r1", [("a", 45.0, 9.0), ("a", 45.0, 9.01)]),
            self._window("disamb-n", [("a", 45.02, 9.005)]),
            self._window("holdout-s", [("a", 44.995, 9.0)]),
        ]
        self.assertEqual([], self._cases(windows))


if __name__ == "__main__":
    unittest.main()
