# PairIP experiment log — Alloy + Vector on Grindr Play 26.19

**Status: TOMBSTONED** for Alloy *runtime* neutralization.  
**Do not** open `pairip-v12+` Alloy hook loops. Next work is Morphe B static decrypt ([ADR 0009](../../adr/0009-pairip-static-decrypt.md)).

| | |
|--|--|
| Host | Grindr Play **26.19.0** / `versionCode` **185656** (splits: base + arm64 + it + xxhdpi) |
| Module | `com.gpp.alloy` (Vector / libxposed API 102) |
| Device | rooted ARM64 lab device, Magisk + Zygisk Vector |
| Dates | 2026-10-08 |
| Mapping pack | `185656` loads (`hasPack=true`) |
| Control | Non-PairIP **26.16.1 / 179451**: StatusDialog + profile details E2E **PASS** (same Alloy stack) |

Artifacts: [README](README.md) · [tombstone summary](tombstone_20_sigill_summary.md) · stub `native/pairip-stub/` · code `PairIpEarlyBypass.kt`

---

## Lab hygiene (required for fair runs)

| Issue | Symptom | Mitigation |
|-------|---------|------------|
| LMK | Process dies with no Java FATAL; RSS ~410 MB; zram full | `gpp_swap` 512 MB under `/data/local/tmp` before launch; kill heavy apps |
| Autofill | Blocks unattended login | `settings put secure autofill_service null` for lab |
| Magisk | `VectorModToggle` `cliReady=false` | Magisk policy **allow (2)** for `com.gpp.alloy` |
| Play updates | Device bumps back to 26.19 | Pin / freeze store for non-PairIP A/B tests |

---

## What PairIP looks like on 185656

Confirmed on-device APK inventory:

- Java: `com.pairip.VMRunner`, `StartupLauncher`, `SignatureCheck`, `LicenseClient`, …
- Native: `lib/arm64-v8a/libpairipcore.so` (~577 KiB) in `split_config.arm64_v8a.apk`
- Also: `libsqliteJni.so` (~1.3 MiB) — **final crash site under stub**
- Opaque asset (VM blob candidate): `assets/tuE0pIDMxkU399iZ` (~256 KiB) in `base.apk`
- Helper: `python scripts/pairip_inventory.py <apk|extracted-dir>`

Stock (no Vector) launches; Alloy scoped + Vector injects → PairIP path diverges immediately.

---

## Experiment matrix

Legend: **PASS** partial progress · **FAIL** blocked · **CONFOUND** not PairIP logic

### Baseline

| ID | Setup | Result | Notes |
|----|--------|--------|-------|
| B0 | Stock Grindr 26.19, Alloy disabled | PASS | App runs; PairIP present |
| B1 | Alloy + Vector, no PairIP bypass | FAIL | Native PairIP crash (SIGSEGV / early death) with module injected |
| B2 | Alloy on **26.16.1 / 179451** (no PairIP) | PASS | Hooks/pack E2E for StatusDialog + hidden details; proves Alloy/Vector stack OK |

### Runtime bypass ladder (`PairIpEarlyBypass`)

| Ver | Hypothesis | Technique | Result | Evidence / next |
|-----|------------|-----------|--------|-----------------|
| v1–v5 | Block / stub PairIP Java early | Hook `VMRunner` / block `pairipcore` load; special-call trampolines | FAIL | NPE / incomplete launch; RecordTag / HomeActivity Method-null (queue notes) |
| v6 | Null `Method` trampolines after VM stub | Wire synthetic `onCreate$00x` / `onResume$00x` | PASS (partial) | `wired=5`, pack `hasPack=true` (H30) |
| v7 | String bags null after stub | Observe Firebase Perf / `StringBuilder(null)` | FAIL (expected) | Confirmed StartupLauncher VM also fills strings |
| v8 | Seed critical string bags | Room DB name seed + inbox keys; blank-fill log prefixes; Room `xi4.B` fallback | PASS (partial) | Past Hilt/Room seed (`public_grindr_assignments.db`) |
| v9 | Maybe real `pairipcore` works under Vector | Allow real native | FAIL | **SIGILL `ILL_ILLOPC`** under Vector (anti-tamper) |
| v10 | Intercept `System.loadLibrary` to swap stub | Hook loadLibrary → stub path | FAIL | Breaks split ClassLoader ns: `libsqliteJni` loads via APEX `com_android_art` instead of apk `clns-7` |
| v11 | Redirect only `pairipcore` via `BaseDexClassLoader.findLibrary` | Magisk-pushed stub SO + Java stubs + seeds + null guards | PASS then FAIL | Stub `JNI_OnLoad` OK · sqlite ns **ok** · `init_ok` · then **SIGILL in `libsqliteJni!JNI_OnLoad+12`** |
| v11b | LMK confound | Add swap, free RAM, retest v11 | CONFOUND cleared | Still SIGILL; not LMK. Tombstone `tombstone_20` |

