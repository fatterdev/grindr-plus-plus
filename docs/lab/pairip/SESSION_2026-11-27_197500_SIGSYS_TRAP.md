# Session — 197500 pre-5.0 SIGSYS trap backend (subagent I)

- **Date:** 2026-11-27
- **Goal:** run the PairIP `/proc` maps sanitizer on the pre-5.0 phone kernels
  (MI Note 2 `4.4.302`, A2 Lite `4.9.337`), where
  `SECCOMP_FILTER_FLAG_NEW_LISTENER` fails with `EINVAL`, by adding a
  `SECCOMP_RET_TRAP` + `SIGSYS` backend that reuses the existing SANITIZE
  logic. Also fix the `gpp.stockSplitPath` 92-byte property cap.
- **Verdict:** the `SECCOMP_RET_TRAP` + `SIGSYS` backend runs on both pre-5.0
  kernels and, on the MI Note 2 real-VM clone, the sanitizer serves
  maps/status through the real proc fd (no `+0x8b124`, no `strlen(NULL)`, no
  fork-child ANR). The clone still does **not** reach Home: the PairIP VM's
  later check kills it with **SIGSYS** after the fork child runs. The trap
  mechanism is not the blocker; the clone's maps/APK check semantics are
  (best partial result in §5.4).
- **Scope:** lab-only. No commits, no `.text` patch, no on-disk asset patch.

---

## 1. Kernel constraints

| Device | Kernel | `NEW_LISTENER` | `SECCOMP_RET_TRAP` |
|---|---|---|---|
| MI Note 2 `158892a4` | `4.4.302-perf+` | `EINVAL` (22) | works |
| A2 Lite `17a3c47f0305` | `4.9.337-perf-gdcaf331bd84a` | `EINVAL` (22) | works |
| gmsaas Android 14 | `6.1` | works (user-notif) | n/a (kept on user-notif) |

`SECCOMP_RET_USER_NOTIF` / `SECCOMP_FILTER_FLAG_NEW_LISTENER` are Linux 5.0+.
`SECCOMP_RET_TRAP` exists since 3.5, so it is the only in-process seccomp
mechanism available on these kernels.

### 1.1 Arm64 probe (both phones)

`tmp-grid-lab/pairip-197500/sigsys-test/trap_probe.c` (static aarch64, NDK)
installed a `RET_TRAP` filter on `getpid` + `openat`, delegated through a
futex to an unfiltered helper thread, and printed the `siginfo`/`ucontext`:

```text
kernel=4.4.302-perf+ aarch64
NEW_LISTENER fd=-1 errno=22 (unsupported)
TRAP filter rc=0
trapped getpid returned 4242 (expect 4242)
trapped openat returned 3 (expect >=0)
SIGSYS sig=31 code=1 errno=0 call_addr=0x247064 si_syscall=172
       si_arch=0xc00000b7 pc=0x247064
       insn_at_pc=0xb140041f insn_at_pc-4=0xd4000001 advance=0
PROBE_OK
```

Same result on `4.9.337`. **The ucontext PC is already past the `svc`**
(`insn_at_pc-4 == 0xd4000001`), so the handler does not advance it. The
handler keeps a one-time `process_vm_readv` check for kernels that report the
`svc` address itself.

A first probe attempt also caught a real bug: a BPF jump offset that
overshot the program made `seccomp(SET_MODE_FILTER, 0, ...)` return `EINVAL`
even on 4.4. The filter builder now computes the offsets from the list sizes.

---

## 2. Trap backend design (`app/src/main/cpp/gpp_pairip_seccomp.c`)

Backend selection is by capability, not by version string: the existing
`probe_addfd()` throwaway thread tries `SECCOMP_FILTER_FLAG_NEW_LISTENER`.

- listener works → the ≥5.0 user-notif supervisor is unchanged
  (`mapsan ... backend=usernotif`);
- listener `EINVAL` → `mapsan ... backend=trap`.

Trap path:

1. **Pre-open the child resources** (`trap_preopen_child_fds`): a real
   `/proc/self/maps` fd, a real `/proc/self/status` fd, and the stock
   base/split/xxhdpi/libpairipcore fds. All are opened before the filter and
   stay at low fd numbers.
2. **Create the unfiltered helper** (`gpp_trap_helper`) and the watchdog
   before installing the filter. The filter is per-thread and inherited by
   threads created later; the helper must exist first.
