# Non-collinear two-client run (lab, run 3)

Status: **real two-client run completed on the A2 Lite Alloy + patched emulator.**
Run 2 was collinear (longitude only) and left 748/748 third-observation cases
ambiguous. This run adds non-collinear geometry and a **clean** (non-circular)
disambiguation metric: the third observation chooses the mirror side, a
*different* observation is used for scoring. The metric is implemented in
`tools/lab/grid_lab_analysis.py` (`evaluate_clean_holdout`,
`summarize_clean_holdout`) and exposed by `analyze` / `run-pair`.

**Related:** [Two-client triangulation](two-client-triangulation.md),
[Grid distance mapping](grid-distance-mapping.md), [vision.md](../vision.md)

## 1. Question

1. Does a third observation **off the A-B baseline** resolve the two-point
   mirror ambiguity that run 2 could not resolve?
2. Does the two-point model beat the single-client Levenberg-Marquardt (LM)
   solver on a held-out observation, including the positional part?
3. Can the metric be made **non-circular** (never score the observation that
   chose the side)?

## 2. Method

### 2.1 Clean metric

Three roles, never the same observation in two roles:

| role | source | use |
|---|---|---|
| pair | one window, cross-device, longest usable baseline | two-circle fit |
| disambiguation | `disamb-*` windows | choose the mirror side only |
| scored | `holdout-*` windows | measure the prediction error only |

For every profile with at least four distinct observations:

1. pick the best cross-device pair inside a single pair window (longest
   `ok` baseline; `no_intersection` pairs are used only if no `ok` pair exists);
2. for every scored observation, choose the most discriminative *different*
   observation from the disambiguation role
   (`|pred(C1) - pred(C2)|` is maximal);
3. call `disambiguate_two_point(fit, held_out=[third], method="heldout")`;
4. predict the distance from the chosen candidate to the scored observer and
   compare it with the observed distance;
5. fit LM on pair + third observation (three circles) and compute the same
   prediction error;
6. report `oracle` (best candidate at the scored observation) and `worst`
   (other candidate) to bound the cost of the mirror ambiguity.

The scored observation is never passed to the disambiguation step, and the
disambiguation observation is never scored. This is covered by synthetic tests
(`CleanHoldoutTest`) including a case where using the scored observation as the
disambiguator would manufacture a 0 m error while the clean metric reports the
real inconsistency.

CLI:

```bash
python tools/lab/grid_distance_mapping.py analyze \
  --out tmp-grid-lab/noncollinear-run3 \
  --pair-windows east,north,diag \
  --disambiguation-windows disamb \
  --score-windows holdout \
  --clean-disambiguation heldout
```

`run-pair` accepts the same three role flags and runs the clean analysis after
the capture.

### 2.2 Windows

Base area: 45.4642, 9.1900 (Milan, non-UK; lab coordinates only). Ten windows,
each launched on both clients back-to-back with a shared `windowId`.

| label | role | A (lat, lon) | B (lat, lon) | baseline |
|---|---|---|---:|---:|
| east-r1 | pair | 45.4642, 9.1875 | 45.4642, 9.1925 | ~388 m |
| east-r2 | pair (repeat) | 45.4642, 9.1875 | 45.4642, 9.1925 | ~388 m |
| north-r1 | pair | 45.4617, 9.1900 | 45.4667, 9.1900 | ~553 m |
| north-r2 | pair (repeat) | 45.4617, 9.1900 | 45.4667, 9.1900 | ~553 m |
| diag-r1 | pair | 45.4617, 9.1875 | 45.4667, 9.1925 | ~676 m |
| diag-r2 | pair (repeat) | 45.4617, 9.1875 | 45.4667, 9.1925 | ~676 m |
| disamb-n | disambiguation | 45.4692, 9.1850 | 45.4692, 9.1950 | ~776 m |
| disamb-s | disambiguation | 45.4592, 9.1850 | 45.4592, 9.1950 | ~776 m |
| holdout-sw | score | 45.4592, 9.1850 | 45.4592, 9.1850 | 0 m |
| holdout-ne | score | 45.4692, 9.2000 | 45.4692, 9.2000 | 0 m |

The disambiguation observers are 389–790 m off every pair baseline, so they can
separate the mirror candidates geometrically. The two hold-out windows put both
clients on the same coordinate: they provide two independent distance samples
at one held-out point, not two different points.

### 2.3 Exact commands

