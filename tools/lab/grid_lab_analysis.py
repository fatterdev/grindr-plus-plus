#!/usr/bin/env python3
"""Parsing, snapshots, thresholds and multilateration for the grid-distance lab.

The on-device observer writes one JSON object per line. This module is deliberately
dependency-free (stdlib only) so it can run on a workstation without installing
anything and so the unit tests are fast.

Units: `CascadeProfileUiData.distance` is treated as metres (Grindr's internal
distance value). `distanceDisplayText` is parsed as a cross-check and may be in
metres, kilometres, miles or feet depending on the app locale.
"""

from __future__ import annotations

import hashlib
import json
import math
import re
from dataclasses import dataclass, field
from typing import Any, Iterable, Sequence

EARTH_RADIUS_M = 6_371_008.8
METRES_PER_DEGREE_LAT = 110_574.0

_DISTANCE_RE = re.compile(
    r"(?P<value>\d+(?:[.,]\d+)?)\s*"
    r"(?P<unit>kilomet(?:er|re)s?|km|miles?|mi|met(?:er|re)s?|m|feet|ft|piedi)\b",
    re.IGNORECASE,
)

_UNIT_TO_METRES = {
    "km": 1000.0,
    "kilometer": 1000.0,
    "kilometers": 1000.0,
    "kilometre": 1000.0,
    "kilometres": 1000.0,
    "m": 1.0,
    "meter": 1.0,
    "meters": 1.0,
    "metre": 1.0,
    "metres": 1.0,
    "mi": 1609.344,
    "mile": 1609.344,
    "miles": 1609.344,
    "ft": 0.3048,
    "feet": 0.3048,
    "piedi": 0.3048,
}


def _as_float(value: Any) -> float | None:
    if value is None or isinstance(value, bool):
        return None
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    return number if math.isfinite(number) else None


def _as_int(value: Any) -> int | None:
    if value is None or isinstance(value, bool):
        return None
    try:
        return int(value)
    except (TypeError, ValueError):
        return None


def _as_str(value: Any) -> str | None:
    if value is None:
        return None
    text = str(value).strip()
    return text or None


@dataclass
class Event:
    type: str
    run_id: str
    seq: int
    ts: int
    activity: str | None = None
    forced: str | None = None
    profile_id: str | None = None
    display_name: str | None = None
    distance: float | None = None
    distance_text: str | None = None
    is_roaming: bool | None = None
    refresh_timestamp: int | None = None
    fuzzed_lat: float | None = None
    fuzzed_lon: float | None = None
    is_right_now: bool | None = None
    is_favorite: bool | None = None
    is_popular: bool | None = None
    unread_count: int | None = None
    online_until: int | None = None
    ui_id: int | None = None
    key: str | None = None
    page_index: int | None = None
    name: str | None = None
    name_raw: str | None = None
    bottom_text: str | None = None
    bottom_text_raw: str | None = None
    caption_text: str | None = None
    content_type: str | None = None
    is_online: bool | None = None
    is_visiting: bool | None = None

    @classmethod
    def from_dict(cls, raw: dict[str, Any]) -> Event | None:
        event_type = _as_str(raw.get("type"))
        run_id = _as_str(raw.get("runId"))
        seq = _as_int(raw.get("seq"))
        ts = _as_int(raw.get("ts"))
        if not event_type or not run_id or seq is None or ts is None:
            return None
        return cls(
            type=event_type,
            run_id=run_id,
            seq=seq,
            ts=ts,
            activity=_as_str(raw.get("activity")),
            forced=_as_str(raw.get("forced")),
            profile_id=_as_str(raw.get("profileId")),
            display_name=_as_str(raw.get("displayName")),
            distance=_as_float(raw.get("distance")),
            distance_text=_as_str(raw.get("distanceText")),
            is_roaming=raw.get("isRoaming")
            if isinstance(raw.get("isRoaming"), bool)
            else None,
            refresh_timestamp=_as_int(raw.get("refreshTimestamp")),
            fuzzed_lat=_as_float(raw.get("fuzzedLat")),
            fuzzed_lon=_as_float(raw.get("fuzzedLon")),
            is_right_now=raw.get("isRightNow")
            if isinstance(raw.get("isRightNow"), bool)
            else None,
            is_favorite=raw.get("isFavorite")
            if isinstance(raw.get("isFavorite"), bool)
            else None,
            is_popular=raw.get("isPopular")
            if isinstance(raw.get("isPopular"), bool)
            else None,
            unread_count=_as_int(raw.get("unreadCount")),
            online_until=_as_int(raw.get("onlineUntil")),
            ui_id=_as_int(raw.get("uiId")),
            key=_as_str(raw.get("key")),
            page_index=_as_int(raw.get("pageIndex")),
            name=_as_str(raw.get("name")),
            name_raw=_as_str(raw.get("nameRaw")),
            bottom_text=_as_str(raw.get("bottomText")),
            bottom_text_raw=_as_str(raw.get("bottomTextRaw")),
            caption_text=_as_str(raw.get("captionText")),
            content_type=_as_str(raw.get("contentType")),
            is_online=raw.get("isOnline")
            if isinstance(raw.get("isOnline"), bool)
            else None,
            is_visiting=raw.get("isVisiting")
            if isinstance(raw.get("isVisiting"), bool)
            else None,
        )


@dataclass
class Session:
    run_id: str
    lat: float | None
    lon: float | None
    label: str = ""
    events: list[Event] = field(default_factory=list)
    header: dict[str, Any] = field(default_factory=dict)
    device_id: str | None = None
    window_id: str | None = None
    # device clock minus host clock, in milliseconds. Positive means the device
    # clock is ahead. Used only to align timestamps for association; the
    # orchestrator prefers explicit window IDs.
    clock_skew_ms: int | None = None
    host_started_at_ms: int | None = None


@dataclass
class Observation:
    run_id: str
    lat: float
    lon: float
    rank: int
    profile_key: str
    profile_id: str | None
    display_name: str | None
    distance_m: float | None
    distance_text: str | None
    cell_row: int
    cell_col: int
    in_first_n: bool
    in_viewport: bool
    first_seen_ts: int
    first_seen_seq: int
    page_index: int | None = None
    is_roaming: bool | None = None
    fuzzed_lat: float | None = None
    fuzzed_lon: float | None = None
    device_id: str | None = None
    window_id: str | None = None
    # first_seen_ts converted to host time when a skew estimate is available.
    ts_normalized: int | None = None


@dataclass
class Snapshot:
    run_id: str
    lat: float
    lon: float
    label: str
    observations: list[Observation]
    first_n: int
    columns: int
    rows: int
    event_count: int
    distance_monotonic_fraction: float | None
    first_n_max_distance_m: float | None
    all_min_distance_m: float | None
    all_max_distance_m: float | None
    first_n_known_count: int = 0
    first_n_unknown_count: int = 0
    known_distance_count: int = 0
    unknown_distance_count: int = 0
    device_id: str | None = None
    window_id: str | None = None


@dataclass
class Triangulation:
    profile_key: str
    obs_count: int
    lat: float
    lon: float
    residual_rms_m: float
    max_residual_m: float
    min_distance_m: float
    max_distance_m: float
    fuzzed_lat: float | None = None
    fuzzed_lon: float | None = None


def parse_jsonl(lines: Iterable[str]) -> tuple[dict[str, Any] | None, list[Event]]:
    """Return (session header, events) from one session file."""
    header: dict[str, Any] | None = None
    events: list[Event] = []
    for line in lines:
        line = line.strip()
        if not line:
            continue
        try:
            raw = json.loads(line)
        except ValueError:
            continue
        if not isinstance(raw, dict):
            continue
        if raw.get("type") == "session":
            header = raw
            continue
        event = Event.from_dict(raw)
        if event is not None:
            events.append(event)
    return header, events


def load_session(path: str) -> Session:
    with open(path, encoding="utf-8") as handle:
        header, events = parse_jsonl(handle)
    header = header or {}
    run_id = (
        _as_str(header.get("runId"))
        or _as_str(events[0].run_id if events else None)
        or "unknown"
    )
    clock_skew = _as_int(header.get("clockSkewMs"))
    if clock_skew is None:
        header_ts = _as_int(header.get("ts"))
        host_started = _as_int(header.get("hostStartedAtMs"))
        if header_ts is not None and host_started is not None and host_started > 0:
            clock_skew = header_ts - host_started
    return Session(
        run_id=run_id,
        lat=_as_float(header.get("lat")),
        lon=_as_float(header.get("lon")),
        label=_as_str(header.get("label")) or "",
        events=events,
        header=header,
        device_id=_as_str(header.get("deviceId")),
        window_id=_as_str(header.get("windowId")),
        clock_skew_ms=clock_skew,
        host_started_at_ms=_as_int(header.get("hostStartedAtMs")),
    )


