# Session — 197500 Phase 2 P2.1: VM branch discovery (2026-11-30)

- **Goal:** find the VM program byte(s) that select the signature-check/tamper
  successor upstream of the 208958/83532 divergence, and produce a verified
  one-patch pack if possible.
- **Final verdict (§10): the branch condition is the native signature/package
  check result; the 197500 program-pack path is closed.** The clone never
  writes the success flag: the check slots `0x15cf0`, `0x18951`, `0x8b81`,
  `0x17fe0`, `0x1d53d` still hold the **asset bytes** (a pre-resume data watch
  on `prog+0x15cf0` fired **zero** times), while Play-signed stock writes
  `1`/`0x1a008d` there. There is no VM-side program constant/record to patch;
  rootless 197500 needs the package identity (closed) or a native VM patch.
- **Verdict (after the opcode-id trace, §8): negative — no viable
  runtime hook, and the pack approach is closed for 197500 without a full
  record-stream decoder.** The VM program is **not a stream of static
  instructions**: the `pc` field (`state+0xC`) is an **operand cursor**, and
  the opcode executed at a given cursor value is **runtime state**. The
  opcode-id trace shows the same cursor decoded with different opcode ids on
  stock vs clone (`168589`: clone 79, stock 33; 40 such disjoint cursors), and
  the two instruction streams share **no run of ≥7 dispatches**. The last
  common cursor `203513` runs the *same* opcode id (76) on both sides but takes
  different successors (clone `386938` → tamper, stock `226255` → success);
  the condition is a VM register fed by the check-result slots, not a
  selectable handler/key. Forcing it would need a native stack write or a
  `.text` hook (forbidden/detected), and faking the check is the closed
  identity matrix. The old anchor pcs (`161981`, `208958`, `208998`, `232637`,
  `83532`) are loop-body/cursor values, not the branch. The clone's fatal tail
  on the current install is `… 322517 → 229113 → 62607 → 62665`.
- **Tested candidate:** `offset 443126`, `04 00 → 08 00` (the record at the
  fatal jump). Applied on the real clone (`applied=1 offset=443126
  orig=0400 repl=0800`), crash **identical** (`+0x8b124`, same registers) →
  the bytes at the fatal cursor are not the discriminator.
- **Scope:** lab-only. No commits, no `.text` patch, no on-disk Grindr asset
  patch. Device payload restored to the K build `DC3F0ED4…`; pack JSON
  restored to the inert entry; no stock/`.plus` data touched.

---

## 1. Baseline reproduction (MI Note 2 `158892a4`, Android 15, `adb root`)

Embed rebuilt from the current tree (product seccomp `.so`, 45,448 B; engine
`unsupported` on kernel 4.4; VM patch enabled):

```text
GppSeccomp: mapsan rules=0x183 backend=unsupported kernel<5 reason=no_new_listener
GppSeccomp: pack rc=-1 status=unsupported versionCode=197500 rules=387
GppVmPatch: hook decrypt installed pkg=com.grindrapp.android.plus
GppVmPatch: hook executeVM installed pkg=com.grindrapp.android.plus
GppVmPatch: program name=t0egBZtxar30wj6o len=452278 fnv=4d4bf9d9fa357a4b
GppVmPatch: applied=1 offset=377229 orig=7d repl=7c fnv_after=fc3e420b8e8cf8ec
GppVmPatch: skip reason=already-patched
F/libc: Fatal signal 11 ... fault addr 0xe2f2e617cdfb5459
#00 pc 000000000008b124 .../split_config.arm64_v8a.apk!libpairipcore.so (offset 0x140c000)
x2/x20 = 0xe2f2e617cdfb5051, x11 = 0x33cf3
```

Log: `tmp-grid-lab/sigsys-b161981-p21-verify-20261130-204243.txt`.

## 2. Full pc-write traces (new)

The probe (`tools/realvm_obj_probe.c`, exec mode) logs every write of
`state+0xC` with the writer native pc (`DWPC pc=… ip=…`). Two full traces were
captured:

| Side | Device | Log | Events | Dispatch writes (`ip=0x69edc`) |
|---|---|---|---:|---:|
| Clone (`com.grindrapp.android.plus`, K payload) | MI Note 2 (Android 15) / gmsaas | `C:\Users\fabio\AppData\Local\Temp\opencode\gmsaas-realvm\dumps\realvm-obj.log` | 1,629,260 | 130,100 |
| Stock (`com.grindrapp.android`, Play 197500) | MI Note 2 (Android 15) | `C:\Users\fabio\AppData\Local\Temp\opencode\stockx-realvm.log` | 171,752 | 12,901 |

The stock trace needed a new stop condition: stock maps `libpairipcore.so`
**from the split APK** (`r-xp 0140c000 … split_config.arm64_v8a.apk`), not from
an extracted `libpairipcore.so` path, so the old `grep libpairipcore.so`
stop script never fired. New scripts on the device:

- `/data/local/tmp/stock_stop_on_lib.sh` — stops the stock main process when
  `r-xp 0140c000 .*split_config.arm64_v8a.apk` appears in `/proc/<pid>/maps`.
- `/data/local/tmp/realvm_stock_exec.sh` — exec-mode probe, dumps at 161981 /
  83532 / 111068.

Local copies: `tmp-grid-lab/pairip-197500/realvm_stock_exec.sh`,
`stock_stop_on_lib.sh` (LF-only; CRLF blank lines break `/system/bin/sh`).

## 3. What the pc sequence really is

The dispatcher writes the next instruction address at `0x69edc`
(`str w8,[sp,#0x64]`, state = `sp+0x58`). Every other `state+0xC` write comes
from an opcode decoder and advances an **operand cursor** (`pc+2`, `pc+4`,
`pc+0x16`, …). Consequences:

- `161981`, `208958`, `208998`, `232637`, `232681`, `25570`, `54444`,
  `137973` are **loop-body / cursor values**, not the signature branch.
  On the clone, `161981` is executed 116 times and always continues into the
  `232667…232681` / `25568…25588` loop family; it never jumps to `62665`.
- The clone's instruction stream (dispatch writes) is **129,868** entries
  before `62665`; stock is **12,901** entries and ends at `pc=0` (VM return).
- The clone's stream contains long **same-pc spin runs**: `199112 ×228`,
  `304055 ×91`, `372841 ×77`, `73148 ×50`, `291317 ×45`, `205379 ×41`,
  `175331 ×36`, … The stock stream has no comparable runs. This looks like a
  wait/timeout (the clone waits for a check that never succeeds), not a single
  compare.
- The clone's fatal tail (dispatch pcs):

```text
… 415593 415593 322453 322517 322521 229105 229113 369084 443126 → 62665
```

  `443126` is decoded by the native routine at `0x72a90`, which reads operands
  from a data record at `62661` and sets the next pc to `62665`; `62665` is
  the crash sequence. None of `322453…443126` is ever dispatched on stock.

## 4. The decisive finding: opcode is runtime state

The opcode-id trace (§8) shows the same cursor value dispatched with
**different opcode ids** on the two paths (disjoint sets at 40 cursors):

| Cursor | Clone oid | Stock oid |
|---|---:|---:|
| `168589` | 79 | 33 |
| `5019` | 33 | 79 |
| `440054` | 79 | 119 |
| `372378` | 180 | 79 |

The opcode id lives at `[sp+0x44]` and is written by the previous handler
(`0x5e744`, `0x61ccc`, `0x6a08c`), not read as a fixed field. The program bytes
at a cursor are therefore **not** a stable instruction; a one-byte patch at
that offset has no defined effect. This also explains why the earlier
emulator/JVM models could not reproduce 161981 and why the "branch byte" was
never found: the VM is a polymorphic threaded-code interpreter, not a fixed
bytecode.

The last cursor both sides execute, `203513`, is dispatched with the **same**
opcode id (76) on both sides but takes different successors:

| Side | Cursor 203513 | Next dispatch |
|---|---|---|
| Clone | oid 76 | `386938` (→ tamper tail) |
| Stock | oid 76 | `226255` (→ success) |

So the branch is **not** a handler selection; it is a data-dependent successor
computed by the oid-76 handler from a VM register (the program buffer around
`203513` is byte-identical; see §8.3).

Corroborating detail: the program body is a record stream with 2-byte length
markers (`04 00`, `08 00`, `02 00` appear at record boundaries, e.g. `443126`,
`62665`, `443098`); the `pc` field walks that stream.

