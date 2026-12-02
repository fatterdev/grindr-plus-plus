# Lab environment contract (this machine)

**Status:** authoritative for local lab work. Last verified: **2026-11-26**.
**Live source of truth:** `pwsh -NoProfile -File scripts/lab-env.ps1` (`-Json`, `-Dexlib2Jar`).
**Repo setup guide:** [env_setup.md](../env_setup.md). This page only pins machine paths, toolchains and traps.

> **Rule:** before any build, tooling or environment task, read this page and run the live report. Do **not** search the filesystem, `~/.gradle`, or the Gradle caches to rediscover paths. If a fact is missing, add it here (and to `scripts/lab-env.ps1`) instead of guessing.

## 1. Quick facts

| Item | Value |
|---|---|
| Shell | PowerShell 7.6.10 (`pwsh`), `C:\Program Files\PowerShell\7` |
| Repo | `C:\devsrc\grindr-plus-plus` |
| Executables root | `C:\devbin` — look here first for every tool |
| Java (machine) | `JAVA_HOME=C:\devbin\jbrsdk_jcef-25` — JDK **25.0.2**, **not** for Android/Robolectric |
| Java (lab) | `C:\devbin\android-studio\jbr` — JDK **21.0.9**, pinned by `scripts/gw.ps1` |
| Gradle | wrapper **9.8.2**; always run through `scripts/gw.ps1` |
| Gradle home | `GRADLE_USER_HOME=C:\devsrc\_cache\gradle` (machine-wide; **not** `~/.gradle`) |
| Android SDK | `C:\devbin\android-sdk` (`local.properties` → `sdk.dir`) |
| adb | `C:\devbin\android-sdk\platform-tools\adb.exe` |
| Devices | live list from `scripts/lab-env.ps1` (do not hardcode serials) |
| AVD (last seen) | `Medium_Phone_API_36.1` |
| Linux | **WSL Debian only** — `wsl -d Debian --cd /home/fabio -- ...` |
| Python | uv **0.13.8**, CPython **3.12.16**; never the `python` Store stub |
| Node | volta **2.0.2**, Node **26.13.1**, npm **11.20.0**, pnpm **12.21.0** |
| Rust | rustup **1.29.3**, cargo/rustc **1.100.0**, sccache **0.19.0** |
| Genymotion CLI | `C:\devbin\python\bin\gmsaas.exe` (uv tool, **1.16.1**) |
| Git | `C:\devbin\git\cmd\git.exe` **2.56.1** |
| JADX | `C:\devbin\jadx-gui\bin\jadx.bat` |

## 2. Java and Gradle (the two traps)

The machine-wide `JAVA_HOME` is **JDK 25**. Android builds may start, but Robolectric tests fail with `ClassReader` / `NoClassDefFoundError`. The lab JDK is Android Studio's JBR **21**.

**Always use the wrapper:**

```powershell
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleMorpheDebug
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleAlloyDebug
pwsh -NoProfile -File scripts/gw.ps1 :app:testMorpheDebugUnitTest
pwsh -NoProfile -File scripts/gw.ps1 :app:assembleMorpheDebug "-Pgpp.pairipLabStubStartupLauncher=true"
```

`scripts/gw.ps1` sets `JAVA_HOME` to the lab JDK 21 and `GRADLE_USER_HOME` to the lab cache, then forwards every argument to `gradlew.bat`. Override the JDK with `GPP_JAVA_HOME` if needed.

Known Gradle task names (do not run `:app:tasks` to discover them — the Compose Preview plugin fails that task):

- `:app:assembleMorpheDebug`
- `:app:assembleAlloyDebug`
- `:app:assembleEmbedDebug`
- `:app:testMorpheDebugUnitTest`

## 3. Dependency jars: never search the caches

Dependency coordinates are declared in [`gradle/libs.versions.toml`](../../gradle/libs.versions.toml). That file is the source of truth.

