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

#### 2026-11-26 - seccomp sanitizer: getdents64 map_files/task closure

- The 197500 VM reads `/proc/self/maps`, `/proc/self/status`,
  `/proc/self/map_files` and `/proc/<pid>/task` + per-thread `comm`. The first
  sanitizer served maps/status only; the directory listings still exposed the
  injected ranges and the helper thread.
- `libgpp_pairip_seccomp.so` now traps `getdents64`: map_files entries are
  kept only when their range is in the sanitized maps view; task entries for
  the supervisor/watchdog tids are dropped; status `Threads` is patched to the
  visible count. LOG mode logs the directory listings without filtering.
- Host test (`tmp-grid-lab/pairip-197500/seccomp-test/`) is green; the Alloy
  sanitizer APK is built. Device run (stock 197500 + Vector 3112, gmsaas) is
  the next step. Details:
  [SESSION_2026-11-26_197500_GETDENTS64.md](SESSION_2026-11-26_197500_GETDENTS64.md).

#### 2026-11-27 - APK-read trace + 1-byte oracle: the VM hashes libpairipcore .text

- LOG mode extended with `pread64`/`mmap`/`fstat` tracing on `.apk` fds. On
  stock 197500 + Vector 3080 the VM reads the program asset
  `assets/t0egBZtxar30wj6o` with one `pread64` (off 12429448, len 452278,
  FNV-1a 64 `c264fe9311e7aa6d`, verified on the host) and the APK tail
  (signing block/central directory); no whole-file APK read.
- 1-byte oracle on the A2 Lite stock app (on-disk base/split replacement):
  local-header extra, unused resource and ELF `e_ident` padding bytes pass;
  a `.text` NOP byte (vaddr 0x1a71c, after `ret`) crashes at `+0x8b124`.
  The VM hashes `libpairipcore.so` `.text`, not the base APK content.
- DEX test hit ART's oat SHA-1 check (not the VM); the DEX content check
  remains unconfirmed. The next roads are a runtime in-memory VM program
  patch or a static program-asset patch (asset hash untested).
- Details: [SESSION_2026-11-27_197500_APK_ORACLE_TRACE.md](SESSION_2026-11-27_197500_APK_ORACLE_TRACE.md).

#### 2026-11-27 (later) - asset not hashed, maps sanitizer green, pre-5.0 trap, 161981 remaining

- Asset oracle, cross-device (A2 Lite + MI Note 2): two single-byte changes in
  inert regions (asset offsets 377229 and 205316) pass; the V5 `.text` NOP still
  crashes at `+0x8b124`. The VM program asset is **not** whole-file hashed; a
  static asset patch is viable for inert data regions only. The code-region
  hash is not excluded.
- Offline harness: reproduces `+0x8b124`; the real `executeVM` context is
  `null`; the JVM model reaches the stock selector phases and the 83532 loop
  but never pc 161981; no static program-byte patch. The `0x33cf3` slot patch
  avoids the crash but loops at EOF.
- Runtime hook: `VmDecryptor.decrypt` AFTER / `executeVM` BEFORE, pack +
  `GppVmPatch`; inert patch applied once on Vector 3080; LSPatch real-VM clone
  timing OK. The functional offset is still missing.
- Real-VM clone object diff: `0x3623c` is a map_files template; the real input
  is `0x40fb3`, the parsed maps table (0x42 stock vs 0x44 clone).
- Maps sanitizer: **green on gmsaas Android 14 + Vector 3112** (`rules=0x183`,
  no `+0x8b124`, license OK, populated Home); 3080 control green. The phone
  kernels 4.4.302/4.9.337 lack seccomp user-notif.
- Pre-5.0 `SECCOMP_RET_TRAP` backend works; the fork-child filter blocked
  `rt_sigreturn`; K traps only `prctl(PR_SET_SECCOMP)` and the child exits 0.
  The parent still hits `+0x8b124` after map_files 102 + `/dev/urandom`: the
  remaining blocker is the **161981 APK/asset branch**.
- L: TRACE viable on 4.4/4.9; privileged attach yes; untrusted conditional
  (`PR_SET_DUMPABLE`, hidepid=2, non-dumpable clone); ARM64
  `NT_ARM_SYSTEM_CALL` skip; child filter skipped; tracer 0 VMA, helper thread
  +2; status leak `/proc/<pid>/task/<tid>/status`; table 0x42 not measured.
  TRACE is a backend, not a fix for 161981.
