# PairIP lab wiki — Grindr 26.19 + Alloy/Vector

Canonical write-up of the Alloy PairIP campaign (successes, failures, confounds) so the work is reusable.

## Read order

1. **[TOMBSTONE.md](TOMBSTONE.md)** — Alloy runtime path closed  
2. **[MORPHE_B_DECRYPT.md](MORPHE_B_DECRYPT.md)** — phase-1 static decrypt (natives + integrity stubs)  
3. **[LAB_STARTUP_STUB.md](LAB_STARTUP_STUB.md)** — lab-only `StartupLauncher.launch` diagnostic  
4. **[PHASE2_194910.md](PHASE2_194910.md)** — phase 2: 194910 pack validated, clone crash isolated to the LSPatch embed runtime  
5. **[../lspatch-loader-vm.md](../lspatch-loader-vm.md)** — phase 3 (Track F): loader `sourceDir` patch + PairIP VM init RE  
6. **[EXPERIMENT_LOG.md](EXPERIMENT_LOG.md)** — full matrix v1–v11, lab hygiene, repro  
7. **[tombstone_20_sigill_summary.md](tombstone_20_sigill_summary.md)** — condensed crash  
8. **[tombstone_20_sigill.txt](tombstone_20_sigill.txt)** — raw Android tombstone  
9. **[ADR 0009](../../adr/0009-pairip-static-decrypt.md)** — decision + pack layout  
10. **[ADR 0007](../../adr/0007-morphe-b-bytecodepatch.md)** - bytecode rewrite scaffold  

## One-paragraph verdict

On Play **26.19.0 / 185656**, Vector injection breaks real PairIP; stubbing PairIP reaches `init_ok` then **SIGILL inside `libsqliteJni!JNI_OnLoad`** (encrypted native). Alloy runtime bypass is **tombstoned**. Use non-PairIP hosts for Alloy green; use **Morphe B static decrypt** for PairIP Play.

## 26.23.0 / 194910 update (2026-11-09)

Stock 194910 crashes on the x86_64 API 36 emulator with **SIGSEGV in `split_config.arm64_v8a.apk!libpairipcore.so`** before the login screen; the clone inherits the same crash. This is a host/PairIP native issue, not a Grindr++ hook issue.

On the real ARM64 lab device (Mi A2 lite, LineageOS 22 / Android 15, rooted), the **Play Store install** of 194910 (original signature `823f5a17c33b16b4775480b31607e7df35d67af8`, installer `com.android.vending`) launches and logs in. `libsqliteJni.so` is not loaded by the login/home flow; it is loaded by the AndroidX bundled SQLite driver. Triggering `Runtime.loadLibrary0(appClassLoader, "sqliteJni")` through Frida (lab only) mapped the decrypted RX from `split_config.arm64_v8a.apk` at file offset `0x1578000` (two contiguous r-x maps, `0xb5000` total). `scripts/pairip_dump_natives.py` spliced it into `pairip-decrypt/194910/libsqliteJni.so` at `0x48778` (`RX@JNI-ish ff0301d1fd7b03a9…`, valid AArch64). The pack is committed; Morphe B now applies it instead of reporting `pairip-static-decrypt` deferred.

The emulator remains unsuitable for PairIP native work; use the ARM64 device for dump and clone validation.

## Phase 2 (2026-11-10) — pack validated, clone blocker narrowed

Full report: **[PHASE2_194910.md](PHASE2_194910.md)**.

- Stock in-memory dump (`scripts/pairip_dump_libs.py`) confirms the pack: `libsqliteJni` differs from
  disk in exactly `0x48778..0x54f28` (50 923 bytes / 193 ranges) and `libpairipcore` is **identical**
  on disk and in memory (`diff=0`).
- The clone still dies at `libpairipcore.so+0x470f4` (SIGSEGV, fault `0x005f5e3333841dda`) **before**
  any Java PairIP log. Re-tested with stock origin APK, stock encrypted `libsqliteJni`, and a faked
  Play certificate: identical crash. → Morphe B (splice + DEX stubs) is **not** the trigger; the
  LSPatch embed runtime is.
- 187695 / 26.20.0 shows the same crash at the same `libpairipcore` map offset (`0x140d000`) → generic
  PairIP-vs-LSPatch issue, not a 194910 regression.

## Quick links

| Item | Path |
|------|------|
| Bypass code (diagnostic) | `app/src/module/java/com/gpp/hooks/PairIpEarlyBypass.kt` |
| Stub SO | `native/pairip-stub/` |
| Inventory script | `scripts/pairip_inventory.py` |
| DBG session lines | [debug-9ee712.log](debug-9ee712.log) |
| Control success (no PairIP) | Experiment log § B2 — Grindr 26.16.1 / 179451 |
