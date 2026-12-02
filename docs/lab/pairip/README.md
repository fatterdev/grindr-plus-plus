# PairIP lab wiki — Grindr 26.19 + Alloy/Vector

Canonical write-up of the Alloy PairIP campaign (successes, failures, confounds) so the work is reusable.

## Read order

1. **[TOMBSTONE.md](TOMBSTONE.md)** - Alloy runtime path closed  
2. **[MORPHE_B_DECRYPT.md](MORPHE_B_DECRYPT.md)** - phase-1 static decrypt (natives + integrity stubs)  
3. **[EXPERIMENT_LOG.md](EXPERIMENT_LOG.md)** - full matrix v1-v11, lab hygiene, repro  
4. **[PHASE3_195444.md](PHASE3_195444.md)** - 26.24.0 / 195444 native pack, stock dump, framework confounds  
5. **[SESSION_2026-11-18_195444.md](SESSION_2026-11-18_195444.md)** - 195444 startup-VM session outcome (blocked, evidence)  
6. **[PLAN_195444_NEXT.md](PLAN_195444_NEXT.md)** - next-session lab recipe and work plan  
7. **[SESSION_2026-11-19_195444_PHASE_A.md](SESSION_2026-11-19_195444_PHASE_A.md)** - Phase A: leaf `w14` obtained, real divergence at pc 106477  
8. **[SESSION_2026-11-19_195444_PHASE_B.md](SESSION_2026-11-19_195444_PHASE_B.md)** - Phase B: `0x5925c` decoded, 268698 closed  
9. **[SESSION_2026-11-19_195444_PHASE_C.md](SESSION_2026-11-19_195444_PHASE_C.md)** - Phase C: 117955 is a cursor; five-slot patch negative  
10. **[SESSION_2026-11-20_195444_PHASE_D.md](SESSION_2026-11-20_195444_PHASE_D.md)** - Phase D: same-instant diff at the cursor; producer diverges early  
11. **[tombstone_20_sigill_summary.md](tombstone_20_sigill_summary.md)** - condensed crash  
12. **[ADR 0009](../../adr/0009-pairip-static-decrypt.md)** - decision + pack layout  
13. **[ADR 0007](../../adr/0007-morphe-b-bytecodepatch.md)** - bytecode rewrite scaffold  
14. **[SESSION_2026-11-25_197500_RX_DUMP.md](SESSION_2026-11-25_197500_RX_DUMP.md)** - 26.25.0 / 197500 native inventory + stock RX dump + pack  
15. **[HANDOFF_2026-11-25_197500_MORPHEB.md](HANDOFF_2026-11-25_197500_MORPHEB.md)** - fresh-session handoff: Morphe B 197500 / PairIP state, prior art, next steps  
15. **[SESSION_2026-11-25_197500_MORPHEB_E2E.md](SESSION_2026-11-25_197500_MORPHEB_E2E.md)** - 197500 Morphe B clone E2E: pack applied, clone blocked at `libpairipcore+0x8b124`  
16. **[SESSION_2026-11-25_197500_VM_SELECTOR.md](SESSION_2026-11-25_197500_VM_SELECTOR.md)** - 197500 VM selector decode: clone identity, not module/DEX stubs; table slots are scratch  
17. **[SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md](SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md)** - pairipfix/strip results, pre-PairIP `libsqliteJni` shim, and the same-package control: the VM input is the **APK file**, not the environment  
18. **[SESSION_2026-11-26_197500_GETDENTS64.md](SESSION_2026-11-26_197500_GETDENTS64.md)** - seccomp sanitizer: `getdents64` map_files/task closure + status `Threads` (host-tested, device run pending)  
19. **[SESSION_2026-11-27_197500_APK_ORACLE_TRACE.md](SESSION_2026-11-27_197500_APK_ORACLE_TRACE.md)** - APK-read trace + 1-byte oracle: the VM hashes `libpairipcore.so` `.text`, not the base APK content  
20. **[HANDOFF_2026-11-27_197500_NEXT.md](HANDOFF_2026-11-27_197500_NEXT.md)** - 197500 coordination handoff: asset oracle, VM branch, maps sanitizer, K/M/L, `extractNativeLibs=false` + stock-offset result, gmsaas discriminator
21. **[SESSION_2026-11-28_197500_DONOR_RESIGN.md](SESSION_2026-11-28_197500_DONOR_RESIGN.md)** - donor lib from the Play-signed stock split (FAIL) + re-signed stock control (FAIL - the base APK signature is the discriminator; identity spoofing closed)
22. **[SESSION_2026-11-28_GE5_CONSOLIDATION.md](SESSION_2026-11-28_GE5_CONSOLIDATION.md)** - >=5.0 consolidation Phase 1: kernel >=5 gate, engine status API, truthful GrindMod row
23. **[PLAN_2026-11-28_GE5_CONSOLIDATION.md](PLAN_2026-11-28_GE5_CONSOLIDATION.md)** - Phase 1 (stock+Vector) / Phase 2 (clone VM patch) plan
24. **[ADR 0011](../../adr/0011-ge5-scope-kernel5-drop.md)** - >=5.0 only: kernel <5 dropped, stock+Vector product, clone identity closed
25. **[PLAN_2026-11-29_PHASE2_VM_PATCH.md](PLAN_2026-11-29_PHASE2_VM_PATCH.md)** - Phase 2 detail: clone-only VM signature-branch discovery, pack v2, status surface, E2E gate
26. **[SESSION_2026-11-29_GE5_P15_P18.md](SESSION_2026-11-29_GE5_P15_P18.md)** - Phase 1 close: kernel <5 negative (P1.5), settings matrix (P1.8), F1/F2/F3 fixes, P1.7 version-stamped hook truthfulness
27. **[SESSION_2026-11-30_ROOTLESS_APK_SIG.md](SESSION_2026-11-30_ROOTLESS_APK_SIG.md)** - rootless 197500: APK-tail redirect + Play signing-block substitutions (base/split/origin) all still 161981; the VM keys on the installed package identity, not the APK blocks
28. **[SESSION_2026-12-01_197500_A2LITE_TRAP.md](SESSION_2026-12-01_197500_A2LITE_TRAP.md)** - 197500 stock + Vector + pairipfix + pre-5.0 trap on the A2 Lite: trap/sanitizer/hooks work, VM anti-tamper still SIGSYS on kernel 4.9; 179451 rootless fallback green on A2 Lite + Razr

