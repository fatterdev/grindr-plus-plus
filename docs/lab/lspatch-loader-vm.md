# LSPatch loader + PairIP VM init — Track F (2026-11-11)

- **Branch:** `only-local/lspatch-loader-vm` (worktree `grindr-plus-plus-loader`, base
  `only-local/two-client-triangulation` @ `8614e4c`)
- **Device:** P30 `DUM0220A15002609`, Android 10 / SDK 29, arm64-v8a, rootless + Shizuku 13.6.0
- **Host bundles:** `gplay-187695-sdk29.zip` (26.20.0, SHA-256
  `76add7f4e354a74827613bcde8abf599a50c26eb4d973475343cbe43bb846cbb`) and a lab zip built from
  the Play-signed 194910 base + arm64/xxhdpi/it splits (`stock-194910-p30/`)
- **LSPatch:** integrated `app/libs/lspatch.jar` (v1.2-487, API 102, core `canary-3106`)
- **Status:** **negative on both routes.** The loader variant (no `origin.apk` extraction, no
  `sourceDir` rewrite) is real and verified at runtime, but the PairIP SIGSEGV is unchanged on
  both 187695 and 194910. The VM crash is now localised to the FNV-1 hash/pointer-table machinery;
  a static patch is possible only as a diagnostic, not as a bypass. No clone reached login/Home.

## TL;DR

1. `LSPApplication.createLoadedApkWithContext()` is the only place that extracts
   `assets/lspatch/origin.apk` and rewrites `ApplicationInfo.sourceDir` / `publicSourceDir`.
   A two-edit smali patch (A2) keeps `sourceDir` on the wrapper APK and skips the extraction.
2. A2 was built into the Manager, used to patch 187695 and 194910, and verified at runtime:
   `LAB-A2 sourceDir: /data/app/com.grindrapp.android.plus-.../base.apk`, no
   `LSPatch: Extract original apk`, `hooked app initialized` present.
3. The clone still crashes exactly as before:
   - 187695: `SIGSEGV` at `libpairipcore.so+0x315e4`, fault `0x7cf7a00000` / `0x7d58a00000`
   - 194910: `SIGSEGV` at `libpairipcore.so+0x470f4`, fault `0x5f5e3333841dda`
   → the `sourceDir`/extraction hypothesis is **rejected** for both builds.
4. `executeVM` is `libpairipcore.so+0x6947c` on 187695 and `+0x6bda4` on 194910 (JNI
   `RegisterNatives`, method `([B[Ljava/lang/Object;)Ljava/lang/Object;`). It copies the Java
   `byte[]` into a heap buffer (`GetArrayLength` → `malloc` → `memset` → `GetByteArrayRegion`)
   and runs the VM interpreter.
5. 187695 crashes inside the FNV-1 hash helper `sub_315b0` (`ldrsb x14, [x10, x11]` at
   `0x315e4`), called from the opcode dispatcher at `0x35320`. The descriptor at `sp+0x18`
   carries a bogus length `0xffe64ff6`, so the hash loop walks off the mapping. The VM asset
   (`assets/Bspq9Se9hZlMJOzd`, 457 012 B) is **byte-identical** to stock; the corruption is in
   the runtime VM state, not in the asset bytes.
6. 194910 crashes in the interpreter hash-table lookup at `0x470f4`: `x29` is an 8-byte value
   read from the VM asset (`x29=0xcd5f5e3333841dd2` is present at asset offset `0x598b0`) and is
   used as a pointer. The fault is `x29+8` with the top byte stripped (`0x5f5e3333841dda`).
7. The remaining environmental delta is **not** `sourceDir`, installer package, runtime
   permissions, or the APK signature spoof tested in phase 2. Package-name control and the
   native signature/APK-hash path remain the main untested variables.

## 1. LSPatch loader analysis

### 1.1 Where extraction and `sourceDir` rewrite happen

`app/libs/lspatch.jar` contains `assets/lspatch/loader.dex` (3 646 112 B, SHA-256
`16f544f449bb75e3147886314a5c3f66b0ef7da53e1e07715efbcbd77bbb70ac`). The relevant class is
`org.lsposed.lspatch.loader.LSPApplication`, method:

