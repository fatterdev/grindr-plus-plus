# Grid distance mapping (lab)

How to move a spoofed Grindr++ location, capture the Browse grid, and measure which
profiles enter/leave the first available cells. This is a **lab** facility: it is
activated by a marker file in the Grindr clone, not by a user-facing Settings toggle.

**Related:** [vision.md](../vision.md), [e2e-settings-runtime-runbook.md](../e2e-settings-runtime-runbook.md),
[adr/0002-settings-hook-truthfulness.md](../adr/0002-settings-hook-truthfulness.md),
[two-client-triangulation.md](two-client-triangulation.md)

## 1. What is measured

Operational definition used by the tool:

- **First available**: the first **N profile cells** in the observed Home cascade
  order. Default `N = 24` (`--first-n`), which is the first page of the grid.
- **Viewport**: the first `columns x rows` cells actually visible without scrolling
  (`--columns 3 --rows 3` → 9 cells).
- **Order**: construction order of `CascadeProfileItemUiModel` on the Home screen
  (`id` is the profile ID, `key = <profileId>_pageN`). This is the grid order, not
  a distance sort.
- **Distance**: `ProfileItemData.distanceMeters` from the cascade payload. When the
  server omits it, the tool falls back to the fuzzed coordinates
  (`fuzzedLat/fuzzedLon`) and then to the UI distance text. Profiles with none of
  these are reported as **unknown distance** and are excluded from boundary maths.
- **First-N boundary**: maximum known distance among the first N cells. Because
  some cells have hidden distance, the report also shows `known/24` and
  `unknown first-N`.
- **Entry**: profile in the current first-N set but not in the previous run.
- **Exit**: profile in the previous first-N set but not in the current run.
- **Overlap**: Jaccard similarity between consecutive first-N sets.
- **Distance-sorted**: fraction of adjacent grid items whose distance is
  non-decreasing. 100% would mean a pure distance sort; lower values mean the
  server rank includes boosts, roaming, online or personalization.

The first-N boundary is a **distribution**, not a hard radius. The server can
insert promoted/boosted/roaming profiles ahead of closer ones.

## 2. Architecture

```text
tools/lab/grid_distance_mapping.py   host orchestrator (adb only)
  ├─ writes Android/data/<manager>/files/<grindr>.location
  ├─ writes Android/data/<grindr>/files/grid-lab/request.json
  ├─ force-stop + launch the Grindr package
  ├─ waits for a stable session-<runId>.jsonl
  └─ pulls, analyzes, writes JSON/CSV/report

app/src/module/java/dev/fatter/gpp/lab/GridLab.kt
  ├─ activated by grid-lab/enabled
  ├─ hooks ProfileItemData          (profileId, distanceMeters, fuzzed lat/lon)
  ├─ hooks CascadeProfileItemUiModel (grid order, cell, name)
  ├─ hooks CascadeProfileLocation    (fallback domain model)
  └─ hooks CascadeProfileUiData      (fallback profile-details model)
```

The module writes one JSON object per line; it never calls a Grindr endpoint by
itself. The host tool's only network-adjacent action is the existing v4 location
update used by the in-app teleport command (`Client.updateLocation`, called with
`silent = true`), so the server knows the spoofed geohash after the restart.

The three lab class symbols are also listed in the `179451` mapping pack
(`GridLab.PROFILE_ITEM_UI_MODEL`, `GridLab.CASCADE_PROFILE_LOCATION`,
`GridLab.PROFILE_ITEM_DATA`). If a future pack omits them, `GridLab` falls back to
the literal 26.x class names; if the classes are absent, the hook soft-skips and
the remaining sources still work.

### Why not `ProfileRepo`?

`ProfileRepo.getProfilesWithPhotosFlow` is the profile-details flow (profile bar,
photos). It does not carry the Browse grid order or the cascade distance. The grid
uses `ProfileItemData` / `CascadeProfileItemUiModel`; those are the correct existing
APIs for this measurement. The tool does not invent server calls.

### Activation and output

On the device (clone package `com.grindrapp.android.plus`):

```text
/sdcard/Android/data/com.grindrapp.android.plus/files/grid-lab/
  enabled                    # empty marker; remove to disable
  request.json               # runId, lat, lon, label, firstN, columns, rows
  session-<runId>.jsonl      # header + observations
```

On the A2 Lite Alloy path the package is `com.grindrapp.android` and the manager
package is `dev.fatter.gpp.alloy`.

Raw sessions contain profile IDs and display names. They stay in `tmp-grid-lab/`
(git-ignored) and are never committed. The report uses stable `Pxx` labels and
hashed keys.

## 3. Device setup

### Razr 50 Ultra (rootless Morphe clone)

