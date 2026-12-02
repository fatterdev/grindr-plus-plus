# Session — 197500 pairipfix port + picarica strip (2026-11-26)

- **Goal:** finish Morphe B 197500 by porting the four `pairipfix` Java hook groups,
  then (if still blocked) applying the picarica surgical patch and handling the
  Firebase/PairIP string init.
- **Result:** both paths are **negative**. The Java hooks leave the native VM crash at
  `libpairipcore+0x8b124` untouched. The strip + 197500 string seed gets past PairIP
  startup, Firebase, and IMG.LY, and even loads `libsqliteJni`; but the app **needs the
  feature VM** for its activity lifecycle and the protected-lib runtime decrypt state.
  Stubbing `VMRunner.invoke` produces `SuperNotCalledException`; the pack's
  `sqlite3MallocZero` reaches a null call (the no-pack stock lib SIGILLs in the
  encrypted RX). The remaining root fix is the native VM `/proc/self/status`
  parser/EOF branch (run the startup program to completion).
- **Instance:** Genymotion SaaS `gpp-197500-pairipfix`
  (`6b74e224-371a-4c2d-895d-e82d1a65c481`), recipe `gpp-a14-197500-stock`
  (`e689c208-30c2-41f8-81bd-2b7e621cead3`), Android 14 arm64, Play-installed licensed
  197500. Stopped after the run.
- **Scope:** lab-only; no commit; the mapping-pack release branch was not touched.

## 1. Builds and flags

| Artifact | Flags | Size | SHA-256 |
|---|---|---:|---|
| Manager `gpp_v5.0.0-dev-7e6d199-morphe-debug.apk` | `pairipLabPairipfix=true`, `pairipLabSkipIntegrityStubs=true` (A); `pairipLabStubStartupLauncher=true` (B–D) | 46,787,956 | `78ca969d…` |
| Embed `gpp_v5.0.0-dev-7e6d199-embed-debug.apk` | `pairipLabPairipfix=true` (A); `pairipLabStringSeeds197500=true` (B–D) | 12,587,953 | `fea733e8…` |
| Seed dump `pairip-seeds-197500.json` | from stock via Vector/Alloy | 220,684 | `a4de36e6…` |
| Pack `pairip-decrypt/197500/libsqliteJni.so` | validated RX pack | 1,345,696 | `6ea3e52a…` |

The pack was staged from `/data/local/tmp/gpp-pack` by a new lab-only
`LabCloneActivity --es pack <dir>` extra (the app copies it to its external files dir;
`adb`-created dirs under `/sdcard/Android/data` are shell-owned and unreadable to the
app).

## 2. A — pairipfix Java hooks (negative)

DEX integrity stubs were **disabled** (`DEX integrity stubs disabled`, DEX left
byte-identical) so the runtime hooks were the only PairIP change. The clone log:

```text
GppPairIpFix: install pkg=com.grindrapp.android.plus
GppPairIpFix: SignatureCheck applied
GppPairIpFix: licenseCheckState=FULL_CHECK_OK (FULL_CHECK_OK)
GppPairIpFix: LicenseClient failed: com.pairip.licensecheck3.LicenseClientV3
GppPairIpFix: LicenseActivity applied
GppPairIpFix: LicenseResponse failed: com.pairip.licensecheck.ResponseValidator
GppPairIpFix: pairipfix groups applied=2/4
```

197500 has no `licensecheck3` package and no `ResponseValidator` class. The main
methods of those groups **were** installed; the group report was false because the
optional prior-art probes threw `ClassNotFoundException`. This was fixed after the run
(`findMethods` now uses `findClassIfExists`; absent optional classes log and return
empty), so the next build reports `4/4` for the 197500 surface.

The clone still died at the same native site:

```text
Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459
  in tid 7836 (pp.android.plus)
#00 pc 000000000008b124 .../lib/arm64/libpairipcore.so
```

**Verdict:** `SignatureCheck`, `LicenseClient`, `LicenseActivity`, and
`LicenseResponseHelper` hooks do not feed the native VM selector. This closes the
pairipfix follow-up.

## 3. B — picarica strip + 197500 string seeds (gets past startup, then feature VM)

