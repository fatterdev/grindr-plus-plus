# Session — PairIP 197500 Morphe B E2E (2026-11-25)

- **Goal:** run the 197500 `pairip-decrypt` pack through the Morphe B clone pipeline,
  install and launch the clone, and verify the pack / `libsqliteJni` / `JNI_OnLoad`
  and the double-decrypt risk.
- **Result:** the pack is selected, spliced and installed (verified in the clone's
  split), but the clone dies in the **PairIP startup VM** at
  `libpairipcore.so+0x8b124` before `libsqliteJni` is loaded. A no-pack control crashes
  at the **same** site with the same registers, so the crash is the clone-identity/VM
  blocker, not the pack. The double-decrypt question is **not exercised**.
- **Instance:** Genymotion SaaS `gpp-pairip-197500-morpheb`
  (`ae888e37-3777-41af-9a89-a3c90d80cb43`), recipe `gpp-a14-197500-stock`
  (`e689c208-30c2-41f8-81bd-2b7e621cead3`), Android 14 arm64, Play-installed licensed
  197500. Stopped after the run.
- **Scope:** lab-only; no commit; the mapping-pack release branch was not touched.

## 1. Build and inputs

| Artifact | Size | SHA-256 |
|---|---:|---|
| Manager `gpp_v5.0.0-dev-7e6d199-morphe-debug.apk` (`dev.fatter.gpp.morphe`) | 46 447 081 | `0bcbd93109298b964e08401ddf3f318b5e9defe73247ddaf62f639c7a374cfdd` |
| Embed, product path (`ENABLE_PAIRIP_STRING_SEEDS=false`) | 12 318 644 | `12f2773229145cab0e9f29e190cb2731452a5c45e7ade5ee2f5f70b83a5d9bd3` |
| Embed, first run (`ENABLE_PAIRIP_STRING_SEEDS=true`) | 12 318 644 | `cd6b8c81b9f0274590ef88c6f1540f11f429a9b7d3eadb9913298fb229dd619e` |
| Play bundle `gplay-197500.zip` (base + arm64 + xxhdpi) | 148 331 934 | `41fd1c0785ba33e292c32f8e4798e4473dab7dfeebc770efd3927e995deec1ff` |
| Pack `pairip-decrypt/197500/libsqliteJni.so` | 1 345 696 | `6ea3e52a9c30bbfd8f6aaabd10be2064d18ccd2e6bd800d9d7ee06099e5b36ef` |

Manager flags: `PAIRIP_LAB_STUB_STARTUP_LAUNCHER=false`,
`PAIRIP_LAB_SKIP_INTEGRITY_STUBS=false` (integrity stubs on). The lab-only
`Installation.installLabBundleAsClone` method (removed on this branch) was restored
for the harness.

Staging on the instance:

```text
adb -s localhost:59449 push gplay-197500.zip \
  /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/
adb -s localhost:59449 push gpp_v5.0.0-dev-7e6d199-embed-debug.apk \
  /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/embed-noseed.apk
adb -s localhost:59449 push pairip-decrypt/197500/. \
  /sdcard/Android/data/dev.fatter.gpp.morphe/files/pairip-decrypt/197500/
adb -s localhost:59449 shell am start -n \
  dev.fatter.gpp.morphe/dev.fatter.gpp.manager.lab.LabCloneActivity \
  --es bundle /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/gplay-197500.zip \
  --es mod /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/embed-noseed.apk \
  --es label gplay-197500-noseed
```

## 2. Pack selection and splice (verified)

```text
Morphe B: applying static marker to base.apk
Morphe B PairIP: detected
Morphe B PairIP: host versionCode=197500
Morphe B PairIP: splice lib/arm64-v8a/libsqliteJni.so (1345696 bytes)
Morphe B PairIP: pack {
  "versionCode": 197500,
  "package": "com.grindrapp.android",
  "libs": ["libsqliteJni.so"],
  ...
}
Morphe B PairIP: DEX integrity stubs=2
Morphe B: marker written (applied=9, deferred=2)
```

Marker (`assets/grindrplus/morphe_b.json` in the clone base):

```text
applied = [chat-terminal, empty-calls, favorites, websocket-alive,
           status-dialog, disable-updates, morphe-b-marker,
           pairip-static-decrypt, pairip-static-decrypt]
deferred = [disable-shuffle, notification-alerts]
```

