# Two-client triangulation (lab)

Status: **tooling and tests complete; real two-client capture blocked by account
provisioning and device constraints.** This document records the method, the
implemented solver, the synthetic validation, the device state and the exact
blockers. It does not claim real-world accuracy: no real two-client dataset was
collected in this session.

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
| Mi A2 Lite (Android 15, Magisk + Vector) | stock Grindr 26.16.1 / 179451, lab account restored | Alloy `dev.fatter.gpp.alloy` 5.0.0-dev-e9c103c installed; `GridLab active (hooks=8)` verified with the marker |
| Razr 50 Ultra | **offline**, not attached to adb | not repatched/verified in this session |
| Huawei P30 Pro (Android 10, rootless + Shizuku 13.6.0) | stock auto-updated to 26.23.0 / 194910 during the session; the existing stock account was logged out with explicit user approval and is not recoverable without its credentials | Morphe `dev.fatter.gpp.morphe` 5.0.0-dev-ff74cfd installed; the generated clone was 194910 and was **uninstalled** because that rootless clone is PairIP-blocked; signup reached phone verification and is incomplete |
| Emulator `emulator-5554` | fallback/control only; stock data cleared for the signup attempt | clone present, not used for the experiment |

The A2 Lite Alloy module was verified with a marker-only activation and a
non-UK coordinate; the marker was removed afterwards. No Settings toggle was
added or claimed.

### Account provisioning blocker

The requested **new fictitious account** could not be completed without bypassing
server-enforced controls:

- A2 Lite stock signup reached the create-account call and returned
  `FailedInvalidCaptchaToken` / HTTP 403 (`FailedCreateAccountServerForbidden`).
- The emulator signup reached the Play Integrity token request but did not
  complete account creation.
- After the P30 logout was explicitly approved, signup on the non-rooted P30
  passed the earlier captcha/403 stage and reached **phone verification**
  ("Verifica il tuo account"). No phone number was available; no SMS or
  verification bypass was attempted. The signup is incomplete.
- The existing lab account was restored on the A2 Lite after the first attempt
  and was **not** used for the two-client experiment.
- No captcha, Play Integrity, role/header or paywall bypass was attempted.

The P30 stock account was logged out with explicit user approval and cannot be
restored without its credentials. The P30 stock auto-update to 194910 also means
the rootless 194910 clone is not a valid target for this test (native PairIP
SIGSEGV). The P30 cannot install the 26.16.1 APK used on the A2 Lite because
that APK has `minSdk=32` while the P30 runs Android 10 (API 29).

## 5. Synthetic validation

Because the real two-client capture is blocked, the solver was validated on a
synthetic dataset in `tmp-grid-lab/synthetic-pair` (local, git-ignored, not
committed). The dataset has two windows, two device IDs, four profiles P01-P04
and exact distances from a known target. It is a **math/plumbing check**, not a
Grindr measurement.

Configuration: baselines 0.01° and 0.02°, median baseline 1.07 km, 8
profile/window pairs, 16 held-out cases.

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
held-out cases via `bounds`, with 0.018 m MAE. This is the intended reading:

- a reliable disambiguator makes 2-point as good as LM on exact synthetic data;
- without one, the mirror ambiguity is about 1.3 km and picking the wrong side
  costs hundreds of metres;
- real Grindr distances are rounded/fuzzed and sometimes hidden, so real errors
  will be larger than these synthetic numbers.

## 6. What was not possible, and why

1. **Real two-client capture**: no verified new account. A2 Lite signup is
   blocked by captcha/403; the emulator is blocked by Play Integrity; the P30
   signup reached phone verification and no number was available. Using the
   existing lab account would violate the "new account" requirement.
2. **Phone verification**: not bypassed. A dedicated number (or a pre-verified
   account) is required.
3. **Simultaneous same-account sessions**: not tested, because there is no new
   account. Grindr may reject or displace one session; this must be verified
   before claiming coordination.
4. **Razr 50 Ultra**: offline; the clone was not repatched with the latest
   `assembleEmbedDebug` and `-l 1`.
5. **P30 as second client**: stock auto-updated to 194910; the rootless 194910
   clone is PairIP-blocked. A 26.20.0/187695 APK was not available locally, and
   the 26.16.1 APK is not installable on Android 10.
6. **Ground truth**: none. The held-out metric is prediction consistency, not
   absolute accuracy.
7. **Server-enforced ranking**: first-N composition, boosted/roaming profiles
   and hidden distances are observed, not controlled. No bypass was attempted.

## 7. Next steps (need a decision)

To complete the real experiment, one of these is required:

- provide a dedicated phone number for the P30 phone-verification step (the
  code must be relayed locally; no SMS bypass); or
- provide a new lab account that is already verified; or
- approve a different account-provisioning path.

The P30 stock is currently at the phone-verification screen for the pending
signup. Do not tap "INVIA CODICE" without a dedicated number.

Once an account exists, the intended run is:

1. log in the new account on the A2 Lite Alloy (26.16.1) and on a second client
   (Razr clone 26.16.1 with `-l 1`, or P30 with a compatible 26.20.0 build);
2. run `run-pair` with baselines 0.005°, 0.01°, 0.02°, three repeats each,
   `--throttle 30`;
3. verify whether the same account can hold two simultaneous sessions; if not,
   stop and request a second account instead of faking coordination;
4. analyze with `--disambiguation auto --bounds ...` and report chosen/oracle/
   worst, LM comparison, ambiguity and association diagnostics.

## 8. Safety and data handling

- Raw sessions contain profile IDs/names and stay in `tmp-grid-lab/` (ignored by
  git); they are never committed.
- Reports use stable `Pxx` labels and hashed profile keys.
- Credentials, PINs and the Maps API key are never written to the repo, docs,
  commits or JSON outputs. The Maps key remains only in the Manager config.
- UK coordinates are not used; the lab aborts on the age-verification dialog.
- The account is throttled (`--throttle` default 30 s) and no real user is
  contacted.