Manager: `-Pgpp.pairipLabStubStartupLauncher=true` (stubs `StartupLauncher.launch`,
`verifyIntegrity`, `verifySignatureMatches`, `checkLicense`; `DEX integrity stubs=4`,
`StartupLauncher.launch stubs=1`). Embed: `PAIRIP_LAB_STRING_SEEDS_197500=true`, which
loads `assets/pairip-seeds-197500.json` and also installs the IMG.LY bypass.

The seed was dumped from the **stock Play app** with the Vector/Alloy module, not
Frida: a Frida spawn of the stock app triggers PairIP and crashes at the same
`+0x8b124`. The module dump (`GppPairIpSeedDump`) wrote
`/sdcard/Android/data/com.grindrapp.android/files/pairip-seeds-197500.json`:
**95 classes / 2,145 fields**. The first missing value from the strip run,
`vUGbAdVNMlg.Drgcm`, is `"_aq"` (Firebase Analytics event-param filter in `dv00`).

Clone log:

```text
GppPairIpSeed: done pkg=com.grindrapp.android.plus classes=95 fields=2145
GppImgLyBypass: IMGLYAutoInit.onCreate stubbed
FirebaseInitProvider: FirebaseApp initialization successful
```

Then a native crash on a background thread:

```text
Fatal signal 11 (SIGSEGV), code 2 (SEGV_ACCERR), fault addr 0xb400006f97bf3000
  in tid 17915 (DefaultDispatch), pid 17761 (pp.android.plus)
#00 pc 000000000005d73c .../lib/arm64/libpairipcore.so
x23 00000000467941a9  x28 00000000467941aa  x29 000000005d2afdf2
```

The registers are the VM dispatch hash constants from `+0x6997c`. Disassembly at
`+0x5d73c` is the FNV-style hash loop `ldrsb x16,[x12,x13]`; the caller at `+0x5cd8c`
stores the hash at `[x8,#0xc]`. The app calls the feature VM directly from a
coroutine, and the startup program's native VM state is missing because the startup
program was skipped. The Java seeds only cover static String fields, not VM state.

**The pack is loaded before this crash.** `tombstone_04` (the later seeded run) shows
the app actually reached `libsqliteJni`:

```text
signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0
#00 pc 0x0 <unknown>
#01 pc 0x536c0 libsqliteJni.so (sqlite3MallocZero+16)
#02 pc 0x5ca30 libsqliteJni.so (openDatabase+144)
#03 pc 0x4c9b0 libsqliteJni.so (nativeOpen+68)
```

