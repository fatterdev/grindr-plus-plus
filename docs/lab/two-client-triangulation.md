# Two-client triangulation (lab)

Status: **two real two-client runs completed on the A2 Lite Alloy + patched
emulator** (run 2 collinear; run 3 non-collinear with a clean, non-circular
disambiguation metric). Run 3 resolves the mirror geometrically, but the chosen
side is not reliable with real rounded distances, and the 2-point model does not
beat LM. The P30 cannot host the lab module on 194910 (PairIP SIGSEGV); 26.20.0 /
187695 is PairIP-blocked too (§10–§11). The Razr is online and its 26.16.1 clone
starts, but login is blocked by Play Integrity/reCAPTCHA (§12), so the two-phone
run is still pending. This document records the method, the solver, the real run
metrics, the mirror ambiguity, the synthetic control, the device state and the
exact limits. The real metric is held-out prediction consistency, not absolute
accuracy.

**Related:** [Grid distance mapping](grid-distance-mapping.md),
[vision.md](../vision.md), [ADR 0002](../adr/0002-settings-hook-truthfulness.md)

## 1. Hypothesis

Two observers A and B at known coordinates, each with a Grindr-reported distance
to the same profile, should constrain the profile better than one observer with
three or more sequential observations. The claim is only useful if it is
measured:

- the two-circle solution has **two mirror candidates** across the A-B baseline;
- the ambiguity must be reported, not hidden;
- a disambiguation criterion must be explicit and independent of the held-out
  observation used for scoring;
- the comparison with the existing single-client Levenberg-Marquardt (LM) solver
  must use held-out prediction error, not residual on the fitted points.

## 2. Method

### 2.1 Two-point solution

For observers A/B with distances `dA`, `dB`, baseline length `L`:

```text
a = (dA^2 - dB^2 + L^2) / (2L)
h^2 = dA^2 - a^2
```

`a` is the signed distance along the baseline from A to the foot of the
perpendicular; `h` is the perpendicular offset. The two candidates are:

```text
F = A + a * unit(B - A)
C1 = F + h * normal(B - A)
C2 = F - h * normal(B - A)
```

The implementation works in a local ENU plane (same approximation as the
existing LM solver), which is adequate for the short baselines used here
(hundreds of metres to a few kilometres).

Statuses:

| status | meaning |
|---|---|
| `ok` | two mirror candidates |
| `tangent` | one candidate (`h ~ 0`) |
| `no_intersection` | the distance circles do not meet; `gap_m` is the closest approach |
| `degenerate` | A and B are the same point; no baseline |

The **mirror spread** is `2h`. It is a direct measure of the geometric
ambiguity: a large spread means the two observers cannot distinguish the two
sides without an extra criterion.

### 2.2 Disambiguation

`disambiguate_two_point` supports these explicit criteria:

| criterion | how it chooses | notes |
|---|---|---|
| `bounds` | keeps candidates inside `lat_min,lon_min,lat_max,lon_max` | strongest when the lab area is known |
| `fuzzed` | closest to the server `fuzzedLat/fuzzedLon` | server-provided, may be coarse |
| `prior` | closest to a previous estimate | not independent if the prior came from the same data |
| `heldout` | lowest predicted-distance error on a third observation | **must not** be used when that observation is later scored |

`auto` tries bounds, then fuzzed, then prior, then held-out. The chosen method
and both candidate coordinates are written to `two_point.csv`; ambiguous rows
keep `chosen_*` empty.

### 2.3 Held-out metric

For a profile with at least three distinct observations:

1. hold one observation out;
2. fit the 2-point model on two of the remaining observations;
3. predict the distance to the held-out observer and compare it with the
   observed distance;
4. fit the LM solver on all remaining observations (and on exactly three for the
   `lm_three` row) and compute the same prediction error;
5. report the **chosen** candidate error, the **oracle** error (best mirror
   candidate) and the **worst** candidate error.

Without a ground-truth profile location, this is a **prediction-consistency**
metric, not absolute accuracy. The oracle/worst pair bounds the cost of the
mirror ambiguity. Paired cases use a 1 m tie tolerance.