- M: 161981 is a consumer/detector, not the decision point. No sanitizer data
  rule (`MAPFILES`/`NEEDLES`/`LIBPATH`/`STOCKFD`/`STOCKVMA`/`SELFAPK`) flips it;
  the clone reaches 161981 from a different predecessor; the handler invalidates
  the maps table. New root cause candidate: clone maps the extracted lib vs
  stock mapping the split APK.
- `extractNativeLibs=false` + stock-exact offset (negative): the flag is real
  (`nativeloader` maps `libpairipcore.so` from the split), and a de-linked split
  puts the lib at the stock `0x140c000` with the map_files link to the clone
  split; the clone still dies at the same `0xe2f2e617cdfb5459` asset-trap
  SIGSEGV. Mapping shape is not the 161981 discriminator. The stock phone passes
  the native VM (loads `libsqliteJni`) and dies only after the licensing request;
  the clone dies earlier at 161981. gmsaas clone test: **FAIL, clone-specific**
  — Play-licensed stock green, clone 5/5 at the same 161981 SIGSEGV before any
  license check; mapping + sanitizer are necessary but not sufficient. Next: the
  earlier VM branch (208958 vs 83532), runtime program-buffer patch.
- Next: gmsaas clone PASS/FAIL; if FAIL, stop sanitizer-rule iteration and
  choose a Morphe B native patch or stock + Vector only. >=5.0 productization
  is still the main path.
- Handoff: [HANDOFF_2026-11-27_197500_NEXT.md](HANDOFF_2026-11-27_197500_NEXT.md).
  Graph/probabilities: `tmp-grid-lab/pairip-197500/ATTEMPT_GRAPH.md`.

### 2026-11-28 — donor lib + re-signed stock (identity closed)

- **Donor lib FAIL:** `libpairipcore.so` loaded from the Play-signed stock split
  (`Runtime.loadLibrary0` → `nativeLoad`, origin classloader `clns-8`; lab flag
  `gpp.pairipLabDonorLib`); tombstone maps `r-x 140c000 …/com.grindrapp.android-…/split_config.arm64_v8a.apk`;
  same 161981 SIGSEGV (`0xe2f2e617cdfb5459`). The lib backing APK is not the
  check.
- **Re-signed stock FAIL — signature:** Play stock content/package, no LSPatch,
  Manager lab key → same 161981; Play-signed stock on the same gmsaas instance
  passes the native VM (`SignatureCheck ok`, `LicenseClient`, `VM exiting 0`).
  The **re-signed base APK (signature/signing block)** is the discriminator;
  package/path/fd/wrapper/mapping/split signature are ruled out.
- Rootless clone is definitively blocked by the clone identity (signature).
  Remaining rootless: per-version VM program/interpreter patch (Morphe B) or the
  pairipfix/StartupLauncher stub. Stock + Vector (>=5.0) unaffected.
- Doc: [SESSION_2026-11-28_197500_DONOR_RESIGN.md](SESSION_2026-11-28_197500_DONOR_RESIGN.md).

### 2026-11-29 - Phase 1 close: kernel <5 negative + settings matrix (P1.5/P1.8)

- **Kernel <5 negative PASS (A2 Lite 4.9.337, alloy 6BE9E9FB...):**
  `GppSeccomp: mapsan rules=0x183 backend=unsupported kernel<5 reason=no_new_listener`,
  `GppEngine: status=unsupported backend=unsupported`; status file
  `{"status":"unsupported","backend":"unsupported"}`; Manager row
  **unsupported**. The stock app then hits the known 161981 path: on kernel <5
  the engine correctly does not install. DenyList restored; stock/`.plus` intact.
- **Settings matrix PASS (gmsaas 6.1.57, stock + Vector):** pack 197500
  `rules=0x183 backend=usernotif`, `filter installed`, `status=installed`,
  `init_ok`, license OK; engine row **applied**; hook notes
  skipped/partial truthful; Chat indicators ON/OFF/restart cycle truthful;
  Vector modding OFF = stock (0 module lines), ON = engine applied again;
  Command Prefix round-trip. Hook summary baseline
  `enabled=7 partial=7 skipped=14 disabled=1 failed=0`.
- **F1 fixed (HIGH):** the Alloy Manager's libxposed bridge treated the Kotlin
  `object` as Java statics -> `null receiver`, `Vector: unavailable`,
  hot-reload dead. The façade now reads `INSTANCE` and invokes the members on
  it (`getStatusLine` instead of the private field).