`sqlite3MallocZero` in the pack file is a direct `bl sqlite3Malloc`; at runtime the
call target was `0x0`. The no-pack control (stock disk `libsqliteJni`, encrypted RX)
crashes with `SIGILL (ILL_ILLOPC)` in the encrypted RX. So the pack is necessary, and
the remaining failure is the **protected-lib runtime decrypt/VM state** (the pack's
plaintext is re-processed by the clone's identity-dependent path), not a SQLite bug.
`JNI_OnLoad` itself is a normal `register_methods` function and does not call
`ExecuteProgram`; the `ExecuteProgram` import has no callers in the pack.

## 4. C/D — stubbing the feature VM is not viable

`installPairIpVmRunnerStub` (all `VMRunner.invoke` → null) removed the `+0x5d73c`
crash but produced:

```text
Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0
  in tid ... (DefaultDispatch)
SuperNotCalledException: Activity
  {com.grindrapp.android.plus/com.grindrapp.android.HomeActivityOriginal}
  did not call through to super.onCreate()
```

Direct `VMRunner.invoke` callers found in the DEX:

- `com.android.billingclient.api.ProxyBillingActivity` → `zbUxBdjcyMktyoql`
- `defpackage.fu1` (`BroadcastReceiver.onReceive`) → `NSmjxEUfUD2txcTz`

Stubbing `VMRunner.<clinit>` too (`DEX integrity stubs=5`, no
`System.loadLibrary("pairipcore")`) did not change the `fault addr 0x0` +
`SuperNotCalledException` outcome. **The feature VM is required for the activity
lifecycle**; a strip cannot boot 197500.

## 5. Status parser / EOF loop (next path)

The status hook snapshot is complete: `gpp_stock_status.h` is **1,162 bytes / 57
lines**, ending at `nonvoluntary_ctxt_switches` (the 1,219-byte `stock-status.txt` is
CRLF). The hook read log is:

```text
read status fd=68 ret=1024 start=0
read status fd=68 ret=138  start=1024
read status fd=68 ret=0    start=1162   (repeats)
```

The VM reads the whole snapshot and then loops at EOF. This is not a missing status
field; it is the readline-null/EOF handling. The `+0x2D774` `strlen(NULL)` patch turns
the null line into an empty string, so the parser keeps reading. The next experiment is
to trace the status-loop pc (device probe at `+0x16C1C` + program-buffer diff), find the
parser's expected terminator/EOF branch, and patch the **parser/readline** instead of
`strlen`. The lab patched lib is
`tmp-grid-lab/pairip-197500/libs/libpairipcore-branch-strlen.so` (631,296 B).

## 6. Artifacts

```text
tmp-grid-lab/pairip-197500/
  pairip-seeds-197500.json              # 95 classes / 2,145 fields (stock dump)
  clone-197500-pairipfix/               # A: pairipfix, no DEX stubs
  clone-197500-seeded/                  # B: strip + seeds, first run
  clone-197500-seeded2/                 # B: strip + seeds + IMG.LY bypass
  clone-197500-seeded3/                 # C: + VMRunner.invoke stub
  clone-197500-seeded4/                 # D: + VMRunner.<clinit> stub
  clone-197500-nopack-strip/            # stock disk libsqliteJni control (SIGILL)
  seeded2-tombstone.txt                 # +0x5d73c feature-VM crash
  tombstone_00-2026-11-26.txt           # pairipfix +0x8b124
  tombstone_04-2026-11-26.txt           # pack libsqliteJni / sqlite3MallocZero
  pairip_bags_197500.json               # 95 holder classes (static scan)
```

Lab-only code added/changed (uncommitted):

- `app/src/module/java/dev/fatter/gpp/lab/PairIpFixHooks.kt` (new, four groups)
- `app/src/module/java/dev/fatter/gpp/lab/PairIpSeedDump.kt` (new, stock dump)
- `app/src/module/java/dev/fatter/gpp/lab/PairIpStringSeed.kt` (asset parameter)
- `app/src/module/java/dev/fatter/gpp/GppXposedModule.kt` (lab flags)
- `app/src/morphe-b/java/dev/fatter/gpp/morphe/b/PairIpStaticDecrypt.kt`
  (`VMRunner.<clinit>` lab target)
- `app/src/morpheDebug/kotlin/dev/fatter/gpp/manager/lab/LabCloneActivity.kt`
  (`--es pack` staging)
- `app/build.gradle.kts` (lab flags)
- `app/src/main/assets/pairip-seeds-197500.json` (new, 220,684 B)

## 7. Next steps

1. **Native VM status parser/EOF (root fix):** run the clone with
   `libpairipcore-branch-strlen.so` + `libsqliteJni` and the seccomp status hook
   (`-Pgpp.pairipLabFdShift=true`), no StartupLauncher stub. Trace the status-loop pc
   and the parser's expected terminator; patch the parser/readline EOF branch. If the
   startup program completes, the VM/decrypt state is initialized and the feature VM
   (and `libsqliteJni`) should stop crashing.
2. **Alternative: protected-lib decrypt patch.** The pack loads `libsqliteJni` but the
   runtime re-processes the plaintext (the pack's `bl sqlite3Malloc` became a null
   call; the no-pack stock lib SIGILLs). Identify the `libpairipcore`/loader decrypt
   path for `libsqliteJni` and either make it use the stock keystream or no-op it so
   the pack's plaintext is used as-is. Then retest `sqlite3_open_v2`.
3. If the app boots, verify Home/login, `JNI_OnLoad`, and the double-decrypt question.
4. Do not productize the Java hooks or the strip; keep them as negative evidence.
5. Stop all gmsaas instances; no commit until the E2E verdict.

## 8. De-virtualization + hidden `libsqliteJni` `DT_INIT` (2026-11-26, later)

The pre-PairIP 179451 base (`/data/local/tmp/base.apk`, 63,120,568 B, versionCode
179451 / 26.16.1, no `com/pairip`, no `libpairipcore`, 77 string-bag-like holders vs
95 in 197500) gives the original lifecycle bodies:

| Class | 179451 | 197500 |
|---|---|---|
| `HomeActivity.onCreate(Bundle)` | full body: `setTheme`, `SplashScreen`, `super.onCreate(bundle)`, right-now, deep links, … | one line: `VMRunner.invoke("JaQTnTqAo3vr78bv", new Object[]{this, bundle})` |
| `ProxyBillingActivity` | 28 KB, full billing lifecycle, `super.onCreate(bundle)` | 14 KB, `onCreate` = `VMRunner.invoke("zbUxBdjcyMktyoql", …)` |

`PairIpStaticDecrypt.deVirtualizeLifecycle` (lab flag `gpp.pairipLabDeVirtualize`)
replaces the two `onCreate` bridges with `super.onCreate(bundle)` only. The Manager log
says `onCreate super de-virtualized=2`, and the signed base decompiles to
`super.onCreate(bundle)`.

Result on **both** devices (A2 Lite `17a3c47f0305`, Mi Note 2 `158892a4`, LOS22):

```text
GppPairIpSeed: done pkg=com.grindrapp.android.plus classes=95 fields=2145
GppImgLyBypass: IMGLYAutoInit.onCreate stubbed
GppVmRunnerStub: VMRunner.invoke stubbed
FirebaseInitProvider: FirebaseApp initialization successful
nativeloader: Load .../lib/arm64/libsqliteJni.so ... ok
Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0
  in tid ... (DefaultDispatch)
#01 pc 0x536c0 libsqliteJni.so (sqlite3MallocZero+16)
#02 pc 0x5ca30 libsqliteJni.so (openDatabase+144)
#03 pc 0x4c9b0 libsqliteJni.so (nativeOpen+68)
```

`SuperNotCalledException` is gone. The remaining blocker is identical on both devices,
so it is not device-specific.

### The hidden `DT_INIT` segment

`libsqliteJni` has a hidden RX `PT_LOAD` at **vaddr `0x11c000`** (file offset
`0x140000`, 4 KB) that is not covered by any section. `DT_INIT = 0x11c000`. The hidden
stub is a trampoline:

```text
bti c; mov x6,#0; mov x7,#0x40; mov x2,#1; mov x3,#0;
adrp x0/x1/x2; ldr x17,[x16,x6]; add x1,x1,x3;
stp x1,x30,[sp,#-0x10]!; add x0,x0,x7; add x1,sp,#0;
blr x17; ldp x16,x30,[sp],#0x10; ret
```

It calls a function pointer (`x17`, almost certainly `libpairipcore`'s
`ExecuteProgram` — the `libsqliteJni` `ExecuteProgram` import has no `.text` callers)
with the block args. `openDatabase` calls `sqlite3_initialize@plt` (`0x5c9cc`), which
returns 0 but leaves the allocator null; `sqlite3MallocZero`'s `bl sqlite3Malloc`
(`0x536c0`) becomes a null call at runtime. The functions inside the encrypted block
`0x48778..0x54f28` (`sqlite3_initialize`, `sqlite3Malloc`, `sqlite3MallocZero`) are the
corrupted ones; `openDatabase` (`0x5c9a0`) is outside the block and runs.

`DT_INIT=0` + hidden-stub `ret` test (`tmp-grid-lab/pairip-197500/libsqliteJni-noinit.so`):
the decrypt is skipped, but the hidden GOT/addend patching is skipped too, so the crash
moves to `SIGSEGV code 2 (SEGV_ACCERR)`, `pc=0x4000`, `fault addr 0x7b5f60f000` — an
unrelocated addend. The `DT_INIT` call is required for **both** the decrypt and the
hidden GOT patch.

### Next

1. Run the startup VM to completion (status parser/EOF) so the `DT_INIT`
   `ExecuteProgram` sees the stock identity/keystream; or
2. Decode the `DT_INIT` `ExecuteProgram` program/args and patch only the decrypt while
   keeping the GOT patch; or
3. Pre-apply the hidden GOT relocations and skip only the decrypt.

The 195444 `re/jvm.py` emulator is the tool for (2); the A2 Lite/Mi Note 2 clones are
the test targets. A2 Lite lib restored to the validated pack (`6ea3e52a…`); Mi Note 2
still has the original pack. The 195444 clone backup is at
`tmp-grid-lab/a2lite-195444-clone-backup/`.

## 9. Pre-PairIP `libsqliteJni` breakthrough (2026-11-26, final)

The 179451 **stock arm64 split** is in the lab backup:
`tmp-grid-lab/pairip-phase2/backup-a2/stock-179451/split_config.arm64_v8a.apk`.
Its `libsqliteJni.so` is the pre-PairIP lib:

| Property | 179451 pre-PairIP | 197500 PairIP |
|---|---|---|
| Size | 1,310,776 B | 1,345,696 B |
| SHA-256 | `d99e4456…` | `6ea3e52a…` (RX pack) |
| `DT_INIT` | **absent** | `0x11c000` hidden trampoline |
| Hidden RX PT_LOAD | **absent** | `0x11c000` (4 KB, no section) |
| `ExecuteProgram` import | **absent** | present (DT_INIT trampoline) |
| PT_LOADs | 3 (R, RX, RW) | 8 (incl. hidden R E at `0x11c000`) |

Swapping the 179451 lib into the installed 197500 clone on the A2 Lite (`su`, same
`lib/arm64/libsqliteJni.so` path) produced the first clean boot:

```text
GppPairIpSeed: done classes=95 fields=2145
GppImgLyBypass: IMGLYAutoInit.onCreate stubbed
GppVmRunnerStub: VMRunner.invoke stubbed
FirebaseInitProvider: FirebaseApp initialization successful
nativeloader: Load .../lib/arm64/libsqliteJni.so ... ok
GrindMod: Module: Initialization completed in 1149 ms
GPP-Debug: init_ok
```

No `sqlite3MallocZero`, no SIGSEGV, process alive; `HomeActivityOriginal` resumed and
the `HomeActivity` lifecycle runs (`GrindMod: Resuming activity:
com.grindrapp.android.ui.home.HomeActivity`). The A2 Lite was on the keyguard during
the capture; the app is alive behind it. The 179451 lib is JNI-compatible with the
197500 Java side. Confirmed on **gmsaas** (Android 14, `localhost:58594`):
`HomeActivityOriginal` resumed, `GPP-Debug init_ok` in 217 ms, no
`sqlite3MallocZero`/SIGSEGV; the emulator UI was on its keyguard.

**The minimal `super.onCreate` patch leaves the Home UI blank.** The 179451 `onCreate`
body (`setTheme`, `SplashScreen`, right-now, deep-link init) is not transplanted, so the
process and `init_ok` are healthy but the login/Home UI is not drawn. **§10 shows the
full-body transplant is not feasible**; the only remaining path is the feature VM.

**The pack is now the pre-PairIP shim:**

- `pairip-decrypt/197500/libsqliteJni.so` = 179451 pre-PairIP lib (`d99e4456…`,
  1,310,776 B).
- The 197500 RX dump is preserved as `libsqliteJni.rxpack.so` (1,345,696 B) plus
  `libsqliteJni.so.rx.bin` / `.rx.raw`.
- `pack.json` note updated.
- The Morphe B pipeline was rebuilt on the A2 Lite with the shim; the log shows
  `Morphe B PairIP: splice lib/arm64-v8a/libsqliteJni.so (1310776 bytes)`.

**Double-decrypt is resolved by construction:** the pre-PairIP lib has no PairIP shell,
no hidden `DT_INIT`, no `ExecuteProgram` trampoline, so there is nothing to re-decrypt.
The PairIP-encrypted 197500 lib and its `tdX04XeLWFtOfwp1` decryptor are bypassed
entirely.

**Caveat:** the shim is the 26.16.1 SQLite lib in the 26.25.0 app. The JNI surface
matches and the app boots; the SQLite engine version is older. This is the lab/product
trade-off to decide before shipping the pack.

## 10. Same-package control (2026-11-26, final) — the VM input is the APK

The last untested identity input was the **clone package/path**. The experiment is a
single-variable A/B: the same Morphe B build (integrity stubs=3, no StartupLauncher
stub, no string seeds, no VMRunner stub, no de-virtualize, pre-PairIP sqlite shim,
LSPatch embed) installed under the **stock** package `com.grindrapp.android` on the
Mi Note 2 (no stock app installed there), with `installerPackageName=com.android.vending`,
path `/data/app/~~kgls.../com.grindrapp.android-S_BN.../`, cmdline
`com.grindrapp.android`.

Result: **identical crash, register for register**:

```text
Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459
  in tid 9028 (indrapp.android), pid 9028 (indrapp.android)
  x2  e2f2e617cdfb5051  x11 0000000000033cf3  x20 e2f2e617cdfb5051  x29 000000005c72ba67
  #00 pc 000000000008b124  .../lib/arm64/libpairipcore.so
Cmdline: com.grindrapp.android
```

Control on the same device: the **byte-identical Play-signed stock APK** (same package,
same path shape, `-i com.android.vending`) loads `libpairipcore` and `libsqliteJni`,
completes the startup VM (no SIGSEGV), then fails the Play license check and exits
(`LicenseActivity`, `VM exiting with result code 0`). So LOS22/Android 15 is a valid
stock environment.

**Conclusion:** package name, install path, cmdline/comm, installer and fd set are
**not** the VM input. Together with §10–§15 of the VM-selector session (Java identity,
`map_files`, fd-string, install-source, `verifyIntegrity` spoofs all negative), the only
difference between the working stock app and both clones is the **installed APK file
(content and/or signature)**. The VM verifies the APK — that is PairIP's purpose — so a
re-signed, LSPatch-modified APK can never satisfy it. Environment spoofing is closed.

Remaining options:
1. patch the VM check itself (program bytecode or interpreter), per build; or
2. don't modify the APK (rooted Vector/Alloy already does this; a virtual-container host
   would be the rootless analogue).