### 2.4 Multi-device association

- Each capture carries `deviceId`, `windowId` and the device timestamp.
- The orchestrator starts both clients in the same window; `windowId` is
  authoritative for association.
- Observations are deduplicated by `(device, window, profile, coordinate)`;
  repeated captures of the same cell collapse to the median-distance
  observation.
- Profiles seen by one client only are kept for the single-client LM solver but
  never produce a two-point pair.
- When `windowId` is absent, pairing falls back to normalized timestamps within
  `--max-time-delta` (default 180 s).
- The manifest stores the observed device/host offset (`clockSkewMs`). This is a
  diagnostic, not a synchronized clock: it includes app launch latency. The
  window ID, not the raw clock, is the association key.

The on-device protocol was extended with `deviceId`, `windowId` and
`hostStartedAtMs` in the session request/header, and `deviceId`/`windowId` on
each event. Old JSONL lines without these fields remain valid; the host falls
back to the containing directory and timestamp tolerance. The Kotlin
`GridLabProtocolTest` covers the new fields and the legacy-line case.

## 3. Tooling

### 3.1 Two-device capture

```bash
python tools/lab/grid_distance_mapping.py run-pair \
  --serial-a <a2-lite> --package-a com.grindrapp.android \
  --manager-package-a dev.fatter.gpp.alloy --device-id-a a2 \
  --serial-b <second-device> --package-b com.grindrapp.android.plus \
  --manager-package-b dev.fatter.gpp.morphe --device-id-b b \
  --center 45.4642,9.1900 \
  --baselines 0.005,0.01,0.02 --repeat 3 --axis lon \
  --throttle 30 --settle 5 \
  --out tmp-grid-lab/two-client
```

`run-pair` writes the same `windowId` to both clients, starts them back-to-back,
waits for both stable sessions, pulls them into `raw/<device>/`, records the
observed clock offset, restores the previous forced locations and removes the
lab marker unless `--keep-marker` is set. Explicit windows can be supplied with
`--pairs "label:latA,lonA:latB,lonB;..."`.

The lab is activated only by the marker
`Android/data/<grindr-package>/files/grid-lab/enabled`. There is no Settings
toggle and no behavior change when the marker is absent.

### 3.2 Offline analysis

```bash
python tools/lab/grid_distance_mapping.py analyze \
  --out tmp-grid-lab/two-client \
  --first-n 24 --columns 3 --rows 3 \
  --disambiguation auto \
  --bounds 45.44,9.16,45.49,9.22
```

Outputs:

| file | content |
|---|---|
| `observations.csv` | per-run observations, labels and hashed keys |
| `triangulation.csv` | single-client LM result |
| `two_point.csv` | both mirror candidates, chosen side, method, spread, residual |
| `holdout.csv` | per-held-out 2-point/oracle/worst/LM errors |
| `summary.json` | mode, devices, association, aggregate metrics |
| `report.md` | human-readable report |

Single-device mode is unchanged: flat `raw/*.jsonl` files still work and still
produce the original `triangulation.csv`/`report.md`.

### 3.3 Tests

```bash
python -m unittest discover -s tools/lab -p "test_*.py" -v
```

Coverage includes exact synthetic solutions, mirror ambiguity, degenerate
baseline, disjoint circles, tangent case, noise, bounds/fuzzed/held-out
disambiguation, held-out prediction, multi-device pairing, duplicate collapse,
timestamp tolerance, clock-skew normalization, JSONL backward compatibility and
the full two-device analysis pipeline.

## 4. Device and account status