def parse_distance_text(text: str | None) -> float | None:
    """Parse a localized Grindr distance string into metres.

    Handles "500 m", "1.2 km", "1,2 km", "1 km 200 m", "0.5 miles", "1000 ft".
    Returns None when no distance token is present.
    """
    if not text:
        return None
    total = 0.0
    found = False
    for match in _DISTANCE_RE.finditer(text):
        value = match.group("value").replace(",", ".")
        try:
            number = float(value)
        except ValueError:
            continue
        unit = match.group("unit").lower()
        multiplier = _UNIT_TO_METRES.get(unit)
        if multiplier is None:
            continue
        total += number * multiplier
        found = True
    return total if found else None


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    phi1 = math.radians(lat1)
    phi2 = math.radians(lat2)
    d_phi = math.radians(lat2 - lat1)
    d_lambda = math.radians(lon2 - lon1)
    a = (
        math.sin(d_phi / 2.0) ** 2
        + math.cos(phi1) * math.cos(phi2) * math.sin(d_lambda / 2.0) ** 2
    )
    return 2.0 * EARTH_RADIUS_M * math.asin(min(1.0, math.sqrt(a)))


def _activity_ok(activity: str | None) -> bool:
    """Keep home/cascade observations; drop profile-detail and chat construction."""
    if not activity:
        return True
    lowered = activity.lower()
    if any(
        token in lowered for token in ("profilesactivity", "chatactivity", "settings")
    ):
        return False
    return True


def _numeric_id(value: str | None) -> str | None:
    if not value:
        return None
    candidate = value.strip()
    if candidate.startswith("profile:"):
        candidate = candidate.split(":", 1)[1]
    return candidate if candidate.isdigit() else None


def _grid_profile_id(
    event: Event,
    ui_by_id: dict[str, Event],
    ui_by_name: dict[str, str],
) -> str | None:
    for candidate in (
        _numeric_id(event.profile_id),
        _numeric_id(event.key),
        _as_str(event.ui_id),
    ):
        if candidate and candidate in ui_by_id:
            return candidate
    for candidate in (
        _numeric_id(event.profile_id),
        _numeric_id(event.key),
        _as_str(event.ui_id),
    ):
        if candidate:
            return candidate
    if event.name:
        return ui_by_name.get(event.name.lower())
    return None


def build_snapshot(
    session: Session,
    first_n: int = 24,
    columns: int = 3,
    rows: int = 3,
) -> Snapshot | None:
    """Merge UI-data and grid-item events into an ordered, deduplicated snapshot."""
    if session.lat is None or session.lon is None:
        return None
    events = [event for event in session.events if _activity_ok(event.activity)]
    ui_events = sorted(
        (event for event in events if event.type == "cascade_ui_data"),
        key=lambda event: event.seq,
    )
    grid_events = sorted(
        (event for event in events if event.type == "cascade_grid_item"),
        key=lambda event: event.seq,
    )
    data_events = sorted(
        (event for event in events if event.type == "cascade_profile_data"),
        key=lambda event: event.seq,
    )
    profile_events = data_events or sorted(
        (event for event in events if event.type == "cascade_profile_location"),
        key=lambda event: event.seq,
    )

    ui_by_id: dict[str, Event] = {}
    ui_by_name: dict[str, str] = {}
    for event in ui_events:
        profile_id = _numeric_id(event.profile_id)
        if not profile_id:
            continue
        ui_by_id.setdefault(profile_id, event)
        if event.display_name:
            ui_by_name.setdefault(event.display_name.lower(), profile_id)

    grid_unique: list[Event] = []
    seen_grid_keys: set[str] = set()
    for event in grid_events:
        if event.content_type and event.content_type != "profile-item":
            continue
        grid_key = event.key or (
            str(event.ui_id) if event.ui_id is not None else f"seq:{event.seq}"
        )
        if grid_key in seen_grid_keys:
            continue
        seen_grid_keys.add(grid_key)
        grid_unique.append(event)

    data_by_id: dict[str, Event] = {}
    for event in data_events:
        profile_id = _numeric_id(event.profile_id)
        if profile_id:
            data_by_id.setdefault(profile_id, event)
    location_by_id: dict[str, Event] = {}
    for event in events:
        if event.type != "cascade_profile_location":
            continue
        profile_id = _numeric_id(event.profile_id)
        if profile_id:
            location_by_id.setdefault(profile_id, event)

    grid_by_id: dict[str, Event] = {}
    for event in grid_unique:
        profile_id = _numeric_id(_as_str(event.ui_id)) or _numeric_id(event.key)
        if profile_id:
            grid_by_id.setdefault(profile_id, event)

    def candidate_for(
        profile_id: str,
        source: Event | None,
        grid_match: Event | None,
    ) -> dict[str, Any]:
        distance = source.distance if source else None
        if (
            distance is None
            and source is not None
            and source.fuzzed_lat is not None
            and source.fuzzed_lon is not None
            and not (source.fuzzed_lat == 0.0 and source.fuzzed_lon == 0.0)
        ):
            distance = haversine_m(
                session.lat, session.lon, source.fuzzed_lat, source.fuzzed_lon
            )
        ui_event = ui_by_id.get(profile_id)
        if distance is None and ui_event is not None:
            distance = ui_event.distance
        if distance is None and grid_match is not None:
            distance = parse_distance_text(grid_match.bottom_text)
        return {
            "profile_key": profile_id,
            "profile_id": profile_id,
            "display_name": (source.display_name if source else None)
            or (grid_match.name if grid_match else None),
            "distance_m": distance,
            "distance_text": (grid_match.bottom_text if grid_match else None)
            or (ui_event.distance_text if ui_event else None),
            "first_seen_ts": min(
                source.ts if source else (grid_match.ts if grid_match else 0),
                grid_match.ts if grid_match else (source.ts if source else 0),
            ),
            "first_seen_seq": min(
                source.seq if source else (grid_match.seq if grid_match else 0),
                grid_match.seq if grid_match else (source.seq if source else 0),
            ),
            "page_index": grid_match.page_index if grid_match else None,
            "is_roaming": grid_match.is_roaming
            if grid_match is not None
            else (source.is_roaming if source is not None else None),
            "fuzzed_lat": source.fuzzed_lat if source else None,
            "fuzzed_lon": source.fuzzed_lon if source else None,
        }

    candidates: list[dict[str, Any]] = []
    seen: set[str] = set()

    # Preferred: the actual grid order (CascadeProfileItemUiModel.id is profileId).
    # Distances come from ProfileItemData.distanceMeters / fuzzed coordinates.
    for event in grid_unique:
        profile_id = _numeric_id(_as_str(event.ui_id)) or _numeric_id(event.key)
        if not profile_id:
            if not event.name:
                continue
            profile_id = f"name:{event.name.lower()}"
        if profile_id in seen:
            continue
        seen.add(profile_id)
        source = data_by_id.get(profile_id) or location_by_id.get(profile_id)
        candidates.append(candidate_for(profile_id, source, event))

    # Fallback: server order from the cascade payload when no grid items were seen.
    if not candidates:
        for event in profile_events:
            profile_id = _numeric_id(event.profile_id)
            if not profile_id or profile_id in seen:
                continue
            seen.add(profile_id)
            candidates.append(
                candidate_for(profile_id, event, grid_by_id.get(profile_id))
            )

    if not candidates:
        for event in ui_events:
            profile_id = _numeric_id(event.profile_id)
            profile_key = profile_id or (
                f"name:{event.display_name.lower()}" if event.display_name else None
            )
            if not profile_key or profile_key in seen:
                continue
            seen.add(profile_key)
            candidates.append(
                {
                    "profile_key": profile_key,
                    "profile_id": profile_id,
                    "display_name": event.display_name,
                    "distance_m": event.distance
                    or parse_distance_text(event.distance_text),
                    "distance_text": event.distance_text,
                    "first_seen_ts": event.ts,
                    "first_seen_seq": event.seq,
                    "page_index": None,
                    "is_roaming": event.is_roaming,
                    "fuzzed_lat": event.fuzzed_lat,
                    "fuzzed_lon": event.fuzzed_lon,
                }
            )

    candidates.sort(key=lambda item: item["first_seen_seq"])
    viewport_n = max(1, columns * rows)
    observations: list[Observation] = []
    for rank, candidate in enumerate(candidates):
        observations.append(
            Observation(
                run_id=session.run_id,
                lat=session.lat,
                lon=session.lon,
                rank=rank,
                profile_key=candidate["profile_key"],
                profile_id=candidate["profile_id"],
                display_name=candidate["display_name"],
                distance_m=candidate["distance_m"],
                distance_text=candidate["distance_text"],
                cell_row=rank // columns,
                cell_col=rank % columns,
                in_first_n=rank < first_n,
                in_viewport=rank < viewport_n,
                first_seen_ts=candidate["first_seen_ts"],
                first_seen_seq=candidate["first_seen_seq"],
                page_index=candidate["page_index"],
                is_roaming=candidate["is_roaming"],
                fuzzed_lat=candidate.get("fuzzed_lat"),
                fuzzed_lon=candidate.get("fuzzed_lon"),
                device_id=session.device_id,
                window_id=session.window_id,
                ts_normalized=candidate["first_seen_ts"] - (session.clock_skew_ms or 0),
            )
        )

    distances = [
        item.distance_m for item in observations if item.distance_m is not None
    ]
    first_distances = [
        item.distance_m
        for item in observations[:first_n]
        if item.distance_m is not None
    ]
    monotonic = None
    if len(distances) >= 2:
        ordered = [
            item.distance_m for item in observations if item.distance_m is not None
        ]
        pairs = list(zip(ordered, ordered[1:]))
        if pairs:
            monotonic = sum(1 for left, right in pairs if right >= left) / len(pairs)

    return Snapshot(
        run_id=session.run_id,
        lat=session.lat,
        lon=session.lon,
        label=session.label,
        observations=observations,
        first_n=first_n,
        columns=columns,
        rows=rows,
        event_count=len(events),
        distance_monotonic_fraction=monotonic,
        first_n_max_distance_m=max(first_distances) if first_distances else None,
        all_min_distance_m=min(distances) if distances else None,
        all_max_distance_m=max(distances) if distances else None,
        first_n_known_count=len(first_distances),
        first_n_unknown_count=max(
            0, min(first_n, len(observations)) - len(first_distances)
        ),
        known_distance_count=len(distances),
        unknown_distance_count=max(0, len(observations) - len(distances)),
        device_id=session.device_id,
        window_id=session.window_id,
    )


