# Session — PairIP 197500 startup-VM selector decode (2026-11-25)

- **Goal:** decode the clone crash at `libpairipcore+0x8b124` by capturing the call-site
  registers/table on stock and on the clone, isolate what feeds the selector, and propose
  the minimal fix.
- **Result:** the crash is a **VM scratch-slot selector** problem. Stock selects
  `w11=0x27cbc` / `0x4e117` (both load the valid object `0xb400007bbf9d5990`); the clone
  selects `w11=0x33cf3` once, whose slot contains a hash
  (`0xe2f2e617cdfb5051` / `0xfac6402000`), not an object. The table is the same on stock
  and clone (the stock slot at `0x33cf3` holds the same hash). Module/LSPatch and the
  Morphe B DEX integrity stubs are **ruled out**; the clone identity changes the VM
  state/hash. A blind table-entry copy or selector remap does **not** fix it because the
  table slots are scratch and are overwritten at the lookup instant.
- **Instance:** Genymotion SaaS `gpp-pairip-197500-vmprobe`
  (`bde42166-c344-409c-862d-75dd71d63613`), recipe `gpp-a14-197500-stock`.
- **Scope:** lab-only; no commit; the mapping-pack release branch was not touched.

## 1. Method

`perf_event_open` + `PERF_TYPE_BREAKPOINT` (`HW_BREAKPOINT_X`) at
`libpairipcore+0x49f00` (the `bl 0x8b0f0` call site) with `PERF_SAMPLE_REGS_INTR`, no
ptrace. The probe was extended for this session:

- `--validate-off 0`: validate the mapping at the ELF header instead of the not-yet
  faulted `0x49f00` page;
- accept the clone's **extracted** `/data/app/.../lib/arm64/libpairipcore.so` mapping
  (the original tool only accepted `.apk` split mappings);
- `--table --table-off`: read `[x12 + off]` at each hit via `process_vm_readv`
  (`/proc/pid/mem` `pread` rejects the `0xb400…` heap address as a negative `loff_t`);
- no-stop attach: catch the main clone pid at spawn, set the breakpoint while it runs.

Stock was captured with SIGSTOP at lib mapping (195444 Phase A method); the clone was
captured with the no-stop attach because its window is ~1 s.

Tools (lab-local): `tmp-grid-lab/pairip-197500/tools/pairip_site_probe.c`,
`read_mem8.c`, `write_mem8.c`, `table_fix.c`; scripts `clone_vmprobe2.sh`,
`clone_table_fix2.sh`.

## 2. Stock baseline (Play 197500, reaches Home)

Breakpoint at `0x49f00`, 2 849 hits in ~37 ms:

| field | value |
|---|---|
| `x2` (table entry) | `0xb400007bbf9d5990` (valid heap pointer) |
| `x12` (table base) | `0xb400007a85f21940` |
| `w11` (selector) | `0x4e117` × 2 791, `0x27cbc` × 58 |
| `x0` / `x1` | `sp+0x730` / `sp+0x670` (stack buffers) |
| `x30` | lib base + `0x34220` (caller of the `0x49xxx` handler) |

`--table --table-off 0x33cf3` on stock read
`5150fbcd17e6f2e2323a9e7c2bed0400` = **`0xe2f2e617cdfb5051`** at the clone's selector
slot. The stock table and the clone table are the same; stock simply never reads
`0x33cf3`.

## 3. Clone captures

All clones use the 197500 pack; the call site is the same.

| clone | hits | selectors | `x12` table base | crash |
|---|---:|---|---|---|
| LSPatch + GPP module | 1 | `0x33cf3` × 1 | `0xb400007a690d1940` | `+0x8b124`, `x2=0xe2f2e617cdfb5051` |
| **no LSPatch / no module** | 684 | `0x4e117` × 683, `0x33cf3` × 1 | **`0xb400007a85f21940`** | same |
| no LSPatch + **DEX integrity stubs off** | 1 256 | `0x4e117` × 1 255, `0x33cf3` × 1 | **`0xb400007a85f21940`** | same |

The no-LSPatch and no-stubs clones have the **stock table base** and the stock-valid
`0x4e117` entry (`0xb400007bbf9d5990`) for almost all hits; they still take one
`0x33cf3` lookup at the end, which crashes. Therefore:

- **Module/LSPatch is not the cause** (no-LSPatch still crashes).
- **Morphe B DEX integrity stubs are not the cause** (stubs off still crashes).
- The remaining difference is the **clone identity** (package
  `com.grindrapp.android.plus`, Manager signature, APK path/maps) changing the VM
  state/hash. The stock's early `0x27cbc` phase (58 hits) is absent in the clone; the
  clone's first hits are already `0x4e117` and the final hit is `0x33cf3`.

## 4. The selector/table are VM scratch, not stable storage

The selector is the byte offset in the `ldr x2,[x12,w11,uxtw]` at `0x49edc`; `x12` is the
VM scratch/program table (`[x28]`). The stock table at `0x33cf3` contains the same
non-pointer hash as the clone, so the table is not corrupted; the clone reads a slot
that stock never reads.

Two targeted experiments were run:

1. **Table-entry copy** (`table_fix`, `process_vm_writev`): copy the valid object from
   `[table+0x4e117]` (`0xb400007bbf9d5990`) into `[table+0x33cf3]` every 50 µs. The
   copy ran 368 times, but the VM overwrote the slot before the lookup; the crash
   changed only the value (`x2=0x000000fac6402000`, fault `0xfac6402408`), not the site.
