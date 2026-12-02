# Session — 197500 `SECCOMP_RET_TRACE` feasibility + trap/sanitizer ordering (subagent L)

- **Date:** 2026-11-27
- **Goal:** probe `SECCOMP_RET_TRACE` + `PTRACE_O_TRACESECCOMP` as a
  pre-5.0 alternative to the in-process `RET_TRAP` + SIGSYS backend, on the
  A2 Lite `4.9.337` and the MI Note 2 `4.4.302`; and re-validate the
  trap/sanitizer ordering (maps built before/after the trap install).
- **Verdict:** the TRACE mechanism is **green on both kernels** (forked
  tracer child, `PTRACE_O_TRACESECCOMP`, `NT_ARM_SYSTEM_CALL=-1` + x0 at
  the syscall-exit stop, traced fork child, child `prctl(PR_SET_SECCOMP)`
  skip). Attach is **yes** for a privileged (root/Magisk) tracer to both
  the stock app and the clone, and **yes** for an `untrusted_app` tracer
  to a **dumpable** app (exact domain/UID/categories, both kernels); it is
  **no** for the clone **as-is**, because the clone is non-dumpable and
  `/proc` is mounted `hidepid=2` (root attaches, same-UID does not, no
  AVC). `prctl(PR_SET_DUMPABLE,1)` before the tracer fork/attach fixes it
  (proven in the exact domain). Ordering: the current TRAP helper threads
  add 2 `[anon:stack_and_tls:*]` VMAs **after** the prebuilt child view;
  the parent's open-time view includes them, the child's does not. A TRACE
  tracer is a separate process and adds **no VMA** to the app.
- **Scope:** lab-only. No commits, no `.text` patch, no on-disk asset
  patch. The MI Note 2 clone was not touched (standalone probe only).

---

## 1. Corrections that drive this probe

1. **TRACE does not use SIGSYS or `rt_sigreturn`.** The target thread stops
   at syscall entry (`PTRACE_EVENT_SECCOMP`); the tracer serves the syscall
   out-of-process and resumes it. There is no signal handler to return
   from, so the child's own `rt_sigreturn` filter action is **not** a TRACE
   blocker. The child filter matters only for its `ERRNO` actions on
   `openat`/`read`/`close` **if it gets installed**.
