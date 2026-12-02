# Session — 197500 PairIP: runtime in-memory VM program patch (design)

- **Date:** 2026-11-27
- **Goal:** define where the module can intercept the 197500 startup VM program
  buffer (`assets/t0egBZtxar30wj6o`, 452,278 B) and apply a configurable,
  fail-safe patch **in memory**, leaving the `.text` and the on-disk asset
  untouched. The exact patch offset is supplied later by the offline harness.
- **Verdict:** hook `com.pairip.VmDecryptor.decrypt([BIZ)[B` **AFTER** (primary)
  and `com.pairip.VMRunner.executeVM([B[Ljava/lang/Object;)Ljava/lang/Object;`
  **BEFORE** (secondary) in the module, mutate the returned `byte[]` in place.
  That array is the exact `jbyteArray` the native `executeVM` copies at
  `libpairipcore+0x698FC` (`GetByteArrayRegion`), before the interpreter starts.
  A seccomp `pread64` patch is a gmsaas-only fallback; a Dobby hook inside
  `executeVM` is a lab oracle only; a static `.text` patch is excluded (hashed).
- **Scope:** lab-only design. No source changes, no commit. The runtime patch
  is a candidate mechanism, not a product decision; PairIP circumvention stays
  lab-only until the user decides otherwise.

---

## 1. TL;DR

| Question | Answer |
|---|---|
| Where is the program read? | Java `ZipFile` in `VMRunner.readByteCode`, one `pread64` of 452,278 B at asset offset 12,429,448 (stock trace). |
| Is the `byte[]` mutable at `executeVM`? | Yes. `VmDecryptor.decrypt` is a no-op returning the same array; `executeVM` receives it and copies it with `GetArrayLength` + `GetByteArrayRegion` into a native heap buffer. |
| Can `VMRunner.invoke` / `StartupLauncher.launch` patch it? | No. `invoke` BEFORE has only the program **name**; AFTER is too late (VM already ran). `launch` is earlier still. |
| Correct Java point | `VmDecryptor.decrypt` AFTER (pure Java, guaranteed hook) and/or `VMRunner.executeVM` BEFORE (native method; framework-dependent). |
| Correct native point | Only inside `executeVM` (after `+0x698FC`), which means patching the hashed library's `.text` in memory. The `ExecuteProgram`/`0x16C00`/`0x69E30` sites are **not** on the startup path. |
| Best native **file-invisible** point | seccomp `pread64` supervisor, before `process_vm_writev` — kernel ≥ 5.0 only (gmsaas 6.1; phones are 4.9.337/4.4.302). |
| Main risk | The patch offset is a **functional** program byte. The two inert-byte oracle points exclude a whole-file hash, but not a hash over the code region; and the stock path may read the patched byte. Device A/B on Vector 3080 is a release gate. |

Recommended order of work:

1. Harness returns `(offset, original bytes, replacement bytes)` plus
   `first-read-pc` / `first-write-pc` for that offset.
2. Apply the patch at load time via the Java hook on a clone (Morphe A) — the
   clone is the path that always takes the tamper branch.
3. A/B the same pack on stock + Vector 3080 (VM already passes) to prove the
   patch is inert on the stock path.
4. Only then consider the seccomp variant (gmsaas) or the static asset patch
   (Morphe B, no module).

---

## 2. The 197500 startup chain (evidence)

### 2.1 Java call chain

The PairIP classes are **not** in the feature mapping pack
(`mapping-packs/197500.json` maps app symbols only; `grep` finds no
`VMRunner`/`StartupLauncher`/`VmDecryptor`). They are literal, unobfuscated
PairIP names from `classes2.dex`; the 197500 `versionCode` is also a literal in
`VMRunner`.