- **F2 fixed (MEDIUM):** the engine row showed a stale `applied` when
  `Modding active` was off. The status JSON now carries `pid`; the Manager
  checks kernel `unsupported` first (capability, not liveness), then gates
  `applied` on modding state, host liveness and pid match
  (`disabled`/`not running` otherwise). Final alloy `598033C0...`.
- **F3 fixed (LOW):** `ButtonSetting` has a label; the hot-reload action is
  **Reload**.
- **P1.7 truthfulness:** hook runtime states are stamped with the host
  `versionCode`; stale states from a previous Grindr build are not shown as
  current; ON-without-status shows `not running`; intent != achieved shows
  `restart Grindr to apply`.
- **F4:** the reference recipe currently ships Vector 3080; the disposable
  instance was swapped to 3112 for the final >=5.0 re-verify. **F5:** bundled
  News version text is cosmetic.
- Docs: [SESSION_2026-11-29_GE5_P15_P18.md](SESSION_2026-11-29_GE5_P15_P18.md),
  [PLAN_2026-11-29_PHASE2_VM_PATCH.md](PLAN_2026-11-29_PHASE2_VM_PATCH.md).
  No commits.

### 2026-11-30 - rootless APK identity: signing-block substitutions negative

- Kernel >=5 reference (gmsaas 6.1.57): the clone's APK reads are on the
  LSPatch **origin** and splits; a seccomp APK-tail redirect (new lab rule)
  fires but breaks `ApkAssets` resource loading (stock central directory does
  not match the origin file), so the rule was reverted.
- Play signing-block substitution on the installed **base**, **arm64 split**,
  **xxhdpi split**, and the **origin** (stock base), individually and together:
  every run still dies at `libpairipcore+0x8b124` / pc 161981 with the identical
  registers. The VM does **not** read the APK signing blocks; the installed
  package identity (re-signed package / signature-derived state) remains the
  discriminator, as concluded on 2026-11-28.
- Kernel >=5 paves the **rooted** stock+Vector engine, not the rootless clone.
  Remaining rootless route: per-version VM program patch (Phase 2 P2.1); the
  working alternatives are the 179451 rootless clone and 197500 stock+Vector.
- Doc: [SESSION_2026-11-30_ROOTLESS_APK_SIG.md](SESSION_2026-11-30_ROOTLESS_APK_SIG.md).

### 2026-11-30 - P2.1 VM branch discovery: negative, opcode is runtime state

- Full pc-write traces captured on the real clone (MI Note 2, K payload) and on
  Play-signed stock (same phone, new stop condition: stock maps
  `libpairipcore` from `r-xp 0140c000 … split_config.arm64_v8a.apk`). The
  `state+0xC` field is an **operand cursor**; the dispatch write (`ip=0x69edc`)
  is the instruction stream. The old anchors `161981/208958/83532` are loop
  bodies/cursors, not the branch; the clone's fatal tail is
  `322453 → 322521 → 229105 → 229113 → 369084 → 443126 → 62665`.
- Decisive: cursor `203513` is decoded by `0x570xx` on the clone (→ `73804`,
  tamper) and by `0x61cxx` on stock (→ `226247`, success). The opcode id is
  runtime state (`[sp+0x44]`), so the same program byte has no fixed meaning;
  a fixed-offset pack byte cannot be shown to flip the branch.
- Candidate A (`443126 04 00→08 00`, fatal record) applied
  (`applied=1 offset=443126`), crash identical → negative. Clone runs 129,868
  dispatch entries with spin/timeout loops (`199112 ×228`, `304055 ×91`, …) vs
  stock 12,901 ending at `pc=0`.
- Next: opcode-id trace (fix the emulator dispatch hook or perf-break
  `0x6997C`), timeout-loop instrumentation, record decode with the
  `pairip.exe` key (`0x4b81f`). Device payload/pack restored; no commits.
- Doc: [SESSION_2026-11-30_P21_VM_BRANCH.md](SESSION_2026-11-30_P21_VM_BRANCH.md).

### 2026-11-30 - P2.1 opcode-id trace: no viable runtime hook, data-dependent branch

- Built the opcode-id trace on the real clone and Play-signed stock (probe
  `DISP` line: `(pc, [sp+0x44] oid, w20)` at every dispatch; clone 13,363,
  stock 15,966). The two instruction streams share **no run of >=7
  dispatches**; 40 cursors run **different opcodes** (e.g. `168589`: clone 79,
  stock 33) -> the opcode id is runtime state, not a static byte.
