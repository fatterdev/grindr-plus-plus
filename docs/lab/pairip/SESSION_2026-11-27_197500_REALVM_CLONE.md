# Session - 197500 real-VM Morphe B clone + stock/clone object diff (subagent G)

- **Date:** 2026-11-27
- **Goal:** build/install a Morphe B 197500 `com.grindrapp.android.plus`
  clone that runs the **real** PairIP VM (no `StartupLauncher` stub, no
  string-bag seed), validate the runtime hook timing, and dump/diff the VM
  object at `prog+0x3623c` at pc 161,981 / 83,532 against the stock app.
- **Verdict:** the real-VM clone is built, installed and running the real VM;
  `GppVmPatch` installs and applies the inert patch ~120 ms before the
  `+0x8b124` crash. A purpose-built perf probe dumped the program buffer,
  the `0x3623c` slot/object and the maps table at pc **161,981, 83,532,
  111,068 and 62,665 on both stock and clone** (stock on the gmsaas Android 14
  recipe; clone on MI Note 2 and gmsaas). The `0x3623c` object is **not** the
  branch input: it is a `/proc/self/map_files/` VM string template, identical
  on stock and clone. The real difference is the **parsed maps table at
  `prog+0x40fb3`** (type `0x42` stock vs `0x44` clone) and the native
  APK-check result slots (`0x61792`/`0x61e58`/`0x62d7e`: `1` stock vs
  hashes/`0xffffffff` clone). Program-buffer multi-patches, the maps-type
  patch, an fd-66 redirect to the stock APK and a `VMRunner.openBaseApk`
  stock-APK hook were all applied at runtime and **none** prevents the
  `+0x8b124` crash: the check reads the **clone's APK mapping via
  `/proc/self/maps` + `map_files`**, so the fix is a **native maps/map_files
  hook** (the maps sanitizer), not a program-buffer patch and not a Java
  APK-path hook.
- **Scope:** lab-only. No commits, no `.text` patch, no on-disk asset patch;
  all runtime patches are in memory. The new Gradle flag is lab-only and
  default false.

---

## 1. Real-VM clone (build / install)

### 1.1 Manager and module

The installed MI Note 2 Manager (`dev.fatter.gpp.morphe`,
`5.0.0-dev-7e6d199`, versionCode 17) has all lab flags false
(`PAIRIP_LAB_STUB_STARTUP_LAUNCHER=false`,
`PAIRIP_LAB_SKIP_INTEGRITY_STUBS=false`,
`PAIRIP_LAB_STRING_SEEDS_197500=false`), so its pipeline keeps the real
`StartupLauncher`/`VMRunner` and the normal DEX integrity stubs.

Lab module built from the same tree:

```powershell
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleEmbedDebug `
  "-Pgpp.pairipLabVmPatch=true" "-Pgpp.alloyLabMinimal=true" `
  "-Pgpp.pairipLabSkipIntegrityStubs=true"
```

`app/build/outputs/apk/embed/debug/gpp_v5.0.0-dev-7e6d199-embed-debug.apk`
(12,588,035 B, SHA-256 `1573AC68B3FA05E79349259E7FDA683170B51EB611174BC5F8575277F6B3D490`):
`PAIRIP_LAB_VM_PATCH=true`, `ALLOY_LAB_MINIMAL=true`, seeds/stub false, and
`assets/pairip-vm-patches/197500.json` (inert `offset=377229, 7d -> 7c`,
`fnv1a64After=fc3e420b8e8cf8ec`). The later stock-APK experiments rebuilt the
same module with the additional lab flag `-Pgpp.pairipLabStockApkFd=true`
(§4); the phone clone in §1.2 uses the module above.

### 1.2 On-device clone

```text
adb shell am start -n dev.fatter.gpp.morphe/dev.fatter.gpp.manager.lab.LabCloneActivity \
  --es bundle /data/data/dev.fatter.gpp.morphe/files/lab-gplay/gplay-197500.zip \
  --es mod    /data/data/dev.fatter.gpp.morphe/files/lab-gplay/embed-vmpatch.apk \
  --es label realvm1 --es pack /data/local/tmp/gpp-lab/pack \
  --ez skip_install true
```