| device | state | lab delivery |
|---|---|---|
| Mi A2 Lite (Android 15, Magisk + Vector) | stock Grindr 26.16.1 / 179451, new lab account | Alloy `dev.fatter.gpp.alloy` 5.0.0-dev-e9c103c installed; `GridLab active (hooks=8)` verified with the marker |
| Emulator `emulator-5554` | patched stock Grindr 26.16.1 / 179451, same account; used as the second client (virtual device) | `com.grindrapp.android` rebuilt with the local embed `5.0.0-dev-a687006` (debuggable), Manager `dev.fatter.gpp.morphe` 5.0.0-dev-a687006; `GridLab active (hooks=8)` and `run-as` pull verified |
| Huawei P30 Pro (Android 10, rootless + Shizuku 13.6.0) | stock 26.23.0 / 194910, same account; the old stock account was logged out with explicit user approval | Manager `dev.fatter.gpp.morphe` 5.0.0-dev-a687006 installed; the 194910 rootless clone was built and installed, then **uninstalled** after `libpairipcore.so` SIGSEGV. Not a lab client. |
| Razr 50 Ultra (Android 16, rootless) | stock 194910 / 26.23.0; clone 26.16.1 / 179451 starts and loads the hooks | Manager `5.0.0-dev-8614e4c`; clone login blocked by Play Integrity/reCAPTCHA, so it is not yet a lab client (§12) |

A new fictitious account was created on the non-rooted P30 stock and verified
via SMS with a dedicated number; credentials stay local and are not in this
repository. It is not the old lab account. The same account was logged in on the
A2 Lite Alloy, the patched emulator and the P30 stock at the same time; all
three sessions stayed active during the checks. This is evidence that Grindr
allows concurrent sessions for this account/build, not a guarantee for every
version or region.

## 5. Real two-client run

The run used the A2 Lite Alloy as client A and the patched emulator as client B.
The emulator is a virtual fallback, not a phone; the P30 could not host the lab
module (see below).

```bash
python tools/lab/grid_distance_mapping.py run-pair \
  --serial-a 17a3c47f0305 \
  --package-a com.grindrapp.android --manager-package-a dev.fatter.gpp.alloy \
  --device-id-a a2 \
  --serial-b emulator-5554 \
  --package-b com.grindrapp.android --manager-package-b dev.fatter.gpp.morphe \
  --device-id-b emu \
  --center 45.4642,9.1900 \
  --baselines 0.005,0.01,0.02 --repeat 3 --axis lon \
  --throttle 30 --settle 5 --stable-seconds 6 --min-events 4 \
  --max-wait 75 --launch-timeout 45 \
  --out tmp-grid-lab/two-client-run2
```

Dataset: `tmp-grid-lab/two-client-run2` (local, git-ignored, not committed):
9 windows (3 baselines × 3 repeats), 18 device runs, **439 unique profiles**,
36 profiles with a two-device pair, 403 profiles seen by one client only. The
location spoofing was confirmed from the raw `forced` field:

| client | forced coordinates (window A/B) |
|---|---|
| A2 Lite | `45.4642,9.1875`, `45.4642,9.185`, `45.4642,9.18` |
| Emulator | `45.4642,9.1925`, `45.4642,9.195`, `45.4642,9.2` |

The observed device/host offsets were 3.5–9.9 s (includes app launch latency);
association used the explicit `windowId`, not the raw clock.

### 5.1 Association and pair yield

| metric | value |
|---|---:|
| windows | 9 |
| device runs | 18 |
| unique profiles | 439 |
| profiles with a two-device pair | 36 |
| profiles seen by one client only | 403 |
| two-point profile/window pairs | 127 |
| `ok` pairs | 44 |
| `no_intersection` pairs | 83 |
| ambiguous `ok` pairs (no fuzzed/bounds/prior) | 44 |
| median spread, `ok` pairs | 53.5 m |
| median baseline, `ok` pairs | 389.9 m |
| median gap, `no_intersection` pairs | 79.9 m (range 7.9–469.9 m) |

All 44 usable pairs are at the shortest baseline (0.005° ≈ 390 m). The 0.01°
pairs are all `no_intersection`; the 0.02° windows produced no usable two-point
pair at all (the common-profile set was too small). The 2-point model is
therefore **conditional on a short baseline and consistent distances**.

### 5.2 Held-out prediction

305 held-out cases had a 2-point pair with candidates; 55 of them also had
enough remaining observations for the LM solver. All 305 cases are at the 0.005°
baseline.

