# Trust and distribution strategy — rationale

This document records **why** Grindr++ distributes and verifies the way it does. It is intentionally non-operational: the accepted decision is [ADR 0010](adr/0010-tor-primary-source-guarantee.md) and the executable detail is [tor-primary-distribution.md](tor-primary-distribution.md). Here we keep the motivations, the rejected alternatives, and the trade-offs we accepted, so the reasoning survives future refactors.

## 1. Starting constraints (decided 2026-11-17)

1. **GitHub is removed entirely** — runtime endpoints, build pipeline, releases, wiki, news, packs.
2. **The APK signing key is public and lives in the repository.**
3. **Tor is the primary distribution channel.**
4. **The guarantee for an installed module is access to its sources.**
5. The product shape is unchanged: `morphe` (rootless Manager, LSPatch clone), `alloy` (rooted Vector module), `embed` (build-only payload) per [ADR 0005](adr/0005-dual-apk-morphe-alloy.md).

These constraints are not obstacles to work around. They define the trust model, and most of the strategy below follows from taking them seriously.

## 2. The problem: three coupled questions

Any distribution scheme for a sideloaded mod has to answer three questions at once.

- **Publishing:** how does an installed app learn what the current release is, without trusting a server that can be seized or replaced?
- **Provenance:** how does a user know the installed artifact was built from the published sources, when the signing key is public and therefore proves nothing about authorship?
- **Availability:** how does the channel survive without a central host, without becoming unusable for ordinary users?

The usual answers fail individually: a server is a seizure point; a signature without a secret is a namespace, not a proof; decentralization without reproducibility moves trust around instead of establishing it. The strategy couples the three: **the channel identity is the onion key, the pointer is the source history, the proof is reproducibility.**

## 3. Principles

### P1 — The signature is an install/update namespace, never an authenticity claim

Android requires a signature to install and to update. With the signing key public, that is all the signature can mean. Stating this explicitly is safer than pretending: any UI that says "signed by Grindr++" would be a lie, and any verification logic that trusts the certificate would be theater. The certificate stays as what it is: an install namespace, with key rotation permanently disabled (a rotated lineage signed by a public key is an attack primitive, not a recovery mechanism).

### P2 — The source is the guarantee; reproducibility turns it into a proof

"Access to the sources of the installed module" is the chosen guarantee. It becomes mechanical — not aspirational — only if a third party can rebuild the same bytes: pinned toolchain, `SOURCE_DATE_EPOCH`, deterministic packaging, v2-only signing. With the fixed public keystore, even the signed APK is byte-reproducible, so verification reduces to `sha256sum` equality between a rebuild and the installed artifact. The signature does not participate in this check at all.

### P3 — One channel secret, one device secret, nothing else

Only two things are secret:

- the **onion service key** — the identity of the channel and the root of every trust decision;
- the **clone signing key** — generated on device for `com.grindrapp.android.plus`, never exported by the project.

Everything else is public: the APK signing keystore, build scripts, release metadata, the release log. This is the whole point of the public-key decision: eliminate key management, not jump through hoops to protect a key that provides nothing once it is public.

### P4 — The mutable authority is history, not a host

An onion address is a public-key hash, so the circuit authenticates the channel without a CA. But the authority is not the server: it is the git history plus the append-only `head.json` chain (`seq` monotonic, `prev` hash, local head stored on device). A seized service can serve a fork, but it cannot rewrite the clone a user already holds, and a rollback or split becomes visible. We deliberately accept **detection over prevention** here — with a public key, prevention at the Android level does not exist.

### P5 — No silent update

Because the certificate is public, Android would happily install a same-cert "update" from anyone. The only defense is procedural: no auto-update path, hash verification against the head before install, and a first install that is explicit TOFU (the user verifies the published hash once, out-of-band). The verifier app itself — the Manager — is the crown jewel and is treated accordingly.

### P6 — The host APK is Play-only, with certificate continuity

The riskiest input in the old design was remote: `manifest.json` served host-APK URLs and the download path disabled hostname verification. Under this strategy the host comes exclusively from the Play installation, and its certificate must match what is already registered on the device. No remote host URLs, no custom trust anchors. This keeps [ADR 0005](adr/0005-dual-apk-morphe-alloy.md)'s rootless happy path intact and removes an entire attack class without asking anyone to trust us more.

### P7 — Transports are profiles over one schema; none may weaken the invariants

`head.json`, `manifest.json`, `feed.json` and the pack index stay the single source of truth regardless of how they travel. The Tor profile is primary. **Hyphanet** is the designated second channel because its primitives map 1:1 (USK = the versioned head, edition = `seq`; CHK = content-addressed artifacts; the USK private key plays the same role the onion key plays). **Freenet (freenet.org)** is evaluated and deferred: no Android node, and explicitly no anonymity promise, which conflicts with the primary rationale. Optional third-party mirrors (IPFS, magnet) may exist, but their hashes must come from the head — they add availability, never authority.

### P8 — Offline-first degradation

A module that cannot reach the channel must keep working: remote packs → device cache → bundled assets, soft-fail at every step. Distribution policy must never turn into a runtime hard gate; this preserves the Ver.5 principle that version targeting is pack-driven and failure-tolerant.

