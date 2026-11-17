# Tor-primary distribution and source-guarantee verification — Operational spec

- **Status:** Accepted (2026-11-17) — [ADR 0010](adr/0010-tor-primary-source-guarantee.md)
- **Applies to:** `morphe`, `alloy`, `embed` (ADR 0005)
- **Scope:** channel setup, build reproducibility, release schemas, in-app verification, file-by-file migration, runbooks, acceptance tests.

## 1. Invariants

1. No `github.com`, `raw.githubusercontent.com`, `api.github.com`, or GitHub Actions in runtime code, build scripts, release process, docs, or app links.
2. The primary channel is a Tor v3 onion service; its address is pinned in the app binary. No cleartext endpoint is used by default for release, pack, news or source traffic.
3. The APK signing keystore is public and committed. It is an install/update namespace, never a trust claim.
4. No APK Signature Scheme v3 rotation. Certificate change = user-visible reinstall.
5. No silent update: every artifact is hash-verified against the onion-authenticated `head.json` and installed manually.
6. The Grindr host APK is taken from the Play installation only (ADR 0005); its certificate is checked against the certificate already on the device.
7. Optional third-party mirrors (magnet/IPFS) are allowed only with hashes obtained from `head.json`.
8. Module operation is offline-capable: if Tor is unavailable, packs fall back device cache → bundled assets; no hard abort.

## 2. Trust chain

```text
onion address (v3, pinned in app; address = service pubkey hash)
   └─ head.json + git repo + release files   (channel authenticated by the Tor circuit)
        └─ commit hash                        (git history; the user's local clone is the anchor)
             └─ tree hash + build.sh          (at that commit, in the repo)
                  └─ deterministic build      (public keystore, pinned toolchain)
                       └─ byte-identical signed APK (SHA-256)
                            └─ installed module (same SHA-256)
```

A signature never participates in trust decisions. Android requires one; we produce a reproducible one.

## 3. Secrets inventory

| Secret | Holder | Purpose | In repo? |
| --- | --- | --- | --- |
| Onion service key (`hs_ed25519_secret_key`) | Off-backend vault or frontend | Channel identity | No |
| APK signing keystore | `release/keystore.p12` | Install/update namespace | Yes |
| Clone signing key | Device (Manager app storage) | Morphe clone updates | No |
| Rebuilder attestation keys (optional) | Independent rebuilders | `commit → unsigned digest` attestations | Public keys pinned in app; private keys never published |

`KEYSTORE_BASE64` / `KEY_ALIAS` / `KEYSTORE_PASSWORD` / `KEY_PASSWORD` CI secrets are removed.

## 4. Channel setup

### 4.1 Host torrc

```conf
HiddenServiceDir /var/lib/tor/gpp/
HiddenServiceVersion 3
HiddenServicePort 80 127.0.0.1:3000      # Forgejo (source, issues)
HiddenServicePort 8080 127.0.0.1:8081    # static release server
HiddenServicePort 22 127.0.0.1:22        # admin publish (key-only auth)
```

All services bind to loopback. No cleartext listeners on the host.

### 4.2 Forgejo

```ini
[server]
ROOT_URL = http://<onion>/gpp/
DISABLE_SSH = true
START_SSH_SERVER = false
[service]
DISABLE_REGISTRATION = true
```

Clone URL: `http://<onion>/gpp.git`. No TLS inside Tor (the circuit is already encrypted and authenticated).

### 4.3 Static release layout (host)

```text
/srv/gpp/releases/
  head.json
  feed.json
  releases/<commit>/
    manifest.json
    gpp_<versionName>-morphe-release.apk
    gpp_<versionName>-alloy-release.apk
    gpp_<versionName>-embed-release.apk
    SHA256SUMS
    provenance/<commit>.json
    source/<commit>.tar.zst
  data/
    spline.json
    version.json
    packs/
      index.json
      <versionCode>.json
```

Served at `http://<onion>.onion/...` (port 8080 mapped through the onion).

### 4.4 Key custody options (open item)