3. **Install the `SIGSYS` handler** (`SA_SIGINFO`) and unblock `SIGSYS` on
   the installing thread.
4. **Install the `RET_TRAP` filter** with `flags=0` (no `NEW_LISTENER`):
   - `openat`, `openat2`, `open` (when defined), `readlinkat` — always;
   - `read`, `pread64`, `lseek`, `close` — only when `args[0] >= 900`
     (`GPP_TRAP_FD_MIN`), so ordinary app fds never trap;
   - `getdents64` — only when a directory rule is enabled (default off).
5. **Handler**: copies `nr`/`x0..x5` into one request slot, wakes the helper
   on a futex, waits for the response, writes `x0`, returns. It performs no
   syscall that is trapped (futex only; one `process_vm_readv` for the PC
   check), so it cannot recurse.
6. **Helper**: runs the real syscall (unfiltered) or the existing SANITIZE
   handlers with a synthetic `seccomp_notif`. Maps/status opens use the
   REALFD fallback, then `trap_rehome_fd` dups the real proc fd to `>= 900`
   so the VM's `read`/`close`/`lseek`/`pread64` hit the trap and are served
   from the snapshot. The helper is the only writer of the sanitizer state.
7. **Fail-open**: any request the sanitizer does not claim is executed as the
   real syscall in the helper. If the helper thread is gone (watchdog
   `tgkill(...,0) == ESRCH`), waiting trappers return `-ENOSYS` and advance
   past the `svc` instead of hanging. A second helper is not used because the
   sanitizer state is global; the watchdog is the safety net.

### 2.1 Forked VM check child

The PairIP VM forks a child that opens `/proc/self/maps` and exits; the
parent `wait4`s it (confirmed with `strace` on the clone):

```text
6268  clone(child_stack=NULL, flags=SIGCHLD) = 6298
6268  wait4(6298, ...
6298  openat(AT_FDCWD, "/proc/self/maps", O_RDONLY) = -1 ENETDOWN
6298  --- SIGSYS {si_code=SYS_SECCOMP, si_syscall=__NR_openat} ---
6298  futex(..., FUTEX_WAKE, 1) = 0
6298  futex(..., FUTEX_WAIT, 1, ...) <unfinished ...>
```