def _median(values: Sequence[float]) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    middle = len(ordered) // 2
    if len(ordered) % 2:
        return ordered[middle]
    return (ordered[middle - 1] + ordered[middle]) / 2.0


def _jaccard(left: set[str], right: set[str]) -> float | None:
    if not left and not right:
        return None
    return len(left & right) / len(left | right)


def summarize(snapshots: Sequence[Snapshot]) -> dict[str, Any]:
    """Build per-run entry/exit thresholds, overlap and per-profile distance stats."""
    runs: list[dict[str, Any]] = []
    previous: Snapshot | None = None
    previous_first: set[str] = set()
    profile_stats: dict[str, dict[str, Any]] = {}

    for snapshot in snapshots:
        first = snapshot.observations[: snapshot.first_n]
        first_keys = {item.profile_key for item in first}
        viewport_keys = {
            item.profile_key
            for item in snapshot.observations[: snapshot.columns * snapshot.rows]
        }

        entries = [item for item in first if item.profile_key not in previous_first]
        exits = (
            [
                item
                for item in previous.observations[: previous.first_n]
                if item.profile_key not in first_keys
            ]
            if previous
            else []
        )

        for item in snapshot.observations:
            stats = profile_stats.setdefault(
                item.profile_key,
                {
                    "profile_key": item.profile_key,
                    "display_name": item.display_name,
                    "observations": 0,
                    "min_distance_m": None,
                    "max_distance_m": None,
                    "first_run": snapshot.run_id,
                    "last_run": snapshot.run_id,
                    "entry_distances_m": [],
                    "exit_distances_m": [],
                },
            )
            stats["observations"] += 1
            if item.distance_m is not None:
                stats["min_distance_m"] = (
                    item.distance_m
                    if stats["min_distance_m"] is None
                    else min(stats["min_distance_m"], item.distance_m)
                )
                stats["max_distance_m"] = (
                    item.distance_m
                    if stats["max_distance_m"] is None
                    else max(stats["max_distance_m"], item.distance_m)
                )
            stats["last_run"] = snapshot.run_id

        for item in entries:
            if item.distance_m is not None:
                profile_stats[item.profile_key]["entry_distances_m"].append(
                    item.distance_m
                )
        for item in exits:
            if item.distance_m is not None:
                profile_stats[item.profile_key]["exit_distances_m"].append(
                    item.distance_m
                )

        runs.append(
            {
                "run_id": snapshot.run_id,
                "label": snapshot.label,
                "lat": snapshot.lat,
                "lon": snapshot.lon,
                "profile_count": len(snapshot.observations),
                "event_count": snapshot.event_count,
                "first_n": snapshot.first_n,
                "first_n_count": len(first),
                "viewport_count": len(viewport_keys),
                "first_n_max_distance_m": snapshot.first_n_max_distance_m,
                "first_n_known_count": snapshot.first_n_known_count,
                "first_n_unknown_count": snapshot.first_n_unknown_count,
                "known_distance_count": snapshot.known_distance_count,
                "unknown_distance_count": snapshot.unknown_distance_count,
                "all_min_distance_m": snapshot.all_min_distance_m,
                "all_max_distance_m": snapshot.all_max_distance_m,
                "distance_monotonic_fraction": snapshot.distance_monotonic_fraction,
                "overlap_previous": _jaccard(first_keys, previous_first)
                if previous
                else None,
                "entries": [
                    {
                        "profile_key": item.profile_key,
                        "rank": item.rank,
                        "distance_m": item.distance_m,
                    }
                    for item in entries
                ],
                "exits": [
                    {
                        "profile_key": item.profile_key,
                        "rank": item.rank,
                        "distance_m": item.distance_m,
                    }
                    for item in exits
                ],
            }
        )
        previous = snapshot
        previous_first = first_keys

    entry_distances = [
        value
        for stats in profile_stats.values()
        for value in stats["entry_distances_m"]
    ]
    exit_distances = [
        value for stats in profile_stats.values() for value in stats["exit_distances_m"]
    ]
    boundaries = [
        run["first_n_max_distance_m"]
        for run in runs
        if run["first_n_max_distance_m"] is not None
    ]

    for stats in profile_stats.values():
        stats["entry_distance_min_m"] = (
            min(stats["entry_distances_m"]) if stats["entry_distances_m"] else None
        )
        stats["entry_distance_max_m"] = (
            max(stats["entry_distances_m"]) if stats["entry_distances_m"] else None
        )
        stats["exit_distance_min_m"] = (
            min(stats["exit_distances_m"]) if stats["exit_distances_m"] else None
        )
        stats["exit_distance_max_m"] = (
            max(stats["exit_distances_m"]) if stats["exit_distances_m"] else None
        )

    return {
        "runs": runs,
        "thresholds": {
            "first_n_boundary_min_m": min(boundaries) if boundaries else None,
            "first_n_boundary_median_m": _median(boundaries),
            "first_n_boundary_max_m": max(boundaries) if boundaries else None,
            "entry_distance_min_m": min(entry_distances) if entry_distances else None,
            "entry_distance_median_m": _median(entry_distances),
            "entry_distance_max_m": max(entry_distances) if entry_distances else None,
            "exit_distance_min_m": min(exit_distances) if exit_distances else None,
            "exit_distance_median_m": _median(exit_distances),
            "exit_distance_max_m": max(exit_distances) if exit_distances else None,
        },
        "profiles": profile_stats,
        "unique_profiles": len(profile_stats),
    }


def _to_local_m(
    lat: float, lon: float, lat0: float, lon0: float
) -> tuple[float, float]:
    x = math.radians(lon - lon0) * EARTH_RADIUS_M * math.cos(math.radians(lat0))
    y = math.radians(lat - lat0) * EARTH_RADIUS_M
    return x, y


def _to_lat_lon(x: float, y: float, lat0: float, lon0: float) -> tuple[float, float]:
    lat = lat0 + math.degrees(y / EARTH_RADIUS_M)
    lon = lon0 + math.degrees(x / (EARTH_RADIUS_M * math.cos(math.radians(lat0))))
    return lat, lon