## One-paragraph verdict

On Play **26.19.0 / 185656**, Vector injection breaks real PairIP; stubbing PairIP reaches `init_ok` then **SIGILL inside `libsqliteJni!JNI_OnLoad`** (encrypted native). Alloy runtime bypass is **tombstoned**. Use non-PairIP hosts for Alloy green; use **Morphe B static decrypt** for PairIP Play.

## 26.23.0 / 194910 update (2026-11-09)

Stock 194910 crashes on the x86_64 API 36 emulator with **SIGSEGV in `split_config.arm64_v8a.apk!libpairipcore.so`** before the login screen; the clone inherits the same crash. This is a host/PairIP native issue, not a Grindr++ hook issue.

On the real ARM64 lab device (rooted, Android 15), the **Play Store install** of 194910 (original signature `823f5a17c33b16b4775480b31607e7df35d67af8`, installer `com.android.vending`) launches and logs in. `libsqliteJni.so` is not loaded by the login/home flow; it is loaded by the AndroidX bundled SQLite driver. Triggering `Runtime.loadLibrary0(appClassLoader, "sqliteJni")` through Frida (lab only) mapped the decrypted RX from `split_config.arm64_v8a.apk` at file offset `0x1578000` (two contiguous r-x maps, `0xb5000` total). `scripts/pairip_dump_natives.py` spliced it into `pairip-decrypt/194910/libsqliteJni.so` at `0x48778` (`RX@JNI-ish ff0301d1fd7b03a9…`, valid AArch64). The pack is committed; Morphe B now applies it instead of reporting `pairip-static-decrypt` deferred.

The emulator remains unsuitable for PairIP native work; use the ARM64 device for dump and clone validation.

## 26.24.0 / 195444 update (2026-11-12)

Play 195444 is a different PairIP build: `libpairipcore` 79.8 % different, `executeVM` at
`0x69db8`, crash analogue `0x40338`, FNV `0x4c950` / `0x37574`. The 194910 native pack is
not reusable. A Play-signed stock RX dump on the A2 Lite produced
`pairip-decrypt/195444/libsqliteJni.so` with **50 933 B / 188 ranges** (`0x48778..0x54f27`);
`libpairipcore` and the controls diff 0. Stock 195444 on the rooted A2 Lite only runs with
`com.grindrapp.android` in the Magisk denylist: Vector/LSPosed injection trips
`libpairipcore+0x6ef60`, and Frida trips `+0x2a34c`. The mapping pack is refined to
45/85 named symbols. Clone E2E is pending. Full report: [PHASE3_195444.md](PHASE3_195444.md).

