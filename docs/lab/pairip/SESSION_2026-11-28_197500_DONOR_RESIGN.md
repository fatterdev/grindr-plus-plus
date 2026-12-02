# Session — 197500 donor lib + re-signed stock signature control (2026-11-28)

- **Date:** 2026-11-28 (new coordination session resuming
  `HANDOFF_2026-11-27_197500_NEXT.md`).
- **Goal:** close the two remaining identity hypotheses for the rootless clone:
  1. the VM keys on the **libpairipcore backing APK** (split) signing block —
     test the **stock donor lib**;
  2. the VM keys on the **installed APK file** — isolate **signature** vs
     **content** with a re-signed Play stock control.
- **Verdicts:**
  1. **Donor lib: FAIL.** `libpairipcore.so` was loaded and mapped from the
     **Play-signed stock split** (`com.grindrapp.android-.../split_config.arm64_v8a.apk`,
     offset `0x140c000`), not the clone split; the VM still took the same
     **161981** SIGSEGV (`si_addr=0xe2f2e617cdfb5459`, `x11=0x33cf3`,
     `x2/x20=e2f2e617cdfb5051`, `pc +0x8b124`). The lib backing APK is **not**
     the discriminator.
  2. **Re-signed stock: FAIL — the re-signed base APK is the discriminator.** The
     Play stock APKs, byte-identical content, **stock package**, **no LSPatch
     wrapper**, re-signed with the Manager lab key, die at the **same 161981**
     SIGSEGV. On the same disposable gmsaas instance the Play-signed stock
     passes the native VM (`SignatureCheck: Signature check ok`,
     `LicenseClient`, `VM exiting with result code 0`, no SIGSEGV). The content
     entries are stock; only the signing block/re-signing differs (the VM may
     verify the certificate or hash the whole file including the signing block;
     in both cases a re-signed APK can never pass).
- **Conclusion:** the PairIP native VM verifies the installed **base APK file
  (signature/signing block)** against the Play original. Any re-signed base —
  clone or re-signed stock — fails at 161981. The rootless clone path is
  **definitively blocked by the clone identity (re-signing)**; package, path,
  cmdline, installer, fd set, LSPatch wrapper, lib mapping and the split
  signature are all ruled out as the check. The >=5.0 stock + Vector path is
  untouched and remains the product path.
- **Scope:** lab-only; no commits; no `.text` patch; no on-disk asset patch.
  The MI Note 2 clone payload was restored to the K build
  (`DC3F0ED4…`), the gmsaas instance was stopped, the stock app and the
  Manager are intact.

---

## 1. Donor lib — implementation

New lab-only Gradle flag `gpp.pairipLabDonorLib` → `BuildConfig.PAIRIP_LAB_DONOR_LIB`
(default `false`). In `GppXposedModule.onPackageLoaded` (clone package only,
before the `ALLOY_LAB_MINIMAL` return) `installLabDonorLib` installs:

- `Runtime.loadLibrary0(Class, String)` **BEFORE** (the entry point used by
  `System.loadLibrary`). For `pairipcore` it calls the private
  `Runtime.nativeLoad(String, ClassLoader, Class)` with the **caller's own
  classloader** (`com.pairip.VMRunner`'s origin classloader) and skips the
  original load, so the clone split is never mapped;
- a `BaseDexClassLoader.findLibrary` diagnostic hook (kept as a fallback; it did
  **not** fire — ART inlines the trivial method, see §1.3).

Why the origin classloader matters: the clone's `com.pairip.VMRunner` is loaded
by LSPatch's **origin** classloader (`clns-8`), not the platform `clns-7`. The
nativeloader config shows both permit `/data`:

```text
Configuring clns-8 for other apk .../origin/2601150330.apk:... target_sdk_version=37,
  library_path=.../origin.apk!/lib/arm64-v8a:.../split_config.arm64_v8a.apk!/lib/arm64-v8a,
  permitted_path=/data:/mnt/expand:/data/user/0/com.grindrapp.android.plus
```

Build: `pwsh -NoProfile -File scripts/gw.ps1 :app:assembleEmbedDebug
"-Pgpp.pairipLabDonorLib=true"` (13 s incremental). APK
`app/build/outputs/apk/embed/debug/gpp_v5.0.0-dev-7e6d199-embed-debug.apk`,
12,642,633 B, sha256 `2511E41DA2BD77D2F61C0EB7AF79383B2DF0666539D5438F6B1440E784CD6CC1`.

Device: MI Note 2 `158892a4` (`adb root`). The LSPatch payload was swapped
without rebuilding the clone (`b161981-fastrun` pattern):
`/data/user/0/com.grindrapp.android.plus/cache/lspatch/dev.fatter.gpp.morphe.payload/1561128190.apk`.
The K payload was backed up first to
`tmp-grid-lab/pairip-197500/donor-payload-backup-DC3F0ED4.apk`
(sha256 `DC3F0ED4…`, 12,641,017 B) and **restored after the test**.

### 1.1 First run — findLibrary hook bypassed

Run 1 (`donor-run1-logcat.txt`) installed the `BaseDexClassLoader.findLibrary`
hook, but the load still came from the clone split:

```text
GppDonorLib: install pkg=com.grindrapp.android.plus donor=.../com.grindrapp.android-.../split_config.arm64_v8a.apk!/lib/arm64-v8a/libpairipcore.so
GppDonorLib: hook installed
nativeloader: Load .../com.grindrapp.android.plus-.../split_config.arm64_v8a.apk!/lib/arm64-v8a/libpairipcore.so using class loader ns clns-8 ...: ok
```

No `findLibrary` log line fired: ART likely inlined the trivial
`BaseDexClassLoader.findLibrary` (AOT boot image). The hook point was moved to
`Runtime.loadLibrary0`, which is not inlined.

### 1.2 Second run — donor load succeeds, 161981 unchanged

Run 2/3 (`donor-run2-logcat.txt`, `donor-run3-maps-logcat.txt`):

```text
GppDonorLib: loadLibrary0(pairipcore)
GppDonorLib: nativeLoad candidates=String,ClassLoader;String,ClassLoader,Class
nativeloader: Load /data/app/~~k3dfH.../com.grindrapp.android-.../split_config.arm64_v8a.apk!/lib/arm64-v8a/libpairipcore.so using class loader ns clns-8 (caller=.../origin/2601150330.apk!classes2.dex): ok
GppDonorLib: donor load cl=dalvik.system.PathClassLoader error=null
F libc: Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459
#00 pc 000000000008b124  .../com.grindrapp.android-.../split_config.arm64_v8a.apk!libpairipcore.so (offset 0x140c000)
```

The tombstone memory map (`donor-tombstone_10.txt`) shows the lib mapped from
the **stock** split, not the clone split:

```text
00000079'83e12000-00000079'83e9efff r-x   140c000  8d000  /data/app/~~k3dfH.../com.grindrapp.android-mI6.../split_config.arm64_v8a.apk
00000079'83ea2000-00000079'83ea5fff r--   149c000   4000  .../com.grindrapp.android-mI6.../split_config.arm64_v8a.apk
00000079'83ea9000-00000079'83eaafff rw-   149f000   2000  .../com.grindrapp.android-mI6.../split_config.arm64_v8a.apk
```

Registers are identical to the clone baseline (`x2/x20=e2f2e617cdfb5051`,
`x11=0x33cf3`). **Verdict: the split backing APK / Play signing block of the lib
is not the 161981 input.**

### 1.3 Note — `Runtime.loadLibrary0` signature on Android 15

`java.lang.Runtime` in `/apex/com.android.art/javalib/core-oj.jar` (dex) has:

- `loadLibrary0(Class, String)` → `loadLibrary0(ClassLoader, Class, String)`
- `nativeLoad(String, ClassLoader, Class)` (3-arg) and a 2-arg wrapper.

The 3-arg form is used; `nativeLoad` returns `null` on success. This is the
Android 15 path; the older 2-arg `nativeLoad(String, ClassLoader)` is still
handled by the helper for other API levels.

## 2. Re-signed stock — signature control

### 2.1 Method

- Re-signed the **Play stock** `base.apk` + `split_config.arm64_v8a.apk` +
  `split_config.xxhdpi.apk` with the Manager BKS key (`KeyStoreUtils`
  semantics: BKS, null store password, key password `password`) using a small
  apksig + BouncyCastle signer (`tmp-grid-lab/pairip-197500/resign/SignStock.java`,
  classpath `app/libs/lspatch.jar`). Cert SHA-256
  `b3704190d225caa862eec35ed8d8135b360723114082514b2cdb170e1abb35eb`
  (same as the clone). v1/v2/v3 enabled; the split keeps
  `libpairipcore.so` STORE at `0x140c000` (16 KB aligned, `zipalign -c -P 16 4`
  passes).
- Disposable gmsaas instance from recipe `gpp-a14-197500-stock`
  `e689c208-30c2-41f8-81bd-2b7e621cead3`, instance `resign-stock`
  `ef8c3b97-fc2e-4a06-a10d-5e021d9f6331` (Android 14, API 34). The Play stock
  was uninstalled (disposable instance; the reference recipe
  `bedddd01-…` and the MI Note 2 stock were **not** touched) and the re-signed
  base + splits installed with `install-multiple`.
- Same-instance control: reinstall the original Play-signed base + splits and
  launch again.

### 2.2 Result — re-signed stock dies at 161981

`resign/resign-stock-run1-logcat.txt`:

```text
F libc: Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0xe2f2e617cdfb5459
F DEBUG:     x2  e2f2e617cdfb5051  x11 0000000000033cf3  x20 e2f2e617cdfb5051
F DEBUG:       #00 pc 000000000008b124  /data/app/~~_eH_h6MH.../com.grindrapp.android-wdA6.../split_config.arm64_v8a.apk!libpairipcore.so (offset 0x140c000)
```

No `SignatureCheck`, no `LicenseClient`, no `libsqliteJni`; the process dies
~1 s after start. The APK content is the **stock** content, the package is the
**stock** package, there is **no LSPatch wrapper**; only the signing key
changed.

### 2.3 Same-instance Play-signed stock control — native VM passes

`resign/play-stock-control-run1-logcat.txt`:

```text
I SignatureCheck: Signature check ok
D LicenseClient: Connecting to the main licensing service...
D LicenseClient: Connected to the licensing service.
D LicenseClient: Sending request to licensing service...
I AndroidRuntime: VM exiting with result code 0, cleanup skipped.
```

No `F DEBUG`, no `+0x8b124`, no SIGSEGV. (The license check later exits the
process on this disposable instance; the **native VM** completed. The
reference `enl2-gmsaas` stock run had the same native VM pass and a green
license/Home.)

### 2.4 Combined identity matrix

| Base signature | Split signature | Content / package | Wrapper | Native VM |
|---|---|---|---|---|
| Play | Play | stock / `com.grindrapp.android` | none | **pass** (control) |
| lab | lab | stock / `com.grindrapp.android` | none | **fail 161981** |
| lab | Play (donor lib only) | clone / `.plus` | LSPatch | **fail 161981** |
| lab | lab | clone / `.plus` | LSPatch | **fail 161981** |

The common failing input is the **re-signed base APK** (its signature/signing
block); a Play-signed split alone (donor lib) does not help. The content entries
are stock in the re-signed control, so the failing input is the re-signing
itself: the VM verifies the certificate, or hashes the whole APK file including
the signing block — either way, a re-signed base can never pass.

Package isolation was already closed on 2026-11-26
(`SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md` §10): the same clone installed
under the stock package `com.grindrapp.android` (no stock app, stock path shape,
installer `com.android.vending`) also died at the same 161981, while the
Play-signed stock on the same device passed the native VM. Package, path,
cmdline, installer and fd set are not the input; the installed APK file is.

## 3. Conclusion and remaining levers

- The rootless clone is **definitively blocked by the clone identity = the
  re-signed base APK (signature/signing block)**. The PairIP native VM checks
  the installed base APK against the Play original before
  `libsqliteJni`/`LicenseClient`; a re-signed APK cannot satisfy it. No
  mapping/sanitizer/fd/package/wrapper change can fix this.
- Remaining rootless options (both lab-only today):
  1. **VM program/interpreter patch** (Morphe B, pack-driven) that skips the
     signature-check branch — per host version; D's runtime hook + pack is the
     vehicle. The donor/signature results do not change the 161981 branch
     problem; the branch is upstream of 161981.
  2. **pairipfix / StartupLauncher stub** (Java-level, skips the native VM):
     works as a stub clone but loses the VM-dependent startup/features; it is
     the existing lab fallback, not a full clone.
- **>=5.0 stock + Vector (rooted) is the main product path** and is not
  affected: the Play-signed stock APK + Vector 3112 remains green.

## 4. Artifacts / state

- Donor build: `app/build/outputs/apk/embed/debug/gpp_v5.0.0-dev-7e6d199-embed-debug.apk`
  sha256 `2511E41D…CD6CC1`.
- Donor logcat: `tmp-grid-lab/pairip-197500/donor-run1-logcat.txt`,
  `donor-run2-logcat.txt`, `donor-run3-maps-logcat.txt`; tombstone
  `donor-tombstone_10.txt`; poll scripts `donor-maps-poll.sh` /
  `donor-maps-run.sh`.
- K payload backup/restore: `tmp-grid-lab/pairip-197500/donor-payload-backup-DC3F0ED4.apk`
  (sha256 `DC3F0ED4…`); the device payload is restored to this build.
- Re-signed stock: `tmp-grid-lab/pairip-197500/resign/base.apk.signed.apk`
  (113,530,004 B, sha256 `DF8765EC…DDA4FAA1`),
  `split_config.arm64_v8a.apk.signed.apk` (25,442,343 B, sha256
  `1BC60F91…C19ABC`), `split_config.xxhdpi.apk.signed.apk` (9,568,551 B,
  sha256 `5A5D3FA1…A98064`); signer `resign/SignStock.java`; keystore pulled to
  `tmp-grid-lab/pairip-197500/lab-keystore.jks` (gitignored; do not commit).
- gmsaas: recipe `e689c208-…` (stock), instance `ef8c3b97-…` **stopped**;
  reference recipe `bedddd01-…` untouched.
- MI Note 2 `158892a4`: payload restored to K `DC3F0ED4…`; clone `.plus` data,
  stock app and Manager intact; no commits.
- Code changes (uncommitted lab-only): `app/build.gradle.kts`
  (`gpp.pairipLabDonorLib` / `PAIRIP_LAB_DONOR_LIB`),
  `app/src/module/java/dev/fatter/gpp/GppXposedModule.kt`
  (`installLabDonorLib`, `nativeLoad`).

## 5. Next actions

1. **Do not iterate mapping/sanitizer/donor/package rules.** The signature
   check closes the identity-spoofing class.
2. If the rootless clone is still wanted: locate the **VM signature-check
   branch** (upstream of 208958/83532) with D's runtime program-buffer hook and
   patch it per version (Morphe B pack). This is the only rootless route to a
   real (non-stub) clone; treat it as a per-version lab feature, not a
   version-agnostic fix.
3. Otherwise close the rootless clone path and keep **stock + Vector** as the
   only product road (>=5.0 green; legacy rooted Vector).
4. No commit until the E2E is green and the user decides the product path.
