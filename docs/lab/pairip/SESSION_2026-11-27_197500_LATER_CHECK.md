# Session - 197500 pre-5.0 later SIGSYS check (subagent J)

- **Date:** 2026-11-27
- **Goal:** trace the PairIP VM's later `SIGSYS` exit on the MI Note 2
  real-VM LSPatch clone, identify whether it is a VM seccomp branch, the
  fork child's `rt_sigaction(SIGILL)` query, or a maps/status field, and
  find a runtime program-buffer patch or native fix that lets the clone
  pass it.
- **Verdict:** the `SIGSYS` is **not** a later VM check. It is the
  in-process crash handler being killed by our own `RET_TRAP` filter while
  `SIGSYS` is blocked. The real event is still the PairIP tamper path:
  the fork child executes a deliberate illegal instruction in the vdso
  (`SIGILL`, `si_addr=0x7cc23547d8`) and the parent then crashes at
  `libpairipcore+0x8b124` (`0xe2f2e617cdfb5459`). The child installs its
  own 10-instruction seccomp filter that returns custom errnos for
  `read`/`openat` and **`rt_sigreturn`**, so the child cannot return from
  our `SIGSYS` handler; that is the immediate blocker. Several native
  fixes landed (child self-service with a prebuilt maps view, raw
  `getpid`/`getppid` child detection, SIGILL PC advance), but the clone
  still does not reach Home.
- **Scope:** lab-only. No commits, no `.text` patch, no on-disk asset
  patch. The clone APK is rebuilt with the Manager's lab activity; the
  `.plus` data and the stock app are preserved.

---

## 1. Correction: the `SIGSYS` is a crash-handler artifact

The previous session (`SESSION_2026-11-27_197500_SIGSYS_TRAP.md` §5.4)
reported "the child's last syscall is `rt_sigaction(SIGILL, NULL, ...)`,
then `+++ killed by SIGSYS +++`; all parent threads die with SIGSYS".
A full `strace -f` of the final trap build shows the actual order:

```text
13548 ... openat("/proc/self/map_files/797fb14000-797fba1000")   # libpairipcore
13548 ... SIGSEGV {si_code=SEGV_MAPERR, si_addr=0xe2f2e617cdfb5459}
13548 ... rt_sigprocmask(SIG_SETMASK, ~[ILL ABRT BUS FPE SEGV ...])   # crash handler
13548 ... rt_sigprocmask(SIG_SETMASK, ~[KILL STOP ...])               # SIGSYS now blocked
13548 ... rt_sigaction(SIGSEGV, NULL, ...)
13548 ... openat("/proc/13548/comm", O_RDONLY|O_NOFOLLOW|O_CLOEXEC)
13548 ... SIGSYS {si_code=SYS_SECCOMP, si_call_addr=0x7cc23b6a48, si_syscall=__NR_openat}
13548 ... +++ killed by SIGSYS +++   (all threads)
```

- The `SIGSEGV` is the known `+0x8b124` tamper crash
  (`0xe2f2e617cdfb5459`).
- The crash handler blocks all signals except the synchronous fault set,
  including `SIGSYS`, then opens `/proc/<pid>/comm`.
- That `openat` is trapped by our filter. The handler runs, but the
  `SIGSYS` is blocked in the crash-handler thread, so the trap signal is
  fatal and the whole process dies with signal 31.
- The `+0x8b124` crash is therefore **not gone**; its `F/libc: Fatal
  signal 11` line is often suppressed because the crash handler dies
  before logd receives it. The earlier doc's "no `+0x8b124`" was a
  logging artifact of the secondary `SIGSYS`.

Evidence:
`C:\Users\fabio\AppData\Local\Temp\opencode\latercheck-strace-full-1.txt`
(17:26 run), `latercheck-strace-full-3.txt` (18:05 run). Both show
`SIGSEGV 0xe2f2e617cdfb5459` followed by the crash-handler
`openat("/proc/<pid>/comm")` and the fatal `SIGSYS`.

The phone stock app is **not** a green control either: on the MI Note 2
it fails its license check and crashes at the same `+0x8b124` address
(`latercheck-strace-stock-full-1.txt`). The gmsaas Android 14 stock +
Vector path remains the only green reference.

---

## 2. The fork child check (device ground truth)

`strace -f` of the clone (sigill5 build, prebuilt maps view) shows the
fork child's exact sequence:

```text
22674 prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) = 0
22674 prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, {len=10, filter=0x...}) = 0
22674 openat("/proc/self/maps", O_RDONLY) = -1 ENETDOWN
22674 --- SIGSYS {si_code=SYS_SECCOMP, si_syscall=__NR_openat} ---
22674 getpid() = 22674
22674 getppid() = 22645
22674 process_vm_readv(22674, "/proc/self/maps", ...) = 511   # child self-service
22674 fcntl(94, F_DUPFD_CLOEXEC, 900) = 900
22674 rt_sigreturn(...) = -1 (errno 2096)                     # VM filter blocks it
22674 --- SIGILL {si_code=ILL_ILLOPC, si_addr=0x7cc23547d8} ---
22674 --- SIGILL {si_code=ILL_ILLOPC, si_addr=0x7cc23547d8} ---
22674 +++ killed by SIGILL +++
```