```text
private static createLoadedApkWithContext()Landroid/content/Context;
```

Sequence (smali line numbers from baksmali 2.5.2):

| Step | Smali | What it does |
|---|---|---|
| 1 | `const-string v0, "assets/lspatch/origin.apk"` | asset name |
| 2 | `const-string v8, "cache/lspatch/origin/"` | extraction directory |
| 3 | `new-instance v7, Ljava/util/zip/ZipFile;` + `iget-object v8, v10, ApplicationInfo->sourceDir` | opens the installed wrapper |
| 4 | `getEntry("assets/lspatch/origin.apk")` + `getCrc()` | names the cache file `<crc>.apk` |
| 5 | `iput-object v7, v10, ApplicationInfo->sourceDir` (line 324) | **rewrites `sourceDir`** |
| 6 | `iput-object v7, v10, ApplicationInfo->publicSourceDir` (line 331) | **rewrites `publicSourceDir`** |
| 7 | `if-nez v7, :cond_11a` (line 367) → `Log.i("LSPatch", "Extract original apk")`, `Files.createDirectories`, `getResourceAsStream`, `Files.copy` | **extracts `origin.apk`** |
| 8 | `getPackageInfoNoCheck(applicationInfo, compatInfo)` (line 460) | builds the app `LoadedApk` from the rewritten path |
| 9 | `setObjectField(mBoundApplication, "info", appLoadedApk)` (line 467) | installs the app `LoadedApk` |
| 10 | `realizeLoadedApk()` / `switchAllClassLoader()` | later bootstrap |

This is the same code path in classic embed and `--injectdex`; `--injectdex` only changes what
the wrapper's `classes*.dex` entries are, not steps 1–8. Track D already observed this.

### 1.2 Patch A2 / A2L

Two edits to `LSPApplication.smali`:

1. Replace the two `iput-object` assignments (lines 304–305) with `nop`, so
   `ApplicationInfo.sourceDir` / `publicSourceDir` keep the installed wrapper path.
2. Replace the extraction branch `if-nez v7, :cond_11a` with `goto :cond_11a`, so the
   `cache/lspatch/origin/<crc>.apk` file is never created.

A2L adds one log line after `setObjectField`:

```smali
iget-object v1, v10, Landroid/content/pm/ApplicationInfo;->sourceDir:Ljava/lang/String;
const-string v0, "LAB-A2 sourceDir"
invoke-static {v0, v1}, Landroid/util/Log;->i(Ljava/lang/String;Ljava/lang/String;)I
```

The patched loader DEX is assembled with smali 2.5.2 and inserted back into a **copy** of
`app/libs/lspatch.jar`:

| Artifact | Size | SHA-256 |
|---|---:|---|
| original `loader.dex` | 3 646 112 | `16f544f449bb75e3147886314a5c3f66b0ef7da53e1e07715efbcbd77bbb70ac` |
| A2 `loader-a2.dex` | 3 693 104 | `d5c97a445b3501fe17a4d542db08ce16515ccf5c30fd6793db0e39c63bac3a71` |
| A2L `loader-a2l.dex` | 3 693 140 | `1d642e212e22bc77f82d944f5858beb5584a13195087182499d9ce566a24d614` |

`scripts/pairip_lspatch_loader_patch.py` reproduces both variants (it expects baksmali/smali
2.5.2 jars under `--tools-dir`; the jars are not committed). The script applies the same smali
edits; the resulting DEX is functionally identical, but its SHA-256 can differ from the manual
build because smali class ordering follows filesystem traversal order. The patched jar is
lab-only: `app/libs/lspatch.jar` is temporarily replaced for the build and restored afterwards
(original SHA-256 `378E27327661E8EE1E8E7C9441D472B10B138E54BDD4D787EC3FA26A4483F1DC`).

The Manager debug APK used for the tests was built with:

```text
.\gradlew.bat :app:assembleMorpheDebug :app:assembleEmbedDebug
BUILD SUCCESSFUL
```