- **Option A — key on VPS + encrypted offline backup.** Simple. Host seizure loses the address.
- **Option B — Onionbalance:** frontend holds the master onion key, N disposable backends. Address survives backend seizure; backends hold no key. Follow upstream Onionbalance v3 documentation for the exact frontend/backend torrc.

### 4.5 Rotation runbook

1. Generate new onion key and address.
2. Announce the new address in `feed.json` and in the repo docs page.
3. Ship an app release pinning the new address (downloaded from the old address until adoption completes).
4. Keep the old service serving a static redirect notice for a defined window (e.g. 2 release cycles / 90 days), then decommission.
5. Record old → new mapping in this spec.

## 5. Build reproducibility contract

### 5.1 Pins

- JDK 17 Temurin (exact build), Gradle wrapper, AGP, Kotlin, Android build-tools version (e.g. `35.0.0`) — sourced from `libs.versions.toml` and pinned in `tools/build.sh`.
- `SOURCE_DATE_EPOCH=$(git show -s --format=%ct <commit>)`.
- `--no-daemon`, offline dependency cache for release builds.

### 5.2 Determinism rules

- `isMinifyEnabled=false` stays (already set in `app/build.gradle.kts`).
- No build timestamps in assets: `provenance.json` carries `source_date_epoch`, never "now".
- `versionName` / `versionCode` stay derived from git (`5.0.0-dev-<sha>`) — already deterministic.
- Sign v2 only, no timestamp options:

```bash
zipalign -f -p 4 app-unsigned.aligned.apk app-unsigned.apk
apksigner sign \
  --ks release/keystore.p12 \
  --ks-pass file:release/keystore.properties \
  --key-pass file:release/keystore.properties \
  --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled false \
  --out app-release.apk app-unsigned.apk
apksigner verify --print-certs app-release.apk
sha256sum app-release.apk
```

Order: build → zipalign → sign → verify → hash. RSA + v2-only + fixed keystore makes the signing block deterministic; the signed APK is the reproducible artifact.

- Two-build check: build twice in separate directories, compare `sha256sum` of the signed APKs.

### 5.3 Fallback

If byte-identity cannot be achieved for a flavor, publish the unsigned payload SHA-256 and document `apksigcopier compare` for third parties. End users compare the unsigned payload; the signed APK hash is informational only. Transition window: one release line.

### 5.4 Scripts

| Script | Contract |
| --- | --- |
| `tools/build.sh [--flavor morphe\|alloy\|embed\|all] [--reproduce]` | Pins toolchain, sets `SOURCE_DATE_EPOCH`, generates provenance, builds, aligns, signs, prints SHA-256. `--reproduce` builds twice and diffs. |
| `tools/verify.sh <apk> <commit>` | Rebuilds `<commit>` and compares SHA-256; falls back to `apksigcopier compare`. |
| `tools/publish.sh <commit>` | Asserts clean worktree; builds all replaced channels; generates `manifest.json`, provenance, source tar; appends `head.json` (`seq+1`, `prev`); updates `feed.json`; writes `SHA256SUMS`. |
| `tools/pack_publish.sh <versionCode>` | Regenerates `packs/index.json`, appends `packs_index_sha256` to the next head. |

All scripts run on the trusted local machine, not on the host.

## 6. Provenance in the APK

`assets/gpp/provenance.json`, present in all flavors:

```json
{
  "schema": "gpp.provenance/1",
  "commit": "<40-hex>",
  "tree": "<git tree hash>",
  "repo": "http://<onion>/gpp.git",
  "source_date_epoch": 1758364800,
  "source_tar_sha256": "...",
  "build_script_sha256": "...",
  "toolchain": {
    "jdk": "17.0.x",
    "gradle": "...",
    "agp": "...",
    "kotlin": "...",
    "build_tools": "35.0.0"
  }
}
```

- `tree = git rev-parse <commit>^{tree}`.
- `source_tar_sha256` over `git archive --format=tar --prefix=gpp-<commit>/ <commit> | zstd -19` (deterministic for a fixed commit).
- No self-hash. No host certificate (that is per-clone; see §9.6).
- **Sources-in-APK (open item):** for `alloy` and `embed`, optionally add `assets/source/<commit>.tar.zst` so the installed artifact carries its own sources for offline audit.

