# Session — 197500 PairIP: VM program-asset hash oracle (MI Note 2, cross-check)

- **Date:** 2026-11-27 (device runs 07:43–07:58 CET)
- **Goal:** independently reproduce the asset-hash oracle from
  `SESSION_2026-11-27_197500_ASSET_HASH.md` (A2 Lite) on a second device,
  Android 15, to decide whether the PairIP VM hashes the VM program asset
  `assets/t0egBZtxar30wj6o` (452,278 B) as a whole file, i.e. whether a
  **static program-asset patch** is viable or a runtime in-memory patch is
  required.
- **Verdict:** **NOT HASHED as a whole-file check.** Both single-byte asset
  changes (offset 377,229 and 205,316) passed on the MI Note 2: the app loaded
  `libpairipcore.so`, printed `SignatureCheck: Signature check ok`, ran the
  startup VM, reached `LicenseActivity`, and produced **no `+0x8b124` crash and
  no new tombstone**. Positive control (V5 `.text` NOP) crashed at
  `libpairipcore+0x8b124` with the exact same fault address as the A2 Lite, so
  the integrity check is live on this device/OS.
- **Scope:** lab-only, no commits, stock `com.grindrapp.android` only. The
  `.plus` clone and the Manager were not touched; no data was wiped.

## 1. Device / install under test

| Item | Value |
|---|---|
| Device | Xiaomi MI Note 2 (`scorpio`), serial `158892a4` |
| OS | LineageOS 22.2 (Android 15, SDK 35), build `lineage_scorpio-userdebug 15 BP1A.250505.005` |
| Root | `adb root` (adbd as root, `uid=0`, context `u:r:su:s0`); Magisk 31.1 present |
| User state | `RUNNING_UNLOCKED`, `svc power stayon true` |
| Package | `com.grindrapp.android`, versionCode **197500**, versionName 26.25.0 |
| Install | `adb install-multiple` → `packageSource=1` (local install, runs the PairIP VM) |
| codePath | `/data/app/~~k3dfH_71p3eSqLQiSVCkLQ==/com.grindrapp.android-mI6JWLDU8_xInj30z_7DOw==` |
| base.apk | 113,288,204 B, SHA-256 `64236c47cf9f18d970259686a266e35c0ff33f2488edf6348a5e87a44311325d` |
| split_config.arm64_v8a.apk | 25,487,263 B, SHA-256 `75dfc931ef9435ee3e3b5272814d914d3947dedd6fda8c9ea349650439a14b18` |
| split_config.xxhdpi.apk | 9,556,127 B, SHA-256 `c9cc420a0d99e88a648b6a7183abe2b73724b479720b00ad625232b4ee770523` |
| Asset | `assets/t0egBZtxar30wj6o`, stored (zip method 0), file offset **12,429,448**, 452,278 B |

The stock APKs are byte-identical to the A2 Lite set (same SHA-256), so this run
isolates the **device/OS** variable (Android 10 vs Android 15), not the input.

Install (only the stock package; the `.plus` clone was already installed and was
left alone):

```powershell
adb -s 158892a4 root
adb -s 158892a4 install-multiple -r -d `
  tmp-grid-lab\pairip-197500\base.apk `
  tmp-grid-lab\pairip-197500\split_config.arm64_v8a.apk `
  tmp-grid-lab\pairip-197500\split_config.xxhdpi.apk