`assets/lspatch/loader.dex` inside the resulting Manager APK had the A2/A2L hash, and the
LSPatch output clone contained the same patched loader.

### 1.3 Runtime proof

For 187695 (A2L, `injectDex=true`):

```text
I/LSPatch: Use manager: false
I/LSPatch: Signature bypass level: 1
I/LAB-A2 sourceDir: /data/app/com.grindrapp.android.plus-.../base.apk
I/LSPatch: hooked app initialized: android.app.LoadedApk@11e67d4
```

No `LSPatch: Extract original apk` line appears. The same proof was obtained on 194910
(`LAB-A2 sourceDir: /data/app/com.grindrapp.android.plus-.../base.apk`).

### 1.4 Result

The PairIP crash is **identical** with and without the loader patch:

| Build | Mode | PC | Fault |
|---|---|---:|---:|
| 187695 | classic embed (Track D) | `0x315e4` | `0x7cf7a00000` / `0x7d58a00000` |
| 187695 | A2/A2L (this track) | `0x315e4` | `0x7cf7a00000` / `0x7d58a00000` |
| 194910 | classic embed (phase 2) | `0x470f4` | `0x005f5e3333841dda` |
| 194910 | A2L (this track) | `0x470f4` | `0x5f5e3333841dda` |

The `sourceDir` / extraction hypothesis is therefore **rejected**. The VM does not depend on
`sourceDir` pointing at the extracted original APK; it also does not depend on the
`cache/lspatch/origin` file existing.

## 2. PairIP VM init analysis

### 2.1 `executeVM` entry points

`libpairipcore.so` registers its native method through `JNI_OnLoad` → `RegisterNatives`
(JNIEnv table offset `0x6b8`). The registered method table has one entry:

```text
name:      executeVM
signature: ([B[Ljava/lang/Object;)Ljava/lang/Object;
```

| Build | `JNI_OnLoad` | `RegisterNatives` call | `executeVM` |
|---|---:|---:|---:|
| 187695 | `0x896a8` | `0x8ac20` | **`0x6947c`** |
| 194910 | `0x8bc3c` | `0x8d1a4` | **`0x6bda4`** |

Both `executeVM` prologues have the same shape:

1. `GetArrayLength(vmCode)` (JNIEnv `+0x558`)
2. `malloc(len)` + `memset(0)`
3. `GetByteArrayRegion(vmCode, 0, len, buffer)` (JNIEnv `+0x640`)
4. VM dispatcher on the heap copy

So the VM always works on a private copy of the Java `byte[]`, not on the mapped APK or on the
`assets/` file directly.

### 2.2 187695: FNV-1 hash helper `sub_315b0`

Crash:

```text
signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x7cf7a00000
#00 pc 0x315e4  split_config.arm64_v8a.apk!libpairipcore.so (map offset 0x140d000)
x0  = 0x7cf780ddc0   x1  = 0x7fefda0068   x8  = 0x4f9be842721c050c
x9  = 0xffe64ff6    x10 = 0x7cf78654f6   x11 = 0x19ab0a
x13 = 0x100000001b3  x29 = 0x5b3f2180    lr  = 0x7cf7ac4324
```

Disassembly at the crash site:

```text
315b0: mov  x8, #0x2325
315b4: ldrsh w9, [x1, #0x14]      ; hash length
315b8: movk x8, #0x8422, lsl #16
315bc: movk x8, #0x9ce4, lsl #32
315c0: movk x8, #0xcbf2, lsl #48  ; FNV-1 offset basis 0xcbf29ce484222325
315c4: cbz  w9, 0x315fc
315c8: ldr  w10, [x1, #0x10]      ; offset
315cc: mov  x13, #0x1b3
315d8: movk x13, #0x100, lsl #32  ; FNV prime 0x100000001b3
315dc: add  x10, x0, x10          ; base + offset
315e0: mul  x8, x8, x13
315e4: ldrsb x14, [x10, x11]      ; <- fault
315e8: sxtw x11, w12
315ec: subs w9, w9, #1
315f4: eor  x8, x8, x14
315f8: b.ne 0x315e0
315fc: ldr  w9, [x1]
31600: ldr  x10, [x1, #0x8]
31604: ldrsw x9, [x0, x9]
31608: eor  x8, x8, x9
31610: cmp  x8, x10
31614: csel x8, #0x18, #0x1c, eq
3161c: ldr  w0, [x1, x8]
31620: ret
```