def triangulate(observations: Sequence[Observation]) -> Triangulation | None:
    """Levenberg-Marquardt multilateration from >=3 known points and distances."""
    usable = [
        item
        for item in observations
        if item.distance_m is not None and item.distance_m >= 0.0
    ]
    if len(usable) < 3:
        return None
    distinct = {(round(item.lat, 7), round(item.lon, 7)) for item in usable}
    if len(distinct) < 3:
        return None

    lat0 = sum(item.lat for item in usable) / len(usable)
    lon0 = sum(item.lon for item in usable) / len(usable)
    points = [
        (*_to_local_m(item.lat, item.lon, lat0, lon0), float(item.distance_m))
        for item in usable
    ]

    weights = [1.0 / max(25.0, distance) ** 2 for _, _, distance in points]
    weight_sum = sum(weights)
    x = sum(point[0] * weight for point, weight in zip(points, weights)) / weight_sum
    y = sum(point[1] * weight for point, weight in zip(points, weights)) / weight_sum

    def residuals(cx: float, cy: float) -> list[float]:
        values = []
        for px, py, distance in points:
            predicted = math.hypot(cx - px, cy - py)
            values.append(predicted - distance)
        return values

    damping = 1.0
    best_cost = float("inf")
    for _ in range(120):
        values = residuals(x, y)
        cost = sum(value * value for value in values)
        if cost < best_cost:
            best_cost = cost
        jtj00 = jtj01 = jtj11 = 0.0
        jtr0 = jtr1 = 0.0
        for (px, py, _), value in zip(points, values):
            predicted = math.hypot(x - px, y - py)
            if predicted < 1e-6:
                continue
            jx = (x - px) / predicted
            jy = (y - py) / predicted
            jtj00 += jx * jx
            jtj01 += jx * jy
            jtj11 += jy * jy
            jtr0 += jx * value
            jtr1 += jy * value
        a00 = jtj00 + damping
        a01 = jtj01
        a11 = jtj11 + damping
        det = a00 * a11 - a01 * a01
        if abs(det) < 1e-12:
            break
        dx = (-jtr0 * a11 + jtr1 * a01) / det
        dy = (-jtr1 * a00 + jtr0 * a01) / det
        new_x = x + dx
        new_y = y + dy
        new_values = residuals(new_x, new_y)
        new_cost = sum(value * value for value in new_values)
        if new_cost < cost:
            x, y = new_x, new_y
            damping = max(0.01, damping * 0.5)
            if math.hypot(dx, dy) < 0.05:
                break
        else:
            damping = min(1e6, damping * 4.0)

    final = residuals(x, y)
    rms = math.sqrt(sum(value * value for value in final) / len(final))
    max_residual = max(abs(value) for value in final)
    lat, lon = _to_lat_lon(x, y, lat0, lon0)
    distances = [item.distance_m for item in usable if item.distance_m is not None]
    fuzzed = [
        (item.fuzzed_lat, item.fuzzed_lon)
        for item in usable
        if item.fuzzed_lat is not None and item.fuzzed_lon is not None
    ]
    return Triangulation(
        profile_key=usable[0].profile_key,
        obs_count=len(usable),
        lat=lat,
        lon=lon,
        residual_rms_m=rms,
        max_residual_m=max_residual,
        min_distance_m=min(distances),
        max_distance_m=max(distances),
        fuzzed_lat=sum(lat_value for lat_value, _ in fuzzed) / len(fuzzed)
        if fuzzed
        else None,
        fuzzed_lon=sum(lon_value for _, lon_value in fuzzed) / len(fuzzed)
        if fuzzed
        else None,
    )


def triangulate_snapshots(snapshots: Sequence[Snapshot]) -> list[Triangulation]:
    by_profile: dict[str, list[Observation]] = {}
    for snapshot in snapshots:
        for observation in snapshot.observations:
            by_profile.setdefault(observation.profile_key, []).append(observation)
    results = []
    for observations in by_profile.values():
        result = triangulate(observations)
        if result is not None:
            results.append(result)
    results.sort(key=lambda item: (item.residual_rms_m, item.profile_key))
    return results


def anonymize_profile(profile_key: str, salt: str = "grid-lab") -> str:
    digest = hashlib.sha256(f"{salt}:{profile_key}".encode("utf-8")).hexdigest()
    return digest[:12]


def label_map(snapshots: Sequence[Snapshot]) -> dict[str, str]:
    """Stable P01.. labels ordered by first appearance across runs."""
    labels: dict[str, str] = {}
    for snapshot in snapshots:
        for observation in snapshot.observations:
            if observation.profile_key not in labels:
                labels[observation.profile_key] = f"P{len(labels) + 1:02d}"
    return labels


# ---------------------------------------------------------------------------
# Two-point trilateration
#
# Two observers A/B with distances dA/dB define two mirror candidates across
# the A-B baseline. The maths is done in a local ENU plane (same approximation
# as the existing LM solver), so it is valid for the short baselines used by
# this lab (hundreds of metres to a few kilometres).
# ---------------------------------------------------------------------------

MIN_BASELINE_M = 1e-3
TWO_POINT_TANGENT_M = 1e-3
DEFAULT_ASSOCIATION_WINDOW_MS = 180_000


@dataclass
class TwoPointCandidate:
    lat: float
    lon: float
    side: int
    offset_m: float


@dataclass
class TwoPointFit:
    profile_key: str
    observer_a: tuple[float, float]
    observer_b: tuple[float, float]
    distance_a_m: float
    distance_b_m: float
    baseline_m: float
    along_m: float
    offset_m: float
    status: str
    candidates: list[TwoPointCandidate] = field(default_factory=list)
    residual_rms_m: float | None = None
    max_residual_m: float | None = None
    gap_m: float | None = None

    @property
    def spread_m(self) -> float:
        """Distance between the two mirror solutions (0 for tangent/degenerate)."""
        if len(self.candidates) < 2:
            return 0.0
        return 2.0 * self.offset_m


@dataclass
class Disambiguation:
    chosen_index: int | None
    method: str
    scores: list[float] | None = None
    notes: str = ""


@dataclass
class TwoPointResult:
    profile_key: str
    fit: TwoPointFit
    disambiguation: Disambiguation
    chosen: TwoPointCandidate | None
    observer_a: Observation
    observer_b: Observation


@dataclass
class ProfilePair:
    profile_key: str
    window_id: str | None
    left: Observation
    right: Observation
    time_delta_ms: int | None
    baseline_m: float


@dataclass
class HoldoutCase:
    profile_key: str
    held_out_run_id: str
    fit_run_ids: list[str]
    baseline_m: float
    spread_m: float
    status: str
    disambiguation_method: str
    chosen_error_m: float | None
    oracle_error_m: float | None
    worst_error_m: float | None
    lm_error_m: float | None
    lm3_error_m: float | None


@dataclass
class CleanHoldoutCase:
    """One non-circular 2-point hold-out case.

    The three roles are kept separate on purpose: the 2-point pair, the
    disambiguation observation (used only to choose the mirror side) and the
    scored observation (used only to measure the prediction error).
    """

    profile_key: str
    pair_run_ids: list[str]
    disambiguation_run_id: str | None
    scored_run_id: str
    baseline_m: float
    spread_m: float
    status: str
    disambiguation_method: str
    off_baseline_m: float | None
    disambiguation_separation_m: float | None
    chosen_side: int | None
    chosen_error_m: float | None
    oracle_error_m: float | None
    worst_error_m: float | None
    lm_error_m: float | None
    lm3_error_m: float | None
    chosen_to_lm_m: float | None