### The 179451 `onCreate` transplant is not feasible

`HomeActivity` fields/types are fully re-obfuscated between 179451 and 197500:

| 179451 | 197500 |
|---|---|
| `n9a R` | `xc00 R` |
| `xd8 k0` | `wya k0` |
| `xi1 v0` | `ex1 g0` |
| `h80 g0` | `apf f0` |

The body also calls `o9a`, `s66`, `i96`, `nq2`, `kd4`, `f86` … whose 197500 members are
different (the short descriptors still exist in the 197500 DEX but are unrelated
classes). A bytecode transplant needs a full per-version member map of every reference
in a ~400-line `onCreate`; not maintainable and not a product path.

### Lab extras

`LabCloneActivity` now accepts `--es package <pkg>`, `--es app_name <label>` and
`--ez skip_install true` (build + sign into `LSPatchOutput`, install with
`adb install-multiple`). Artifacts: `tmp-grid-lab/pairip-197500/samepkg-out/`,
`samepkg-197500-logcat.txt`. Mi Note 2 restored (stock 197500 uninstalled, `.plus`
clone untouched). No commit.

## 11. Maps sanitizer breakthrough (2026-11-26, final)

### The trigger is Vector's in-memory module dex, not the device

`SECCOMP_RET_USER_NOTIF` needs Linux 5.0+. The physical phones are **4.9.337** (A2 Lite)
and **4.4.302** (Mi Note 2), so the seccomp hook fails with `EINVAL` there. gmsaas is
**6.1.57** and supports it.