`CLONE_RESULT=SUCCESS`; `Morphe B PairIP: splice lib/arm64-v8a/libsqliteJni.so
(1310776 bytes)`, `DEX integrity stubs=3`; LSPatch embedded
`dev.fatter.gpp.morphe.payload`. Output base 127,775,986 B, arm64 split
39,475,754 B, xxhdpi 23,651,114 B.

The installed `.plus` clone (26/11 09:16) was signed with cert SHA-256
`ebad997d...`; the Manager's current keystore (recreated 26/11 10:02) is
`b3704190...`, so an in-place update was impossible. The old APK set was
backed up to `tmp-grid-lab/pairip-197500/backup-minote2-plus-20261127/`, its
data (`files`, `databases`, `shared_prefs`, `no_backup`, `app_webview`;
34.8 MB) tarred to `/data/local/tmp/plus-data-realvm.tar` (pulled to
`C:\Users\fabio\AppData\Local\Temp\opencode\plus-data-realvm.tar`), the old
clone uninstalled, the new one installed, and the data restored as the new
uid (10212) with `chown -R` + `restorecon -R`. Stock `com.grindrapp.android`
was never touched.

Verified: real `StartupLauncher` (`VMRunner.invoke`), `libpairipcore.so`
608,192 B, `libsqliteJni.so` 1,310,776 B (pre-PairIP shim), asset
`t0egBZtxar30wj6o` 452,278 B, module `PAIRIP_LAB_VM_PATCH=true`; no
`GppPairIpSeed`/`GppVmRunnerStub` at runtime.

### 1.3 gmsaas fallback (used for the stock side)

The phones left USB after the first clone probe (see §5). The gmsaas recipe
`gpp-a14-197500-stock` (`e689c208-30c2-41f8-81bd-2b7e621cead3`, Android 14,
arm64, stock Play 197500, `perf_event_paranoid=-1`) was started as
`gpp-realvm-g`; the same Manager/module/bundle produced an identical
real-VM clone and the same `+0x8b124` crash, so the stock/clone A/B was
completed there.

---

## 2. Hook timing (device evidence)

MI Note 2 `158892a4`, Android 15, `adb root`, logcat `-v time`:

```text
12:49:18.866 I/LSPatch-MetaLoader: Bootstrap loader from embedment
12:49:20.137 I/LSPatch: Load modules
12:49:20.353 V/VectorModuleManager: Loading class dev.fatter.gpp.GppXposedModule
12:49:20.880 I/GppVmPatch: install requested pkg=com.grindrapp.android.plus
12:49:20.901 I/GppVmPatch: pack loaded versionCode=197500 programs=1
12:49:20.951 I/GppVmPatch: hook decrypt installed pkg=com.grindrapp.android.plus
12:49:20.953 I/GppVmPatch: hook executeVM installed pkg=com.grindrapp.android.plus
12:49:20.990 D/nativeloader: Load .../lib/arm64/libpairipcore.so ... ok
12:49:21.018 I/GppVmPatch: program name=t0egBZtxar30wj6o len=452278
                           fnv=4d4bf9d9fa357a4b sha=c519250d...c202c4
12:49:21.032 I/GppVmPatch: applied=1 offset=377229 orig=7d repl=7c
                           fnv_after=fc3e420b8e8cf8ec
12:49:21.035 I/GppVmPatch: skip reason=already-patched
12:49:21.155 F/libc: Fatal signal 11 ... fault addr 0xe2f2e617cdfb5459
12:49:22.025 F/DEBUG: #00 pc 000000000008b124 .../libpairipcore.so
```

The module is loaded by LSPatch's
`LSPAppComponentFactoryStub.instantiateApplication` (`LSPApplication.onLoad` →
`XposedInit.loadModules`) **before** the PairIP `Application.attachBaseContext`
that calls `StartupLauncher.launch`. The hook is 204 ms before the crash and
the patch is applied 123 ms before it: **timing is not the blocker**. The
same lines appear on gmsaas (`12:05:33.929` hook, `33.951` applied,
`34.014` crash). No timing fix is needed.

---

## 3. Object dump / stock-clone diff

### 3.1 Probe

`tmp-grid-lab/pairip-197500/tools/realvm_obj_probe.c` (new, lab-only; static
aarch64, NDK 27, `-fno-emulated-tls`):

