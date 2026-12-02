# Session — 197500 PairIP: VM program-asset hash oracle (A2 Lite)

- **Date:** 2026-11-27 (device runs 07:35–07:51 CET)
- **Goal:** decide whether the PairIP VM hashes the VM program asset
  `assets/t0egBZtxar30wj6o` (452,278 B) at startup, i.e. whether a **static
  program-asset patch** is viable for Morphe B or a runtime in-memory patch is
  required.
- **Verdict:** **NOT HASHED as a whole-file check.** Two independent single-byte
  changes inside the asset (offset 377,229 and 205,316) both passed: the app
  loaded `libpairipcore.so`, ran the startup VM, and reached
  `LoginActivity`/`LicenseActivity` with **no `+0x8b124` crash and no new
  tombstone**. The `.text` hash check is still active (positive control crashed
  as expected).
- **Scope:** lab-only, no commits, stock `com.grindrapp.android` only. The
  `.plus` clone and the Manager were not touched.

## 1. Device / install under test

| Item | Value |
|---|---|
| Device | Mi A2 Lite (`daisy`), serial `17a3c47f0305`, LineageOS/Evolution X 10 |
| User state | `RUNNING_UNLOCKED`, `svc power stayon true` |
| Package | `com.grindrapp.android`, versionCode **197500**, versionName 26.25.0 |
| Installer | `installerPackageName=null` (gplay/adb install, runs the PairIP VM) |
| codePath | `/data/app/~~v3b8d2NzFdDidFsMvaZ1fA==/com.grindrapp.android-0y9VHXF8U1r4VTZPGVuV0w==` |
| base.apk | 113,288,204 B, SHA-256 `64236c47cf9f18d970259686a266e35c0ff33f2488edf6348a5e87a44311325d` |
| split_config.arm64_v8a.apk | 25,487,263 B, SHA-256 `75dfc931ef9435ee3e3b5272814d914d3947dedd6fda8c9ea349650439a14b18` |
| Asset | `assets/t0egBZtxar30wj6o`, stored (zip method 0), file offset **12,429,448**, 452,278 B |

The asset header at 12,429,448 was verified before patching:
`00 49 41 50 02 00 00 00` (`\0IAP`, version 2), followed by the 32-byte field at
asset `+8` and the body at `+40`.

## 2. Control — stock install runs the VM

`am force-stop` → `logcat -c` → `am start -W -n
com.grindrapp.android/.HomeActivityOriginal` → 20 s → logcat.

```text
07:35:57.197 ActivityTaskManager: START .../.HomeActivityOriginal ... result code=0
07:35:58.650 nativeloader: Load .../split_config.arm64_v8a.apk!/lib/arm64-v8a/libpairipcore.so ... ok
07:35:58.970 SignatureCheck: Signature check ok
07:36:00.842 ActivityTaskManager: START .../com.pairip.licensecheck.LicenseActivity
07:36:01.798 ActivityManager: Process com.grindrapp.android (pid 23301) has died: fg TOP
```

No `SIGSEGV`, no new tombstone. The process dies at the **license gate** after
the VM (known state after the 00:49 reinstall); that is expected and does not
affect the oracle, because the VM integrity check fires earlier (see §3).

Log: `tmp-grid-lab/pairip-197500/oracle/a2lite-asset-control.log`.

## 3. Positive control — the check is active on this install

Replaced only the installed split with the existing V5 split
(`/data/local/tmp/split-v5.apk`: one byte `0x1f -> 0x1e` in the `libpairipcore.so`
`.text` NOP at vaddr `0x1a71c`; 1-byte diff at split offset 21,128,989), launched,
then restored the stock split.