Wiring: a Gradle task generates the file into `layout.buildDirectory.dir("generated/provenance")` and registers that directory as an assets source for the `morphe`/`alloy`/`embed` flavor source sets. The task fails when the worktree is dirty.

## 7. Channel schemas

### 7.1 `head.json`

```json
{
  "schema": "gpp.head/1",
  "seq": 42,
  "prev": "<sha256 of previous head.json>",
  "manifest_sha256": "...",
  "manifest_urls": ["http://<onion>.onion/releases/<commit>/manifest.json"],
  "packs_index_sha256": "...",
  "news_feed_sha256": "...",
  "artifacts": [
    {
      "name": "gpp_5.0.0-dev-abc1234-alloy-release.apk",
      "channel": "alloy",
      "sha256": "...",
      "size": 12345678
    }
  ],
  "attestations": [],
  "published_at": "2026-11-17T12:00:00Z"
}
```

Client rules (enforced in the app):

1. `seq` must be strictly greater than the stored head `seq`.
2. `prev` must equal `sha256(stored head.json)`. Mismatch → refuse and warn.
3. `artifacts[].sha256` must match the downloaded APK before install.
4. Store at `filesDir/head.json` (+ `.bak`). Never downgrade. Never auto-install.

### 7.2 `feed.json`

```json
{
  "schema": "gpp.feed/1",
  "seq": 12,
  "items": [
    {
      "id": "rel-5.0.0-dev-abc1234",
      "date": 1758364800,
      "severity": "info",
      "title": "Grindr++ 5.0.0-dev-abc1234",
      "body_md": "...",
      "url": "http://<onion>.onion/releases/<commit>/"
    }
  ]
}
```

`severity: security` items are surfaced prominently. `sha256(feed.json)` is pinned in `head.json` (`news_feed_sha256`).

### 7.3 `manifest.json` (per release)

Same role as the old remote `manifest.json`, but no host APK URLs, no GitHub download URLs:

```json
{
  "schema": "gpp.release/1",
  "commit": "<40-hex>",
  "version": { "name": "5.0.0-dev-abc1234", "code": 16 },
  "artifacts": [
    { "channel": "morphe", "name": "...", "sha256": "...", "signer_cert_sha256": "..." },
    { "channel": "alloy", "name": "...", "sha256": "...", "signer_cert_sha256": "..." }
  ],
  "packs_index_sha256": "...",
  "published_at": "..."
}
```

### 7.4 `packs/index.json`

```json
{
  "schemaVersion": 2,
  "packs": [
    { "versionCode": 194910, "versionName": "26.23.0", "confidence": "static-jadx", "sha256": "..." }
  ]
}
```

`sha256(index.json)` is pinned in `head.json`; per-pack `sha256` is pinned in the index.

## 8. Transport profiles

The Tor profile is the declared primary (§1, [ADR 0010](adr/0010-tor-primary-source-guarantee.md)). This section defines secondary profiles. They must not change the invariants: the release schemas in §7 stay the single source of truth, and every profile maps onto the same fields.

### 8.1 Profile matrix

| Profile | Status | Role | Android client | Anonymity | Notes |
| --- | --- | --- | --- | --- | --- |
| `tor` | Accepted, primary | head + artifacts + source + feed | self-contained (Orbot SOCKS, §9.1) | yes | §4, §9 |
| `hyphanet` | Designated second channel (§8.2) | head (USK) + artifacts/source (CHK) | not self-contained: companion node; in-app deferred | yes | Java node, cache-based durability |
| `freenet` | Evaluated, deferred (§8.4) | contract state (head/log), `freenet-git` (source) | no Android node; remote node via tunnel only | no (explicit) | alpha; desktop + Docker |

### 8.2 Hyphanet profile

Mapping of the §7 schemas onto Hyphanet primitives:

| Spec element | Hyphanet primitive | Notes |
| --- | --- | --- |
| `head.json` | **USK** `…/gpp-head/<edition>/` | edition = `seq`; the `prev` chain stays client-side; USK private key = the channel secret, same custody rule as the onion key (§4.4) |
| head bootstrap | USK request URI pinned in the app | secondary head source; the client still enforces the §7.1 rules |
| APK, `manifest.json`, `provenance`, `feed.json`, `source/*.tar.zst`, `git bundle` | **CHK** | network enforces the content hash; the SHA-256 in the head remains the cross-transport identifier |
| `packs/index.json` and packs | CHK | same |
| docs | freesite (jSite or FCP) | optional |
| durability | persistent request or periodic re-insert | datastore is a cache, no delete operation; FEC healing helps |

`head.json` extension (optional, added by the publisher when the Hyphanet profile is active):

```json
"transports": {
  "tor": { "head": "http://<onion>/head.json" },
  "hyphanet": {
    "head_usk": "USK@<pubkey-hash>,<decrypt>,AQACAAE/gpp-head/42/",
    "artifacts": {
      "gpp_5.0.0-dev-abc1234-alloy-release.apk": "CHK@<hash>,<decrypt>,<crypto>",
      "manifest.json": "CHK@...",
      "source/<commit>.tar.zst": "CHK@..."
    },
    "packs_index": "CHK@...",
    "feed": "CHK@..."
  }
}
```

Rules:

1. The `transports` block is informational. It never overrides §7.1: any artifact fetched through a secondary profile must still match its `sha256` in the head.
2. CHK inserts happen before the head is built; the USK insert is last (`edition = seq`).
3. USK private key custody, backup and rotation follow §4.4/§4.5 exactly; a USK key compromise is handled like an onion address rotation (new keypair, new request URI shipped via an app update).

### 8.3 FCP publish sketch

Node: local Hyphanet (JRE 9+) on the trusted publish machine, FCP on `127.0.0.1:9481`. FCP is never exposed on the network.

```python
# tools/hyphanet_publish.py — sketch, FCP v2 over localhost:9481
# 1) artifacts -> CHK
for path in [apk_morphe, apk_alloy, apk_embed, manifest, provenance, source_tar, feed, packs_index]:
    chk = fcp.put(uri="CHK@", file=path, get_chk_only=True, dont_compress=True)  # -> CHK URI
    fcp.put(uri=chk, file=path, persistence="forever", real_time=False)          # keep it
    transports["hyphanet"]["artifacts"][name] = chk

# 2) build head.json including the transports block, then insert as USK
head = build_head(seq=prev_seq + 1, transports=transports)
fcp.put(uri=f"USK@{usk_pub_hash},{decrypt},AQACAAE/gpp-head/{head['seq']}/",
        data=head_bytes, persistence="forever", real_time=False)
```

- Raw FCP fields used: `ClientPut` with `URI=CHK@` + `GetCHKOnly=true` + `DontCompress=true`, then `ClientPut` with `Persistence=forever` and `RealTimeFlag=false`; the USK insert uses the versioned URI. Generate the USK keypair once and store it offline (same vault as the onion key).
- Keep-alive: run a persistent request (`ClientGet … Persistence=forever`) for the head USK and the current release CHKs on the publisher node, or re-run the insert block on a cron; otherwise content is dropped by popularity.
- Desktop verification path with Hyphanet: fetch USK → head → CHK; CHK retrieval enforces the digest, then the standard rebuild flow (§11.1) applies unchanged.

### 8.4 Freenet (freenet.org) profile — evaluated, deferred

- The Rust SDK cross-compiles to Android; the node does not. Freenet ships desktop + an official Docker image, and the quickstart states "A mobile app isn't available yet". In-app access would require a remote node reached over SSH tunnel/Tailscale (documented in the Freenet manual).
- No built-in anonymity (FAQ: "does not claim to be an anonymity system"), which conflicts with the Tor-primary rationale.
- Two items to re-evaluate after Ver.5 green: `freenet-git` (works today: `git clone freenet::<prefix>/<repo>`, chunked packs, per-repo ed25519 identity) for source hosting, and the roadmap's Phase 3 signed CI attestations with N-of-M reproducible-build agreement.
- If adopted later, the head moves into a contract whose validity rules enforce signature + monotonic `seq` + `prev` in-network; the client rules in §7.1 stay as the cross-transport contract.