| model | cases | RMSE | MAE | median |
|---|---:|---:|---:|---:|
| 2-point, oracle candidate | 305 | 157.0 m | 100.3 m | 51.0 m |
| 2-point, worst candidate | 305 | 157.0 m | 100.3 m | 51.0 m |
| 2-point, chosen | 0 | — | — | — |
| LM, all remaining observations | 55 | 248.5 m | 234.1 m | 220.5 m |
| LM, three remaining observations | 55 | 283.8 m | 257.5 m | 257.2 m |

Paired 55-case subset (same held-out targets):

| model | MAE | RMSE | wins vs LM |
|---|---:|---:|---:|
| 2-point, oracle | 193.7 m | 217.1 m | 43 / 55 |
| 2-point, worst | 193.7 m | 217.1 m | 43 / 55 |
| LM | 234.1 m | 248.5 m | — |

The oracle and worst candidates are numerically identical on this dataset:
choosing the other side of the baseline does not change the **predicted
distance** to the held-out observer. The mirror ambiguity is therefore
**positional**, not distance-predictive: the main `ok` pairs have a median
candidate spread of 53.5 m, but the held-out distance error is insensitive to
which side is chosen. There is no fuzzed point in the real captures (0 of 9,120
`ProfileItemData` events carried `fuzzedLat/fuzzedLon`), and the map bounds did
not separate the candidates, so the chosen side remains unresolved.

### 5.3 Third-observation disambiguation (collinearity check)

A separate pass used a third observation only to choose the mirror side and a
fourth, different observation only for scoring. Profiles with at least four
distinct observations: 145 profiles, 748 cases.

| model | cases | RMSE | MAE | median |
|---|---:|---:|---:|---:|
| 2-point, chosen by third observation | 0 | — | — | — |
| 2-point, oracle candidate | 748 | 113.9 m | 59.7 m | 0.0 m |
| 2-point, worst candidate | 748 | 113.9 m | 59.7 m | 0.0 m |
| LM, all except the scored observation | 454 | 147.1 m | 113.7 m | 111.2 m |

All 748 cases remained **ambiguous**: the third observation could not separate
the mirror candidates. The reason is geometric, not just missing fuzzed data:
all windows in this run moved only longitude, so every observer lies on the same
latitude line. A third observer on that line is equidistant to both mirror
candidates. The 2-point oracle is still better than LM (59.7 m vs 113.7 m MAE),
but the side is unresolved. A non-collinear third coordinate (a north/south or
diagonal window) is required for this criterion to work.

### 5.4 Grid context

| metric | value |
|---|---:|
| first-N boundary median | 173 m |
| first-N boundary range | 135 m – 40.3 km |
| entry / exit events | 432 / 408 |
| overlap median | 0% |
| single-client LM profiles | 87 |
| LM residual ≤ 150 m | 59 |
| LM residual median | 123 m |

The first-N set is almost completely re-randomized between windows (0% median
overlap), and one outlier at 40.3 km shows that the first page is not a stable
distance band. The 2-point pairs are a small common subset of a much larger,
rapidly changing population.

### 5.5 Interpretation

- On the only usable baseline, the 2-point model predicts the held-out
  **distance** better than the single-client LM on the paired subset: 193.7 m
  vs 234.1 m MAE, 43 wins out of 55. This supports the hypothesis for
  **distance consistency**, not for a unique position.
- The mirror side is unresolved and the two candidates are both consistent with
  the held-out distance; the main pair spread is 53.5 m (median), and the
  held-out spread is larger (376 m median). Without fuzzed coordinates, bounds
  or a prior, the 2-point result is a pair of positions, not one position.
- 83 of 127 pairs (65%) do not intersect at all; the median gap is 79.9 m. The
  0.01°/0.02° baselines produced no usable pairs. Grindr's rounded/fuzzed
  distances make the two-circle model fragile, especially as the baseline
  grows.
- The claim "two points are more precise than a single client with 3+ points"
  is therefore **not generally proven**. It is conditionally supported for
  distance prediction at 0.005° on a small common-profile subset, with a high
  failure rate and an unresolved positional ambiguity.