The child inherits the per-thread filter but only the calling thread, so the
helper is absent and the child hung (the parent then ANR'd in `do_wait`).
The handler now detects `getpid() != g_install_pid` and serves the child
itself from the pre-opened fds:

- `openat(/proc/self/maps)` → build the sanitized view from the pre-opened
  real maps fd (low-fd `read`/`lseek` are not trapped; `sanitize_maps` is
  pure), dup the real proc fd to `>= 900`, return it; reads are served from
  the view with `process_vm_writev`.
- `openat(/proc/self/status)` → stock snapshot with the child's pid and
  `Threads: 1`, served through the pre-opened real status fd.
- `openat(.apk / libpairipcore.so)` → dup the pre-opened **stock** base /
  split / xxhdpi / lib fd, so the child's APK check reads the stock bytes.
- `readlinkat(/proc/self/map_files/<range>)` → `-ENOENT` for ranges absent
  from the sanitized view; otherwise the view pathname rewritten to the
  stock base/split/lib path.
- `readlinkat(/proc/self/fd/<n>)` → `/proc/<child_pid>/maps|status` for the
  marked fds, or the recorded stock path for the APK dups.

The child path never calls `open`/`close`/`process_vm_*`; it only uses
low-fd `read`/`lseek`/`fcntl`/`dup`, `memcpy` and the pure sanitizer.

---

## 3. Stock split path fix (92-byte property cap)

Android properties are capped at `PROP_VALUE_MAX` = 92 bytes; the MI Note 2
stock split path is 110 bytes:

```text
/data/app/~~k3dfH_71p3eSqLQiSVCkLQ==/com.grindrapp.android-mI6JWLDU8_xInj30z_7DOw==/split_config.arm64_v8a.apk
```

The C property override was removed. The module now resolves the path and
passes it as a normal JNI string (`installMapsSanitizer(stockPath, ...)`,
512-byte C buffer):

1. `/data/user/0/<pkg>/cache/gpp-stock-split.txt` (written by the lab
   installer; works on the clone where Android 11 package visibility hides
   the stock package from PackageManager);
2. `PackageManager.getApplicationInfo("com.grindrapp.android")`
   `splitSourceDirs` (works on the stock host, and on the clone if visible);
3. the compiled-in gmsaas fallback.

The device log confirms the 110-byte path arrived:
`stockPathLen=110`.

---

## 4. Build / install

```powershell
pwsh -NoProfile -File scripts/build-gpp-seccomp.ps1
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleEmbedDebug `
  "-Pgpp.pairipLabMapsSanitizer=true" "-Pgpp.alloyLabMinimal=true" `
  "-Pgpp.pairipLabSkipIntegrityStubs=true"
```

| Artifact | Size | SHA-256 |
|---|---:|---|
| `libgpp_pairip_seccomp.so` (final: trap + child mode + host-lib preopen + rule-gated path rewrites) | 57,120 B | `45B64BFF6A15EA30704374CBD60079EAD2A523D3BAF22255101B9C0591B16E6E` |
| embed APK `gpp_v5.0.0-dev-7e6d199-embed-debug.apk` (final) | 12,639,065 B | `53F3211A05CA7E3DF86AB976D502D9180CA64374E11AFEFDF6B497B30B078BB1` |

The clone is rebuilt with `LabCloneActivity` from the stock
`gplay-197500.zip` bundle and installed in place with
`adb install-multiple -r -d` (Manager keystore, data preserved). The stock
split path is written to the clone cache with root; the module reads it at
`onModuleLoaded`.

Host test (`tmp-grid-lab/pairip-197500/seccomp-test/`): `PASS failures=0`
after the changes (the sanitizer logic is unchanged).

---

## 5. Device run (MI Note 2, kernel 4.4.302)

### 5.1 Trap backend install

The clone (`com.grindrapp.android.plus`, LSPatch real-VM embed) logs:

```text
GppSeccomp: mapsan rules=0x183 dump=1 backend=trap
GppSeccomp: stockPathLen=110 moduleLen=96
GppSeccomp: trap preopen pid=... maps=94 status=95 split=96 base=97 xxhdpi=98 lib=-1
GppSeccomp: trap helpers tid=... wd_tid=...
GppSeccomp: trap filter installed fd_threshold=900 getdents=0
GppSeccomp: maps sanitizer installed stockPath=.../split_config.arm64_v8a.apk (110B)
             module=.../cache/lspatch/dev.fatter.gpp.morphe.payload/...apk
```

`backend=trap` proves the `NEW_LISTENER` probe returned `EINVAL` and the
`RET_TRAP` filter installed. `stockPathLen=110` proves the cache-file path
fix (the old `gpp.stockSplitPath` property would have been truncated at 92).
`lib=-1` is expected: the stock app maps `libpairipcore.so` from the split
APK, not from an extracted lib dir.

### 5.2 Sanitizer served

```text
GppSeccomp: maps open path=/proc/self/maps flags=0 size=241777 dropped=2 merged=0 addfd=0
GppSeccomp: maps fallback fd=101 size=241777 realfd=1
GppSeccomp: status fallback fd=101 size=1162 threads=17
... (four maps + status opens)
```

- The sanitizer served maps/status through the real proc fd + read hook
  (`realfd=1`), rehomed to fd >= 900.
- **No `Fatal signal 11`, no `libpairipcore+0x8b124`, no `strlen(NULL)`,
  no `/proc/self/status` loop.**
- With `gpp.mapsan.rules=0x193` (adds NEEDLES) the same logs show
  `dropped=18` (the LSPatch origin/module/libgpp mappings); with 0x183
  `dropped=2` (the LSPlant `/memfd: (deleted)` pair).
- `gpp.mapsan.dump=1` wrote `gpp-mapsan-{first,last}.txt` and the raw
  counterpart to the clone cache; the 0x193 dump has no `lspatch`/`libgpp`
  lines, the 0x183 dump keeps them and (with `GPP_RULE_LIBPATH`) rewrites the
  three `libpairipcore.so` lines to the stock split path.

### 5.3 Forked VM check child

The VM forks a child that opens `/proc/self/maps`; the first trap build hung
it (no helper in the child) and the parent ANR'd in `do_wait`:

```text
clone(child_stack=NULL, flags=SIGCHLD) = 6298
6298  openat(AT_FDCWD, "/proc/self/maps", O_RDONLY) = -1 ENETDOWN
6298  --- SIGSYS {si_code=SYS_SECCOMP, si_syscall=__NR_openat} ---
6298  futex(..., FUTEX_WAKE, 1) = 0
6298  futex(..., FUTEX_WAIT, 1, ...) <unfinished ...>
```

The child self-service path fixed the hang: the child builds the sanitized
view from the pre-opened real maps fd, serves the stock base/split/lib fds
for APK opens, and returns the rewritten map_files paths. The ANR is gone.

### 5.4 Clone result / blocker

- The `+0x8b124` tamper SIGSEGV is gone on the clone, and the fork-child
  ANR is gone.
- The clone still does **not** reach Home. After the sanitizer serves the
  maps/status and the VM's fork child runs, the process dies with **signal
  31 (SIGSYS)** in every tested combination:

```text
Zygote: Process 10624 exited due to signal 31 (Unknown signal 31)
```

  `strace` on the clone shows the fork child's last traced syscall is
  `rt_sigaction(SIGILL, NULL, ...)` and then `+++ killed by SIGSYS +++`;
  the parent's threads are all killed by SIGSYS at the same instant.
  The clone runs two seccomp filters (`Seccomp: 2` in `/proc/<pid>/status`):
  the trap filter and the VM's own. The VM's later anti-tamper path is the
  killer, not the trap handler (the trap handler is not in the stack).
- Combinations tested:

| Rules / build | Maps served | Result |
|---|---|---|
| `0x183` (default) | `dropped=2`/`3`, 4 maps + status | SIGSYS after the child check |
| `0x193` (NEEDLES) | `dropped=18`, LSPatch origin/module gone | SIGSYS |
| `0x183` + parent stock-fd map_files (`GPP_RULE_STOCKFD`) | `dropped=2` | SIGSYS |
| `0x193` + maps lib-path rewrite (`GPP_RULE_LIBPATH`) | lib lines rewritten to the stock split | SIGSYS |
| final default + host-lib preopen + real map_files paths | `dropped=3`, `host lib preopen fd=101` | SIGSYS |

- The SIGSYS path is the VM's own check/anti-tamper, triggered by the
  clone's maps/APK view (the child queries the SIGILL handler and then the
  VM's filter/handler kills it). The final default also pre-opened the
  clone's real `libpairipcore.so` (`host lib preopen fd=101`) and left the
  map_files targets real; it still died with SIGSYS. The maps sanitizer can
  serve the view, but it cannot make the clone's VM accept it: the VM
  expects the clone's own LSPatch mappings/APK and detects either the
  dropped mappings (NEEDLES), the rewritten lib path, or the stock-fd
  substitution. This is the same class of blocker G identified: the check
  reads the clone's APK mapping via maps + map_files; the fix needs the
  clone's APK mapping to resolve to the stock install at the VM level (or a
  deeper VM patch), not another sanitizer rule.