- The child installs a **10-instruction seccomp filter of its own**
  (`prctl(PR_SET_SECCOMP)`), after our inherited trap filter.
- That filter returns custom errnos for `read`/`openat` (e.g. `698`,
  `1715`, `ENETDOWN`) and, critically, for **`rt_sigreturn`**
  (`errno 2096`). Our `SIGSYS` handler serves the child's `openat` and
  returns fd 900, but the child cannot execute `rt_sigreturn`; the
  handler's context is never restored and the child faults on the vdso
  trampoline at `0x7cc23547d8` (two `SIGILL`, then death).
- `0x7cc23547d8` is `[vdso]+0x7d8`; `0x7cc244d254` (the SIGILL handler
  reported by the crash path) is `linker64+0xb1254`, i.e. the default
  crash handler, not a PairIP handler.
- The child's `SIGILL` is the consequence of the blocked `rt_sigreturn`,
  not a separate "SIGILL disposition" check. The `SigCgt` difference
  (`stock ...84fc` vs clone `...84f8`, SIGILL bit 2) is real, but the
  child inherits our SIGILL handler after the module installs it
  (`GppSeccomp: sigill handler installed`), and a standalone probe
  (`latercheck-sigill-probe.c`) proves the `ucontext_t` PC advance works
  on this kernel (`SURVIVED hit=1`).

---

## 3. Native changes made (lab-only, `app/src/main/cpp/gpp_pairip_seccomp.c`)

The following changes are in the working tree (no commits). The best
partial build is `clone-sigill6`; the later `prctl` experiments were
reverted.

1. **SIGILL handler** (`gpp_sigill_noop`): installs a `SA_SIGINFO`
   handler for the clone (`rewrite_map_files == true`) and advances the
   PC by 4 on `SIGILL`, matching the PairIP handler's skip of the vdso
   illegal instruction.
2. **Raw `getpid`/`getppid` in the trap path**: the VM's raw
   `clone(SIGCHLD)` bypasses bionic's atfork, so libc's cached `getpid()`
   still returns the parent pid. `read_target_str`, `read_open_how` and
   `parse_self_prefix` now use `syscall(__NR_getpid)`.
3. **Child detection by `getppid`**: the VM's child filter fakes
   `getpid`; the child is detected with
   `getpid() != g_install_pid || getppid() == g_install_pid`.
4. **Prebuilt maps view**: `trap_preopen_child_fds` builds the sanitized
   view before the filter/fork (`trap prebuilt maps view len=...`), so
   the child does not need `read()` on the pre-opened fd (blocked by the
   VM filter). `child_build_maps_view` reuses the inherited buffer.
5. **`rt_sigaction` trap**: `__NR_rt_sigaction` is trapped and the
   `SIGILL` query is served with a fake kernel `sigaction`
   (`trap_sigill_query`). This is a safety net for the child's
   `rt_sigaction(SIGILL, NULL, ...)` query.
6. **Reverted:** a `__NR_prctl` trap that skipped the child's
   `PR_SET_SECCOMP` install. It is the right idea, but trapping **all**
   `prctl` calls broke the parent's `PR_SET_VMA`/scudo path
   (`prctl(PR_SET_VMA, ...) = 1398164801`, app died before the maps
   check). A future filter must trap `prctl` only when
   `args[0] == PR_SET_SECCOMP` (a dedicated BPF branch), not every
   `prctl`.

The device build flow (same as the prior session):

```powershell
pwsh -NoProfile -File scripts/build-gpp-seccomp.ps1
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleEmbedDebug `
  "-Pgpp.pairipLabMapsSanitizer=true" "-Pgpp.alloyLabMinimal=true" `
  "-Pgpp.pairipLabSkipIntegrityStubs=true"
# push the embed APK, run LabCloneActivity with --es label <name>
# pull LSPatchOutput, then sigsys-run.ps1 -ApkDir <dir>
```

The installed clone is the best partial build (`clone-sigill6`):
`GppSeccomp: sigill handler installed`, `trap prebuilt maps view
len=230476`, `dropped=2`, `backend=trap`, 4 maps + status served. The
`.plus` data is preserved; the stock app and Manager are untouched.

---

## 4. E2E result

- **Clone passes?** No. It still exits with signal 31 (SIGSYS) after the
  child check. The child now takes the self-service path and gets fd 900,
  but dies at the vdso `SIGILL` because the VM's own filter blocks
  `rt_sigreturn`. The parent then takes the `+0x8b124` tamper crash.
- **No `+0x8b124`?** No. The crash is still present; the `SIGSYS` is the
  crash handler's secondary death.