def fit_two_point(obs_a: Observation, obs_b: Observation) -> TwoPointFit | None:
    """Fit a two-observer solution and return both mirror candidates.

    Returns ``None`` only when the inputs cannot be used at all (missing or
    negative distance). Geometric degeneracy is reported through
    ``TwoPointFit.status``: ``degenerate`` (same observer), ``no_intersection``
    (the two distance circles do not meet) or ``tangent`` (one solution).
    """
    if obs_a.distance_m is None or obs_b.distance_m is None:
        return None
    distance_a = float(obs_a.distance_m)
    distance_b = float(obs_b.distance_m)
    if distance_a < 0.0 or distance_b < 0.0:
        return None

    lat0 = (obs_a.lat + obs_b.lat) / 2.0
    lon0 = (obs_a.lon + obs_b.lon) / 2.0
    ax, ay = _to_local_m(obs_a.lat, obs_a.lon, lat0, lon0)
    bx, by = _to_local_m(obs_b.lat, obs_b.lon, lat0, lon0)
    dx, dy = bx - ax, by - ay
    baseline = math.hypot(dx, dy)
    if baseline < MIN_BASELINE_M:
        return TwoPointFit(
            profile_key=obs_a.profile_key,
            observer_a=(obs_a.lat, obs_a.lon),
            observer_b=(obs_b.lat, obs_b.lon),
            distance_a_m=distance_a,
            distance_b_m=distance_b,
            baseline_m=baseline,
            along_m=0.0,
            offset_m=0.0,
            status="degenerate",
        )

    ex, ey = dx / baseline, dy / baseline
    along = (
        distance_a * distance_a - distance_b * distance_b + baseline * baseline
    ) / (2.0 * baseline)
    height_sq = distance_a * distance_a - along * along
    tolerance = max(1e-6, 1e-9 * max(distance_a * distance_a, baseline * baseline))
    if height_sq < -tolerance:
        # Closest approach between the two distance circles: either they are
        # too far apart, or one contains the other.
        gap = max(
            0.0,
            baseline - distance_a - distance_b,
            abs(distance_a - distance_b) - baseline,
        )
        return TwoPointFit(
            profile_key=obs_a.profile_key,
            observer_a=(obs_a.lat, obs_a.lon),
            observer_b=(obs_b.lat, obs_b.lon),
            distance_a_m=distance_a,
            distance_b_m=distance_b,
            baseline_m=baseline,
            along_m=along,
            offset_m=0.0,
            status="no_intersection",
            gap_m=gap,
        )

    height = math.sqrt(max(0.0, height_sq))
    foot_x = ax + along * ex
    foot_y = ay + along * ey
    normal_x, normal_y = -ey, ex
    if height <= TWO_POINT_TANGENT_M:
        candidates = [
            TwoPointCandidate(
                lat=_to_lat_lon(foot_x, foot_y, lat0, lon0)[0],
                lon=_to_lat_lon(foot_x, foot_y, lat0, lon0)[1],
                side=0,
                offset_m=0.0,
            )
        ]
        status = "tangent"
    else:
        candidates = []
        for side in (1, -1):
            cx = foot_x + side * height * normal_x
            cy = foot_y + side * height * normal_y
            lat, lon = _to_lat_lon(cx, cy, lat0, lon0)
            candidates.append(
                TwoPointCandidate(
                    lat=lat,
                    lon=lon,
                    side=side,
                    offset_m=height,
                )
            )
        status = "ok"

    residuals = [
        haversine_m(candidate.lat, candidate.lon, obs_a.lat, obs_a.lon) - distance_a
        for candidate in candidates
    ] + [
        haversine_m(candidate.lat, candidate.lon, obs_b.lat, obs_b.lon) - distance_b
        for candidate in candidates
    ]
    rms = math.sqrt(sum(value * value for value in residuals) / len(residuals))
    max_residual = max(abs(value) for value in residuals)
    return TwoPointFit(
        profile_key=obs_a.profile_key,
        observer_a=(obs_a.lat, obs_a.lon),
        observer_b=(obs_b.lat, obs_b.lon),
        distance_a_m=distance_a,
        distance_b_m=distance_b,
        baseline_m=baseline,
        along_m=along,
        offset_m=height,
        status=status,
        candidates=candidates,
        residual_rms_m=rms,
        max_residual_m=max_residual,
    )


def _candidate_scores(
    fit: TwoPointFit,
    criterion: str,
    fuzzed_point: tuple[float, float] | None,
    prior: tuple[float, float] | None,
    held_out: Sequence[Observation] | None,
) -> list[float] | None:
    if criterion == "fuzzed":
        if fuzzed_point is None:
            return None
        return [
            haversine_m(candidate.lat, candidate.lon, *fuzzed_point)
            for candidate in fit.candidates
        ]
    if criterion == "prior":
        if prior is None:
            return None
        return [
            haversine_m(candidate.lat, candidate.lon, *prior)
            for candidate in fit.candidates
        ]
    if criterion == "heldout":
        if not held_out:
            return None
        scores = []
        for candidate in fit.candidates:
            total = 0.0
            used = 0
            for observation in held_out:
                if observation.distance_m is None:
                    continue
                predicted = haversine_m(
                    candidate.lat, candidate.lon, observation.lat, observation.lon
                )
                total += abs(predicted - observation.distance_m)
                used += 1
            scores.append(total / used if used else float("inf"))
        return scores
    return None


def disambiguate_two_point(
    fit: TwoPointFit,
    fuzzed_point: tuple[float, float] | None = None,
    bounds: tuple[float, float, float, float] | None = None,
    prior: tuple[float, float] | None = None,
    held_out: Sequence[Observation] | None = None,
    method: str = "auto",
    min_separation_m: float = 1.0,
) -> Disambiguation:
    """Pick one mirror candidate with an explicit, reportable criterion.

    ``bounds`` is ``(lat_min, lon_min, lat_max, lon_max)``. ``auto`` tries
    bounds, then the server fuzzed point, then a prior estimate, then held-out
    distance observations. Held-out disambiguation must not be used when the
    same observations are later scored as a held-out test.
    """
    if not fit.candidates:
        return Disambiguation(None, fit.status, None, "no candidate")
    if len(fit.candidates) == 1:
        return Disambiguation(0, "unique", [0.0], "tangent solution")

    notes: list[str] = []
    if method in ("auto", "bounds") and bounds is not None:
        lat_min, lon_min, lat_max, lon_max = bounds
        inside = [
            index
            for index, candidate in enumerate(fit.candidates)
            if lat_min <= candidate.lat <= lat_max
            and lon_min <= candidate.lon <= lon_max
        ]
        if len(inside) == 1:
            return Disambiguation(
                inside[0], "bounds", None, "one candidate inside map bounds"
            )
        notes.append(f"bounds kept {len(inside)} candidates")

    criteria = ["fuzzed", "prior", "heldout"] if method == "auto" else [method]
    last_scores: list[float] | None = None
    for criterion in criteria:
        scores = _candidate_scores(fit, criterion, fuzzed_point, prior, held_out)
        if scores is None:
            continue
        last_scores = scores
        if abs(scores[0] - scores[1]) > min_separation_m:
            chosen = 0 if scores[0] < scores[1] else 1
            return Disambiguation(chosen, criterion, scores, "")
        notes.append(f"{criterion} tie")
    return Disambiguation(
        None,
        "ambiguous",
        last_scores,
        "; ".join(notes) or "no disambiguation criterion",
    )


def select_two_point_pair(
    observations: Sequence[Observation],
    prefer_cross_device: bool = True,
) -> tuple[Observation, Observation] | None:
    """Choose the best-conditioned pair: cross-device, same window, long baseline."""
    usable = [
        item
        for item in observations
        if item.distance_m is not None and item.distance_m >= 0.0
    ]
    best: tuple[tuple[float, ...], Observation, Observation] | None = None
    for index, left in enumerate(usable):
        for right in usable[index + 1 :]:
            baseline = haversine_m(left.lat, left.lon, right.lat, right.lon)
            if baseline < MIN_BASELINE_M:
                continue
            cross_device = int(
                left.device_id is not None
                and right.device_id is not None
                and left.device_id != right.device_id
            )
            same_window = int(
                left.window_id is not None
                and right.window_id is not None
                and left.window_id == right.window_id
            )
            left_ts = (
                left.ts_normalized
                if left.ts_normalized is not None
                else left.first_seen_ts
            )
            right_ts = (
                right.ts_normalized
                if right.ts_normalized is not None
                else right.first_seen_ts
            )
            delta = (
                abs(left_ts - right_ts)
                if left_ts is not None and right_ts is not None
                else 0
            )
            if prefer_cross_device:
                score = (cross_device, same_window, baseline, -delta)
            else:
                score = (same_window, baseline, -delta)
            if best is None or score > best[0]:
                best = (score, left, right)
    return (best[1], best[2]) if best is not None else None


def two_point_triangulate(
    observations: Sequence[Observation],
    fuzzed_point: tuple[float, float] | None = None,
    bounds: tuple[float, float, float, float] | None = None,
    prior: tuple[float, float] | None = None,
    held_out: Sequence[Observation] | None = None,
    method: str = "auto",
    prefer_cross_device: bool = True,
) -> TwoPointResult | None:
    pair = select_two_point_pair(observations, prefer_cross_device=prefer_cross_device)
    if pair is None:
        return None
    left, right = pair
    fit = fit_two_point(left, right)
    if fit is None:
        return None
    if fuzzed_point is None:
        fuzzed = [
            (item.fuzzed_lat, item.fuzzed_lon)
            for item in (left, right)
            if item.fuzzed_lat is not None and item.fuzzed_lon is not None
        ]
        if fuzzed:
            fuzzed_point = (
                sum(value[0] for value in fuzzed) / len(fuzzed),
                sum(value[1] for value in fuzzed) / len(fuzzed),
            )
    disambiguation = disambiguate_two_point(
        fit,
        fuzzed_point=fuzzed_point,
        bounds=bounds,
        prior=prior,
        held_out=held_out,
        method=method,
    )
    chosen = (
        fit.candidates[disambiguation.chosen_index]
        if disambiguation.chosen_index is not None
        else None
    )
    return TwoPointResult(
        profile_key=fit.profile_key,
        fit=fit,
        disambiguation=disambiguation,
        chosen=chosen,
        observer_a=left,
        observer_b=right,
    )