- `smali-dexlib2` → `com.android.tools.smali:smali-dexlib2:3.0.10`
- The Gradle cache is under `C:\devsrc\_cache\gradle\caches\...`, **not** `C:\Users\fabio\.gradle`.
- To get the resolved dexlib2 jar path, run:

```powershell
pwsh -NoProfile -File scripts/lab-env.ps1 -Dexlib2Jar
```

If a tool needs a full classpath, ask Gradle for it (`:app:dependencies --configuration <name>`) or add a small Gradle task. Never hardcode a cache hash or scan the filesystem for `*.jar`.

## 4. PowerShell rules

- Run scripts with an explicit path:
  - `pwsh -NoProfile -File .\script.ps1`
  - or `& .\script.ps1`
- Bare `& script.ps1` fails because PowerShell does not search the current directory. This is the `stop.ps1` error.
- Quote Gradle `-P...` arguments. Unquoted, PowerShell splits `-Pgpp.foo=true` into `-Pgpp` and `.foo=true`.

## 5. Linux: WSL Debian only

Anything that requires Linux runs in **WSL Debian**, not Git Bash, Cygwin or MSYS.

```powershell
wsl -d Debian --cd /home/fabio -- bash -lc 'uname -a'
```

Always pass `--cd /home/fabio` (or another readable directory). The default cwd is `/mnt/c/devsrc/...`, which is unreadable and makes WSL print a `chdir` error before the command runs.

Two non-obvious constraints:

1. **Do not inline `$VAR` in a PowerShell-to-WSL command.** PowerShell expands or empties it before WSL sees it. Write a `.sh` file and run it:
   ```powershell
   wsl -d Debian --cd /home/fabio -- bash /home/fabio/lab/script.sh
   ```
2. **`C:\devsrc` is a junction to a volume mount point.** `/mnt/c/devsrc/...` fails with `Input/output error` (drvfs EIO). Stage runtime files in the WSL home (`/home/fabio/lab/...`) or under `/mnt/c/Users/fabio/...` (readable). Keep the Windows repo as the source for docs and scripts; copy the changes into WSL when a Linux run needs them.

## 6. Android devices and emulators

```powershell
& 'C:\devbin\android-sdk\platform-tools\adb.exe' devices
& 'C:\devbin\android-sdk\emulator\emulator.exe' -list-avds
```

- The x86_64 AVD is fine for UI work, but **not** for PairIP/ARM64 native runs (ARM translation produces SIGSEGV). Use a physical ARM64 device or Genymotion ARM64 for PairIP and Alloy E2E.
- Genymotion CLI: `C:\devbin\python\bin\gmsaas.exe`. Recipes and the current lab matrix are in [`pairip/HANDOFF_2026-11-25_197500_MORPHEB.md`](pairip/HANDOFF_2026-11-25_197500_MORPHEB.md).
- Some PairIP runs pin the adb transport to `:6520` and forbid touching the physical phone; follow the handoff for that run.

### PairIP lab specifics

- Genymotion SaaS ARM64 recipes and current state: [`pairip/HANDOFF_2026-11-25_197500_MORPHEB.md`](pairip/HANDOFF_2026-11-25_197500_MORPHEB.md).
- Cuttlefish arm64 runs inside WSL Debian: build **16968706**, host tools x86_64 + arm64 images fused in `~/cf-host`, `--cpus=2`, `nice -n 19`, WebRTC/audio/vhost off. Do not poll continuously; use background watchers.
- Runtime files for the PairIP work live in `/home/fabio/lab/pairip-195444`; the Windows repo stays the source for docs and scripts.

## 7. Toolchains

All of these live under `C:\devbin` and are already on `PATH`.

### Python — uv