## 6. Synthetic control

The solver was also checked on an exact synthetic dataset in
`tmp-grid-lab/synthetic-pair` (local, git-ignored, not committed). It is a
math/plumbing control, not a Grindr measurement. Two windows, two device IDs,
four profiles P01-P04, exact distances from a known target; baselines 0.01° and
0.02°, median baseline 1.07 km, 8 profile/window pairs, 16 held-out cases.

| model | cases | RMSE | MAE | median |
|---|---:|---:|---:|---:|
| 2-point, disambiguated (fuzzed) | 16 | 0.019 m | 0.018 m | 0.017 m |
| 2-point, oracle candidate | 16 | 0.019 m | 0.018 m | 0.017 m |
| 2-point, worst candidate | 16 | 709.8 m | 490.9 m | 386.2 m |
| LM, all remaining observations | 8 | 0.016 m | 0.016 m | 0.016 m |
| LM, three remaining observations | 8 | 0.016 m | 0.016 m | 0.016 m |

Median mirror spread: **1.33 km**. Paired cases: 8; all 8 are ties within the
1 m tolerance because both models recover exact synthetic distances.

Without the fuzzed coordinates, all 8 pairs remain **ambiguous**; the chosen
error is undefined, the oracle is 0.018 m MAE and the worst candidate is
490.9 m MAE. Supplying bounds that contain only the north side resolves all 16
held-out cases via `bounds`, with 0.018 m MAE. This shows that a reliable
disambiguator makes 2-point as good as LM on exact data; without one, the mirror
ambiguity is about 1.3 km and the wrong side costs hundreds of metres. Real
Grindr distances are rounded/fuzzed, so the real errors above are larger.

## 7. What was not possible, and why

1. **P30 as a lab client**: the 194910 rootless clone installed but crashed in
   `libpairipcore.so` (SIGSEGV), the documented PairIP limit. The 26.20.0 /
   187695 fallback was tested on 2026-11-10: Play serves it (minSdk 26 with an
   SDK 29 profile), but the clone crashes in the same PairIP native path (§10).
   The LSPatch `--injectdex` experiment kept the real DEX in the wrapper, but
   the loader still extracts `origin.apk` and rewrites `sourceDir`, so the crash
   is unchanged (§11). The Razr builds (26.16.1 / 179451 and 26.19.0 / 185656)
   have `minSdk=32`; the P30 runs Android 10 (API 29) and cannot install them.
2. **Razr 50 Ultra**: now online and repatched to a 26.16.1 / 179451 clone that
   starts and loads the hooks, but the clone cannot log in: the Play
   Integrity-backed reCAPTCHA SDK does not produce a token (§12). The stock
   194910 is intact; the two-phone run is not executed yet.
3. **Real second phone**: the second client in run 2/3 is still the emulator, a
   virtual fallback, not a physical phone.
4. **Fuzzed-coordinate disambiguation**: the server omitted `fuzzedLat/fuzzedLon`
   in all real `ProfileItemData` events, and map bounds did not separate the
   mirror candidates. The chosen side is therefore unresolved.
5. **Non-collinear disambiguation**: run 2 moved only longitude, so the
   observers were collinear and all 748 third-observation cases were ambiguous.
   Run 3 added east/north/diagonal pairs plus off-baseline disambiguation
   windows: the mirror is now resolved geometrically (91/97), but the chosen
   side is not reliable with ~200 m distance noise against a ~417 m mirror
   separation (§11). Non-collinearity is necessary, not sufficient.
6. **Ground truth**: none. The held-out metric is prediction consistency, not
   absolute accuracy.
7. **Server-enforced ranking**: first-N composition, boosted/roaming profiles
   and hidden distances are observed, not controlled. No bypass was attempted.
8. **Simultaneous sessions**: three sessions (A2 Lite, emulator, P30 stock)
   stayed active in this configuration; this is evidence, not a guarantee for
   every version or region.

## 8. Next steps

