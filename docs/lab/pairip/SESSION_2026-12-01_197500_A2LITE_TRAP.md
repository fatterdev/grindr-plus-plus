# Session — 197500 stock + Vector + trap + pairipfix on the A2 Lite (2026-12-01/02)

- **Scope:** lab-only; no commits; no `.text` patch; no on-disk Grindr asset
  patch.
- **Goal:** make the latest Play **197500 / 26.25.0** work on the rooted A2 Lite
  (`17a3c47f0305`, Android 15, kernel `4.9.337`, Magisk + Vector 3112) with the
  Alloy module: native PairIP VM, pre-5.0 SIGSYS trap maps sanitizer, and the
  pairipfix `LicenseClient`/`LicenseActivity` hooks on the **stock** package.
- **Verdict (primary): FAIL on kernel 4.9.** The trap backend installs, the
  maps/status sanitizer serves the VM, the pairipfix groups apply 4/4, and the
  stock native VM passes `SignatureCheck`; but the VM's later canary/anti-tamper
  path (`si_addr=0xe2f2e617cdfb5459`, the known 161981 fault) ends in a fatal
  **SIGSYS** on the next trapped syscall. The process dies before
  `LicenseClient`/`LicenseActivity`. The kernel >=5 **user-notif** gmsaas run
  remains the only green 197500 + Vector + sanitizer reference.
- **Verdict (fallback): GREEN.** The known-good **179451 / 26.16.1** LSPatch
  clone works on the A2 Lite and on the Motorola Razr 50 Ultra (Android 17,
  rootless): `LoginActivity`, module load, mapping pack 179451, bridge, 19 hooks
  enabled / 0 failed.

---

## 1. Stock 197500 payload (from the MI Note 2)

The MI Note 2 (`158892a4`, `adb root`) has the Play-signed stock 197500:

```text
package:/data/app/~~lt2a2mHOJ28_EZMFduqsTw==/com.grindrapp.android-PE4jQH4VNf-bRyJc1ihPQA==/base.apk
... split_config.arm64_v8a.apk
... split_config.it.apk
... split_config.xxhdpi.apk
versionCode=197500 versionName=26.25.0 primaryCpuAbi=arm64-v8a
```

Pulled and installed on the A2 Lite:

```powershell
adb -s 158892a4 pull <base> ...
adb -s 17a3c47f0305 install-multiple -r base.apk split_config.arm64_v8a.apk `
  split_config.it.apk split_config.xxhdpi.apk
```

| APK | SHA-256 |
|---|---|
| base.apk (113,288,204 B) | `64236C47CF9F18D970259686A266E35C0FF33F2488EDF6348A5E87A44311325D` |
| split_config.arm64_v8a.apk (25,487,263 B) | `75DFC931EF9435EE3E3B5272814D914D3947DEDD6FDA8C9EA349650439A14B18` |
| split_config.it.apk (495,826 B) | `806C2DBF28F7A36AD6B41AD21D47A39C363E71C20E8630F04621CD4CDF92E632` |
| split_config.xxhdpi.apk (9,556,127 B) | `C9CC420A0D99E88A648B6A7183ABE2B73724B479720B00AD625232B4EE770523` |

**Stock control (no module):** `SignatureCheck: Signature check ok`,
`LicenseClient` connects, `LicenseActivity` opens (Play license absent), no
SIGSEGV/SIGSYS. The native VM passes; the only blocker on stock is the license.

## 2. Lab-only changes

1. `app/build.gradle.kts`: new `gpp.pairipLabPairipfixStock` property +
   `PAIRIP_LAB_PAIRIPFIX_STOCK` BuildConfig field.
2. `app/src/module/java/dev/fatter/gpp/GppXposedModule.kt`: the
   `PAIRIP_LAB_PAIRIPFIX` block now runs on the stock package when
   `PAIRIP_LAB_PAIRIPFIX_STOCK=true`; the clone path is unchanged.
3. `scripts/build-gpp-seccomp.ps1`: new lab switch `-Pre5Trap` (default off,
   product stays `-DGPP_ENABLE_PRE_5_TRAP=0`).
4. `app/src/main/cpp/gpp_pairip_seccomp.c` (lab diagnostics/protection):
   - trap `prctl(PR_GET_NO_NEW_PRIVS)` and return 0 (the filter sets NNP=1;
     stock returns 0);
   - trap the raw `seccomp()` syscall and skip `SET_MODE_FILTER`;
   - `rt_sigaction(SIGSYS, ...)` protection (never forward a disposition
     reset) — kept for the lab record;
   - BPF program/nr dump at install.
   - The `rt_sigaction` trap was **removed** from the final build: the VM's
     one-shot SIGSEGV canary queries SIGSEGV right after the 161981 fault; on
     stock the real SIGILL handler already answers the fork child, so the trap
     only turned the canary into a fatal SIGSYS.

Build:

```powershell
pwsh -NoProfile -File scripts/build-gpp-seccomp.ps1 -Pre5Trap
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleAlloyDebug `
  "-Pgpp.pairipLabPairipfix=true" "-Pgpp.pairipLabPairipfixStock=true"
```