- `uv` → `C:\devbin\python\bin\uv.exe`
- `UV_PYTHON_INSTALL_DIR=C:\devbin\python\runtimes`
- `UV_TOOL_DIR=C:\devbin\python\tools`
- `UV_TOOL_BIN_DIR=C:\devbin\python\bin`
- `UV_CACHE_DIR=C:\devbin\python\cache`
- Installed: CPython **3.12.16**; `gmsaas` is a uv tool.
- Install Python tools with `uv tool install <tool>`; `uv tool list` shows them.
- `python` on `PATH` is the Windows Store stub. Use `uv run`, `uvx`, or `uv tool run` instead.

### Node — volta

- `volta` → `C:\devbin\volta\volta.exe`, `VOLTA_HOME=C:\devbin\volta`
- Node **26.13.1**, npm **11.20.0**, pnpm **12.21.0**
- Global packages include `opencode-ai`, `@google/gemini-cli`, `@openai/codex`, `ovsx`.

### Rust — rustup

- `rustup` / `cargo` → `C:\devbin\cargo\bin`, `RUSTUP_HOME=C:\devbin\rustup`, `CARGO_HOME=C:\devbin\cargo`
- cargo/rustc **1.100.0**; `sccache` **0.19.0** with `RUSTC_WRAPPER=sccache`, `SCCACHE_DIR=C:\devbin\cargo\sccache`
- The sccache daemon must stay alive (`SCCACHE_IDLE_TIMEOUT=0`); do not kill it. Stats: `sccache --show-stats`.

### Other tools in `C:\devbin`

`android-sdk`, `android-studio`, `cargo`, `git`, `golang`, `jadx-gui`, `jbrsdk_jcef-25`, `LLVM`, `python`, `rustup`, `scripts`, `volta`, `vscode`, `vstudio`, `vulkan-sdk`.

## 8. Local services (Windows)

- `StrixEmbed` — NSSM service serving **nomic-embed-code** at `http://127.0.0.1:8081`; currently **Running**, start type Manual/DEMAND_START. Log: `C:\devbin\strix-embed.log`. Check: `Get-Service StrixEmbed`.
- `StrixServer` — NSSM service serving **qwen3.8-27b** at `http://127.0.0.1:8080`; currently **Stopped**, start type Manual. Log: `C:\devbin\strix-service.log`.
- The `strix-embed` MCP server is **not** the service: it is a Python stdio bridge that calls port 8081. It runs on the uv tool env Python `C:\devbin\python\tools\numpy\Scripts\python.exe` (numpy 2.5.5). The two are independent.

## 9. Known failures → fixes

| Symptom | Cause | Fix |
|---|---|---|
| `& stop.ps1` → "not recognized" | PowerShell does not search the current directory | `pwsh -NoProfile -File .\stop.ps1` or `& .\stop.ps1` |
| Robolectric `ClassReader` / `NoClassDefFoundError` | Gradle running on JDK 25 | `scripts/gw.ps1` (pins JDK 21) |
| `smali-dexlib2` jar missing from `~/.gradle` | Wrong Gradle home | `C:\devsrc\_cache\gradle`; `lab-env.ps1 -Dexlib2Jar` |
| `:app:tasks` fails with Compose Preview | Plugin bug | Use the known task names above |
| `python` opens the Store | Windows Store stub on `PATH` | `uv run` / `uvx` |
| MCP `strix-embed` fails to start | wrong Python or missing numpy | `C:\devbin\python\tools\numpy\Scripts\python.exe` (uv tool env) |
| `/mnt/c/devsrc` → `Input/output error` | `C:\devsrc` is a junction to a volume mount point | Stage in `/home/fabio/lab` or `/mnt/c/Users/fabio` |
| `-P...` split into two arguments | PowerShell parsing | Quote the whole `-P...` argument |
| Gradle `Launcher JVM: 25` | Machine `JAVA_HOME` | Use `scripts/gw.ps1` |
| PairIP crash on x86_64 AVD | ARM translation is not faithful | ARM64 device / Genymotion |

## 10. Maintenance

- When a path or version changes, update this page **and** `scripts/lab-env.ps1`.
- Run the live report after toolchain upgrades: `pwsh -NoProfile -File scripts/lab-env.ps1`.
