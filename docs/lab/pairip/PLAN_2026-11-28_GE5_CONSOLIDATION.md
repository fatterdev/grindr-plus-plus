# Plan — >=5.0 consolidation (2026-11-28)

Lab/product working plan after
[ADR 0011](../../adr/0011-ge5-scope-kernel5-drop.md) and
[SESSION_2026-11-28_197500_DONOR_RESIGN.md](SESSION_2026-11-28_197500_DONOR_RESIGN.md).

**Scope:** kernel >=5 only. Kernel <5 (pre-5.0 SIGSYS trap, 4.4/4.9 phones) is
abandoned. Rootless clone identity (re-signing) is closed; the clone is lab-only
behind a per-version VM patch. Product road: >=5.0 **stock + Vector**.

**Sequence:** Phase 1 stock+Vector engine + UI → Phase 2 clone VM patch engine +
unified UI. No kernel <5 work.

---

## Phase 1 — stock + Vector (>=5.0)

### Engine

| ID | Task | State | Acceptance |
|---|---|---|---|
| P1.1 | Kernel >=5 gate: no SIGSYS trap fallback in the product; `backend=unsupported` on kernel <5; `GPP_ENABLE_PRE_5_TRAP` default 0 | **done** (2026-11-28) | `scripts/build-gpp-seccomp.ps1` builds with `-DGPP_ENABLE_PRE_5_TRAP=0`; `.so` contains `backend=unsupported kernel<5`; no trap call on the probe failure |
| P1.2 | Engine status API: `installMapsSanitizer` returns a status (`0` = user-notif installed, `-1` = unsupported, `-2` = failed); the module publishes it to the host cache; the Manager reads it | **done** (2026-11-28) | `PairIpSeccompHook.installMapsSanitizer` -> Int; `GppXposedModule.publishEngineStatus` writes `/data/user/0/<host>/cache/gpp-engine-status.json`; Manager reads via `su --mount-master`; UI shows `available`/`applied`/`unsupported`/`failed`/`not running` |
| P1.3 | Pack-driven config: replace `gpp.mapsan.*` system properties with a versionCode-keyed JSON/pack (rules, mode, paths), soft-fail on missing pack | **done** (2026-11-28) | `PairIpEnginePackLoader` + `assets/pairip-engine/<versionCode>.json` (`197500`: enabled, rules `0x183`, prctl true); JNI config (rules/dump/prctl); remote pack key `pairip_engine_pack` first, asset fallback; missing/disabled pack = `not_requested` |
| P1.4 | Product binary: keep the trap code out of the shipped `.so` (dead-code elimination or `#if`); lab archive build with `-DGPP_ENABLE_PRE_5_TRAP=1` only | **done** (2026-11-28) | `-ffunction-sections -fdata-sections -Wl,--gc-sections`; the trap functions are absent from the shipped `.so` (nm); dead `g_trap_*` data/branches remain for a later `#if` cleanup |
| P1.5 | E2E: gmsaas Android 14 + Vector 3112 stock, kernel 6.1; kernel <5 shows unsupported | **done** (2026-11-29) | engine E2E green: pack `197500` installed (`rules=0x183`, `backend=usernotif`), stock `init_ok` + license OK, UI `applied`; kernel <5 negative on the A2 Lite 4.9.337: `backend=unsupported`, status JSON `unsupported`, UI `unsupported` |

### UI

| ID | Task | State | Acceptance |
|---|---|---|---|
| P1.6 | Manager/GrindMod status: kernel version, backend (`usernotif`/`unsupported`), engine applied/skipped; rooted "Modding active" truthfulness | **done** (2026-11-28) | PairIP engine row shows the host status + kernel; Vector modding shows `CLI ready`/CLI state; verified on the gmsaas reference |
| P1.7 | In-app Settings: PairIP engine state and kernel requirement; ON only when the engine applies | **done** (2026-11-29) | engine row is live with truthful liveness (`applied`/`unsupported`/`disabled`/`not running`); hook runtime states are version-stamped; stale/absent states are not shown as effective; settings↔runtime E2E per ADR 0002 |
| P1.8 | E2E settings matrix on gmsaas (stock + Vector 3112) | **done** (2026-11-29) | engine `applied`; skipped/partial hook notes; Chat indicators ON/OFF/restart cycle; Vector modding OFF/ON; Command Prefix round-trip; F1/F2/F3 fixed and re-verified on Vector 3112 |

### Non-goals (Phase 1)

- No trap/SIGSYS backend, no `rt_sigreturn`/child-filter work, no 4.4/4.9
  support.
- No identity spoofing (package/path/fd/wrapper/signature).
- No static APK asset patches.

---

## Phase 2 — rootless clone (>=5.0, lab-only)

Detailed plan: [PLAN_2026-11-29_PHASE2_VM_PATCH.md](PLAN_2026-11-29_PHASE2_VM_PATCH.md).
**Guardrail:** the VM patch is clone-only (`pkg != com.grindrapp.android`) and
must never install in the stock+Vector process; a missing/wrong pack fails open.

| ID | Task | State | Acceptance |
|---|---|---|---|
| P2.1 | VM patch engine: versionCode-keyed pack schema, fail-safe (length/magic/fingerprint/original bytes), status; signature-branch patch (the lab's open 208958/83532 branch) | next | patch applies once; wrong pack = soft skip; no `.text`/on-disk asset change |
| P2.2 | Morphe A clone pipeline (LSPatch `-l 1` embed) productization; Manager clone UI | existing lab | clone builds/installs with data preserved |
| P2.3 | E2E: gmsaas clone reaches `libsqliteJni`/Home with the VM patch | blocked on P2.1 | no 161981; else close the clone path and keep stock+Vector |
| P2.4 | Unified Manager UI: clone install/status + stock+Vector status; settings truthfulness | next | one UI, truthful states |

### Non-goals (Phase 2)

- No kernel <5 clone, no trap backend.
- No identity spoofing; no re-signed-stock expectations.
- No version-agnostic promise for the VM patch: it is per host version.

---

## Release gate

1. Phase 1 E2E **green** (2026-11-29): gmsaas stock + Vector 3112, kernel >=5,
   UI truthful; kernel <5 negative green on the A2 Lite.
2. Phase 2 only if the VM signature-branch patch is found and E2E green on
   gmsaas; otherwise the stock+Vector path ships and the clone remains lab-only.
3. No commit until the chosen E2E is green and the user decides the release
   path.
