# Development docs

## Ver.5

- [Vision](vision.md) — official Ver.5 scope, sequence (Morphe A → green → Morphe B), principles
- [ADRs](adr/) — architectural decisions
  - [0001 — Mapping pack schema v2](adr/0001-mapping-pack-schema-v2.md)
  - [0002 — Settings ↔ hook truthfulness](adr/0002-settings-hook-truthfulness.md)
  - [0003 — Morphe A patch backend](adr/0003-morphe-a-patch-backend.md)
  - [0004 — Morphe B static parity](adr/0004-morphe-b.md)
  - [0005 — Dual APK Morphe / Alloy](adr/0005-dual-apk-morphe-alloy.md)
  - [0006 — Alloy DexKit fingerprints](adr/0006-alloy-dexkit-fingerprints.md)
  - [0007 — Morphe B bytecodePatch](adr/0007-morphe-b-bytecodepatch.md)
  - [0008 — libxposed / Vector API 102](adr/0008-libxposed-api-102.md)
  - [0009 — PairIP static decrypt (Morphe B)](adr/0009-pairip-static-decrypt.md)
  - [0010 — Tor-primary distribution + source guarantee](adr/0010-tor-primary-source-guarantee.md)
- [Morphe A](morphe-a.md) — patch orchestrator (`PatchBackend` / LSPatch integrated)
- [Install availability matrix](install-availability.md) — host version list, download sources, working/not-working states
- [Morphe B](morphe-b.md) — post-green static feature parity
- [Lab wiki — PairIP 26.19](lab/pairip/) — TOMBSTONE + Morphe B decrypt phase 1 (ADR 0009)
- [Lab - Grid distance mapping](lab/grid-distance-mapping.md) - spoofed-location grid capture, first-N thresholds, triangulation
- [Lab - Two-client triangulation](lab/two-client-triangulation.md) - 2-point solver, mirror ambiguity, held-out comparison, multi-device merge
- [Dual APK migration](dual-apk-migration.md) — `dev.fatter.gpp.morphe` / `dev.fatter.gpp.alloy`
- [Ver.5 green checklist](ver5-green-checklist.md)
- [E2E Settings ↔ runtime runbook](e2e-settings-runtime-runbook.md)
- [E2E Wave 4 results](e2e-wave4-results.md)
- [E2E Wave 5 — install pipeline + availability](e2e-wave5-install-availability.md)
- [Wave 0 P0 debt freeze](wave0-p0-debt.md)
- [Wave 0 pack keys inventory](wave0-pack-keys-inventory.md)

## Dev env setup

- [Lab environment contract](lab/ENVIRONMENT.md) — machine paths, JDK/Gradle traps, uv/volta/rustup, WSL rules; live check with `scripts/lab-env.ps1`.
- [General setup guide](env_setup.md)

## Platform / manager

- [Trust and distribution strategy (rationale)](trust-strategy.md)
- [Tor-primary distribution (operational spec)](tor-primary-distribution.md)
- [Remote mapping packs](remote-mapping-packs.md)
- [Manager UI — LSPatch & Play download](manager-ui-lspatch.md)
- [News tab](news.md)

## Analysis

- [Wave 0 P0 debt](wave0-p0-debt.md)

## Patches

Patches are located in `dev.fatter.gpp.hooks` package.
When targeting an obfuscated class/method, leave a comment with some sensible code snippet
used to search for the class in newer versions of the G app.

### Patch docs

Each patch should have it's own documentation in [patches](patches/README.md)
