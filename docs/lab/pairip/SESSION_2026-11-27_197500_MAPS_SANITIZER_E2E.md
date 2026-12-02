# Session — 197500 maps sanitizer E2E on the real tamper path (subagent H)

- **Date:** 2026-11-27
- **Goal:** run the native `/proc` maps sanitizer
  (`gpp_pairip_seccomp.c` SANITIZE mode) end-to-end on the real PairIP tamper
  path and decide whether it reconstructs the stock maps view and removes the
  `libpairipcore+0x8b124` crash.
- **Verdict:** **the sanitizer runs and the tamper path is green on
  gmsaas Android 14.** With stock Play 197500 + **Vector 3112**, the sanitizer
  served the maps with the LSPlant `/memfd: (deleted)` pair removed
  (`dropped=2`), the `+0x8b124` SIGSEGV did **not** happen, the Play license
  check succeeded, and the full Home UI loaded (grid populated). The
  **Vector 3080 no-op control** is also green with the same build
  (`dropped=0`, `init_ok`, Home). The earlier failures were sanitizer-induced,
  not VM limits; the fixes are listed in §4.
- **Android 15 / real-VM LSPatch clone (MI Note 2):** the clone was rebuilt
  with the sanitizer module and updated in place (data preserved), but the
  **seccomp user-notif filter cannot install on the phone kernel**
  (`4.4.302`, `filter install failed errno=22`; user-notif needs Linux ≥5.0).
  The VM therefore still crashes at `+0x8b124`. The A2 Lite (`4.9.337`) has
  the same pre-5.0 limit. The remaining step is a 4.9-safe mechanism
  (GOT/PLT hook or SIGSYS trap), see §6.
- **Scope:** lab-only. No commits, no `.text` patch, no on-disk asset patch.
  The only product-adjacent change is the lab C file and its prebuilt `.so`;
  the default rule set is now the transparent E2E set.

---

## 1. Environment / device path

| Item | Value |
|---|---|
| Device | gmsaas instance `mapsan-h`, `4c0f71ba-ccec-4b72-aec9-cb644ebe035c` |
| Recipe | `gpp-a14-197500-alloy-final-verified` (`bedddd01-5d33-4df0-b8d4-d2a01e14f955`) |
| OS / kernel | Android 14 (API 34), Genymotion cloud_arm, Linux 6.1 (seccomp user-notif + ADDFD) |
| Host app | stock Play-signed `com.grindrapp.android` 26.25.0 / versionCode 197500, `/data/app/~~dUnLXfoLRn31M-IowYtjUg==/com.grindrapp.android-VMVyAMAVWGCXPr-z4Lw5Ag==/` |
| Framework | Vector 3080 (`vector3080-backup.tgz`) and Vector 3112 (`vector3112.tgz`), API 102, module scope `com.grindrapp.android/0` |
| Lab module | `dev.fatter.gpp.alloy` `5.0.0-dev-7e6d199`, `PAIRIP_LAB_MAPS_SANITIZER=true` |
| Physical phones | MI Note 2 `158892a4` (Android 15, kernel **4.4.302**), stock 197500 at `/data/app/~~k3dfH_71p3eSqLQiSVCkLQ==/com.grindrapp.android-mI6JWLDU8_xInj30z_7DOw==`, real-VM `.plus` clone at `~~Cx1GKujTxhH144Uwjqv0uA==`; A2 Lite `17a3c47f0305` (Android 15, kernel **4.9.337**). Both are pre-5.0 and cannot run the seccomp user-notif filter (§6). |

The gmsaas recipe is the documented fallback; it was already at the stock
Play 197500 install and the Alloy scope. Vector was swapped between 3080 and
3112 by replacing `/data/adb/modules/zygisk_vector` with the matching tgz and
rebooting (the Vector scope DB under `/data/adb/lspd/config/` persists).

> The gmsaas adb port changes on every reboot; re-run
> `gmsaas instances adbconnect <uuid>` and use the returned `localhost:<port>`.
> All device commands below use the port of that boot.

---

## 2. Build / install (harness evidence)

```powershell
# C library (NDK 27, arm64-v8a, API 26)
pwsh -NoProfile -File scripts/build-gpp-seccomp.ps1

# Full lab module (normal hooks + sanitizer); drop ALLOY_LAB_MINIMAL for E2E
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleAlloyDebug `
  "-Pgpp.pairipLabMapsSanitizer=true"