The gmsaas recipe `gpp-a14-197500-alloy-final-verified` (Vector **3080**) runs the
**stock Play-signed 197500 APK + the Alloy module** with the PairIP VM completing
(`libpairipcore` mapped from `split_config.arm64_v8a.apk` @ `0x140c000`), `init_ok` in
434 ms, 7 enabled / 7 partial / 14 skipped / 1 disabled / 0 failed. Installing the
A2 Lite's Vector **3112** on the same gmsaas instance and relaunching the same stock APK
reproduces the A2 Lite crash **exactly**: `+0x8b124`, `x2=x20=0xe2f2e617cdfb5051`,
`x11=0x33cf3`. So the trigger is **Vector 3112's in-memory module loading**, not the
kernel or the phone.

| Vector | Module loading | VM |
|---|---|---|
| 3080 | module APK **file-mapped** (`/data/app/.../dev.fatter.gpp.alloy.../base.apk`), `dalvik-DEX data` = 0 | completes |
| 3112 | 21 module dex + framework dex **in memory**: 19 `[anon:dalvik-DEX data]` VMAs, 77.58 MiB, plus LSPlant `/memfd: (deleted)` trampolines and 12 `libart.so` Dobby `r-xp` splits | **crashes `+0x8b124`** |

LSPatch (the rootless clone) also loads the module in memory, which is why the clone
crashes on gmsaas too.

