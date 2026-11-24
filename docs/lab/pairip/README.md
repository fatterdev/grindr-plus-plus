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

## Quick links

| Item | Path |
|------|------|
| Bypass code (diagnostic) | `app/src/module/java/com/gpp/hooks/PairIpEarlyBypass.kt` |
| Stub SO | `native/pairip-stub/` |
| Inventory script | `scripts/pairip_inventory.py` |
| Control success (no PairIP) | Experiment log § B2 — Grindr 26.16.1 / 179451 |
