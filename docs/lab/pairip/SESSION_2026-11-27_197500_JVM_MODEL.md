# Session — 197500 PairIP: JVM / object-model fidelity (offline harness F)

- **Date:** 2026-11-27
- **Goal:** make the offline Unicorn harness model the JVM/object side of the
  197500 startup VM faithfully enough to reproduce the device **stock** path
  (reach vm pc 161,981 and its successor 83,532), then use B's instrumentation
  to find the branch and the program-buffer patch that flips the tamper path.
- **Result (short):** the stock path is **not** reproduced. The harness now
  reproduces the stock selector phases (`0x27cbc` = `/proc/self/status`,
  `0x4e117` = `/proc/self/maps`) and executes the stock loop body 1,666 times,
  but it still ends at the clone selector `0x33cf3` / vm pc 62,665 /
  `libpairipcore+0x8b124`. The first divergence is at vm pc **83,532**: device
  stock calls **161,981** once (the APK/fd check), the harness falls through to
  83,570 → 111,068. The harness never opens the APK, so the fd path
  `/proc/self/fd/66` that the device writes before 161,981 never appears.
  The stack trace is a real VM input (frame count changes the whole pc trace),
  but no frame count 1..16 flips the 83,532 branch. No exact static
  program-buffer patch was derived; the check hashes runtime object/string data
  (maps/map_files/fd path), not a single code byte.
- **Scope:** lab-only. `emu_run2.py`, `emu_next.py`, `emu_ctx.py` and `jvm.py`
  are untouched; the new files are `re/nextF/jvm_ctx.py` and
  `re/nextF/emu_jvm.py`. No commits, no product code, no device.

---

## 1. Harness copies and new instrumentation

| File | Origin | Purpose |
|---|---|---|
| `re/nextF/jvm_ctx.py` | copy of `re/jvm.py` | JVM model with the fixes below |
| `re/nextF/emu_jvm.py` | copy of `re/emu_ctx.py` | imports `jvm_ctx`, adds the instrumentation below |

`emu_jvm.py` keeps `--ctx null|empty|pkg` and all of B/E's flags, and adds
(opt-in, default behaviour unchanged):

| Flag | Effect |
|---|---|
| `--jvm-trace` | log every JVM call with the VM pc: `JVMCALL pc=... cls.meth sig obj args -> res` |
| `--jni-trace` | log every JNI entry/return with the VM pc (`JNIRET`) |
| `--pcw-window LO:HI` | log every state-pc write in `[LO,HI]` with the native writer and registers (`PCWT`) |
| `--dispatch-trace` | log every interpreter dispatch key + pc + 16 instruction bytes (`DISP`) |
| `--progwatch OFF` | log every program-buffer write covering `OFF` (`PROGWATCH`) |
| `--dec-pc PC` | trace the 0x49828 instruction decoder at vm pc `PC` (`DEC`) |
| `--dump-at-pc PC` | dump the program buffer at the first state-pc write of `PC` |
| `--force-tag N` | lab experiment: overwrite the object type tag at the 0x49aa4 dispatch for vm 83,5xx |
| `--stack-mode device1..6` | synthetic stack frames (device1/4 = 3 frames, device5 = 5, device6 = 8) |
| `--stack-count N` | generate exactly N stack frames (first two real frames + framework fillers) |
| `--heap-tag BASE` | relocate the emulator heap to a tagged base (e.g. `0xb400007100000000`) |
| `--wait4-raw STATUS` | override the modelled `wait4` status |

The `wait4` log line was also corrected: the old text said `status=0x000b
(SIGSEGV)` while the code already wrote `WAIT_STATUS=0x0000` (normal exit,
the 195444 PHASE_A fix). The new line prints the actual value.

---

## 2. JVM model fixes (harness evidence)

### 2.1 Boxed primitives and `Long.<init>`

`jvm.py` had no `<init>` for `Long`/`Integer`/`Float`/`Double`/`Short`/`Byte`/
`Character`/`Boolean`. `Long.<init>(J)` was the only `JVM UNHANDLED` line on
the startup path (3 calls with `537366007`); the boxed object's `value` stayed
`None`, so `longValue()` would have returned 0.

`jvm_ctx.py` adds `_h_box_init` and stores the constructor value for every
boxed class, plus `_h_float` / `_h_double` / `_h_short` / `_h_byte` / `_h_char`
accessors (`floatValue`, `doubleValue`, `intValue`, `longValue`, `toString`,
`isNaN`). `handle_jni` in `emu_jvm.py` also writes JNI float/double returns to
`s0`/`d0` (JNI ABI), which the old harness never did.

