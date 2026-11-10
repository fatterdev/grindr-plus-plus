# Morphe B PairIP static decrypt (phase 1)

## What landed

| Piece | Role |
|-------|------|
| `PairIpStaticDecrypt` | Detect → splice natives → stub integrity DEX |
| `scripts/pairip_dump_natives.py` | Dump stock RX → splice into `.so` pack |
| `pairip-decrypt/185656/` | Lab pack for Play 26.19.0 / 185656 (`libsqliteJni.so`) |

Wired into `MorpheBPatchEngine.apply` **before** feature bytecode (ADR 0007/0009).

## Produce / refresh a pack

```text
# Vector off so PairIP can decrypt
adb shell su -c '/data/adb/modules/zygisk_vector/cli modules disable com.gpp.alloy'
adb shell am force-stop com.grindrapp.android
adb shell monkey -p com.grindrapp.android -c android.intent.category.LAUNCHER 1
# wait until Login/Home; lib must be mapped

python scripts/pairip_dump_natives.py --version-code 185656 \
  --out pairip-decrypt/185656 \
  --apk-so .tmp/pairip-185656/libsqliteJni.so

adb shell su -c '/data/adb/modules/zygisk_vector/cli modules enable com.gpp.alloy'
```

Extract encrypted `.so` from the arm64 split first if needed (see experiment log).

## Install path

Morphe Orchestrator → Morphe B (PairIP + bytecode) → LSPatch embed.  
Stage `pairip-decrypt/<versionCode>/` next to the exported APKs (or keep under repo root so resolve walks find it).

## Not done yet

- Auto-dump on device during Install
- Additional encrypted libs beyond `libsqliteJni` (194910 stock dump shows none: every other mapped lib is
  byte-identical to disk, including `libpairipcore.so`)
- Full offline VM → Java rewrite (strings / virtualized methods)
- E2E proof: Grindr++ clone boots on 185656/194910 with pack applied

## 2026-11-10 — phase 2 status (194910)

- `PairIpStaticDecrypt.resolvePackDir` is now **version-aware**: it reads `android:versionCode` from the
  base APK's binary manifest, prefers `<versionCode>/` (or a pack whose `pack.json` declares it), and
  fails soft when several packs exist and the host version is unknown. Unit tests cover the manifest
  parser and the selection (9 tests in `PairIpStaticDecryptTest`).
- The 194910 pack is validated against a stock in-memory dump (`scripts/pairip_dump_libs.py`):
  `libsqliteJni` RX differs from disk only in `0x48778..0x54f28`, and `libpairipcore` is not encrypted.
- The clone crash on 194910 is **not** caused by this module: it reproduces with a stock origin APK, with
  the stock encrypted `libsqliteJni` in the split, and with the Play certificate faked. See
  [PHASE2_194910.md](PHASE2_194910.md). Next lever is the LSPatch embed mode, not the pack.
