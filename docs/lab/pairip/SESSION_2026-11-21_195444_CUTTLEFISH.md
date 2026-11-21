# Session — PairIP 195444: arm64 full-system Android via Cuttlefish on WSL2

- **Date:** 2026-11-21
- **Host:** Windows x86_64, WSL2 Debian (trixie), 32 vCPU, 31 GB RAM.
- **Branch:** `lab/pairip-195444`.
- **Scope:** lab-only. No bypass, no product change, no APK modification.
- **Goal:** replace the Windows SDK arm64 engine (dead end) and the x86_64
  full-system + NDK translation (reproduces the trap, Phase E) with a **real
  arm64 Android kernel/userspace** so the PairIP VM can be exercised on the
  architecture it was built for.

---

## 1. Why Cuttlefish and not the SDK emulator

Phase E established that the SDK frontend refuses an arm64 AVD on x86_64, and
that booting the SDK `qemu-system-aarch64.exe` directly fails because the
ranchu arm64 machine expects a PCI-less arm64 host. The x86_64 image with
`libndk_translation` runs the stock arm64 `libpairipcore` but reproduces the
`0x6ef54` trap (`off=94704`, `idx=35988`).

Cuttlefish supports a **cross-architecture** guest: `QemuManager` omits
`-accel` when `IsHostCompatible(arch)` is false, letting QEMU fall back to
TCG (`cuttlefish/host/libs/vm_manager/qemu_manager.cpp`, the
`if (IsHostCompatible(arch_))` block). The only missing piece is a host package
whose QEMU binaries are x86_64 while the guest images are arm64.

## 2. Artifact selection (the arch trap)

The first attempts failed because of a non-obvious split:

| artifact | target | host tools | usable on x86_64 host |
|---|---|---|---|
| `aosp_cf_arm64_only_phone-userdebug` | arm64 guest | **arm64** (`qemu-system-aarch64` is an aarch64 ELF) | no |
| `aosp_cf_x86_64_only_phone-userdebug` | x86_64 guest | x86_64, includes `bin/x86_64-linux-gnu/qemu/qemu-system-aarch64` | yes |

Both targets exist in the **same** build. Build **16968706** on
`aosp-android-latest-release` has both. The working combination is:

- guest images (`boot.img`, `super.img`, `userdata.img`, `vbmeta*.img`,
  `vendor_boot.img`, `android-info.txt`, `misc_info.txt`) from
  `aosp_cf_arm64_only_phone-userdebug`;
- host tools (all `bin/`, including the x86_64 QEMU cross binary) from
  `aosp_cf_x86_64_only_phone-userdebug`;
- both extracted into the same directory (`~/cf-host`), because
  `launch_cvd` uses `$HOME` for the tools and the current directory for the
  images.

The image zip is 1.1 GB; `super.img`/`userdata.img` are sparse (1.7 GB / 43 MB
on disk).

## 3. Host setup fixes

`cvd fetch` and `launch_cvd` needed three host-side fixes not covered by the
Bazel build:

1. **`bsdtar`** — `cvd fetch` extracts `cvd-host_package.tar.gz` with
   `bsdtar`; Debian trixie does not install it by default (`libarchive-tools`).
   Without it the fetch downloads everything and then aborts at the host
   package with `exit code = 255`.
2. **`/usr/lib/cuttlefish-common/bin/capability_query.py`** — the CI
   `assemble_cvd` calls it with `qemu_cli`; the file comes from the
   `cuttlefish-base` Debian package. Without it:
   `VM manager qemu_cli is not supported on this machine.`
3. **`cvdnetwork` group** — `assemble_cvd` calls `ChangeGroup` on its
   directories; without the group:
   `Failed to get group id: cvdnetwork`.

Also required: running the launcher as **root** so it can create the TAP
devices (`/dev/net/tun` is present; `ip tuntap add` succeeds).

### 3.1 WSL mirrored networking and adb