## 4. What each principle buys

| Threat | Control | Residual risk |
| --- | --- | --- |
| GitHub account takedown | No GitHub dependency at any layer | New hosting must stay alive (publisher machine) |
| Release-server seizure | Onion identity + history + `prev` chain + local head | Fork is detectable, not preventable |
| Malicious "update" (public cert) | Manual install + head hash check + no auto-update | User who skips verification is unprotected |
| MITM on downloads | Tor circuit + no cleartext fallback | Onboarding requires Orbot |
| Malicious host APK | Play-only source + certificate continuity check | Non-Play host requires manual override (documented) |
| Pack tampering | Hash pinned in head; cache/assets fallback | Packs are data; behavior changes are audit-visible |
| Bridge abuse by same-cert app | Caller APK SHA-256 allow-list from the head | Complexity; TOFU on first successful bind |
| Key compromise (onion) | Offline custody; rotation = new address + app update | Old installs must fetch the update from the old address |
| Silent binary substitution | Source + byte-reproducible build; clone attestation | Clone output is input-attested, not byte-attested |

## 5. Alternatives considered and rejected

- **"No private key at all"** — impossible: Android requires a signature for install and update. Replaced first by "no single key" (offline root + scoped keys), then, after the public-key constraint, by "the key is a namespace; trust lives in source + reproducibility".
- **Content addressing as authenticity** (IPFS/Arweave manifests) — proves integrity, not authorship; a self-consistent fork is indistinguishable. Kept only as a mirror mechanism with head-derived hashes.
- **Secret offline release key + quorum of independent mirrors** — workable, but reintroduces a secret and a threshold that only pays off with genuinely independent operators. Dropped in favor of the chosen path: onion identity (one secret) + source guarantee (no threshold needed for correctness, only for availability).
- **GitHub Releases / raw endpoints / GitHub API as primary** — removed by decision; also structurally weak (unsigned inputs, rate limits, single account).
- **Arweave / IPFS / torrent as primary** — rejected: permanent-public storage conflicts with anonymity, public gateways are centralized, torrent has cold-start with no swarm. Allowed as optional mirrors only.
- **Tor as a fallback, not primary** — corrected: the v3 address is the service public key's hash, so the channel is authenticated by construction. DNS+TLS is the weaker primary, not the stronger one.
- **Trusting the signer as the security boundary** — rejected: with a public key there is no signer identity to trust; the boundary is reproducibility plus detection.
- **Deferred, not rejected:** Freenet (freenet.org) for contract-enforced state and `freenet-git`; Hyphanet in-app access (needs a companion node on Android).

## 6. Accepted trade-offs

1. **Onboarding friction** — Tor is required; no cleartext fallback by default.
2. **First install is TOFU** — unavoidable for a sideloaded verifier whose certificate is public.
3. **The publisher machine is load-bearing** — build, sign, publish, and keep content alive (Hyphanet persistent requests; Freenet would need periodic re-PUTs).
4. **Clone artifacts are input-attested** — LSPatch output is not byte-reproducible; the attestation covers host version/cert, payload commit, LSPatch version, pack index.
5. **Bridge hardening adds complexity** — a content allow-list replaces the (now meaningless) `signature` protection.
6. **No CA/DNS safety net** — an onion address is harder to share than a domain; recovery from compromise is a reinstall-class event.
7. **Key rotation is a product event** — v3 rotation stays disabled forever.
8. **Detection is the ceiling** — a well-resourced hostile fork cannot be *prevented*, only made visible through history, reproducibility, and reproducibility attestations when third parties provide them.

## 7. Consequences for the product surface

- An **About/Provenance** screen showing embedded provenance, the current head `seq`/hash, and a link to the source at the embedded commit.
- Onboarding that explains and guides Tor setup instead of failing silently.
- News and security advisories delivered through the signed feed, not through a forge.
- No GitHub links anywhere; credits move to the onion-hosted docs.
- Install flow: head → manifest → hash → explicit prompt.

## 8. Where the decisions live

| Document | Role |
| --- | --- |
| [adr/0010-tor-primary-source-guarantee.md](adr/0010-tor-primary-source-guarantee.md) | The accepted decision |
| [tor-primary-distribution.md](tor-primary-distribution.md) | Operational spec, schemas, migration, acceptance tests |
| [adr/0005-dual-apk-morphe-alloy.md](adr/0005-dual-apk-morphe-alloy.md) | Product split and rootless source of the host APK |
| [adr/0003-morphe-a-patch-backend.md](adr/0003-morphe-a-patch-backend.md) | Patch backend context for clone attestations |
| [adr/0008-libxposed-api-102.md](adr/0008-libxposed-api-102.md) | Module runtime context |

## 9. Open questions

1. Onion key custody: VPS + encrypted backup vs Onionbalance.
2. Sources-in-APK: carry `assets/source/<commit>.tar.zst` in `alloy`/`embed` or provenance only.
3. Tor on Android: Orbot external (v1) vs embedded `tor-android` (post-Ver.5 green).
4. Hyphanet in-app access: companion node vs publisher-side only.
5. Freenet (freenet.org) re-evaluation after Ver.5 green: `freenet-git`, contract-enforced head, Phase 3 attestations.
