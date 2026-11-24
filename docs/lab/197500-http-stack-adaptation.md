# 197500 HTTP stack adaptation (26.25.0)

Date: 2026-11-23  
Target: Grindr **26.25.0** / `versionCode` **197500**  
Channel: Alloy debug (`dev.fatter.gpp.alloy`) on Genymotion Pixel 9 ARM64, Android 14  
Lab recipe: `gpp-a14-197500-alloy-http-verified` (`0915f6c7-51d8-4e7b-ad7d-17dfadb857b4`)

## Problem

197500 no longer ships Retrofit 2. The HTTP client is an R8-renamed Retrofit fork:

| Role | 26.16.1 (179451) | 26.25.0 (197500) |
| --- | --- | --- |
| Service factory | `retrofit2.Retrofit#create(Class)` | `o2q#a(Class)` |
| POST annotation | `retrofit2.http.POST` | `jyl` |
| GET annotation | `retrofit2.http.GET` | `lrd` |
| PUT annotation | `retrofit2.http.PUT` | `lyl` |
| DELETE annotation | `retrofit2.http.DELETE` | `qx8` |
| Success wrapper | `r84` (`Success(successValue=`) | `ngb` |
| Fail wrapper | `q84` (`Fail(failValue=`) | `mgb` |
| Proxy handler | Retrofit internal | `m2q` (`b` = service interface class) |

Two consequences:

1. `RetrofitUtils` resolved `retrofit2.Retrofit` and `retrofit2.http.*`; every
   Retrofit-dependent hook was skipped or partial.
2. 197500 creates service proxies eagerly during DI graph construction, **before**
   `HookManager.registerHooks`. A factory hook on `o2q#a` therefore misses the
   already-created singletons. Hooking `m2q#invoke` covers both old and new proxies.

The first 197500 pack also contained stale exact-name remaps from 26.24.0 that
exist on 197500 but are unrelated classes (`fm6`, `ezl`, `pji`, `c31`, `zya`,
`yya`, `t23`, `iz1`). Those were replaced with JADX-proven classes.

## Changes

- `MappingDictionary.resolveOptional(key, fallback)` — absent optional keys use
  the legacy literal; a present empty key remains an explicit soft-skip. This
  keeps older packs working while adding 197500-only keys.
- `RetrofitUtils`:
  - Optional pack keys: `http.client`, `http.client.createMethod`,
    `http.client.invocationHandler`, `http.client.invokeMethod`,
    `http.client.serviceClassField`, `http.annotation.{post,get,put,delete}`.
  - `registerServiceInterceptor(serviceClass, interceptor)`:
    - 197500: hooks `m2q#invoke` once and dispatches by service interface.
    - Legacy: wraps `Retrofit#create` per service class.
  - Existing `hookCreate` / `hookService` / `createServiceProxy` remain for
    hooks not yet migrated.
- `ChatIndicators` — intercepts `v4/chatstatus/typing` and returns `ngb(Unit)`.
- `LocalSavedPhrases` — intercepts `v3/me/prefs` (GET), `v3/me/prefs/phrases`
  (POST), `v3/me/prefs/phrases/{id}` (DELETE) and
  `v4/phrases/frequency/{id}` (POST). Request field falls back from `phrase`
  to R8 `a`; response map is keyed by phrase id.
- `BanManagement` — login capture migrated to `q2j` / `mgb` / `z5g.b`;
  legacy `BannedFragment` UI is explicitly skipped (ban UI is Compose on 197500).
  Runtime status is `partial`, not `enabled`.
- Pack 197500 (`mapping-packs/197500.json` and the module asset copy):
  - `retrofit.success` = `ngb`, `retrofit.fail` = `mgb`.
  - `ChatIndicators.CHAT_REST_SERVICE` = `yz6`.
  - `LocalSavedPhrases.PhrasesRestService` = `ujm`.
  - `BanManagement.LoginRestService` = `q2j`.
  - `BanManagement.bannedArgs` = `y33`; `bannedFragment` = empty.
  - `UnlimitedAlbums.AlbumsRestService` = `s31` (hook stays skipped: model removed).
  - `DisableUpdates.appUpgradeManager` = empty (`iz1` is a GAM ad-slot mapper).
  - New `http.*` keys above.

## Runtime verification

Alloy debug, Grindr 197500, `HookManager` summary after the change:

```text
enabled=7, partial=3, skipped=18, disabled=1, failed=0, total=29
```

Before: `enabled=5, partial=2, skipped=21, disabled=1, failed=0`.

Revived:

| Hook | Status | Evidence |
| --- | --- | --- |
| `ChatIndicators` | enabled | `HTTP: yz6#A` on typing; synthetic `ngb(Unit)` |
| `LocalSavedPhrases` | enabled | `Intercepted GET v3/me/prefs` / `Loaded 0 local phrases`; `Adding new local phrase` / `Phrase saved locally`; phrase visible in Saved Phrases |
| `BanManagement` | partial | `HTTP: interceptor registered for q2j`; ban UI skipped |

No `FATAL EXCEPTION`, no `SuperNotCalledException`; `ChatActivityV2` and
`HomeActivityOriginal` stable.

## Remaining work

- `ProfileViews` / `UnlimitedAlbums` / `DisableUpdates` still need model-level
  adaptation, not just remaps.
- `BanManagement` UI needs the Compose ban screen; only login capture is active.
- The 197500 pack still has 11 data-class fingerprint mismatches and 51 soft-skipped
  symbols. Re-run the remap only after teaching `scripts/remap_mapping_pack.py` to
  validate exact names against fingerprints (the 26.24.0 exact pass produced false
  positives).