### Final crash (v11) — ground truth

```
signal 4 (SIGILL), code 1 (ILL_ILLOPC)
#00 libsqliteJni.so (JNI_OnLoad+12)   [split_config.arm64_v8a.apk]
#07 wi5.<clinit> → System.loadLibrary
```

- PC bytes look **encrypted / non-instruction** (not a normal JNI_OnLoad prologue).
- Stub `gpp_libpairipcore_stub.so` is mapped; crash is **not** inside the stub.
- Earlier hypothesis “encrypted Java method bodies need `executeVM`” was **too narrow**: at least some **native** `.text` (sqlite JNI) also depends on the real PairIP integrity/decrypt path.

Full dump not kept in repo.

---

## What worked (keep)

1. **Alloy / Vector API 102 entry** loads on Grindr (`GppXposedModule`, META-INF/xposed).
2. **Non-PairIP host** is a valid Alloy lab green path.
3. **Pack 185656** soft-loads on PairIP host (`hasPack=true`) even when many hooks fail later.
4. **findLibrary redirect** (v11) is the only safe way found to swap `pairipcore` without breaking split native namespaces — still insufficient alone.
5. **Trampoline wiring + string seeds + null guards** get past early Java NPEs to `init_ok` — useful if a future static decrypt leaves residual nulls.
6. Lab ops: swap file, Magisk allow, autofill off, DBG reverse.

## What failed (do not retry without new theory)

1. Real `libpairipcore` under Vector (v9) — SIGILL/SIGSEGV.
2. `System.loadLibrary` hooks for stubbing (v10) — split ns breakage.
3. Stub-only `executeVM` / Java PairIP neutralization (v11) — SIGILL in protected native.
4. Treating silent death as PairIP-only without checking LMK (confound).
5. Assuming post-init SIGILL is Java VM bytecode only — tombstone falsifies that.

## Open questions for Morphe B / next owners

1. On **stock** (no Vector), does `libsqliteJni` `.text` at `JNI_OnLoad` match APK bytes or a decrypted in-memory image?
2. Which VM asset(s) PairIP reads for 185656 (`tuE0pIDMxkU399iZ` and others)?
3. Can offline tools (pairipcore-vm research, process dump after `JNI_OnLoad` of real core) produce rewrite recipes for dexlib2 / native?
4. Minimal decrypt set for login + Home vs full asset set?
5. Should Morphe B run PairIP decrypt **before** LSPatch embed (already B→A in ADR 0007)?

---

## Reproduction (tombstone)

```text
# prerequisites: Alloy installed, Vector scope Grindr, Magisk allow,
# stub at /data/local/tmp/gpp_libpairipcore_stub.so, swap optional but recommended

adb shell su -c '/data/adb/modules/zygisk_vector/cli modules enable com.gpp.alloy'
adb logcat -c
adb shell am force-stop com.grindrapp.android
adb shell monkey -p com.grindrapp.android -c android.intent.category.LAUNCHER 1
# wait ~20–25s — expect init_ok then Fatal signal 4
adb shell su -c 'ls -lt /data/tombstones | head'
# pull newest tombstone_*
```

Logcat tag: `GPP-Debug` (`AgentDebugLog`).

---

## Pointers for future developers