After the PC reconfiguration WSL uses **mirrored networking**: `127.0.0.1:5037`
is the Windows adb server, and `connect()` to a closed localhost port **hangs**
instead of returning `ECONNREFUSED`. The adb client's "connect, else spawn the
server" logic therefore never spawns a server, and every `adb` command times
out. Fix: start the server explicitly on a dedicated port and point the client
at it:

```bash
ADB=/home/fabio/cf-host/bin/adb
setsid nohup "$ADB" -L tcp:5045 server nodaemon >/tmp/adb45srv.log 2>&1 &
export ANDROID_ADB_SERVER_PORT=5045
"$ADB" connect 127.0.0.1:6520
```

All lab scripts export `ANDROID_ADB_SERVER_PORT=5045`. The Windows adb server
on 5037 (physical phone) is left untouched.

## 4. First boot evidence (4 vCPU)

The first full boot under TCG reached Android userspace:

```
init: starting service 'surfaceflinger'...
init: Service 'bootanim' (pid 808) exited with status 0 oneshot service took 479.191010 seconds
servicemanager: ... surfaceflinger ...
init: starting service 'idmap2d'...
```

QEMU ran with `-cpu max` and no `-accel` (TCG), `-machine virt,gic-version=2`.
The guest booted in ~10 minutes of guest time. The launcher was then killed
because it was still attached to the foreground PTY (`Foreground launcher
closed the pipe, launch is cancelled`), not because of a guest failure.

## 5. Host-friendly relaunch

To keep the Windows host responsive:

- `--cpus=2`, `--memory_mb=4096`;
- `nice -n 19` on the launcher (QEMU inherits it);
- `--start_webrtc=false`, `--enable_audio=false`, `--vhost_net=false`;
- `setsid nohup` so the launcher survives the agent shell;
- resume from the existing overlay (`--resume` default).

A watcher polls only the `:6520` transport, never the physical
`17a3c47f0305` (Mi A2 Lite) that is also attached to the adb server.

## 6. WSL access to the repo after the PC reconfiguration

`C:\devsrc` is a **junction to a volume mount point** (`Volume{971c41db-...}`,
no drive letter). WSL's drvfs does not follow it: every access to
`/mnt/c/devsrc/...` returns `Input/output error` while `/mnt/c/Users/...`
works. Workaround used here:

- keep the Windows-side repo as the source of truth for docs and scripts;
- copy the runtime subset into WSL with PowerShell over the 9p share:
  `Copy-Item -Recurse C:\devsrc\...\pairip-195444\{apk195444,tools} \\wsl.localhost\Debian\home\fabio\lab\pairip-195444\`
- run all WSL scripts from `/home/fabio/lab/pairip-195444`.

## 7. First stock run: the license gate, not the `0x6ef54` trap

The stock APK + splits install successfully and the app starts on the arm64
guest (`HomeActivityOriginal` -> `HomeActivity`, `WaitTime 3215 ms`). It loads
`libpairipcore.so` from the arm64 split (same SHA-256 as the stock build),
`libsqliteJni.so`, Crashlytics, WebView and Vulkan. Then, ~44 s after start:

```
E LicenseClient: Error while checking license:
  com.pairip.licensecheck.LicenseCheckException: Could not bind with the
  licensing service: com.android.vending.licensing.ILicensingService