2. **Seccomp action precedence is lowest numeric action, not LIFO.**
   `SECCOMP_RET_ERRNO` (`0x00050000`) beats `SECCOMP_RET_TRACE`
   (`0x7ff00000`) regardless of install order. If the PairIP child's
   10-instruction filter is installed, its custom errnos win and the tracer
   sees no event. The tracer must **skip the child's
   `prctl(PR_SET_SECCOMP)`** (same branch as K's trap work), not outrank it.
3. **ARM64 syscall skip is not `PTRACE_SETREGS`/x8.** The kernel keeps the
   number in `pt_regs.syscallno`, outside `user_pt_regs`; x8 writes do not
   skip. Use `PTRACE_SETREGSET(NT_ARM_SYSTEM_CALL, -1)`, then write the
   return value to **x0 at the syscall-exit stop** (`PTRACE_SYSCALL` +
   `PTRACE_O_TRACESYSGOOD`, stop `SIGTRAP|0x80`). Note also that arm64
   reads arg0 from `orig_x0`, so a tracer cannot change arg0 through
   `NT_PRSTATUS`; the probe changes only the syscall number and the return
   register, and writes data buffers with `process_vm_writev`.
4. **`seccomp()` is not the problem on 4.4/4.9.** Only
   `SECCOMP_FILTER_FLAG_NEW_LISTENER` (Linux 5.0+) is missing. On both
   phones `seccomp(SET_MODE_FILTER, 0)`, `seccomp(..., TSYNC)` and
   `prctl(PR_SET_SECCOMP)` all return 0, single-threaded and
   multi-threaded; no SELinux denial. The exact `untrusted_app` self test
   also installs via `seccomp(SET_MODE_FILTER, 0)` (`filter rc=0`) on both
   kernels, so the app domain is not blocked either. The real failure is
   the listener flag, not `SYS_seccomp`, SELinux or threads.

---

## 2. Device / kernel facts

| | A2 Lite `17a3c47f0305` | MI Note 2 `158892a4` |
|---|---|---|
| Kernel | `4.9.337-perf-gdcaf331bd84a` | `4.4.302-perf+` |
| Android | 15 (SDK 35), Lineage | 15 (SDK 35), Lineage userdebug |
| Yama | absent (`/proc/sys/kernel/yama` ENOENT) | absent |
| SELinux | Enforcing; `magisk` permissive | Enforcing; `su`/`magisk` |
| `/proc` | `hidepid=2` | `hidepid=2` |
| `seccomp()` / TSYNC | works, single + threaded | works, single + threaded |
| `NEW_LISTENER` | `EINVAL` (5.0+ only) | `EINVAL` |

SELinux allows the product pair explicitly:

```text
allow untrusted_app untrusted_app process { fork sigchld ... signal ptrace ... }
allow runas_app untrusted_app_all process { sigkill sigstop signal ptrace }
allow magisk domain process { ... dyntransition setcurrent ... }   # permissive
```

`/proc` is `hidepid=2`, so a non-dumpable same-UID process is **hidden**
(`open(/proc/<pid>/maps)` -> `ENOENT`), not merely denied.

---

## 3. Attach feasibility (the decisive result)

Probe: `tmp-grid-lab/pairip-197500/trace-test/trace_probe.c` (`access`
mode: optional `setresuid` + `setcon`, then `open(/proc/<pid>/maps)` and
`PTRACE_ATTACH`). The exact-domain runs use
`--as-uid <app-uid> --con u:r:untrusted_app:s0:<app-categories>` and then
`prctl(PR_SET_DUMPABLE,1)` to undo the `setresuid` side effect
(`setresuid` from root sets `dumpable=0`; the real app never changes uid).

### 3.1 Privileged tracer (root / Magisk) — lab path

| Target | Attach | Evidence |
|---|---|---|
| Stock `com.grindrapp.android` (frozen early) | **yes** | `open(maps)=3`, `PTRACE_ATTACH=0`, `TracerPid=<probe>` |
| Clone `com.grindrapp.android.plus` (frozen at 0.5 s) | **yes** | same; clone is non-dumpable, root has `CAP_SYS_PTRACE` |

`magisk` is permissive and has `CAP_SYS_PTRACE`; `PTRACE_SEIZE`/`ATTACH`
works even when the target is non-dumpable. This is the lab/prototype path
(and the only path that works on the clone as-is).

### 3.2 `untrusted_app` tracer (rootless product) — exact domain

| Target | Attach | Reason |
|---|---|---|
| Probe process, `untrusted_app`, uid 10620, `dumpable=1` | **yes** | 4.9 and 4.4: `PTRACE_SEIZE` + full TRACE flow; no AVC |
| Stock app, early freeze (~20 ms), `dumpable=1` | **yes** | `open(maps)=3`, `PTRACE_ATTACH=0` |
| Clone, 0.5 s (and 20/50/100 ms) | **no** | `open(maps)` -> `ENOENT`, `PTRACE_ATTACH` -> `EPERM`, **no AVC**; root attach to the same pid succeeds |
| Clone after `PR_SET_DUMPABLE=1` | **mechanism proven** | exact-domain probe process with `dumpable=1`, both kernels; the clone itself was not injected |

The clone is **non-dumpable from ~20 ms** (an early `PR_SET_DUMPABLE 0`;
the setter was not identified — PairIP/LSPatch are the candidates); with
`hidepid=2` the same-UID tracer cannot see `/proc/<pid>/maps` and
`ptrace_may_access` returns `EPERM`. There is no SELinux denial: the
exact-domain probe with `dumpable=1` attaches and runs the full TRACE
flow on both kernels. The stock app is dumpable at 20 ms and attaches;
the clone is not.

**Product rule:** the module must call `prctl(PR_SET_DUMPABLE,1)` **before**
forking the tracer / attaching, then attach immediately. The attach
relationship survives a later `PR_SET_DUMPABLE 0`, but
`process_vm_readv/writev` re-checks dumpable on every call: if the app
restores 0, the tracer must switch to `PTRACE_POKEDATA`/`PEEKDATA`
(attached-tracer path) or keep dumpable=1 while it serves. This is a new
product dependency and a stealth risk (`PR_GET_DUMPABLE` is observable;
the same-UID tracer process is visible in `/proc`; `TracerPid` is
patchable via the process-level status snapshot). It is not a
SELinux/Yama blocker.

---

## 4. TRACE viability (both kernels)

`trace_probe self` (parent installs the TRACE filter; a forked tracer
child `PTRACE_SEIZE`s it before the filter; no SIGSYS handler anywhere):

```text
tracer: SEIZE pid=... ok opts=0x81
tracer: SECCOMP getpid -> 4242 (skip via NT_ARM_SYSTEM_CALL)
tracer: SYSCALL_EXIT pid=... x0=4242
target: raw getpid -> 4242
tracer: SECCOMP openat ... -> fd=900 (pre-opened)
tracer: SYSCALL_EXIT pid=... x0=900
target: openat(/proc/self/maps) -> 900
tracer: SECCOMP read fd=900 -> 25 bytes (vm_writev rc=0)
tracer: SYSCALL_EXIT pid=... x0=25
target: read(fd=900) -> 25 'GPP-TRACE-SANITIZED-MAPS'
tracer: SECCOMP readlinkat cap=63 -> 14
tracer: SYSCALL_EXIT pid=... x0=14
target: readlinkat -> 14 'GPP-TRACE-LINK'
tracer: SECCOMP getdents64 fd=900 -> 24
tracer: SYSCALL_EXIT pid=... x0=24
target: getdents64 -> 24 name='gpp'
tracer: SECCOMP close fd=900 -> 0
tracer: SYSCALL_EXIT pid=... x0=0
tracer: pid=... exited code=0 served=8 exits=8
```

Identical on `4.4.302` and `4.9.337`. The full mission set is covered:
`openat`, `read`, `readlinkat`, `getdents64`, `prctl(PR_SET_SECCOMP)`, plus
`close`/`getpid` as controls. `readlinkat` and `getdents64` use the same
"write the target buffer with `process_vm_writev`, return the length" path
as `read`; no fd injection is needed. `self --fork-child` adds
`PTRACE_EVENT_FORK` and serves the child's `openat`/`read`/`close`; the
child exits 0. No SIGSYS handler, no sigaltstack, no `rt_sigreturn`.

The tracer returns a **pre-opened fd number** (900) for `openat`; it
cannot inject a new fd (no `pidfd_getfd` on these kernels). This is
compatible with the current pre-open design (real maps/status/stock fds
before the filter) and with `process_vm_writev` for `read` data.

---

## 5. Child filter interaction (precedence + skip)

`trace_probe self --child-filter` forks a child that installs the
PairIP-like 10-instruction filter (`ERRNO 1715` for `openat`, `698` for
`read`, `2096` for `rt_sigreturn`) via `prctl(PR_SET_SECCOMP)`.

- **skip (default):** the tracer sees the child's `prctl`, sets
  `syscallno=-1`/x0=0, the filter is never installed; the child's
  `openat` traps our TRACE and is served (`fd 900`), `read` is served
  (25 bytes).
- **`--no-skip-prctl`:** the child's filter installs; its `ERRNO` wins
  over our `TRACE` (lowest numeric action). The tracer sees no `openat`
  event and the child gets `-1 errno=1715`.

```text
===CHILD_SKIP===
tracer: SECCOMP prctl(PR_SET_SECCOMP) -> skip install
child: openat(/proc/self/maps) -> 900
===CHILD_NOSKIP===
tracer: SECCOMP prctl(PR_SET_SECCOMP) -> allow install (ERRNO will beat TRACE)
child: openat(/proc/self/maps) -> -1 errno=1715
```

Both kernels. The TRACE backend needs the same BPF branch as K's trap
work: trap `__NR_prctl` only when `args[0] == PR_SET_SECCOMP`; the tracer
returns 0. `rt_sigreturn` is irrelevant under TRACE (no handler), so the
child filter's `rt_sigreturn` errno does not block the mechanism.

---

## 6. Trap / sanitizer ordering

### 6.1 Current code order

`start_supervisor()` -> `install_sigill_handler()` (no VMA) ->
`start_trap_backend()`:

1. `trap_preopen_child_fds()` opens the real maps/status/stock fds and
   builds the **child** sanitized view (`child_build_maps_view`) **before**
   any helper thread exists;
2. `pthread_create` helper + watchdog;
3. `sigaction(SIGSYS)` (no VMA, no sigaltstack);
4. `seccomp(SET_MODE_FILTER, 0, ...)` (no VMA).

The **parent** maps handler (`handle_sanitize_open`) builds the view at
open time, i.e. **after** the helper threads. The sanitizer's drop rules
do not include `[anon:stack_and_tls:*]`, so the parent view contains the
helper/watchdog stacks; the child's prebuilt view does not.

### 6.2 VMA measurement (`trace_probe vma`, both kernels)

```text
vma before:            lines=24 stack_and_tls=1
vma after_fork_child:  lines=24 stack_and_tls=1   # separate process: no VMA in parent
vma after_2_threads:   lines=38 stack_and_tls=3   # +2 stacks, +14 lines
```

So the current TRAP backend's two helper threads add 2
`[anon:stack_and_tls:*]` VMAs (and per-thread TLS/anon mappings) to the
app **after** the prebuilt child view; the parent's open-time view
includes them, the child's does not. That is a parent/child maps-shape
mismatch, and it is exactly the kind of extra VMA the review asked about.
A TRACE tracer is a **separate process** and adds **no VMA** to the app;
the filter adds no VMA; the pre-opened fds add no VMA.

### 6.3 Rules

1. Build the sanitized maps view **once, before** creating helper threads
   or any tracer artifact that adds a VMA, and serve that same view to
   the parent and the fork child (rebuild only on real mapping changes).
   The current child path already does this; the parent path does not.
   Alternatively drop/merge the helper `stack_and_tls` lines by tid.
2. Do not install a `sigaltstack` after the view build. The current TRAP
   backend uses none; TRACE needs none. If one is added, allocate it
   before the view (or drop it).
3. The BPF filter changes only `Seccomp` in status, not maps.
4. The `g_stock_status` snapshot already has `TracerPid: 0` (good for
   TRACE) and `Seccomp: 0` (anachronistic: real stock on 4.4/4.9 is
   `Seccomp: 2`). The status handler patches pid/`Threads` only;
   `patch_status()` (which would set `Seccomp: 0`) is unused. Patch
   `TracerPid: 0` explicitly and keep `Seccomp` at the stock value (2).
   `is_status_path` covers `/proc/self/status` and
   `/proc/<ownpid>/status`, **not** `/proc/<pid>/task/<tid>/status`: a
   TRACE tracer makes `TracerPid` visible in every thread status, so a
   VM read of a task-level status would leak it. The observed VM reads
   `/proc/<tid>/comm`, not task status; close this if that changes.
5. The maps **table type `0x42`** is VM-internal (`prog+0x40fb3`; stock
   `0x42`, clone `0x44`), not a field in the maps text. It was **not
   directly measured** in this probe; a direct check needs M's VM probe.
   The gmsaas green was the **user-notif** path, not the phone trap, so
   it does not validate the phone's post-trap maps. The ordering rule
   above keeps the served view independent of the trap install; the
   phone table type must still be re-validated after the trap/TRACE
   install.

---

## 7. Backend sketch (if pursued)

**Privileged (lab, root/Magisk):**

- A root helper attaches to the app with
  `PTRACE_SEIZE` + `PTRACE_O_TRACESECCOMP|TRACEFORK|TRACESYSGOOD`; it can
  attach to the clone even though the clone is non-dumpable.
- The app's module installs the TRACE filter (reuse the current BPF:
  `openat/openat2/open/readlinkat` always; `read/pread64/lseek/close`
  fd>=900; `getdents64` optional; `prctl` only `PR_SET_SECCOMP`).