## 26.24.0 / 195444 startup-VM emulation update (2026-11-18)

The startup program (`assets/Ohq49hxuZGyiXUsj`) now runs to completion in the offline
Unicorn harness with a faithful Java model (`tmp-grid-lab/pairip-195444/re/jvm.py` +
`emu_run2.py`). It reproduces the `0x6ef60` out-of-range lookup offline (`pc 333663`,
`off 94704`, `idx 35988`, seed 57) and shows that the index is deterministic and
independent of APK path/package, maps length/content, TracerPid, `SDK_INT`,
`map_files` and fork status. The APK-identity hypothesis is therefore **not
supported**: a runtime hook that feeds the VM a stock path/inode cannot fix the crash.
The block is documented, not closed; the next experiment is a non-invasive register read
on stock (see the 2026-11-19 update below). See [PHASE3_195444.md](PHASE3_195444.md) §9.

## 26.24.0 / 195444 Phase A — perf_event_open (2026-11-19)

`perf_event_open` + `PERF_TYPE_BREAKPOINT` works on the rooted stock even at
`perf_event_paranoid=3` (no ptrace; `TracerPid` stays 0). Sending SIGSTOP as soon as
`libpairipcore.so` is mapped removes the `JNI_OnLoad` race. The leaf hit at the branch
(candidate `0xc6b56c45`, unique at program offset 297421) has `w14=0x04004004`,
`w29=0x6920a` — **identical to the emulator**; the commit at `0x46238` writes `106477`,
identical too. The first real divergence was the **next** instruction, pc `106477`
(stock `255030`, emulator `181479`): the harness modelled `wait4` with status `0x000b`
(SIGSEGV), but the stock's child exits with signal 0, so the parent takes the
normal-exit path. With `WAIT_STATUS=[0x0000]` the emulator follows the stock through
`255030`. The next divergence is pc `268698` (stock `375216`, emulator `238119`), same
`0x5925c` selector. The `0x640` vtable is correct and the **initial**
`GetByteArrayRegion` copies the asset on both sides; the stock's `0x5b9ae` comes from a
**second, chunked** `GetByteArrayRegion` at VM pc `117955` (Java heap `0x422f0e00` ->
`prog+0x5BE04`, `0xD386` bytes), which the emulator's anti-debug/hash path does not
reach. The Java-side producer is the `assets/jTd97KSECiadTJQ8` VM program (`executeVM`
len 164817), which runs before the 430602 startup program. The previous "w14 must
differ / hard limit" conclusion is superseded. See
[SESSION_2026-11-19_195444_PHASE_A.md](SESSION_2026-11-19_195444_PHASE_A.md).

## 26.24.0 / 195444 Phase D — same-instant diff and producer (2026-11-20)

The `117955` anchor is a **cursor** of the handler at base `117899`, not an instruction
(Phase C). An execute breakpoint at `0x34318` on stock hits `pc=117955` once, so the
stock runs the same `0x791e5321` handler. A same-instant comparison of the full 430602-byte
program buffer at that cursor (`tools/vm13.prog` vs `re/prog-trigger-t117.bin`) shows
**60 bytes / 13 ranges**; four ranges are pointers (stock `0x7cfe3xxxxx`/`0x7d0e37xxxx`,
emulator `0x2006xxxx`), three are 64-bit hashes. The producer `jTd97` still does not
complete: the emulator calls `0x56b7c` at `89399/38154/18790/161330/...` and then
`142896` with a literal negative `i16` length (`0x80ab`), spinning in the FNV loop. On
stock, 111 493 `0x56b7c` hits never include those pcs; the first hits are `pc=211919`
(second program) and the producer-range lengths are positive. The producer path diverges
**before its first selector**, so the next target is the Java model, not the selector.
See [SESSION_2026-11-20_195444_PHASE_D.md](SESSION_2026-11-20_195444_PHASE_D.md).

## 26.25.0 / 197500 update (2026-11-25)