Result: the `JVM UNHANDLED` lines are gone, but the pc trace is **unchanged**
(`nextF-jvmfix1` vs `nextF-real1`, both SHA-256 `541f025d…`). The startup path
resolves `Long.<init>`/`longValue` but does not use the boxed value in a way
that affects control flow. The fix is still correct (it removes a real model
hole) but it is not the branch input.

### 2.2 Stack trace

The harness returned two synthetic frames
(`VMRunner.invoke` line -2, `StartupLauncher.launch` line 42). The real dex
debug info gives exact frames:

| Frame | File / line | Evidence |
|---|---|---|
| `com.pairip.VMRunner.invoke` | `VMRunner.java:69` | `VMRunner.smali:457` (`.line 69` before `executeVM`) |
| `com.pairip.StartupLauncher.launch` | `StartupLauncher.java:14` | `StartupLauncher.smali` (`.line 14` before `VMRunner.invoke`) |
| `androidx.core.app.CoreComponentFactory.<clinit>` | `SourceFile`, line -1 | the class has no `.line` directives; `.source "SourceFile"` |

`jvm_ctx.py` now stores signed line numbers and formats `StackTraceElement.toString()`
like ART: `(File:line)` for `line >= 0`, `(File)` for `line < 0`, and
`(Unknown Source)` when the file is null.

With `--stack-mode device4` the startup log now shows:

```text
com.pairip.VMRunner.invoke(VMRunner.java:69)
com.pairip.StartupLauncher.launch(StartupLauncher.java:14)
androidx.core.app.CoreComponentFactory.<clinit>(SourceFile)
```

**The stack trace is a real VM input.** Ablation with `--stack-count N`
(1..16) changes the entire pc trace; each extra frame adds exactly **751**
state-pc writes:

| N | pcseq entries | SHA-256 (first 12) | 161,981 hits |
|---:|---:|---|---:|
| 1 | 188,387 | `c07c1de3a3da` | 0 |
| 2 | 189,138 | `541f025d2d99` | 0 |
| 3 | 189,889 | `be35b8d9d3b8` | 0 |
| 4 | 190,640 | `f94779db96e7` | 0 |
| 5 | 191,391 | `013cf60100e0` | 0 |
| 6 | 192,142 | `9d2b1e17d71c` | 0 |
| 7 | 192,893 | `818c7d23b63b` | 0 |
| 8..16 | 193,644..199,704 | distinct | 0 |

The SHA depends only on the **frame count**, not on the frame strings:
`device1` (3 frames, lines 57/13, `CoreComponentFactory.java:1`) and `device4`
(3 frames, lines 69/14, `SourceFile:-1`) have the same SHA `be35b8d9…`;
`device3` (5 frames, different content) and `device5` (5 frames) share
`013cf601…`. So the VM hashes the trace *length* (or a per-frame update that
cancels the content), not the `toString()` text. No count 1..16 reaches
161,981, so the count alone is not the stock/tamper flip.

### 2.3 Tagged references

Device pointers are TBI-tagged (`0xb4000071…`); the harness heap is
`0x2000…`. `--heap-tag 0xb400007100000000` moves the whole emulator heap
(program buffer, `malloc`/`calloc` objects, JVM-independent data) into the
tagged range. The pc trace is **byte-identical** to the untagged run
(`nextF-tag1` SHA `8db2ff55…` = `nextE-null`). The tag is not part of any
control-flow hash; it is a CPU-level tag (TBI), not a VM-visible type. The
device's `0xb400…` values are VM heap pointers with a top-byte tag, not a
different object kind.

### 2.4 Other gaps checked

- `Class.getResource('/AndroidManifest.xml')`, `URL.toString`, `File.length`,
  `String.lastIndexOf/substring` all return the modelled values and are not
  unhandled.
- `Debug.isDebuggerConnected`/`waitingForDebugger` return 0 (correct for the
  stock non-debug process).
- `System.getenv` is not called on this path; the `environ` string in the heap
  is from `dlsym("environ")`, not a JVM call.

---

## 3. First divergence: vm pc 83,532 → 161,981

### 3.1 Device evidence (kept separate)

Device stock (`stock-pc2.samples`, perf data-watch on the state pc, tid 6716):

```text
... 208998, 232637, 83532, 161981, 83532, 83570, 83570, ...
```

Device clone (`clone-pc.samples`):

```text
... 232681, 25570, 208958, 161981, 62665
```

So 161,981 is executed **once** between two hits of 83,532; the first 83,532
is a call, the second continues to 83,570. Stock returns to 83,532; clone goes
to 62,665 (the tamper crash).