## 5. Candidate set and results

| # | Candidate | Basis | Result |
|---|---|---|---|
| 0 | `377229 7d→7c` (inert) | existing pack | applied, no effect (control) |
| A | `443126 04 00→08 00` | fatal record length/type at the tamper jump | **applied** (`applied=1 offset=443126 orig=0400 repl=0800 fnv_after=144fb6392e86ff07`), crash **identical** (`+0x8b124`, same registers) → negative |
| B | `161981` tokens (`0x2c3cc`, `0x61792`, `0x61e58`, `0x62d7e`, `0x40fb3`) | earlier sessions | already tested, do not flip (161981 is a loop body, not the branch) |
| C | `208958/208998/232637/232681/25570/54444/137973` | old perf-sample anchors | cursor/loop values; not instructions (excluded by §3) |
| D | `0x3623c`, `0x40fb3`, `0x61792`, `0x61e58`, `0x62d7e`, `0x2c3cc` | runtime scratch slots | VM-written before read; excluded per plan |
| E | `443082/443084` record | operand cursor before the fatal dispatch | cursor value, not an instruction start; no defined byte meaning |

No candidate flipped the successor. The timebox stopped the discovery before a
full opcode-id decoder was built.

## 6. Why a one-patch pack is not derivable yet

The pack model (offset + original/replacement + FNV) assumes a **static**
instruction stream. This VM breaks that assumption:

1. `pc` is a cursor into a serialized, partly encrypted record stream.
2. The opcode executed at a cursor is derived from the previous handler's
   state (`[sp+0x44]`), so the same bytes decode differently on stock vs clone.
3. There are **no spin/timeout loops in the instruction stream**: the earlier
   hot runs (`199112 ×228`, …) were repeated *operand-cursor* writes in the
   DWPC trace, not dispatches. The clone does not wait; it takes the tamper
   branch at `203513`.

A fixed-offset byte patch can therefore be inert (candidate A) or change an
unrelated record; it cannot be shown to flip the branch without decoding the
state machine.

## 7. Next candidates (ordered)

1. **Decode the oid-76 handler / branch condition.** The handler table at
   `0xfbba` maps `oid → 0x6e0a8 + entry*4`; oid 76 reads as the default case in
   the current read, so `[sp+0x44]` at the pc write is the *next* id, not the
   executing one. Instrument the *handler entry* (`0x6e040`, `w1` before the
   call) and the state registers at `203513` to get the condition register and
   its producer. This is the only remaining path to a program-byte patch.
2. **Record/string decode.** `pairip.exe find-key` on the asset reports a key
   at `0x4b81f` (512-byte material) and `strings` already extracts the string
   bag; use it to decode the `443126`/`62661` and `203513` records.
3. **Do not iterate** identity/mapping/sanitizer/donor rules (closed) and do
   not patch `.text`. The runtime opcode-id/key hook is **not viable** (§8.4).

## 8. Opcode-id trace (2026-11-30, second pass)

### 8.1 Method

`tools/realvm_obj_probe.c` gained a `DISP` line: on every pc write from the
dispatcher (`ip == base + 0x69edc`) it reads the next opcode id at
`[sp+0x44]` and logs `(pc, oid, w20, w25)`; the line is emitted outside the
`(pc,ip)` dedup so repeated dispatches are kept. Build (NDK 27, static):

```text
aarch64-linux-android26-clang -O2 -Wall -static -fno-emulated-tls \
  -o realvm_obj_probe_p21.exe realvm_obj_probe.c
```

Device scripts (new): `p21_stop_on_split.sh` (stop when
`r-xp 0140c000 … split_config.arm64_v8a.apk` appears — the current clone maps
`libpairipcore` from its split APK, `extractNativeLibs=false`, like stock, so
the old `grep libpairipcore.so` script never fires), `p21_trace.sh` /
`p21_trace2.sh` (exec-mode probe, 90 s), `p21_trace_dump.sh` (+ `--dump-pc
203513`).

### 8.2 Streams

| Side | Dispatches | First | Last |
|---|---:|---|---|
| Clone (K payload + lab embed) | 13,363 | `199144` oid 44 | `62665` oid 2 (crash loop) |
| Stock (Play 197500) | 15,966 | `271448` oid 119 | `0` oid 122 (VM return) |