- **`libsqliteJni`/`JNI_OnLoad`/Home on the clone?** No. The
  `libsqliteJni`/`LicenseClient` lines in logcat belong to the stock app
  process (`com.grindrapp.android`), not the clone (`pid` differs).
- **What improved:** the child self-service is now correct (raw
  `getpid`/`getppid`, prebuilt view, fd 900), the fork-child ANR is
  gone, and the `SIGSYS` is fully explained. The clone no longer hangs in
  `wait4`.

Best partial log:
`tmp-grid-lab/sigsys-latercheck-sigill6-20261127-181843.txt`
and the restored run
`tmp-grid-lab/sigsys-latercheck-restore-sigill6-20261127-183805.txt`.

---

## 5. Remaining gaps / next steps (ordered)

1. **Skip the child's 10-insn filter without disturbing the parent.**
   Add a BPF branch that traps `__NR_prctl` only when
   `args[0] == PR_SET_SECCOMP` (22); allow all other `prctl` options.
   The child handler then returns 0 for `PR_SET_SECCOMP` and the filter
   is never installed; `rt_sigreturn`, `read`, `openat` work normally.
   The parent's `prctl` calls are untouched (this was the regression in
   the `sigill7`..`sigill9` builds).
2. **Re-test the child check** with the prebuilt view and no VM filter.
   Expected: the child opens maps (fd 900), reads the view, exits 0; the
   parent's `wait4` sees exit 0. If the parent then still takes
   `+0x8b124`, the remaining input is the 161,981 APK/maps check, not
   the child.
3. **If the child passes but the parent still crashes:** the 161,981
   check is the APK/maps hash (see `JVM_MODEL.md`/`VM_BRANCH.md`). The
   program bytes at 161,981 are identical stock/clone; the branch is
   data-driven. A runtime program-buffer patch needs the decoded
   instruction at 161,981 (the decoder at `libpairipcore+0x49828` is
   obfuscated; the harness's forced-pc run does not decode it cleanly).
4. **Status fields** (`Seccomp`, `Seccomp_filters`, `NoNewPrivs`) are not
   the trigger: serving the real clone status (`rules=0x103`) gave the
   same SIGSYS. The stock snapshot's `Seccomp: 0` is still anachronistic
   on this 4.4 kernel (real stock is `Seccomp: 2`, no
   `Seccomp_filters`/`NoNewPrivs` lines); fixing it is harmless but did
   not change the result.
5. **Maps rewrite variants** (`0xD83` = LIBPATH + STOCKFD) did not help;
   the clone still crashed. The fork child's `map_files` read and the
   parent's APK fd are not the immediate blocker; the child filter is.
6. **A2 Lite** was not re-run: the kernel constraint is the same
   (4.9.337, `NEW_LISTENER` EINVAL, `RET_TRAP` works), and the clone
   there predates the current Manager keystore. The fix is kernel-agnostic.

---

## 6. Evidence paths

- Code: `app/src/main/cpp/gpp_pairip_seccomp.c` (SIGILL handler, raw
  getpid/getppid, prebuilt view, `rt_sigaction` trap; `prctl` experiment
  reverted), `app/src/main/jniLibs/arm64-v8a/libgpp_pairip_seccomp.so`.
- Clone builds: `tmp-grid-lab/pairip-197500/clone-sigill6/` (best
  partial, installed), `clone-sigill1..9/` (experiments; `sigill7..9`
  include the reverted all-`prctl` trap).
- Logs: `tmp-grid-lab/sigsys-latercheck-sigill6-20261127-181843.txt`,
  `sigsys-latercheck-restore-sigill6-20261127-183805.txt`,
  `sigsys-latercheck-sigill5-20261127-181256.txt` (prebuilt view),
  `sigsys-latercheck-nostatus-20261127-172825.txt` (rules `0x103`),
  `sigsys-latercheck-d83-20261127-173022.txt` (rules `0xD83`).
- Strace: `C:\Users\fabio\AppData\Local\Temp\opencode\latercheck-strace-full-1.txt`
  (SIGSYS is the crash handler), `latercheck-strace-full-5.txt` (child
  fd 900 + `rt_sigreturn` errno 2096 + vdso SIGILL),
  `latercheck-strace-full-3.txt` (SIGILL handler PC advance, two SIGILL),
  `latercheck-strace-stock-full-1.txt` (phone stock also crashes at
  `+0x8b124` after the license failure).
- Probe: `tmp-grid-lab/pairip-197500/latercheck-sigill-probe.c`
  (standalone `ucontext_t` PC advance: `SURVIVED hit=1`).
- SigCgt comparison: stock `0000006e400084fc` vs clone
  `0000006e400084f8` (SIGILL bit 2) before the module's SIGILL install;
  after the install the child inherits the module handler
  (`GppSeccomp: sigill handler installed`).
- Device state after the test: `.plus` data preserved, stock
  `com.grindrapp.android` and Manager `dev.fatter.gpp.morphe` installed;
  the clone is the `clone-sigill6` build with the 110-byte
  `gpp-stock-split.txt`.