Device stock program buffer at pc 161,981 (`stock-161981.prog`):

| Offset | Stock value |
|---|---|
| `0x36ea8` | `/proc/self/fd/66` |
| `0x3623c` | `0xb40000713bc45bb0` (JNI ref) |
| `0x40fb3` | `0xb40000710bc0e010` (JNI ref) |
| `0x4e117` | `0xe63073b000` (VM object pointer) |

The stock buffer has already opened/read the APK fd (`/proc/self/fd/66`) and
stored JNI references in the scratch slots before 161,981.

### 3.2 Harness evidence

`nextF-final-stock` (real device maps/status/map_files, `--ctx null`,
`--stack-mode device4`, tag `nextF-final-stock`):

```text
... 25608, 83530, 83532, 83540, 83544, 83548, 83552, 83554,
    83558, 83562, 83566, 83570, 111068, 111070, ...
```

- 1,666 hits at 83,532, **0 hits at 161,981**, 1 hit at 62,665 (terminal).
- 189,889 pcseq entries; terminal crash
  `INVALID MEM addr=0xe2f2e617cdfb5459 pc=0x8b124`, `CALL49F vm=62665
  w11=0x33cf3 slot=0xe2f2e617cdfb5051`.

`--pcw-window 83500:83580` shows the 83,532 instruction writing its operand
addresses at native `0x499e4..0x49a78`:

```text
PCWT v=83532 nat=0x69edc   (dispatch)
PCWT v=83540 nat=0x499e4
PCWT v=83544 nat=0x49a04
...
PCWT v=83570 nat=0x49a78
```

The object dispatch then runs at `0x49a80`/`0x49aa4`:

```text
OBJLOAD vm=83570 nat=0x49a7c x8=0x20001c80 w9=266163 x21=0x20077ad0
OBJCASE vm=83570 nat=0x49aa4 x21=0x20077ad0 x22=0x20077b10
        type=e903...30 00 04 "6f3a080000-6f..." tag=4
```

The object is a **VM string/file object** containing a maps/map_files line
(`6f3a080000-6f3a0c0000 …`), type tag 4. The first object is empty
(`[x21+8] == 0` → `OBJNULL` at `0x4cbe8`), then the string is filled. The
hash compare at `0x4e29c` matches and selects `w1` (46,229 / 111,068), so the
harness continues to 111,068 instead of calling 161,981.

The 0x4e117 readline path (`CALL49F vm=225808`) confirms what the harness
reads:

```text
CALL49F vm=225808 w11=0x4e117 slot=0x20076f30 fd=4
        head="02000000-42000000 rw-p ..."     # /proc/self/maps
CALL49F vm=9070   w11=0x27cbc slot=0x20072950 fd=3
        head="Name:\tindrapp.android..."      # /proc/self/status
CALL49F vm=62665  w11=0x33cf3 slot=0xe2f2e617cdfb5051  # asset bytes -> crash
```

So the harness's `0x4e117` reader is the **maps** file (fd 4), and its
`0x27cbc` reader is the **status** file (fd 3). The device's stock path has
already opened the APK (fd 66) and stored JNI refs before 161,981; the clone's
`0x33cf3` selector is the failing fd/check slot, and the harness still has
asset bytes there.

### 3.3 The missing input

`firstwritepc`/`firstreadpc` for the device's stock slots (harness run):

| Offset | first read pc | first write pc | Harness content at 83,532 |
|---|---:|---:|---|
| `0x36ea8` | -1 | -1 | asset bytes (never written) |
| `0x3623c` | 24618 | 24618 | `0x20077ab0` (VM object) |
| `0x40fb3` | 24618 | 244878 | `0x20077ad0` (VM string) |
| `0x4e117` | 407069 | 148060 | VM object |
| `0x33cf3` | 62665 | -1 | asset bytes |

The `/proc/self/fd/66` string is **never written** in the harness. The VM
opens `/proc/self/status` (fd 3), `/proc/self/maps` (fd 4),
`/proc/self/map_files/` (fd 5) and `/dev/urandom`, but never the APK. The
device's stock path opens the APK (fd 66) before 161,981; the clone's
`0x33cf3` selector is the failing check slot, and the harness's path never
gets there.

`--apk-from-maps` (real base APK path from the stock maps) does not change
this: the harness still opens only status/maps/map_files/urandom. The VM's
APK open is downstream of the 161,981 branch (or guarded by the maps check),
not reachable from the current tamper path.

---

## 4. Stock / clone / harness traces