def two_point_snapshots(
    snapshots: Sequence[Snapshot],
    bounds: tuple[float, float, float, float] | None = None,
    prior: tuple[float, float] | None = None,
    method: str = "auto",
) -> list[TwoPointResult]:
    by_profile: dict[str, list[Observation]] = {}
    for snapshot in snapshots:
        for observation in snapshot.observations:
            by_profile.setdefault(observation.profile_key, []).append(observation)
    results = []
    for observations in by_profile.values():
        result = two_point_triangulate(
            observations,
            bounds=bounds,
            prior=prior,
            method=method,
        )
        if result is not None:
            results.append(result)
    results.sort(key=lambda item: item.profile_key)
    return results


def two_point_pairs(
    pairs: Sequence[ProfilePair],
    bounds: tuple[float, float, float, float] | None = None,
    prior: tuple[float, float] | None = None,
    method: str = "auto",
) -> list[TwoPointResult]:
    """Fit each already-associated profile/window pair independently."""
    results: list[TwoPointResult] = []
    for pair in pairs:
        fit = fit_two_point(pair.left, pair.right)
        if fit is None:
            continue
        fuzzed = [
            (item.fuzzed_lat, item.fuzzed_lon)
            for item in (pair.left, pair.right)
            if item.fuzzed_lat is not None and item.fuzzed_lon is not None
        ]
        fuzzed_point = (
            (
                sum(value[0] for value in fuzzed) / len(fuzzed),
                sum(value[1] for value in fuzzed) / len(fuzzed),
            )
            if fuzzed
            else None
        )
        decision = disambiguate_two_point(
            fit,
            fuzzed_point=fuzzed_point,
            bounds=bounds,
            prior=prior,
            method=method,
        )
        chosen = (
            fit.candidates[decision.chosen_index]
            if decision.chosen_index is not None
            else None
        )
        results.append(
            TwoPointResult(
                profile_key=fit.profile_key,
                fit=fit,
                disambiguation=decision,
                chosen=chosen,
                observer_a=pair.left,
                observer_b=pair.right,
            )
        )
    results.sort(key=lambda item: (item.profile_key, item.observer_a.window_id or ""))
    return results


# ---------------------------------------------------------------------------
# Multi-device association
# ---------------------------------------------------------------------------


def _median_distance_observation(items: Sequence[Observation]) -> Observation:
    known = [item for item in items if item.distance_m is not None]
    if not known:
        return items[0]
    median = _median([float(item.distance_m) for item in known])
    assert median is not None
    return min(known, key=lambda item: abs(float(item.distance_m) - median))


def dedupe_observations(
    observations: Sequence[Observation],
) -> list[Observation]:
    """One observation per (device, window, profile, coordinate).

    Repeated snapshots from the same device/window/coordinate are collapsed to
    the median-distance observation. This prevents a relaunch or a second
    capture from being counted as an independent observation.
    """
    groups: dict[tuple[Any, ...], list[Observation]] = {}
    for observation in observations:
        key = (
            observation.device_id,
            observation.window_id,
            observation.profile_key,
            round(observation.lat, 7),
            round(observation.lon, 7),
        )
        groups.setdefault(key, []).append(observation)
    deduped = [_median_distance_observation(items) for items in groups.values()]
    deduped.sort(
        key=lambda item: (
            item.ts_normalized
            if item.ts_normalized is not None
            else item.first_seen_ts,
            item.device_id or "",
            item.lat,
            item.lon,
        )
    )
    return deduped


def pair_observations(
    snapshots: Sequence[Snapshot],
    max_time_delta_ms: int = DEFAULT_ASSOCIATION_WINDOW_MS,
    require_cross_device: bool = True,
) -> list[ProfilePair]:
    """Pair observations of the same profile for two-point trilateration.

    Window IDs are authoritative when present. Without them, observations are
    paired only when their normalized timestamps differ by at most
    ``max_time_delta_ms``. Profiles seen by one client only are kept for the
    single-client solver but never produce a two-point pair.
    """
    observations = [
        observation for snapshot in snapshots for observation in snapshot.observations
    ]
    deduped = dedupe_observations(observations)
    by_profile: dict[str, list[Observation]] = {}
    for observation in deduped:
        if observation.distance_m is not None and observation.distance_m >= 0.0:
            by_profile.setdefault(observation.profile_key, []).append(observation)

    pairs: list[ProfilePair] = []
    for profile_key, items in by_profile.items():
        windows: dict[str | None, list[Observation]] = {}
        for item in items:
            windows.setdefault(item.window_id, []).append(item)
        for window_id, window_items in windows.items():
            best: ProfilePair | None = None
            for index, left in enumerate(window_items):
                for right in window_items[index + 1 :]:
                    if require_cross_device:
                        if (
                            left.device_id is None
                            or right.device_id is None
                            or left.device_id == right.device_id
                        ):
                            continue
                    baseline = haversine_m(left.lat, left.lon, right.lat, right.lon)
                    if baseline < MIN_BASELINE_M:
                        continue
                    left_ts = (
                        left.ts_normalized
                        if left.ts_normalized is not None
                        else left.first_seen_ts
                    )
                    right_ts = (
                        right.ts_normalized
                        if right.ts_normalized is not None
                        else right.first_seen_ts
                    )
                    delta = (
                        abs(left_ts - right_ts)
                        if left_ts is not None and right_ts is not None
                        else None
                    )
                    if (
                        window_id is None
                        and delta is not None
                        and delta > max_time_delta_ms
                    ):
                        continue
                    candidate = ProfilePair(
                        profile_key=profile_key,
                        window_id=window_id,
                        left=left,
                        right=right,
                        time_delta_ms=delta,
                        baseline_m=baseline,
                    )
                    if best is None or _pair_sort_key(candidate) > _pair_sort_key(best):
                        best = candidate
            if best is not None:
                pairs.append(best)
    pairs.sort(key=lambda item: (item.profile_key, item.window_id or ""))
    return pairs


def _pair_sort_key(pair: ProfilePair) -> tuple[float, ...]:
    # Smaller time delta is better; longer baseline is better.
    delta = pair.time_delta_ms if pair.time_delta_ms is not None else 0
    return (-float(delta), pair.baseline_m)


def select_farthest_subset(
    observations: Sequence[Observation], count: int = 3
) -> list[Observation]:
    """Greedy farthest-point subset for well-conditioned LM fits."""
    usable = [item for item in observations if item.distance_m is not None]
    if len(usable) <= count:
        return list(usable)
    best_pair: tuple[float, Observation, Observation] | None = None
    for index, left in enumerate(usable):
        for right in usable[index + 1 :]:
            baseline = haversine_m(left.lat, left.lon, right.lat, right.lon)
            if best_pair is None or baseline > best_pair[0]:
                best_pair = (baseline, left, right)
    if best_pair is None:
        return list(usable[:count])
    selected = [best_pair[1], best_pair[2]]
    while len(selected) < count:
        remaining = [item for item in usable if item not in selected]
        if not remaining:
            break
        next_item = max(
            remaining,
            key=lambda item: min(
                haversine_m(item.lat, item.lon, chosen.lat, chosen.lon)
                for chosen in selected
            ),
        )
        selected.append(next_item)
    return selected


def _predict_distance(lat: float, lon: float, observer: Observation) -> float:
    return haversine_m(lat, lon, observer.lat, observer.lon)


