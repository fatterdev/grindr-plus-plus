# 195444 — lab recipe and work plan for the next session

- **Goal:** determine the stock's `w14` (decoded operand) at the leaf `0x54ef0`, or prove
  it cannot be obtained non-invasively, then decide: patch/model, or close the block.
- **Precondition:** read `SESSION_2026-11-18_195444.md` and
  `tmp-grid-lab/pairip-195444/re/VM_DECRYPT_195444_ADDENDUM.md` §8.
- **Time box:** 2–3 h. Stop and report at the box.

## 0. Phase F (2026-11-21) — Cuttlefish arm64 result

A real arm64 Android (Cuttlefish `aosp_cf_arm64_only_phone`, API 37 userdebug,
build 16968706) boots under TCG on the x86_64 WSL host. The stock 195444 APK
installs and runs; the first blocker is the **Play license gate** (no
`com.android.vending.licensing.ILicensingService` on AOSP), not the VM. At the
same VM instant as the stock phone (`pc=117955`) the arm64 program buffer
matches the stock on the discriminating scalars and on the `188095` hash; the
`0x6ef54` lookup is never executed, and the `0x56b7c` producer selector has the
clean-stock signature. The x86_64 `0x6ef54` trap is therefore an artifact of the
x86_64 translation environment's runtime state, not of the arm64 code or the VM
algorithm. Details and exact commands:
`SESSION_2026-11-21_195444_CUTTLEFISH.md` (commits `14827b6`, `559d95c`).

## 1. Lab recipe

### Environment
- JDK 21: `C:\devbin\android-studio\jbr`; Android SDK `C:\devbin\android-sdk`;
  NDK `C:\devbin\android-sdk\ndk\27.3.13750724`; Python `C:\devbin\python\bin\python3.12.exe`.
- Emulator venv: `tmp-grid-lab\venv-re` (unicorn 2.1.4).
- Device: A2 Lite `17a3c47f0305`, LineageOS 22 / Android 15, arm64, root.
- Branch: `lab/pairip-195444` (worktree `C:\devsrc\grindr-plus-plus-e2e`).
- Lab data: `C:\devsrc\grindr-plus-plus\tmp-grid-lab\pairip-195444` (git-ignored).

### Device state to verify first
```powershell
adb devices -l
adb -s 17a3c47f0305 shell pm list packages | Select-String grindrapp
adb -s 17a3c47f0305 shell su -c "magisk --denylist ls" | Select-String grindrapp
adb -s 17a3c47f0305 shell "pidof com.grindrapp.android"
```
Expected: stock `com.grindrapp.android` installed and running at `LoginActivity`; clone
`com.grindrapp.android.plus` installed; both in the Magisk denylist.

### Tools
```powershell
# emulator (offline)
cd tmp-grid-lab\pairip-195444\re
..\..\venv-re\Scripts\python.exe emu_run2.py stock --tag base `
  --maps-file ..\tools\vm8.maps --status-file ..\tools\vm8.status `
  --mapfiles-file ..\tools\vm8.mapfiles --apk-from-maps
# options: --trig-lo/--trig-hi, --patch-slot OFF=VAL, --clock-base N,
#          --stock-ctx, --dl-from-maps, --maps-pad, --tracerpid, --sdk, --no-mapfiles

# stock sampler (no ptrace)
adb -s 17a3c47f0305 push tmp-grid-lab\pairip-195444\tools\vm_trace /data/local/tmp/vm_trace
adb -s 17a3c47f0305 shell su -c "chmod 755 /data/local/tmp/vm_trace"
# sequence: force-stop -> start sampler (background) -> wait for ps -> am start
adb -s 17a3c47f0305 shell su -c "/data/local/tmp/vm_trace com.grindrapp.android /data/local/tmp/vmN 60 0 0 /data/local/tmp/emuset.bin"
adb -s 17a3c47f0305 shell am start -n com.grindrapp.android/.HomeActivityOriginal
```

### Build (only if a lab build is needed)
```powershell
cd C:\devsrc\grindr-plus-plus-e2e
.\gradlew.bat :app:assembleMorpheDebug "-Pgpp.pairipLabStubStartupLauncher=true"
.\gradlew.bat :app:assembleEmbedDebug
```
Clone pipeline: `LabCloneActivity` with the gplay zip + embed apk; pull the APKs from
`files/LSPatchOutput/` and `adb install-multiple -r` (the PackageInstaller dialog is not
touchable).