| Run | Context | Maps | Stack | pcseq | 161,981 | 83,532 | 62,665 | Terminal |
|---|---|---|---:|---:|---:|---:|---|
| `nextE-null` (E) | null | synthetic | 2 | 62,931 | 0 | 5 | 1 | `+0x8b124` |
| `nextF-real1` | null | real | 2 | 189,138 | 0 | 1,666 | 1 | `+0x8b124` |
| `nextF-final-stock` | null | real | 3 (`device4`) | 189,889 | 0 | 1,666 | 1 | `+0x8b124` |
| `nextF-final-clone` | null | real | 3 | 189,889 | 0 | 1,666 | 1 | `+0x8b124` |
| `nextF-tag1` | null | synthetic | 2 | 62,931 | 0 | 5 | 1 | `+0x8b124` |
| `nextF-jvmfix1` | null | real | 2 | 189,138 | 0 | 1,666 | 1 | `+0x8b124` |

- The stock and clone harness runs are **byte-identical** (same SHA
  `be35b8d9…`). `kind=clone` only changes the package name in `jvm.Config`,
  which does not affect the fed real maps/status. The harness has no
  stock/clone discrimination; it is always on the tamper path.
- The real device maps increase the 83,532 hit count from 5 to 1,666 (the
  device stock `0x4e117` phase has 2,791 hits), but do not reach 161,981.
- The `--heap-tag` and boxed-primitive fixes are trace-identical to their
  controls; the stack frame count changes the trace but never the branch.

Device ground truth (from the docs, kept separate): stock
`… 232637, 83532, 161981, 83532, 83570 …`; clone
`… 232681, 25570, 208958, 161981, 62665`. The device's stock successor of
161,981 is **83,532**; the clone's is **62,665**.

---

## 5. Check branch / program patch status

**No exact static program-buffer patch was derived.** The evidence says the
83,532 instruction is an object operation whose branch is a hash over the
runtime object/string data (maps/map_files lines, fd path), not a single
static code byte:

- The instruction bytes at 83,532 are identical in the asset, the device
  stock/clone buffers and the harness buffer.
- The handler at `0x499e4..0x49a78` decodes the instruction and reads the
  object at a program-table index; the object dispatch at `0x49a80` checks
  `[obj+8]` (empty vs non-empty) and the type tag at `[type+0x12]`
  (tag 4 = string), then `0x4e210` hashes the type and string data and
  `csel` selects the next pc.
- The harness's object at the slot is a maps/map_files string (tag 4); the
  device's is a JNI reference (`0xb400…`), and the device's stock buffer at
  161,981 contains `/proc/self/fd/66` and JNI refs that the harness never
  writes.
- `--force-tag 1/2/3/5/6` at the 83,5xx dispatch does not change the trace:
  the type tag is not the only selector; the string/hash data dominates.
- The stack frame count is a real hash input (751 pc writes per frame), but
  no count 1..16 flips 83,532 → 161,981.

Therefore B's `0x33cf3` slot patch and the native `+0x49de8` patch remain
**moved crashes / native lab hacks**, not a program-buffer fix. A valid patch
must change the object data that the 161,981 check reads (the APK fd/reader
content), or the hash constant of the 83,532 instruction after the APK reader
exists — neither is available offline yet.

---

## 6. Remaining gaps (ordered)

1. **Java I/O / APK fd.** The device stock opens the APK and writes
   `/proc/self/fd/66` before 161,981. The harness has no Java `ZipFile`/
   `FileInputStream`/`FileDescriptor` model and never opens the APK. Model the
   Java `ZipFile` fd from `VMRunner.readByteCode` (or serve the APK at the
   fd the VM expects) and expose `/proc/self/fd` + `readlinkat` so the VM can
   construct `/proc/self/fd/N`.
2. **Startup-time maps/map_files.** The current `maps-capture/clean` is a
   later capture from a **clean Play start that never maps `libpairipcore`**
   (the stock VM path is a gplay-installed stock APK that does map it). The
   capture's `map_files` addresses also do not match its maps addresses
   (`7233…` vs `7b55…`). The VM's 0x4e117 hash is over these strings. A
   same-instant capture from the **stock VM path** (with `libpairipcore`,
   `libsqliteJni`, the base APK and the APK fd) is needed.
