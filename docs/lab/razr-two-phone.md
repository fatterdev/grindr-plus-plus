# Razr 50 Ultra as a real second phone (lab, Track E)

Status: **blocked at clone login.** The Razr 50 Ultra now carries a working
Grindr++ **26.16.1 / 179451** clone that installs, starts and loads the lab
hooks, but email/password login fails: Grindr shows its generic
"Something went wrong" banner and the log records
`reCAPTCHA SDK failed to produce a token`. The two-client run
(A2 Lite Alloy + Razr) was therefore **not executed** and produced no capture
data. This document records the device state, the exact clone pipeline, the
login evidence and the next steps.

**Related:** [Two-client triangulation](two-client-triangulation.md),
[Non-collinear run 3](noncollinear-run3.md),
[Grid distance mapping](grid-distance-mapping.md)

## 1. Goal

Promote the Razr 50 Ultra from an offline/blocked device to a **real second
phone** for the two-client lab:

1. build and install a Grindr++ 26.16.1 / 179451 clone from the existing lab
   bundle, without touching the stock 194910 install;
2. log the clone in with the shared lab account;
3. run the non-collinear windows and the clean disambiguation metric of run 3
   with client A = A2 Lite Alloy and client B = Razr clone.

Steps 1 and 2 were attempted; step 2 failed, so step 3 did not run.

## 2. Device state

The Razr is rootless (no `su`) and runs Android 16 (SDK 36, arm64). The USB
serial `ZY22KG2HBG` disappeared at ~02:51 when the user unplugged the cable;
**all operations after that used the wireless serial**
`adb-ZY22KG2HBG-OkIuLY._adb-tls-connect._tcp` (same `motorola_razr_50_ultra`,
transport 44). No window was captured, so no serial switch happened mid-window.

| item | before | after |
|---|---|---|
| stock `com.grindrapp.android` | 194910 / 26.23.0, minSdk 32 | **unchanged**, 194910 / 26.23.0 |
| clone `com.grindrapp.android.plus` | 194910 / 26.23.0, PairIP crash | **179451 / 26.16.1**, starts to LoginActivity |
| clone debuggable flag | no | no (see §3.1) |
| Manager `dev.fatter.gpp.morphe` | 5.0.0-dev-4cd0aad | **5.0.0-dev-8614e4c** (morpheDebug) |
| free space | 123 GB | 123 GB |

Before the clone was replaced, the 194910 clone was launched to record the
pre-state: it crashed in `libpairipcore.so` at PC `0x470f4`, map offset
`0x140d000`, fault `0x005f5e3333841dda` — the documented PairIP limit, identical
to the P30 result.

The A2 Lite (`17a3c47f0305`) was not modified: stock 26.16.1 / 179451, Alloy
`5.0.0-dev-e9c103c`, Home focused.

## 3. Method

### 3.1 Lab-only `debuggable` flag

Two lab-only code changes were made (product defaults unchanged):

- `Installation.installLabBundleAsClone(..., debuggable: Boolean = false)`
  forwards the flag to `CloneGrindrStep`;
- `LabCloneActivity` accepts `--ez debuggable true` and logs it.

A third, supporting fix was needed in `ManifestPatcher.ReplaceAttrsVisitor`:
a Kotlin `Boolean` passed to a `TYPE_INT_BOOLEAN` AXML attribute serialized as
`0`, so an existing `debuggable="false"` could never be turned on. The
visitor now coerces `debuggable` to `1`/`0` (the other booleans keep their
previous behavior to avoid changing the product clone path).

**The flag does not survive LSPatch.** LSPatch's `modifyManifestFile` writes
`android:debuggable` from its own `PatchSpec.debuggable()` (CLI `-d`,
`--debuggable`, default false). The Manager's `LSPatchIntegratedBackend` does
not pass `-d`, so the final APK always has `debuggable=false`. Verified on the
installed base APK:

```text
E: application
  A: android:debuggable=false
```

and `run-as com.grindrapp.android.plus id` → `package not debuggable`.
`LSPatchIntegratedBackend.kt` is outside this track's ownership, so the
passthrough was not added. Consequence: the session pull does **not** use
`run-as`; it uses the world-readable session file instead.

### 3.2 Session pull path (verified)

`GridLab` writes `session-<runId>.jsonl` into the app's external
`files/grid-lab/` directory and calls `setReadable(true, false)` on it; the
host tool also creates/chmods `grid-lab` to `777`. On this Android 16 build the
`adb shell` user can stat and read such a file even though it is app-owned.
This was verified with a real module-written session before any run:

```text
test -e .../grid-lab/session-...jsonl  -> yes
adb pull ...                           -> 1 file pulled (190 bytes)
```

`run-as <clone> cat /sdcard/...` is **not** usable here: the `run-as` uid keeps
the shell mount namespace and is denied at `/sdcard/Android`. The pull path is
`adb pull`, not `run-as`.

### 3.3 Clone build and install