def evaluate_holdout(
    snapshots: Sequence[Snapshot],
    disambiguation: str = "fuzzed",
    max_time_delta_ms: int = DEFAULT_ASSOCIATION_WINDOW_MS,
    min_observations: int = 3,
    bounds: tuple[float, float, float, float] | None = None,
    prior: tuple[float, float] | None = None,
) -> list[HoldoutCase]:
    """Leave-one-out prediction: fit on 2+ observations, predict the held-out one.

    The 2-point model is disambiguated without the held-out observation
    (``fuzzed`` by default) so the prediction is not circular. The LM model is
    fitted on the remaining observations when at least three are available.
    ``oracle`` and ``worst`` bound the cost of the mirror ambiguity.
    """
    observations = dedupe_observations(
        [observation for snapshot in snapshots for observation in snapshot.observations]
    )
    by_profile: dict[str, list[Observation]] = {}
    for observation in observations:
        if observation.distance_m is not None and observation.distance_m >= 0.0:
            by_profile.setdefault(observation.profile_key, []).append(observation)

    cases: list[HoldoutCase] = []
    for profile_key, items in by_profile.items():
        if len(items) < min_observations:
            continue
        for held_out in items:
            remaining = [item for item in items if item is not held_out]
            pair = select_two_point_pair(remaining, prefer_cross_device=True)
            if pair is None:
                continue
            fit = fit_two_point(*pair)
            if fit is None or not fit.candidates:
                continue
            fuzzed = [
                (item.fuzzed_lat, item.fuzzed_lon)
                for item in pair
                if item.fuzzed_lat is not None and item.fuzzed_lon is not None
            ]
            fuzzed_point = (
                (
                    sum(value[0] for value in fuzzed) / len(fuzzed),
                    sum(value[1] for value in fuzzed) / len(fuzzed),
                )
                if fuzzed
                else None
            )
            decision = disambiguate_two_point(
                fit,
                fuzzed_point=fuzzed_point,
                bounds=bounds,
                prior=prior,
                method=disambiguation,
            )
            errors = [
                abs(
                    _predict_distance(candidate.lat, candidate.lon, held_out)
                    - float(held_out.distance_m)
                )
                for candidate in fit.candidates
            ]
            chosen_error = (
                errors[decision.chosen_index]
                if decision.chosen_index is not None
                else None
            )
            lm_error = None
            lm3_error = None
            if len(remaining) >= 3:
                lm = triangulate(remaining)
                if lm is not None:
                    lm_error = abs(
                        _predict_distance(lm.lat, lm.lon, held_out)
                        - float(held_out.distance_m)
                    )
                lm3 = triangulate(select_farthest_subset(remaining, 3))
                if lm3 is not None:
                    lm3_error = abs(
                        _predict_distance(lm3.lat, lm3.lon, held_out)
                        - float(held_out.distance_m)
                    )
            cases.append(
                HoldoutCase(
                    profile_key=profile_key,
                    held_out_run_id=held_out.run_id,
                    fit_run_ids=[pair[0].run_id, pair[1].run_id],
                    baseline_m=fit.baseline_m,
                    spread_m=fit.spread_m,
                    status=fit.status,
                    disambiguation_method=decision.method,
                    chosen_error_m=chosen_error,
                    oracle_error_m=min(errors),
                    worst_error_m=max(errors),
                    lm_error_m=lm_error,
                    lm3_error_m=lm3_error,
                )
            )
    cases.sort(key=lambda item: (item.profile_key, item.held_out_run_id))
    return cases


def _error_stats(values: Sequence[float | None]) -> dict[str, Any]:
    known = [float(value) for value in values if value is not None]
    if not known:
        return {"count": 0, "rmse_m": None, "mae_m": None, "median_m": None}
    return {
        "count": len(known),
        "rmse_m": math.sqrt(sum(value * value for value in known) / len(known)),
        "mae_m": sum(known) / len(known),
        "median_m": _median(known),
    }


def summarize_holdout(
    cases: Sequence[HoldoutCase], tie_tolerance_m: float = 1.0
) -> dict[str, Any]:
    paired = [
        case
        for case in cases
        if case.chosen_error_m is not None and case.lm_error_m is not None
    ]
    differences = [
        float(case.lm_error_m) - float(case.chosen_error_m) for case in paired
    ]
    wins = sum(1 for value in differences if value > tie_tolerance_m)
    losses = sum(1 for value in differences if value < -tie_tolerance_m)
    ties = len(differences) - wins - losses
    return {
        "cases": len(cases),
        "profiles": len({case.profile_key for case in cases}),
        "status_counts": {
            status: sum(1 for case in cases if case.status == status)
            for status in sorted({case.status for case in cases})
        },
        "disambiguation_counts": {
            method: sum(1 for case in cases if case.disambiguation_method == method)
            for method in sorted({case.disambiguation_method for case in cases})
        },
        "two_point_chosen": _error_stats([case.chosen_error_m for case in cases]),
        "two_point_oracle": _error_stats([case.oracle_error_m for case in cases]),
        "two_point_worst": _error_stats([case.worst_error_m for case in cases]),
        "lm_remaining": _error_stats([case.lm_error_m for case in cases]),
        "lm_three": _error_stats([case.lm3_error_m for case in cases]),
        "paired_cases": len(paired),
        "paired_two_point": _error_stats([case.chosen_error_m for case in paired]),
        "paired_lm": _error_stats([case.lm_error_m for case in paired]),
        "paired_absolute_difference": _error_stats(
            [abs(value) for value in differences]
        ),
        "paired_mean_difference_lm_minus_two_point_m": (
            sum(differences) / len(differences) if differences else None
        ),
        "paired_wins_two_point": wins,
        "paired_losses_two_point": losses,
        "paired_ties": ties,
        "tie_tolerance_m": tie_tolerance_m,
        "spread_median_m": _median([case.spread_m for case in cases]),
        "baseline_median_m": _median([case.baseline_m for case in cases]),
    }


# ---------------------------------------------------------------------------
# Non-circular ("clean") held-out metric
#
# The run-2 held-out pass could not separate the mirror candidates because all
# observers were collinear. This metric keeps three roles strictly separate:
#
#   pair        two observers used for the two-circle solution;
#   disambiguation  one extra observation used *only* to pick the mirror side;
#   scored      one further observation used *only* to measure the error.
#
# The same observation is never allowed in two roles, so a perfect score cannot
# be produced by scoring the very observation that chose the candidate.
# ---------------------------------------------------------------------------


def _perpendicular_distance_m(
    point: tuple[float, float],
    observer_a: tuple[float, float],
    observer_b: tuple[float, float],
) -> float | None:
    """Signed-free distance of ``point`` from the A-B line, in metres."""
    lat0 = (observer_a[0] + observer_b[0]) / 2.0
    lon0 = (observer_a[1] + observer_b[1]) / 2.0
    ax, ay = _to_local_m(*observer_a, lat0, lon0)
    bx, by = _to_local_m(*observer_b, lat0, lon0)
    px, py = _to_local_m(*point, lat0, lon0)
    dx, dy = bx - ax, by - ay
    baseline = math.hypot(dx, dy)
    if baseline < MIN_BASELINE_M:
        return None
    return abs((px - ax) * dy - (py - ay) * dx) / baseline


def _candidate_separation_m(fit: TwoPointFit, observation: Observation) -> float | None:
    """How differently the two mirror candidates predict this observation.

    Zero means the observation cannot separate the candidates (collinear or
    equidistant); a large value means it is a strong disambiguator.
    """
    if len(fit.candidates) < 2 or observation.distance_m is None:
        return None
    predicted = [
        haversine_m(candidate.lat, candidate.lon, observation.lat, observation.lon)
        for candidate in fit.candidates
    ]
    return abs(predicted[0] - predicted[1])


def _select_clean_pair(
    observations: Sequence[Observation],
) -> tuple[tuple[Observation, Observation], TwoPointFit] | None:
    """Best cross-device pair inside a single window (longest usable baseline)."""
    by_window: dict[str | None, list[Observation]] = {}
    for observation in observations:
        by_window.setdefault(observation.window_id, []).append(observation)
    best: (
        tuple[tuple[bool, float], tuple[Observation, Observation], TwoPointFit] | None
    ) = None
    for window_items in by_window.values():
        pair = select_two_point_pair(window_items, prefer_cross_device=True)
        if pair is None:
            continue
        if (
            pair[0].device_id is not None
            and pair[1].device_id is not None
            and pair[0].device_id == pair[1].device_id
        ):
            continue
        fit = fit_two_point(*pair)
        if fit is None:
            continue
        key = (fit.status == "ok", fit.baseline_m)
        if best is None or key > best[0]:
            best = (key, pair, fit)
    if best is None:
        return None
    return best[1], best[2]