## 9. In-app changes (file-level)

### 9.1 Tor client

- New `dev.fatter.gpp.core.TorClient`: OkHttp with `Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 9050))`.
- Orbot detection/prompt via `OrbotHelper` (Guardian Project) or intent probes; if unavailable, show onboarding instructions; no cleartext fallback.
- Onion address constant lives next to `Constants` and is the only pinned endpoint root.

### 9.2 Endpoints to replace

| File | Current | Replace with |
| --- | --- | --- |
| `app/src/main/java/dev/fatter/gpp/core/Constants.kt:29` | `SPLINE_DATA_ENDPOINT` (raw GitHub) | `http://<onion>/data/spline.json` (hash in head) |
| `app/src/main/java/dev/fatter/gpp/core/Constants.kt:34,37` | wiki URLs | onion docs page |
| `app/src/manager/java/dev/fatter/gpp/manager/MainActivity.kt:101` | `DATA_URL` remote `manifest.json` | onion `head.json` |
| `app/src/manager/java/dev/fatter/gpp/manager/PushNotifs.kt:31` | `CHANNEL_PING_URL` (`news.json`) | onion `feed.json` (hash in head) |
| `app/src/manager/java/dev/fatter/gpp/manager/ui/NewsViewModel.kt:30` | `api.github.com` releases | `feed.json` + head releases |
| `app/src/manager/java/dev/fatter/gpp/manager/ui/HomeViewModel.kt:37-38` | contributors + releases API | `feed.json` + head; contributors removed or static credits |
| `app/src/manager/java/dev/fatter/gpp/manager/ui/NotificationsScreen.kt:136` | GitHub releases link | onion releases page |
| `app/src/manager/java/dev/fatter/gpp/manager/ui/HomeScreen.kt:111` | `github.com/$login` | removed with contributors |
| `app/src/manager/java/dev/fatter/gpp/manager/ui/LogExplorerScreen.kt:189` | GitHub issues | onion Forgejo issues |
| `app/src/manager/java/dev/fatter/gpp/manager/ui/SettingsScreen.kt:111` | repo link | onion Forgejo |
| `app/src/manager/java/dev/fatter/gpp/manager/ui/SettingsDialogs.kt:291` | repo link | onion Forgejo |
| `app/src/manager/java/dev/fatter/gpp/manager/ui/SettingsDialogs.kt:310,329` | upstream credits | keep text; move URLs to onion credits page |
| `app/src/module/java/dev/fatter/gpp/hooks/DisableUpdates.kt:24` | `latest_play.json` | `http://<onion>/data/version.json` (hash in head) |
| `app/src/module/java/dev/fatter/gpp/core/mapping/MappingDictionary.kt:38,410` | packs base + UA with GitHub | onion packs base; UA without GitHub |
| root `manifest.json` | GitHub download URLs | deleted; Install tab no longer downloads a host |
| `README.md`, `docs/news.md`, `docs/remote-mapping-packs.md`, `mapping-packs/README.md` | GitHub URLs | onion URLs |
| `.github/` (all workflows, dependabot, FUNDING) | GitHub CI | `tools/build.sh` + Forgejo Actions or local publish |

### 9.3 Host APK (critical)

- `InstallScreenViewModel.loadVersionData` / `InstallScreen` version selector: stop parsing remote host URLs.
- Host source = installed Play package `com.grindrapp.android`: `applicationInfo.sourceDir` + `applicationInfo.splitSourceDirs`.
- Before patch: `PackageManager` signing info SHA-256 must equal the certificate already registered for that package; otherwise refuse.
- `Download.kt`: delete `getCustomTrustedOkHttpClient` (hostname verification disabled, `R.raw.cert`) or leave it with no callers; the host never comes from the network again.
- `PlayGrindrDownloadStep` remains the pack-aware selector (preferred `versionCode`), reading `src/module/assets/mappings/index.json` only.

### 9.4 Packs

- Fetch `index.json` from onion; verify `sha256(index.json) == head.packs_index_sha256`.
- Verify each pack `sha256` after fetch; mismatch → cache → assets (existing `MappingDictionary.loadForVersion` order).
- Cache stores the verified hash alongside the pack file.

