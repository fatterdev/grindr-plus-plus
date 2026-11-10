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
    return Session(
        run_id=run_id,
        lat=_as_float(header.get("lat")),
        lon=_as_float(header.get("lon")),
        label=_as_str(header.get("label")) or "",
        events=events,
        header=header,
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
