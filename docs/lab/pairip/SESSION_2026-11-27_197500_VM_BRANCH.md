# Session — 197500 PairIP: VM branch / program-buffer patch (offline harness B)

- **Date:** 2026-11-27
- **Goal:** use the offline Unicorn harness (`tmp-grid-lab/pairip-197500/re/emu_next.py`)
  to find the VM branch that detects a tampered program asset / tampered
  `libpairipcore.so` `.text`, and the program-buffer patch that makes the
  tampered VM follow the stock successor (83532) instead of the
  `libpairipcore+0x8b124` crash.
- **Result (short):** the harness reproduces the **terminal** crash exactly
  (vm pc 62665, selector `w11=0x33cf3`, fault `0xe2f2e617cdfb5459`) and gives a
  complete read/write bitmap + pc trace, but it **does not evaluate the `.text`
  hash** (the V5 NOP run is byte-identical) and it **never executes the device
  branch pc 161981**. The harness is a tamper model because its JVM/context
  model is incomplete. Filling the uninitialised selector slot at program
  offset `0x33cf3` with a valid readline object avoids `+0x8b124` and moves the
  failure to the status/EOF loop (the same state the device reached after its
  native branch patch). No clean stock-path patch was verified offline.
- **Scope:** lab-only, no commits, no product code changes.

## 1. Baseline and instrumentation

`re/emu_run2.py` is untouched; the copy is `re/emu_next.py`. New opt-in flags
(default behaviour unchanged): `--so-file`, `--readmap`, `--pclog`, `--pc-all`,
`--pc-lo/--pc-hi`, `--evt-lo/--evt-hi`, `--hashlog`, `--log49f`,
`--max-chunks`, `--slot-copy`, `--fake-stream`, `--fake-stream-fd`,
`--force-pc`. The old unconditional `pc==161981` program patch in
`on_pc_write2` is now gated behind `--legacy-pc161981`.

The 197500 state pc lives at `[x28+0xC]`; `STATE_PTR_G` (set by the
`0x349B8/0x38EA8/...` hooks) is now used by `vmpc_now()`, so the pc-dependent
instrumentation works (the old `0x6A3D8` ctx hook never fires in 197500).

Commands (from `tmp-grid-lab/pairip-197500/re`, venv Python 3.12 / Unicorn 2.1.4):

```powershell
..\..\venv-re\Scripts\python.exe emu_next.py stock --tag nextB-base
..\..\venv-re\Scripts\python.exe emu_next.py stock --tag nextB-map `
  --readmap --pclog --hashlog --log49f
```

Baseline (`nextB-base`, 19.7 s): same crash as the device tamper model.

```text
!!! INVALID MEM access=19 addr=0xe2f2e617cdfb5459 size=8 pc=0x8b124
UcError: Invalid memory read (UC_ERR_READ_UNMAPPED) pc=0x8b124
PROG buffer @0x20001c80 len=452278 differs_from_asset=485
```

Instrumented run (`nextB-map`, 19.6 s):

| Metric | Value |
|---|---|
| program buffer | `0x20001c80`, 452,278 B |
| bytes read | 80,477 |
| bytes written | 572 |
| never read and never written | 371,781 |
| state-pc writes captured (`pcseq-nextB-map.bin`) | 62,931 |
| vm pc at the crash | **62,665** (last pcseq entry) |
| vm pc 83532 in the trace | 5 hits, idx 56,704 / 56,779 / 56,854 / 56,929 / 57,004 |
| vm pc 161,981 in the trace | **0 hits** |

Artifacts: `readmap-nextB-map.bin`, `writemap-nextB-map.bin`,
`readcount-nextB-map.bin`, `firstreadpc-nextB-map.bin`,
`firstreadnat-nextB-map.bin`, `firstwritepc-nextB-map.bin`,
`pcseq-nextB-map.bin`, `prog-after-stock-nextB-map.bin`.

The terminal selector is logged directly:

```text
CALL49F vm=62665 w11=212211(0x33cf3) base=0x20001c80 prog=0x20001c80
        slot=0xe2f2e617cdfb5051 x0=0x101fec00 x1=0x101feb40