The installed clone's `split_config.arm64_v8a.apk` entry
`lib/arm64-v8a/libsqliteJni.so` hashes to `6ea3e52a…`, i.e. **the pack is inside the
installed clone**, not only in the pipeline log.

## 3. Clone install

The lab pipeline reached `Launching installer...` and stopped at
`DEBUG: Installation requires user confirmation`; no PackageInstaller activity was
present. Per the E2E runbook, the LSPatch output was pulled and installed with:

```text
adb -s localhost:59449 install-multiple -r \
  base.apk config.arm64_v8a.apk config.xxhdpi.apk
```

The clone is `com.grindrapp.android.plus`, versionCode 197500, label `Grindr++`.

## 4. Run A — lab string seeds / VMRunner stub (confounded, superseded)

The first embed was built with the 195444 lab path (`ENABLE_PAIRIP_STRING_SEEDS=true`),
which installs the PairIP string seeds **and stubs `VMRunner.invoke`** for the clone:

```text
I/GppVmRunnerStub( 9224): VMRunner.invoke stubbed
...
E/AndroidRuntime( 9224): java.lang.ExceptionInInitializerError
  at k0j.<init> ...
  at com.google.firebase.sessions.FirebaseSessionsRegistrar...
  at com.google.firebase.provider.FirebaseInitProvider.onCreate
Caused by: java.lang.NullPointerException: name == null
```

No tombstone. The split-maps watcher saw only one split map (no split-backed lib maps);
the lab VMRunner stub prevented the VM path from running at all. This run is a
lab-stub artifact: with `VMRunner` stubbed, the PairIP string VM cannot populate the
constants, so Firebase init crashes. It does not test the pack and is not the product
path.

## 5. Run B — product path (real VMRunner), verdict

The embed was rebuilt with `ENABLE_PAIRIP_STRING_SEEDS=false` and
`ENABLE_PAIRIP_JAVA_PROBE=false`; the clone was rebuilt, reinstalled and launched. The
new run has **no `GppVmRunnerStub`** line. LSPatch bootstrap and the GPP module attach
complete (`GrindrPlus.init init_ok`, hook summary `enabled=7, partial=7, skipped=14,
disabled=1, failed=0`), then the process dies natively:

```text
F/libc (10717): Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR),
  fault addr 0xe2f2e617cdfb5459 in tid 10717 (pp.android.plus)
F/DEBUG (10821): signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459
F/DEBUG (10821):       #00 pc 000000000008b124
  /data/app/.../com.grindrapp.android.plus-.../lib/arm64/libpairipcore.so
```

`tombstone_00` (2026-11-25 01:35:04.005, pid 10717, uptime 2 s):

```text
signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459
x20 e2f2e617cdfb5051  x21 0000007fdc0c1420  x22 00000000ffffea1c
pc  000000765afbc124  (libpairipcore base + 0x8b124)
backtrace:
  #00 pc 000000000008b124  .../lib/arm64/libpairipcore.so
```

At `0x8b124` the instruction is `f9420688  ldr x8, [x20, #0x408]`; the fault address is
exactly `x20 + 0x408`, and `x20` is a corrupted object pointer
(`0xe2f2e617cdfb5051`). The tombstone `lr` is `libpairipcore+0x49f04`, i.e. the return
address after `0x49f00: bl 0x8b0f0`; the caller loads the argument at
`0x49edc: ldr x2, [x12, w11, uxtw]` — a VM table entry selected by `w11`. The tombstone
maps contain `libpairipcore.so` (extracted to `/data/app/.../lib/arm64/`) and the
splits, but **no `libsqliteJni.so` mapping** — the clone dies ~2 s in, before the
AndroidX SQLite driver loads the pack.

## 6. Run C — no-pack A/B control (pack independence)

The pack directory was moved outside the app files tree (so the selector reports no
pack), and the same pipeline was run again:

```text
Morphe B PairIP: detected
Morphe B PairIP: host versionCode=197500
Morphe B PairIP: no decrypt pack (looked beside APKs / pairip-decrypt/<vc>)
Morphe B: marker written (applied=8, deferred=3)
```

The no-pack clone's split entry is the **stock disk** `libsqliteJni.so`
(`f5094b75…`, not the pack). It was installed and launched; `tombstone_01`
(2026-11-25 01:41:02.820, pid 12450, uptime 2 s) is **register-for-register identical**
to the pack run:

```text
signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459
x20 e2f2e617cdfb5051  x21 0000007fdc0c1420  x22 00000000ffffea1c
pc  ...a124  (libpairipcore base + 0x8b124)
#00 pc 000000000008b124  .../lib/arm64/libpairipcore.so
```

Only the ASLR base and pid differ. No `libsqliteJni` mapping in either tombstone.

## 7. Verdict

| Check | Result |
|---|---|
| Pack selector picks 197500 | **Yes** (`host versionCode=197500`, `splice …libsqliteJni.so`) |
| Pack present in installed clone | **Yes** (split entry SHA-256 `6ea3e52a…`) |
| Morphe B marker shows pack applied | **Yes** (`applied` contains `pairip-static-decrypt`) |
| `libsqliteJni` mapped / `JNI_OnLoad` runs | **No** — clone dies at 2 s before SQLite |
| Double-decrypt crash in `libsqliteJni` | **Not exercised** |
| Native crash in `libpairipcore` | **Yes** — `+0x8b124`, identical with and without the pack |
| App reaches Home / login | **No** — native crash in the PairIP startup VM |

**Conclusion:** the 197500 pack is applied correctly and is not the blocker. The clone
is blocked by the PairIP startup VM / clone-identity path at
`libpairipcore.so+0x8b124` (the 197500 analogue of 195444's `+0x6ef60`), before
`libsqliteJni` is ever loaded. The double-decrypt risk remains untested until that
blocker is solved.

## 8. Uncommitted lab changes (not committed)

- `app/src/manager-install/java/.../Installation.kt` — restored the lab-only
  `installLabBundleAsClone` method (absent on this branch; used by `LabCloneActivity`).
- `app/src/morpheDebug/kotlin/.../GplayProbeActivity.kt` — adapted the debug probe to
  the current `PlayGrindrDownloadStep(bundleFile, targetVersionCode)` API.
- `app/src/module/java/.../GppXposedModule.kt` — `ENABLE_PAIRIP_STRING_SEEDS=false`,
  `ENABLE_PAIRIP_JAVA_PROBE=false` for the product-path run. The 195444 lab had these
  `true`; `true` installs the VMRunner stub and makes the clone crash at Firebase.
  **Decision needed:** keep `false` as the product default (product path keeps
  VMRunner real) or revert after the lab.

## 9. Next step

1. **Solve the 197500 startup VM / clone identity at `libpairipcore+0x8b124`.** This is
   the same class as the 195444 Phase D producer/VM block (`+0x6ef60`), at a new offset
   in the 197500 build. The crashing instruction is `ldr x8,[x20,#0x408]` in the
   function at `0x8b0f0`, called from `0x49f00` (`bl 0x8b0f0`; `lr` in the tombstone is
   `libpairipcore+0x49f04`). The third argument `x2` is loaded at
   `0x49edc: ldr x2, [x12, w11, uxtw]` — a VM table entry selected by `w11`; on the
   clone that entry is the corrupted pointer `0xe2f2e617cdfb5051`. The next experiment
   is to read `x12`/`w11` and the table entry at the call site on the clone (and on
   stock for comparison) with the non-invasive register tools, then decode the selector
   that produces `w11`.
2. Once the clone survives past startup, re-run the same E2E to load `libsqliteJni`,
   confirm `JNI_OnLoad`, and settle the double-decrypt question. No pack change is
   indicated by this E2E.
3. Keep the mapping-pack release branch untouched.

## 10. Artifacts (lab-local)

```text
tmp-grid-lab/pairip-197500/
  clone-run1-pipeline.log            # first (string-seeds) pipeline log
  clone-run1-logcat.txt              # VMRunner stub + Firebase NPE
  clone-noseed-logcat.txt            # LSPatch/GPP init + SIGSEGV
  clone-noseed-tombstone_00.txt      # pack run, libpairipcore+0x8b124
  clone-noseed-maps.txt
  clone-nopack-logcat.txt
  clone-nopack-tombstone_01.txt      # no-pack control, identical crash
  clone-nopack-maps.txt
  clone-197500-noseed/               # installed pack clone APKs
  clone-197500-nopack/               # no-pack control APKs
  clone-installed-arm64.apk          # installed clone split (pack hash)
```

The product-path and no-pack pipeline logs were read live with `adb shell cat` and are
quoted above; only the first run's pipeline log was pulled before the instance was
stopped. Pack: `pairip-decrypt/197500/` (untracked). No commit was made.