# Minimal no-Java-hooks variant used for the first tamper pass
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleAlloyDebug `
  "-Pgpp.alloyLabMinimal=true" "-Pgpp.pairipLabMapsSanitizer=true"

# LSPatch embed module for the real-VM clone (Android 15)
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleEmbedDebug `
  "-Pgpp.pairipLabMapsSanitizer=true" "-Pgpp.alloyLabMinimal=true" `
  "-Pgpp.pairipLabSkipIntegrityStubs=true"
```

| Artifact | Size | SHA-256 |
|---|---:|---|
| `libgpp_pairip_seccomp.so` final (adds the `gpp.stockSplitPath` override) | 37,176 B | `B44B60D3CFBE91958EF74BBDCEBB72C0413CEDDCD44ACEE63E3822B0F49E3879` |
| `libgpp_pairip_seccomp.so` used for the gmsaas E2E | 37,096 B | `A4C2A1400D4C965BB62EE1B2FEED1BB90AA765B0C99CD8033BDD0412DC29A2ED` |
| Alloy full APK (gmsaas E2E) `app/build/outputs/apk/alloy/debug/gpp_v5.0.0-dev-7e6d199-alloy-debug.apk` | 30,955,537 B | `E3AD3E3221B55AB771C396748AEEBA4030DFCE030139083CFDBCD13031D7B17E` |
| Embed APK (Android 15 clone) `app/build/outputs/apk/embed/debug/gpp_v5.0.0-dev-7e6d199-embed-debug.apk` | 12,588,035 B | `C19CBF2101257DFDE664FA8CE7AFF6AA54433A9160E5894BAF344BECDF8F8613` |

`BuildConfig` of the final APK: `ALLOY_LAB_MINIMAL=false`,
`PAIRIP_LAB_MAPS_SANITIZER=true`; the APK contains
`lib/arm64-v8a/libgpp_pairip_seccomp.so`.

Install / run:

```powershell
adb -s localhost:<port> install -r -d app\build\outputs\apk\alloy\debug\gpp_v5.0.0-dev-7e6d199-alloy-debug.apk
adb -s localhost:<port> shell "am force-stop com.grindrapp.android"
adb -s localhost:<port> shell "am start -n com.grindrapp.android/com.grindrapp.android.HomeActivityOriginal"
adb -s localhost:<port> logcat -d -v threadtime > mapsan-<run>.txt
```

Lab iteration knobs (system properties, read once at install time):

| Property | Meaning |
|---|---|
| `gpp.mapsan.rules` | rule bitmask; default `0x183` (see §4) |
| `gpp.mapsan.dump` | `1` = dump the first/last sanitized + raw maps to `/data/user/0/<pkg>/cache/gpp-mapsan-*.txt` |

---

## 3. What the VM sees (device evidence)

Stock Play 197500 + **Vector 3112**, full module, explicit
`gpp.mapsan.rules=0x183` (the same mask the final build makes the default;
the 3112 runs used the build immediately before that default flip):

```text
GppSeccomp: mapsan rules=0x183 dump=1
GppSeccomp: install mode=2 addfd=1 read_filter=1
GppSeccomp: helpers sup_tid=... wd_tid=...
GppSeccomp: filter installed fd=512
GppSeccomp: maps sanitizer installed stockPath=.../split_config.arm64_v8a.apk module=.../dev.fatter.gpp.alloy.../base.apk
GppSeccomp: maps open path=/proc/self/maps flags=0 size=237530 dropped=2 merged=0 addfd=1
GppSeccomp: status fallback fd=66 size=1162 threads=22
...
GPP-Debug: {"location":"GrindrPlus.init","message":"init_ok","data":{"initTimeMs":562}}
LicenseClient: License check succeeded.
```

- **No `Fatal signal 11`, no `#00 pc ... libpairipcore.so (offset 0x140c000)`,
  no `strlen(NULL)`, no `/proc/self/status` loop.**
- `topResumedActivity=com.grindrapp.android/.ui.home.HomeActivity`; screenshot
  `mapsan-3112-full-r183-home.png` shows the populated grid.