- Run 3 shows the mirror is resolvable geometrically but the side choice is
  noise-limited. Next: a **conservative side choice** (force a side only when
  the third-observation separation exceeds the measured noise floor), more
  common profiles, and independent disambiguators (fuzzed point, bounds,
  prior) kept separate from scoring.
- To repeat the run on two physical phones: the Razr is online but its 26.16.1
  clone is blocked at login (Play Integrity/reCAPTCHA, §12). Fix the clone login
  (skip the reCAPTCHA SDK call) or use a same-package patched build; then run
  the prepared command.
- The loader rewrite of `sourceDir` was tested and rejected (§12). The remaining
  PairIP variables are package-name control in a secondary user, native
  signature/APK-hash instrumentation, and a stock VM-state dump at the first
  `executeVM`.
- Keep the shortest baseline (0.005°) for pair yield; the 0.01°/0.02° baselines
  did not produce usable two-circle geometry with these rounded distances.
- For the mirror, use a **longer off-baseline lever** (1.5–2 km) and/or multiple
  third observations: run 3's ~417 m separation against ~200 m noise is why the
  side choice was ~50/50. Non-collinearity is necessary, not sufficient.
- Use a position metric with ground truth if available; otherwise report the
  pair spread and the oracle/worst bounds alongside the distance error.


## 9. Safety and data handling

- Raw sessions contain profile IDs/names and stay in `tmp-grid-lab/` (ignored by
  git); they are never committed.
- Reports use stable `Pxx` labels and hashed profile keys.
- Credentials, PINs and the Maps API key are never written to the repo, docs,
  commits or JSON outputs. The Maps key remains only in the Manager config.
- UK coordinates are not used; the lab aborts on the age-verification dialog.
- The account is throttled (`--throttle` default 30 s) and no real user is
  contacted.

## 10. 2026-11-10 parallel tracks — PairIP phase 2 and Play 187695

Two parallel lab tracks closed the remaining P30 question and re-checked the
PairIP blocker. Both branches were merged into the integration branch after
their unit tests and builds passed.

### Track B — Play 187695 / 26.20.0

- Play **serves 187695** (no refusal): the tip is 194910 / 26.23.0, but an
  explicit `delivery.resolve(..., 187695, ...)` returns base + arm64 + xxhdpi.
- The product profile `px_9a` (SDK 35) gets a **minSdk 32** variant; a lab
  SDK 29 profile gets **minSdk 26**, compatible with the P30.
- Bundle (git-ignored): `tmp-grid-lab/gplay-187695/gplay-187695-sdk29.zip`,
  SHA-256 `76add7f4e354a74827613bcde8abf599a50c26eb4d973475343cbe43bb846cbb`;
  all splits are `versionCode=187695`.
- The 26.20.0 clone **installs** on the P30 but **crashes in
  `libpairipcore.so`** (SIGSEGV, mapped offset `0x140d000`) before login:
  187695 is PairIP-protected too, so it does not unblock the P30 rootless
  channel. Stock 194910 was left untouched and the clone was removed.
- The manager override is lab-only (`requestedVersionCode`, default `0` keeps
  the pack-aware behavior); the debug probe/clone activities exist only in
  `morpheDebug`. Details: [gplay-187695.md](gplay-187695.md).

### Track A — PairIP 194910 phase 2

- Stock in-memory dump on the ARM64 A2 Lite: `libpairipcore.so` is
  **byte-identical to disk** (no self-modification); `libsqliteJni.so` differs
  in one 50,923-byte block (`0x48778..0x54f28`), exactly what
  `pairip-decrypt/194910/` already contains. **The pack is correct; no pack v2.**
- The clone crash is **not caused by Morphe B**: stock origin APK, stock
  encrypted `libsqliteJni`, and a faked Play certificate all crash identically
  at `libpairipcore.so+0x470f4` (fault `0x005f5e3333841dda`).
- The remaining delta is the **LSPatch embed runtime**: the PairIP VM reads its
  raw asset (`assets/8aIgK4uyDE1ZHC20`, `\0IAP\x02`) and dereferences a garbage
  pointer before any Java PairIP check. No bypass is claimed.