The helper hashes `length` bytes at `base + offset` and compares the result with the expected
hash at `[x1+0x8]`. It returns `[x1+0x18]` on match or `[x1+0x1c]` on mismatch. At the fault the
loop counter `x9` is `0xffe64ff6` (a negative 32-bit value) and `x11` has already advanced
`0x19ab0a` bytes, so the descriptor's length is corrupt and the loop reads past the end of the
mapping, faulting exactly at the next page boundary (`0x7cf7a00000`).

Caller: the return address `0x7cf7ac4324` is `libpairipcore.so+0x35324`, i.e. the instruction
after `bl 0x315b0` at `0x35320`. The call site is inside the opcode dispatcher (a large function
without FDE, starting at or before `0x33ab4`). The descriptor at `sp+0x18` is assembled there
from fields read out of the VM bytecode (`x3 = [x1]`), e.g.:

```text
33bdc: stp  w8, w11, [sp, #0x18]
33bf0: ldr  x8, [x3, w11, uxtw]
33bfc: str  x8, [sp, #0x20]       ; expected hash
33c10: ldr  x8, [x3, w9, uxtw]
33c1c: str  x8, [sp, #0x28]       ; packed offset/length
33c00: ldrh w8, [x3, w9, uxtw]
33c0c: str  w8, [sp, #0x30]
```

The `x0` base of the hash is `[x20]`, a runtime pointer, not the asset itself. The asset
`assets/Bspq9Se9hZlMJOzd` (the first VM program, invoked by `StartupLauncher.launch()`) is
**byte-identical** in stock and clone:

```text
stock 457012  sha256 bb2f5a42b19ef89ab20b3cbf8778731435c848734122bc5202a129eaa2e54e1b
clone 457012  sha256 bb2f5a42b19ef89ab20b3cbf8778731435c848734122bc5202a129eaa2e54e1b
```

So the bogus `0xffe64ff6` is produced by the runtime VM state / decode path, not by a modified
asset. The VM uses a key stored inside the bytecode (`pairip find-key` locates it at `0x195b4`
for this asset) and FNV-1 opcode verification; the state corruption is upstream of the hash
helper.

### 2.3 194910: interpreter hash-table lookup at `0x470f4`

Crash:

```text
signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x5f5e3333841dda
#00 pc 0x470f4  split_config.arm64_v8a.apk!libpairipcore.so (map offset 0x140d000)
x8  = 0x7cf7c0d140   x9  = 0x620b6 (= 401590, asset size)
x13 = 0x2541         x29 = 0xcd5f5e3333841dd2
```

Disassembly:

```text
470d0: ldr  x29, [x8, w13, uxtw]   ; table lookup in the VM asset buffer
470e0: cbz  x29, 0x512d4
470f4: ldr  x21, [x29, #0x8]       ; <- fault: x29 is garbage
```

The fault address is `x29+8` with the top byte stripped (`0xcd5f...` → `0x005f5e...`). The
8-byte little-endian value `d2 1d 84 33 33 5e 5f cd` is present in the stock asset
`assets/8aIgK4uyDE1ZHC20` at offset `0x598b0`; `scripts/pairip_vm_crash_report.py --asset`
reproduces this hit. In stock that word is relocated/decrypted into a valid pointer before the
lookup; in the clone it is still the raw asset word. This is the phase-2 signature, now
confirmed with the A2 loader as well.

### 2.4 Patch points (proposed, not a bypass)

A static patch is technically possible, but none of the options is a clean bypass:

1. **Diagnostic instrumentation (recommended first).** In `sub_315b0` (187695) log
   `x0`, `[x1+0x10]`, `[x1+0x14]`, `[x1+0x8]` before the loop; in 194910 log `x8`, `w13`,
   `x29` at `0x470d0`. This would identify which VM program/opcode produces the bogus
   descriptor. It requires modifying a lab copy of `libpairipcore.so`; Frida on the clone is
   out of scope.