- The same result holds with the minimal no-hooks module
  (`mapsan-3112-r183.txt`, `mapsan-3112-r183-after.png`): license succeeded and
  the Home UI came up after waking the screen.

**Vector 3080 no-op control**, same final APK, default rules (property cleared
by reboot):

```text
GppSeccomp: mapsan rules=0x183 dump=0
GppSeccomp: maps open path=/proc/self/maps flags=0 size=237225 dropped=0 merged=0 addfd=1
GPP-Debug: {"location":"GrindrPlus.init","message":"init_ok","data":{"initTimeMs":406}}
LicenseClient: License check succeeded.
```

- `dropped=0` (3080 has no unnamed LSPlant memfd at check time), no crash,
  Home UI up (`mapsan-3080-full-default-home.png`).
- This is the regression check: the sanitizer is a no-op on the stock+Vector
  3080 maps and does not change the green control.

### 3.1 The 3112-only mapping that mattered

Raw maps at the first VM read (dumped by the sanitizer):

- 3112: `74b53f1000-74b53f2000 r-xs ... /memfd: (deleted)` +
  `74b53f2000-74b53f3000 rw-s ... /memfd: (deleted)` (inode 1212) - the
  **LSPlant trampoline pool**. This pair is present at 0.13 s, before the
  module dex.
- 3080: no `/memfd: (deleted)` pair at the same age (or later).
- Both versions: the 15.6 MiB `r--s` `libart.so` ElfImage, the 12 per-page
  `r-xp` splits, and the `/memfd:jit-cache` / `jit-zygote-cache` mappings.
  These are **tolerated** by the VM on 3080 and are **not** dropped by the
  final rules.
- Neither run had `dev.fatter.gpp` or `[anon:dalvik-DEX data]` in the first
  maps read; the 77 MiB module-dex block is not the early trigger on 3112.
  The DEX rule is retained for the later/clone case.

### 3.2 Crash baselines (same instance, same app)

| Configuration | Result |
|---|---|
| 3112 + minimal module, no sanitizer | `+0x8b124`, `x2=x20=e2f2e617cdfb5051`, `x11=0x33cf3` |
| 3112 + sanitizer `0x181` (realfd+status+dex) | `+0x8b124` at 0.18 s (`dropped=0`) |
| 3112 + sanitizer `0x185` (+libart ElfImage drop) | `+0x8b124` at 0.18 s (`dropped=1`) |
| 3112 + sanitizer `0x183` (+LSPlant memfd drop) | **no crash, license OK, Home** |
| 3080 + sanitizer full old rules (`0x7f`, ADDFD) | `+0x8b124` at 1 s |
| 3080 + sanitizer `0x0` (ADDFD, byte-identical maps) | `+0x8b124` at 1 s |
| 3080 + sanitizer `0x100` (real fd, byte-identical maps) | `+0x8b124` at 1 s (real status) |
| 3080 + sanitizer `0x180` (realfd+status) | green |
| 3080 + sanitizer `0x183` (final default) | green, `dropped=0` |

---

## 4. Sanitizer changes that made it work

The 2026-11-26 reconstruction was not transparent to the VM. Four fixes:

1. **Serve maps/status through a real proc fd, not an ADDFD memfd**
   (`GPP_RULE_REALFD`, bit 8). A byte-identical sanitized view in a memfd
   still crashed: the VM can `fstat`/`fstatfs`/`readlink` the fd and see
   tmpfs (`/memfd:gpp-maps (deleted)`, size != 0). The filter now always
   traps `read`/`pread64`/`lseek`/`close`; the supervisor performs the real
   `open` in the shared fd table and returns that fd, and serves the snapshot
   from the read hook. `fstat`, `fstatfs`, `readlink(/proc/self/fd/N)` and
   `fdinfo` therefore show a genuine `/proc/.../maps`.
2. **Status must be the stock snapshot** (`GPP_RULE_STATUS`, bit 7). The real
   `/proc/self/status` of the filtered process has `NoNewPrivs: 1` and
   `Seccomp_filters: 2`; with the real status even the byte-identical
   real-fd maps crashed. The snapshot's `Pid`/`Tgid`/`NSpid`/`NStgid` are
   patched to the live pid and `Threads` to the visible task count.