- `PairIpStaticDecrypt` now selects the pack by the host `versionCode`
  (fail-soft on ambiguity), so a device carrying both 185656 and 194910 cannot
  splice the wrong image.
- The A2 Lite was restored to stock 26.16.1 + Alloy (scope and hook-summary
  baseline intact); the `.plus` clone was reinstalled but needs a fresh login
  (the Keystore session was lost on uninstall). Details:
  [pairip/PHASE2_194910.md](pairip/PHASE2_194910.md).

**Consequence for the two-client lab:** the P30 remains unavailable as a second
physical client on both 194910 and 187695. The A2 Lite + patched emulator pair
remains the working configuration. LSPatch **in-place** was tested in §11: it
keeps the DEX in the wrapper but the loader still rewrites `sourceDir` to the
extracted `origin.apk`, so the crash is unchanged. Next is a loader rewrite (or
a package-name control), then VM init RE; see the phase-2 report for the full
next-step list.

### Integration verification

Merged order: **Track B, then Track A**. Both worktrees and branches were kept;
nothing was pushed. On the integration branch:

- Python lab tests: **42/42 OK**.
- `:app:testMorpheDebugUnitTest`: OK (`PairIpStaticDecryptTest` 9/9,
  `PlayGrindrDownloadStepTargetTest` 4/4).
- `assembleMorpheDebug`, `assembleEmbedDebug`, `assembleAlloyDebug`: OK.
- `scripts/validate_mapping_packs.py`: PASS (tip 194910 has a pack).

## 11. 2026-11-10 round 2 — non-collinear run 3 and LSPatch in-place

Two more parallel tracks: a non-collinear capture with a clean disambiguation
metric, and an LSPatch `--injectdex` experiment on the P30. Merged order:
**Track C, then Track D**.

### Track C — non-collinear run 3

- 10 windows (east/north/diagonal pairs ×2, `disamb-n/s`, `holdout-sw/ne`),
  20 device runs, 12 min; 540 unique profiles, 72 with a two-device pair.
- 298 profile/window pairs: **233 `ok` (78%)**, 65 `no_intersection`; median
  baseline 556 m, median mirror spread 501.6 m.
- Clean metric (`evaluate_clean_holdout`): the 2-point pair, the disambiguation
  observation and the scored observation are three different observations.
  98 cases / 34 profiles: **91 disambiguated (93%)**, 6 ambiguous, 1
  `no_intersection`.
- 2-point chosen: MAE **456.5 m**; LM: **454.5 m**; 44 wins / 43 losses / 4 ties.
  Oracle 345.5 m, worst 569.5 m. The chosen side is ~50/50 (49 oracle, 42 worst);
  two independent third observations agree 43 times and disagree 47.
- Conclusion: non-collinearity **resolves the mirror geometrically** (0/748 in
  run 2 → 91/97), but the side choice is **not reliable** with Grindr's rounded
  distances (~200 m inconsistency vs ~417 m separation). The 2-point model does
  **not beat LM** on distance or on a verifiable position. Detailed report:
  [noncollinear-run3.md](noncollinear-run3.md).

### Track D — LSPatch `--injectdex` on 187695

- Lab-only `injectDex` flag (default `false`) added through `PatchBackend` →
  `MorpheOrchestrator` → `PatchApkStep` → `Installation.installLabBundleAsClone`.
  `--injectdex` keeps the real DEX in the wrapper (`classes.dex`…`classes11.dex`).