```text
07:37:04.724 ActivityTaskManager: START .../.HomeActivityOriginal ... result code=0
07:37:05.877 nativeloader: Load .../libpairipcore.so ... ok
07:37:06.052 libc: Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459 in tid 24148
07:37:06.491 DEBUG: #00 pc 000000000008b124 .../split_config.arm64_v8a.apk!libpairipcore.so (offset 0x140c000)
07:37:06.531 tombstoned: Tombstone written to: tombstone_24
07:37:06.600 ActivityManager: Process com.grindrapp.android (pid 24148) has died: fg TOP
```

Tombstone 24 (head in
`tmp-grid-lab/pairip-197500/oracle/a2lite-asset-poscontrol-tombstone_24-head.txt`):

```text
Process uptime: 2s
signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459
    x2  e2f2e617cdfb5051   x11 0000000000033cf3   x20 e2f2e617cdfb5051
    lr  0000007c81b4af04   sp  0000007ffc8c6510   pc  0000007c81b8c124
backtrace:
      #00 pc 000000000008b124  .../libpairipcore.so (offset 0x140c000)
```

This is the same signature as the earlier `a2lite-v5-text-nop.log`; the rerun
proves the check is still live on the **current** install (new app dir, new
`base.apk`), not only on the pre-reinstall one.

Log: `tmp-grid-lab/pairip-197500/oracle/a2lite-asset-poscontrol-v5.log`.

## 4. Inert byte selection (offline harness B)

`tmp-grid-lab/pairip-197500/re/next/INERT.txt` (written by the parallel
offline-harness subagent) provides byte-level read/write bitmaps of the 452,278-B
program buffer plus patched-asset verification runs.

- Primary candidate: asset offset **377,229** (`0x5C18D`), original **0x7D**,
  changed to **0x7C**. It lies in the largest never-read/never-written run
  `376,814..377,644` (831 B), ~2.5 KB from the nearest VM-fetched instruction;
  the patched-asset harness run had a byte-identical 62,931-entry pc trace.
- Backup candidate: asset offset **205,316** (`0x32204`), original **0x93**,
  changed to **0x92**. Never read; the VM overwrites the 4-byte slot at vm pc
  362235 before any read on the harness path.
- Harness caveat (quoted from `INERT.txt`): the offline harness only exercises
  the **tamper path** (it ends at `+0x8b124` even with the stock asset), so its
  "never read" result does not by itself prove the byte is unused on the stock
  device path. The device oracle below is the authoritative test.

Both bytes were tested on the device, one at a time.

## 5. Patched APKs

Generator: `tmp-grid-lab/pairip-197500/oracle/asset_make.py` (verifies the asset
magic, the stored zip method, the local-header data offset, and that exactly one
byte differs).

| Test | Asset offset | File offset | Byte | Patched base SHA-256 |
|---|---|---|---|---|
| Primary | 377,229 (`0x5C18D`) | 12,806,677 | `0x7D -> 0x7C` | `a03168db21aeba62b62c4e70702c2d4b4ff26f34bb168cb0e49c4df900588ff9` |
| Backup | 205,316 (`0x32204`) | 12,634,764 | `0x93 -> 0x92` | `9e69b9061975cfbbda562a5a6374480c9968a14636a7fed611b74ff352a48cc7` |

Zip-structure check (host, stock vs patched):

```text
stock:        size=113288204 eocd=113288182 cd_off=112963584 cd_size=324598 sigblock_magic=112963568
asset-377229: size=113288204 eocd=113288182 cd_off=112963584 cd_size=324598 sigblock_magic=112963568
  diffs_vs_stock=[12806677]  cd_identical=True  sigblock_region_identical=True
asset-205316: size=113288204 eocd=113288182 cd_off=112963584 cd_size=324598 sigblock_magic=112963568
  diffs_vs_stock=[12634764]  cd_identical=True  sigblock_region_identical=True
```

Only the asset data byte changed; the local headers, central directory and the
APK Signing Block are byte-identical. (The v2/v3 digests are therefore stale, as
in the earlier V1/V2 oracle runs; the system does not re-verify at launch — see
`SignatureCheck: Signature check ok` in every run.)

Device-side check of the installed primary APK (after install):

