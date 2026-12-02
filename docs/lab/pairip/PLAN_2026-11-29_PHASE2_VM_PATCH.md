# Plan — Phase 2: clone VM signature-branch patch + clone UI (2026-11-29)

Lab-only plan for the rootless clone after
[ADR 0011](../../adr/0011-ge5-scope-kernel5-drop.md) and the Phase 1
consolidation ([PLAN_2026-11-28_GE5_CONSOLIDATION.md](PLAN_2026-11-28_GE5_CONSOLIDATION.md)).

**Premise:** the PairIP native VM verifies the installed base APK signature;
every re-signed clone fails at **161981**, while the Play-signed stock passes
(`SESSION_2026-11-28_197500_DONOR_RESIGN.md`). Identity spoofing is closed. The
only remaining rootless route is a **per-version VM program patch** that skips
the signature-check branch (upstream of the 208958/83532 divergence).

**Guardrail (non-negotiable):** the >=5.0 **stock + Vector** path stays the
product. Phase 2 is a separate, clone-only, lab-only engine. The VM patch must
never install in the stock `com.grindrapp.android` process, and a missing/wrong
pack must fail open (no patch, no crash, no false "fixed" claim).

---

## 1. What is already in place

| Piece | State | Evidence |
|---|---|---|
| In-memory program patch engine | **done (lab)** | `app/src/module/java/dev/fatter/gpp/lab/PairIpVmPatch.kt`: `VmDecryptor.decrypt` AFTER + `VMRunner.executeVM` BEFORE; two-phase verify/write/rollback; idempotent |
| Pack schema v1 | **done (lab)** | `app/src/module/assets/pairip-vm-patches/197500.json`: length 452278, magic `0049415002000000`, SHA-256 + FNV before/after, patches with original/replacement/why |
| Inert validation entry | **done** | offset 377229 `7d -> 7c`; `GppVmPatch: applied=1` on Vector 3080; no crash (proves the hook fires, not the fix) |
| Real-VM clone object diff | **done** | `0x3623c` is a map_files template (identical); the real input is `0x40fb3`, the parsed maps table, type `0x42` stock vs `0x44` clone (`SESSION_2026-11-27_197500_REALVM_CLONE.md`) |
| 161981 detector analysis | **done** | 161981 is a consumer/detector of the maps table, not the decision point; no sanitizer data rule flips it (`SESSION_2026-11-27_197500_161981.md`) |
| Identity matrix | **closed** | Play base+split pass; lab base+split (stock content, no wrapper) 161981; donor lib 161981; LSPatch 161981 (`SESSION_2026-11-28_197500_DONOR_RESIGN.md`) |
| Functional branch offset | **missing** | The signature-check branch is upstream of 208958/83532; the offline harness never reaches 161981; the JVM model diverges at 83532 |

The engine is ready; the missing input is the **branch byte** and its
before/after fingerprints for 197500.

---

## 2. P2.1 — branch discovery (timeboxed, go/no-go)

**Target:** find the VM program byte(s) that select the signature-check/tamper
successor. The program bytes are identical on stock and clone; only the runtime
input differs (the native signature-check result / parsed maps table). A
program-byte patch must therefore change the **branch instruction or its
comparison constant**, not a runtime scratch slot (`prog+0x3623c` is a scratch
slot, overwritten by the VM; already ruled out).

**Method (file-invisible, uses the existing hook):**

1. **Candidate set.** Start from the harness read/write bitmap and the VM
   program disassembly: conditional-branch opcodes whose operands are near the
   208958/83532 predecessors. Exclude offsets the VM writes before reading
   (`firstwritepc != -1 && firstwritepc < firstreadpc`).
2. **Mutation oracle.** For each candidate, build a one-patch pack (original =
   observed byte, replacement = flipped branch/constant) and run the **real
   clone** on gmsaas (disposable instance, Vector 3112 or LSPatch embed).
   - Patch applied: `GppVmPatch: applied=1 offset=...`.
   - Success signal: no `+0x8b124`/161981; the VM reaches the stock successor
     (`83532` family), then `libsqliteJni`/`JNI_OnLoad`.
   - Negative: same 161981; record and move on.
3. **Confirm on stock.** Run the winning patch on Play-signed stock + Vector
   (A/B): it must be inert (stock already passes) and must not regress
   `init_ok`/license/Home.
4. **Freeze the pack.** Record `offset`, `original`, `replacement`,
   `fnv1a64Before/After` (standard FNV-1a 64) and the exact host
   `versionCode`/`versionName`; add the evidence to the session doc.

**Timebox / stop rule:** if the candidate set is exhausted without a verified
successor flip, **stop Phase 2** and keep stock + Vector as the product. Do not
iterate identity/mapping/sanitizer rules; they are closed. Do not patch `.text`
or on-disk assets.

**Deliverable:** a functional pack entry + a session doc with the clone E2E
evidence, or a documented negative and the decision to close the clone path.

---

## 3. P2.2 — engine productization (clone-only)

### 3.1 Gating (protect stock + Vector)

- Add a **clone-only** build/channel flag, e.g. `MORPHE_VM_PATCH` (Morphe A/B
  only), separate from the lab flag `PAIRIP_LAB_VM_PATCH`.
- Install condition becomes:
  `flag && isGrindrHost(pkg) && pkg != GRINDR_PACKAGE_NAME && pack != null`.
  The stock `com.grindrapp.android` process must never install the hook, even if
  the module APK is scoped to it.
- The Alloy/stock+Vector build keeps the flag **false**; its only engine is the
  seccomp maps sanitizer (Phase 1, already green).
- A unit test asserts the gate: stock package + flag = no install; clone +
  flag + pack = install.

### 3.2 Pack schema v2 (per versionCode)