- But LSPatch still writes `assets/lspatch/origin.apk`, extracts it to
  `cache/lspatch/origin/` and points `sourceDir` at that copy before loading
  PairIP. The clone crash is **unchanged**: `libpairipcore.so`, PC `0x315e4`,
  map offset `0x140d000`, same fault/registers as the control without
  `--injectdex`. The phase-2 hypothesis ("the VM reads the DEX from
  `sourceDir`") is neither confirmed nor refuted: this experiment does not
  change what `sourceDir` points to.
- `--injectdex` also shadows the loader's Kotlin (`kotlin.Unit`, `Intrinsics`)
  with Grindr's R8 classes, breaking the Vector bootstrap before `SigBypass`.
  Product default remains `false`; do not expose it in the UI. Details:
  [lspatch-inplace.md](lspatch-inplace.md).

### Integration verification

- Python lab tests: **49/49 OK**.
- `:app:testMorpheDebugUnitTest`: OK (PairIp 9/9, Play 4/4).
- `assembleMorpheDebug`, `assembleEmbedDebug`, `assembleAlloyDebug`: OK.
- `scripts/validate_mapping_packs.py`: PASS (tip 194910 has a pack).

## 12. 2026-11-11 round 3 — Razr real phone and PairIP loader/VM

Two more tracks: promote the Razr 50 Ultra to a real second phone, and test
whether the LSPatch loader / PairIP VM init can be changed to avoid the crash.
Merged order: **Track E, then Track F**.

### Track E — Razr 26.16.1 clone and login blocker

- The Razr (rootless, Android 16) now carries a **26.16.1 / 179451** clone built
  from the lab bundle; it installs, starts without a PairIP crash, and loads the
  module with the same baseline as the A2 Lite (`enabled=20, partial=3,
  skipped=5, disabled=1, failed=0, total=29`). Stock 194910 is untouched.
- Login is blocked: three attempts end on the generic "Something went wrong"
  banner; the log shows `reCAPTCHA SDK failed to produce a token` (Play Integrity
  request `cloudProjectNumber=676451317595`). `CloneLoginCompat` forces two flags
  but does not stop the SDK call. A concurrent-session limit on the shared
  account is an open alternative cause.
- Therefore the A2 Lite + Razr two-client run was **not executed**; the prepared
  command (same windows as run 3, wireless serial) is in
  [razr-two-phone.md](razr-two-phone.md).
- Supporting fix: `ManifestPatcher` wrote a Kotlin `Boolean` to an AXML
  `TYPE_INT_BOOLEAN` as `0`, so `debuggable` could never be enabled. The lab
  clone now coerces `debuggable` to 1/0; LSPatch still rewrites the final value
  to false, so `run-as` remains unavailable (the session file is pulled with
  `adb pull`).

### Track F — LSPatch loader and PairIP VM init

- The loader patch is real: `LSPApplication.createLoadedApkWithContext()` was
  modified (A2) to keep `ApplicationInfo.sourceDir` on the wrapper and skip the
  `assets/lspatch/origin.apk` extraction. Runtime proof:
  `LAB-A2 sourceDir: /data/app/com.grindrapp.android.plus-.../base.apk`, no
  `LSPatch: Extract original apk`.
- The PairIP crash is **unchanged**: 187695 at `libpairipcore.so+0x315e4`
  (faults `0x7cf7a00000` / `0x7d58a00000`), 194910 at `+0x470f4` (fault
  `0x5f5e3333841dda`). The `sourceDir`/`origin.apk` hypothesis is **rejected**
  on both builds.
- VM analysis: `executeVM` is `libpairipcore.so+0x6947c` (187695) and `+0x6bda4`
  (194910), registered via `RegisterNatives`. On 187695 the crash is in the
  FNV-1 helper `sub_315b0` with a corrupt descriptor length; on 194910 it is the
  hash-table lookup at `0x470f4` with an unrelocated asset word. The VM asset is
  byte-identical to stock; the corruption is runtime state.
- Next variables: package-name control in a secondary Android user (no stock
  touch), native signature/APK-hash instrumentation, and a stock VM-state dump
  on a rooted device at the first `executeVM`. No bypass is claimed. Details:
  [lspatch-loader-vm.md](lspatch-loader-vm.md).

### Integration verification

- Python lab tests: **49/49 OK**.
- `:app:testMorpheDebugUnitTest`: OK (PairIp 9/9, Play 4/4).
- `assembleMorpheDebug`, `assembleEmbedDebug`, `assembleAlloyDebug`: OK.
- `scripts/validate_mapping_packs.py`: PASS (tip 194910 has a pack).
- `app/libs/lspatch.jar` restored to its original SHA-256
  (`378E2732…83F1DC`).