```text
$ dd if=.../base.apk bs=1 skip=12806672 count=16 | od -An -tx1
 8b a3 1b d3 a8 7c ae 42 04 00 02 1c 46 e0 95 9b     # 0x7c at the patched slot
$ sha256sum .../base.apk
a03168db21aeba62b62c4e70702c2d4b4ff26f34bb168cb0e49c4df900588ff9
```

## 6. Install / launch / restore procedure

Helper pushed to `/data/local/tmp/a2lite-install-base.sh`:

```sh
#!/system/bin/sh
set -e
SRC="$1"; APP="$2"; DST="$APP/base.apk"
cp "$SRC" "$DST"
chown system:system "$DST"
chmod 644 "$DST"
chcon u:object_r:apk_data_file:s0 "$DST" 2>/dev/null || true
restorecon "$DST" 2>/dev/null || true
ls -lZ "$DST"; sha256sum "$DST"
```

Per test (host PowerShell; `$ADB = C:\devbin\android-sdk\platform-tools\adb.exe`):

```powershell
& $ADB -s 17a3c47f0305 push tmp-grid-lab\pairip-197500\oracle\base-asset-377229.apk /data/local/tmp/base-asset-377229.apk
& $ADB -s 17a3c47f0305 shell "am force-stop com.grindrapp.android"
& $ADB -s 17a3c47f0305 shell 'su -c "sh /data/local/tmp/a2lite-install-base.sh /data/local/tmp/base-asset-377229.apk /data/app/~~v3b8d2NzFdDidFsMvaZ1fA==/com.grindrapp.android-0y9VHXF8U1r4VTZPGVuV0w=="'
& $ADB -s 17a3c47f0305 logcat -c
& $ADB -s 17a3c47f0305 shell "am start -W -n com.grindrapp.android/.HomeActivityOriginal"
Start-Sleep -Seconds 30
& $ADB -s 17a3c47f0305 logcat -d -v threadtime | Out-File ...\a2lite-asset-377229.log
```

Split replacement used the same script shape with
`split_config.arm64_v8a.apk` (`/data/local/tmp/a2lite-install-split.sh`).

Restore used the same commands with `/data/local/tmp/base-orig.apk` and
`/data/local/tmp/split-orig.apk`. The device app dir path must be re-read from
`pm path com.grindrapp.android` after any reinstall.

## 7. Results

| Run | Asset change | libpairipcore load | `+0x8b124` / tombstone | Outcome |
|---|---|---|---|---|
| Control (stock) | none | 07:35:58.650 | no | `SignatureCheck ok`; LicenseActivity; died 07:36:01.798 |
| Positive control (V5 split) | `.text` NOP `0x1f->0x1e` | 07:37:05.877 | **yes** (fault `0xe2f2e617cdfb5459`, tombstone_24) | died 07:37:06.600 |
| **Primary asset** | asset 377,229 `0x7D->0x7C` | 07:48:49.703 | **no** | `SignatureCheck ok`; LicenseActivity; died 07:48:51.916 |
| **Backup asset** | asset 205,316 `0x93->0x92` | 07:49:54.116 | **no** | `SignatureCheck ok`; LicenseActivity; died 07:49:55.959 |
| Restored stock | none | 07:50:35.275 | no | `SignatureCheck ok`; LicenseActivity; died 07:50:37.648 |

Primary asset run (log
`tmp-grid-lab/pairip-197500/oracle/a2lite-asset-377229.log`):

```text
07:48:49.703 nativeloader: Load .../libpairipcore.so ... ok
07:48:50.012 SignatureCheck: Signature check ok
07:48:51.326 ActivityTaskManager: START .../.ui.login.LoginActivity (has extras)
07:48:51.358 ActivityTaskManager: START .../com.pairip.licensecheck.LicenseActivity
07:48:51.916 ActivityManager: Process com.grindrapp.android (pid 27877) has died: fg TOP
```