```

`pm path` reported all three APKs under the codePath above; `dumpsys package`
reported `versionCode=197500 versionName=26.25.0 packageSource=1`.

Installed asset header verified at 12,429,448:

```text
00 49 41 50 02 00 00 00
```

(`\0IAP`, version 2, 32-byte field at asset `+8`, body at `+40`.)

## 2. Control — stock install runs the VM, no VM crash

`am force-stop` → `logcat -c` → `am start -W -n
com.grindrapp.android/.HomeActivityOriginal` → 25 s → logcat.

```text
07:43:46.139 25231 D nativeloader: Load .../split_config.arm64_v8a.apk!/lib/arm64-v8a/libpairipcore.so ... ok
07:43:46.345 25231 I SignatureCheck: Signature check ok
07:43:47.757 ActivityTaskManager: START u0 {cmp=com.grindrapp.android/com.pairip.licensecheck.LicenseActivity}
07:43:48.xxx ActivityManager: Process com.grindrapp.android (pid 25231) has died: fg TOP
```

No `Fatal signal`, no `SIGSEGV`, no new tombstone. The process dies at the
**license gate** after the VM (the license check cannot pass for an unsigned
local install); that is expected and is not the oracle signal. The integrity
check fires earlier (see §3).

Log: `tmp-grid-lab/pairip-197500/oracle/minote2-asset-control.log`.

Note: `am start -W` reports
`Activity: com.android.vending/...MainActivity` because `LicenseActivity`
redirects to Play; it is the same behaviour in control and patched runs.

## 3. Positive control — the check is active on Android 15

Generated the V5 split from the stock split with
`tmp-grid-lab/pairip-197500/oracle/oracle_make4.py` (one byte `0x1f -> 0x1e`
in the `libpairipcore.so` `.text` NOP at vaddr `0x1a71c`, split file offset
21,128,988), pushed it, root-replaced the installed split with `cat >`,
preserving `system:system`, mode 644 and `u:object_r:apk_data_file:s0`,
force-stopped, launched, then restored the stock split (md5 verified).

```text
07:44:36.468 25465 D nativeloader: Load .../libpairipcore.so ... ok
07:44:36.586 25465 F libc: Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459 in tid 25465
07:44:36.947 25487 F DEBUG: signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459
07:44:36.947 25487 F DEBUG:       #00 pc 000000000008b124  .../split_config.arm64_v8a.apk!libpairipcore.so (offset 0x140c000)
```

Tombstone `tombstone_03` (pulled to
`tmp-grid-lab/pairip-197500/oracle/minote2-poscontrol-tombstone_03.txt`):

```text
signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459
    x0  0000007fd86645c0  x1  0000007fd8664500  x2  e2f2e617cdfb5051  x3  000000000000129e
backtrace:
      #00 pc 000000000008b124  .../libpairipcore.so (offset 0x140c000)
```

Identical signature to the A2 Lite (`fault addr 0xe2f2e617cdfb5459`, pc
`+0x8b124`, `x2/x20 = e2f2e617cdfb5051`). The VM integrity check is therefore
live and device-independent for this APK set.

Log: `tmp-grid-lab/pairip-197500/oracle/minote2-asset-poscontrol-v5.log`.

## 4. Asset patch #1 — offset 377,229 (`0x5C18D`), `0x7D -> 0x7C`

Byte chosen from `tmp-grid-lab/pairip-197500/re/next/INERT.txt` (primary
candidate): never read and never written in the offline harness, inside the
largest never-touched run `376814..377644`, and the patched-asset harness run
had a byte-identical 62,931-entry VM pc trace.

Built with `asset_make.py` (asserts exactly one differing byte, stored zip
entry, header unchanged, v3 signing block untouched):

```powershell
tmp-grid-lab\venv-re\Scripts\python.exe `
  tmp-grid-lab\pairip-197500\oracle\asset_make.py `
  tmp-grid-lab\pairip-197500\base.apk 377229 0x01 `
  tmp-grid-lab\pairip-197500\oracle\base-asset-377229.apk
```

| Property | Value |
|---|---|
| Asset offset | 377,229 (`0x5C18D`) |
| File offset | 12,806,677 (= 12,429,448 + 377,229) |
| Byte | `0x7D` → `0x7C` |
| Size | 113,288,204 B (unchanged) |
| Diff vs stock base | exactly 1 byte (`[12806677]`) |
| SHA-256 | `a03168db21aeba62b62c4e70702c2d4b4ff26f34bb168cb0e49c4df900588ff9` |

Installed by `adb push` to `/data/local/tmp` + root `cat > <installed base>`
(preserves inode owner/mode/SELinux context), force-stop, `logcat -c`, launch,
30 s, logcat + tombstones. Run twice.

```text
07:47:39.108 25574 D nativeloader: Load .../libpairipcore.so ... ok
07:47:39.300 25574 I SignatureCheck: Signature check ok
07:47:40.550 ActivityTaskManager: START u0 {cmp=com.grindrapp.android/com.pairip.licensecheck.LicenseActivity}
07:47:40.883 ActivityManager: Process com.grindrapp.android (pid 25574) has died: fg TOP
```

Second run (07:48) identical: `SignatureCheck: Signature check ok`, no VM crash.
No `Fatal signal`, no `SIGSEGV`, no new tombstone (latest is still
`tombstone_03` from the positive control at 07:44).

Logs: `minote2-asset-377229.log`, `minote2-asset-377229-run2.log`.

## 5. Asset patch #2 — offset 205,316 (`0x32204`), `0x93 -> 0x92`