- caller SIGSTOPs the process as soon as `libpairipcore.so` is mapped
  (`clone_stop_on_lib.sh`);
- **exec mode** (clone, lib extracted): perf execute breakpoint at
  `base+0x49f00` learns `x10` = program buffer (`\0IAP` magic), `w20` =
  452,278 and `x28` = VM state; a data watch at `state+0xC` logs pc writes;
- **poll mode** (stock, lib mapped from the split APK): scans rw anonymous
  regions for the `\0IAP` magic + version 2, then scans stacks for
  `{prog, 452278, pc<len}`; no lib base needed;
- at the requested pcs it dumps the whole program buffer, the 64-bit slots
  `0x3623c`, `0x40fb3`, `0x36ea8`, `0x2c3cc`, `0x31a85`, `0x3313a`,
  `0x44ecc`, `0x47893`, `0x592ad`, `0x60b15`, `0x6c6d8`, and the tagged object
  each slot points to (plus one dereference for JNI indirect refs).

### 3.2 Stock vs clone at pc 161,981 (program buffer)

Stock gmsaas (`com.grindrapp.android`, probe pid 30106, prog
`0x7b5b8a8940`, state `0x7fcf3a1c78`) vs clone gmsaas (prog `0x7b48190940`,
state `0x7fcf39efc8`). Diff: **266 bytes / 59 ranges**. Key slots:

| offset | stock | clone | meaning |
|---|---|---|---|
| `0x36ea8` | `/proc/self/fd/66` | `/proc/self/fd/67` | APK fd path template (program buffer) |
| `0x50439` | `/proc/self/fd/69` | hash `47304e63...` | second fd path (not written on clone) |
| `0x5cf9c` | `/proc/self/fd/69` | hash `5f3fa707...` | second fd path |
| `0x2c3cc` | `0xffffff6b` | `0xc9ae06c8` | selector scratch |
| `0x61792` | `...00000001` | `...98941129` | APK-check result |
| `0x61e58` | `...00000001` | `...29af1388` | APK-check result |
| `0x62d7e` | `...00000001` | `0xffffffff` | APK-check result |
| `0x5c18d` | `0x7d` | `0x7c` | the `GppVmPatch` inert patch byte |

### 3.3 The `0x3623c` and `0x40fb3` objects

- `prog+0x3623c` is a tagged (`0xb4`) VM string buffer starting
  `/proc/self/map_files/` on **both** stock and clone (at 161,981, 83,532 and
  111,068). It is the map_files path template, not the branch object; the
  stock and clone pointers differ only by heap layout. **This is the key
  correction to the earlier hypothesis.**
- `prog+0x40fb3` is the parsed `/proc/self/maps` table: first 8 bytes are the
  object type, next 8 the byte length. Stock: **type `0x42`**, length
  `0xf68` (161,981) / `0xfe0` (83,532); clone: **type `0x44`**, same lengths
  (± one run). The table entries are the maps address ranges and their
  metadata; the clone's table includes the LSPatch origin/module mappings.
- `prog+0x36ea8` is the APK fd path template; `prog+0x47893` is the APK
  directory path (`/data/app/.../com.grindrapp.android...` stock vs
  `...android.plus...` clone).
- At pc 62,665 the clone's `0x3623c`/`0x40fb3` slots are overwritten with
  hashes (`0x7a3e2d6e2e775975`, `0xfffffffffd8ffcff`); stock only reaches
  62,665 in a later VM phase (the probe caught it), with the normal values.

### 3.4 What the diff means

The selector at 83,532 does not read a single program byte at `0x3623c`; it
reads the **maps table** built from `/proc/self/maps` (type `0x42` vs
`0x44`) and the native APK-check results (`0x61792`/`0x61e58`/`0x62d7e`).
The clone's maps contain the LSPatch wrapper/origin/module mappings, so the
native check fails and the check-result slots become hashes/`0xffffffff`.
The fd number (`66` vs `67`) is a consequence of the clone's LSPatch origin
APK, not the identity itself (the 25/11 fd-shim already showed the exact fd
number is not sufficient).

---

## 4. Patches tested at runtime (all in memory)