Play 197500 is a new PairIP build: `libpairipcore` 608 192 B, **84.2 % different** from
195444, `executeVM` at `0x6986c`, `JNI_OnLoad` at `0x87eac`. `libsqliteJni` keeps the
identical shell/RX layout (`RX PT_LOAD 0x48778+0xb46f8`, encrypted block
`0x48778..0x54f28`). The **Play-installed, licensed** stock on the Genymotion SaaS
a14 arm64 instance logs `License check succeeded.`, reaches Home, and loads
`libsqliteJni` naturally (no Frida/ptrace), so the RX dump is a plain root
`/proc/<pid>/mem` read: **50 890 B / 231 ranges**, stable across four passes;
`libpairipcore` and the controls diff 0. Pack: `pairip-decrypt/197500/`, SHA-256
`6ea3e52a…`. The decrypted RX is **byte-identical** to the 195444 `rx.bin`
(`6b6195af…`) — for 195444→197500 the PairIP plaintext is build-independent and only
the ciphertext/data outside the RX are per-build. Full report:
[SESSION_2026-11-25_197500_RX_DUMP.md](SESSION_2026-11-25_197500_RX_DUMP.md).

**Morphe B E2E (2026-11-25):** the pack is selected and spliced
(`Morphe B PairIP: host versionCode=197500`, `splice lib/arm64-v8a/libsqliteJni.so`,
split entry SHA-256 `6ea3e52a…`), but the clone dies at **`libpairipcore.so+0x8b124`**
(`SIGSEGV`, `ldr x8,[x20,#0x408]`, corrupted `x20`) about 2 s in, before `libsqliteJni`
is loaded. A no-pack control crashes **register-for-register identically**, so the pack
is not the blocker; the 197500 clone is blocked by the PairIP startup VM / clone
identity (the 195444 `+0x6ef60` class). Double-decrypt remains untested. Full report:
[SESSION_2026-11-25_197500_MORPHEB_E2E.md](SESSION_2026-11-25_197500_MORPHEB_E2E.md).

**VM selector decode (2026-11-25):** the `+0x8b124` crash is a VM scratch-slot selector
problem, not a table corruption. Stock selects `w11=0x27cbc`/`0x4e117` (valid object
`0xb400007bbf9d5990`); the clone selects `w11=0x33cf3` once, whose slot holds the same
hash the stock table has there (`0xe2f2e617cdfb5051`). A no-LSPatch/no-module clone and
a no-DEX-stubs clone both still crash at `0x33cf3`, so the module/LSPatch and the
Morphe B integrity stubs are ruled out; the **clone identity** changes the VM hash. A
runtime table-entry copy is overwritten, and a native selector remap `0x33cf3→0x4e117`
executes (`x11=0x4e117`) but the `0x4e117` slot is also scratch and held a hash at that
instant. The next step is the 195444-style program-buffer/scratch diff at the first
divergence (`0x27cbc` vs `0x4e117`) to identify the identity input. Full report:
[SESSION_2026-11-25_197500_VM_SELECTOR.md](SESSION_2026-11-25_197500_VM_SELECTOR.md).

**Program-buffer diff (same day):** the 197500 startup asset is
`assets/t0egBZtxar30wj6o` (452,278 B; `VmDecryptor` is a no-op); the call-site `x10` is
the program buffer and `x20=0x6e6b6` its length. Stock's buffer at the first hit differs
from the asset in 318 B/51 ranges (first selector `0x27cbc` = pointer, plus
`/proc/self/fd/66` at `0x36ea8`); the clone's buffer has **`/proc/self/fd/65`** at the
same offset (559 B/159 ranges vs stock). The fd path is a runtime/JNI value (not a
`libpairipcore` constant): the stock base-APK fd is 66, the clone's 65. **fd-shift test
(same day):** the gated lab shim (`gpp.pairipLabFdShift`, default false) opened fd 65;
the LSPatch/module adds fds, so the clone's base-APK fd became **68** (no-shim control
67), not 66. Nevertheless the shim **restored the stock's first phase** (`0x27cbc`
exactly 58 hits) and the main `0x4e117` phase; the final `0x33cf3` persists in both
clones and both crash at `+0x8b124` (`x2=e2f2e617cdfb5051`). The fd/runtime-fd state is
a real first-phase identity input, but the final selector needs another input. **Same-
instant diff (same day):** with the 197500 ctx/state scan the clone's last common pc is
**161981** (stock positions 1366/1416; clone 284/286); the clone's final bad hit is pc
62665, which stock never reaches. The pc-161981 buffers differ in 224 B/51 ranges: fd
slot `0x36ea8` (`66` vs `68`), two more fd strings (`/proc/self/fd/69` vs hashes), and
`01 00 00 00` check-result-like slots vs hashes. DEX-stub controls
(`LicenseClient.checkLicense` → `FULL_CHECK_OK`; `SignatureCheck.verifySignatureMatches`
→ `true`) were applied (`stubs=3`) but the clone still crashes at `+0x8b124`,
`w11=0x33cf3`, `x2=e2f2e617cdfb5051`; the `01` slots are not those. Remaining: the
native APK signature read, the fd set, and the package/path.