3. **The LSPlant memfd rule must match only the unnamed pool**
   (`GPP_RULE_MEMFD`, bit 1). The old substring match
   (`/memfd:` + `(deleted)`) also dropped the stock `/memfd:jit-cache` and
   `/memfd:jit-zygote-cache` mappings, which made the 3080 control crash.
   The rule now drops exactly `/memfd: (deleted)` (the 4 KiB r-xs + rw-s
   LSPlant pair); the JIT caches survive.
4. **The rest of the reconstruction is off by default.** Dropping the
   `r--s` libart ElfImage, merging the libart splits, the pathname needles,
   and the map_files/task/getdents filters all changed the stock-shaped view
   the VM accepts on 3080 and/or 3112. They remain available as rule bits for
   the clone, but the default is the transparent set:

```text
GPP_RULE_DEFAULT = REALFD | STATUS | DEX | MEMFD = 0x183
  bit 0 DEX      drop [anon:dalvik-DEX data] >= 16 MiB
  bit 1 MEMFD    drop /memfd: (deleted) only (LSPlant)
  bit 2 ELFIMAGE drop r--s libart ElfImage          (off)
  bit 3 MERGE    merge contiguous libart VMAs       (off)
  bit 4 NEEDLES  pathname/module-path drops         (off)
  bit 5 MAPFILES filter map_files getdents          (off)
  bit 6 TASK     hide helper tids from task listing (off)
  bit 7 STATUS   stock /proc/self/status snapshot   (on)
  bit 8 REALFD   real proc fd + read hook           (on)
  bit 9 GETDENTS trap getdents64 at all             (off)
```

`gpp.mapsan.rules` overrides the mask; `gpp.mapsan.dump=1` writes
`gpp-mapsan-{first,last}.txt` and `gpp-mapsan-raw-{first,last}.txt` to the
app cache for diffing.

Additional fix: with the read filter on, the installer's own `close(listener)`
was trapped before the supervisor had received the listener fd, deadlocking
the installing thread in `__seccomp_filter`. The listener fd is now written
to the supervisor pipe before the original fd is closed.

Host test (`tmp-grid-lab/pairip-197500/seccomp-test/`): the harness forces
`g_rules = GPP_RULE_ALL` and its synthetic maps now use the unnamed LSPlant
memfd plus a JIT cache. Result: `PASS failures=0` (including the new
`JIT memfd cache kept` check).

---

## 5. Interpretation vs the G finding

G identified `prog+0x40fb3` (parsed maps table) as the branch input: type
`0x42` stock vs `0x44` clone, and the APK-check slots `0x61792`/`0x61e58`/
`0x62d7e` as `1` stock vs hashes/`0xffffffff` clone. This session did not run
the perf probe, so the table type and slot values were **not directly read
back**. The evidence that the check passed is behavioral and consistent:

- the exact `+0x8b124` tamper branch (`x2=x20=e2f2e617cdfb5051`,
  `x11=0x33cf3`) is gone on 3112 with only the LSPlant memfd pair hidden;
- the license check (`LicenseClient: License check succeeded`) and the full
  Home UI load, which the tamper branch prevents;
- the same build is a no-op on 3080 (`dropped=0`, `init_ok`).

The 3112-only early trigger is the LSPlant memfd pair, not the 77 MiB module
dex. The module dex rule stays for the clone/late case but did not fire in
these runs.

---

## 6. Android 15 real-VM LSPatch clone (MI Note 2) — seccomp blocked by kernel 4.4

The MI Note 2 `158892a4` (Android 15, `adb root`) was reconnected after the
gmsaas work. The real-VM `.plus` clone from G was backed up, then updated in
place with the sanitizer build.

### 6.1 Clone build / install

```text
Backup: tmp-grid-lab/pairip-197500/backup-minote2-plus-mapsan-20261127/
        base.apk 127,775,986 B, arm64 39,475,754 B, xxhdpi 23,651,114 B
Clone:  Manager LabCloneActivity, bundle gplay-197500.zip,
        mod embed-mapsan.apk (12,588,035 B, SHA-256 C19CBF21…8F8613),
        label mapsan1, pack /data/local/tmp/gpp-lab/pack, skip_install true
        CLONE_RESULT=SUCCESS
Output: base 127,780,082 B, arm64 39,479,850 B, xxhdpi 23,655,210 B
        (cert CN=Grindr++, SHA-256 b3704190…35eb — same as the installed clone)
Install: adb install-multiple -r -d base.apk split_config.arm64_v8a.apk
         split_config.xxhdpi.apk
         firstInstallTime 12:49 preserved, data 157,452 KB unchanged
```