def evaluate_clean_holdout(
    snapshots: Sequence[Snapshot],
    *,
    disambiguation: str = "heldout",
    max_time_delta_ms: int = DEFAULT_ASSOCIATION_WINDOW_MS,
    min_observations: int = 4,
    pair_window_prefixes: Sequence[str] = (),
    disambiguation_window_prefixes: Sequence[str] = (),
    score_window_prefixes: Sequence[str] = (),
    bounds: tuple[float, float, float, float] | None = None,
    prior: tuple[float, float] | None = None,
    window_labels: dict[str, str] | None = None,
) -> list[CleanHoldoutCase]:
    """Non-circular hold-out: pair, third observation, separate scored one.

    Window-label prefixes restrict each role to the windows that were designed
    for it (for example ``pair``/``disamb``/``holdout``). Prefixes match the
    manifest window label or, as a fallback, the per-device snapshot label, so
    ``"east"`` matches both ``east-r1`` and ``east-r1-A``.

    For every profile the pair is chosen first (one window, cross-device,
    longest usable baseline). Then every observation in the scoring role is
    scored once, using the most discriminative *different* observation from the
    disambiguation role. ``disambiguation="heldout"`` uses only the predicted
    distance to that third observation; it is never the scored one.
    """
    observations = dedupe_observations(
        [observation for snapshot in snapshots for observation in snapshot.observations]
    )
    labels = dict(window_labels or {})
    if not labels:
        for snapshot in snapshots:
            if snapshot.window_id:
                labels.setdefault(snapshot.window_id, snapshot.label)

    def label_for(observation: Observation) -> str:
        if observation.window_id and observation.window_id in labels:
            return labels[observation.window_id]
        return ""

    def in_role(observation: Observation, prefixes: Sequence[str]) -> bool:
        if not prefixes:
            return True
        label = label_for(observation)
        return any(label.startswith(prefix) for prefix in prefixes)

    by_profile: dict[str, list[Observation]] = {}
    for observation in observations:
        if observation.distance_m is not None and observation.distance_m >= 0.0:
            by_profile.setdefault(observation.profile_key, []).append(observation)

    cases: list[CleanHoldoutCase] = []
    for profile_key, items in by_profile.items():
        if len(items) < min_observations:
            continue
        pair_pool = [item for item in items if in_role(item, pair_window_prefixes)]
        selected = _select_clean_pair(pair_pool)
        if selected is None:
            continue
        pair, fit = selected
        pair_ids = {id(pair[0]), id(pair[1])}
        remaining = [item for item in items if id(item) not in pair_ids]
        disambiguation_pool = [
            item for item in remaining if in_role(item, disambiguation_window_prefixes)
        ]
        score_pool = [
            item for item in remaining if in_role(item, score_window_prefixes)
        ]
        if not score_pool:
            continue
        for scored in score_pool:
            disambiguation_observation = None
            separation = None
            for candidate in disambiguation_pool:
                if candidate is scored:
                    continue
                value = _candidate_separation_m(fit, candidate)
                if value is None:
                    continue
                if separation is None or value > separation:
                    separation = value
                    disambiguation_observation = candidate
            if disambiguation_observation is None:
                # No independent third observation: never fall back to the
                # scored observation, which would make the metric circular.
                remaining_disamb = [
                    item for item in disambiguation_pool if item is not scored
                ]
                if remaining_disamb:
                    disambiguation_observation = remaining_disamb[0]
                else:
                    decision = Disambiguation(
                        None,
                        "no_third",
                        None,
                        "no independent disambiguation observation",
                    )
                    cases.append(
                        _clean_case(
                            profile_key,
                            pair,
                            fit,
                            None,
                            scored,
                            decision,
                            None,
                            None,
                        )
                    )
                    continue
            decision = disambiguate_two_point(
                fit,
                bounds=bounds,
                prior=prior,
                held_out=[disambiguation_observation],
                method=disambiguation,
            )
            off_baseline = _perpendicular_distance_m(
                (disambiguation_observation.lat, disambiguation_observation.lon),
                fit.observer_a,
                fit.observer_b,
            )
            cases.append(
                _clean_case(
                    profile_key,
                    pair,
                    fit,
                    disambiguation_observation,
                    scored,
                    decision,
                    off_baseline,
                    separation,
                )
            )
    cases.sort(key=lambda item: (item.profile_key, item.scored_run_id))
    return cases


def _clean_case(
    profile_key: str,
    pair: tuple[Observation, Observation],
    fit: TwoPointFit,
    disambiguation_observation: Observation | None,
    scored: Observation,
    decision: Disambiguation,
    off_baseline_m: float | None,
    separation_m: float | None,
) -> CleanHoldoutCase:
    scored_distance = (
        float(scored.distance_m) if scored.distance_m is not None else None
    )
    errors = (
        [
            abs(
                haversine_m(candidate.lat, candidate.lon, scored.lat, scored.lon)
                - scored_distance
            )
            for candidate in fit.candidates
        ]
        if scored_distance is not None
        else []
    )
    chosen_index = decision.chosen_index
    chosen_error = (
        errors[chosen_index]
        if chosen_index is not None and 0 <= chosen_index < len(errors)
        else None
    )
    chosen = (
        fit.candidates[chosen_index]
        if chosen_index is not None and 0 <= chosen_index < len(fit.candidates)
        else None
    )
    remaining = [item for item in (pair[0], pair[1])]
    if disambiguation_observation is not None:
        remaining.append(disambiguation_observation)
    lm_error = None
    lm3_error = None
    lm = None
    if len(remaining) >= 3:
        lm = triangulate(remaining)
        if lm is not None and scored_distance is not None:
            lm_error = abs(
                haversine_m(lm.lat, lm.lon, scored.lat, scored.lon) - scored_distance
            )
        lm3 = triangulate(select_farthest_subset(remaining, 3))
        if lm3 is not None and scored_distance is not None:
            lm3_error = abs(
                haversine_m(lm3.lat, lm3.lon, scored.lat, scored.lon) - scored_distance
            )
    chosen_to_lm = (
        haversine_m(chosen.lat, chosen.lon, lm.lat, lm.lon)
        if chosen is not None and lm is not None
        else None
    )
    return CleanHoldoutCase(
        profile_key=profile_key,
        pair_run_ids=[pair[0].run_id, pair[1].run_id],
        disambiguation_run_id=(
            disambiguation_observation.run_id
            if disambiguation_observation is not None
            else None
        ),
        scored_run_id=scored.run_id,
        baseline_m=fit.baseline_m,
        spread_m=fit.spread_m,
        status=fit.status,
        disambiguation_method=decision.method,
        off_baseline_m=off_baseline_m,
        disambiguation_separation_m=separation_m,
        chosen_side=chosen.side if chosen is not None else None,
        chosen_error_m=chosen_error,
        oracle_error_m=min(errors) if errors else None,
        worst_error_m=max(errors) if errors else None,
        lm_error_m=lm_error,
        lm3_error_m=lm3_error,
        chosen_to_lm_m=chosen_to_lm,
    )


def summarize_clean_holdout(
    cases: Sequence[CleanHoldoutCase], tie_tolerance_m: float = 1.0
) -> dict[str, Any]:
    paired = [
        case
        for case in cases
        if case.chosen_error_m is not None and case.lm_error_m is not None
    ]
    differences = [
        float(case.lm_error_m) - float(case.chosen_error_m) for case in paired
    ]
    wins = sum(1 for value in differences if value > tie_tolerance_m)
    losses = sum(1 for value in differences if value < -tie_tolerance_m)
    ties = len(differences) - wins - losses
    return {
        "cases": len(cases),
        "profiles": len({case.profile_key for case in cases}),
        "disambiguated": sum(1 for case in cases if case.chosen_error_m is not None),
        "ambiguous": sum(
            1 for case in cases if case.disambiguation_method == "ambiguous"
        ),
        "no_third": sum(
            1 for case in cases if case.disambiguation_method == "no_third"
        ),
        "status_counts": {
            status: sum(1 for case in cases if case.status == status)
            for status in sorted({case.status for case in cases})
        },
        "disambiguation_counts": {
            method: sum(1 for case in cases if case.disambiguation_method == method)
            for method in sorted({case.disambiguation_method for case in cases})
        },
        "off_baseline_median_m": _median(
            [case.off_baseline_m for case in cases if case.off_baseline_m is not None]
        ),
        "separation_median_m": _median(
            [
                case.disambiguation_separation_m
                for case in cases
                if case.disambiguation_separation_m is not None
            ]
        ),
        "two_point_chosen": _error_stats([case.chosen_error_m for case in cases]),
        "two_point_oracle": _error_stats([case.oracle_error_m for case in cases]),
        "two_point_worst": _error_stats([case.worst_error_m for case in cases]),
        "lm_remaining": _error_stats([case.lm_error_m for case in cases]),
        "lm_three": _error_stats([case.lm3_error_m for case in cases]),
        "paired_cases": len(paired),
        "paired_two_point": _error_stats([case.chosen_error_m for case in paired]),
        "paired_lm": _error_stats([case.lm_error_m for case in paired]),
        "paired_wins_two_point": wins,
        "paired_losses_two_point": losses,
        "paired_ties": ties,
        "paired_mean_difference_lm_minus_two_point_m": (
            sum(differences) / len(differences) if differences else None
        ),
        "tie_tolerance_m": tie_tolerance_m,
        "spread_median_m": _median([case.spread_m for case in cases]),
        "baseline_median_m": _median([case.baseline_m for case in cases]),
        "chosen_to_lm_median_m": _median(
            [case.chosen_to_lm_m for case in cases if case.chosen_to_lm_m is not None]
        ),
    }