The trap `.so` inside the APK (stripped) is 52,640 B and contains
`backend=trap`; the unstripped lab `.so` is 64,136 B
`90E1DCF08C305AE7C71B3314932CADEB64AB2278759559B169445807185654A0` (backup:
`%TEMP%\opencode\gpp-197500-a2lite\libgpp_pairip_seccomp.trap-final.so`). The
product `.so` was restored to
`F710AC16A142F650E5B56D86F28C667D0284405052DE2B21FAB794392BDA431E` after the
session.

Alloy pairipfix APK (first trap build):
`D98E52D392979A94FAD6C2A2446B30BCBC684674D6AFFFD558EEBB50E377AD5C`
(30,745,570 B). Final no-pairipfix control build (run 7):
`F7A075198078174B15010C35CC50A54E6E6D7E857F7B6FE306102E0960D28B9E`
(30,802,231 B).

## 3. Vector scope

```text
su -c 'sh /data/adb/modules/zygisk_vector/cli modules enable dev.fatter.gpp.alloy'
su -c 'sh /data/adb/modules/zygisk_vector/cli scope add dev.fatter.gpp.alloy com.grindrapp.android/0'
```

Launch:

```text
am force-stop com.grindrapp.android; logcat -c
monkey -p com.grindrapp.android -c android.intent.category.LAUNCHER 1
```

## 4. What worked (evidence)

```text
GppSeccomp: mapsan rules=0x183 dump=0 backend=trap prctlseccomp=1 ...
GppSeccomp: trap preopen pid=... maps=82 status=83 split=85 base=86 xxhdpi=87 lib=-1
GppSeccomp: trap helpers tid=... wd_tid=...
GppSeccomp: trap filter installed fd_threshold=900 getdents=0 prctlseccomp=1
GppSeccomp: pack rc=0 status=installed versionCode=197500 rules=387 ...
GppPairIpFix: install pkg=com.grindrapp.android
GppPairIpFix: SignatureCheck applied
GppPairIpFix: licenseCheckState=FULL_CHECK_OK (FULL_CHECK_OK)
GppPairIpFix: LicenseClient applied
GppPairIpFix: LicenseActivity applied
GppPairIpFix: LicenseResponse applied
GppPairIpFix: pairipfix groups applied=4/4
nativeloader: Load .../split_config.arm64_v8a.apk!/lib/arm64-v8a/libpairipcore.so ... ok
GppSeccomp: prctl SECCOMP skipped pid=<child> mode=2 (x26)
GppSeccomp: child check exit0 nr=56
GppSeccomp: maps open path=/proc/self/maps ... dropped=3 ...
GppSeccomp: maps fallback fd=105 ... realfd=1
GppSeccomp: status fallback fd=105 ... threads=19
```