The embedded module in the new base APK is byte-identical to
`embed-mapsan.apk` (sanitizer build; `ALLOY_LAB_MINIMAL=true`,
`PAIRIP_LAB_SKIP_INTEGRITY_STUBS=true`, `PAIRIP_LAB_VM_PATCH=false`,
`PAIRIP_LAB_MAPS_SANITIZER=true`). The real `StartupLauncher`/`VMRunner` are
kept; no seed/stub.

### 6.2 Launch / crash (device evidence)

```text
GppSeccomp: mapsan rules=0x183 dump=1
GppSeccomp: install mode=2 addfd=0 read_filter=1
GppSeccomp: helpers sup_tid=5268 wd_tid=5269
GppSeccomp: filter install failed errno=22
GppSeccomp: maps sanitizer installed stockPath=…/~~dUnLX…/split_config.arm64_v8a.apk
             module=/data/user/0/com.grindrapp.android.plus/cache/lspatch/
                    dev.fatter.gpp.morphe.payload/2138124493.apk
nativeloader: Load …/lib/arm64/libpairipcore.so … ok
F DEBUG: signal 11 (SIGSEGV), x2=x20=e2f2e617cdfb5051, x11=0x33cf3
F DEBUG: #00 pc 000000000008b124 …/libpairipcore.so
```

The sanitizer is invoked and the module loads, but **no maps/status are
served**: `seccomp(SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_NEW_LISTENER)`
returns `EINVAL` on this kernel. The unsanitized maps still take the tamper
branch, exactly as before the sanitizer.

### 6.3 Kernel evidence

| Device | Kernel | Seccomp |
|---|---|---|
| MI Note 2 | `4.4.302-perf+` | `CONFIG_SECCOMP_FILTER=y`, no user-notif; `NEW_LISTENER` → EINVAL |
| A2 Lite | `4.9.337-perf-gdcaf331bd84a` | same pre-5.0 limit; Vector daemon had no binder for the stock app in this boot (app reached the PairIP `LicenseActivity`, no sanitizer log) |
| gmsaas | `6.1.57` | user-notif + ADDFD; the green E2E above |

`SECCOMP_RET_USER_NOTIF` / `SECCOMP_FILTER_FLAG_NEW_LISTENER` were added in
Linux 5.0. The phones are 4.4/4.9; no seccomp filter of this kind can
install, regardless of the BPF program.

### 6.4 Missing step

A 4.9-safe in-process mechanism is required for the phones:

1. **GOT/PLT hook** on the libpairipcore imports (`openat`, `read`, `pread64`,
   `close`, `getdents64`, `readlinkat`, `lseek`) — patch the lib's
   `.got.plt` after it loads (poll `dl_iterate_phdr` from `onModuleLoaded`;
   the lib loads ~165 ms before the VM read) and reuse the existing
   `build_sanitized`/REALFD/status handlers. This is the mechanism named in
   the handoff.
2. **SIGSYS trap** (`SECCOMP_RET_TRAP` + a handler that emulates the syscall
   from the ucontext) — also 4.4-safe, but needs raw-syscall wrappers in the
   .so and an instruction-pointer allowlist so the handler's own syscalls do
   not re-trap.

Neither is implemented in this session. The seccomp SANITIZE mode is
unchanged and remains the validated Android 14/15+ (kernel ≥5.0) path.

### 6.5 Stock-path override note

The lab `gpp.stockSplitPath` property override was added for the clone's
libpairipcore map_files rewrite, but Android properties are capped at 92
bytes; the MI Note 2 stock split path is 110 bytes, so the property set
failed. It did not matter here (the filter never installed). A future
GOT-hook build should read the path from a cache file or pass it from Kotlin
instead.

---

## 7. Remaining gaps