| Step | Class / method | Evidence |
|---|---|---|
| 1 | `androidx.core.app.CoreComponentFactory.<clinit>` → `StartupLauncher.launch()` | `tmp-grid-lab/pairip-197500/stockstub/verify/androidx/core/app/CoreComponentFactory.smali:7-13` |
| 1b | `wgf.<clinit>` → `StartupLauncher.launch()` (fallback trigger; `wgf` is `RealApplication`'s base) | `.../stockstub/verify/wgf.smali:32-35`; `jadx-realapp/.../RealApplication.java:33` (`extends wgf`) |
| 2 | `com.pairip.StartupLauncher.launch()` — `synchronized`, `launchCalled` guard, `startupProgramName = "t0egBZtxar30wj6o"` | `jadx-startup/sources/com/pairip/StartupLauncher.java:6-14` |
| 3 | `com.pairip.VMRunner.invoke(String, Object[])` | `jadx-vmrunner/sources/com/pairip/VMRunner.java:47-65` |
| 4 | `VMRunner.getVmByteCode(name)` → `readByteCode(name)` | `VMRunner.java:84-86` |
| 5 | `readByteCode`: `ZipFile(openBaseApk())`, `getEntry("assets/" + name)`, `new byte[(int) entry.getSize()]`, `readFullByteArrayFromStream` | `VMRunner.java:88-131`, `175-190` |
| 6 | `new VmDecryptor().decrypt(bytes, versionCode=197500, isDebuggingEnabled())` — **no-op**, returns the input array | `VMRunner.java:84-85`; `stockstub/.../VmDecryptor.smali:18-34`; `HANDOFF_2026-11-25_197500_MORPHEB.md:101` |
| 7 | `VMRunner.executeVM(byte[], Object[])` — `public static native`, loads `libpairipcore` in `<clinit>` | `VMRunner.java:23-27`, `47-65` |
| 8 | Native copy: `GetArrayLength` (`JNIEnv+0x558`, index 171) → `malloc(len)` → `memset` → `GetByteArrayRegion` (`JNIEnv+0x640`, index 200) set up at `libpairipcore+0x698FC`, called at `+0x69900` | `tmp-grid-lab/pairip-197500/libpairipcore-197500.dis.txt:84792-84829` (`0x6986C` prologue, `0x698FC`/`0x69900` indirect JNI call) |
| 9 | Interpreter starts on the native buffer (`x20`), dispatch at `+0x6997C` | `libpairipcore-197500.dis.txt:84831-84876` |

Call chain in one line:

```text
CoreComponentFactory.<clinit> (or wgf.<clinit>)
  -> StartupLauncher.launch()
    -> VMRunner.invoke("t0egBZtxar30wj6o", null)
      -> readByteCode()            # ZipFile pread64, 452,278 B
        -> VmDecryptor.decrypt()   # no-op, same byte[]
          -> executeVM(byte[])     # native; copies to malloc buffer at +0x698FC
```

The 2026-11-27 trace confirms the read: one `pread64` on the base APK at
`off=12429448 len=452278`, FNV `c264fe9311e7aa6d`, exactly
`assets/t0egBZtxar30wj6o` (`SESSION_2026-11-27_197500_APK_ORACLE_TRACE.md:28-47`).
No `AssetManager`/`mmap` read of the program appears.

### 2.2 The native copy is the key

At `libpairipcore+0x698B8` the JNI entry calls `[JNIEnv+0x558]`
(`GetArrayLength`), then allocates the native buffer (`+0x8BBB4`), zeroes it
(`memset@plt` at `+0x8C070`), then sets up `[JNIEnv+0x640]`
(`GetByteArrayRegion`) at `+0x698FC` and calls it at `+0x69900` with
`x1 = jbyteArray`, `w2 = 0`, `w3 = len`, `x4 = native buffer`.
The interpreter then runs on the **native copy**
(`str x20,[sp,#0x10]` / `str x20,[sp,#0x58]`).

Consequences:

- Patching the Java `byte[]` before the call is sufficient; the native copy is
  taken from it.
- Patching the Java array **after** `executeVM` returns is useless.
- The VM's own writes (fd strings, scratch slots, `/dev/urandom` canaries) land
  on the native copy, not on the Java array. A load-time patch is therefore
  applied exactly once and is not undone by the VM's self-modification — unless
  the VM later writes the **same program offset**, which the harness must rule
  out (see §7).

### 2.3 What this means for the hooks

| Hook | Can it patch the buffer? | Why |
|---|---|---|
| `StartupLauncher.launch()` BEFORE | No | Only the program name exists; the array is created later. |
| `VMRunner.invoke(String, Object[])` BEFORE | No | Same; only `vmByteCodeFile` is available. Useful to capture the name in a `ThreadLocal`. |
| `VMRunner.invoke` AFTER | Too late | `executeVM` has already returned (or crashed). |
| `VmDecryptor.decrypt(byte[], int, boolean)` AFTER | **Yes** | Returns the exact array passed to `executeVM` (no-op in 197500). Pure Java, hook always fires. |
| `VMRunner.executeVM(byte[], Object[])` BEFORE | **Yes** | `param.args[0]` is the array; ART passes the reference and the native copy happens inside. Native-method hook support depends on the framework. |
| `VMRunner.readByteCode` (private static) | Yes, but | Returns the raw asset before `decrypt`; hooking a private method is more fragile and bypasses any future decrypt step. Not preferred. |

The `GppPairIpFix` log line `install pkg=com.grindrapp.android.plus` appears
before the `+0x8b124` crash (`SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md:39-61`),
which proves the module's `onPackageLoaded` runs before the startup VM. The
runtime patch hook installed there will fire before `decrypt`/`executeVM`.

---

## 3. Hook points and options

### 3.1 J1 — `VmDecryptor.decrypt` AFTER (recommended, primary)

```text
Class:  com.pairip.VmDecryptor
Method: public byte[] decrypt(byte[] encryptedBytecode, int versionCode,
                              boolean isDebuggingEnabled)
```

Install with `XposedHelpers.findClassIfExists("com.pairip.VmDecryptor", cl)`
and `method.hook(HookStage.AFTER)`. In the callback:

```kotlin
val bytes = param.getResult() as? ByteArray ?: return@hook
PairIpVmPatch.apply(bytes, programName = threadLocalName.get())
```

- Fires once per `VMRunner.invoke` (startup and every feature program).
- `decrypt` is a real `invoke-virtual` in the 197500 dex
  (`jadx-vmrunner/.../VMRunner.java:85`; `stockstub/verify/.../VMRunner.smali:386`),
  not inlined; it cannot be optimized away at runtime.
- The result is the array `executeVM` receives (`move-result-object p0` then
  `executeVM`).
- Works on Vector, LSPatch and legacy Xposed: no native-method hook involved.

Weakness: a caller that invokes `VMRunner.executeVM` directly (bypassing
`invoke`) would skip `decrypt`. No such caller is known in 197500, but the
secondary hook covers it.

### 3.2 J2 — `VMRunner.executeVM` BEFORE (secondary, defense in depth)

```text
Class:  com.pairip.VMRunner
Method: public static native Object executeVM(byte[] vmCode, Object[] args)
```

Install with `method.hook(HookStage.BEFORE)`; patch `param.args[0]` in place.
This is the last Java point before the native copy. It is a `native` method;
LSPlant/Vector generally support native-method hooks by replacing the ArtMethod
entry point, but this is framework-version-sensitive. Install it inside
`runCatching` so a failure only logs and leaves J1 active.

Do **not** call `param.setResult(...)`; only mutate the array. Calling
`setResult` would skip `executeVM` and break the app.

### 3.3 J3 — `VMRunner.invoke` BEFORE (name capture only)

`invoke` receives the program name (`t0egBZtxar30wj6o`), which is useful for
logging and for selecting the pack entry when two programs share a length.
Store it in a `ThreadLocal<String>` and clear it in an `AFTER` hook (or after
`executeVM`). Do not attempt to patch here.

### 3.4 N1 — seccomp `pread64` supervisor (gmsaas-only fallback)

The supervisor already serves `.apk` `pread64` from `g_scratch_buf` and writes
the result back with `process_vm_writev` in LOG mode
(`app/src/main/cpp/gpp_pairip_seccomp.c:1227-1268`). A patch is a memcpy
between the `syscall(__NR_pread64, ...)` and the `process_vm_writev`:

```c
long n = syscall(__NR_pread64, fd, g_prog_buf, count, off);
if (n == (long)count &&
    count == g_vm_len &&
    memcmp(g_prog_buf, g_vm_magic, 8) == 0 &&
    fnv1a64_std(g_prog_buf, count) == g_vm_fnv_before) {
    apply_patches(g_prog_buf);   /* verify all, then write */
}
process_vm_writev(...);          /* same as today */
```

Constraints:

| Constraint | Detail |
|---|---|
| Kernel | `SECCOMP_RET_USER_NOTIF` needs Linux ≥ 5.0. gmsaas is 6.1.57; A2 Lite is **4.9.337**, Mi Note 2 is **4.4.302** → `EINVAL` (`SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md:413-415`). |
| Read shape | One `pread64` of the full 452,278 B (stock trace). A split/short read must **not** be patched; log and pass through. |
| Key | Do not key on the file offset: the LSPatch clone's APK layout differs. Key on `len == 452278` + magic + FNV. |
| Buffer | `g_scratch_buf` is 4 MiB but is also the sanitized-maps cache (`g_view_len`, `range_in_sanitized`). Use a dedicated `g_prog_buf[512 KiB]` (or a PATCH mode that never serves maps) to avoid invalidating the map_files view. |
| Install timing | The filter must be installed before the VM read. `onModuleLoaded` is the safe place (the maps hook already installs there ~500 ms early); the patch spec can be set later in `onPackageLoaded` (supervisor passes through while the spec is unset). |
| fd | Resolved by `fd_is_apk()` from `/proc/self/fd/N`; the fd is the base APK. |
| ADDFD | Not needed; the existing pread path already uses `process_vm_writev`. |
| Threading | Supervisor is single-threaded and handles notifications sequentially; a 452 KB memcpy is negligible. |

This option leaves the file and the Java array untouched until the read is
served, and does not require hooking `libpairipcore`. It is the best **lab
oracle** on gmsaas for "does a patched program fix the VM?" without any Java
hook.

### 3.5 N2 — Dobby hook inside `executeVM` (lab oracle only)

A hook at `executeVM+0x98` (`libpairipcore+0x69904`, just after
`GetByteArrayRegion`) can patch the native buffer `x20` directly. It is the
most surgical point (after the copy, before the interpreter) and is useful to
prove that a given patch offset flips the branch even if the Java layer is
suspect.

Why it is not the product road:

- It patches `libpairipcore`'s `.text` **in memory**. The VM hashes
  `libpairipcore.so` `.text` (V5 positive control, `+0x8b124`); whether the hash
  covers the file or the loaded image is unproven. Do not bet the product on it.
- The offset is build-specific (`0x6986C` for this lib); a new `libpairipcore`
  moves it.
- It requires a Dobby/inline-hook dependency and ARM64 code, while the Java hook
  is pure Kotlin.

### 3.6 Rejected native points

| Point | Why not |
|---|---|
| `ExecuteProgram` `0x6A2AC` | Not on the `executeVM` startup path: the interpreter dispatch is inline in `executeVM` (`0x6997C`), and no direct `bl 0x6a2ac` exists in the disassembly (an indirect call cannot be fully excluded, but the dispatch is clearly local). `ExecuteProgram` is the exported entry used by native libs (e.g. `libsqliteJni` DT_INIT), not the startup program. |
| `libpairipcore+0x16C00` | This is the library's own `syscall` trampoline (`mov x8,x0`; `svc` at `0x16C1C`), used for `/proc` reads, not the Java `ZipFile` program read. Hooking it is broad and still patches `.text`. |
| `+0x69E30` / `+0x69E4C` | Disassembly shows a **different** JNI helper (looks like the string path: `adr x8,0x10180`, `ldr q0,[x8]`, `add x1,sp,#0x90`), not the byte-array copy. The actual copy is `+0x698FC`/`+0x69900` (`GetByteArrayRegion`, JNIEnv index 200 = `0x640`). The earlier note that `0x69E30/0x69E4C` is the copy is inaccurate. |
| JNIEnv table hook (`GetByteArrayRegion`) | Process-wide: every `GetByteArrayRegion` in the app would go through the hook. Too broad and fragile. |

### 3.7 Trade-off summary

| Option | Portability | File-invisible | Native code | Risk | Use |
|---|---|---|---|---|---|
| **J1 `decrypt` AFTER** | All channels (Vector/LSPatch/legacy) | Yes | No | Low; pure Java | **Product road** |
| **J2 `executeVM` BEFORE** | Framework-dependent (native method) | Yes | No | Medium; hook support | Secondary |
| **N1 seccomp pread** | gmsaas only (kernel ≥ 5.0) | Yes | Yes (existing lib) | Medium; read shape | Lab oracle / gmsaas |
| **N2 Dobby `+0x69904`** | ARM64 only | Yes (in-memory `.text`) | Yes | High; hashed `.text` | Lab oracle only |
| **Static asset patch** | Any (no module) | No (APK byte changes) | No | Medium; functional byte + CRC | Morphe B fallback |
| **Static `.text` patch** | — | No | — | **Detected** (V5) | **Forbidden** |

**Recommendation:** ship J1 with J2 as a soft-fail secondary; keep N1 for the
gmsaas lab oracle; use N2 only to debug the harness offset; never patch `.text`.

---

## 4. Patch format and fail-safe

### 4.1 Pack schema

One pack per host `versionCode`, under
`app/src/module/assets/pairip-vm-patches/<versionCode>.json` (the `module`
assets dir is included in the `morphe`, `alloy` and `embed` flavors —
`app/build.gradle.kts:209,220,227`). The same lookup order as the mapping packs
(remote → cache → module assets → literals) can be reused later; for the lab a
bundled pack is enough.

```json
{
  "schemaVersion": 1,
  "versionCode": 197500,
  "programs": [
    {
      "name": "t0egBZtxar30wj6o",
      "length": 452278,
      "magic": "0049415002000000",
      "fnv1a64Before": "4d4bf9d9fa357a4b",
      "fnv1a64After": "0000000000000000",
      "patches": [
        {
          "offset": 0,
          "original": "7d",
          "replacement": "7c",
          "why": "pc 161981 selector branch -> stock successor 83532"
        }
      ]
    }
  ]
}
```

Rules:

- `offset` is decimal (or `0x` hex string); `original`/`replacement` are
  even-length hex strings, 1..16 bytes each. Multiple patches per program are
  allowed and are applied in order.
- `offset: 0` and `fnv1a64After: "0000..."` in the example are **placeholders**;
  the real values come from the harness. `fnv1a64After` is optional but
  recommended: it catches a pack that applied to an unexpected buffer.
- `name` is for logging only; the `executeVM` hook cannot see it, so matching
  is by `length` + `magic` + `fnv1a64Before`.
- The pack is **versionCode-specific** and must never be reused across hosts
  (vision principle 1: no single Grindr version as destiny; missing pack →
  soft-fail, no claim).

### 4.2 Application pipeline (exactly once, before the VM reads the branch)

```text
apply(bytes, name):
  1. if bytes == null -> skip("null")
  2. entry = pack.forProgram(bytes)            # length + magic + FNV
     if entry == null -> skip("no-pack")
  3. if fnv(bytes) != entry.fnvBefore -> skip("fnv-before")
  4. for each patch:
       if offset + orig.size > bytes.size -> skip("range")
       if bytes[offset..] != orig:
            if bytes[offset..] == repl -> skip("already-patched")
            else -> skip("original-mismatch")
  5. if any check failed -> return bytes (no partial write)
  6. save orig bytes; write repl bytes for all patches
  7. if fnv(bytes) != entry.fnvAfter:
        restore orig bytes; skip("fnv-after")
  8. log("applied n=... offset=... before=... after=...")
```

Key properties:

- **Two-phase**: verify every entry, then write; a failed check never leaves a
  half-applied program.
- **Idempotent**: the second hook (J2 after J1) sees `repl` and logs
  `already-patched`; no double application.
- **Rollback**: if the post-patch FNV does not match, restore the original
  bytes and continue unpatched (fail-open, not fail-crash).
- **No exceptions into the host**: wrap the hook body in `runCatching`; log and
  return on any error.
- **Applied before the read**: the patch is on the Java array, before
  `executeVM` copies it. The VM's later writes cannot undo it unless it writes
  the same program offset (see §7).
- **Post-run buffer is not deterministic**: the VM fills canary slots from
  `/dev/urandom` (vm pc 415593, `INERT.txt:18-21`), so the `prog-after` buffer
  differs run to run. The patch is verified at load time, before the VM runs;
  the harness compares **pc traces**, not post-run buffers.

### 4.3 Fingerprint canonicalization (important)

The lab's C `fnv1a64()` uses the **truncated** offset basis
`1469598103934665603` (`gpp_pairip_seccomp.c:460-468`), which yields
`c264fe9311e7aa6d` for the 452,278-byte asset. The standard FNV-1a 64 basis is
`14695981039346656037` and yields `4d4bf9d9fa357a4b` for the same bytes.

Do not mix the two:

- Define the pack's `fnv1a64Before/After` with the **standard** FNV-1a 64
  (or SHA-256) in Kotlin and in any new native code.
- If the seccomp log is compared with the pack, either fix the C basis (it
  changes every existing LOG FNV line) or label the pack field
  `fnv1a64Lab` and keep the lab constant. Recommendation: standard FNV in the
  new code; leave the existing LOG format alone, or fix it in the same change
  with a log-format note.
- The program's SHA-256 is `c519250d7810a7cea039f0d4f75adc3dd08e64ed3aa62eb9eea98a6e15c202c4`
  (asset `asset-t0eg.bin`, identical to the APK entry) if a stronger key is
  wanted.

### 4.4 Logging

Tag `GppVmPatch` (separate from `GppPairIpFix`/`GppSeccomp`):

```text
GppVmPatch: hook decrypt installed pkg=...
GppVmPatch: program name=t0egBZtxar30wj6o len=452278 fnv=4d4bf9...
GppVmPatch: applied=1 offset=NNNN orig=7d repl=7c fnv_after=...
GppVmPatch: skip reason=no-pack|fnv-before|range|original-mismatch|already-patched|fnv-after
GppVmPatch: executeVM hook unavailable: <msg>
```

The `applied` line must appear **exactly once** per process for the startup
program; a second `applied` is a bug (J1+J2 double application that the
original check failed to catch).

---

## 5. Delivery channels

| Channel | Runtime patch role | Status |
|---|---|---|
| **Alloy** (`dev.fatter.gpp.alloy`, rooted Vector) | Stock Play APK + Vector 3112 takes the tamper path (`+0x8b124`); the Java hook forces the stock successor while the `.text` and asset stay stock. This is the only way to keep the stock host + Vector 3112 alive. | Lab-only for now. ADR 0009 decision 3 keeps Alloy lab green on non-PairIP hosts until the PairIP workstream lands. |
| **Morphe A** (rootless LSPatch embed) | The clone is re-signed and always takes the tamper path. The runtime patch lets the **real** startup VM run instead of the `StartupLauncher` stub + string-bag seed workaround, preserving the feature VM needed for the activity lifecycle. | Lab-only first; strongest product candidate once the pack is verified. |
| **Morphe B — runtime embed** | The B pipeline always LSPatch-embeds the module (ADR 0007: B → A → SessionInstaller), so the same Java hook ships in the embed. The APK's asset and `.text` remain byte-identical; only the existing DEX integrity stubs + native pack change. | Recommended Morphe B implementation until the static asset patch is proven. |
| **Morphe B — static asset patch** | Patch the program bytes in the APK at build time (stored entry, offset known from the zip local header). The asset oracle says the asset is **not hashed as a whole-file check** (two inert bytes passed), but a functional code byte is not the same test; update the zip CRC and keep the v2/v3 signature story consistent with the existing LSPatch re-sign. | Fallback / no-module option only; needs the same device A/B as the runtime patch. |
| **Lab-only / forbidden** | seccomp `pread64` (phones are kernel 4.9/4.4; gmsaas 6.1 only), Dobby `executeVM+0x98` (patches hashed `.text` in memory), static `.text` patch (V5 detected). | Lab oracle only; do not ship. |

### 5.1 Settings truthfulness (ADR 0002)

If this becomes a product toggle, it must be honest:

- ON only when a pack for the host `versionCode` exists **and** the hook
  applied (`GppVmPatch: applied=...`).
- OFF/greyed with a reason when the pack is missing, the program fingerprint
  does not match, or the hook failed to install.
- Never claim "PairIP fixed" from the toggle alone; the E2E evidence is the
  absence of `+0x8b124` and the reach of `libsqliteJni`/`JNI_OnLoad`/Home.

### 5.2 Lab-only caveats

- The runtime patch is an anti-tamper bypass. Keep it lab-only until the user
  makes a product decision; do not add it to a release flavor by default.
- The pack is per-version and per-program; a new Grindr build needs a new
  harness run + device A/B. Do not reuse 197500 offsets on another
  `versionCode`.
- The existing lab patches (`+0x49DE8` branch, `+0x2D774` strlen, seccomp
  status/comm) are **not** part of this design; they are native `.text` lab
  hacks and remain in `tmp-grid-lab` only.

---

## 6. Test plan

### 6.1 Minimal lab build flag and log tag

Proposed (not implemented in this task):

- Gradle: `-Pgpp.pairipLabVmPatch=true` → `BuildConfig.PAIRIP_LAB_VM_PATCH`
  (default false, same pattern as the other `PAIRIP_LAB_*` flags,
  `app/build.gradle.kts:7-65,82-140`).
- Install site: `GppXposedModule.onPackageLoaded`, with a dedicated
  `if (BuildConfig.PAIRIP_LAB_VM_PATCH && isGrindrHost(pkg)) install...` placed
  **before** the `ALLOY_LAB_MINIMAL` early return (`GppXposedModule.kt:90-101`),
  so the patch can be tested with no other hooks.
- Log tag: `GppVmPatch`.

Builds:

```powershell
# Alloy (stock host + Vector), patch only, no other module hooks
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleAlloyDebug `
  "-Pgpp.pairipLabVmPatch=true" "-Pgpp.alloyLabMinimal=true"

# Morphe A clone (embedded module)
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleMorpheDebug `
  "-Pgpp.pairipLabVmPatch=true"
```

If `ALLOY_LAB_MINIMAL` is kept as the first statement, move the patch install
above it (design change), otherwise the minimal build returns before the hook.

### 6.2 Unit test (host JVM, no device)

`PairIpVmPatchTest` with a synthetic 452,278-byte buffer:

1. magic + length + FNV match, one patch → exact bytes replaced, FNV after
   matches.
2. wrong magic / wrong length / offset out of range → no write.
3. `original` mismatch → no write, reason `original-mismatch`.
4. second application → `already-patched`, no change.
5. `fnvAfter` mismatch (deliberately wrong pack) → original bytes restored.
6. no pack for `versionCode` → no write, no exception.

This test lives with the other module unit tests and does not need Android.

### 6.3 Harness loop (offline)

1. Harness returns `offset`, `original`, `replacement`, and the pc trace proof
   (`62665` → `83532`).
2. Feed the **same** patch through the Kotlin `apply()` (or a Python port of
   the pipeline) and confirm the resulting buffer is byte-identical to the
   harness's patched asset.
3. Record `firstreadpc[offset]` and `firstwritepc[offset]`:
   - `firstreadpc == -1` → the byte is never read on the tamper path; a patch
     there cannot affect the branch.
   - `firstwritepc != -1 && firstwritepc < firstreadpc` → the VM overwrites
     the byte before reading it; a load-time patch is lost. Reject the offset.
   - `firstwritepc == -1 || firstwritepc > firstreadpc` → valid load-time
     patch candidate.
4. Note the harness only exercises the **tamper** path (`INERT.txt:18-21`);
   the stock path is a device test (§6.4).

### 6.4 gmsaas E2E (stock + Alloy, kernel 6.1)

Recipe: `gpp-a14-197500-alloy-final-verified` (Vector 3080) and a Vector 3112
run on the same instance (3112 reproduces the A2 Lite crash exactly,
`SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md:417-432`).

1. Install the Alloy patch build, scope the stock host, launch
   `com.grindrapp.android/.HomeActivityOriginal`.
2. `adb logcat -s GppVmPatch GppSeccomp GppPairIpFix libpairipcore` plus the
   full log for `+0x8b124` / `tombstone`.
3. Success on 3112: `GppVmPatch: applied=1`, no `+0x8b124`, no
   `strlen(NULL)` at `+0x2d774`, no `/proc/self/status` loop at `+0x16c1c`,
   `libsqliteJni` loads, `JNI_OnLoad`/`init_ok`, Home UI not blank.
4. Regression on 3080 (VM already completes): the patch must be a no-op or at
   least not change the stock path; the same success signals must still hold.
5. Optional seccomp variant: build with the pread patch instead of the Java
   hook and compare the log; it must produce the same pc behavior on gmsaas.

### 6.5 Phone E2E (clone, Morphe A)

Devices: A2 Lite (4.9.337) and Mi Note 2 (4.4.302); the Java hook is the only
portable mechanism there (no seccomp user-notif).

1. Install the Morphe patch build, create/refresh the `com.grindrapp.android.plus`
   clone, launch it.
2. `adb logcat -s GppVmPatch GppPairIpFix` + tombstone check.
3. Success: no `+0x8b124`, no `+0x2d774`, no `+0x16c1c` loop, `libsqliteJni`
   loaded, Home UI (not blank), `GppVmPatch: applied=1` exactly once.
4. The clone's license gate is bypassed by the existing pairipfix/stub
   configuration; if it is not, the license gate is a separate failure and must
   not be counted as a VM failure (see §6.7).

### 6.6 Negative controls

| Control | Expected |
|---|---|
| Pack with wrong offset/original | `GppVmPatch: skip reason=original-mismatch`, VM crashes `+0x8b124` (proves no accidental patch). |
| Pack missing | `GppVmPatch: skip reason=no-pack`, same crash. |
| No module (stock) | Control crash `+0x8b124` (existing evidence). |
| Stock + Vector 3080 + patch | No regression; VM completes as before. |
| Second `executeVM` call in the same process | `already-patched`, no double write. |

### 6.7 Success criterion and the license gate

The current stock install dies at the **license gate** ~1.9 s after the VM
(`LicenseActivity`, process death, `SESSION_2026-11-27_197500_ASSET_HASH.md:181-206`).
The E2E must distinguish:

- **VM pass:** no `+0x8b124` / no tombstone / no `+0x2d774` / no `+0x16c1c`
  loop; the VM reaches the stock successor pc `83532`; `libpairipcore` load
  succeeds; `SignatureCheck: Signature check ok` is printed. On the stock host
  this can still end at `LicenseActivity` — that is a **pass for the VM**, not
  a full E2E pass.
- **Full E2E pass:** the clone (license gate bypassed) reaches
  `libsqliteJni`/`JNI_OnLoad`/Home with a non-blank UI.

Do not report "fixed" from the stock host alone: the license gate masks the
post-VM state on that install.

---

## 7. Open dependencies on the harness offset

| # | Dependency | Why it matters |
|---|---|---|
| 1 | Exact **program offset** + original/replacement bytes | The design is offset-agnostic; the pack needs the value. |
| 2 | Whether the branch is decided by a program **code** byte or a runtime value (fd/identity) | If it is a runtime value, the program patch must change the comparison constant/immediate, not a branch opcode. The pack format supports both; the harness must say which. |
| 3 | `firstreadpc[offset]` and `firstwritepc[offset]` | A byte the VM overwrites before reading is not a valid load-time patch; a byte never read cannot affect the branch. |
| 4 | Stock-path behavior of the patched byte | The harness only models the tamper path; the device A/B on Vector 3080 is the gate. |
| 5 | Whether the VM hashes the **code region** of the program | The two inert-byte oracle points exclude a whole-file hash, not a code-region hash. The harness read bitmap shows no contiguous whole-buffer scan (largest single-pc contiguous run 49 B), but the stock path is not instrumented. |
| 6 | Whether `VMRunner.invoke` is called again with the same program in one process | Idempotency (`already-patched`) and the "exactly once" log requirement. |
| 7 | Whether the clone's `ZipFile` reads the program in one `pread64` | The seccomp variant only; the Java hook does not care. |
| 8 | Canonical FNV basis (lab vs standard) | The pack's `fnvBefore/After` must match the implementation; see §4.3. |

The **branch slot `prog+0x3623c` is not a patch offset**: it is a runtime
scratch slot written by the VM (`SESSION_2026-11-25_197500_VM_SELECTOR.md:411-434`).
Patching the slot at load time is overwritten; the earlier device experiment
patched it at the first `0x49f00` hit and saw no change. The harness must find
the **program byte** that selects the branch (or the instruction that computes
it), not the slot address.

---

## 8. Risks

1. **Code-region hash.** The asset is not hashed as a whole file (two inert
   bytes passed on the stock path), but a hash over the code region containing
   the patched byte is not excluded. If the VM hashes the code region **after**
   our patch, it will see the patched bytes. Mitigation: the harness read
   bitmap (no contiguous scan on the tamper path) and a device test with a
   patched functional byte; if it fails, the runtime patch must move after the
   hash (native `executeVM+0x98`), which is the `.text`-risky path.
2. **Stock-path regression.** On Vector 3080 the VM already passes; if the
   patched byte is read on the stock path, the patch could break a working
   configuration. Mitigation: A/B on 3080 before shipping; if it regresses,
   gate the patch on the tamper trigger (hard) or drop the runtime patch.
3. **Hook timing.** The startup VM runs at `CoreComponentFactory.<clinit>` /
   `wgf.<clinit>`, before `Application.attachBaseContext`. `onPackageLoaded`
   is early enough today (the `GppPairIpFix: install` log precedes the crash),
   but a future framework change could reorder it. Mitigation: log
   `hook installed` and assert it precedes `libpairipcore` load in the E2E.
4. **Native-method hook support (J2).** Some frameworks may refuse to hook
   `executeVM` (native). J1 is independent; J2 is wrapped in `runCatching`.
5. **Pack/offset drift.** A new Grindr build moves the program bytes. The pack
   is versionCode-keyed and fingerprint-checked; a mismatch fails open
   (unpatched), never applies a wrong patch.
6. **Seccomp is not portable.** Phones (4.9/4.4) cannot use user-notif; only
   gmsaas (6.1) can. Do not promise the seccomp variant on the phones.
7. **Anti-tamper/legal.** This is a deliberate bypass of PairIP's integrity
   check. Keep it lab-only until the user decides; do not add it to a release
   flavor by default.

---

## 9. References

| Doc / file | Use |
|---|---|
| `docs/lab/pairip/SESSION_2026-11-27_197500_APK_ORACLE_TRACE.md` | `pread64` trace, `.text` hash, runtime-patch recommendation. |
| `docs/lab/pairip/SESSION_2026-11-27_197500_ASSET_HASH.md` | Asset not whole-file hashed; license-gate caveat. |
| `docs/lab/pairip/SESSION_2026-11-25_197500_VM_SELECTOR.md` §16-30 | Branch pc 161981, slot `0x3623c`, stock successor 83532, `+0x49DE8`/`+0x2D774`/`+0x16C1C`. |
| `docs/lab/pairip/HANDOFF_2026-11-25_197500_MORPHEB.md` §4 | Native map (`executeVM=0x6986C`, `ExecuteProgram=0x6A2AC`), startup program, lab patches. |
| `docs/lab/pairip/SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md` | PairIP Java hooks are not the VM input; phone kernels 4.9/4.4; Vector 3112 trigger. |
| `tmp-grid-lab/pairip-197500/re/next/INERT.txt` | Read/write bitmaps, `prog-after` nondeterminism, inert candidates. |
| `tmp-grid-lab/pairip-197500/jadx-vmrunner/.../VMRunner.java` | `invoke`/`readByteCode`/`executeVM` chain. |
| `tmp-grid-lab/pairip-197500/jadx-startup/.../StartupLauncher.java` | `launch()` + program name. |
| `tmp-grid-lab/pairip-197500/stockstub/verify/...` | `CoreComponentFactory.<clinit>` / `wgf.<clinit>` callers, `VmDecryptor` no-op. |
| `tmp-grid-lab/pairip-197500/libpairipcore-197500.dis.txt` | `executeVM` prologue, `GetArrayLength`/`GetByteArrayRegion`, dispatch. |
| `app/src/main/cpp/gpp_pairip_seccomp.c` | Existing `pread64` supervisor, `g_scratch_buf`, `process_vm_writev`. |
| `app/src/module/java/dev/fatter/gpp/GppXposedModule.kt` | `onPackageLoaded` install order, lab flags, `loadSeccompLib`. |
| `app/src/module/java/dev/fatter/gpp/lab/PairIpSeccompHook.kt` | JNI entry pattern for a native variant. |
| `app/build.gradle.kts` | `PAIRIP_LAB_*` flag pattern and module asset source sets. |
| `docs/adr/0005-dual-apk-morphe-alloy.md`, `0007-morphe-b-bytecodepatch.md`, `0008-libxposed-api-102.md`, `0009-pairip-static-decrypt.md` | Delivery constraints. |

---

## 10. Status

- Design only; no source changes, no commit.
- The patch offset is pending the offline harness. When it lands, the pack
  entry is a one-line JSON change; the hook and fail-safe code do not change.
- The next concrete step is the unit test + the clone E2E with a **placeholder**
  offset (to prove the pipeline and the logs), then the real offset.