No `Fatal signal`, no `Tombstone written`, no `8b124` in either asset log
(`SIGSEGV=0 tombstone=0 8b124=0`). `/data/tombstones` still ends at
`tombstone_24` (07:37, the positive control); no tombstone was created by the
asset runs.

Backup asset run (log
`tmp-grid-lab/pairip-197500/oracle/a2lite-asset-205316.log`): same shape —
load 07:49:54.116, `SignatureCheck ok`, LicenseActivity 07:49:55.715, died
07:49:55.959, no crash.

## 8. Verdict and caveats

**Verdict: the VM program asset is NOT hashed as a whole-file check.** A
whole-asset digest would have rejected either single-byte change with the same
tamper failure the V5 `.text` patch produced; instead both runs completed the
startup VM and proceeded to the license gate. A **static program-asset patch is
viable** for bytes that are not functionally live on the startup path.

Caveats:

1. **Two points, not a proof of every sub-range.** A partial hash covering a
   sub-range that excludes both 377,229 and 205,316 cannot be excluded by two
   samples; no evidence of one was found. For Morphe B, patch bytes that are
   functionally inert or runtime-overwritten (or prefer the in-memory patch for
   functional code).
2. **The failure signature assumption.** The oracle uses `+0x8b124` /
   fault `0xe2f2e617cdfb5459` as the tamper signal, because that is how the
   `.text` check fails. An asset check that failed silently (early return
   without a crash) would look like a pass in this window; however, the app
   reached `LoginActivity`/`LicenseActivity`, i.e. the startup VM returned
   normally rather than aborting.
3. **Offline harness path.** `INERT.txt`'s read/write bitmaps come from a run
   that ends on the tamper path; the device stock-path result above is the
   authoritative evidence.
4. **License gate.** The current install cannot reach Home (LicenseActivity,
   process dies ~1.9 s after the VM). The oracle does not depend on Home; the
   positive control shows the VM check fires ~0.2 s after `libpairipcore.so`
   loads, well before the license gate.
5. **Stale signatures/CRCs.** The patched APKs have stale v2/v3 digests and a
   stale zip CRC for the asset entry; launch still succeeds (same as V1/V2).
   This is a lab method, not a shippable patch path by itself.

## 9. Restore state

- `base.apk` restored from `/data/local/tmp/base-orig.apk`:
  SHA-256 `64236c47cf9f18d970259686a266e35c0ff33f2488edf6348a5e87a44311325d`.
- `split_config.arm64_v8a.apk` restored from `/data/local/tmp/split-orig.apk`:
  SHA-256 `75dfc931ef9435ee3e3b5272814d914d3947dedd6fda8c9ea349650439a14b18`.
- Restored run: `SignatureCheck ok`, LicenseActivity, no `+0x8b124`, no new
  tombstone; latest tombstone remains `tombstone_24` (positive control).
- Device left `RUNNING_UNLOCKED`, awake (`stay_on_while_plugged_in=15`).
- Patched APKs removed from `/data/local/tmp`; host copies remain under
  `tmp-grid-lab/pairip-197500/oracle/`.

## 10. Artifacts

| Path | Content |
|---|---|
| `oracle/a2lite-asset-control.log` | stock control run |
| `oracle/a2lite-asset-poscontrol-v5.log` | V5 split positive control |
| `oracle/a2lite-asset-poscontrol-tombstone_24-head.txt` | tombstone 24 head/registers |
| `oracle/a2lite-asset-377229.log` | primary asset test |
| `oracle/a2lite-asset-205316.log` | backup asset test |
| `oracle/a2lite-asset-restored.log` | post-restore control |
| `oracle/base-asset-377229.apk` (+ `.json`) | patched base, primary |
| `oracle/base-asset-205316.apk` (+ `.json`) | patched base, backup |
| `oracle/asset_make.py` | one-byte asset patch generator/verifier |
| `re/next/INERT.txt` | harness B inert-byte candidates and evidence |