**pairipfix port + picarica strip (2026-11-26):** all four pairipfix hook groups were
ported (`SignatureCheck`, `LicenseClient`, `LicenseActivity`,
`LicenseResponseHelper`) and tested with the stock `libpairipcore` and the
`libsqliteJni`-only pack, DEX stubs disabled. The clone still crashes at `+0x8b124`;
the Java hooks are not the native VM input. The picarica `StartupLauncher.launch` stub
plus a 197500 stock string-bag seed (95 classes / 2,145 fields) gets past PairIP
startup, Firebase, and IMG.LY, but the feature VM is required for the activity
lifecycle; stubbing `VMRunner.invoke` gives `SuperNotCalledException` and a native null
crash. The pack also loads `libsqliteJni` (`sqlite3MallocZero` reaches a null call);
the no-pack stock lib SIGILLs in the encrypted RX, so the root fix is the startup-program
`/proc/self/status` parser/EOF branch (or a protected-lib decrypt patch). The 179451
pre-PairIP base gives the original `HomeActivity.onCreate` / `ProxyBillingActivity.onCreate`;
a minimal `super.onCreate` DEX patch removes the `SuperNotCalledException` on both the
A2 Lite and the Mi Note 2. The remaining blocker was the hidden `libsqliteJni` `DT_INIT`
trampoline at `0x11c000`, which calls `ExecuteProgram` for both the RX decrypt and the
hidden GOT patch (`DT_INIT=0` crashes at `pc=0x4000`). **Resolved:** the pre-PairIP
179451 `libsqliteJni` (no `DT_INIT`, no hidden segment, no `ExecuteProgram`) is
JNI-compatible and boots the 197500 clone; `pairip-decrypt/197500` now uses it as the
shim (the 197500 RX dump is preserved as `libsqliteJni.rxpack.so`). The clone boots
(`init_ok`) on the A2 Lite, Mi Note 2, and gmsaas; the minimal de-virtualization leaves
the Home UI blank, so the full 179451 `onCreate` body transplant is the next step. Full
report:
[SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md](SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md).

**Same-package control (2026-11-26, final):** the last identity input — the clone
package/path — was tested with a single-variable A/B: the same Morphe B build installed
under the **stock** package `com.grindrapp.android` on a device with no stock app, stock
path shape and `installerPackageName=com.android.vending`. The crash is
**register-for-register identical** at `+0x8b124` (`w11=0x33cf3`,
`x2=x20=0xe2f2e617cdfb5051`). The byte-identical Play-signed stock APK on the same device
completes the startup VM and loads both PairIP natives. **The VM input is the installed
APK file (content/signature), not the environment**: package, path, cmdline/comm,
installer, fd and maps are ruled out, closing the environment-spoofing class. The 179451
`onCreate` body transplant is also infeasible (fields/types are fully re-obfuscated:
`n9a R`/`xd8 k0`/`xi1 v0` vs `xc00 R`/`wya k0`/`ex1 g0`). Remaining paths: patch the VM
check per build, or don't modify the APK (rooted Vector/Alloy; a virtual-container host
for rootless). Full report:
[SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md](SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md) §10.