### What the VM reads (LOG mode, gmsaas, kernel 6.1)

```text
open  /proc/self/maps        (3×)
open  /proc/self/status      (3×)
open  /proc/self/map_files/  + readlinkat <range> -> split_config.arm64_v8a.apk
open  /proc/<pid>/comm, /proc/<pid>/cmdline, /proc/self/attr/current, /proc/<pid>/task
open  /proc/<tid>/comm       (every thread)
```

So the maps check is real.

### SANITIZE mode result

`libgpp_pairip_seccomp.so` with the reconstruction filter (drop the huge
`[anon:dalvik-DEX data]` block, `/memfd:` trampolines, `r--s` libart ElfImage; merge
adjacent libart `r-xp` splits) installed at `onModuleLoaded` (≈500 ms before the VM).
The app's own small `dalvik-DEX data` is **kept** (dropping it made warm starts crash).

Supervisor hardening (2026-11-26, after the first run):

- listener duplicated to a **high fd (512)** so a library that closes low fds cannot
  kill the supervisor;
- `NOTIF_SEND` failures are logged and retried with `ENOSYS` on `EINVAL`;
- fork-child notifications (`req.pid` not in this process) are passed through with
  `CONTINUE` instead of dereferencing their pointers;
- the pipe write loops on `EINTR`/partial writes;
- a watchdog logs `sup heartbeat count=… state=… nr=…` (0 = waiting in `NOTIF_RECV`,
  1 = handling, 2 = sending, 3 = exited).

