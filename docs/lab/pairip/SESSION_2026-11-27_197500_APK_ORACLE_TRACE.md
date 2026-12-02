# Session — 197500 PairIP: APK-read trace + 1-byte oracle

- **Goal:** find out what the PairIP VM actually checks on the APK before the
  `+0x8b124` selector crash, to choose between a static patch and a runtime
  shim/patch for Morphe B.
- **Result:** the VM does **not** verify the whole APK content, but it **does
  hash the `.text` of `libpairipcore.so`**. A static `.text` patch is detected;
  a runtime in-memory VM program patch (or a static program-asset patch, if the
  asset is not hashed) is the open road.
- **Scope:** lab-only; no commit.

## 1. APK-read trace (gmsaas, stock 197500 + Vector 3080)

The LOG mode of `libgpp_pairip_seccomp.so` now also traps `pread64`, `mmap` and
`fstat` on `.apk` fds (`app/src/main/cpp/gpp_pairip_seccomp.c`). The supervisor
serves `pread64` from the same fd and logs the offset, length, byte count and an
FNV-1a 64 of the bytes the VM receives; `mmap` logs the request and passes it
through; `fstat` logs the size. Only LOG mode installs these traps; SANITIZE is
unchanged.

Run: gmsaas recipe `gpp-a14-197500-alloy-final-verified` (Vector 3080, stock
197500 Play APK), Alloy LOG build
(`assembleAlloyDebug "-Pgpp.alloyLabMinimal=true" "-Pgpp.pairipLabMapsLog=true"`).
Log: `tmp-grid-lab/pairip-197500/gmsaas-apk-trace-3080-raw.txt`.

Key lines (timestamps 23:38:27):

```text
fstat   base.apk size=113288204
pread64 base.apk off=113222647 len=65557 n=65557 fnv=bdc7554428fbe59d
mmap    base.apk len=324598 prot=0x1 flags=0x1 off=112963584
... (runtime multidex loads: pread64 30/12 B + mmap per classes*.dex)
pread64 base.apk off=12429393 len=30
pread64 base.apk off=12429448 len=452278 fnv=c264fe9311e7aa6d   <- VM program
open    /proc/self/maps (5x), /proc/self/status (5x)
open    /proc/self/map_files/ + getdents64 (kept=4192+4176+720...)
readlinkat /proc/self/map_files/<range> -> split_config.arm64_v8a.apk
open    /proc/<pid>/task + getdents64 + per-thread comm
```

- `off=12429448 len=452278` is exactly `assets/t0egBZtxar30wj6o`; the logged
  FNV `c264fe9311e7aa6d` **matches the host FNV-1a 64 of that asset** (verified).
  So the VM program is read into memory with one `pread64`, then executed.
- The APK tail read (`off=113222647`, the last 65,557 bytes) and the tail
  `mmap` are the zip directory/signing block parse; the runtime also does the
  same for `ApkAssets`.
- No whole-file read of the APK appears in the trace.
- The LOG module itself (seccomp filter + helper threads) still makes the VM
  crash at `+0x8b124` after ~20 s, but the reads above are captured before it.

## 2. 1-byte oracle (A2 Lite, stock 197500, module denylisted)

Method: replace the installed `base.apk` / `split_config.arm64_v8a.apk` on disk
(root) with a byte-identical copy except for **one byte**, keep the original v3
signing block (the system does not re-verify at launch; the Java
`SignatureCheck` reads the package signature and passes). Control: stock APK
completes (`SignatureCheck: Signature check ok`, `License check succeeded`).

| Variant | Byte | Result |
|---|---|---|
| V1 `v1-local-extra` | local-header extra field of a `META-INF` version entry (inert) | **pass** |
| V2 `v2-resource` | data byte of `res/raw/drag_race_notification_sound.mp3` (stored, unused at startup) | **pass** |
| V3 `v3-dex-signature` | `classes2.dex` SHA-1 signature byte, DEX checksum recomputed | **inconclusive**: ART aborts on `dex_file_sha1 == external_dex_files_[i]->GetSha1()` (stale oat), not the VM |
| V4 `v4-lib-ident` | `lib/arm64-v8a/libpairipcore.so` ELF `e_ident` padding byte | **pass** |
| V5 `v5-text-nop` | `libpairipcore.so` `.text` NOP at vaddr `0x1a71c` (after `ret`, unreachable) | **crash** `+0x8b124`, fault `0xe2f2e617cdfb5459` |

Logs: `tmp-grid-lab/pairip-197500/oracle/a2lite-v*.log`; generator scripts in
`tmp-grid-lab/pairip-197500/oracle/` (`oracle_make2.py`, `oracle_make3.py`,
`oracle_make4.py`).

### Conclusions

- **The VM hashes `libpairipcore.so` `.text`** (V5 crash). A static patch of the
  check code in `.text` is therefore detected.
- **The VM does not verify the whole APK content**: the base APK's local
  headers, resources, and the native lib's ELF header are accepted (V1, V2,
  V4). The same-package control's crash is not an APK digest check.
- The **VM program asset** (`assets/t0egBZtxar30wj6o`, 452,278 B) lives in the
  base APK and is read by `pread64`; because base content is not checked, a
  **static program-asset patch** is a candidate **if the VM does not hash the
  asset itself** (not tested yet).
- The **DEX content check** is still unconfirmed (V3 hit the ART oat SHA-1
  check). The gate test's stubbed DEX crash is consistent with either a DEX
  check or the stub's changed Java behavior.
- The **runtime in-memory program patch** is the robust road: hook the asset
  read (or `ExecuteProgram`), patch the program buffer after it is loaded, and
  leave both the `.text` and the on-disk asset unchanged.

## 3. Lab state

- gmsaas instance stopped; trace log saved.
- A2 Lite: the on-disk experiments left the stock package unlaunchable after a
  reinstall from the Play APKs (`ActivityTaskManager` result `-92`, no process;
  the package's fs-verity/Play install state is the likely cause). Backups:
  `/data/local/tmp/base-orig.apk` (stock base) and
  `/data/local/tmp/split-orig.apk` (stock split). The `.plus` clone is
  untouched. Recommended: reinstall the stock app from the Play Store to
  restore the license/installer state, or restore the original app dir.
- Oracle artifacts (stock base/split, variants) are in
  `%TEMP%\opencode\oracle-197500\`.

## 4. Next

1. **Asset-hash test:** 1-byte inert change in the VM program asset (padding
   byte) on the stock app. Pass → a static program patch is viable; crash →
   the asset is hashed and the runtime patch is required.
2. **Offline harness:** `tmp-grid-lab/pairip-197500/re/emu_run2.py` already runs
   the 197500 program; use it to locate the check branch and the patch offset
   without a device.
3. **Runtime in-memory program patch:** hook the `pread64` of
   `assets/t0egBZtxar30wj6o` (or the `ExecuteProgram` call) and patch the
   program buffer at the check branch; no `.text`/asset file change, works on
   the 4.9/4.4 phones if the hook is a libc/Dobby hook.
4. **DEX content test** with the app's oat removed / a fresh install, if the
   DEX check matters for Morphe B.