3. **Exact device stack.** The frame count is an input; the device stack is
   longer than the 3 app frames (framework frames). A Java stack capture at
   `VMRunner.invoke` on stock (or a native JNI trace of the startup thread)
   would settle the count/content. The Java probe cannot run before the VM
   (E's finding), so a native JNI call trace is the practical route.
4. **Object type / JNI-ref shape.** The device slots hold JNI references
   (`0xb400…`); the harness slots hold VM heap objects. The VM's object
   dispatch treats both as objects, but the data differs. Once the APK reader
   exists, compare the object type tag and content at `0x4e117`/`0x33cf3`.
5. **The final check at 161,981.** With the APK fd/reader in place, the
   `0x33cf3` slot should be initialized like the device's; then the 161,981
   hash can be compared and the program-buffer constant (if any) derived.

---

## 7. Artifacts

| Path | Content |
|---|---|
| `re/nextF/jvm_ctx.py` | JVM model copy with boxed `<init>`, FP accessors, signed stack lines, `SourceFile` formatting, pc-aware tracing |
| `re/nextF/emu_jvm.py` | harness copy with `--jvm-trace`, `--jni-trace`, `--pcw-window`, `--dispatch-trace`, `--progwatch`, `--dec-pc`, `--dump-at-pc`, `--force-tag`, `--stack-mode/count`, `--heap-tag` |
| `re/emu2-stock-nextF-final-stock.log` | real maps, `device4` stack, JVM/JNI trace, terminal `+0x8b124` |
| `re/emu2-clone-nextF-final-clone.log` | clone package, same trace as stock |
| `re/pcseq-nextF-final-stock.bin` | 189,889 u32 pc writes (SHA `be35b8d9…`) |
| `re/pcseq-nextF-final-clone.bin` | identical SHA |
| `re/pcseq-nextF-real1.bin` | 189,138 entries (2-frame control, SHA `541f025d…`) |
| `re/pcseq-nextF-tag1.bin` | tagged-heap control (SHA `8db2ff55…`) |
| `re/pcseq-nextF-jvmfix1.bin` | boxed-fix control (SHA `541f025d…`) |
| `re/pcseq-nextF-sc{1..16}.bin` | stack-count ablation (751 pc writes/frame) |
| `re/emu2-stock-nextF-final-49f2.log` | `CALL49F` object dumps: fd 3 status, fd 4 maps, `0x33cf3` asset |
| `re/prog-at-83532-nextF-at1.bin` | harness program buffer at the first 83,532 |
| `re/emu2-stock-nextF-final-apk2.log` | `--apk-from-maps` control (no APK open) |

Commands (from `tmp-grid-lab/pairip-197500/re`, venv Python):

```powershell
$env:PYTHONPATH='.'
..\..\venv-re\Scripts\python.exe nextF\emu_jvm.py stock --tag nextF-final-stock `
  --ctx null --maps-file ..\maps-capture\clean\maps.txt `
  --status-file ..\maps-capture\clean\status.txt `
  --mapfiles-file next\mapfiles-clean.txt --stack-mode device4 `
  --pclog --jvm-trace --jni-trace
..\..\venv-re\Scripts\python.exe nextF\emu_jvm.py stock --tag nextF-final-49f2 `
  --ctx null --maps-file ..\maps-capture\clean\maps.txt `
  --status-file ..\maps-capture\clean\status.txt `
  --mapfiles-file next\mapfiles-clean.txt --stack-mode device4 --log49f
```

The existing `emu_run2.py`, `emu_next.py`, `emu_ctx.py`, `jvm.py` and all
`nextB-*`/`nextE-*` logs/bitmaps are untouched.

---

## 8. Bottom line

- **Stock path reproduced?** No. The harness reaches the stock selector
  phases (`0x27cbc`, `0x4e117`) and the stock loop body, but the first
  divergence at vm pc 83,532 sends it to 83,570/111,068 instead of the
  device's one-time 161,981 call, and it still ends at `0x33cf3`/62,665/
  `+0x8b124`.
- **JVM fixes:** boxed primitive constructors/accessors (`Long.<init>` etc.),
  JNI float/double return registers, signed `StackTraceElement` lines and
  ART-style `toString` for unknown lines, configurable real stack frames, and
  pc-aware JVM/JNI tracing. The stack frame **count** is proven to be a VM
  input; the pointer tag and the boxed values are not.
- **First divergence:** 83,532 → 161,981 on device stock vs 83,532 → 83,570 →
  111,068 in the harness. The harness's object at the slot is a VM
  maps/map_files string (tag 4); the device's is a JNI reference, and the
  stock buffer already has `/proc/self/fd/66` and JNI refs at 161,981.
- **Check branch / patch:** not found as a static program-buffer byte. The
  83,532 branch hashes runtime object/string data; the missing APK fd/reader
  must be modelled first. B's `0x33cf3` slot patch and the `+0x49de8` native
  patch are not a program-buffer fix.
- **Doc path:** `docs/lab/pairip/SESSION_2026-11-27_197500_JVM_MODEL.md`.
