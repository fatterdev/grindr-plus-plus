# ADR 0010: Tor-primary distribution with public signing key and source-guarantee verification

- **Status:** Accepted (2026-11-17)
- **Date:** 2026-11-17
- **Related:** [vision.md](../vision.md), [0003-morphe-a-patch-backend.md](0003-morphe-a-patch-backend.md), [0005-dual-apk-morphe-alloy.md](0005-dual-apk-morphe-alloy.md), [0008-libxposed-api-102.md](0008-libxposed-api-102.md), [tor-primary-distribution.md](../tor-primary-distribution.md)

## Context

GitHub is removed from the project: runtime endpoints, CI, releases, wiki, news and packs. The APK signing key is public and lives in the repository; the APK signature is an install/update namespace, not an authenticity proof. The guarantee for an installed module is access to its sources plus a build that any third party can reproduce byte-for-byte. A Tor v3 onion service provides a self-authenticating channel: the address is derived from the service public key, so the circuit authenticates the channel without a CA.

## Decision

1. No GitHub dependency at runtime, build time, or release time.
2. The Tor v3 onion service is the primary distribution channel. The onion address is pinned in the app. Forgejo (source, issues) and a static release server run behind it. Secondary transport profiles are defined in [tor-primary-distribution.md](../tor-primary-distribution.md) §8: Hyphanet (USK head + CHK artifacts) is the designated second channel; Freenet (freenet.org) is evaluated and deferred. No secondary profile may weaken the invariants.
3. The APK signing key stays public in the repo. The signature is never presented as a trust claim. APK Signature Scheme v3 rotation is disabled; a certificate change is a reinstall event.
4. Trust chain: onion identity → git commit → tree hash → deterministic build → byte-identical signed APK. Access to sources is the guarantee; the signature does not participate in trust decisions.
5. Updates are manual: `head.json` over the onion, monotonic `seq`, `prev` chain, local head; no silent update path.
6. The Grindr host APK is only the Play-installed one, verified against the certificate already on the device. No remote host APK URLs.
7. Mapping packs and news are hash-pinned in `head.json` and auditable in the repo. No independent signatures.
8. The bridge gate is a caller APK SHA-256 allow-list, not the `signature` permission alone.
9. Morphe clone attestations are input-level (host versionCode/cert, payload commit, LSPatch version, pack index).

## Consequences

- **Positive:** no hosting account to seize; channel authenticated without a CA; signing-key management disappears; the installed module is verifiable against source; module keeps working offline via pack cache/assets.
- **Negative:** onboarding requires Tor (Orbot); APK downloads are slower; the onion key becomes the single channel secret; the Manager update is TOFU at first install; Android accepts any same-cert APK, so verification must live in the app and in the build.
- **Follow-ups:** onion key custody (Onionbalance vs VPS + backup), sources-in-APK for `alloy`/`embed`, Orbot external vs embedded `tor-android`, Hyphanet in-app access path (companion node vs publisher-side only), Freenet re-evaluation after Ver.5 green.

## Migration

See [tor-primary-distribution.md](../tor-primary-distribution.md) for the operational spec: channel setup, build reproducibility contract, `head.json`/`feed.json` schemas, provenance schema, file-by-file migration checklist, publish/verify runbooks and acceptance tests.
