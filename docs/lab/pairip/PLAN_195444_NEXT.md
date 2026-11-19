# 195444 — lab recipe and work plan for the next session

- **Goal:** determine the stock's `w14` (decoded operand) at the leaf `0x54ef0`, or prove
  it cannot be obtained non-invasively, then decide: patch/model, or close the block.
- **Precondition:** read `SESSION_2026-11-18_195444.md` and
  `tmp-grid-lab/pairip-195444/re/VM_DECRYPT_195444_ADDENDUM.md` §8.
- **Time box:** 2–3 h. Stop and report at the box.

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

### Phase C — decision
- If Phase A gives `w14` and the source is modellable: fix the harness, re-run, and only
  then consider a device build/E2E.
- If both phases fail: close the block honestly (already documented), keep the artifacts,
  and restore the 26.16.1 clone from
  `tmp-grid-lab/pairip-195444/backup-a2-pre195444/`.

## 3. Acceptance criteria
- Phase A: a register dump at the leaf with `w14` for the branch instruction.
- Phase B: a formula for `w14` and its inputs, reproducible in Python.
- Phase C: either a harness run that commits 255030 at the branch, or a written
  "not obtainable" conclusion with the evidence.

## 4. Guardrails
- No ptrace/Frida on stock (detected); no Vector/LSPosed on stock (trips PairIP).
- The clone stays `com.grindrapp.android.plus`; stock Play stays installed.
- No remote push/PR without explicit ok.
- Any Settings/availability claim requires real E2E; none is claimed here.

## 5. Known-good artifacts
- `tools/vm8.maps`, `vm8.status`, `vm8.mapfiles`, `emuset.bin` (real environment).
- `tools/vm13.prog`, `vm13.unseen.prog` (stock buffers at 117955 / 255020).
- `re/pcw-stock-*.bin` (emulator pc writes), `re/prog-trigger-*.bin`.
- `re/jvm.py`, `re/emu_run2.py`, `tools/vm_trace.c`.