Result: the supervisor **stays alive** (`state=0`, count advancing), and maps + status
are served:

```text
GppSeccomp: filter installed fd=512
GppSeccomp: maps open path=/proc/self/maps ... dropped=14 merged=10 addfd=1
GppSeccomp: status open pid=7788 size=1162 addfd=1
GppSeccomp: sup heartbeat count=200 state=0 nr=56
```

**But the VM still crashes** at `+0x8b124` ~0.2 s after the maps read, with the stock APK
and Vector 3112. The earlier "process stayed alive" reading was the dying process held by
debuggerd (~20 s): the heartbeat of a dying process keeps running. The sanitizer is
therefore **not yet sufficient**: maps and status are sanitized, but the VM reads
`/proc/self/map_files/` via `getdents64`, `/proc/<pid>/task` and per-thread `comm`, none of
which are filtered; the thread count also differs (18 injected vs 41 clean at the same
age). The next inputs to close are the `getdents64` listings (`map_files`, `task`) and the
thread/comm view.

### Next

1. Fix the supervisor hang (`__seccomp_filter` block) and keep the process alive.
2. Sanitize `/proc/self/status` too (return the clean-early snapshot with the real
   Pid/Tgid/NSpid; the legacy hook already has the code).
3. Re-test stock + Vector 3112 with the sanitizer, then the LSPatch clone.
4. The maps sanitizer is gmsaas-only on the current phones (kernel < 5.0); a 4.9-safe
   mechanism (GOT hook) would be needed for the product on those devices.
5. Alloy on 197500 is **green on gmsaas with Vector 3080** (stock APK, module active);
   do not upgrade the lab Alloy stack to 3112 without the sanitizer.

> Follow-up (same day): the `getdents64` closure on `map_files`/`task` and the
> status `Threads` count is implemented and host-tested; see
> [SESSION_2026-11-26_197500_GETDENTS64.md](SESSION_2026-11-26_197500_GETDENTS64.md).
> Device run pending.

Artifacts: `tmp-grid-lab/pairip-197500/maps-capture/` (diff + snapshots),
`gmsaas-maps-log.txt`, `gmsaas-vector3112-log.txt`, `gmsaas-sanitizer-run1.txt`,
`vector3112.tgz`, `vector3080-backup.tgz`, `maps-sanitizer-impl.md`. gmsaas instance
stopped; A2 Lite restored (Vector 3112, normal Alloy module, Grindr denylisted); no
commit.