- Last common cursor `203513` runs the **same** oid (76) on both sides but
  takes different successors (clone `386938` -> tamper, stock `226255` ->
  success). The program buffer at `203513` is identical around the branch; the
  condition is a VM register (check slots `0x15cf0`/`0x18951`/`0x61e58` =
  hashes/0 vs `1`). Patching those slots at the branch via the probe
  (`DWPATCH pc=203513` x3) did not flip it (race).
- Verdict: no differing opcode id/key to force, no spin/timeout loop (earlier
  hot runs were operand-cursor repeats); forcing the branch needs a native
  stack write or `.text` hook (forbidden) or faking the closed signature check.
  Program-pack approach closed for 197500 unless the oid-76 handler/condition
  is decoded. Current clone maps the lib from its split APK (`0x140c000`).
- Doc: [SESSION_2026-11-30_P21_VM_BRANCH.md](SESSION_2026-11-30_P21_VM_BRANCH.md) §8.

### 2026-11-30 - P2.1 producer trace: native check, 197500 pack path closed

- Instrumented `bl 0x6e040` (`0x69968`) and the check slots. `oid=76` at
  `203513` is stable in every run, but it maps to the `0x6e040` **default**
  case (`0x82338`; 145/186 table entries are default), so the semantics are in
  the dispatch-key handler, not the oid case.
- Producer: the clone's `0x15cf0`/`0x18951`/`0x8b81`/`0x17fe0`/`0x1d53d` are
  **byte-equal to the asset** (never written); Play stock writes `1`/`0x1a008d`.
  A pre-resume write watch on `prog+0x15cf0` fired **zero** times on the clone:
  the native check success write never happens.
- Verdict: the branch consumes the absence of the native signature/package
  result; no VM-side constant/record to patch. **197500 program-pack path
  closed**; rootless 197500 needs the package identity (closed) or a native VM
  patch. Device payload/pack restored; no commits.
- Doc: [SESSION_2026-11-30_P21_VM_BRANCH.md](SESSION_2026-11-30_P21_VM_BRANCH.md) §10.

### 2026-12-01 - 197500 stock + Vector + trap + pairipfix on the A2 Lite: SIGSYS

- Pulled the Play 197500 (26.25.0) base + arm64/it/xxhdpi from the MI Note 2
  and installed it on the A2 Lite (Android 15, kernel 4.9.337, Magisk + Vector
  3112). Stock control: `SignatureCheck: Signature check ok`, `LicenseClient`,
  `LicenseActivity` (license absent), no SIGSEGV/SIGSYS.
- Built the Alloy lab module with `-Pgpp.pairipLabPairipfix=true
  -Pgpp.pairipLabPairipfixStock=true` (new stock-package flag) and the seccomp
  `.so` with `-Pre5Trap` (`-DGPP_ENABLE_PRE_5_TRAP=1`). The trap backend
  installs (`backend=trap`, rules `0x183`), the maps/status sanitizer serves
  the VM (`dropped=3`), the fork child exits 0, and all four pairipfix groups
  apply 4/4 (`licenseCheckState=FULL_CHECK_OK`).
- The process still dies ~0.5-1.3 s after the hooks with
  `Zygote: ... exited due to signal 31`. Strace: map_files -> `/dev/urandom`
  -> the known `0xe2f2e617cdfb5459` (161981) canary SIGSEGV ->
  `rt_sigaction(SIGSEGV, NULL)` -> fatal SIGSYS on the next trapped
  `openat("/proc/<pid>/comm")`; the real `SigCgt` clears SIGSYS at death. The
  VM's anti-tamper resets the SIGSYS disposition; the trap backend cannot pass
  the final check. Variants (rules `0x182`, no `rt_sigaction` trap, NNP fake,
  pairipfix off) all still SIGSYS.
- Verdict: **197500 stock + Vector is not green on kernel 4.9**; the green
  reference remains kernel >= 5 + user-notif (gmsaas 6.1). The fallback
  **179451 / 26.16.1** LSPatch clone is green on the A2 Lite and on the
  Motorola Razr 50 Ultra (Android 17, rootless): `LoginActivity`, mapping pack
  179451, bridge, 19 hooks enabled / 0 failed.
- Device: A2 Lite stock restored to the normal `LicenseActivity` (Alloy
  disabled/unscoped); clone + Manager installed; product `.so` restored
  (`F710AC16…`); MI Note 2/P30 untouched; no commits.
- Doc: [SESSION_2026-12-01_197500_A2LITE_TRAP.md](SESSION_2026-12-01_197500_A2LITE_TRAP.md).