Bundle: `tmp-grid-lab/grindr-26.16.1.zip` (base + arm64_v8a + xxhdpi, all
`versionCode=179451`, `minSdk=32`, `targetSdk=36`), pushed to
`/sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/` together with the
`assembleEmbedDebug` APK. The Manager external dir had to be created by
`adb shell` (it did not exist), then chmod `777`/`666`.

```bash
adb -s adb-ZY22KG2HBG-OkIuLY._adb-tls-connect._tcp install -r \
  app/build/outputs/apk/morphe/debug/gpp_v5.0.0-dev-8614e4c-morphe-debug.apk
adb -s adb-ZY22KG2HBG-OkIuLY._adb-tls-connect._tcp shell \
  "am start -n dev.fatter.gpp.morphe/dev.fatter.gpp.manager.lab.LabCloneActivity \
   --es bundle /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/grindr-26.16.1.zip \
   --es mod /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/embed-debug.apk \
   --es label razr-26.16.1 --ez debuggable true --ez inject_dex false"
```

Findings:

- The Manager needed the "install unknown apps" app-op:
  `adb shell appops set dev.fatter.gpp.morphe REQUEST_INSTALL_PACKAGES allow`
  (the first session install stopped at the system dialog "not authorized to
  install unknown apps from this source").
- `SessionInstaller` does not pass a downgrade flag. Updating the installed
  194910 clone in place failed with
  `INSTALL_FAILED_VERSION_DOWNGRADE: Update version code 179451 is older than
  current 194910`. The signing certificate matched (the installer offered
  "Vuoi aggiornare questa app?"), so only the **clone** was uninstalled and
  reinstalled; the stock package was never touched.
- The clone built with LSPatch `-l 1` and `Morphe B PairIP: not present, skip`
  for 179451. It installs as `versionCode=179451`, `versionName=26.16.1`.
- Launch: `LoginActivity` opens, no PairIP crash. The module loads and logs
  `hook_summary {enabled=20, partial=3, skipped=5, disabled=1, failed=0,
  total=29}`, the same baseline as the A2 Lite Alloy. The mapping pack 179451
  reports **7 fingerprint mismatches** ("hooks may be stale").

### 3.4 Login attempt

Login was serialized with the `account-shared` lock; credentials were read from
the local lab account JSON and typed with `adb shell input text`, never printed
or written to the repo. Three attempts were made:

| # | time (local) | note |
|---|---|---|
| 1 | 03:05 | tap on Login while the keyboard covered the button; Google autofill dialog interfered |
| 2 | 03:07 | same, autofill still enabled |
| 3 | 03:10 | autofill service disabled (`settings put secure autofill_service null`), keyboard hidden before the tap |

All three ended on `LoginActivity` with the same red banner:

> Something went wrong, please try again. If problem persists, c…

The first two attempts also logged, 10–12 s after the tap:

```text
W java.lang.ThreadLocal@...: Exception: reCAPTCHA SDK failed to produce a token
```

(the log buffer rotated before the third attempt's line was archived; the
third attempt showed the same banner). The Play Integrity request is issued
(`IntegrityService: requestIntegrityToken(... cloudProjectNumber=676451317595)`)
and returns, but the reCAPTCHA SDK still cannot produce a token. The
`CloneLoginCompat` hook is active and logs
`reCAPTCHA assignment flags forced off for clone`, but it only forces two
feature flags; it does not stop the SDK call. This is the documented rootless
clone limitation (Play Integrity rejects the clone package/signature), not a
wrong password: the fields were filled and the Login button was enabled.

A **server-side concurrent-session limit cannot be excluded**: the shared
account was active on three devices (A2 Lite, P30 stock, emulator) and a fourth
session may be refused with the same generic banner. Logging out the P30 or the
emulator was out of scope (other tracks own those devices), so this alternative
cause remains open.

Per the track instructions, the login was **not retried further** after the
third attempt. The autofill service was restored to
`com.google.android.gms/.../AutofillService` afterwards.

## 4. Two-client run

**Not executed.** Without a logged-in clone the Razr produces no profiles, so
`run-pair` would have written empty session files. No pair yield, no clean
disambiguation and no held-out comparison can be reported; none is fabricated.

The prepared command (same windows as run 3, wireless Razr serial) is:

```bash
python tools/lab/grid_distance_mapping.py run-pair \
  --serial-a 17a3c47f0305 \
  --package-a com.grindrapp.android --manager-package-a dev.fatter.gpp.alloy \
  --device-id-a a2 \
  --serial-b adb-ZY22KG2HBG-OkIuLY._adb-tls-connect._tcp \
  --package-b com.grindrapp.android.plus --manager-package-b dev.fatter.gpp.morphe \
  --device-id-b razr \
  --pairs "east-r1:45.4642,9.1875:45.4642,9.1925;east-r2:45.4642,9.1875:45.4642,9.1925;north-r1:45.4617,9.1900:45.4667,9.1900;north-r2:45.4617,9.1900:45.4667,9.1900;diag-r1:45.4617,9.1875:45.4667,9.1925;diag-r2:45.4617,9.1875:45.4667,9.1925;disamb-n:45.4692,9.1850:45.4692,9.1950;disamb-s:45.4592,9.1850:45.4592,9.1950;holdout-sw:45.4592,9.1850:45.4592,9.1850;holdout-ne:45.4692,9.2000:45.4692,9.2000" \
  --throttle 30 --settle 5 --stable-seconds 6 --min-events 4 \
  --max-wait 75 --launch-timeout 45 \
  --out tmp-grid-lab/razr-two-phone-run --skip-analyze

python tools/lab/grid_distance_mapping.py analyze \
  --out tmp-grid-lab/razr-two-phone-run \
  --pair-windows east,north,diag \
  --disambiguation-windows disamb \
  --score-windows holdout \
  --clean-disambiguation heldout
```

Expected duration is ~12 min, as in run 3. The plan was to fall back to a
declared subset only if the wireless link or a device failed; the blocker is
earlier (login), so no subset was run.

## 5. What works on the Razr

- Manager `5.0.0-dev-8614e4c` (morpheDebug) installs and runs.
- Clone 26.16.1 / 179451 builds from the lab bundle, installs over the old
  clone, starts and loads the module hooks (baseline 20/3/5/1/0 of 29).
- Lab session file from the module is readable by `adb pull` (verified).
- Stock 194910 remains installed and untouched.

## 6. Limits

- **No login → no data.** The clone cannot pass the Play Integrity-backed
  reCAPTCHA; this is the same class of rootless-clone blocker documented for
  PairIP, but at the login layer. A concurrent-session limit on the shared
  account is an open alternative cause (three devices were active).
- **`debuggable` is not effective** in the final APK because LSPatch rewrites
  it; `run-as` cannot read `/sdcard` on this build anyway.
- **Mapping staleness:** 7 fingerprint mismatches on 179451; the clone login
  hook may be one of the stale paths.
- **One physical second phone only**; the emulator and P30 were excluded by the
  track.
- No window was captured, so there is no clock-offset or pair-yield data for
  this device.

## 7. Next steps

1. **Make the clone login work.** The hook must prevent the reCAPTCHA SDK call
   (or supply a token), not only force the two assignment flags. Check the
   179451 mapping for the login/reCAPTCHA call site and add a hook that returns
   the "skip" path. This is module code (`app/src/module`), outside this
   track's files.
2. **Alternative: same-package patched build.** A patched `com.grindrapp.android`
   (like the emulator in run 3) keeps the real package/signature and passes Play
   Integrity; it needs a spare rootless phone, not the `.plus` clone.
3. **LSPatch `-d` passthrough** (optional, lab-only): add a `debuggable` flag to
   `PatchBackend`/`LSPatchIntegratedBackend` so the final APK really is
   debuggable. This requires touching `LSPatchIntegratedBackend.kt`, which this
   track was told not to modify.
4. Once login succeeds, run the prepared command above unchanged; the clean
   metric and the run-3 comparison then become available.

## 8. Safety and data handling

- Credentials were read locally and typed; they were never printed, copied or
  committed. Login was serialized with `account-shared`.
- No run was performed, no profile was contacted, no raw/PII was produced.
- The stock Razr package was never modified. The old clone was uninstalled
  (it was the PairIP-crashing 194910 build) and replaced by 26.16.1.
- Lab files pushed to the Razr were removed: `files/lab-gplay/` (bundle, embed
  APK, clone log) and the clone's `files/grid-lab/` test marker/session. The
  Manager-owned `files/LSPatchOutput/` and `files/splitApks/` remain: they are
  app-private external dirs (`u0_a547`, mode 770) that `adb shell` and
  `run-as` cannot delete on this Android 16 build; they are Manager artifacts,
  not pushed lab files.
- The clone is left installed at `LoginActivity`; the stock 194910 is intact.
  The A2 Lite was not touched.

## 9. Tests

```bash
# in the worktree, JDK 17/21 (lab JBR)
./gradlew.bat :app:testMorpheDebugUnitTest :app:assembleMorpheDebug :app:assembleEmbedDebug
# -> BUILD SUCCESSFUL (run three times: baseline, after the flag, after the
#    ManifestPatcher fix)

python -m unittest discover -s tools/lab -p "test_*.py"
# -> Ran 49 tests ... OK
```

## 10. Command log (wireless serial)

All Razr commands used
`adb -s adb-ZY22KG2HBG-OkIuLY._adb-tls-connect._tcp`:

```text
adb devices -l                          # USB ZY22KG2HBG gone, wireless present
adb shell dumpsys package <pkg>         # stock/clone/manager versions
adb install -r gpp_v5.0.0-dev-8614e4c-morphe-debug.apk
adb push grindr-26.16.1.zip embed-debug.apk .../files/lab-gplay/
adb shell am start -n dev.fatter.gpp.morphe/.manager.lab.LabCloneActivity ...
adb shell input tap <x> <y>             # system install confirmation
adb shell uiautomator dump /sdcard/razr-ui.xml
adb shell screencap -p /sdcard/razr-login-8.png
adb pull .../session-<runId>.jsonl      # pull-path check
```

Login screenshots and UI dumps are local only in
`tmp-grid-lab/razr-two-phone/login/` (git-ignored).