```bash
python tools/lab/grid_distance_mapping.py run-pair \
  --serial-a 17a3c47f0305 \
  --package-a com.grindrapp.android --manager-package-a dev.fatter.gpp.alloy \
  --device-id-a a2 \
  --serial-b emulator-5554 \
  --package-b com.grindrapp.android --manager-package-b dev.fatter.gpp.morphe \
  --device-id-b emu \
  --pairs "east-r1:45.4642,9.1875:45.4642,9.1925;east-r2:45.4642,9.1875:45.4642,9.1925;north-r1:45.4617,9.1900:45.4667,9.1900;north-r2:45.4617,9.1900:45.4667,9.1900;diag-r1:45.4617,9.1875:45.4667,9.1925;diag-r2:45.4617,9.1875:45.4667,9.1925;disamb-n:45.4692,9.1850:45.4692,9.1950;disamb-s:45.4592,9.1850:45.4592,9.1950;holdout-sw:45.4592,9.1850:45.4592,9.1850;holdout-ne:45.4692,9.2000:45.4692,9.2000" \
  --throttle 30 --settle 5 --stable-seconds 6 --min-events 4 \
  --max-wait 75 --launch-timeout 45 \
  --out tmp-grid-lab/noncollinear-run3 --skip-analyze

python tools/lab/grid_distance_mapping.py analyze \
  --out tmp-grid-lab/noncollinear-run3 \
  --first-n 24 --columns 3 --rows 3 \
  --disambiguation auto \
  --pair-windows east,north,diag \
  --disambiguation-windows disamb \
  --score-windows holdout \
  --clean-disambiguation heldout
```

Both device locks (`device-17a3c47f0305`, `device-emulator-5554`) were held for
the whole run and released in `finally`. Duration: **12 min 07 s**
(22:48:34–23:00:41 local).

## 3. Results

### 3.1 Capture and association

| metric | value |
|---|---:|
| windows | 10 |
| device runs | 20 |
| stable captures | 20 / 20 |
| unique profiles | 540 |
| profiles with a two-device pair | 72 |
| profiles seen by one client only | 468 |
| max observed device/host offset | 20.1 s (launch latency) |
| distinct forced coordinates seen in raw | 11 |

All 20 captures reached the stable-session threshold (889 event lines each;
one emulator capture 1083). Association used the explicit `windowId`, not the
raw clock. The raw `forced` field confirms the spoofed coordinates; the
location files were restored at the end (A2 Lite back to `45.4642,9.1900`, the
emulator file removed).

### 3.2 Pair yield

| metric | value |
|---|---:|
| profile/window pairs | 298 |
| `ok` | 233 (78%) |
| `no_intersection` | 65 (22%) |
| median baseline (all pairs) | 556 m |
| median mirror spread (`ok`) | 501.6 m |
| pairs by family: east / north / diag / disamb | 81 / 81 / 56 / 80 |

The regular two-point pass reports all 233 `ok` pairs as **ambiguous**: no
capture carried `fuzzedLat/fuzzedLon` and no bounds/prior were supplied, so
there is no independent criterion in that pass. That is expected and is exactly
the gap the clean metric fills.

### 3.3 Clean disambiguation

98 clean cases over 34 profiles (each case = one scored observation):

| metric | value |
|---|---:|
| cases | 98 |
| profiles | 34 |
| disambiguated by the third observation | 91 (93%) |
| still ambiguous | 6 (6%) |
| `no_intersection` pair | 1 (1%) |
| median off-baseline third observation | 638 m |
| median candidate separation at the third | 417 m |
| median pair spread | 522.7 m |
| median pair baseline | 679.1 m |

Pair family in the clean cases: **diag 55** (r1 39, r2 16), **north 39**
(r1 33, r2 6), **east 4**. The pair selector prefers the longest usable
baseline, so the diagonal geometry dominates; the east family is a small
remainder.

The six ambiguous cases are **not** collinear: their third observers are
389–638 m off the baseline, but the observed distance falls so close to the
midpoint between the two candidate predictions that the error difference is
below the 1 m tie threshold (separation 92.7 m for P04/P06, 214.1 m for P110).
This is a data limitation, not a geometry limitation.

**Versus run 2:** 0/748 ambiguous (collinear) → 91/97 resolved (non-collinear).
Non-collinearity does break the mirror geometrically.

### 3.4 Held-out prediction vs LM

| model | cases | RMSE | MAE | median |
|---|---:|---:|---:|---:|
| 2-point, chosen by the third observation | 91 | 578.3 m | 456.5 m | 386.8 m |
| 2-point, oracle candidate | 97 | 438.8 m | 345.5 m | 240.9 m |
| 2-point, worst candidate | 97 | 683.6 m | 569.5 m | 639.5 m |
| LM, pair + third observation | 98 | 572.8 m | 454.5 m | 417.3 m |
| LM, exactly three observations | 98 | 572.8 m | 454.5 m | 417.3 m |

Paired cases (chosen and LM both available): **91**; 2-point wins **44**,
loses **43**, ties **4** (1 m tolerance). Paired MAE: 2-point 456.5 m vs LM
469.6 m.

The chosen error sits between the oracle and the worst bound, almost exactly at
the midpoint: **49 cases chose the oracle side, 42 the worst side**. Two
independent third observations (the two disambiguation windows) agree on the
side in **43** cases and disagree in **47** (1 tie). The side choice is
therefore not empirically stable.

The limiting factor is the distance data, not the geometry:

- the best residual of the third observation against the two candidates is
  **200 m median** (p25 49 m, p75 318 m) while the mirror separation at that
  observer is 417 m median — the inconsistency is of the same order as the
  signal;
- the predicted-distance difference at the **scored** observer is only
  **149 m median** (p25 0.04 m, p75 478 m), so in many cases the side barely
  changes the predicted distance;
- repeat captures of the same profile/device/coordinate (187 repeat pairs)
  give a median absolute distance change of 0 m but a p90 of **102 m**, i.e.
  the server often reuses a value and, when it changes, it moves by ~100 m.

By pair family the comparison is not consistent: diagonal pairs (55 cases)
favour the 2-point slightly (MAE 430 m vs 455 m), north pairs (39 cases)
favour LM (496 m vs 461 m), east pairs are only 4 cases (426 m vs 390 m).

**Position:** the median distance between the chosen candidate and the LM
position is **132 m**, while the median mirror spread is **523 m**. Without a
ground-truth position these are agreement/dispersion diagnostics, not accuracy.

## 4. Interpretation

- The clean metric is non-circular by construction and by test: the observation
  that chooses the side is never the observation that is scored.
- A third observation **off the baseline resolves the mirror geometrically**
  (91/97), unlike the collinear run 2 (0/748). This answers the first question
  positively at the geometric level.
- The chosen side is **not reliable with Grindr's rounded/fuzzed distances**:
  the oracle/worst split is ~50/50, two independent third observations disagree
  ~50/50, and the chosen distance error is statistically indistinguishable from
  LM (44 wins / 43 losses / 4 ties; paired MAE 456.5 m vs 469.6 m).
- Therefore the 2-point model **does not beat LM** on this run, neither on
  distance prediction nor on a verifiable position. It is not worse either.
  The earlier run-2 claim ("2-point predicts distance better than LM on the
  paired subset") does not replicate on the non-collinear geometry.
- Non-collinearity is **necessary but not sufficient**: the third observation
  must also carry a distance that is accurate enough relative to the mirror
  separation. With ~200 m inconsistency against a ~417 m separation, the side
  is close to a coin flip.

## 5. Limits

- **No absolute ground truth.** The metric is held-out distance-prediction
  consistency, not positional accuracy.
- **Rounded/fuzzed distances.** Repeats differ by ~100 m at p90; the third
  observation is inconsistent with the pair solution by ~200 m median.
- **Small common subset.** 540 unique profiles, 72 with a two-device pair, 34 in
  the clean cases. Profiles are not seen in all windows; the clean subset is a
  small, self-selected intersection.
- **Pair selection bias.** The clean metric prefers the longest usable baseline,
  so diagonal pairs dominate (55/98) and east pairs are only 4 cases.
- **Correlated hold-out samples.** The two hold-out windows place both clients
  on the same coordinate, so their 49+49 cases are two samples at one point,
  not independent positions.
- **No fuzzed point.** 0 real captures carried `fuzzedLat/fuzzedLon`; bounds and
  priors were not used for the clean metric (they would be independent
  alternatives, not the third-observation criterion under test).
- **Virtual second client.** The emulator is not a second physical phone.

## 6. Next steps

1. **Conservative side choice.** Only force a side when the third-observation
   separation exceeds the measured noise floor (e.g. > 200 m); otherwise report
   `ambiguous`. This would stop the metric from reporting a 50/50 forced choice
   as a decision.
2. **More pair yield at short baselines.** Keep 0.005° (or try 0.003–0.004°) and
   add more pair windows; the diagonal baseline has the best yield here, but the
   clean subset is still small.
3. **Better disambiguators.** Use the server fuzzed point when present, a map
   bound, or a prior from a previous window; keep them separate from scoring.
4. **More common profiles.** Add windows and repeats to grow the 4+ observation
   subset beyond 34 profiles; the first page is highly re-randomized, so this is
   the main yield constraint.
5. **Position metric with ground truth.** If a known-position lab profile can be
   placed (not a real user), compare chosen/oracle/worst/LM positions directly;
   otherwise keep reporting spread and chosen-vs-LM distance as diagnostics.

## 7. Safety and data handling

- Raw sessions stay in `tmp-grid-lab/noncollinear-run3/` (git-ignored); this
  report uses stable `Pxx` labels and hashed keys only.
- Non-UK coordinates; throttle 30 s between windows; no real user was contacted;
  no login was performed.
- Device locks were held for the whole run and released in `finally`; the
  forced-location files and the lab markers were restored/removed at the end.

## 8. Tests

```bash
python -m unittest discover -s tools/lab -p "test_*.py" -v
```

Result: **49/49 OK**. New coverage: off-baseline third chooses the correct side,
collinear third stays ambiguous, missing third is reported as `no_third`, the
scored observation is never used for disambiguation, a circular variant is
demonstrated to manufacture a 0 m error, and the full clean-role pipeline writes
`clean_holdout.csv` and the report section.