| Goal | Start here |
|------|------------|
| Understand closure | [TOMBSTONE.md](TOMBSTONE.md), [ADR 0009](../../adr/0009-pairip-static-decrypt.md) |
| Replay crash | Tombstone + repro above |
| Inventory APK | `scripts/pairip_inventory.py` |
| Static rewrite scaffold | [ADR 0007](../../adr/0007-morphe-b-bytecodepatch.md), `app/src/morphe-b/` |
| Alloy without PairIP | Lab on pre-PairIP Grindr; do not claim Play 26.19 Alloy green |
| Public PairIP background | [pairipcore-vm intro](https://matrixeditor.github.io/pairipcore-vm/introduction.html), [Byteria writeup](https://blog.byterialab.com/reversing-googles-new-vm-based-integrity-protection-pairip/) |

When you learn something new, **append a dated section** below rather than rewriting history.

### Append-only updates

#### 2026-10-08 — Morphe B phase 1

- On-disk `libsqliteJni` `JNI_OnLoad` matches tombstone ciphertext; stock process RX is plaintext AArch64.
- Landed `PairIpStaticDecrypt` + `scripts/pairip_dump_natives.py` + pack `pairip-decrypt/185656/`.
- Next proof: Morphe Install embed with pack staged → Grindr++ clone boot on 185656.

#### 2026-11-18 - 195444 startup VM runs offline; identity hypothesis disproved

- Extended the Unicorn harness (`tmp-grid-lab/pairip-195444/re/emu_run2.py` + `jvm.py`) with a
  Java object model, `strtoull`, `getdents64`, `dl_iterate_phdr` and `fork`/`wait4`.
- The startup program now reaches the device crash point offline: `pc 333663`, `off 94704`,
  `u16 0x029b`, `idx 35988`, seed 57, table 56 entries.
- `off` points at static asset data (never written by the VM) => the index is deterministic.
- 10 runs varying package/path, maps length (1.3 KB -> 85 KB) and content, TracerPid, SDK_INT,
  map_files, fork status and stack frames all give the same `pc`/`off`/`idx`.
- Corrected the JNI table: `GetByteArrayRegion` 200, `ExceptionCheck` 228, `GetObjectRefType` 232.
- Decision: no bypass shipped; 195444 clone stays lab-only. Next: root/ptrace trace of
  `libpairipcore+0x6ecdc` on stock. Details in [PHASE3_195444.md](PHASE3_195444.md) §9.

#### 2026-11-18 (b) - stock-side VM trace without ptrace; exact divergence

- Root sampler `vm_trace.c` reads `/proc/<pid>/mem` (no ptrace, TracerPid stays 0),
  finds the executeVM ctx by signature on the main stack and samples pc/seed at ~200k/s.
- Stock 195444: 47 361 samples, max_pc 430589 (program end), **never** pc 333663.
  Program buffer identical to the asset except 127 scratch bytes -> same program.
- Stock and emulator agree up to pc 297421: stock jumps to 255030, emulator to 106477
  (then trap). Dispatch key 0x791e5321.
- Real maps/status/map_files/module list fed to the emulator: branch unchanged.
- Same-pc (117955) state diff: 60 bytes / 13 slots; small-integer candidates 52760,
  421118, 103970.
- Next: decode the 0x791e5321 interpreter case to learn which slots the branch reads.

#### 2026-11-18 (c) - write-trigger on the branch slots (negative, with correction)

- The five slots read by the branch (28131, 147273, 349278, 320281, 375095) are dynamic
  hashes reused throughout the run; at the branch their u32 values are identical between
  stock and emulator. The earlier "they differ" note was an endianness mistake.
- Patch at the trigger: 320281 alone / 320281+375095 do nothing; 147273 alone flips the
  branch (then UC_ERR_READ_UNMAPPED at 0x5000003c); 147273+349278+320281 flips it into a
  different crash (0x461e4). 147273 is consumed but already correct.
- All program-buffer inputs of the branch match => the remaining difference is VM state
  outside the buffer (executeVM ctx fields or interpreter registers). Next: ctx dump at
  the branch, or decode the 0x791e5321 case.

#### 2026-11-19 - Phase A: leaf `w14` obtained; the divergence is at pc 106477

- `perf_event_open` + `PERF_TYPE_BREAKPOINT` works on the stock at `perf_event_paranoid=3`
  with root; no ptrace, `TracerPid` stays 0.
- SIGSTOP as soon as `libpairipcore.so` appears in the maps (ctx not found => VM not
  started) removes the `JNI_OnLoad` race; attach at `base+0x54f78`, enable, SIGCONT.
- 8402 leaf hits, exactly 1 with candidate `0xc6b56c45` (unique at program offset
  297421): `w14=0x04004004`, `w29=0x6920a`, identical to the emulator. **`w14` does not
  differ.**
- Commit `0x46238` writes `106477` once, identical to the emulator. The stock's normal pc
  sequence is `297419 -> 297421 -> 297459 -> 106477 -> 255030 -> ...`; the old 200k/s
  sampler missed `106477` (~1.8 us) and saw `255030`, hence the wrong "branch successor"
  conclusion.
- The first real divergence was the instruction at pc **106477** (stock `255030`,
  emulator `181479`). It commits via `0x58970` (`w0` = return of `0x5925c`). The writer
  `0x4b620` (`str w21,[x8,x9]`, `prog[43960]`) has `w21=0` on stock and `0xffffffff` in
  the emulator: the case at `0x4b590` tests `(wait_status & 0x7f) == 0`. The harness
  modelled `wait4` with status `0x000b` (SIGSEGV); the stock's child exits with signal 0.
  Fix: `WAIT_STATUS=[0x0000]`. The emulator now commits `255030` (via `0x5cd34`) and
  follows the stock through `255030`.
- Next divergence: pc **268698** (stock `375216`, emulator `238119`), same `0x5925c`
  selector; `prog[9031]` is `0x5b9ae` on stock and `0xffffffff` in the emulator.
- The stock's `prog[9031]` comes from a float copy of `prog[376371]`. The **initial**
  `GetByteArrayRegion` at `libpairipcore+0x69e30` is reached in the emulator and copies the
  asset (`prog[376371]=0x4ea735d7`); a Frida dump on stock confirms the initial Java array is
  the asset. The later `0x5b9ae` is written by a **second, chunked** `GetByteArrayRegion` at
  VM pc 117955 (data write watchpoint on `prog+376371`; source Java heap `0x422f0e00`,
  destination `prog+0x5BE04`, length `0xD386`). The emulator's pc 117955 path is the
  anti-debug/hash handler and does not call it. Next: identify the Java producer of that
  chunk and the VM `do_jni` path at pc 117955.
- The producer is the `assets/jTd97KSECiadTJQ8` VM program: a Frida re-invocation logs
  `executeVM` len **164817** (`jTd97...`) then len **430602** (`Ohq49...`). The source
  array of the pc 117955 copy (`0x422f0e00`, 54150 B, high entropy) was captured in
  `re/w376s.src`; it does not contain `0x5b9ae` directly, so the VM derives it.
  Details: [SESSION_2026-11-19_195444_PHASE_A.md](SESSION_2026-11-19_195444_PHASE_A.md).

#### 2026-11-20 — phase D: same-instant diff at the 117955 cursor; producer diverges early

- **117955 is a cursor, not an instruction** (Phase C); the stock also runs the
  `0x791e5321` handler at base `117899` — an execute breakpoint at `0x34318` hits
  `pc=117955` once on a clean stock startup.
- Same-instant program-buffer comparison at the `117955` cursor: stock `vm13.prog`
  vs emulator `prog-trigger-t117.bin` differ in **60 bytes / 13 ranges**. Four
  ranges are pointers (`173926`, `188134`, `334590`, `389965`: stock
  `0x7cfe3xxxxx`/`0x7d0e37xxxx`, emulator `0x2006xxxx`), three are 64-bit hashes
  (`52760`, `80497`, `188095`), the rest are small scalars. A trigger at the base
  `117899` is byte-identical to the `117955` one, so the diff is entirely upstream
  of the handler.
- The producer `jTd97` does not complete: the emulator reaches `0x56b7c` at
  `89399/38154/18790/161330/131332/60944` and then `142896` with a literal
  `len1=0x80ab` (negative `i16`), spinning in the FNV loop. On stock, 111 493
  `0x56b7c` hits never include those pcs or `142896`; the first hits are
  `pc=211919` (second program) and the producer-range lengths are positive. The
  producer path diverges **before its first selector**.
- Java-model gaps: `File("/proc/self/maps").length()` = `1306` vs stock `227283`;
  six `NewObject(cls=0,mid=0)`; synthetic stack trace. Real `vm8.maps` changes
  later selector pcs but not the first four.
- Clock model ruled out as the first divergence: `clock_gettime` is called from
  libpairipcore's wrappers (`LR 0x2e7b0`/`0x2ee0c`), not the VM opcode at
  `0x43b60`; `--clock-mode real` (base `1795132800`, step `1000` ns) vs `count`
  gives a byte-identical `117955` buffer and the same producer `SEL56` pcs.
- Next: trigger at base `117899`, trace the stock producer pc sequence
  (`vm_trace2` with SIGSTOP before the VM), then fix the Java model.
  Details: [SESSION_2026-11-20_195444_PHASE_D.md](SESSION_2026-11-20_195444_PHASE_D.md).