Both captures start mid-run (the data watch is armed after the first
`0x49f00` hit), so they are not aligned at the entry. Even so:

- The longest common **substring** of `(pc, oid)` is **6** (a repeated single
  pc); the longest common **pc** substring is also **6**. The two runs never
  execute the same 7-dispatch sequence.
- 1,686 cursors are common; 1,304 have the same oid set, 382 differ, and
  **40 are disjoint** (the same cursor runs a different opcode). Earliest by
  stock order: `168589` (clone oid 79, stock oid 33), context
  `… 237841/79 → 168589/79 → 205387/62` vs
  `… 315280/33 → 168589/33 → 108555/167`.

### 8.3 The branch at 203513

- Clone: `(203513, oid 76) → (386938, oid 167)`.
- Stock: `(203513, oid 76) → (226255, oid 150)`.
- Program buffer at the 203513 dispatch: 219 differing bytes in 50 ranges,
  **none in 203000…204000**. The differences are the known check-result slots
  (`0x15cf0`, `0x18951`, `0x61e58` = hashes/0 on the clone vs `1` on stock),
  canaries (`0x8b81`, `0x17fe0`, `0x1d53d`), the fd path templates
  (`0x50439`, `0x5cf9c`) and pointers. The branch condition is therefore a
  **VM register**, not a program byte at the branch.
- Probe patch test: at pc `203513`, `--dw-patch` wrote `1` to `0x15cf0`,
  `0x18951`, `0x61e58` (`DWPATCH … ok` ×3) and the clone still reached
  `62665` — the probe's write lands after the handler has read the condition
  (race), so a late slot patch cannot flip it.

### 8.4 Verdict

- **Runtime opcode-id/key hook: not viable.** The branch at `203513` runs the
  same oid (76) on both sides; there is no differing key to force. The
  divergence is the data-dependent successor (a VM register), and forcing it
  needs a native stack write at the dispatch or a `.text` hook — the former is
  racy from a supervisor, the latter is forbidden/detected. Faking the check
  result is the closed identity matrix.
- **No timeout.** The instruction stream has no spin loops; the earlier hot
  runs were operand-cursor repeats in the DWPC trace. The clone does not wait
  for a check; it takes the tamper branch.
- **Program-pack approach: closed for 197500** unless the oid-76 handler and
  its operand/condition encoding are decoded (§7.1). The fixed-offset model
  cannot work while the same cursor carries different opcode ids and the
  streams share no ≥7-dispatch run.
- Note: the current installed clone maps `libpairipcore.so` from its split APK
  at `0x140c000` (tombstone `offset 0x140c000`), i.e. `extractNativeLibs=false`
  like stock; the 27/11 clone mapped the extracted lib. This changes the maps
  data the VM sees and the tamper tail (`… 322517 → 229113 → 62607 → 62665`
  instead of the gmsaas `… 443126 → 62665`).

## 9. Artifacts and lab state

- Baseline log: `tmp-grid-lab/sigsys-b161981-p21-verify-20261130-204243.txt`.
- Candidate A log: `tmp-grid-lab/sigsys-b161981-p21-candA-443126-20261130-210234.txt`.
- Compact evidence: `tmp-grid-lab/pairip-197500/p21/`
  (`clone-dispatch.bin` 129,868 u32; `stock-dispatch.bin` 12,901 u32;
  `analysis.txt`, `tail.txt`, analysis scripts).
- Opcode-id trace logs (device, pulled):
  `C:\Users\fabio\AppData\Local\Temp\opencode\p21-clone2.log` (clone, 13,363
  DISP), `…\p21-stock.log` (stock, 15,966 DISP);
  `…\p21-clone3.state.203513`, `…\p21-stock3.state.203513` (VM state dumps);
  `…\p21-clone.prog.203513`, `…\p21-stock2.prog.203513` (program-buffer dumps
  at the branch, 219 diff bytes).