2. **Selector remap** (native patch of `libpairipcore.so`: `0x49edc` →
   `b 0x240`; cave at `0x240` remaps `w11==0x33cf3` → `0x4e117`). The patch was
   present in the installed split (`libpairipcore.so` SHA-256 `e7b44fc9…`) and
   executed: the tombstone shows `x11=0x000000000004e117`. The crash persisted at
   `+0x8b124` with `x2=0x000000fac6402000` because the `0x4e117` slot itself held a
   hash at that instant. The slots are scratch/register file values, not stable object
   pointers.

**Conclusion:** a blind table-entry or selector patch is not a valid fix. The clone's
VM state/hash must be made to follow the stock path (or the hash input must be
corrected) before the lookup.

## 5. Next experiment (concrete)

Capture the **VM program/scratch buffer at the first divergence** on stock vs clone and
diff it, exactly as the 195444 Phase D `vm_trace`/`prog` method did:

1. Stock's first phase uses `w11=0x27cbc` (58 hits), the clone's first hits are
   `0x4e117`; the clone's final `0x33cf3` is a downstream consequence. The divergence is
   upstream of the final selector.
2. Use the root `/proc/<pid>/mem` sampler (`tools/vm_trace.c`/`vm_trace2.c`) with the
   197500 startup program length/seed (adapt `check_ctx`; the 195444 constants
   `PROG_LEN=430602`, seed 57, table `0x380` are build-specific) to dump the program
   buffer at the same instant on stock and clone, then diff the scratch slots.
3. Identify the runtime slot written with the clone identity (package/signature/APK
   path/JNI result). Then choose the minimal fix:
   - a targeted module hook that feeds the stock value to the PairIP VM (package name /
     signature / path) without the string-seed stub, or
   - a native patch of the hash stage/case that ignores that input, or
   - a DEX patch of the PairIP Java producer.
4. Only a fix that makes the clone select the stock phase (`0x27cbc`/`0x4e117` at the
   right time) can survive; the table/selector alone cannot.

## 5. Program/scratch buffer diff (same day, follow-up)

The 197500 startup asset is **`assets/t0egBZtxar30wj6o` (452,278 B = `0x6e6b6`)**;
`VmDecryptor.decrypt` is a **no-op** (returns the byte array), so the asset is the
plaintext VM program. At the `0x49f00` call site the program buffer is **`x10`**
(same `x12`) and its length is **`x20 = 0x6e6b6 = 452,278`** — the 195444 ctx scan is
not needed.

- **Stock** (2,847 hits, first selector `0x27cbc`): program buffer at `0x7022a17940`,
  452,278 B; diff vs the asset = **318 B / 51 ranges** (VM scratch writes). The first
  selector slot `0x27cbc` holds the pointer `0xb4000071278a9220`; at `0x36ea8` the VM
  writes **`/proc/self/fd/66`**.
- **Clone** (first observed hit `0x33cf3`; the no-stop attach missed the early
  `0x4e117` hits): program buffer 452,278 B; diff vs stock = **559 B / 159 ranges**.
  At `0x36ea8` the clone writes **`/proc/self/fd/65`**; the stock's `0x27cbc`/`0x4e117`
  slots are zero at the clone's bad-hit state; `0x33cf3` holds the same hash
  `0x5150fbcd17e6f2e2` (= `0xe2f2e617cdfb5051`) on both.

The `/proc/self/fd/N` string is **not present in `libpairipcore.so`**; it is a
runtime/JNI value (the base-APK file descriptor path), not a lib constant. Stock fd
`66`, clone fd `65`. This is the first clear **clone-identity slot**: the VM writes the
APK fd path into the program buffer and hashes it; the one-digit difference changes the
selector path.