## 2. Work plan

### Phase A — registers without ptrace (highest value)
Goal: read the stock's `w14`/decoded offset at the leaf.

1. Check the kernel knobs:
   `adb shell su -c "cat /proc/sys/kernel/perf_event_paranoid"`,
   `zcat /proc/config.gz | grep -E "PERF_EVENTS|HAVE_HW_BREAKPOINT|KPROBES"`.
2. If `perf_event_open` + `PERF_TYPE_BREAKPOINT` are usable, write a small root tool that
   opens a breakpoint on the leaf (`libpairipcore` base + `0x54ef0`), samples
   `PERF_SAMPLE_REGS_INTR` into a ring buffer, and dumps the registers (`x14`, `x29`,
   `x8`, `x9`, `x20`, `x25`) at the first hit after startup.
3. Compare with the emulator's values at the same pc. If `w14` differs, find its source.

**Phase A result (2026-11-19): done — `w14` does NOT differ.** `perf_event_open` +
`PERF_TYPE_BREAKPOINT` works at `paranoid=3` with root. The leaf hit at the branch
(candidate `0xc6b56c45`, unique at program offset 297421) has `w14=0x04004004`,
`w29=0x6920a`, identical to the emulator; the branch commit at `0x46238` writes
`106477`, identical too. The first real divergence was the next instruction, pc `106477`
(stock `255030`, emulator `181479`): the harness's `wait4` status was `0x000b` (SIGSEGV),
the stock's child exits with signal 0; with `WAIT_STATUS=0x0000` the emulator follows the
stock through `255030`. The next divergence is pc `268698` (stock `375216`, emulator
`238119`), same `0x5925c` hash selector. Details and artifacts:
`SESSION_2026-11-19_195444_PHASE_A.md`.

Risks: kernel may forbid `perf_event_open` for another process; the breakpoint may be
detected; the leaf address must be resolved from `/proc/<pid>/maps`.

### Phase B — static decode of `w14` (parallel, offline)
Goal: compute `w14` from the program bytes alone.

1. Decode the case `0x44d08` operand chain (`0x44d08..0x44fb0`) and the exact formula for
   `w14` (the block at `0x44d9c/0x44db4/0x44de4`).
2. If `w14` is purely program-derived, the emulator must already be right; if it depends
   on a runtime value (frame key, JNI/syscall), identify which.
3. Deliverable: a small Python reimplementation of the decode and a table of the
   instruction's operands.

**Phase B status (2026-11-19): moot for `w14`.** Phase A shows the stock's `w14` equals
the emulator's `0x04004004`; the formula `pc = (w14 ^ selected) % len` is confirmed at
`0x54f78..0x54f80`. The runtime dependency is not in `w14` but in the **next**
instruction (pc 106477, function `0x5925c`), so Phase B's useful target is now that
function's struct/slots, not the `0x44d08` chain.

