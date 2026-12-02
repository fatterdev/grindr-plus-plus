# Session — 197500 rootless APK-identity experiments (2026-11-30)

- **Scope:** lab-only; kernel >=5 reference (gmsaas Android 14, 6.1.57). No
  commits. Goal: test whether the rootless 197500 clone can be unblocked by
  serving the Play-signed APK identity at runtime, without a per-version VM
  program patch.
- **Verdict:** **negative.** The VM is not keyed on the APK signing blocks
  (base, arm64 split, xxhdpi split, or the LSPatch origin). It still dies at
  `libpairipcore+0x8b124` / pc 161981 with the identical registers after every
  substitution. The discriminator remains the **installed package identity**
  (re-signed package / signature-derived state), as concluded on 2026-11-28.
  Kernel >=5 only paves the rooted stock+Vector engine; it does not unblock the
  rootless clone.
- **Devices:** gmsaas `apktrace-197500` (`0a04aca1-…`, from recipe
  `e689c208-…`) stopped; clone APKs, origin and payload restored; MI Note 2
  payload restored to the K build `DC3F0ED4…`.

---

## 1. Why this was tried

`ADR 0011` / `SESSION_2026-11-28_197500_DONOR_RESIGN.md` closed the identity
matrix on the **installed base APK signature**, but the re-signed-stock control
changed base and splits together. The kernel >=5 seccomp user-notification
supervisor can serve APK bytes at runtime, so the untested shortcut was:

1. serve the Play-signed stock APK tail for the clone's APK-tail `pread64`;
2. substitute the Play signing block in the installed base / arm64 split /
   xxhdpi split;
3. substitute the LSPatch `origin` APK with the Play stock base.

If any of these flipped the VM, the rootless clone would be unblocked on
kernel >=5 with no VM patch.

## 2. Kernel boundary confirmed again

The MI Note 2 is kernel `4.4.302`; the LOG/user-notification backend fails:

```text
GppSeccomp: install mode=1 addfd=0 read_filter=0
GppSeccomp: filter install failed errno=22
GppSeccomp: maps log installed          (no filter)
```

The Android 14 gmsaas instance (kernel `6.1.57`) is the only lab target for
`SECCOMP_FILTER_FLAG_NEW_LISTENER`; the rootless trace and all substitutions
below ran there.

## 3. Clone APK reads (LOG, gmsaas 6.1)

The clone's VM APK reads are on the **LSPatch origin**, not the installed base:

```text
fstat   .../cache/lspatch/origin/2601150330.apk size=113362227
pread64 fd=67 tid=<main> .../origin/2601150330.apk off=113296670 len=65557
mmap    .../origin/2601150330.apk len=324893 prot=0x1 off=113037312
pread64 .../origin/2601150330.apk off=12429448 len=452278   (VM program)
fstat   .../com.grindrapp.android.plus-.../split_config.arm64_v8a.apk
pread64 .../split_config.arm64_v8a.apk off=64858844 len=65557
```

The tail read is one 65,557-byte `pread64` at EOF; the same fd/tid as the
framework's `ApkAssets` reads, so a tail redirect cannot distinguish the VM
from `ApkAssets` by fd or thread.

## 4. APK-tail redirect (new lab rule, negative)

Added a temporary `GPP_RULE_APKTAIL` (bit 14) to `gpp_pairip_seccomp.c`: on a
clone APK-tail `pread64`, serve the corresponding Play-signed stock APK tail
(base, arm64 split, xxhdpi split); the VM program asset is served from the
stock file when the stock tail's central directory points at it.

- The rule fires (`GppSeccomp: apktail ... -> .../com.grindrapp.android-.../base.apk`).
- It **breaks the framework**: `ApkAssets` also parses the origin tail, and the
  stock central directory offsets do not match the origin file:

```text
E pp.android.plus: Failed to open APK '.../origin/2601150330.apk': Invalid file
E ResourcesManager: failed to add asset path '.../origin/2601150330.apk'
FATAL EXCEPTION: main ... Resources.getAssets() on a null object reference
```

The redirect is therefore not viable as a blanket tail substitution; the rule
was reverted and the product `.so` rebuilt (45,448 B, default rules).

## 5. Play signing block substitutions (all negative)

The ZIP content and local-entry offsets were left unchanged; the APK Signing
Block was replaced with the stock Play block and the EOCD central-directory
offset was adjusted (`tmp-grid-lab/pairip-197500/sigblock/replace_sigblock.py`).
The stock block is 53,248 B (base/arm64) / 12,288 B (xxhdpi); the clone blocks
are 4,096 B.

| Variant | Result |
|---|---|
| Origin APK = Play stock base (same content) | 161981, same registers |
| Installed base signing block = Play block | 161981, same registers |
| arm64 split signing block = Play block | 161981, same registers |
| base + arm64 + xxhdpi + origin all Play-signed | 161981, same registers |

Every run: `pc +0x8b124`, `x2/x20=0xe2f2e617cdfb5051`, `x11=0x33cf3`; no
`SignatureCheck`/`LicenseClient`/`libsqliteJni`. The APK file signing blocks
are not the input.

## 6. Conclusion

- The PairIP native VM does **not** read the APK signing blocks at runtime; it
  keys on the installed package identity (or a signature-derived state), and
  the Java `PackageManager`/`LoadedApk` spoofs were already negative
  (`SESSION_2026-11-25_197500_VM_SELECTOR.md` §14–15).
- Kernel >=5 is necessary for the seccomp user-notification backend but does
  not change the rootless blocker. The ADR 0011 conclusion stands.
- Remaining rootless route: the per-version **VM program/interpreter patch**
  (`PLAN_2026-11-29_PHASE2_VM_PATCH.md`, P2.1), lab-only and not guaranteed.
  The alternatives are the working **179451 rootless clone** (no PairIP) or the
  green **197500 stock + Vector** rooted path.

## 7. Artifacts

- gmsaas logs: `tmp-grid-lab/pairip-197500/apktrace-gmsaas-log.txt`,
  `apktrace-fdtid.txt`, `apktail-run1.txt`, `origin-stock-run1.txt`,
  `stocksig-run1.txt`, `splitsig-run1.txt`, `allsig-run1.txt`.
- Signing-block lab: `tmp-grid-lab/pairip-197500/sigblock/`
  (`replace_sigblock.py`, stock/clone base/splits, patched variants).
- Temporary seccomp rule: reverted in `app/src/main/cpp/gpp_pairip_seccomp.c`;
  product `.so` rebuilt (45,448 B).
- gmsaas instance `0a04aca1-d5ed-4e27-8d3d-4843807e5b73` stopped; clone
  base/splits/origin/payload restored; MI Note 2 payload restored to
  `DC3F0ED4…`.
