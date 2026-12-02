# ADR 0011: >=5.0 only — kernel <5 dropped, stock+Vector product, clone identity closed

- **Status:** Accepted (2026-11-28)
- **Date:** 2026-11-28
- **Deciders:** GrindrPlus Ver.5 maintainers
- **Related:** [vision.md](../vision.md), [0003-morphe-a-patch-backend.md](0003-morphe-a-patch-backend.md), [0004-morphe-b.md](0004-morphe-b.md), [0005-dual-apk-morphe-alloy.md](0005-dual-apk-morphe-alloy.md), [0009-pairip-static-decrypt.md](0009-pairip-static-decrypt.md), [lab session 2026-11-28](../lab/pairip/SESSION_2026-11-28_197500_DONOR_RESIGN.md)

## Context

The PairIP 197500 lab closed the two remaining identity hypotheses:

1. **Stock donor lib FAIL** — `libpairipcore.so` loaded from the Play-signed
   stock split (tombstone maps `r-x 140c000 …/com.grindrapp.android-…/split_config.arm64_v8a.apk`)
   still dies at the same 161981 SIGSEGV. The lib backing APK/split signature is
   not the check.
2. **Re-signed stock FAIL** — the Play stock content/package with **no LSPatch
   wrapper**, re-signed with the Manager lab key, dies at the same 161981;
   the Play-signed stock on the same gmsaas instance passes the native VM
   (`SignatureCheck ok`, `LicenseClient`, `VM exiting 0`). The re-signed base
   APK (signature/signing block) is the discriminator.

The same-package control (2026-11-26) already ruled out package, path, cmdline,
installer and fd set. The rootless clone is therefore blocked by the installed
APK identity (re-signing), not by the environment.

The pre-5.0 phone path (kernel 4.4/4.9) required the SIGSYS trap backend because
`SECCOMP_FILTER_FLAG_NEW_LISTENER` is unavailable; the >=5.0 path uses seccomp
user-notification and is green on gmsaas Android 14 + Vector 3112.

## Decision

1. **Kernel <5 is unsupported.** The product ships only the seccomp
   user-notification backend (kernel >=5). The pre-5.0 SIGSYS trap backend is
   archived lab code (`-DGPP_ENABLE_PRE_5_TRAP=0`, default); on kernel <5 the
   sanitizer logs `backend=unsupported` and does not install. No further
   kernel <5 work, no trap/`rt_sigreturn`/child-filter iteration.
2. **The product road is >=5.0 stock + Vector (rooted).** The Play-signed stock
   APK + Vector 3112 is the release path. The rootless clone (Morphe A/B) is
   lab-only and gated on a per-version VM patch of the signature-check branch;
   it is not a version-agnostic product promise.
3. **Consolidation sequence (both, in order):**
   - **Phase 1 — stock+Vector (>=5.0):** consolidate the runtime patch engine
     (kernel >=5 gate, pack-driven config, truthful status) and the UI
     (GrindMod/Manager status, settings↔runtime truthfulness). E2E on gmsaas
     stock + Vector 3112.
   - **Phase 2 — rootless clone (>=5.0):** productize the VM patch engine
     (pack-driven, fail-safe, signature-branch patch) and the Manager clone UI.
     E2E only if the branch is found; otherwise the stock+Vector path remains
     the product.
4. **No identity spoofing.** Package/path/cmdline/installer/fd/wrapper/lib
   mapping/split signature are closed as inputs; do not iterate them.

## Update (2026-11-30) — Phase 2 P2.1 closed negative

The Phase 2 P2.1 branch discovery is closed for 197500. The VM `pc` is an
operand cursor and the signature-check successor is selected by the **absence of
the native check result**, not by a program byte; the branch runs the same
opcode id (76) on stock and clone and the success-flag write never happens in
the clone. No one-patch program pack or runtime hook is viable. Rootless 197500
would require the Play package identity (closed) or a native VM patch (out of
scope). **Stock + Vector remains the product path.** Evidence:
`docs/lab/pairip/SESSION_2026-11-30_P21_VM_BRANCH.md`.

## Consequences

- **Positive:** the release gate is the already-green >=5.0 stock+Vector path;
  the kernel <5 trap complexity and the identity-spoofing class are removed from
  the product scope; the VM patch is explicitly per-version lab work.
- **Negative:** the rootless clone cannot be a version-agnostic product; the
  legacy pre-5.0 devices are unsupported.
- **Out of scope:** kernel <5 trap/SIGSYS, pre-5.0 phones, re-signed/cloned APK
  identity spoofing, static APK asset patches.

## References

- `docs/lab/pairip/SESSION_2026-11-28_197500_DONOR_RESIGN.md`
- `docs/lab/pairip/SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md` §10
- `app/src/main/cpp/gpp_pairip_seccomp.c` (`GPP_ENABLE_PRE_5_TRAP`)
- `scripts/build-gpp-seccomp.ps1`