So: the pre-5.0 trap backend works on 4.9, the maps/status sanitizer serves the
VM, the fork child is served (exit 0), and all four pairipfix groups install on
the **stock** package.

## 5. Failure (evidence)

Every trap run dies ~0.5-1.3 s after the hooks:

```text
Zygote: Process <pid> exited due to signal 31 (Unknown signal 31)
```

`strace -f -e trace=rt_sigaction,openat,readlinkat,read,close,seccomp,prctl,...`
on the A2 Lite shows the exact sequence:

```text
openat("/proc/self/map_files/") = 104
readlinkat("/proc/self/map_files/7c1b34f000-7c1b3dc000") = -ENETDOWN
--- SIGSYS (si_syscall=__NR_readlinkat) ---   [served by the helper]
...
openat("/dev/urandom") = -ENETDOWN
--- SIGSYS (si_syscall=__NR_openat) ---       [served by the helper]
read(fd) x2
clone(thread) = ...
--- SIGSEGV {si_addr=0xe2f2e617cdfb5459} ---  [the known 161981 canary]
rt_sigaction(SIGSEGV, NULL, {real handler}) = 0
prctl(PR_GET_NO_NEW_PRIVS) = 1
...
openat("/proc/<pid>/comm", O_NOFOLLOW|O_CLOEXEC) = -ENETDOWN
--- SIGSYS (si_syscall=__NR_openat) ---       [NOT served]
+++ killed by SIGSYS +++ (all threads)
```

The real `SigCgt` poll (`/proc/<pid>/status`) stays
`0000006e400084f8` (SIGSYS caught) through the run and clears to
`0000006e000084f8` at the fatal event. The SIGSYS disposition is reset by the
VM's anti-tamper path (no `rt_sigaction(SIGSYS, ...)` appears in the trace, so
the reset is not a normal libc call); the next trapped `/proc/<pid>/comm` open
then kills the process before the license hooks can run.

The `161981` fault is the same tamper path documented for the clone; on stock
it is normally handled, but with the trap filter the follow-up check is fatal.
The gmsaas green reference used the **kernel 6.1 user-notif** backend, which
never installs a SIGSYS handler/filter; it is not evidence that the 4.9 trap
backend can pass this VM.

### Variants tested (all still SIGSYS)

| Variant | Result |
|---|---|
| rules `0x183` (DEX+MEMFD) | SIGSYS |
| rules `0x182` (keep `[anon:dalvik-DEX data]`) | SIGSYS |
| `rt_sigaction` trap removed | SIGSYS (canary then comm check) |
| `PR_GET_NO_NEW_PRIVS` faked to 0 | SIGSYS (the fake prctl did not reach the helper) |
| pairipfix hooks off (sanitizer only) | SIGSYS |
| pairipfix hooks on, all four groups | SIGSYS |

The `pairipfix` hooks and the sanitizer are not the trigger; the pre-5.0 trap
backend + the VM's final anti-tamper is.

## 6. Fallback — 179451 / 26.16.1 rootless clone (GREEN)

Artifacts (the Oppo wireless device was offline; the pulled bundle is in the
repo lab tree):

```text
tmp-grid-lab/oppo-179500/clone-base-lspatched.apk      (179451, 26.16.1)
tmp-grid-lab/oppo-179500/clone-arm64-lspatched.apk
tmp-grid-lab/oppo-179500/clone-it-lspatched.apk
tmp-grid-lab/oppo-179500/clone-xxhdpi-lspatched.apk
```

| APK | SHA-256 |
|---|---|
| clone-base | `0AA01E43D25C7748A7F6691228B8663349A47F032C62ED530D294D88EA178718` |
| clone-arm64 | `06B1C45870117572176F7893CEEB3EF114FB0D62005DF3B7CE88855E35359116` |
| clone-it | `B7D71DB38DFA67B361242EF56575787A2BE12A26E055C3DB60D5E618FF4B75FC` |
| clone-xxhdpi | `C60EA027211CB28B0DC8B885914B6227851EE7E75212973480ACEDF6F49C1289` |