- Clone: `com.grindrapp.android.plus`, Grindr `26.16.1` / `179451`, LSPatch `-l 1`.
- Manager: `dev.fatter.gpp.morphe` (debug build).
- The module is embedded by LSPatch; after a module change the clone must be
  re-patched/reinstalled. The Razr clone was reinstalled during this work with the
  first lab build, but the device went offline before the login/data run; the
  dataset below is from the A2 Lite Alloy (same Grindr `26.16.1` / `179451`).
  Repatch with the latest `:app:assembleEmbedDebug` output before collecting data
  on Razr.
- Re-run on Razr when it is online and logged in:

```bash
python tools/lab/grid_distance_mapping.py run \
  --serial <razr-serial> \
  --package com.grindrapp.android.plus \
  --manager-package dev.fatter.gpp.morphe \
  --center 45.4642,9.1900 --step 0.01 --pattern 5point \
  --settle 5 --throttle 30 --out tmp-grid-lab/razr-26161
```

Repatch outline (same signature, so data/login is preserved):

1. Pull the installed split APKs from `adb shell pm path com.grindrapp.android.plus`.
2. Extract `assets/lspatch/origin.apk` from each patched APK (7-Zip; Python
   `zipfile` rejects the overlapped entries).
3. Build `:app:assembleEmbedDebug` and use
   `app/build/outputs/apk/embed/debug/gpp_v*-embed-debug.apk` as the `-m` module.
4. Run the pinned `app/build/lspatch_temp/lspatch-v1.2.jar` with `-l 1 -f -v -m`
   and the Manager keystore (`cache/keystore.jks`, BKS on device; convert to
   PKCS12 for the host JDK). Do not use `-l 2`.
5. `adb install-multiple -r` the patched base + splits, then log in with the lab
   account. Raw captures and credentials stay local.

### A2 Lite (rooted Vector/Alloy)

- Stock Grindr `com.grindrapp.android`, `26.16.1` / `179451`.
- Alloy `dev.fatter.gpp.alloy` (debug build) with the same `GridLab` module.
- Use `--package com.grindrapp.android --manager-package dev.fatter.gpp.alloy`.

### Emulator

The emulator is a control only. It has no Play-installed Grindr/clone and no lab
login in this workspace; install a matching host build and log in before using it
for data.

## 4. Workaround: location picker is not reachable

Tapping **Current location** opens `BrowseExploreMapActivity` (a map), not a
coordinate picker. The tool therefore writes the forced-location file directly:

```text
/sdcard/Android/data/<manager-package>/files/<grindr-package>.location
```

and force-stops/relaunches Grindr. `GrindrPlus.init` reads the file through
`BridgeService.getForcedLocation`, writes `forced_coordinates`, and the
`LocationSpoofer` hooks apply it. The module also pushes the geohash to the
existing v4 location endpoint so the server-side location changes; otherwise the
first launch can still show the previous city (or a “Welcome Traveler” modal).

The config cache is per-process; editing `grindrplus.json` while the clone is
running does not change the running process. That is why the tool uses the
forced-location file plus a restart instead of editing config in place.

## 5. Procedure

```bash
# Python unit tests (stdlib only)
python -m unittest discover -s tools/lab -p "test_*.py" -v

# 5 points around Milan, ~1.1 km per step
python tools/lab/grid_distance_mapping.py run \
  --serial 17a3c47f0305 \
  --package com.grindrapp.android \
  --manager-package dev.fatter.gpp.alloy \
  --center 45.4642,9.1900 --step 0.01 --pattern 5point \
  --settle 5 --throttle 30 --stable-seconds 6 --max-wait 50 \
  --relaunch-retries 1 --first-n 24 --columns 3 --rows 3 \
  --out tmp-grid-lab/a2-milan-5point
```

The script:

1. saves the previous forced location;
2. activates the lab marker and writes the request;
3. for each coordinate: writes the location file, force-stops, launches, dismisses
   only known onboarding modals (never blindly closes Grindr), waits for a stable
   session, and pulls it;
4. restores the previous location and removes the marker;
5. writes `observations.csv`, `summary.json`, `triangulation.csv`, `report.md`.

`--throttle` is deliberately ≥30 s. Do not spam the account; the grid refresh is
server-driven and the lab account is shared.

### “View Profiles” finding

The map button is not dead code. `BrowseExploreMapFragment` wires it to
`pj4.l()`; that method returns immediately when `this.p` (the selected map
location) is null, and otherwise disables the button and launches the cascade
request. Tapping a map marker first triggers Google's location-accuracy prompt.
In the observed build, tapping **View Profiles** without a selected marker gives
no feedback. This is stock Grindr UX, not a Grindr++ regression; fixing it would
require hooking Grindr's map state or adding an overlay, which is outside this lab
change and was not done.

## 6. Results — A2 Lite Alloy, 26.16.1 / 179451

Device: Mi A2 Lite (Android 15, Magisk + Vector), Alloy
`dev.fatter.gpp.alloy` debug `5.0.0-dev-4cd0aad`; host Grindr `26.16.1` / `179451`;
module log `GridLab active (hooks=6)`.