The other 158 ranges are pointers/hashes/scratch values from the different VM state
(the clone's first observed hit is already the bad one), so a same-instant pc alignment
(195444 `vm_trace` method) is still needed to separate scratch from identity.

## 6. fd-shift test (same day)

Lab flag `gpp.pairipLabFdShift` (default false) was added; the module opens one
`ParcelFileDescriptor` on `/dev/null` in `onPackageLoaded`, before PairIP's `VMRunner`
opens the base-APK `ZipFile`. Product Manager (integrity stubs ON) + LSPatch + fd-shim
embed; a no-shim LSPatch control was run for comparison.

| | stock | shim clone | no-shim clone |
|---|---|---|---|
| fd slot `0x36ea8` | `/proc/self/fd/66` | `/proc/self/fd/68` | `/proc/self/fd/67` |
| `0x27cbc` hits | 58 | **58** | 0 |
| `0x4e117` hits | 2,791 | 2,360 | 1,746 |
| `0x33cf3` hits | 0 | 1 (crash) | 1 (crash) |
| tombstone | — | `+0x8b124`, `x2=e2f2e617cdfb5051` | same |

`GppFdShim: opened fd=65`; the LSPatch loader/module adds fds, so the base-APK fd is
**68** (shim) / **67** (no shim), not 66. The shim **restores the stock's first phase**
(`0x27cbc` exactly 58 hits) and the main `0x4e117` phase; the final `0x33cf3` persists
in both clones. The fd/runtime-fd state is a real first-phase identity input, but the
final selector needs another input; the exact fd 66 is not required (68 works for
phase 1).

## 7. Next experiment / minimal fix (revised)

The final `0x33cf3` is the remaining divergence. Next: the 195444 same-instant diff at
the final phase — adapt the 197500 ctx/pc (`PROG_LEN` 452,278; relax the 195444
seed/table constants), capture the program buffer at the final `0x33cf3` on the shim
clone and at the stock's corresponding pc, and diff. Likely inputs: the clone signature
(native APK read vs the module's Java `spoofSignatures`), the package name/path, or the
DEX-stub return values. A targeted fix follows the same options (module hook, DEX patch
of `VMRunner`/`SignatureCheck`, or native patch).

## 8. Same-instant diff at pc 161981 and DEX-stub tests (same day)

The 197500 VM state is readable via the thread-local ctx: the interpreter's
`[sp+0x70]` object (or `x28`/`x0`/`x1` candidates) has `state[0]=prog`,
`state[8]=len` (`0x6e6b6`), `state[12]=pc`; the prog pointer is tagged, so both sides
must be masked. With that scan the stock's 2,838 hits have a full pc histogram
(`225808` ×418, `135565` ×81, `83570` ×87, ...). The fd-shim clone's last common pc is
**161981** (stock positions 1366/1416; clone index 284/286); the clone's final bad hit is
**pc 62665**, which the stock never reaches.

Program buffers at pc 161981 (both first selector `0x4e117`), same-instant diff:
**224 B / 51 ranges**.

- fd slot `0x36ea8`: stock `/proc/self/fd/66`, clone `/proc/self/fd/68`.
- Two more fd strings at `0x50439` and `0x5cf9c`: stock `/proc/self/fd/69`, clone hashes
  (not yet written at that pc).
- Check-result-like slots `0x61792`, `0x61e58`, `0x62d7e`: stock `01 00 00 00`, clone
  hashes / `0xffffffff`.
- Many pointer/hash scratch slots (different VM state).

DEX-stub controlled tests (product Manager, fd-shim embed, LSPatch clone):

1. `LicenseClient.checkLicense` stub sets `licenseCheckState = FULL_CHECK_OK` (ordinal 1,
   the stock licensed state) instead of a bare `return-void`.
2. `SignatureCheck.verifySignatureMatches` added to the stubs and returns `true` (the
   stock Play signature check result).

Both were applied (`Morphe B PairIP: DEX integrity stubs=3`), but the clone **still
crashes** at `libpairipcore+0x8b124`, `w11=0x33cf3`, `x2=0xe2f2e617cdfb5051`
(tombstone_06). The `01` slots are therefore **not** the LicenseClient state or the Java
`verifySignatureMatches` result.

Remaining candidates: the **native APK signature read** (the clone is Manager-signed; the
stock Play-signed; the Java `spoofSignatures`/`verifySignatureMatches` stubs do not
affect a native APK signing-block read), the **fd set** (66/69 vs 68; the clone's other fd
strings not written), and the **package name/path** (clone `com.grindrapp.android.plus`
vs stock `com.grindrapp.android`).

## 9. Lab state / non-claims

- The product pack was **reverted** to the validated `libsqliteJni.so`-only RX dump
  (`pairip-decrypt/197500/pack.json`, `libsqliteJni.so` SHA-256 `6ea3e52a…`). The
  experimental patched `libpairipcore.so` is lab-only at
  `tmp-grid-lab/pairip-197500/lab-libpairipcore-selpatch.so` (SHA-256 `e7b44fc9…`).
- The selector-remap patch is **not a fix**; it only proved the selector executes and
  the slot is scratch.
- No commit. No product claim. The mapping-pack release branch is untouched.
- Artifacts: `stock-site3.samples`, `stock-table.table`, `clone-site.samples`,
  `clone-nolspatch.samples`, `clone-nostubs.samples`, `tombstone_10/12/13.txt`,
  `clone-selpatch-arm64.apk`, the probe/read/write/table_fix tools and scripts.

## 10. Follow-up: identity-input elimination (later session)

The fresh `gpp-pairip-197500-sigcheck` instance was used to test the remaining
identity candidates. Results (all negative):

- **The stock Play app never maps `libpairipcore.so`.** A cold start (even after
  `pm clear`) shows no `pairip` mapping; the VM is PairIP's *tamper response*, not
  the normal startup path. The earlier "stock baseline" was a gplay-installed
  (non-Play-installer) stock APK, which runs the VM on the valid-signature path.
- **The VM does not use Java identity APIs.** The Java probe's
  `getPackageInfo`/`Signature.toByteArray` calls before the crash come from
  LSPatch (`LSPatch_.getPackageName`) and the module, not the VM; no
  `getPackageInfo` call is logged by the VM. A native-caller spoof of
  `getPackageName` (empty caller stack) did not change the crash.
- **APK content is not the native VM input.** Replacing the installed clone's
  base + split APKs with the Play-signed stock 197500 APKs removes the native
  `+0x8b124` crash but trips the Java
  `com.pairip.SignatureCheck.verifyIntegrity` (`SignatureTamperedException`),
  because the installed package signature (Manager) no longer matches the APK.
  The native VM is downstream of that Java check.
- **Process name is not the input.** `Process.setArgV0("com.grindrapp.android")`
  succeeds (task name becomes `indrapp.android`) but the crash is identical.
- **The fd path string is not sufficient.** `--patch-fd` rewrote
  `/proc/self/fd/67` to `/proc/self/fd/66` in the decrypted program buffer
  (271 leaf hits, patch logged) and the crash is unchanged. fd targets were
  already ruled out by the urandom/eventpoll `dup2` test.
- **`memcmp` is not the signature comparison.** The lib calls `memcmp` 2,896
  times in the startup window, all with length 3 (call sites 0x2d1ec and
  0x6b784), so the cert/hash check is inline VM bytecode, not libc `memcmp`.
- **The `-1` slot is a scratch register, not a dedicated flag.** Slot polling
  shows 0x62d7e is a general VM register (values 0, 1, 0x63, 0x66, 0x2c4f8, ...);
  the failure path writes `0xffffffff` at VM pc 256982, and pc 62665 then
  writes 1 before the crash. The check is the branch that reaches that path,
  upstream of pc 256982.

Remaining candidates: the **package name/path** read natively from the APK
path/`/proc/self/maps` (the clone path contains `.plus`), the **LSPatch/maps
presence** (the clone maps `LSPatch_`/module dex; the stock baseline does not),
or a VM-program hash input not yet identified. The next step is a native hook
on the VM's path/maps reads (or a static VM-program patch), not a Java hook.

## 11. `verifyIntegrity` gate test (stock APK + stub) — clean negative

- Method: `com.pairip.SignatureCheck.verifyIntegrity(Landroid/content/Context;)V`
  in `classes2.dex` (jadx `SignatureCheck.java:24`). Call site:
  `com.pairip.application.Application.attachBaseContext` (jadx `Application.java:15`;
  smali `invoke-static {p0}, Lcom/pairip/SignatureCheck;->verifyIntegrity(Landroid/content/Context;)V`).
  The original throws `SignatureTamperedException("Apk signature is invalid.")` at
  `SignatureCheck.java:32` when the installed-package SHA-256 is not the expected or
  allowlisted Play certificate.
- The product Morphe B pipeline **already** stubs it: `integrityTargets` in
  `PairIpStaticDecrypt.kt` includes `Lcom/pairip/SignatureCheck; -> verifyIntegrity`,
  and the clone logs `DEX integrity stubs=3` (verifyIntegrity,
  verifySignatureMatches, LicenseClient.checkLicense). The earlier stock-APK swap's
  `SignatureTamperedException` came from replacing the **stubbed clone base** with
  the **unstubbed stock base**.
- Gate test: stubbed the stock Play-signed base's `classes2.dex`
  (`verifyIntegrity` → `return-void`, `verifySignatureMatches` → true,
  `checkLicense` → `FULL_CHECK_OK`), re-inserted the stock v3 signing block, and
  installed the stock Play-signed splits under the `.plus` clone.
- Result: **no `SignatureTamperedException`**; `libpairipcore.so` maps and the
  native VM runs, but still crashes at `+0x8b124`, `w11=0x33cf3`,
  `x2=0xe2f2e617cdfb5051` (tombstone_00, 09:08:03). The stack still carries the
  stock task name `ndrapp.android`.
- Conclusion: `verifyIntegrity` is not the native VM input. The remaining input is
  the installed package identity (Manager signature / `.plus` package, path,
  installer) read natively, not the APK file contents. Next: native hook on the
  VM's package/signature read or a static VM-program patch.

## 12. Play install-source test and native map_files read

- `packages.xml` (ABX) for the clone was patched with the BKI approach
  (`abx2xml`/`xml2abx`, Play uid 10103):
  `installer="com.android.vending"`, `installerUid="10103"`,
  `packageSource="2"`, `installInitiator="com.android.vending"`.
  `dumpsys package com.grindrapp.android.plus` confirmed
  installer/initiating `com.android.vending`, `packageSource=2`.
- The clone still crashes at `+0x8b124`, `w11=0x33cf3`,
  `x2=0xe2f2e617cdfb5051` (tombstone_04). Installer/source is **not** the native
  input.
- `adb install-multiple -i com.android.vending` alone left
  `initiatingPackageName=com.android.shell`, `packageSource=1`; the Play-uid
  session install (`su 10103 pm install-create --user 0 ...`) was blocked by
  session ownership, so the ABX patch was used.
- Native syscall tracing (`--syscall` on libpairipcore's `syscall` wrapper at
  `0x16c00`) shows the VM calls
  `readlinkat("/proc/self/map_files/<range>")`; the logged target is the clone's
  `/data/app/~~TJBy.../com.grindrapp.android.plus-.../lib/arm64/libpairipcore.so`.
  The VM reads its own mapped lib path (`.plus`) as identity. This is the
  remaining native path input.
- Next: native map_files/readlinkat spoof (return the stock
  `.../com.grindrapp.android.../lib/arm64/libpairipcore.so` path) or the
  Morphe strip / picarica startup-program patch.

## 13. Morphe strip and static path-hook results

### Strip (picarica equivalent)
- Manager built with `-Pgpp.pairipLabStubStartupLauncher=true`; clone log:
  `Morphe B PairIP LAB: StartupLauncher.launch → return-void (VMRunner kept)`,
  `DEX integrity stubs=4`, `StartupLauncher.launch stubs=1`, pack spliced.
- Result: the native `libpairipcore+0x8b124` crash is gone, but the app dies in
  Firebase init: `java.lang.NullPointerException: name == null` at
  `m0j.<clinit>` (`Class.getDeclaredField`), from
  `FirebaseInitProvider.onCreate`. The PairIP startup program also performs
  required string/field initialization; stubbing it breaks the app's obfuscated
  classes. Strip alone is not viable for Grindr 197500.

### Static path hook (path A)
- Patched `libpairipcore.so`: new RX PT_LOAD at `0x9a000`; `syscall` wrapper
  (`0x16c00`) → hook; hook rewrites
  `readlinkat("/proc/self/map_files/...")` for `libpairipcore.so` to the stock
  split path
  `/data/app/~~dUnLX.../com.grindrapp.android-VMVy.../split_config.arm64_v8a.apk`.
- Probe confirmed the VM's readlinkat result is the stock split path.
- The clone still crashes at `libpairipcore+0x8b124`, `w11=0x33cf3`,
  `x2=0xe2f2e617cdfb5051` (tombstone_02). The path is not sufficient: the VM
  likely also verifies the lib's code (the patched `.text`/wrapper), so a static
  code patch is brittle.
- Conclusion: a module-level interception that leaves the lib's code intact
  (e.g. seccomp user-notif on `readlinkat`, or a runtime hook after the code
  check) is the next step. The strip needs the PairIP string init fixed.
- The validated pack was restored to `libsqliteJni.so` only; the patched
  `libpairipcore` hook is a lab artifact at
  `tmp-grid-lab/pairip-197500/hook/libpairipcore-hook.so`.

## 14. Runtime seccomp path hook + LoadedApk identity spoof

- Built `libgpp_pairip_seccomp.so` (seccomp user-notification on `readlinkat`;
  rewrites the `libpairipcore` map_files result to the stock split path; the
  `libpairipcore` code is untouched) and loaded it from the lab module
  (`GppSeccomp: installed stockPath=...` confirmed). The clone used the stock
  `libpairipcore` and the `libsqliteJni`-only pack.
- The VM still crashed at `libpairipcore+0x8b124` (tombstone_00/03). The map path
  alone is not sufficient.
- Added a lab `Application.attach` BEFORE hook to spoof
  `LoadedApk.mPackageInfo` (stock Play cert `STOCK_CERT_B64`,
  `com.grindrapp.android`, stock base `sourceDir`). The `GppSigSpoof` log did
  **not** appear, so the attach-BEFORE hook/reflection did not take effect; the
  VM still crashed. The remaining check is the installed-package identity
  (signatures/package), not the map path.
- Next: fix the `LoadedApk`/`PackageInfo` spoof hook point (the attach BEFORE hook
  or a `PackageInfo`/`LoadedApk` constructor hook), or patch the VM program's
  package/signature check. The seccomp path hook is productizable in principle.

## 15. Live LoadedApk spoof + VM guard/slot patch (same day)

- The module loads **after** `Application.attach`, so the attach/`LoadedApk.<init>`
  hooks never fire for the host. Replaced them with a direct rewrite of the live
  `ActivityThread.mBoundApplication.info` at module load:
  - `LoadedApk.mApplicationInfo.packageName = com.grindrapp.android`
  - `sourceDir` / `publicSourceDir` = stock base path
  - `mPackageName` / `mAppDir` / `mResDir` = stock (best effort)
  - log: `GppSigSpoof: direct LoadedApk -> pkg=com.grindrapp.android src=... appInfo=com.grindrapp.android`
  The spoof runs before `Application.onCreate`/`StartupLauncher`, yet the VM still
  crashes at `+0x8b124`, `w11=0x33cf3`, `x2=0xe2f2e617cdfb5051`.
- The Java binder probe now also returns the stock `PackageInfo`/`ApplicationInfo`/
  `InstallSourceInfo` for native callers; no native caller was observed before the
  crash.
- Native guard experiment (`libpairipcore.so` `+0x8b108` -> new RX `PT_LOAD` at
  `0x9a000`): when the VM passes a non-pointer (top16 not `0`/`0xb400`) to the
  readline helper at `0x8b0f0`, take the function's `-1` path. The `+0x8b124`
  dereference disappears, but the VM then loops at pc 62665 (1318 hits) and
  crashes at `+0x4cd20` (`x0=-1`, `x2=0xe2f2e617cdfb5051`): the missing object is
  required and the VM state is inconsistent.
- Program-buffer slot patch (stock `1`/`0x54` check-result slots at `0x31d1`,
  `0x15cf0`, `0x18951`, `0x18c78`, `0x285c6`, `0x37b13`, `0x61792`, `0x61e58`,
  `0x62d7e`, `0x658ca`) applied at the first `0x49f00` hit: no change; the VM
  still reaches pc 62665 and the guard path.
- Conclusion: the remaining input is **not** the Java package/signature/sourceDir;
  it is the VM tamper branch itself (the clone's DEX/LSPatch state), upstream of
  pc 161981. The minimal fix is a VM-program patch at the branch that selects
  slot `0x33cf3`, which requires the VM bytecode decode (the 195444 `re/jvm.py`
  emulator is the existing tool) or a native interpreter-dispatch patch.
- The stock `libpairipcore` remains the product default; the guard lib is lab-only
  at `tmp-grid-lab/pairip-197500/libs/libpairipcore-guard.so`. Pack restored to
  `libsqliteJni.so` only (`6ea3e52a...`); instance stopped; no commit.

## 16. VM branch at pc 161981: slot 0x3623c (partial flip)

- Adapted the 195444 `re/emu_run2.py` harness to the 197500 lib/asset
  (`executeVM=0x6986c`, syscall `svc` at `0x16c1c`, `0x98048` JNIEnv cache).
  The harness now copies the 452,278-byte asset and enters the 197500 VM, but
  the 197500 startup currently hits a `malloc(0x4000000f)` in the emulator's
  object model, so the offline run is still WIP.
- Device probe at pc 161981: the branch reads the 64-bit program-buffer slot
  at `prog+0x3623c`:
  - stock: `0xb40000713bc45bb0`
  - clone: `0xb40000713bc48a30`
- Patching only the low 4 bytes at `0x3623c` to `0x3bc45bb0` flips the branch:
  the probe sees **no pc 62665** and 16 hits at the stock successor **pc 83532**.
  Patching `0x2c3cc` alone does not flip it.
- The VM then survives `libpairipcore+0x8b124`, but crashes at
  `libpairipcore+0x491d8` (libc `free`): `x1=0x743bc45bb0`, `x28=0x3623c`.
  The stock tagged pointer is not a valid clone allocation, i.e. the VM's
  object table at the branch differs from stock; the branch patch is too late.
- Next minimal patch: identify the object at `0x...5bb0` (stock) vs `0x...8a30`
  (clone) and either copy/allocate it at the stock offset, or patch the
  comparison to accept the clone pointer without replacing the live pointer, or
  fix the earlier tamper input so the object table matches stock. The branch
  slot and successor are now exact; `libsqliteJni`/`JNI_OnLoad`/Home are not
  reached yet.

## 17. Object at 0x3623c and the JNI `NewStringUTF` path

- The branch slot `0x3623c` is a tagged pointer to a VM file/string object:
  - stock: `0xb40000713bc45bb0`
  - clone: `0xb40000713bc48a30`
  Patching the clone slot to the stock pointer flips the branch to pc 83532,
  but the stock pointer is not a valid clone allocation; the next `free` at
  `libpairipcore+0x491d8` crashes (`x1=0x743bc45bb0`, `x28=0x3623c`).
- The device fault before the branch is at `libpairipcore+0x76a44`, a JNI
  `NewStringUTF` call (index 167) through the cached JNIEnv; the JNIEnv cache
  is the global at `0x98048`. The 197500 VM uses a string/object value as a
  size in the emulator (`malloc(0x4000000f)` at `0x29f04`).
- Emulator status: with `0x98048 = JNIENV_BASE`, the 197500 VM enters and
  copies the 452,278-byte asset; it stops on that huge `malloc` because the
  197500 JNI/string model is not calibrated. The 195444 `jvm.py` model needs
  the 197500 `NewStringUTF`/string-length behaviour.
- Next minimal patch: keep the clone's live pointer and patch the comparison
  in the handler at pc 161981 to take the stock successor 83532. The native
  dispatch analogue is around `0x6997c` (197500 counterpart of the 195444
  `0x69EC8` dispatch key); trace it with the emulator or a native breakpoint.
  If that is not tractable, calibrate `jvm.py`'s `NewStringUTF`/string model
  so the emulator reproduces the stock object table.

## 18. Native dispatch `0x6997c` and the readline/JNI path

- `0x6997c` is the VM dispatch binary search on hash `w20`; its case constants
  are `0x467941a9`, `0xf4f4ff72`, `0x641a6eb8`, `0x467941aa`, `0x5d2afdf2`,
  `0xe13a1794`, `0x4e0bf1d7`, `0xc133d08d`. The branch at pc 161981 is not a
  direct slot compare: it is in the readline/JNI path (`0x8b0f0` called from
  `0x49f00`; `NewStringUTF` index 167 at `+0x76a44`).
- The `0x3623c` slot is the file/string object (stock `0xb40000713bc45bb0`,
  clone `0xb40000713bc48a30`). Substituting the stock pointer flips the branch
  but `free` fails because the clone has no stock object at that address.
- Emulator: with `0x98048 = JNIENV_BASE` it copies the asset and stops at
  `malloc(0x4000000f)` from `0x29f04`. This is a 197500 `executeVM`
  argument/context mismatch (the harness still passes 195444-style x1/x3), not
  only `NewStringUTF`; the object model needs the 197500 call signature.
- Next minimal patch: calibrate the emulator's `executeVM` args and
  `NewStringUTF`/string model, hook `0x6997c`, log `w20` and the handler for
  pc 161981, then patch that handler's branch (or the readline result path) to
  force 83532 while keeping the clone pointer.

## 19. Emulator calibration: JNI_OnLoad + the 197500 executeVM signature

- The 197500 `executeVM` native signature is
  `([B[Ljava/lang/Object;)Ljava/lang/Object;` (from the RegisterNatives table
  at `0x88fe0`-`0x890e0`): a byte[] program and an Object[] context. The
  harness's `x3=0` was wrong.
- Calling `JNI_OnLoad` (`0x87eac`) with a fake JavaVM whose `GetEnv` returns
  `JNIENV_BASE` initializes `0x98048`/`0x98028`; the huge
  `malloc(0x4000000f)` is gone and the emulator now runs the full 197500
  startup.
- The emulator reproduces the device crash exactly:
  `INVALID addr=0xe2f2e617cdfb5459 pc=0x8b124` (the `+0x8b124` path).
- Negative: NOP at `0x49f24` (the readline newline branch) does not change the
  crash; the deciding branch is elsewhere. The `0x6997c` hash dispatch is not
  the instruction dispatch (no `0x4e117`/`0x33cf3` hits in the trace).
- Next minimal patch: use the working emulator to find the 197500 state/pc
  commit and the readline handler that selects 62665 vs 83532. The 195444
  state hook at `0x349b4` does not fire in 197500; hook the 197500 state write
  or use the device data watchpoint on `prog+0x3623c`, then patch the handler
  to force 83532 while keeping the clone pointer.

## 20. 197500 state/pc commit trace

- The 197500 VM state pointer is `x28`; the pc is at `[x28+0xC]`. Hooks at
  `0x349B8`, `0x38EA8`, `0x38ED0`, `0x39F78`, `0x3D8CC`, `0x34A48`,
  `0x3505C` found `STATE_PTR=0x101fee38` and the pc-write sites:
  `0x3951C`, `0x57060`-`0x570EC`, `0x69EDC`, `0x46CCC`-`0x46DA4`.
- Emulator pc sequence around the branch: `161252 -> 161298 -> 152214`;
  **no 161981**. The emulator reproduces the `+0x8b124` crash but not the
  device's exact 161981 path, because the JNI/object model is still
  approximate.
- Next minimal patch: on the device, data-watch the state pc field (or the
  program slot `0x3623c`) to find the writer for 161981, then patch that
  writer (or the VM program) to force 83532 while keeping the clone pointer.

## 21. Device data-watch attempt on the state pc

- At pc 83532 the ctx/state were read from the dumped x28:
  `ctx=0x7ffcd42708`, `state=[ctx+0x88]=0x715ad95000`; the program buffer was
  `0x6e5c603940` in two runs.
- A pre-set watchpoint on `state+0xC` or `prog+0x3623c` missed: the state and
  program-buffer addresses are not stable across app restarts (ASLR), and the
  probe's `--data-watch` ctx poll (`scan_stack_for_ctx`) does not find the
  197500 ctx before the VM crashes.
- The probe now supports `--watch-addr`, `--watch-len`, and `--watch-state`;
  the remaining work is a dynamic second perf event opened at the first
  `0x49f00` hit (when x28/x0/x1 give the ctx/state), then log the writer of
  161981.
- Next minimal patch: implement that dynamic watchpoint, catch the 161981
  writer, and patch that writer (or the VM program) to force 83532 while
  keeping the clone pointer.

## 22. Dynamic state-pc watchpoint (implemented; heap-state layout still missing)

- The probe now opens a second `PERF_TYPE_BREAKPOINT` at the first `0x49f00`
  hit (`open_dynamic_watch`), with `--watch-addr`, `--watch-len`, and
  `--watch-state`; `read_ctx_state`/`scan_state_pc` return the state pointer.
- The dynamic watch armed on the stack state found by `scan_state_pc`
  (`dw armed addr=0x7feb3d5124 len=4`), but no `DW161981` was logged.
- `read_ctx_state` on the heap state at `ctx+0x88` did not validate: the
  197500 `VMState` layout is not the 195444 `state[0]=prog, [8]=len, [12]=pc`
  assumption, so `g_state_real` stayed 0 and the watch used the stack copy.
- Next minimal patch: dump the heap state at `[ctx+0x88]` at the branch and
  locate its pc field, then watch that field (or the stack state that actually
  receives the 161981 write).

## 23. Heap state dump at pc 62665

- Dump at the clone bad hit: `ctx=0x7fe746a508`,
  `state=[ctx+0x88]=0x7a2bc1e000`, `pc=62665`, `len=452278`.
- The first `0x100` bytes of that state contain **no** `62665` and **no**
  `452278`; the 197500 `VMState` layout is not the 195444
  `state[0]=prog, [8]=len, [12]=pc` layout.
- The dynamic watch armed on the stack state found by `scan_state_pc`
  (`0x7fe746a508+0xC`) but saw no pc writes: that stack struct is not the
  interpreter's write target.
- Next minimal patch: dump a larger region (`0x400`-`0x1000`) of the ctx/state
  and search for `62665`/`452278`, or instrument the `str w?,[x28,#0xC]` sites
  to read the live `x28` state pointer at runtime and watch that address.

## 24. 62665 writer caught; branch patch reaches `strlen(NULL)`

- Dynamic watch on the live `x28` state pc caught:
  - `DWPC val=161981 reg=11 ip=base+0x5AF30` (stock pc writer)
  - `DWPC val=62665 reg=13 ip=base+0x49DD8/0x49DE8` (clone pc writer)
- The 62665 value is stored by `str w13,[x28,#0xC]` at **`+0x49DE8`**
  (readline/selector code); the stock 161981 is written at **`+0x5AF30`**.
- Native branch patch: site `+0x49DE8` -> RX cave; if `w13 == 62665`,
  `w13 = 83532`; then `str w13,[x28,#0xC]`. Patched `libpairipcore.so`
  spliced through the pack.
- Result: the clone **survives `+0x8b124`** but crashes at
  **`libpairipcore+0x2d774`** in `strlen(NULL)` (`x0=0`). The branch patch is
  necessary but not sufficient: the readline result/string is still null.
- Next minimal patch: make the readline helper (`0x8b0F0`/`0x49F00`) return
  the stock line/string, or patch the null-string check at `+0x2D774`; then
  retest the clone.

## 25. Branch + strlen patch: app survives, VM spins on `/proc/self/status`

- The branch patch (`+0x49DE8`, 62665 -> 83532) plus the `strlen(NULL)` patch
  (`+0x2D774` -> cave, returns 0 for null) makes the clone **survive**
  `+0x8B124` and `+0x2D774`. The process stays alive; the resumed activity is
  `HomeActivityOriginal`, but the UI is blank and `libsqliteJni`/`JNI_OnLoad`
  are not reached.
- The main thread is spinning in `libpairipcore+0x33F28` (VM interpreter), not
  waiting.
- The readline source is **`/proc/self/status`** (fd 68); the buffer holds
  `us_allowed_list: 0-7`. The clone's readline returns NULL at the end of that
  file; the `strlen` patch turns the null into an empty string, and the VM
  loops on the status/identity check.
- Next minimal patch: set the main-thread comm to the stock 15-char
  `com.grindrapp.a` (`prctl(PR_SET_NAME)`) before the VM reads
  `/proc/self/status`, or seccomp-hook `read` on the status fd to return the
  stock status content. Then retest for `libsqliteJni`/`JNI_OnLoad`/Home.

## 26. Comm patch applied; VM still spins in the status syscall

- `PairIpSeccompHook.setComm("com.grindrapp.a")` runs before the VM
  (`GppComm: set com.grindrapp.a`), and `debuggerd` shows the main thread
  name as `com.grindrapp.a`.
- The app survives, but the UI stays blank; `libsqliteJni`/`JNI_OnLoad` are
  still not reached.
- The main thread is caught at `libpairipcore+0x16C20` (the syscall wrapper
  `ret`), i.e. the VM is looping on the `/proc/self/status` read/syscall, not
  only on the `Name:` field.
- Next minimal patch: seccomp-hook `read` on the status fd (68) and return a
  stock `/proc/self/status` snapshot, or patch the status parser/loop. The
  remaining differing fields are the process identity (Pid/PPid/Uid/Gid/
  VmRSS/Sig*), not just `Name`.

## 27. Seccomp `read` hook on the status fd

- Implemented in `app/src/main/cpp/gpp_pairip_seccomp.c`:
  - the BPF filter now traps `read` for fd 68 (and keeps `readlinkat`);
  - the supervisor returns the stock `/proc/self/status` snapshot
    (`Name: indrapp.android`, stock `Pid 4572`, `PPid 2095`, `Uid/Gid 10111`,
    `VmRSS`/`Sig*` from the stock process).
- The module sets the comm to `indrapp.android`; the read hook is loaded and
  installed.
- Result: the clone stays alive, but the main thread is at
  `libpairipcore+0x16c1c` (the `svc`), `libsqliteJni`/`JNI_OnLoad` are not
  reached, and the UI stays blank. The status snapshot did not unstick the
  VM.
- Next minimal patch: trace the syscall number at `0x16c1c` (the status
  `read`, or a `futex`/`nanosleep`); if it is the status read, adjust the
  snapshot to the fields the parser actually compares (clone real Pid/Uid vs
  stock); if it is a `futex`, inspect the lock/supervisor path.

## 28. Syscall at `0x16C1C`: `read` fd 68 on `/proc/<pid>/status`

- Probe sample at `0x16C1C`:
  `x8=0x3F` (read), `x0=0x44` (fd 68), `x1=0xb4000077378e7554`,
  `x2=0x400`. The syscall is the status `read`, not a futex.
- The seccomp read hook traps fd 68, resolves `/proc/7516/status`, and returns
  the real status (1024 + 135 bytes) with `Name`/`TracerPid`/`Seccomp`/
  `NoNewPrivs` patched. The VM reads the status to EOF and then loops on
  `read fd=68` returning 0.
- Both the full stock snapshot and the hybrid real-status snapshot still
  loop; the exact parser field is not yet identified. `libsqliteJni`/
  `JNI_OnLoad` are not reached.
- Next minimal patch: trace the status parser/loop (the field it expects after
  EOF, likely a capability/signal/identity line or the EOF handling) and patch
  that field/branch.

## 29. Status read hook: stock snapshot + real Pid (built, not tested)

- Confirmed at `0x16C1C`: `read` fd 68 (`x8=0x3F`, `x0=0x44`,
  `x2=0x400`), target `/proc/<pid>/status`.
- The read hook returns the full stock snapshot; the VM reads 1024 + 135
  bytes and then loops on `read=0` at EOF.
- Built the next hybrid: stock status snapshot with `Tgid`/`Pid`/`NSpid`/
  `NStgid` patched to the real clone pid, so the parser sees the stock
  `Name`/`Seccomp`/`NoNewPrivs`/caps/signals but the real pid identity.
- The lab instance hit its run limit and stopped before this hybrid could be
  installed/tested. The build is in `libgpp_pairip_seccomp.so`/embed.
- Next: start a fresh instance, test the stock+Pid hybrid; if the VM still
  loops, trace the parser field (caps/signal/EOF handling) and patch it.

## 30. Stock snapshot + real Pid: still loops at EOF

- The hybrid read hook returns the stock status snapshot (1162 bytes) with
  `Tgid`/`Pid`/`NSpid`/`NStgid` patched to the real clone pid.
- Log:
  `read status fd=68 ret=1024 start=0`, `ret=138 start=1024`,
  then `ret=0 start=1162` repeatedly.
- The process stays alive, but `libsqliteJni` is not mapped and `JNI_OnLoad`
  is not reached. The parser still loops at EOF; the exact field/EOF handling
  remains unidentified.
- Next minimal patch: log the full status buffer and trace the parser's
  expected field/line after EOF (caps/signal/identity or the readline EOF
  handling), then patch that field/branch.