Manager (current lab debug; the 952fc06 morphe release was built in CI but the
APK is not retained locally):

```text
app/build/outputs/apk/morphe/debug/gpp_v5.0.0-dev-7e6d199-morphe-debug.apk
F07049F68DD2395DCDE68D09DF1AAD0DAA62565EC65D7CE90999E20DC3863EF5 (46,627,766 B)
```

Install:

```powershell
adb -s <device> install-multiple -r clone-base-lspatched.apk `
  clone-arm64-lspatched.apk clone-it-lspatched.apk clone-xxhdpi-lspatched.apk
adb -s <device> install -r gpp_v5.0.0-dev-7e6d199-morphe-debug.apk
```

### A2 Lite

```text
module_loaded process=com.grindrapp.android.plus
Mapping pack loaded: 26.16.1 (code 179451), 83 symbols, confidence=static-jadx
Bridge: Successfully connected on attempt 1
Bridge: Connected to bridge service
init_ok initTimeMs=969
hook_summary enabled=19 partial=3 skipped=6 disabled=1 failed=0 total=29
topResumedActivity=com.grindrapp.android.plus/com.grindrapp.android.ui.login.LoginActivity
```

Screenshot: `%TEMP%\opencode\gpp-197500-a2lite\a2lite-login2.png` (Grindr login
screen).

### Motorola Razr 50 Ultra (`ZY22KG2HBG`, Android 17 / SDK 37, rootless)

```text
module_loaded process=com.grindrapp.android.plus
Mapping pack loaded: 26.16.1 (code 179451), 83 symbols
Bridge: Successfully connected on attempt 1
init_ok initTimeMs=715
hook_summary enabled=19 partial=3 skipped=6 disabled=1 failed=0 total=29
Displayed com.grindrapp.android.plus/...LoginActivity for user 0: +479ms
```

The Razr was dozing/locked at the end of the session; the log evidence is
complete. No Alloy/Vector/197500 work was attempted on it (locked bootloader,
no root).

The **P30 Pro** (`DUM0220A15002609`, Android 10 / SDK 29) cannot take the
179451 clone: its `minSdk` is 32. It keeps the legacy `com.grindrplus` 14.

## 7. Device state / restore

- **A2 Lite:** stock 197500 installed (separate package); Alloy
  `dev.fatter.gpp.alloy` installed but **disabled and unscoped**; the stock app
  is back to its normal behavior (`SignatureCheck ok` -> `LicenseActivity`,
  no SIGSYS); the 179451 clone + Manager are installed and green. Lab props:
  `gpp.mapsan.rules=0x183`, `gpp.mapsan.dump=0`; the stale
  `gpp-engine-status.json` was removed. The repo `libgpp_pairip_seccomp.so`
  was restored to the product hash. **Note:** the installed Alloy APK is the
  lab **trap** build (run 7, no pairipfix); do not re-enable/scope it on the
  stock package — it will reproduce the SIGSYS above.
- **Razr:** 179451 clone + Manager installed; clone launched and verified by
  log; device left locked/dozing.
- **MI Note 2 / P30:** untouched (only `adb pull` from the MI Note 2).
- **Oppo:** wireless device offline/not resolvable; the pulled 179451 bundle in
  `tmp-grid-lab/oppo-179500/` was used instead.
- No gmsaas instance was started; no commits.

## 8. Conclusion

The latest **197500 stock + Vector + Alloy** path is **not green on kernel
4.9** with the pre-5.0 SIGSYS trap backend: the native VM passes the sanitized
maps check but its final anti-tamper resets SIGSYS and kills the process before
the license hooks. The green 197500 reference remains **kernel >= 5 +
user-notif** (gmsaas). The working rootless fallback is the **179451 / 26.16.1
LSPatch clone** on the A2 Lite and the Razr.