- **Best partial result:** the trap backend runs on kernel 4.4.302, the
  sanitizer serves maps/status through the real proc fd, the fork child is
  served without the helper, and the `+0x8b124` crash and the ANR are gone.
  The clone still exits with SIGSYS in the VM's later check; it does not
  reach `libsqliteJni`/`JNI_OnLoad`/Home on the phones.

### 5.5 A2 Lite (4.9.337)

The static `trap_probe` ran on the A2 Lite with the same result as the MI
Note 2: `NEW_LISTENER EINVAL`, `RET_TRAP` installs, PC after the `svc`,
futex-delegated `getpid`/`openat` work. The clone E2E was not run on the A2
Lite: the installed `.plus` clone predates this Manager keystore and the
Vector daemon had no binder in the last boot (H's doc). The kernel
constraint is identical to the MI Note 2, so the trap backend is not the
blocker there.

---

## 6. Remaining gaps

- The clone's VM check is the remaining blocker. The sanitizer's default
  `0x183` serves the clone's own maps shape (LSPatch origin kept, real lib
  path kept, host lib pre-opened for the child); the fork child and the
  parent then hit the VM's SIGSYS tamper path. The optional rules do not fix
  it:
  - `GPP_RULE_NEEDLES` (`0x10`, rules `0x193`) drops the clone's LSPatch
    origin/module mappings — the VM detects the missing mappings, SIGSYS;
  - `GPP_RULE_LIBPATH` (`0x400`, rules `0x583`) rewrites the clone's app
    APK/lib/oat paths in the maps text to the stock install — SIGSYS;
  - `GPP_RULE_STOCKFD` (`0x800`, rules `0x983`) serves the clone's APK/
    map_files opens from the stock fds — SIGSYS.
  The final default (host lib pre-open, real map_files targets, no
  NEEDLES) also died with SIGSYS, so the content/path variations are not
  the trigger; the VM's own later seccomp/SIGSYS check is. A product fix
  needs the clone's APK mapping to resolve to the stock install at the VM
  level (or a deeper VM patch), not another sanitizer rule.
