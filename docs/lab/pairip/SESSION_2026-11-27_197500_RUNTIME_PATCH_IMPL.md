# Session — 197500 PairIP: runtime in-memory VM patch implementation (lab)

- **Date:** 2026-11-27
- **Goal:** implement the generic in-memory PairIP VM program patch designed in
  `SESSION_2026-11-27_197500_RUNTIME_PATCH_DESIGN.md`, validate the hook on a
  device with an **inert** patch, and leave a clean insertion point for the
  functional branch offset (subagent B).
- **Verdict:** framework implemented and validated on the gmsaas Android 14
  recipe `gpp-a14-197500-alloy-final-verified` (stock Play 197500 + Vector
  3080). The hook applied the inert 197500 entry (`offset=377229`,
  `0x7D -> 0x7C`) exactly once, the secondary hook reported
  `already-patched`, the stock VM completed (`SignatureCheck: Signature check
  ok`) and the process stayed alive with no `+0x8b124` / tombstone. This is
  **hook validation only**; the PairIP fix is not solved.
- **Scope:** lab-only. Flag default false; no release behavior change; no
  commits. The on-disk asset and `libpairipcore` `.text` are untouched.

---

## 1. Files changed

| File | Change |
|---|---|
| `app/build.gradle.kts` | New lab flag `gpp.pairipLabVmPatch` (default false) → `BuildConfig.PAIRIP_LAB_VM_PATCH`; `buildConfigField` next to the other `PAIRIP_LAB_*` fields. |
| `app/src/module/java/dev/fatter/gpp/GppXposedModule.kt` | Installs the patch in `onPackageLoaded`, **before** the `ALLOY_LAB_MINIMAL` early return, gated by `BuildConfig.PAIRIP_LAB_VM_PATCH && isGrindrHost(pkg)`. |
| `app/src/module/java/dev/fatter/gpp/lab/PairIpVmPatch.kt` | New lab class: pack loader/parser, standard FNV-1a 64 + SHA-256, two-phase fail-safe applier, `VmDecryptor.decrypt` AFTER (primary) + `VMRunner.executeVM` BEFORE (secondary), log tag `GppVmPatch`. |
| `app/src/module/assets/pairip-vm-patches/197500.json` | New versionCode-keyed pack; inert validation entry. |
| `app/src/testAlloy/java/dev/fatter/gpp/lab/PairIpVmPatchTest.kt` | New host-JVM (Robolectric) unit test for the pipeline. |

No other source files were modified.

## 2. Flag and build

```powershell
# required lab build (inert validation, no other module hooks)
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleAlloyDebug `
  "-Pgpp.pairipLabVmPatch=true" "-Pgpp.alloyLabMinimal=true"

# unit test (module source set is alloy; test lives in src/testAlloy)
pwsh -NoProfile -File scripts/gw.ps1 :app:testAlloyDebugUnitTest `
  "--tests" "dev.fatter.gpp.lab.PairIpVmPatchTest" `
  "-Pgpp.pairipLabVmPatch=true" "-Pgpp.alloyLabMinimal=true"
