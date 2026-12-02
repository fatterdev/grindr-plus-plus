# Session — >=5.0 consolidation, Phase 1 engine + UI (2026-11-28)

- **Scope:** after [ADR 0011](../../adr/0011-ge5-scope-kernel5-drop.md), kernel
  <5 is dropped; the product road is >=5.0 **stock + Vector**. This session
  lands Phase 1 (P1.1/P1.2/P1.6) of
  [PLAN_2026-11-28_GE5_CONSOLIDATION.md](PLAN_2026-11-28_GE5_CONSOLIDATION.md):
  the kernel >=5 gate, the engine status API, and the truthful Manager row.
- **Result:** the runtime patch engine reports its real state
  (`available`/`applied`/`unsupported`/`failed`/`not running`) to the GrindMod
  Settings. P1.2 verified `available` with the engine off; P1.3/P1.4 enabled the
  **197500 pack** (`rules=0x183`, `backend=usernotif`) and the UI shows
  **`applied`** on the gmsaas reference (kernel 6.1.57); the stock + Vector path
  stays green (`init_ok`, `License check succeeded`). The trap code is out of
  the shipped `.so`. No commits.

---

## 1. Kernel >=5 gate (P1.1)

`app/src/main/cpp/gpp_pairip_seccomp.c`:

- `GPP_ENABLE_PRE_5_TRAP` defaults to **0**; the pre-5.0 SIGSYS trap branch is
  compiled only when the flag is 1 (lab archive).
- `start_supervisor` now returns `0` (user-notif installed), `-1` (kernel <5,
  no `SECCOMP_FILTER_FLAG_NEW_LISTENER`), `-2` (pipe/thread/filter failure).
- On kernel <5 the engine logs
  `mapsan rules=… backend=unsupported kernel<5 reason=no_new_listener` and does
  not install a filter.

`scripts/build-gpp-seccomp.ps1` builds with `-DGPP_ENABLE_PRE_5_TRAP=0`
(`-Wno-unused-function` for the archived trap code). Shipped `.so` strings
include `backend=unsupported`, not `backend=trap`.

## 2. Engine status API (P1.2)

- `PairIpSeccompHook.installMapsSanitizer` now returns `Int` (0/-1/-2); the JNI
  export returns `jint`.
- `GppXposedModule.publishEngineStatus(pkg, status, backend)` writes the host
  status file:
  `/data/user/0/<host>/cache/gpp-engine-status.json`
  ```json
  {"pkg":"com.grindrapp.android","kernel":"6.1.57…","status":"not_requested",
   "backend":"usernotif","updated":1795872948905}
  ```
  - `status`: `installed` | `unsupported` | `failed` | `not_requested`
  - `backend`: `usernotif` | `unsupported` | `failed`
- **Channel note:** the module-side remote preferences are **read-only**
  (`GppXposed.remotePreferences(...).edit()` → "Read only implementation").
  The remote prefs are manager → module; the module → manager status uses the
  host cache file.
- The Manager reads the file with root:
  `VectorModToggle.readRootFile(path)` → `su --mount-master -c "cat <path>"`.
  **`--mount-master` is required:** the app's per-app mount namespace hides
  other packages' data dirs (`su -c cat` → ENOENT; `--mount-master` reads the
  global `/data` view).
- `SettingsViewModel` (rooted section) reads the JSON and renders the
  `InfoSetting` row “PairIP engine / Runtime patch engine”:
  - `installed` → **applied**
  - `not_requested` → **available** (engine off in this build)
  - `unsupported` → **unsupported** (kernel <5)
  - `failed` → **failed**
  - missing → **not running** (module not loaded / no status yet)
  The description shows the kernel and the state; the Vector modding row still
  shows `CLI ready`/the Vector state.

## 3. Evidence

gmsaas reference recipe `bedddd01-…`, disposable instance `e63ed9b1-…`,
Android 14, kernel `6.1.57-android14-…`, stock Play 197500 + Vector 3112:

```text
GppEngine: status=not_requested backend=usernotif kernel=6.1.57-… file=/data/user/0/com.grindrapp.android/cache/gpp-engine-status.json
GPP-Debug: {"location":"GrindrPlus.init","message":"init_ok",…}
LicenseClient: License check succeeded.
```

```text
GrindMod: Manager: readRootFile(…/gpp-engine-status.json): exit=0 out=164 err=
```

UI (`ge5-engine-status-ui.png`):

```text
PairIP engine
Runtime patch engine
Seccomp user-notification. Kernel 6.1.57-… (>=5). Engine available; not enabled in this build.   available
```

The earlier capability-only screenshot is `ge5-ui-pairip-engine.png`.

## 4. State / artifacts

- Builds: `:app:assembleMorpheDebug` and `:app:assembleAlloyDebug` green;
  `libgpp_pairip_seccomp.so` rebuilt (43,504 B source; stripped in the APK).
