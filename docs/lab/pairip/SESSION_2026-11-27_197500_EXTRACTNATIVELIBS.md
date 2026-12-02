# Session — 197500 `extractNativeLibs=false` + stock-exact lib offset (2026-11-27)

- **Date:** 2026-11-27 (coordination session resuming
  `HANDOFF_2026-11-27_197500_NEXT.md`).
- **Goal:** execute M's top next step: install the MI Note 2 clone with
  `extractNativeLibs=false` (product-path manifest change), then remove the
  LSPatch nested-origin shift so `libpairipcore.so` maps at the **stock APK
  offset** `0x140c000`, and check the 161981 branch / E2E.
- **Verdict:** **the mapping change is real but does not flip 161981.**
  With `extractNativeLibs=false` the platform maps `libpairipcore.so` from
  `split_config.arm64_v8a.apk` (no extracted lib dir); with the de-linked
  split the maps line is `r-xp 0140c000` (stock-exact) and the map_files link
  resolves to the clone split. The clone still dies at the same deliberate
  asset-trap SIGSEGV (`si_addr=0xe2f2e617cdfb5459`, the `0x33cf3` qword) after
  `map_files` + `/dev/urandom`; the child check still exits 0.
- **Conclusion:** the 161981 discriminator is **not** the lib mapping shape
  (extracted vs APK, offset, path). The gmsaas clone test confirms it is
  **clone-specific**: on a Play-licensed Android 14 device where the stock app
  is green, the same clone dies at the same 161981 SIGSEGV before any license
  check. The 161981 handler is a detector of an earlier divergence in the
  clone's own content/state (package/signature/LSPatch), not the phone license.
  The remaining fix is a VM-program/state patch (D's runtime buffer hook) or a
  Morphe B static/VM-content fix, not another mapping/sanitizer rule.
- **Scope:** lab-only; no commits; no `.text` patch; no on-disk asset patch.
  The clone data, stock app and Manager are intact.

---

## 1. What changed in the lab pipeline

M's root cause was confirmed: the clone's manifest had
`android:extractNativeLibs="true"` (stock `false`), because
`ManifestPatcher.patchManifest` hard-coded `true`. A lab-only switch was added:

| File | Change |
|---|---|
| `app/src/manager-install/.../utils/ManifestPatcher.kt` | `patchManifest(..., extractNativeLibs: Boolean = true)`; the existing attribute is replaced and a missing one is added with the requested value; boolean coercion covers `extractNativeLibs` too |
| `app/src/manager-install/.../steps/CloneGrindrStep.kt` | new `extractNativeLibs` parameter (default `true`), passed to `patchManifest` |
| `app/src/manager-install/.../Installation.kt` | `installLabBundleAsClone(..., extractNativeLibs: Boolean = true)` passes it to `CloneGrindrStep` |
| `app/src/morpheDebug/.../lab/LabCloneActivity.kt` | new lab extra `extract_native_libs` (default `true`), logged in `CLONE_START` |

Default stays `true`: the product clone path is unchanged. The Manager debug
APK was rebuilt (`:app:assembleMorpheDebug`, sha256
`E73564E06EB8CAF74F85B0CCF245F221E12161C5CDA85A09EBE7363CCA610789`) and
installed with `adb install -r` (data preserved).

Clone rebuilt from the existing lab bundle + K embed
(`gplay-197500.zip` + `embed-prctlsec3.apk`) with
`--ez extract_native_libs false --ez skip_install true` (label `enl1`),
then installed with `install-multiple -r` (data preserved).

Verified manifest: `extractNativeLibs=false`; base sha256
`5C11B8A659C367428ED81840CA71F64538C10D9A3C8A004481BD4AB331249F35`.

## 2. enl1: real split mapping, still 161981

`nativeloader` now loads the lib from the split:

```text
D/nativeloader: Load /data/app/~~K6J...==/split_config.arm64_v8a.apk!/lib/arm64-v8a/libpairipcore.so ... ok
```

The split is the LSPatch output; its `assets/lspatch/origin.apk` is a
**nested link** that overlaps the lib entries. The lib data offsets are the
origin APK's stock offsets shifted by the origin's data start `0x1000`:

```text
hdr=0x0140b5e0 data=0x0140d000 lib/arm64-v8a/libpairipcore.so
```

Strace: `mmap(... 0x140d000)`; `readlinkat(/proc/self/map_files/<lib range>)`
resolves to the clone's `split_config.arm64_v8a.apk`; then `/dev/urandom`
2×256; then `SIGSEGV si_addr=0xe2f2e617cdfb5459` (the `0x33cf3` asset trap);
`rt_sigaction(SIGSEGV)` → SIGSYS kills all threads. No APK open/read after
the `map_files` enumeration. Same 161981 failure path as M.

## 3. enl2: de-linked split with stock-exact offsets

To remove the nested-origin shift, the arm64 split was rebuilt:

1. Extract the nested `origin.apk` (the original Play split) from the raw
   `assets/lspatch/origin.apk` data (`0x1000`, 25,405,479 B).
2. Write a new split: the LSPatch-patched `AndroidManifest.xml` first, then
   the **real** lib entries from the origin split (same order/sizes), then the
   LSPatch assets (`config.json`, `classes.dex`, `loader.dex`,
   `assets/lspatch/so/*`, modules payload) and the origin APK as a normal
   stored entry after the libs.
3. `zipalign -f -P 16 4` (16 KB .so alignment) and sign with the Manager's BKS
   keystore. `apksigner` cannot read the BKS store; a small Java tool
   (`SignApk.java`, classpath `app/libs/lspatch.jar` which bundles apksig +
   BouncyCastle) loaded the BKS store with BC and signed v1/v2/v3.
   Cert SHA-256 `b3704190d225caa862eec35ed8d8135b360723114082514b2cdb170e1abb35eb`
   (matches the base).
4. Install `base.apk` + the new split + `split_config.xxhdpi.apk` with
   `install-multiple -r` (data preserved).

Result (installed split, sha256
`D3E02FAF104FE4210F58A8A7FBE0DFDB1994863A7FE911CDC6075BA0C519BA21`):

```text
hdr=0x0140a5e0 data=0x0140c000 end=0x014a07c0 lib/arm64-v8a/libpairipcore.so
```

Runtime maps + link:

```text
798285b000-79828e8000 r-xp 0140c000 08:0f 1704664 /data/app/~~Hdue...==/com.grindrapp.android.plus-.../split_config.arm64_v8a.apk
LINK 798285b000-79828e8000 -> .../com.grindrapp.android.plus-.../split_config.arm64_v8a.apk
```

So the lib is now mapped from the clone's split at the **same file offset,
size and bytes as stock**. The VM still takes the same failure path:

```text
10286 21:56:57.516 openat("/dev/urandom") = 102
10108 21:56:57.519 --- SIGSEGV {si_addr=0xe2f2e617cdfb5459} ---
10108 21:56:57.520 rt_sigaction(SIGSEGV, NULL, ...) = 11
10108 21:56:57.520 --- SIGSYS {si_call_addr=..., si_syscall=__NR_rt_sigaction} ---
+++ killed by SIGSYS +++ (all threads)
```

The child check still exits 0 (`prctl SECCOMP skipped`, `child check exit0
nr=56`); the parent still reads `maps`/`status` 4× (dropped=3) and dies ~1 s
after start.

## 4. Interpretation

### 4.1 Stock phone control (new capture)

The stock Play 197500 app on the same MI Note 2 was launched and logged:

```text
22:01:14.617 nativeloader: Load .../split_config.arm64_v8a.apk!/lib/arm64-v8a/libpairipcore.so ... ok
22:01:15.497 nativeloader: Load .../split_config.arm64_v8a.apk!/lib/arm64-v8a/libsqliteJni.so ... ok
22:01:15.532 LicenseClient: Connecting to the main licensing service...
22:01:15.548 LicenseClient: Connected to the licensing service.
22:01:15.582 LicenseClient: Sending request to licensing service...
22:01:15.588 LicenseClient: Request to licensing service sent.
22:01:16.114 ActivityTaskManager: START ... com.pairip.licensecheck.LicenseActivity
22:01:16.838 ActivityManager: Process com.grindrapp.android (pid 11037) has died
```

So the stock phone **passes the native VM** (it loads `libpairipcore` and
`libsqliteJni`), reaches the PairIP `LicenseActivity`, and dies after the
licensing request. The clone dies much earlier, at 161981, **before**
`libsqliteJni`. The phone's license failure is therefore a separate, later
Java/service failure; it does **not** explain the clone's 161981. This makes the
**clone identity** (signature/package/LSPatch wrapper) the leading hypothesis,
not the phone environment.

The 161981 handler consumes the parsed maps table and invalidates it; the
data rules, the extracted-vs-split mapping, the exact stock offset and the
map_files target all fail to satisfy it. What still differs from stock:

1. **Clone identity** — package `com.grindrapp.android.plus`, split path and
   inode, base APK path/inode; the base and split are signed with the lab BKS
   key, not the Play key. The native VM can read the APK signing block; the
   LSPatch `originalSignature` only spoofs the Java layer.
2. **LSPatch wrapper** — the base is the LSPatch-patched wrapper (origin APK
   embedded, loader DEX, `appComponentFactory` stub); the split now also
   carries the LSPatch assets plus the de-linked libs.
3. **Phone environment** — the stock phone's native VM passes; only the
   license check fails. It is not a green control, but it is a native-VM
   control that the clone fails.

The gmsaas clone test (same base/split artifacts, Play-licensed device) is the
discriminator:

- **clone passes / reaches Home on gmsaas** → the phone failure is the
  license/environment; the rootless clone path is viable on Play-licensed
  devices and the phone path is lab/edge only.
- **clone still fails at 161981 on gmsaas** → the native VM detects the clone
  identity (signature/package/wrapper); a sanitizer/mapping change cannot fix
  it. The rootless clone then needs a Morphe B native patch for that check, or
  the stock + Vector path is the only product road.

### 4.2 gmsaas clone result (decisive)

The enl2 clone was installed on the Play-licensed gmsaas Android 14 recipe
(instance `enl2-gmsaas` `131ce511-c7a5-49c8-b788-60229972e7fa`, recipe
`gpp-a14-197500-alloy-final-verified`, kernel 6.1.57). The stock Play 197500
app is **green** on the same boot (`init_ok`, `LicenseClient: License check
succeeded`, Home). Result: **the clone FAILS, clone-specific.**

- Install hash-identical to the artifacts (base `5C11B8A6…`, split
  `D3E02FAF…`, xxhdpi `EE824B7B…`); `extractNativeLibs=false`; split
  `libpairipcore.so` STORE at data offset `0x140c000`.
- Five consecutive launches, identical dump:

```text
F DEBUG: signal 0 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr --------
F DEBUG:     x2  e2f2e617cdfb5051   x11 0000000000033cf3
F DEBUG:     x20 e2f2e617cdfb5051
F DEBUG:       #00 pc 000000000008b124  …/split_config.arm64_v8a.apk!libpairipcore.so (offset 0x140c000)
```

- No `LicenseClient`, no `libsqliteJni`, no `JNI_OnLoad`; dies ~0.6 s after
  start. Maps are stock-shaped (`r-xp 0140c000`, `r--p 0149c000`,
  `rw-p 0149f000`; only path/inode differ); map_files link to the clone split.
- The sanitizer **did** run on gmsaas (`rules=0x183`, `backend=usernotif`,
  `dropped=2`, `realfd=1`) and did not change the outcome.
- Stock licensed control on the same boot: no `F DEBUG`, no `+0x8b124`, Home.
- **Conclusion:** license is not the discriminator. The clone's own
  content/state is detected **before** 161981 (the 208958 vs 83532 predecessor
  divergence); 161981 only invalidates the maps table. `extractNativeLibs=false`
  + the stock-shaped mapping + the sanitizer are necessary but **not
  sufficient**. The remaining lever is the VM program/state (D's runtime buffer
  patch at the earlier branch) or a Morphe B VM-content fix, not another
  mapping/sanitizer rule.
- Artifacts: `tmp-grid-lab/pairip-197500/enl2-gmsaas/` (`RESULT.md`, logcats,
  maps, mapfiles link, installed APKs).

## 5. Artifacts / state

- Clone build (enl2, installed): `tmp-grid-lab/pairip-197500/enl2/`
  - `base.apk` 127,788,274 B, sha256 `5C11B8A6...249F35`
  - `split_config.arm64_v8a.apk` 64,924,401 B, sha256 `D3E02FAF...19BA21`
  - `split_config.xxhdpi.apk` 23,663,402 B, sha256 `EE824B7B...A8852`
- Pre-enl1 K build backup: `tmp-grid-lab/pairip-197500/backup-minote2-plus-enl-20261127/`
  (base + both splits, `extractNativeLibs=true`).
- Strace: `tmp-grid-lab/pairip-197500/b161981/enl1-strace.txt` (offset
  `0x140d000`), `enl2-strace.txt` (offset `0x140c000`).
- Maps: `/data/local/tmp/enl2-mapline.txt` (pulled evidence in the doc above).
- Manager debug APK: `app/build/outputs/apk/morphe/debug/gpp_v5.0.0-dev-7e6d199-morphe-debug.apk`
  sha256 `E73564E0...610789`.
- Device: MI Note 2 `158892a4`; clone data preserved; stock app, Manager and
  backups intact; clone left installed as enl2 (crashes at 161981).
- No commits; the code changes above are uncommitted lab changes.

## 6. Next actions

1. **gmsaas result collected (FAIL, clone-specific).** Do not spend more time on
   the phone license/environment for this crash; the stock phone/gmsaas stock
   controls pass the native VM.
2. **Find the earlier divergence.** The clone reaches 161981 from `208958`
   (stock `83532`); 161981 only invalidates the maps table. Use D's runtime
   program-buffer hook (or the perf probe with the ctx/table heuristic adapted
   to the new mapping) to identify the first branch that differs and force the
   stock successor. No `.text` patch. Note: `pairip_site_probe` was fixed to
   `PROG_LEN=452278` and a relaxed table/seed check; it now finds the state and
   samples the pc, but the SIGSTOP/perf run does not reproduce the 161981 path
   (it samples other pcs). Use D's hook or the stock donor lib (§7).
3. **If the earlier branch cannot be forced:** the rootless clone path is
   blocked by the clone identity (signature/package/LSPatch); the stock + Vector
   path remains the only product road. Document the constraint.
4. **>=5.0 productization** (gmsaas stock + Vector 3112 green) remains the main
   path; do not block it on the legacy clone.
5. **No commit** until the E2E is green and the user decides the product path.

## 7. Idea — stock app as a Play-signed lib donor (untested)

The stock Play app is installed next to the clone in the rootless product path
(the Manager clones the Play-installed host). Its
`split_config.arm64_v8a.apk` is Play-signed and stores `libpairipcore.so`
STORE/16K-aligned; the clone's lib is byte-identical. If the 161981 check reads
the APK signing block of the lib's mapping (Gemini's in-memory APK read), the
clone can load the lib from the **stock split** before its own
`System.loadLibrary("pairipcore")`; the linker returns the existing handle and
the map_files link/backing APK is the Play-signed stock split. This is the real
version of M's `STOCKVMA`/`SELFAPK` fakes: the actual mapping, not a faked maps
view.

- The stock split path is already in the clone cache
  (`gpp-stock-split.txt`, 110 B); on a new device query the stock package's
  `splitSourceDirs` (add a `<queries>` entry if the clone cannot see the stock
  package).
- If the VM also checks the base APK signature or the package consistency
  (stock split vs the `.plus` base), the donor lib will not help; a same-package
  re-signed stock control in a secondary user isolates that.
- Test: a module lab flag to load the donor lib at module load; verify the
  maps line/map_files link is the stock split; check 161981/Home.