- The app pre-opens the real maps/status/stock fds and dups the maps fd
  to a **pool** of >=900 fds; the tracer returns the next free slot and
  tracks the read/lseek offsets per slot (a tracer process cannot `dup`
  an fd into the target; a single fd 900 was probed, not concurrent
  opens). `read` data is served via `process_vm_writev`; the stock APK
  fds are returned at their low numbers and read natively.
- The tracer must be attached before the first trapped syscall; the app
  can install the filter after the tracer signals "attached" (pipe/file
  marker), or the tracer can attach on a `/proc` marker. `TracerPid` is
  patched to 0 in the served status; a root tracer is hidden from the
  app by `hidepid=2`.

**Rootless (product, `untrusted_app`):**

- The app calls `prctl(PR_SET_DUMPABLE,1)` **before** forking the tracer
  (the clone is non-dumpable as-is).
- Fork the tracer child **before** the filter; the child uses raw
  syscalls only (fork from a multithreaded app; no libc locks) or a
  static helper if exec from app data is permitted (not tested).
- The child `PTRACE_SEIZE`s the parent, sets
  `PTRACE_O_TRACESECCOMP|TRACEFORK|TRACECLONE|TRACESYSGOOD`, acks; the
  parent installs the filter and proceeds. `TRACECLONE` covers threads
  created after the filter; the filter is per-thread, so pre-existing
  threads are not filtered anyway. The child serves the same calls,
  traces the VM's fork child, and skips its `prctl(PR_SET_SECCOMP)`.