2. **Bounds guard.** After `ldrsh w9, [x1, #0x14]` at `0x315b4`, reject `w9 <= 0` or
   `w9 > 0x1000` and return the mismatch slot (`ldr w0, [x1, #0x1c]; ret`). This converts the
   SIGSEGV into the VM's own hash-failure path. It is a diagnostic, not a bypass; the fail path
   may be an intentional integrity failure.
3. **Root cause.** The descriptor length is decoded from the VM state; the next useful step is
   to compare the VM state at `0x315e4` between stock and clone. A stock memory dump is not
   available rootless on the P30 (shell cannot read `/proc/<pid>/mem`), so this needs a rooted
   lab device (A2 Lite, Track E) or a debuggable lab build.
4. **Package-name control.** The clone still runs as `com.grindrapp.android.plus`. The phase-2
   §6.2 test (install as `com.grindrapp.android` in a secondary user, without touching the
   logged-in stock in user 0) remains the cleanest untested environmental variable.
5. **Native signature / APK hash.** Phase-2 E3 spoofed the *Java* signature via LSPatch
   `originalSignature`; it did not change the wrapper APK's signing block. A native
   `open()`/hash of the installed wrapper would still see the lab signature. This remains a
   candidate, but testing it requires either a Play-signed wrapper (not possible) or a
   diagnostic patch.

### 2.5 What is identical between stock and clone

For 187695:

| Item | Stock | Clone (A2L) |
|---|---|---|
| `libpairipcore.so` | 608 896 B, SHA-256 `6469985068437637e3ec2de74d937b1e65f149c5d1d3e3af27c8eb803c59365d` | identical |
| `assets/Bspq9Se9hZlMJOzd` | 457 012 B, SHA-256 `bb2f5a42...e54e1b` | identical |
| all other large VM assets | — | identical (checked 12) |
| `classes*.dex` | 11 DEX | 11 identical + `classes12.dex` metaloader; `classes2.dex` +704 B (Morphe B `LicenseClient`/`SignatureCheck` only) |
| `extractNativeLibs` | `false` | `false` |

The VM therefore receives the same bytecode and the same native library. The divergence is in
the runtime state (heap/class-loader/JNI environment), not in the packaged payload.

## 3. P30 test matrix

Final clone installs were done with `adb install-multiple`; the Manager's `SessionInstaller`
opened the interactive confirmation and was not used. The Manager itself was installed with
`adb install -r`. The clone was uninstalled before the 194910 run.

| # | Build | Loader | `injectDex` | Installer | PC | Fault | Result |
|---|---|---|---:|---|---:|---:|---|
| 1 | 187695 | A2 | true | adb | `0x315e4` | `0x7cf7a00000` | SIGSEGV |
| 2 | 187695 | A2 | true | adb | `0x315e4` | `0x7d58a00000` | SIGSEGV |
| 3 | 187695 | A2L | true | adb | `0x315e4` | `0x7cf7a00000` | SIGSEGV; `LAB-A2 sourceDir` wrapper |
| 4 | 187695 | A2L | true | `com.android.vending` | `0x315e4` | `0x7d58a00000` | SIGSEGV |
| 5 | 187695 | A2L | true | adb + runtime permissions granted | `0x315e4` | `0x7d58a00000` | SIGSEGV |
| 6 | 194910 | A2L | true | adb | `0x470f4` | `0x5f5e3333841dda` | SIGSEGV; `LAB-A2 sourceDir` wrapper |
| 7 | 194910 | A2L | true | adb | `0x470f4` | `0x5f5e3333841dda` | SIGSEGV (repeat) |

Run 6/7 are the first valid 194910 runs after install; an earlier launch was killed by
`PackageManager: installPackageLI` (signal 9) while the package update was still finalising and
is **not** a PairIP result. The 187695 runs are reproducible across A2/A2L and across
installer/permission changes.

No run reached login/Home. No bypass is claimed.

## 4. Comparison with phase 2 / Track D

