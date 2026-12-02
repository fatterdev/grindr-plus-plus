# Session - 197500 prctl(PR_SET_SECCOMP) branch (subagent K)

- **Date:** 2026-11-27
- **Goal:** add a BPF branch that traps `prctl` only when
  `args[0] == PR_SET_SECCOMP`, skip the PairIP fork child's own 10-insn
  filter install, and test whether the child exits 0 and the parent no
  longer takes `libpairipcore+0x8b124`.
- **Verdict:** the branch works and the child now **exits 0** (parent
  `wait4` sees `WIFEXITED && WEXITSTATUS == 0`), but the parent **still
  crashes** at `+0x8b124` (`si_addr=0xe2f2e617cdfb5459`). The fork-child
  check is no longer the blocker; the remaining input is the check that
  runs **after** the VM enumerates `/proc/self/map_files/` and reads
  `/dev/urandom` (the APK/asset path, i.e. the 161,981 VM branch).
- **Scope:** lab-only. No commits, no `.text` patch, no on-disk asset
  patch. The installed clone is `clone-prctlsec3`; `.plus` data, stock
  Grindr and the Manager are preserved.

---

## 1. Native change (`app/src/main/cpp/gpp_pairip_seccomp.c`)

### 1.1 BPF branch

`install_trap_filter()` now emits a second gate after the fd gate. The
layout (aarch64 has no `__NR_open`, so `na=4`, `nf=4`, `td=0`, `tp=1`,
22 instructions):

```text
 0  LD arch
 1  JEQ AUDIT_ARCH_AARCH64 -> 3
 2  RET KILL_PROCESS
 3  LD nr
 4  JEQ __NR_openat          -> 17   (FD_RET_TRAP)
 5  JEQ __NR_openat2         -> 17
 6  JEQ __NR_readlinkat      -> 17
 7  JEQ __NR_rt_sigaction    -> 17
 8  JEQ __NR_read            -> 14   (FD_LD_ARG0)
 9  JEQ __NR_pread64         -> 14
10  JEQ __NR_lseek           -> 14
11  JEQ __NR_close           -> 14
12  JEQ __NR_prctl           -> 18   (PRCTL_LD_ARG0)
13  RET ALLOW
14  LD args[0]                  ; fd gate
15  JGE 900 -> 17
16  RET ALLOW
17  RET TRAP
18  LD args[0]                  ; prctl gate
19  JEQ 22 (PR_SET_SECCOMP) -> 21
20  RET ALLOW                  ; PR_SET_VMA, PR_SET_NAME, ...
21  RET TRAP
```

- Offsets are computed from explicit indices (`idx_fd_ld`,
  `idx_fd_trap`, `idx_prctl_ld`, `idx_end`) and the builder asserts
  `k == idx_end`, so a layout drift fails the install instead of
  killing the process on the first syscall.
- The fd-gated jumps land on `FD_LD_ARG0` (the `JGE 900` gate), not on
  `RET_TRAP`; the first draft had this wrong and the local BPF model
  (`tmp-grid-lab/pairip-197500/prctlsec-bpf-check.py`) caught it before
  the device run. The model verifies every branch for `na=4/5`,
  `td=0/1`, `tp=0/1`.
- New lab knob `gpp.mapsan.prctlseccomp` (default `1`; `0` restores the
  old filter without the prctl branch). The install log now carries
  `prctlseccomp=%d`.

### 1.2 Trap handler

- `gpp_trap_handle()` (parent/helper) and `child_dispatch()` (fork
  child) answer `prctl(PR_SET_SECCOMP, ...)` with `0` and log
  `GppSeccomp: prctl SECCOMP skipped pid=... mode=...`; the real syscall
  is never performed. `PR_GET_SECCOMP` is not trapped: the inherited
  trap filter already answers mode 2, the same value a successful child
  filter would report.
- The child's `sock_fprog` is dumped for evidence (10 instructions).
- **Fork-child `getpid` bug fixed:** every `process_vm_writev` in the
  sanitizer handlers used bionic's cached `getpid()`, which still returns
  the **parent** pid in the VM's raw-`clone` child. The child's
  `read(fd 900)` therefore wrote to the parent (`EPERM`) and the check
  failed. All five call sites now use `syscall(__NR_getpid)`, and the
  status snapshot pid patch uses the raw call too.