- The tracer process is same-UID and visible in `/proc`; `TracerPid` is
  patched; the VM could enumerate same-UID processes (stealth gap).

**Probability:** privileged attach/TRACE ~30-40% (as scoped); untrusted
product path is **conditional** — the attach gate is green once
dumpable=1, but the clone's dumpable restore, the extra process, and
`PR_GET_DUMPABLE` observability are open risks.

---

## 8. Remaining gaps

- The clone's `PR_SET_DUMPABLE=1` restore from **inside the module** is
  not yet tested E2E; the probe proves the exact-domain attach after the
  restore. Needs a lab flag + a clone build.
- The `0x42` maps table type after the trap install is not directly
  measured; needs M's VM probe. The parent/child helper-stack mismatch
  is real and should be fixed regardless.
- The rootless tracer child's fork from a multithreaded app and its
  libc use are not tested; a raw-syscall child or a static helper is the
  safe design. Exec from app data under `untrusted_app` is untested.
- The fd strategy for multiple concurrent maps/status opens is not
  tested: a tracer cannot `dup` into the target, so the app needs a
  pre-opened >=900 fd pool and the tracer must track the per-slot
  read/lseek offsets. The probe used one fd 900.
- `fstat`/`readlink` on the served maps/status fd still show the real
  proc file (the existing REALFD gap; unchanged by TRACE).