- The default trap backend keeps the stock host unchanged: the trap path is
  selected only when `NEW_LISTENER` fails, and `g_rewrite_map_files` is
  false for the stock package, so the clone-only rewrites are skipped.
- `getdents64` is not trapped with the default rules; the child path does not
  implement map_files/task dirent filtering. It is only needed if the VM
  lists those directories (H's stock E2E showed it does not need to).
- The child's status uses the stock snapshot with `Threads: 1` and the
  child's pid; other fields are from the stock run.
- The child's `openat` of a non-APK/non-proc path fails with `-ENOENT`
  (no helper in the child). The VM's observed check only needs maps/status/
  APK; a new path would show up in the strace and can be added.
- A second forked child type (`clone` with `CLONE_VFORK` + `exec`) is not
  handled: the exec'd program inherits the filter and would trap without a
  helper. The observed VM fork is `SIGCHLD` without exec.
- The helper is single-threaded; a blocking `openat`/`read` on a trapped fd
  stalls other trappers (the target thread is blocked anyway). Ordinary app
  reads/closes are below the fd threshold and never trap.
- The stock split path is resolved from the lab cache file; a product path
  should have the Manager write it (or add a `<queries>` entry and use
  PackageManager).

---

## 7. Evidence paths

- Code: `app/src/main/cpp/gpp_pairip_seccomp.c`,
  `app/src/main/jniLibs/arm64-v8a/libgpp_pairip_seccomp.so`,
  `app/src/module/java/dev/fatter/gpp/GppXposedModule.kt` (path resolution).
- Probe: `tmp-grid-lab/pairip-197500/sigsys-test/trap_probe.c`.
- Host test: `tmp-grid-lab/pairip-197500/seccomp-test/`.
- Run helper: `tmp-grid-lab/pairip-197500/sigsys-run.ps1`.
- Clone APK sets: `clone-sigsys6/` (final default device build),
  `clone-sigsys2/` (first child-mode build), `clone-sigsys4/` (parent
  stock-fd redirect test), `clone-sigsys3/` (NEEDLES + lib rewrite test).
- Backup of the pre-test clone:
  `tmp-grid-lab/pairip-197500/backup-minote2-plus-sigsys-20261127/`.
- Logs (all `tmp-grid-lab/`): `sigsys-minote2-sigsys6-default-20261127-171856.txt`
  (final default, host lib preopen, SIGSYS),
  `sigsys-minote2-best-20261127-170723.txt` (default, SIGSYS),
  `sigsys-minote2-r183-final-20261127-170506.txt` (stock-fd redirect,
  SIGSYS), `sigsys-minote2-r193-20261127-165518.txt` (NEEDLES, SIGSYS),
  `sigsys-minote2-child2-20261127-164521.txt` (child mode, first maps
  served), `sigsys-minote2-r183-20261127-163130.txt` (pre-child-mode ANR).
- Maps dumps: `maps-dump-sigsys2/`, `maps-dump-sigsys3/`,
  `maps-dump-sigsys4/` (sanitized + raw first view).
- ANR trace: `C:\Users\fabio\AppData\Local\Temp\opencode\sigsys-anr-minote2.txt`.
- Strace: `C:\Users\fabio\AppData\Local\Temp\opencode\sigsys-strace.txt`
  (fork child), `sigsys-strace-stock.txt` (stock), and the signal trace on
  the device `/data/local/tmp/sigsys-strace-signal.txt`.
- Device state after the test: `.plus` data 158,492 KB preserved, stock
  `com.grindrapp.android` and Manager `dev.fatter.gpp.morphe` installed;
  clone cache has the 110-byte `gpp-stock-split.txt`.