```

- Build: **SUCCESS**.
- APK: `app/build/outputs/apk/alloy/debug/gpp_v5.0.0-dev-7e6d199-alloy-debug.apk`
  (30,955,537 B, SHA-256 `607d2c0a0be8c2051684ce8dc74b7725bae8823760842990fc7b871590354cfc`).
  The pack is present at `assets/pairip-vm-patches/197500.json` inside the APK.
- Unit test: **8/8 passed** (match/apply; wrong magic; wrong length; range;
  original mismatch; second application; wrong after-fingerprint restores;
  missing pack).

## 3. Pack

`app/src/module/assets/pairip-vm-patches/197500.json`:

```json
{
  "schemaVersion": 1,
  "versionCode": 197500,
  "programs": [
    {
      "name": "t0egBZtxar30wj6o",
      "length": 452278,
      "magic": "0049415002000000",
      "sha256": "c519250d7810a7cea039f0d4f75adc3dd08e64ed3aa62eb9eea98a6e15c202c4",
      "fnv1a64Before": "4d4bf9d9fa357a4b",
      "fnv1a64After": "fc3e420b8e8cf8ec",
      "patches": [
        { "offset": 377229, "original": "7d", "replacement": "7c",
          "why": "INERT validation entry (never-read byte); not the functional branch" }
      ]
    }
  ]
}
```

- Fingerprints use the **standard** FNV-1a 64 basis
  (`0xcbf29ce484222325`), not the lab C truncated basis. Verified against
  `tmp-grid-lab/pairip-197500/asset-t0eg.bin`:
  `sha256=c519…c202c4`, `fnv=4d4bf9d9fa357a4b`,
  after `0x7d->0x7c` `fnv=fc3e420b8e8cf8ec`.
- The parser accepts decimal or `0x` offsets, 1..16-byte hex original/
  replacement pairs, optional `sha256`/`sha256After`, and requires a
  before-fingerprint (FNV and/or SHA-256).

## 4. Hook behavior

- `VmDecryptor.decrypt([BIZ)[B` **AFTER** (primary): reads
  `param.getResult()` and mutates the returned array in place.
- `VMRunner.executeVM([B[Ljava/lang/Object;)Ljava/lang/Object;` **BEFORE**
  (secondary): mutates `param.args[0]`; no `setResult`.
- The applier verifies length + magic, before fingerprint, every patch range
  and original byte before writing; then verifies the optional after
  fingerprint and restores the original bytes on mismatch. A second call sees
  the replacement bytes and logs `already-patched`. `applied` is logged once
  per process.
- `hostVersionCode` uses the `ActivityThread` system context package manager
  (the static `ActivityThread.getPackageManager()` returns the hidden
  `IPackageManager`, not a public `PackageManager`).

## 5. Device evidence

### 5.1 gmsaas stock + Vector 3080 (hook validation, PASS)

Recipe `gpp-a14-197500-alloy-final-verified` (Android 14, stock Play 197500,
Vector 3080). Installed the lab Alloy build, enabled/scoped to
`com.grindrapp.android`, launched `HomeActivityOriginal`.

Log: `tmp-grid-lab/pairip-197500/vmPatch-gmsaas-inert-run3.log`.

```text
GppVmPatch: install requested pkg=com.grindrapp.android
GppVmPatch: pack loaded versionCode=197500 programs=1
GppVmPatch: hook decrypt installed pkg=com.grindrapp.android
GppVmPatch: hook executeVM installed pkg=com.grindrapp.android
GppVmPatch: program name=t0egBZtxar30wj6o len=452278 fnv=4d4bf9d9fa357a4b sha=c519250d7810a7cea039f0d4f75adc3dd08e64ed3aa62eb9eea98a6e15c202c4
GppVmPatch: applied=1 offset=377229 orig=7d repl=7c fnv_after=fc3e420b8e8cf8ec
GppVmPatch: skip reason=already-patched
SignatureCheck: Signature check ok
```

- `applied=` count **1**, `program` count **1**, `already-patched` from the
  secondary hook (idempotency).
- No `8b124`, no `Fatal signal`, no tombstone; process stayed alive.
- Control (old Alloy build, same recipe) also completed the VM and reached
  Home; the inert patch did not change the path.
- Native-method hook (`executeVM`) **is supported** on Vector 3080.

### 5.2 A2 Lite (Vector 3112) — infrastructure limitation, not a hook failure

Coordination note from subagent E: both installed `.plus` clones (A2 Lite and
MI Note 2) are **pairipfix/LSPatch builds and never load
`libpairipcore.so`** — there is no clone-side `executeVM` to hook. The correct
target is the stock host `com.grindrapp.android` + Alloy/Vector, which runs the
real PairIP VM.

A2 Lite (`17a3c47f0305`, Vector 3112) was used for the stock/clone checks:

- Stock `com.grindrapp.android` is on the Magisk denylist, so Zygisk/Vector
  does not inject the module. With the denylist entry temporarily removed,
  Vector 3112's in-memory module loading makes the stock VM take the tamper
  path (`+0x8b124`) **before** `onPackageLoaded`; the hook cannot install.
  This reproduces the known Vector 3112 behavior
  (`SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md`).
- The `.plus` clone loads its embedded `dev.fatter.gpp.morphe.payload` module,
  which stubs `VMRunner.invoke` (`GppVmRunnerStub: VMRunner.invoke stubbed`),
  so the startup VM never runs and `decrypt`/`executeVM` are not called.
- Both device states were restored: stock denylist entry re-added, Alloy
  enabled/scoped to stock only, clone scope removed. The A2 Lite Alloy APK now
  carries the final lab build (same `5.0.0-dev-7e6d199` versionName; the
  pre-test APK was not backed up before the allowed module install). Post-
  restore stock control: `SignatureCheck: Signature check ok`,
  `LicenseActivity`, no crash.
  Log: `tmp-grid-lab/pairip-197500/vmPatch-a2lite-restored-control.log`.

The gmsaas run is therefore the authoritative hook validation; A2 Lite could
not exercise the hook with the current Vector 3112 + denylisted-stock setup.
The missing piece for a phone-side stock A/B is a Vector version that
file-maps the module without triggering the VM tamper path (3080 on gmsaas) or
a pre-`onPackageLoaded` install point on 3112; neither was installed from
scratch per the task constraint.

## 6. Insertion point for the functional offset (subagent B)

No Kotlin change is needed. Replace the single entry in
`app/src/module/assets/pairip-vm-patches/197500.json` → `programs[0].patches`:

```json
{ "offset": <B_offset>, "original": "<B_original_hex>", "replacement": "<B_replacement_hex>",
  "why": "<B_branch_note>" }
```

Then update `fnv1a64After` to the standard FNV-1a 64 of the patched 452,278-byte
program (keep `fnv1a64Before`/`sha256` unchanged). The after value can be
computed with the same helper used by the test:

```powershell
tmp-grid-lab\venv-re\Scripts\python.exe -c "d=bytearray(open(r'tmp-grid-lab/pairip-197500/asset-t0eg.bin','rb').read()); d[<B_offset>]=<B_replacement_int>; h=0xcbf29ce484222325
for b in d: h=((h^b)*0x100000001b3)&0xFFFFFFFFFFFFFFFF
print(format(h,'016x'))"
```

Rebuild with the same flag, reinstall, and repeat the gmsaas A/B (Vector 3080
stock no-op + Vector 3112 fix) before claiming anything. The framework does not
guess an offset: a missing/incorrect pack fails open (`skip reason=no-pack` /
`fnv-before` / `original-mismatch`) and never writes.

## 7. Status

- Implementation and inert hook validation: **done**.
- Functional PairIP fix: **not solved**; waiting for B's exact offset/original/
  replacement and the device A/B.
- Lab-only; flag default false; no commits.