- The VM may detect the extra same-UID tracer process (`/proc`
  enumeration) or `PR_GET_DUMPABLE=1`; not measured.
- The child filter's exact 10 instructions were approximated
  (`openat`/`read`/`rt_sigreturn` errnos); the skip is the right
  approach regardless of the exact program.
- The probe's `prctl` branch skips **every** `PR_SET_SECCOMP`. The real
  tracer must distinguish the VM's fork child (skip) from a parent-side
  VM filter install (allow or skip by policy), using the fork-child pid;
  only the child case was exercised here. K's trap branch currently
  skips both.
- The MI Note 2 clone was not touched; the 4.4 results are the
  standalone probe (kernel mechanics + exact-domain self test).
- The A2 Lite clone is the old module (no `GppSeccomp` trap backend);
  the ordering evidence is code + VMA probe, not a current trap-build
  maps dump.

---

## 9. Evidence

- Probe: `tmp-grid-lab/pairip-197500/trace-test/trace_probe.c`
  (modes `info`, `installtest`, `self [--fork-child] [--child-filter]
  [--no-skip-prctl]`, `access PID [--uid N]`, `target`, `tracer PID`,
  `vma`; `--as-uid/--con` for the exact domain).
- Attach script: `tmp-grid-lab/pairip-197500/trace-test/traceprobe-attach.sh`.
- Build (NDK 21; NDK 27 static libc has a TLS alignment problem):
  `aarch64-linux-android26-clang -O2 -Wall -static -o trace_probe.exe trace_probe.c`
- Logs:
  - `tmp-grid-lab/traceprobe-a2lite-probes-20261127.txt`
    (info/installtest/self/child skip+noskip/vma/untrusted self)
  - `tmp-grid-lab/traceprobe-minote2-probes-20261127.txt`
  - `tmp-grid-lab/traceprobe-a2lite-attach-20261127.txt`
    (hidepid, policy, stock early untrusted attach, clone root vs untrusted)
- Code ordering: `app/src/main/cpp/gpp_pairip_seccomp.c`
  `trap_preopen_child_fds` (2613), `start_trap_backend` (3298),
  `handle_sanitize_open` (1773), `install_trap_filter` (3189),
  `patch_status` (470, unused), `gpp_stock_status.h`
  (`TracerPid: 0`, `Seccomp: 0`).
- Maps table type: `docs/lab/pairip/SESSION_2026-11-27_197500_REALVM_CLONE.md`
  §"parsed maps table at `prog+0x40fb3`" (stock `0x42`, clone `0x44`).