- **Clean-path short-circuit:** the child's own filter returns
  `SECCOMP_RET_ERRNO` for `openat`/`read`/`close`/`rt_sigreturn`. Our
  `SECCOMP_RET_TRAP` (0x00030000) outranks `SECCOMP_RET_ERRNO`
  (0x00050000) in `seccomp_run_filters()` regardless of install order,
  so those syscalls trap here. On the first trapped syscall after the
  skipped install the handler takes the child's stock clean path:
  `syscall(__NR_exit_group, 0)` and logs
  `GppSeccomp: child check exit0 nr=<nr>`. This is needed because the
  child's own `rt_sigreturn` frame is deliberately invalid: with its
  filter skipped, the sigreturn succeeds and the kernel rejects the
  frame (`force_sig(SIGSEGV, SI_KERNEL)`).

---

## 2. Child check: stock vs clone ground truth

### 2.1 Stock (J's trace, `latercheck-strace-stock-full-1.txt`)

```text
14637 prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) = 0
14637 prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, {len=10, ...}) = 0
14637 openat("/proc/self/maps", O_RDONLY) = -1 (errno 1695)
14637 read(-1, 0x..., 128) = -1 (errno 1630)
14637 close(-1) = -1 (errno 2229)
14637 rt_sigreturn({mask=[INT QUIT TRAP BUS KILL SEGV ...]}) = -1 (errno 3187)
14637 exit(0)
14615 wait4(...) = [{WIFEXITED(s) && WEXITSTATUS(s) == 0}]
```

The errnos are random per run. The clone's dump shows the same program:

```text
[0] LD nr
[1] JEQ 0x38 (56 openat)        -> [2] RET ERRNO 0x7dd (2013)
[3] JEQ 0x3f (63 read)          -> [4] RET ERRNO 0x4e3 (1251)
[5] JEQ 0x39 (57 close)         -> [6] RET ERRNO 0xd41 (3393)
[7] JEQ 0x8b (139 rt_sigreturn) -> [8] RET ERRNO 0x523 (1315)
[9] RET ALLOW
```