- **Phase 2 (194910, classic embed):** `0x470f4`, fault `0x005f5e3333841dda`. A2L: same PC and
  same fault (top byte stripped). → `sourceDir` rewrite and `origin.apk` extraction are not the
  trigger on 194910.
- **Track D (187695, `--injectdex` classic embed):** `0x315e4`, faults `0x7cf7a00000` /
  `0x7d58a00000`. A2/A2L: identical. → the extracted-origin vs wrapper `sourceDir` is not the
  trigger on 187695 either.
- **New in this track:** the loader no longer extracts `origin.apk` at all (A2), so the test is
  stronger than Track D's in-place DEX variant. The crash persists, which rules out the entire
  `cache/lspatch/origin` path.
- **New VM detail:** the 187695 crash is not the same instruction as 194910. It is the FNV-1
  hash helper `sub_315b0` with a bogus length, while 194910 is a hash-table pointer lookup.
  Both are in the VM's integrity/verification machinery, but the build-specific layout differs.

## 5. Next steps

1. **Package-name control** on a secondary Android user (`pm create-user`, install the clone
   with manifest package `com.grindrapp.android` in that user, launch with `am start --user`).
   This avoids touching the logged-in stock in user 0. If the crash disappears, the VM derives
   state from the package name; if not, the rename is exonerated.
2. **Native signature/APK hash**: instrument `executeVM` or the VM init to see whether the
   wrapper's signing block / APK bytes are read. This needs a lab-only diagnostic patch; do not
   ship a cracked `libpairipcore`.
3. **Stock VM-state dump** on a rooted lab device (A2 Lite, Track E) at the first `executeVM`
   call, to compare the descriptor at `0x315e4`/`0x35320` with the clone. The P30 is rootless;
   shell cannot read app memory.
4. **Do not** retry the Alloy runtime matrix, Frida on the clone, or a server-enforced bypass.
5. If package-name control is negative, the remaining root cause is likely in the native VM's
   JNI/class-loader interaction, not in the APK layout; a static patch would then be a
   diagnostic dead end for product use.

## 6. Lab artifacts (git-ignored, local only)

| Path | Content |
|---|---|
| `tmp-grid-lab/lspatch-loader-lab/lspatch-original.jar` | original `app/libs/lspatch.jar` (restored) |
| `tmp-grid-lab/lspatch-loader-lab/lspatch-lab-a2.jar`, `lspatch-lab-a2l.jar` | lab jars with patched loader |
| `tmp-grid-lab/lspatch-loader-lab/loader-a2.dex`, `loader-a2l.dex` | patched loader DEX |
| `tmp-grid-lab/lspatch-loader-lab/p30-a2/`, `p30-a2l/`, `p30-a2l-194910/` | pulled clone APKs, logcat, dropbox |
| `tmp-grid-lab/lspatch-loader-lab/pairip/` | extracted assets, `libpairipcore` copies, disassembly |
| `tmp-grid-lab/lspatch-loader-lab/gplay-194910-sdk29.zip` | lab bundle built from the Play-signed 194910 stock APKs |

## 7. P30 restore

- Clone `com.grindrapp.android.plus` uninstalled.
- Lab files removed from `/sdcard/Android/data/dev.fatter.gpp.morphe/files/` (`lab-gplay/`,
  `LSPatchOutput/`, `splitApks/`).
- Manager restored to `5.0.0-dev-a687006` (versionCode 16, same debug signature).
- Stock `com.grindrapp.android` **not touched**: `194910 / 26.23.0`,
  `lastUpdateTime=2026-11-10 08:23:04` unchanged; no logout/login; shared account not used.

## 8. Build/test

- `:app:assembleMorpheDebug :app:assembleEmbedDebug` with the A2 lab jar: **BUILD SUCCESSFUL**
- `:app:assembleMorpheDebug` with the A2L lab jar: **BUILD SUCCESSFUL**
- `app/libs/lspatch.jar` restored to the original SHA-256 before commit; `git status` clean.
- No product code was changed; the loader patch is lab-only and lives in this document +
  `scripts/pairip_lspatch_loader_patch.py`.