```json
{
  "schemaVersion": 2,
  "versionCode": 197500,
  "versionName": "26.x.y",
  "programs": [
    {
      "name": "t0egBZtxar30wj6o",
      "length": 452278,
      "magic": "0049415002000000",
      "sha256": "c51925...",
      "fnv1a64Before": "4d4bf9d9fa357a4b",
      "fnv1a64After": "....",
      "patches": [
        { "offset": 0, "original": "..", "replacement": "..", "why": "signature-check branch -> stock successor" }
      ]
    }
  ]
}
```

- Resolution order: **remote** key `pairip_vm_patch` (manager -> module remote
  prefs) -> **module asset** `assets/pairip-vm-patches/<versionCode>.json`.
  Missing/invalid/disabled pack = soft skip (`no-pack`), never an abort.
- Keep the v1 parser compatible; v2 adds metadata only.
- Reject a pack whose `versionCode` != host `versionCode`, whose program
  length/magic/fingerprint do not match, or whose patches are out of range;
  restore originals on a failed after-fingerprint (existing pipeline).

### 3.3 Status surface (truthful)

- The module writes a **clone VM patch status** entry to the shared config
  (Bridge), not a root-only file (the Morphe Manager is rootless):
  `vmPatch.status` = `applied` | `skipped` | `failed` | `not_requested`,
  `reason` = `no-pack` | `fnv-before` | `original-mismatch` | `range` |
  `already-patched` | `fnv-after` | `hook-unavailable`, plus `packVersionCode`,
  `hostVersionCode`, `offset`, `updated`.
- The Manager clone section reads it via `Config`/Bridge and shows:
  - `applied` -> **applied** (pack `<versionCode>`, offset)
  - `skipped: no-pack` -> **unsupported on this version** (truthful; no toggle)
  - `skipped: original-mismatch/fnv-*` -> **pack mismatch** (truthful)
  - `failed` -> **failed**
  - missing -> **not running** (clone not started / module not loaded)
- No cosmetic ON: the status is evidence-based, never inferred from the switch.

### 3.4 Tests

- Existing 8 `PairIpVmPatchTest` cases (synthetic 452278 buffer).
- New: v2 parse, remote->asset fallback, clone-only gate, status transitions,
  wrong-version pack rejected, second `executeVM` = `already-patched`.

---

## 4. P2.3 — Morphe A clone pipeline + Manager UI

- The Manager exports the Play-installed stock, clones it, embeds the module
  (LSPatch `-l 1` / Morphe A), preserves data, and installs the clone.
- The clone build includes the **functional pack** for the host `versionCode`
  (asset) or receives it via the remote key.
- UI (clone section):
  - Host version + pack availability (`pack 197500` / `no pack for <versionCode>`).
  - VM patch state (applied/skipped/failed) + reason.
  - Clone install/update action; "data preserved" note.
  - If no pack: the clone section says **unsupported on this Grindr version**
    and offers stock+Vector; it does not claim the clone works.
- Do not reuse the rooted "Modding active" row for the clone; the channels are
  different (stock+Vector vs rootless clone).

---

## 5. P2.4 — E2E gate (gmsaas clone)

1. Disposable gmsaas instance from the reference recipe; Play-licensed stock
   green control (`init_ok`, license OK).
2. Install the clone with the functional pack; launch.
3. **Pass:** `GppVmPatch: applied=1` exactly once; no `+0x8b124`/161981; the VM
   reaches the stock successor; `libsqliteJni`/`JNI_OnLoad`; Home UI populated;
   no second `applied`.
4. **Negative controls:** no pack -> 161981 (proves the patch is the
   discriminator); wrong original -> `original-mismatch` + 161981; stock +
   Vector + pack (if built) -> no regression.
5. Only if green: update the plan/session docs and ask the user for the product
   decision. Otherwise close the clone path; stock + Vector remains the product.

---

## 6. P2.5 — unified Manager UI

- One Manager, two truthful sections:
  - **Stock + Vector (rooted):** engine applied/unsupported (kernel >=5),
    Vector CLI/modding state.
  - **Grindr++ clone (rootless, per-version):** VM patch applied/skipped/failed,
    pack availability, install/update.
- Shared language: `applied` / `unsupported` / `failed` / `not running`; no
  "fixed" from a toggle alone.
- Hook settings keep the Phase 1 truthfulness (runtime status + version stamp).

---

## 7. Risks / non-goals

| Risk | Mitigation |
|---|---|
| Code-region hash of the patched program byte | Device A/B; if it fails, the Java-array patch cannot fix it; do not move to `.text` |
| Stock-path regression | Clone-only gate + A/B on Play stock + Vector |
| Hook timing (`CoreComponentFactory.<clinit>`) | Log `hook installed` before `libpairipcore` load; assert in E2E |
| Pack drift on a new Grindr build | versionCode-keyed pack; missing/mismatch = fail open, no claim |
| Anti-tamper / legal | lab-only until the user decides; not a version-agnostic product promise |

**Non-goals:** kernel <5, trap/SIGSYS, identity spoofing (package/path/fd/
wrapper/signature), `.text` patches, on-disk asset patches, version-agnostic
clone promise.

---

## 8. Sequence and decision gates

```text
P2.1 discovery (timeboxed) --no branch--> STOP: stock+Vector is the product
        |
        v branch pack verified
P2.2 engine (clone-only gate + schema v2 + status + tests)
        |
        v
P2.3 Morphe A pipeline + clone UI
        |
        v
P2.4 gmsaas clone E2E --fail--> STOP / close clone path
        |
        v pass
P2.5 unified Manager UI + docs; ask the user for the product decision
```

**Current next action:** P2.1. The Phase 1 green (P1.5/P1.8) is the release
gate and must stay green while Phase 2 is lab-only.
