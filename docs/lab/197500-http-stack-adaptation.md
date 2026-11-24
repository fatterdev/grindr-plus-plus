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

## Model hooks and HTTP bootstrap (2026-11-24)

Follow-up after the HTTP stack adaptation. All class names below were
re-verified against the 197500 DEX `class_defs`; JADX alone missed `b2p`,
`ot9`, `apr` and `zd9`.

### HTTP bootstrap (`core.*`)

The pack had three wrong-but-existing class names. `InstanceManager` reported
them as hooked, but no real service constructor fired, so
`GrindrPlus.httpClient` was never initialized:

| Key | Before | After | Evidence |
| --- | --- | --- | --- |
| `core.userAgent` | `j9w` | `y4x` | ctor hardcodes `grindr3/26.25.0.197500;197500;`; `a()` builds the UA |
| `core.userSession` | `yaw` | `k6x` | only impl of `j5x`; `s()` = jwt length > 0; `B` = StateFlow; `n` = roles |
| `core.deviceInfo` | `zd9` | `ot9` | only class with `AdvertisingIdClient$Info` + `w6v` (kotlin.Lazy) field `d` |

The `http.*` member keys stay `s`, `B`, `n`, `d`, `a`; `authTokenFlowMethod`
and `rolesMethod` remain empty because the real members are a suspend method
and a `long` getter.

### Data-class remaps

The pack inherited seven 26.24.0 names that are unrelated classes on 197500,
plus the data-class fingerprint form (`TypeName(`) that cannot match an
R8-renamed class. The 11 hard mismatches were:

| Key | Before | After |
| --- | --- | --- |
| `retrofit.success` / `retrofit.fail` | `ngb`/`mgb` + `Success(`/`Fail(` | same names, `implements ogb` |
| `DisableBoosting.RADAR_UI_MODEL` | `gdo` | `b2p` (`field t3g`) |
| `DisableBoosting.FAB_UI_MODEL` | `hvb` | `rdc` (`field l2k`; field `a`=isVisible) |
| `DisableBoosting.NAVBAR_CLASS` | `l7f` | `aqf` (`field HomeRoute`; navbar soft-skipped) |
| `ProfileDetails.CASCADE_PROFILE_UI_DATA` | `np5` | `is5` (fields `a`=profileId, `f`=isBoosting) |
| `ProfileDetails.SERVER_DRIVEN_CASCADE_CACHED_PROFILE` | `np5` | `is5` (dead key) |
| `BanManagement.bannedArgs` | `y33` | `y33` (`field xqk`) |
| `ExpiringMedia.ExpiringImage` | `jb6` | `tn6` (`implements ko6`; key unused) |
| `FeatureGranting.settingDistanceVisibilityViewModel` | `apr` | `ahs` (UiState; struct fingerprint pending) |
| `core.deviceInfo` | `zd9` | `ot9` (the 11th, field mode) |

`TargetFingerprint.typeMatches` now normalizes `$` ↔ `.`, so
`field AdvertisingIdClient.Info` matches `AdvertisingIdClient$Info`.
Data-class field keys were added for `DisableBoosting.FAB_UI_MODEL.isVisibleField`
(`a`), `DisableBoosting.NAVBAR_CLASS.hiddenRouteName` (`StoreAndProfile`),
and the `ProfileDetails.CASCADE_PROFILE_UI_DATA.*` field set (`a/b/c/f/h`;
distanceText/refreshTimestamp explicitly empty).

### Hook adaptations

- `UnlimitedAlbums`: `registerServiceInterceptor` (eager proxies), pack-driven
  `Album`/`AlbumBrief`/`AlbumContent`/`AlbumsList`/`SharedAlbumsBrief` fields,
  `createSuccess(Unit)` for view/remove, GET `v2/albums/shares` removed,
  `Album.isValid` removed, dead `hookService`/`createServiceProxy` deleted.
  `SpankBankAlbum` is an explicit empty remap on 197500; the SpankBank/Fresh
  content models are mapped but not runtime-verified.