I ActivityManager: Process com.grindrapp.android (pid 3706) has died: fg TPSL
```

There is **no** `Fatal signal`, **no** tombstone, and **no** crash-buffer entry:
the process exits because the AOSP image has no Play Store / licensing service
(`GooglePlayServicesUtil: ... requires the Google Play Store, but it is
missing`). This is a third outcome, distinct from both the `0x6ef54` trap and a
clean path: the PairIP **license gate**, reached before the startup VM's later
stages but after `libpairipcore` is loaded.

Consequence: the startup VM (`len=430602`, `seed=57`) runs early enough to be
sampled by `vm_trace2` even though the app exits at the gate. The measurement
below decides whether that VM reaches pc 333663 (trap) on a real arm64 Android.

### 7.1 `vm_trace2` startup trace: ctx not found

`vm_trace2 com.grindrapp.android vmcf 120` found the process after 2.5 s
(`pid=3966`) but reported `ctx not found within timeout`; only `vmcf.log` and
an empty `vmcf.out` were produced. This is the documented race (the sampler has
no SIGSTOP and the startup ctx is short-lived). The next probe uses
`hwbp_leaf_stack --watch`, which SIGSTOPs the process as soon as the
`libpairipcore` mapping appears and reports the ctx/pc timing.

### 7.2 `hwbp_leaf_stack` at `0x6ef54`: zero hits

`--watch` resolved the mapping (`base=0x7c7a6df000`, `end=0x7c7a76d000`,
`leaf=0x7c7a74df54`), SIGSTOPped the process (`stopped=1 state=T`) and reported
the normal pre-VM state `ctx not found (VM not started yet)`.

The real breakpoint then installed `perf fd=5` at `leaf=0x7c7a989f54` and ran
for 42.7 s:

```
running after_ms=2901
done hits=0 matches=0 lost=0 throttled=0 bad=0 ... total_ms=42674
pc_hist_n=0
```

So on real arm64 AOSP the process **never executes the `0x6ef54` lookup**.
`perf_event_open` with `PERF_TYPE_BREAKPOINT` works under TCG (the fd was
created and the breakpoint armed), so this is not a tooling failure.

The open question is whether the 430602/57 VM runs at all on this path; the
`0x34318` handler-entry probe below answers it.

### 7.3 `0x34318` hit: the VM runs, with a tagged prog pointer

`hwbp_leaf_stack` at `0x34318` hit **once** (`hits=1`). The sample's registers:

```
x8  0x6920a                 ; len = 430602
x9  0xb400007caa004df0      ; prog pointer, TBI-tagged (top byte 0xb4)
x22 0x7fcd221038            ; state pointer
sp  0x7fcd220690
pc  0                       ; ctx not resolved at SIGSTOP time, tool limitation
```

So the 430602 program **is** running on the Cuttlefish arm64 guest; the
`0x6ef54` lookup is simply not reached before the license gate exits the app.
The `pc=0` is the tool's cached `vmpc` (the ctx scan happens only at SIGSTOP,
before the VM starts), not the guest's pc.

The first `--dump-reg 9` run produced an empty `.reg`: `read_mem` passed the
tagged `x9` to `pread(/proc/<pid>/mem)`, which fails. Fixed in `hwbp_leaf.c` by
masking the top byte (`addr &= 0x00FFFFFFFFFFFFFF`) before `pread`; the arm64
binary was rebuilt with NDK r27d (`aarch64-linux-android21-clang -O2`) and
re-installed on the guest.

### 7.4 Buffer at pc 117955: Cuttlefish matches the stock on the discriminating words

After the fix, `t34318b.reg` is `pc=117955`, `len=430602`,
`src=0xb400007caa004df0` (tagged prog pointer), one record. Diff sizes:

| pair | bytes | runs |
|---|---:|---:|
| stock `vm13.prog` vs Cuttlefish | **45** | 15 |
| stock `vm13.prog` vs x86_64 emulator (`prog-trigger-t117.bin`) | 60 | 13 |
| Cuttlefish vs x86_64 emulator | 66 | 18 |
| asset `Ohq49hxuZGyiXUsj` vs Cuttlefish | 127 | 21 |

The key words (8 bytes at each offset):

| offset | stock | Cuttlefish arm64 | x86_64 emulator | asset |
|---|---|---|---|---|
| 9031 | `00e20300…` | `00e20300…` | `01e20300…` | `a398f051…` |
| 288525 | `01000000…` | `01000000…` | `00000000…` | `e2e609b0…` |
| 421118 | `235916ad…` | `235916ad…` | `01000000…` | `235916ad…` |
| 188095 (hash) | `9a089678d16531c7` | `9a089678d16531c7` | `7154ec73718c6eaf` | `66e1626fa601bebf` |
| 52760 (hash) | `e5f7edffffffffff` | `77f7f9ffffffffff` | `8464070000000000` | `a5c32676c3a69bed` |
| 80497 (hash) | `059636b10f7cee95` | `9b39c604b93dc53b` | `7cec50cd1f626c6f` | `fc89d8ff8b593c1b` |

Cuttlefish matches stock on the three discriminating scalars (`9031`,
`288525`, `421118`) and on the full `188095` hash; the emulator differs on all
four. The `52760` value differs from stock only in its low 32 bits (top half is
`ffffffff` in both), and `80497` differs in both environments. The five
pointer ranges differ by the arm64 TBI tag (`0xb4…`) and address space; they
are not semantic differences.

Interpretation: on real arm64 AOSP the startup VM reaches the **same instant**
as the stock phone (`pc=117955`) with a program buffer that matches the stock
on the runtime-derived words. The x86_64 translation produced a buffer that
differed on all three scalars and two hashes, driving the `0x6ef54` lookup to
`idx=35988` and the fault. The trap is therefore an artifact of the x86_64
translation environment's runtime state, not of the arm64 code or the VM
algorithm.

Caveat: the app exits at the Play license gate before the VM's later stages,
and the clean stock path never reaches pc 333663 (`max_pc=430589`), so the
absence of the lookup on Cuttlefish is consistent with the clean path but does
not prove a full boot.

### 7.5 `0x56b7c` producer selector: clean-stock signature

A short `--no-store` run at the producer selector produced 128,809 hits in
6.59 s. The pc histogram contains:

```
pc 211919 count 12     ; clean stock's first 0x56b7c hit (D §4)
pc 117955 count 4      ; startup-program instant
```

and contains **neither** `pc 142896` **nor** the emulator's broken producer
pcs (`89399`, `38154`, `18790`, `161330`, `131332`, `60944`). The producer path
therefore matches the clean stock signature, not the x86_64 emulator's.

### 7.6 Mechanism: the four branch slots at pc 106477

Phase A established that the divergence is the instruction at pc 106477: the stock
commits 255030, the x86_64 emulator commits 106477 and later reaches the trap.
The commit function `0x5925c` hashes runtime scratch slots **43960, 316499,
421118, 9031** (addendum §8.13 / Phase A update). The Cuttlefish buffer at
pc 117955 gives those slots directly:

| slot | stock | Cuttlefish arm64 | x86_64 emulator |
|---|---|---|---|
| 43960 | `0x3351e192000239f4` | **same** | **same** |
| 316499 | `0x91f31436decd494e` | **same** | **same** |
| 421118 | `0x76521cebad165923` | **same** | `0x76521ceb00000001` |
| 9031 | `0xc01cd9d00003e200` | **same** | `0xc01cd9d00003e201` |
| 288525 | `0x4bddd00a00000001` | **same** | `0x4bddd00a00000000` |
| 103970 | `0x950000007bbc16ff` (pointer) | `0x950000007c1ab4ef` (pointer) | `0x950000000000016f` (small) |
| 52760 | `0xffffffffffedf7e5` (neg. small) | `0xfffffffffff9f777` (neg. small) | `0x0000000000076484` (pos. small) |
| 188095 | `0xc73165d17896089a` | **same** | `0xaf6e8c7173ec5471` |

On arm64 all four branch inputs match stock exactly; on the x86_64 translation
`421118` and `9031` are wrong (`1`/`01` instead of the stock values), which
changes the hash and selects the 106477 successor. The `103970` and `52760`
slots also have the wrong *class* on x86_64 (small integer instead of pointer /
negative small). The program code and header are identical in all three
buffers; the differences are runtime data written into scratch slots.

This closes the causal chain: wrong runtime scratch slots in the x86_64
translation → wrong branch hash at pc 106477 → successor 106477 instead of
255030 → pc 333663 → `off=94704`, `idx=35988` → fault at `0x6ef60`. On real
arm64 the slots match stock, the branch commits 255030, and the VM never
reaches the lookup.

The producer of the wrong `421118`/`9031` values in the x86_64 translation is
still open (the addendum's candidates are syscall/JNI/pointer values written
into the hash-indexed slots); the Cuttlefish data pins the *slot-level* cause.

### 7.6.1 Instruction-level producer probes

A data watchpoint on `prog+421112` (8-byte block covering `421118`) on the
Cuttlefish guest produced **0 hits** in 30 s: the device never writes
`421118`, so the asset value `0x76521cebad165923` persists. The x86_64
emulator writes `1` there at `0x582b4` (vm pc 220142):

```
582a8: ldr  w9, [sp, #0x50]
582ac: cmp  w8, #0
582b0: cset w8, ne
582b4: str  w8, [x10, x9]
```

i.e. a boolean store on a path the device does not take (the emulator's `w8`
condition is nonzero; on the device the store never happens).

The `0x580a8` float copy is identical on both: at vm pc 160110 the device has
`x8 = x9 = prog`, `x10 = 0x5be33` (376371), `x11 = 0x2347` (9031), so it copies
`prog[376371] = 0x4ea735d7` to `prog+9031`. The stock's `0x3e200` at 117955
comes from an earlier conversion at `0x37544` (emulator `0x3e2b6`), i.e. a
float-rounding difference, not the copy.

So the two branch-input slots are wrong in the emulator for two distinct
reasons: an extra boolean store (`421118`) and an earlier float conversion
(`9031`). The single-slot `fix9031` experiment did not change the 106477
commit, consistent with `421118` also being wrong.

### 7.7 Verdict

On real arm64 AOSP:

- the startup VM reaches the same instant as the stock phone (`pc=117955`);
- the program buffer matches the stock on the discriminating scalars and on
  the `188095` hash (the emulator did not);
- the producer selector has the clean-stock pc signature;
- the `0x6ef54` lookup is **never executed**;
- the four runtime slots that feed the pc-106477 branch (`43960`, `316499`,
  `421118`, `9031`) match the stock exactly, while the x86_64 translation's
  `421118`/`9031` are wrong.

The x86_64 translation's `0x6ef54` trap is an artifact of that environment's
runtime state (its 117955 buffer differed on the branch slots and on two
hashes), not of the arm64 code or the VM algorithm. The first blocker on AOSP
arm64 is the Play license gate, which exits the app before the VM's later
stages.

## 8. Status

- [x] arm64 guest boots to Android userspace under TCG on x86_64.
- [x] adb `:6520` ready (`127.0.0.1:6520`, `aosp_cf_arm64_only_phone`,
  `vsoc_arm64_only`, `sys.boot_completed=1`).
- [x] stock 195444 installed with `-i com.android.vending` (installer spoof).
- [x] `libpairipcore.so` staged on device, SHA-256
  `1527c92cce6ae5dea7386c705311354587ee7247bd29f35a6184291628ceea61`
  (matches the stock 195444 build); guest page size 4096.
- [x] `vm_trace2` / `hwbp_leaf_stack` on the live arm64 process (the TBI fix
  was required for the full program dump).
- [x] clean-path vs `0x6ef54` trap comparison: the arm64 VM reaches
  `pc=117955` and matches the stock on the discriminating words; `0x6ef54` is
  never executed.
- [x] `0x56b7c` producer selector: clean-stock signature (`pc 211919`,
  no `142896`/emulator pcs).

## 9. Explicit non-claims

- No bypass is claimed or implemented.
- The Cuttlefish image is an AOSP userdebug build, not the stock device; any
  runtime-state difference is exactly what the experiment measures.
- No clone boot/login/Home claim; no Settings/availability claim.