Backup candidate from `INERT.txt`: never read on the baseline path and the VM
**overwrites** these 4 bytes at vm pc 362235, i.e. the asset value is replaced
before any read.

```powershell
tmp-grid-lab\venv-re\Scripts\python.exe `
  tmp-grid-lab\pairip-197500\oracle\asset_make.py `
  tmp-grid-lab\pairip-197500\base.apk 205316 0x01 `
  tmp-grid-lab\pairip-197500\oracle\base-asset-205316.apk
```

| Property | Value |
|---|---|
| Asset offset | 205,316 (`0x32204`) |
| File offset | 12,634,764 |
| Byte | `0x93` → `0x92` |
| Diff vs stock base | exactly 1 byte (`[12634764]`) |
| SHA-256 | `9e69b9061975cfbbda562a5a6374480c9968a14636a7fed611b74ff352a48cc7` |

```text
07:56:58.486 26196 I SignatureCheck: Signature check ok
07:56:59.829 ActivityTaskManager: START u0 {cmp=com.grindrapp.android/com.pairip.licensecheck.LicenseActivity}
07:57:00.120 ActivityManager: Process com.grindrapp.android (pid 26196) has died: fg TOP
```

No VM crash, no new tombstone. Log: `minote2-asset-205316.log`.

## 6. Restore and final control

Stock base restored with the same `cat >` method; md5 matches the host
`base.apk` exactly (`e546dd232fdfb14ce9f5c0f70340ea68`), both patched bytes are
back to `0x7D` and `0x93`, owner/context unchanged
(`system:system u:object_r:apk_data_file:s0`, mode 644). Stock split restored
earlier (md5 `30c609bcf594758066cd0fecb8842166`).

Final control launch (07:57): `SignatureCheck: Signature check ok`,
`LicenseActivity`, process death at the license gate, **no `+0x8b124`, no new
tombstone**. Log: `minote2-asset-restored.log`.

The `.plus` clone is still installed and untouched:
`/data/app/~~sufBxRbM6_ch4op-omJ7Jw==/com.grindrapp.android.plus-TPNxAEMm2G5hGlHkPGJsfg==/base.apk`.
Device left unlocked with `svc power stayon true`.

## 7. Verdict and caveats

**Cross-device verdict (A2 Lite Android 10 + MI Note 2 Android 15): the PairIP
197500 VM program asset is not hashed as a whole file.** Two distinct bytes in
the never-read body region survive a real launch on both devices while the VM
still runs (`SignatureCheck ok`) and while the V5 `.text` positive control
crashes identically on both. A static patch of these asset regions is viable;
a byte-level integrity check over the whole asset does **not** exist.

Caveats, stated plainly:

1. **"Not hashed" is proven for the tested regions, not for every byte.** Both
   tested offsets are in the harness's never-read/never-written set. A hash
   could still cover a subset (e.g. the VM code pages) — the V5 result proves
   the `.text` of `libpairipcore.so` is checked, but says nothing about which
   asset bytes are hashed. Patching a *read/executed* asset byte remains
   untested and may still trip the check or change behaviour.
2. The offline harness only exercises the tamper path; the stock path may read
   bytes the harness did not. The device pass shows the two chosen bytes are
   inert on the real stock path on both OS versions, which is the stronger
   statement for these two offsets.
3. The oracle cannot distinguish "asset not hashed" from "byte outside the
   hash range"; both are reported as a pass. For Morphe B planning, treat the
   asset as *partially* patchable: safe in never-read data regions, unproven in
   code/used-data regions.
4. License gate failure after the VM check is expected on both devices and is
   not part of the verdict.

## 8. Artifacts

All under `tmp-grid-lab/pairip-197500/oracle/`:

| File | Content |
|---|---|
| `minote2-install-stock.log` | install output |
| `minote2-asset-control.log` | stock control logcat |
| `minote2-asset-poscontrol-v5.log` | V5 crash logcat |
| `minote2-poscontrol-tombstone_03.txt` | V5 tombstone (`+0x8b124`) |
| `minote2-v5/split-v5-text-nop.apk` | V5 split (regenerated) |
| `base-asset-377229.apk` (+ `.json`) | patch #1 |
| `minote2-asset-377229.log`, `-run2.log` | patch #1 logcat (2 runs) |
| `base-asset-205316.apk` (+ `.json`) | patch #2 |
| `minote2-asset-205316.log` | patch #2 logcat |
| `minote2-asset-restored.log` | post-restore control |