- `ProfileViews`: `djn` (`v5/views/{profileId}`) via `registerServiceInterceptor`;
  legacy v4 paths are retained for old packs.
- `DisableUpdates`: `AppUpdateInfo=tz1`, dialog owner `e02`, `AppConfiguration=xv1`
  field `f`; `zzm` soft-skipped; UA hook guarded.
- `DisableBoosting`: radar/FAB remapped; navbar soft-skips because the route
  list is `sfg`, not a `java.util.List`, and no SPV remap exists.
- `ProfileDetails`: cascade boosting reads `is5` fields; the hook is now
  `partial`, with `ProfileBarView`/`ProfileViewState`/`DISTANCE_UTILS`
  soft-skipped.
- `BanManagement`: the ban screen is an **Activity** (`BannedActivity`), not a
  Fragment/Compose screen; the legacy `BannedFragment` UI stays skipped.

### Verification (2026-11-24)

Static/build:

- `:app:assembleAlloyDebug` and `:app:testAlloyDebugUnitTest` green.
- `validate_mapping_packs.py --assets-dir app/src/module/assets/mappings` PASS
  (142 symbols, 52 soft-skipped).
- APK `gpp_v5.0.0-dev-86609a6-alloy-debug.apk` embeds the exact pack
  (SHA-256 `cf12e668…`); both pack copies and both catalogs are identical.
- Static check: zero class symbols with a non-empty `TypeName(` fingerprint
  whose prefix differs from the mapped name.

Runtime (Genymotion SaaS, Android 14 arm64, Grindr 197500; final recipe
`gpp-a14-197500-alloy-final-verified`,
`bedddd01-5d33-4df0-b8d4-d2a01e14f955`):

- `InstanceManager hooked 5/5 classes: y4x, k6x, ot9, xue, zs5` — UA, session,
  device info, location provider v2 and cascade repo are all real.
- `HTTP: invocation hook installed on m2q#invoke`; interceptors registered for
  `q2j`, `s31`, `djn`, `yz6`, `ujm`.
- `Fetching own user ID...` followed by
  `Intercepting request to: https://grindr.mobi/v5/me/profile` — `httpClient`
  is initialized.
- Opening a profile produced `HTTP: djn#g` and
  `ProfileViews: suppressed POST v5/views/{profileId}` (four calls).
- `HTTP: s31#h` / `s31#x` are intercepted without exceptions.
- `STRUCT ProfileDetails.CASCADE_PROFILE_UI_DATA=52dbe323…` and
  `STRUCT FeatureGranting.settingDistanceVisibilityViewModel=41e44404…`;
  both are now `struct:` fingerprints in the pack.
- `DisableUpdates: forced-upgrade dialog hook installed on e02#a`.
- Hook summary: `enabled=7, partial=7, skipped=14, disabled=1, failed=0,
  total=29`.
- No `FATAL EXCEPTION`, no `UninitializedPropertyAccessException`, no
  `Wrong number of arguments`.

The runtime pass also exposed a global `HookAdapter` bug: `Invoker.invoke` is
Java varargs, but the args array was passed as one vararg element, so every
original call with more than one parameter failed with
`Wrong number of arguments; expected N, got 1`. Fixed in `e3be434` by
spreading the array; `RetrofitUtils` passes the proxy-handler triple
explicitly.

## Remaining work

- `DisableUpdates` forced-update path: the `e02#a` hook is installed and
  logged, but the dialog itself was not triggered in the lab (needs a
  forced-update state); `ProfileViews` is verified client-side only.
- `UnlimitedAlbums` intercepts `s31#h/x`; the album-open path (`s31#d`) was
  not exercised because the profiles available in the lab grid had no albums.
  SpankBank/Fresh content fields are explicit soft-skips (no verified UI
  consumer).
- `BanManagement` login capture is correct but not exercised (needs a ban);
  the host ban screen is an Activity, so the legacy `BannedFragment` UI stays
  skipped. A GPP-owned ban-details dialog is the practical alternative.