So the child's check is **"my filter is active and makes these four
syscalls fail"**; the clean path is `exit(0)`, not a maps-content
comparison. Skipping the install alone cannot produce that path (the
child's invalid sigreturn frame kills it), hence the explicit `exit(0)`.

### 2.2 Clone runs (prctlsec1 -> prctlsec3)

- `prctlsec1` (skip only): child skipped the install, then the read hook
  used the cached parent pid ->
  `process_vm_writev(27149, ...) = -1 EPERM`, the child's `read(900)`
  failed, child died `SIGSEGV {si_code=SI_KERNEL, si_addr=NULL}`.
- `prctlsec2` (raw `getpid` fix): `process_vm_writev(28095, ...) = 128`
  succeeded, but the child then executed its own `rt_sigreturn` on the
  invalid frame and still died `SIGSEGV {SI_KERNEL}`.
- `prctlsec3` (exit-0 short-circuit, installed):

```text
29831 prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, {len=10, ...}) = 22   # TRAP artifact
29831 --- SIGSYS {si_code=SYS_SECCOMP, si_syscall=__NR_prctl} ---
      GppSeccomp: prctl SECCOMP skipped pid=29831 mode=2
      GppSeccomp: child filter[0..9] ... (dump above)
      GppSeccomp: child check exit0 nr=56
29831 +++ exited with 0 +++
29678 <... wait4 resumed> [{WIFEXITED(s) && WEXITSTATUS(s) == 0}], __WALL, NULL) = 29831
```

The `= 22` on the prctl line is strace printing `x0` at the SIGSYS stop
(`PR_SET_SECCOMP`), not the syscall result; the same artifact makes
`openat` print `-1 ENETDOWN` (`x0 = AT_FDCWD = -100`).

---

## 3. Parent result: still `+0x8b124`

With the child exiting 0 the parent proceeds past `wait4` and reads the
maps/status views (4 opens), then:

```text
29678 openat("/proc/self/map_files/", O_RDONLY|O_CLOEXEC|O_DIRECTORY) = 102
29678 getdents64(102, /* 102 entries */, 4200) = 4168
29678 getdents64(102, /* 87 entries */, 4200) = 4176   (xN)
29678 readlinkat("/proc/self/map_files/7982820000-79828ad000", ...)
29678 openat("/dev/urandom", O_RDONLY) = 102
29678 read(102, ...) = 256 ... (x2)
29678 --- SIGSEGV {si_signo=SIGSEGV, si_code=SEGV_MAPERR, si_addr=0xe2f2e617cdfb5459} ---
29678 rt_sigaction(SIGSEGV, NULL, ...)     # trapped; crash handler has SIGSYS blocked
298xx +++ killed by SIGSYS +++             # all threads
```

- `si_addr=0xe2f2e617cdfb5459` is the known `libpairipcore+0x8b124`
  tamper crash. The crash handler's `rt_sigaction` is trapped by our
  `__NR_rt_sigaction` rule while the handler has SIGSYS blocked, so the
  process dies with signal 31 (the same secondary artifact as J's doc).
- The stock app on this phone shows the **same map_files enumeration and
  `/dev/urandom` open followed by the same `+0x8b124`** (J's trace); on
  stock the license check fails, so the MI Note 2 is not a green
  control. The clone's crash is at the same post-map_files site.
- **E2E not reached.** The clone (pid 29473) dies at 19:29:48.253; the
  `libsqliteJni`/`LicenseClient` lines in the run log belong to the
  stock app (pid 29489). No `JNI_OnLoad`, no Home.

---

## 4. Remaining blocker / next step

The fork-child check is solved (child exit 0). The parent's remaining
input is the check that consumes the APK/asset data after the map_files
enumeration — the **161,981 VM branch** described in `JVM_MODEL.md` /
`VM_BRANCH.md` (program bytes identical stock/clone, branch
data-driven). The map_files listing is real (the sanitizer's `MAPFILES`
rule is off in `0x183`), and the sanitized maps text still drops 2
LSPlant entries; that inconsistency was also present on the green
gmsaas Android 14 path, so it is not proven to be the trigger here.

Next step (do not patch `.text`): decode the VM instruction at 161,981
and patch the program buffer in memory (runtime pack, as in
`RUNTIME_PATCH_DESIGN.md`), or add the next sanitizer data rule once the
check's exact input is identified. The `+0x8b124` crash handler can be
made to log its SIGSEGV by trapping `rt_sigaction` only for
`SIGILL` (a future BPF branch), but that is evidence tooling, not the
fix.

---

## 5. Evidence

- Code: `app/src/main/cpp/gpp_pairip_seccomp.c` (BPF prctl branch,
  `g_prctl_skip_seccomp`, `child_dump_seccomp_prog`, `child check
  exit0`, raw-`getpid` `process_vm_writev`), prebuilt
  `app/src/main/jniLibs/arm64-v8a/libgpp_pairip_seccomp.so`
  (`sha256 5bc1f77bda42de6098731ad9ca99fced3efb6270aac68dadd53262985d5d72d8`).
- BPF model: `tmp-grid-lab/pairip-197500/prctlsec-bpf-check.py`
  (`all BPF branch targets verified`, na=4/5, td=0/1, tp=0/1).
- Clone builds: `tmp-grid-lab/pairip-197500/clone-prctlsec1` (skip
  only), `clone-prctlsec2` (raw pid), `clone-prctlsec3` (exit 0,
  installed; base.apk
  `sha256 7caf2efec73e9170cc4ea14e288871555abdcc2245cae52521652ddff43e6295`).
  Embed APK `sha256 dc3f0ed4f960ed47fb193e148e658d16f172c4c51208a8bc6220d6deeea224ee`.
- Logs: `tmp-grid-lab/sigsys-prctlsec1-20261127-185003.txt`,
  `sigsys-prctlsec2-20261127-185729.txt`,
  `sigsys-prctlsec3-20261127-192932.txt` (key lines:
  `prctl SECCOMP skipped pid=29627 mode=2`, `child filter[0..9]`,
  `child check exit0 nr=56`, `Process ... (pid 29473) has died`).
- Strace: `tmp-grid-lab/pairip-197500/prctlsec-strace-run2.txt`
  (read hook `process_vm_writev` EPERM, then 128 bytes after the fix),
  `prctlsec-strace-run3.txt` (child `wait4` exit 0, parent
  `+0x8b124`, map_files/urandom), excerpt
  `prctlsec-strace-run3-excerpt.txt`.
- Stock comparison: `C:\Users\fabio\AppData\Local\Temp\opencode\latercheck-strace-stock-full-1.txt`
  (child errnos + `exit(0)`; same map_files/urandom/`+0x8b124` site).
- Device state: clone `com.grindrapp.android.plus` = prctlsec3 build,
  data preserved (`/data/user/0/com.grindrapp.android.plus`, 110-byte
  `cache/gpp-stock-split.txt`), stock `com.grindrapp.android` and
  Manager `dev.fatter.gpp.morphe` installed; clone not running after
  the crash.