- **Real-VM clone (Morphe B / LSPatch) on Android 15 is blocked by the
  kernel, not by the clone.** The clone was rebuilt with the sanitizer module
  and updated in place (data preserved), but the phone kernel 4.4.302 cannot
  install the seccomp user-notif filter (`EINVAL`); the VM still crashes at
  `+0x8b124`. A 4.9-safe GOT/PLT hook (or SIGSYS trap) is the missing
  mechanism. The clone's LSPatch origin/module mappings and the
  NEEDLES/MAPFILES rules are therefore untested on the clone.
- **A2 Lite Vector daemon not injecting in this boot** (`Not injecting
  'com.grindrapp.android': the daemon has no binder`); the app reached the
  PairIP `LicenseActivity` and no `GppSeccomp` line was produced. The kernel
  is 4.9.337, so the seccomp filter would fail the same way even after a
  reboot.
- **Maps table type / check slots not measured.** The perf probe
  (`tmp-grid-lab/pairip-197500/tools/realvm_obj_probe`) was not run; the
  type-`0x42` confirmation is the remaining direct check.
- **Status snapshot fields.** `Threads` is patched, but `VmRSS`, `SigCgt`,
  `voluntary_ctxt_switches`, etc. are from a different run. The VM accepted
  them in these runs; a stricter later check may not.
- **Read-hook overhead / semantics.** Every `read`/`pread64`/`lseek`/`close`
  is trapped; unmarked fds use `SECCOMP_USER_NOTIF_FLAG_CONTINUE` (kernel
  6.1). The kernel fd offset stays 0 while the supervisor tracks a synthetic
  offset; `lseek` is emulated. `fdinfo` `pos` is the one visible difference.
- **Pre-5.0 kernels** cannot use seccomp user-notif; the MI Note 2
  (4.4.302) and A2 Lite (4.9.337) still need a GOT-based mechanism for a
  product path. gmsaas 6.1 is the only tested kernel for the seccomp mode.
- The `gpp.mapsan.rules` / `gpp.mapsan.dump` properties are lab-only and not
  wired to the Manager UI.

---

## 8. Evidence paths

- Logs (all `tmp-grid-lab/pairip-197500/`):
  - `mapsan-3112-full-r183.txt` — full module, 3112, `dropped=2`, `init_ok`,
    license OK, no crash.
  - `mapsan-3112-r183.txt` — minimal module, 3112, first green run.
  - `mapsan-3080-full-default.txt` — full module, 3080, default rules,
    `dropped=0`, `init_ok`, license OK.
  - `mapsan-minote2-clone-r183.txt` — Android 15 clone, `filter install
    failed errno=22`, `+0x8b124`.
  - `mapsan-a2lite-r183.txt` — A2 Lite stock app, Vector daemon not injecting,
    license gate.
  - `mapsan-3112-r181.txt`, `mapsan-3112-r185.txt`, `mapsan-3112-r101.txt` —
    rule-iteration crashes.
  - `mapsan-3080-rules0.txt`, `mapsan-3080-realfd-passthru.txt`,
    `mapsan-3080-realfd-nogetdents.txt` — memfd/read-hook/getdents isolation.
  - `mapsan-control-3080-minimal-nosan.txt` — no-sanitizer isolation.
- Android 15 clone artifacts:
  - `backup-minote2-plus-mapsan-20261127/` — pre-test `.plus` APK set.
  - `clone-mapsan1/` — sanitizer clone APK set (base 127,780,082 B).
  - `lab-gplay/embed-mapsan.apk` on device — sanitizer embed module
    (SHA-256 `C19CBF21…8F8613`); `embed-vmpatch.apk` kept as the G build.
- Screenshots: `mapsan-3112-full-r183-home.png` (populated grid),
  `mapsan-3112-r183-after.png`, `mapsan-3080-full-default-home.png`.
- Maps dumps: `mapsan-3112-raw-first.txt`, `mapsan-3080-raw-first.txt`,
  `mapsan-3112-first.txt`.
- Code: `app/src/main/cpp/gpp_pairip_seccomp.c`,
  `app/src/main/jniLibs/arm64-v8a/libgpp_pairip_seccomp.so`,
  `scripts/build-gpp-seccomp.ps1`; host test
  `tmp-grid-lab/pairip-197500/seccomp-test/`.
- Run helper: `tmp-grid-lab/pairip-197500/mapsan-run.ps1`.