- gmsaas: instance `e63ed9b1-…` stopped; reference recipe untouched.
- A2 Lite (kernel 4.9) has the earlier alloy build; the same status logic
  reports `unsupported` there (legacy device, out of product scope).
- MI Note 2 stock/Manager/K payload intact; no commits.
- New/changed files (uncommitted): `app/src/main/cpp/gpp_pairip_seccomp.c`,
  `scripts/build-gpp-seccomp.ps1`, `app/src/module/.../PairIpSeccompHook.kt`,
  `app/src/module/.../GppXposedModule.kt`,
  `app/src/main/java/.../VectorModToggle.kt`,
  `app/src/main/java/.../Constants.kt`,
  `app/src/alloy/.../VectorFrameworkBridge.kt`,
  `app/src/manager/.../VectorFrameworkFacade.kt`,
  `app/src/manager/.../SettingTypes.kt`, `SettingsScreen.kt`,
  `SettingsViewModel.kt`.

## 5. P1.3 — pack-driven engine (same day, completed)

- New `PairIpEnginePackLoader` (`app/src/module/.../lab/PairIpEnginePack.kt`):
  one pack per host `versionCode`, resolved **remote** (`pairip_engine_pack`
  in the manager→module remote prefs) → **module asset**
  `assets/pairip-engine/<versionCode>.json`. Missing/invalid/disabled pack is a
  soft skip (`not_requested`), never an abort.
- `app/src/module/assets/pairip-engine/197500.json`:
  `enabled=true`, `mode=sanitize`, `rules=387` (`0x183`
  REALFD|STATUS|DEX|MEMFD), `dump=false`, `prctlSeccomp=true`,
  `rewriteMapFiles=false` (the code forces `true` for the clone). The pack
  declares the auto-enable; the stock+Vector reference is green with it.
- JNI: `installMapsSanitizer(stockPath, moduleApkPath, rewriteMapFiles, rules,
  dump, prctlSeccomp)`; the C applies the pack config first, then the
  `gpp.mapsan.*` properties remain **lab overrides**.
- Module path hardening (Vector can cache a stale `moduleApplicationInfo`
  after an APK update): `resolveModuleApkPath` tries `/proc/self/maps` → the
  package-manager path (system context) → the framework fallback; the pack and
  the native lib are read via the module **classloader resource**
  (`assets/...`, `lib/...`) with the `ZipFile(modulePath)` fallback. The mapping
  pack loader (`MappingDictionary.loadFromModuleApk`) also reads via the
  classloader; the stale-path `hasPack=false` is fixed (`hasPack=true`).

## 6. P1.4 — trap code out of the shipped `.so` (same day, completed)

- `scripts/build-gpp-seccomp.ps1` adds
  `-ffunction-sections -fdata-sections '-Wl,--gc-sections'`.
- The trap functions (`start_trap_backend`, `gpp_sigsys_handler`,
  `install_trap_filter`, the trap helper) are **absent** from the shipped `.so`
  (`llvm-nm`); the `backend=unsupported` gate remains. Dead `g_trap_*`
  data/branches (the watchdog `g_trap_mode` check) remain for a later `#if`
  cleanup; they are not reachable.

## 7. P1.3 E2E evidence (gmsaas reference, kernel 6.1.57)

```text
GppEngine: pack asset=assets/pairip-engine/197500.json clJson=true modulePath=/data/app/…/dev.fatter.gpp.alloy-…/base.apk
GppSeccomp: mapsan rules=0x183 dump=0 backend=usernotif
GppSeccomp: filter installed fd=512
GppEngine: status=installed backend=usernotif kernel=6.1.57-…
GppSeccomp: pack rc=0 status=installed versionCode=197500 rules=387 dump=false prctl=true lab=false
GPP-Debug: {"location":"GrindrPlus.init","message":"init_ok",…}
LicenseClient: License check succeeded.
```

Status file: `{"pkg":"com.grindrapp.android","kernel":"6.1.57-…",
"status":"installed","backend":"usernotif"}`.

UI (`ge5-engine-applied-ui.png`):

```text
PairIP engine
Runtime patch engine
Seccomp user-notification. Kernel 6.1.57-… (>=5). Engine installed in the host process.   applied
```

The mapping pack also loads (`pack_check hasPack=true`). Instance
`bdd4e18c-…` stopped; reference recipe `bedddd01-…` untouched.

## 8. Next

1. **P1.5/P1.8** — full settings matrix on gmsaas (stock + Vector 3112) and the
   kernel <5 negative (`backend=unsupported`, UI `unsupported`) on a 4.x device
   with the latest alloy build.
2. **Phase 2** — clone VM patch engine + unified UI.
3. No commit until the E2E is green and the user decides the release path.