### 9.5 Bridge gate

On every AIDL entry point in `app/src/main/java/dev/fatter/gpp/bridge/BridgeService.kt`:

1. `uid = Binder.getCallingUid()`; package = `PackageManager.getNameForUid(uid)`.
2. `hash = sha256(caller.applicationInfo.sourceDir)`.
3. Allow-list = last accepted Manager hash (TOFU on first successful bind) plus `head.artifacts` hashes.
4. If `hash` is not in the allow-list: reject. If it matches a new hash present in the head, update the stored hash.

Keep the `signature` permission for compatibility; the content check is the real gate.

### 9.6 Clone attestation

Written by `MorpheOrchestrator` after LSPatch success:

```json
{
  "schema": "gpp.clone-attestation/1",
  "host": {
    "package": "com.grindrapp.android",
    "versionCode": 194910,
    "cert_sha256": "...",
    "source": "play-installed"
  },
  "payload": { "commit": "<40-hex>", "min_sdk": 26 },
  "lspatch": { "version": "..." },
  "packs_index_sha256": "...",
  "output_cert_sha256": "...",
  "created_at": "2026-11-17T12:00:00Z"
}
```

Stored at `filesDir/clones/com.grindrapp.android.plus/attestation.json`. Legacy clone-signing-key backup/export stays user-visible.

## 10. Publish and host operations

Build and publish happen on a trusted local machine; the host is dumb.

```bash
tools/publish.sh <commit>
torsocks rsync -av --delete /srv/gpp-staging/ gppadmin@<onion>:/srv/gpp/releases/
```

Host contains: static server, Forgejo. No build tooling, no signing keys, no source of truth.

Admin access only over onion SSH (key-only).

## 11. Verification runbooks

### 11.1 Third party (desktop)

```bash
git clone http://<onion>/gpp.git && cd gpp
git checkout <commit>
tools/build.sh --flavor alloy --reproduce
sha256sum app/build/outputs/apk/alloy/release/*.apk
adb shell pm path dev.fatter.gpp.alloy
adb pull <path> installed-alloy.apk && sha256sum installed-alloy.apk
```

Identical hashes ⇒ the installed module is exactly that source.

Fallback if byte-identity fails:

```bash
apksigcopier compare gpp_..._alloy-release.apk rebuild-unsigned.apk
```

### 11.2 On-device

- Manager About/Provenance screen: embedded `provenance.json`, current head `seq`/hash, button opening the onion git page at the embedded commit.
- Install flow: head → manifest → artifact hash → install prompt. No auto-install.

## 12. Acceptance tests

1. Reproducibility: second machine builds `alloy` and `embed` → identical SHA-256; `morphe` identical or fallback documented.
2. Head monotonicity: lower `seq` or mismatched `prev` → app refuses and warns.
3. Artifact tamper: flip one byte in a released APK → hash check fails before install.
4. Host tamper: replace the installed Play host with a self-signed build → Manager refuses (cert mismatch).
5. Pack tamper: modify a pack after index generation → hash mismatch → cache fallback.
6. Bridge: same-cert app with a non-allow-listed hash → rejected.
7. Tor: no Orbot → guided onboarding, no cleartext fallback; Orbot running → head fetched, `seq`/hash shown.
8. GitHub audit: no `github` references remain in `app/src`, `.github/`, docs, README (historical attribution allowed as plain text only).

## 13. Open items

1. Onion key custody: Option A (VPS + encrypted backup) vs Option B (Onionbalance).
2. Sources-in-APK: embed `assets/source/<commit>.tar.zst` in `alloy`/`embed` or keep provenance only.
3. Tor on Android: Orbot external (v1) vs embedded `tor-android` (post-Ver.5 green).
4. Hyphanet in-app access: companion node (documented remote/desktop path) vs onion-only for the app, Hyphanet publisher-side only.
5. Freenet (freenet.org) re-evaluation after Ver.5 green: `freenet-git` for source, contract-enforced head, Phase 3 attestations.
