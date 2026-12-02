# Session — 197500 PairIP: executeVM context capture / harness fidelity

- **Date:** 2026-11-27
- **Goal:** settle the real `executeVM(byte[], Object[])` second argument for the
  197500 startup program, make the offline harness faithful, re-run B's
  instrumentation, and locate the upstream stock/tamper branch if the corrected
  harness reaches it.
- **Result (short):** the real startup context is **`null`**. The harness change
  (`x3 = 0`) is byte-for-byte trace-identical to B's 1-element synthetic context:
  **62,931-entry pc trace, same SHA-256, same `+0x8b124` crash, same terminal
  slot**. B's "richer `Object[]`" hypothesis is **disproven**. The harness still
  does not follow the stock path, so the missing input is **not** the context.
  Device evidence pins the branch at vm pc 161,981 (prog slot `+0x3623c`), and
  the harness never executes it: it reaches the stock call site 83,532 but falls
  through instead of calling 161,981.
- **Scope:** lab-only. `emu_run2.py` untouched, `emu_next.py` untouched,
  `emu_ctx.py` is the new copy. No commits, no product changes, no `.plus` data
  or Manager changes.

---

## 1. Real context: static evidence

### 1.1 Java chain

`StartupLauncher.launch()` passes a literal `null` as the second argument:

| File | Lines | Evidence |
|---|---|---|
| `tmp-grid-lab/pairip-197500/stockstub/verify/com/pairip/StartupLauncher.smali` | 56-60 | `sget-object v1, ...->startupProgramName`; `const/4 v2, 0x0`; `invoke-static {v1, v2}, Lcom/pairip/VMRunner;->invoke(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/Object;` |
| `tmp-grid-lab/pairip-197500/jadx-startup/sources/com/pairip/StartupLauncher.java` | 13 | `VMRunner.invoke(startupProgramName, null);` |
| `tmp-grid-lab/pairip-197500/jadx-vmrunner/sources/com/pairip/VMRunner.java` | 47, 57 | `invoke(String vmByteCodeFile, Object[] args)` … `executeVM(vmByteCode, args)` |
| `tmp-grid-lab/pairip-197500/stockstub/verify/com/pairip/VMRunner.smali` | 458 (`.line 69`) | `invoke-static {v0, p1}, Lcom/pairip/VMRunner;->executeVM([B[Ljava/lang/Object;)Ljava/lang/Object;` — `p1` is the `invoke` parameter, unchanged |

The same `VMRunner.invoke` is used by feature programs with their own args; only
the startup call is `null`. The 197500 dex is the stock Play build, so this is
not a jadx reconstruction artefact.

### 1.2 Native ABI

`executeVM` is `([B[Ljava/lang/Object;)Ljava/lang/Object;`, so at the JNI entry
`x0=JNIEnv*`, `x1=jclass`, `x2=jbyteArray`, `x3=jobjectArray args`.

| `libpairipcore-197500.dis.txt` | Instruction | Meaning |
|---|---|---|
| line 84799 (`0x69888`) | `str x3, [sp, #0x48]` | saves `args` |
| line 85010-85011 (`0x69bd4`) | `ldr x8, [sp, #0x48]`; `cbz x8, 0x6a09c` | **null args skips the whole marshalling loop** |
| line 85015-85018 (`0x69be8`…) | `ldr x8,[x8,#0x558]` (GetArrayLength); `cmp w0,#1`; `b.lt 0x6a09c` | empty array also skips |
| line 85032-85036 (`0x69c2c`…) | `ldr x1,[sp,#0x48]`; `ldr x8,[x8,#0x568]` (GetObjectArrayElement) | non-empty array is marshalled into the VM object table |

So `null` is a normal, explicitly handled case — not an error path.

---

## 2. Harness change

New file: `tmp-grid-lab/pairip-197500/re/emu_ctx.py` (copy of `emu_next.py`;
`emu_next.py` and `emu_run2.py` untouched). Only the startup context changed:

- global `CTX_MODE = ["null"]` (line 64);
- `--ctx null|empty|pkg` parsing (lines 1007-1009);
- the `ctx_arr` block (lines ~2450-2475): `null` → `x3=0`; `empty` →
  `JV.new("[Ljava/lang/Object;", "array", [])`; `pkg` → the old
  `["com.grindrapp.android"]` control.

Default is now the faithful `null`; the old behaviour is `--ctx pkg`.

---

## 3. Harness runs (harness evidence)

Commands from `tmp-grid-lab/pairip-197500/re` with
`tmp-grid-lab/venv-re/Scripts/python.exe`:

```powershell
..\..\venv-re\Scripts\python.exe emu_ctx.py stock --tag nextE-null `
  --ctx null --readmap --pclog --hashlog --log49f