| Patch | Result |
|---|---|
| `GppVmPatch` inert pack (`0x5c18d 7d->7c`) pre-VM | applied once, ~120 ms before crash; VM unaffected |
| Multi-patch at pc 161,981: `0x2c3cc=0xffffff6b`, `0x61792=1`, `0x61e58=1`, `0x62d7e=1` | `DWPATCH ... ok`; **crash persists** at `+0x8b124` |
| Maps-table type at pc 161,981: write `0x42` at the `0x40fb3` object | `DWPATCH-OBJ ... val=0x42 ok`; **crash persists** |
| fd string at pc 161,981: `prog+0x36ea8 = "/proc/self/fd/66"` with fd 66 = stock Play APK (`Os.dup2`) | `DWPATCH-BYTES ... ok`; **crash persists** |
| Java `VMRunner.openBaseApk()` -> `ZipFile(stock Play APK)` (`-Pgpp.pairipLabStockApkFd=true`) | hook installed (`lab stock-apk base hook: .../com.grindrapp.android.../base.apk`); **crash persists** |

The stock APK's startup asset is byte-identical (same 452,278-byte program,
same FNV), so the Java `openBaseApk` hook only changes the fd/signing block
the Java layer sees. The native check still fails, which proves it reads the
**clone's APK mapping via `/proc/self/maps`/`map_files`**, not the
`VMRunner` ZipFile or the fd number.

### 4.1 The native hook needed

A native hook on the maps/map_files producer (the maps sanitizer), not a
`.text` patch and not a Java hook:

1. **Preferred:** sanitize `/proc/self/maps` for the VM's read so the clone's
   LSPatch wrapper/origin/module mappings are hidden and the table type is
   `0x42` (the 25/11 §14 maps sanitizer already works up to the first check;
   it needs the seccomp/GOT supervisor fix and the 197500 map_files paths).
2. **Alternative:** hook the map_files `readlinkat`/`openat`/`read` path in
   `libpairipcore` (or the module's native lib) so every
   `/proc/self/map_files/<range>` for the clone's APK resolves to the stock
   Play APK (the same stock-APK feed as §4, but at the maps/map_files layer
   instead of the fd/Java layer).
3. A program-buffer multi-patch is **not** sufficient: the tested
   check-result and maps-type writes were applied and the selector still
   chose the tamper path.

No `.text` patch was made; the only in-memory writes were the program-buffer
patches above and the module's runtime hooks.

---

## 5. Remaining blocker

The phones (`158892a4`, `17a3c47f0305`) left USB at ~12:54 (Windows PnP shows
no Android device; `adb kill-server`/`reconnect`, mDNS and wireless `adb
connect` all negative). The MI Note 2 real-VM clone is installed and its
probe dumps are on `/data/local/tmp/realvm-obj.*`; the gmsaas stock/clone
dumps are the completed A/B in §3. The next step is the native maps/map_files
hook above (or the maps sanitizer), not another program patch. When a phone
is reconnected, pull `/data/local/tmp/realvm-obj.*` and re-run the probe to
confirm the gmsaas diff on Android 15.

## 6. Evidence paths

- Manager clone logs: `/sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/realvm1-clone.log`
  (phone), `realvm-g1/g2/g3-clone.log` (gmsaas).
- Probe: `tmp-grid-lab/pairip-197500/tools/realvm_obj_probe.c` + static
  `realvm_obj_probe`; analysis: `tmp-grid-lab/pairip-197500/analyze_realvm_obj.py`.
- Probe scripts: `/data/local/tmp/realvm_clone_83532.sh` (first clone dump),
  `/data/local/tmp/realvm_obj_probe.sh` (clone), `/data/local/tmp/realvm_stock_poll.sh`
  (stock poll), `/data/local/tmp/realvm_patch_161981.sh` (runtime patches).
- Dumps: `C:\Users\fabio\AppData\Local\Temp\opencode\gmsaas-realvm\dumps2`
  (clone), `...\dumps-stock` (stock), `...\dumps` (first clone run).
- Old clone APK backup: `tmp-grid-lab/pairip-197500/backup-minote2-plus-20261127/`;
  data backup `C:\Users\fabio\AppData\Local\Temp\opencode\plus-data-realvm.tar`.