```

`0xe2f2e617cdfb5051` is exactly the asset qword at offset 212,211; the helper
does `ldr x8,[x20,#0x408]` with `x20=0xe2f2e617cdfb5051`, hence the fault
`+0x408 = 0xe2f2e617cdfb5459`. This is the same register/fault signature as
tombstone 24 (V5 device control). The slot at `0x33cf3` is read **once**, at
vm pc 62665, and is **never written** during the whole run
(`firstreadpc[212211]=62665`, `writemap[212211]=0`).

## 2. Inert asset bytes (deliverable for the device oracle)

Written to `re/next/INERT.txt` before the branch analysis. Primary:
offset **377,229** (`0x5C18D`), `0x7D -> 0x7C`, inside the largest
never-read/never-written run `376,814..377,644` (831 B). Backups: **205,316**
(`0x32204`), `0x93 -> 0x92`, never read but overwritten at vm pc 362,235;
**170,108** (`0x2987C`), `0x00 -> 0x01`, never read, overwritten at vm pc
445,453.

Harness verification: patched-asset runs `nextB-inert377229`,
`nextB-inert205316`, `nextB-inert170108` all have a **byte-identical
62,931-entry pc trace** to `nextB-map` and the same `+0x8b124` crash. The
`prog-after-*.bin` buffer is not deterministic (the VM fills 16 canary slots
from `/dev/urandom` at vm pc 415,593), so the pc trace is the comparison.

Device oracle (parallel subagent, `docs/lab/pairip/SESSION_2026-11-27_197500_ASSET_HASH.md`):
both 377,229 and 205,316 **passed** on the A2 Lite (startup VM, `SignatureCheck
ok`, `LoginActivity`/`LicenseActivity`, no `+0x8b124`), while the V5 `.text`
positive control still crashed. **The asset is not hashed as a whole-file
check.** A partial-range hash is not excluded.

## 3. Tamper runs

### 3.1 `.text` V5 NOP (`0x1a71c`, `0x1f -> 0x1e`)

Patched copy `re/next/libpairipcore-v5nop.so` (byte `0x1a71c ^= 0x01`, original
NOP `1f 20 03 d5` -> `1e 20 03 d5`), run with `--so-file`:

```powershell
..\..\venv-re\Scripts\python.exe emu_next.py stock --tag nextB-v5nop `
  --so-file next\libpairipcore-v5nop.so --pclog --readmap --hashlog --log49f
```

Result: **identical** to baseline — same 62,931-entry pc trace, same 80,477
reads / 572 writes, same `CALL49F vm=62665 w11=0x33cf3`, same crash. A second
pair with `--phdr-real` (dl_iterate reports `libpairipcore` base `0x0`, matching
the identity-mapped `.so`) was also identical (`nextB-phdr` vs
`nextB-phdr-v5`).

**Conclusion:** in the harness the `.text` byte is never read by the VM and no
`.text` hash comparison is reached. The `.text` check is outside the modelled
path (most likely Java `VMRunner.invoke` / a native pre-VM stage, or a JNI
context value the harness does not provide). The harness therefore cannot
locate the `.text` check branch.

### 3.2 FNV-1a-64 hash handlers

`--hashlog` shows the native handlers use FNV-1a-64 (offset basis
`0xcbf29ce484222325`, prime `0x100000001b3`). `FNHASHA` (`0x50afc`, the
`hash == expected; b.eq` handler) and `FNCMP1/2` (`0x50ac0`, `0x50b30`) **never
fire** on the harness path (`FNHASHA=0`, `FNCMP1=0`, `FNCMP2=0`). Only
`FNHASHB` (small 8-byte table hashes) fires (64 iterations). The only
`hash == expected` branch in the native handlers is therefore not executed in
the harness — consistent with §3.1.

### 3.3 Real device maps/status (`--maps-file`, `--status-file`, `--mapfiles-file`)

Fed the stock 197500 capture `tmp-grid-lab/pairip-197500/maps-capture/clean/`
(maps 326,112 B, status 984 B, 1,666 map_files entries) in `nextB-realmaps`.
The VM read the real maps/status and still crashed at the same
`CALL49F vm=62665 w11=0x33cf3`. The environment identity inputs are not the
missing piece.

## 4. What the harness's tamper path actually is

The harness is **always** on the tamper path: stock asset, inert asset,
V5 `.text`, real maps — all end at the same selector. The reason is the JVM
model: `executeVM` is entered with a one-element context array
(`["com.grindrapp.android"]`), while the real `VMRunner.invoke` passes a richer
`Object[]` and models Java I/O. The VM's third readline stream object is
therefore never created, and the selector reads raw asset bytes.

The final bytecode sequence (pcseq tail) is:

```text
... 415,593 (urandom canary fill)
    322,447..322,521  (open/read handler; stores 0x4d7 at 0x4067a and a buffer
                       pointer at 0x27cbc, then clears 0x27cbc)
    229,065..229,113
    369,082..369,114  (clears 0x27cbc)
    443,082..443,128
    62,607..62,665    (readline handler; w11 = 0x33cf3)
```

`62,665` is the last pc write before the `bl 0x8b0f0`. The device's tamper path
instead goes through pc **161,981** (`str` at `+0x5af30`, successor 83532) and
the clone write at `+0x49de8` (62665); the harness never executes either
`0x5af30` or pc 161,981. `--force-pc 62665=83532` only changes the stored state
field at `+0x49de8`; the handler continues and still calls `0x8b0f0`, so the
crash remains (`nextB-force83532`). The device patch at `+0x49de8` works because
it changes native control flow, not just the state pc.

## 5. Program-buffer slot patch (runtime) — crash moved, not fixed

The minimal runtime program-buffer patch is the **8-byte selector slot**
`prog + 0x33cf3` (212,211): point it at a valid readline object before the
`ldr x2,[x12,w11]` at `+0x49edc`. Harness experiments:

| Run | Patch | Result |
|---|---|---|
| `nextB-slotcopy` | copy slot 0x4e117 (maps) into 0x33cf3 at `+0x49edc` | source was already 0; helper got `x2=0`, returned -1, VM looped; killed at chunk 120 (619 s) |
| `nextB-fakestatus` | synthetic in-memory stream with the 984-B stock status text | readline succeeded (heap string `indrapp.android`), then EOF/status loop; 40 chunks, 176 s |
| `nextB-fakemaps` | fd-backed stream with the 326,112-B stock maps | readline succeeded, then EOF loop; 60 chunks, 267 s |

Patch shape used by `--fake-stream` (heap object, pointer written into
`prog+0x33cf3` at native `0x49edc`):

```text
obj+0x000 : int32 fd = -1 (or a harness fd)
obj+0x004 : 0x400-byte line buffer
obj+0x408 : u64 read pointer   -> obj+4
obj+0x410 : u64 end pointer    -> obj+4+len
prog+0x33cf3 : u64 obj
```

Result: `+0x8b124` is avoided, but the VM enters the same status/EOF loop the
device reached after the native branch + strlen patches (docs
`SESSION_2026-11-25_197500_VM_SELECTOR.md` §24-30). **This is a moved crash, not
a stock path.** The loop is not a raw spin: the pc lands inside the readline
handler's FNV line-hash loop; it keeps re-reading after EOF because the
expected line/key is never found. The content of the missing third stream is
unknown; status and maps were both tried.

## 6. Findings vs. device claims

Harness evidence (this session):

- terminal crash is exactly vm pc 62665 / slot 0x33cf3 / fault
  `0xe2f2e617cdfb5459`;
- the slot is never initialised in the harness;
- `.text` V5 NOP does not change any VM read/write or pc;
- the native FNV compare handler `0x50ab4` never executes;
- filling the slot with a valid stream avoids `+0x8b124` but loops at EOF;
- pc 161,981 and the stock successor 83,532 are not reachable on the harness
  path.

Device evidence (parallel subagent / earlier sessions, kept separate):

- the VM program asset is **not** whole-file hashed (inert bytes pass);
- the V5 `.text` NOP still crashes at `+0x8b124` (check live);
- the device tamper path goes through pc 161,981 and the stock successor is
  83,532; a native `+0x49de8` patch flips the branch but then hits
  `strlen(NULL)` and the status/EOF loop.

## 7. Open questions / next

1. **The `.text` check is not in the VM program path the harness models.**
   Instrument the Java side (`VMRunner.invoke`) or the native pre-VM code, or
   supply the real 5-element context array. The harness's one-element context is
   the likely reason the tamper path is unconditional.
2. **Identify the third readline stream.** It is created without an `openat`
   (no failed open in the log), so it is an in-memory/Java-provided stream. The
   `getResource('/AndroidManifest.xml')` + `URL` sequence and the heap string
   `environ` are the candidates. Feeding the real manifest/status/maps content
   did not stop the EOF loop; the parser is looking for a specific key.
3. **The 83532 flip needs native control flow**, not the state pc field: a
   harness patch at `+0x49de8` must branch to the 83532 handler (or skip the
   `bl 0x8b0f0` with a valid result). The device already has that patch; the
   remaining blocker is the readline result/status loop.
4. A partial-range asset hash is still possible (device caveat); prefer inert
   or runtime-overwritten bytes for static patches.

## 8. Artifacts

| Path | Content |
|---|---|
| `re/emu_next.py` | instrumented harness copy (original `emu_run2.py` untouched) |
| `re/next/INERT.txt` | inert asset candidates + harness evidence |
| `re/next/asset-inert-*.bin` | patched assets for the three candidates |
| `re/next/libpairipcore-v5nop.so` | V5 `.text` NOP copy |
| `re/emu2-stock-nextB-base.log` | baseline |
| `re/emu2-stock-nextB-map.log` | bitmap/pc/hash instrumentation |
| `re/emu2-stock-nextB-v5nop.log` | V5 `.text` tamper (identical trace) |
| `re/emu2-stock-nextB-phdr*.log` | `--phdr-real` pair (identical) |
| `re/emu2-stock-nextB-realmaps.log` | real device maps/status |
| `re/emu2-stock-nextB-slotcopy.log` | slot copy experiment |
| `re/emu2-stock-nextB-fakestatus.log` | status stream experiment |
| `re/emu2-stock-nextB-fakemaps.log` | maps stream experiment |
| `re/emu2-stock-nextB-force83532.log` | state-pc force (still crashes) |
| `re/readmap-nextB-map.bin`, `writemap-nextB-map.bin` | 452,278-byte bitmaps |
| `re/readcount-nextB-map.bin`, `firstreadpc-nextB-map.bin`, `firstreadnat-nextB-map.bin`, `firstwritepc-nextB-map.bin` | per-byte read counts / first reader / first writer |
| `re/pcseq-nextB-map.bin` | 62,931 u32 state-pc writes |