..\..\venv-re\Scripts\python.exe emu_ctx.py stock --tag nextE-empty `
  --ctx empty --readmap --pclog --hashlog --log49f
..\..\venv-re\Scripts\python.exe emu_ctx.py stock --tag nextE-pkgmap `
  --ctx pkg --readmap --pclog --hashlog --log49f
```

| Run | Context | pcseq entries | pcseq SHA-256 | Terminal |
|---|---|---|---|---|
| `nextB-map` (B) | 1-element `["com.grindrapp.android"]` | 62,931 | `8db2ff55…0fa754b1` | crash `+0x8b124` |
| `nextE-null` | **null (`x3=0`)** | 62,931 | `8db2ff55…0fa754b1` | crash `+0x8b124` |
| `nextE-empty` | empty `Object[]` | 62,931 | `8db2ff55…0fa754b1` | crash `+0x8b124` |
| `nextE-pkgmap` | 1-element control | 62,931 | `8db2ff55…0fa754b1` | crash `+0x8b124` |

All four traces are **byte-identical**. Same crash line in every run:

```text
!!! INVALID MEM access=19 addr=0xe2f2e617cdfb5459 size=8 pc=0x8b124
CALL49F vm=62665 w11=212211(0x33cf3) slot=0xe2f2e617cdfb5051
PROG buffer @0x20001c80 len=452278 differs_from_asset=485
```

The program buffer differs between runs only in the nondeterministic
`/dev/urandom` canary slots B already documented; the pc trace is the comparison.

**Conclusion:** the context array is not read by the startup program in any way
that changes control flow. Passing the faithful `null` removes the artefact but
does not move the harness off the tamper path.

---

## 4. Device capture (device evidence, kept separate)

### 4.1 Stock 197500, A2 Lite (`17a3c47f0305`, Android 10)

Frida 17.26.2 `frida-server` (already on the device) + a native probe
(`tmp-grid-lab/pairip-197500/oracle/vm_ctx_native.js`) attached at
`libpairipcore.so + 0x6986c` (JNI entry, lib SHA-256 `9c6cc41e…ff912a`):

```text
GPPCTX libpairipcore base=0x7c0fe69000 hook=0x7c0fed286c
GPPCTX executeVM env=0x7d2aec1d70 clazz=0x7f4170e1c0 code=0x7ffc8c7158 args=0x0
```

`args = 0x0` — **null on the device**, matching the static decompile.

Caveat: under Frida spawn the stock app is detected (debugger/trace) and takes
the tamper path (`+0x8b124`, same `x20=0xe2f2e617cdfb5051`, `x11=0x33cf3`). The
capture is valid for the **context value**, not for path behaviour.

The Java-layer probe (`vm_ctx_probe.js`, `Java.perform`/`performNow`) could not
run before the VM: the main thread is inside PairIP's native startup, so the
Java callback never runs. The native hook is the reliable capture.

### 4.2 Installed `.plus` clones

Both installed clones bypass the startup VM, so there is no `executeVM` call to
compare:

| Device | Clone | Loads `libpairipcore.so`? | Evidence |
|---|---|---|---|
| A2 Lite | `com.grindrapp.android.plus` 197500 | **No** | module observer log: `libsqliteJni.so`, no `libpairipcore.so` |
| MI Note 2 (`158892a4`, Android 15) | `com.grindrapp.android.plus` 197500 | **No** | `liblspatch.so`, `grindrplus.odex`, `libsqliteJni.so`; no `libpairipcore.so` |

The `.plus` builds are pairipfix/LSPatch builds (StartupLauncher/VMRunner
stubbed), not the lab clone builds that produced the `+0x8b124` tamper traces.
The clone tamper-path evidence in the earlier session docs therefore comes from
those lab builds, not from the currently installed clones. A clone-side
`executeVM` capture would require reinstalling one of those lab builds; not done
here (the mission forbids changing the `.plus` data/Manager).

Frida server on MI Note 2: copied from the A2 Lite to
`/data/local/tmp/frida-server` and started with `adb root`; lab-only.

---

## 5. Where the harness diverges (device vs harness)

This is the useful negative result of the context fix: the harness is faithful
at `executeVM` entry and still does not reach the device branch.

Device pc samples (existing `stock-pc2.samples` / `clone-pc.samples`, perf
data-watch on the state pc, 288-byte `sample_rec`):

```text
stock : ... 232637, 83532, 161981, 83532, 83570 ...
clone : ... 232681, 25570, 208958, 161981, 62665 ...
```

So **161,981 is the branch**: stock → 83,532, clone → 62,665. It reads the
8-byte program slot `prog+0x3623c`:

| Buffer | `prog+0x3623c` |
|---|---|
| device stock (`stock-161981.prog`) | `b0 5b c4 3b 71 00 00 b4` = `0xb40000713bc45bb0` |
| device clone (`clone-161981.prog`) | `30 8a c4 3b 71 00 00 b4` = `0xb40000713bc48a30` |
| harness at crash (`nextE-null`) | `10 b2 07 20 00 00 00 00` = `0x000000002007b210` |

Harness pc trace around the same site:

```text
... 25568, 25570, ... 83530, 83532, 83540, 83544, ... 83570 ...
```

The harness executes the stock loop body (271,575 → 46,231 → 46,816 → 54,444 →
25,568 → 83,530 → 83,532 → 83,570, five iterations in `nextE-null`; the device
stock tail shows the same blocks), but at vm pc **83,532 it falls through to
83,540** instead of calling 161,981. pc 161,981 has **0 hits** in all harness
runs. It then leaves the loop and reaches the readline path
(`161,252…161,298 → 139,075 → … → 62,665`).

The program bytes at 83,532, 161,981 and the other sites are identical in the
asset, the device stock/clone buffers and the harness buffer, so this is a
**data/object-state divergence**, not a bytecode difference. The device slot is
a tagged reference (`0xb4000071…`); the harness slot is a raw heap/hash value
(`0x2007b210`), consistent with the JVM model's plain handles vs the VM's tagged
object encoding.

No exact portable patch bytes were derived: the harness never reaches 161,981,
so it cannot be used to test a flip, and the device-only patch (write the stock
tagged pointer at `+0x3623c`) is address-specific and already known to move the
crash to `free` (`SESSION_2026-11-25_197500_VM_SELECTOR.md` §16).

---

## 6. Remaining blockers

1. **Context is exonerated.** Do not spend more time on the `executeVM` second
   argument; stock is `null` on device and in the decompile, and `null` is
   trace-identical to the synthetic array.
2. **The harness diverges inside the VM program's object/Java model**, upstream
   of pc 161,981. Prime suspects:
   - tagged object references: device `0xb4000071…` vs harness raw
     `0x2007…`/`0x7800…` handles;
   - the modelled stack trace has only two frames
     (`VMRunner.invoke` / `StartupLauncher.launch`, line `-2` / `42`) while the
     real Java stack has the `CoreComponentFactory.<clinit>` and framework
     frames;
   - `java/lang/Long.<init>(J)` is unhandled in `jvm.py` (3 calls with a heap
     address, no `longValue` read observed yet).
3. **The `.text` check is still outside the modelled path.** The harness never
   reads `.text` (V5 NOP run identical), and the `.init_array` constructors are
   not run by the harness (`0x2a078`, `0x2a330`, `0x1a768`, `0x2a7a8`, `0x2a80c`,
   `0x2a870`, `0x2a88c`); they look like CPU-feature/static-init code, not a
   .text hash, so the hash is probably a VM-program call the harness's path
   never reaches.
4. Next concrete step: make the harness reach 161,981 (fix the tagged-object
   model or the stack frames), then the device's `+0x3623c` read at 161,981 can
   be compared directly and the program patch derived.

---

## 7. Artifacts

| Path | Content |
|---|---|
| `tmp-grid-lab/pairip-197500/re/emu_ctx.py` | harness copy with `--ctx null|empty|pkg` (default `null`) |
| `re/emu2-stock-nextE-null.log` | faithful null baseline |
| `re/emu2-stock-nextE-empty.log` | empty `Object[]` |
| `re/emu2-stock-nextE-pkgmap.log` | 1-element control with full instrumentation |
| `re/pcseq-nextE-{null,empty,pkgmap}.bin` | 62,931-entry pc traces (identical SHA-256) |
| `re/readmap-nextE-null.bin`, `writemap-nextE-null.bin` | per-byte read/write bitmaps |
| `re/firstreadpc-nextE-null.bin`, `firstwritepc-nextE-null.bin` | first reader/writer pc per byte |
| `re/prog-after-stock-nextE-null.bin` | program buffer at the crash |
| `tmp-grid-lab/pairip-197500/oracle/vm_ctx_native.js` | Frida native `executeVM` args probe |
| `oracle/ctx-native-stock-a2lite.log` | stock device capture: `args=0x0` |
| `oracle/ctx-native-clone-a2lite3.log`, `oracle/ctx-native-clone-minote2.log` | clone module logs: no `libpairipcore` load |
| `oracle/vm_ctx_probe.js` | Java-layer probe (blocked by the native startup; kept for reference) |

Existing device traces reused: `stock-pc2.samples`, `clone-pc.samples`,
`stock-161981.prog`, `clone-161981.prog` (all in
`tmp-grid-lab/pairip-197500/`).