**Maps sanitizer breakthrough (2026-11-26, final):** the crash trigger is **Vector
3112's in-memory module dex**, not the device. On gmsaas (kernel 6.1) Vector **3080**
runs the stock 197500 APK + Alloy module with the VM completing (`init_ok` 434 ms,
7/7/14/1/0). Installing the A2 Lite's Vector **3112** on the same instance reproduces the
crash exactly (`+0x8b124`, `x2=x20=e2f2e617cdfb5051`). Vector 3080 file-maps the module
APK; 3112 loads 77.58 MiB of module dex as anonymous `[anon:dalvik-DEX data]` plus LSPlant
memfd trampolines. The VM reads `/proc/self/maps` (3×), `/proc/self/status`, `map_files`,
`comm`/`cmdline`/`attr/current`/`task` (LOG mode). The seccomp maps sanitizer
(`dropped=14 merged=10`) **prevents the SIGSEGV** and keeps the process alive, but the UI
is blank and the VM loops on maps; the supervisor then hangs in `__seccomp_filter`.
Remaining: fix the supervisor, sanitize `/proc/self/status`, re-test stock+Vector 3112 and
the clone. Seccomp user-notif needs Linux ≥ 5.0 (phones are 4.9/4.4; gmsaas is 6.1).
Full report:
[SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md](SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md) §11.

**Sanitizer getdents64 closure (2026-11-26, follow-up):** the sanitizer now also traps
`getdents64`. `/proc/self/map_files` is filtered to the sanitized ranges, `/proc/<pid>/task`
hides the supervisor + watchdog tids, and the served `/proc/<pid>/status` `Threads` matches
the visible task count. Host test `PASS failures=0`
(`tmp-grid-lab/pairip-197500/seccomp-test/`); device run (LOG then SANITIZE, stock + Vector
3112) still pending. Full report:
[SESSION_2026-11-26_197500_GETDENTS64.md](SESSION_2026-11-26_197500_GETDENTS64.md).

**APK-read trace + 1-byte oracle (2026-11-27):** the LOG mode now traces `pread64`/`mmap`/
`fstat` on `.apk` fds. On stock + Vector 3080 the VM reads the program asset
`assets/t0egBZtxar30wj6o` with one `pread64` (`len=452278`, FNV `c264fe9311e7aa6d`, verified)
and the APK tail, never the whole file. The 1-byte oracle on the A2 Lite: an inert local
header / resource byte and an ELF `e_ident` padding byte **pass**, a `.text` NOP byte
**crashes** at `+0x8b124`. So the VM hashes `libpairipcore.so` `.text` but not the base APK
content; static `.text` patches are detected, and the open road is a runtime in-memory VM
program patch (or a static program-asset patch if the asset is not hashed). Full report:
[SESSION_2026-11-27_197500_APK_ORACLE_TRACE.md](SESSION_2026-11-27_197500_APK_ORACLE_TRACE.md).

**P2.1 VM branch discovery (2026-11-30, negative):** full pc-write traces and an opcode-id
trace on the real clone and on Play-signed stock show that `state+0xC` is an **operand
cursor**, not an instruction pointer, and that the opcode executed at a cursor is **runtime
state**: 40 cursors run different opcodes on the two sides (`168589`: clone 79, stock 33) and
the streams share no run of ≥7 dispatches. The last common cursor `203513` runs the same oid
(76) but takes different successors (clone `386938` → tamper, stock `226255` → success); the
condition is a VM register (check slots `0x15cf0`/`0x18951`/`0x61e58` hashes vs `1`), and a
probe patch of those slots at the branch did not flip it. No differing opcode id/key exists
to force, and there is no spin/timeout loop (the earlier hot runs were operand-cursor
repeats), so no viable runtime hook. The producer trace closes the path: the clone's check
slots are byte-equal to the asset (never written; a pre-resume watch on `prog+0x15cf0` fired
zero times), while Play stock writes `1`/`0x1a008d` — the branch consumes the **absence of the
native signature/package result**. The 197500 fixed-offset pack is **closed**; rootless 197500
needs the package identity (closed) or a native VM patch. Candidate `443126 04 00→08 00`
applied but the crash was identical. Full report:
[SESSION_2026-11-30_P21_VM_BRANCH.md](SESSION_2026-11-30_P21_VM_BRANCH.md).

## Quick links

| Item | Path |
|------|------|
| Bypass code (diagnostic) | `app/src/module/java/com/gpp/hooks/PairIpEarlyBypass.kt` |
| Stub SO | `native/pairip-stub/` |
| Inventory script | `scripts/pairip_inventory.py` |
| Control success (no PairIP) | Experiment log § B2 — Grindr 26.16.1 / 179451 |