Dataset: `tmp-grid-lab/a2-milan-5point-2` (local, not committed).
Center `45.4642, 9.1900`; 5-point cross, step `0.01°` (≈1.1 km); N=24; 3×3 viewport.

| run | first-N known | first-N max (known) | unknown first-N | all min | all max | distance-sorted | overlap prev |
|---|---:|---:|---:|---:|---:|---:|---:|
| center | 15/24 | 543 m | 9 | 111 m | 1.01 km | 99% | — |
| north | 16/24 | 591 m | 8 | 111 m | 1.01 km | 97% | 60% |
| east | 16/24 | 577 m | 8 | 111 m | 1.91 km | 97% | 2% |
| south | 15/24 | 1.91 km | 9 | 77 m | 1.91 km | 96% | 0% |
| west | 17/24 | 1.59 km | 7 | 77 m | 1.59 km | 95% | 0% |

Aggregate:

| metric | value |
|---|---:|
| runs | 5 |
| unique profiles | 402 |
| first-N boundary median | 591 m |
| first-N boundary range | 543 m – 1.91 km |
| entry / exit events | 101 / 77 |
| overlap median | 1% |
| triangulated profiles (≥3 observations) | 58 |
| residual ≤ 150 m | 6 |
| residual median | 379 m |

The full per-profile table is in the generated `report.md` (labels only). A few
representative entries/exits from the run:

- North step: 6 entries (111 m–591 m), 6 exits (111 m–456 m); 60% of the first-N
  set survived.
- East step: 23 entries, 23 exits; only 2% overlap.
- South/west steps: 0% overlap; the first-N set is almost entirely replaced.
- The south and west first-N sets include a single promoted/roaming outlier at
  1.91 km / 1.59 km, while the rest of the known distances are 77–577 m.

### Conclusions

1. **The first-N grid is not a stable distance band.** Moving ~1.1 km changes the
   set almost completely (overlap median 1%); only the north step retained a
   majority (60%), consistent with a denser cluster in that direction.
2. **Distance ordering is mostly monotonic but not strict** (95–99%). Boosted,
   roaming, online or personalized profiles can be inserted ahead of closer ones.
   The first-N boundary is therefore a distribution: median 591 m, observed range
   543 m–1.91 km.
3. **Distance is hidden for 7–9 of the first 24 cells.** Treat the boundary as a
   *known-distance boundary*; do not publish 591 m as a hard radius. The report
   shows `known/24` and `unknown first-N` for every run.
4. **Triangulation is possible but noisy.** 58 profiles had ≥3 observations; only
   6 had residual RMS ≤150 m, median residual 379 m. Grindr distances are rounded
   and fuzzed; use the low-residual subset for confident positions, and treat the
   rest as approximate.
5. **The map picker is not a picker.** The reliable lab path is the forced-location
   file + restart (plus the existing v4 location update). The “View Profiles”
   button no-ops until a map location is selected; this is stock UX, documented
   above.
6. **The first page is re-randomized.** A repeat at the same center (smoke run,
   `tmp-grid-lab/smoke`) returned 145 unique profiles and a 2.35 km first-N
   boundary (14/24 known), different from the first center run. Do not attribute
   all overlap changes to location alone; run a same-coordinate control when the
   question is specifically about spatial movement.

## 7. Limitations and safety

- **Server-enforced ranking**: the first-N composition is decided by Grindr, not by
  this tool. The tool observes and reports; it does not bypass paywalls, roles or
  headers.
- **Fuzzed/rounded distances**: `distanceMeters` is approximate and may be hidden.
  Multilateration recovers the disclosed/fuzzed point, not the exact user location.
- **Rate limits**: keep `--throttle` ≥30 s and use small patterns (5 points).
- **UK age verification**: a UK coordinate triggers Grindr's legally mandated age
  verification screen. The tool aborts with a clear error if it detects it. Use a
  non-UK coordinate for this lab.
- **PII**: raw sessions include profile IDs/names. They are local-only; the report
  and this document use labels/hashes. Never commit `tmp-grid-lab/` or the lab
  credentials.
- **Maps key**: the Maps API key lives only in the Manager config
  (`maps_api_key`), never in this repo or in lab output.
- **Razr status**: the Razr clone was reinstalled with the new module but the device
  disconnected before the login/data run; the A2 Lite Alloy run above uses the same
  host version and exercises the same module hooks. Re-run the Razr command when
  the device is online/unlocked and logged in.

## 8. Reproduce the analysis offline

```bash
python tools/lab/grid_distance_mapping.py analyze \
  --serial 17a3c47f0305 \
  --out tmp-grid-lab/a2-milan-5point-2 \
  --first-n 24 --columns 3 --rows 3
```

Inputs: `raw/*.jsonl` plus optional `manifest.json` (collection order). Outputs:
`observations.csv`, `summary.json`, `triangulation.csv`, `report.md`.