### Phase C — decision
- Phase A succeeded: `w14` is obtained and matches the emulator; the branch commits
  `106477` on both sides. The 106477 divergence is fixed by `WAIT_STATUS=0x0000`
  (the stock's child exits with signal 0; the harness modelled SIGSEGV).
- The next open item is the instruction at pc `268698` (stock `375216`, emulator
  `238119`), same `0x5925c` selector. `prog[9031]` comes from a float copy of
  `prog[376371]`. The **initial** `GetByteArrayRegion` (vtable offset `0x640`, index
  200) is reached in the emulator and copies the asset; a Frida dump on stock confirms
  the initial Java array is the asset (`0x4ea735d7` at 376371). The stock's `0x5b9ae`
  is written by a **second, chunked** `GetByteArrayRegion` at VM pc 117955 (Java heap
  `0x422f0e00` -> `prog+0x5BE04`, `0xD386` bytes), which the emulator's pc 117955 path
  (anti-debug/hash handler) does not reach. The producer is the `assets/jTd97KSECiadTJQ8`
  VM program (`executeVM` len 164817), which runs before the 430602 startup program; its
  returned `byte[]` is the source array. Next: model `jTd97...` and the VM JNI opcode at
  pc 117955.
- The 26.16.1 clone restore from `backup-a2-pre195444/` is **not** needed; the block is
  still open with a concrete next step. Details:
  `SESSION_2026-11-19_195444_PHASE_A.md`.

### Phase D — same-instant diff and producer path (2026-11-20)

- **Phase C holds:** `117955` is the cursor of the handler at base `117899`, not an
  instruction. An execute breakpoint at `0x34318` on stock hits `pc=117955` once,
  confirming the stock also runs the same `0x791e5321` handler at `117899`.
- **New same-instant artifact:** the full 430602-byte program buffer at the `117955`
  cursor differs in **60 bytes / 13 ranges** (stock `tools/vm13.prog` vs emulator
  `re/prog-trigger-t117.bin`). Four ranges hold **pointers** (`173926`, `188134`,
  `334590`, `389965`: stock `0x7cfe3xxxxx`/`0x7d0e37xxxx`, emulator `0x2006xxxx`);
  three hold 64-bit hashes (`52760`, `80497`, `188095`); the rest are small scalars.
  A trigger at the base `117899` (`re/prog-trigger-t899.bin`) is **byte-identical**
  to the `117955` one, so the whole diff is **upstream of the `117899` handler**.
  Table in `SESSION_2026-11-20_195444_PHASE_D.md` §2.
- **Producer `jTd97` negative:** the emulator's producer reaches `0x56b7c` at
  `89399/38154/18790/161330/131332/60944` and then at `142896` with a literal
  `len1=0x80ab` (negative `i16`), spinning in the FNV loop. On stock, 111 493
  `0x56b7c` hits never include those pcs or `142896`; the first hits are
  `pc=211919` (second program) and the producer-range hits all have positive
  lengths. The producer path therefore diverges **before its first selector**;
  the spin is a symptom, not the root.
- **Java-model gaps:** default `File("/proc/self/maps").length()` is `1306` vs the
  stock's `227283`; six `NewObject(cls=0,mid=0)`; synthetic stack trace. Using the
  real `vm8.maps` changes later selector pcs but not the first four.
- **Clock model ruled out:** `libpairipcore` calls `clock_gettime` from its own
  wrappers (`LR 0x2e7b0`/`0x2ee0c`); the VM opcode at `0x43b60` is not reached in
  the 430602/164817 paths. `--clock-mode real` (base `1795132800`, step `1000` ns)
  vs the legacy `count` model gives a **byte-identical** `117955` buffer (0 bytes)
  and the same producer `SEL56` pcs (`89399/38154/18790/161330`); the `142896`
  spin remains. The 27k-hit stock path change is therefore a timing/race artifact,
  not a clock-value dependency. The model is parameterized for later paths.
- Next: trigger at the **base** `117899` (not the cursor) and capture the stock
  buffer there; trace the stock producer pc sequence with `vm_trace2` (SIGSTOP
  before the VM starts); fix the Java model before the first selector. Details:
  `SESSION_2026-11-20_195444_PHASE_D.md`.

## 3. Acceptance criteria
- Phase A: a register dump at the leaf with `w14` for the branch instruction. **Met**
  (2026-11-19): `w14=0x04004004`, identical to the emulator; the branch commit is
  `106477` on both sides.
- Phase B: a formula for `w14` and its inputs, reproducible in Python. **Moot**: `w14` is
  program-derived and already correct; the runtime dependency is at pc 106477.
- Phase C: a stock/emulator comparison at the **real** divergence (pc 106477: stock
  `255030`, emulator `181479`) plus the runtime slots that drive it. The old "commits
  255030 at the branch" criterion was based on the wrong successor and is withdrawn.

## 4. Guardrails
- No ptrace/Frida on stock (detected); no Vector/LSPosed on stock (trips PairIP).
- The clone stays `com.grindrapp.android.plus`; stock Play stays installed.
- No remote push/PR without explicit ok.
- Any Settings/availability claim requires real E2E; none is claimed here.

## 5. Known-good artifacts
- `tools/vm8.maps`, `vm8.status`, `vm8.mapfiles`, `emuset.bin` (real environment).
- `tools/vm13.prog`, `vm13.unseen.prog` (stock buffers at 117955 / 255020).
- `re/pcw-stock-*.bin` (emulator pc writes), `re/prog-trigger-*.bin`
  (`prog-trigger-t899.bin` == `prog-trigger-t117.bin`).
- `re/jvm.py`, `re/emu_run2.py`, `tools/vm_trace.c`, `tools/vm_trace2.c`
  (proglen/seed args for the producer), `re/id_hash.py`.