- Probe: `tmp-grid-lab/pairip-197500/tools/realvm_obj_probe.c` (DISP + STATE
  additions), `…\tools\realvm_obj_probe_p21.exe` (2,249,248 B, NDK 27 static);
  device scripts `p21_stop_on_split.sh`, `p21_trace.sh`, `p21_trace2.sh`,
  `p21_trace_dump.sh`, `p21_patch203513.sh` (local copies in
  `C:\Users\fabio\AppData\Local\Temp\opencode\`).
- Patch test: `/data/local/tmp/p21-patch203513.log` (`DWPATCH pc=203513` ×3,
  still `DISP pc=62665`).
- Full DWPC traces (first pass):
  `C:\Users\fabio\AppData\Local\Temp\opencode\gmsaas-realvm\dumps\realvm-obj.log`
  (clone), `C:\Users\fabio\AppData\Local\Temp\opencode\stockx-realvm.log`
  (stock).
- Device restore: payload `1561128190.apk` back to
  `dc3f0ed4f960ed47fb193e148e658d16f172c4c51208a8bc6220d6deeea224ee`
  (K build), uid 10212, mode 600; pack JSON back to the inert entry; stock
  untouched. Probe scripts left at `/data/local/tmp/` for reuse.
- No commits.

## 10. Producer trace and final verdict (third pass)

### 10.1 Instrumentation

- `realvm_obj_probe.c` gained:
  - an execute breakpoint at the opcode dispatch call `bl 0x6e040` (`0x69968`)
    logging `(w1 oid, w20 key, w25, sp)` (`EXEC` lines);
  - `--watch-slot <off>` (data watch on `prog+off`) and `--watch-addr <addr>`
    (pre-resume data watch on an absolute address), logging
    `SLOTW off ip pc val`.
- The exec ring is sparse (703 / 1,125 samples vs 15–19k dispatches): the
  kernel drops most samples on this 4.4 device, so `EXEC` is a spot check, not
  a full per-instruction trace. The `DISP` oid (from `[sp+0x44]`) is the
  reliable per-instruction id.
- `oid=76` at cursor `203513` is stable in **every** run (clone pass 1, clone
  pass 2, stock). The oid-76 case in the `0x6e040` table is the **default**
  (`0x82338`, the function epilogue): 145 of 186 table entries are the default.
  The instruction semantics at `203513` therefore live in the dispatch-key
  handler (constant `0x467941aa`), not in the oid case; the oid trace cannot
  isolate the branch by handler.

### 10.2 Check-slot producer

Program-buffer diff at the `203513` dispatch (clone vs stock, 219 bytes /
50 ranges) plus the asset comparison:

| Slot | Asset (clone value) | Stock value | Meaning |
|---|---|---|---|
| `0x15cf0` | `e9a3eeb187bf4364` (untouched) | `1` | success flag |
| `0x18951` | `b4bbded08b84f620` (untouched) | `1` | success flag |
| `0x8b81` | `c6f2224f5c29b56f` (untouched) | `0x1a008d` | canary/result |
| `0x17fe0` | `64701dc449a0354f` (untouched) | `0x1a008d` | canary/result |
| `0x1d53d` | `af3f03f968b639d7` (untouched) | `0x1a008d` | canary/result |
| `0x61e58` | `0x00` (written) | `1` | result |

The clone's `0x15cf0`/`0x18951`/`0x8b81`/`0x17fe0`/`0x1d53d` are **byte-equal
to the asset** — the VM never writes them on the clone. A pre-resume hardware
write watch on `prog+0x15cf0` (`0x79e1707630`, prog `0x79e16f1940`) fired
**zero** times during the whole clone run; the same slot is written `1` on
stock. The success-flag write simply does not happen in the clone process.

### 10.3 Verdict

- The branch at `203513` consumes a VM register derived from the **absence of
  the native check success write**, not from a VM-side program constant or
  record. There is nothing in the program buffer to flip: the success path is
  never executed, and the check slots stay at their asset values.
- The producer is the native signature/package check (the closed identity
  matrix: re-signed base APK, donor split, signing-block substitution and
  package/path/fd spoofs all fail). Forcing it would require the Play package
  identity or a native `.text` patch (forbidden; `.text` is hashed and
  detected).
- **197500 program-pack path: closed.** Rootless 197500 requires the package
  identity (not available) or a native VM patch; it is not reachable with a
  one-patch pack.
- Lab state: clone payload restored to K `DC3F0ED4…`; pack JSON/build back to
  the inert entry; stock untouched; no gmsaas instance; no commits.
