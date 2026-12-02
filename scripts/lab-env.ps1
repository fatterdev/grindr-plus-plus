# Live lab environment report for Grindr++.
#
# Purpose: answer "where is X / which version / which JDK / which device"
# without searching the filesystem or the Gradle caches.
#
# Usage:
#   pwsh -NoProfile -File scripts/lab-env.ps1            # human report
#   pwsh -NoProfile -File scripts/lab-env.ps1 -Json      # machine-readable
#   pwsh -NoProfile -File scripts/lab-env.ps1 -Dexlib2Jar # print only the jar path
#   pwsh -NoProfile -File scripts/lab-env.ps1 -NoDevices # skip adb/emulator probes

[CmdletBinding()]
param(
    [switch]$Json,
    [switch]$Dexlib2Jar,
    [switch]$NoDevices
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot

function Get-JavaVersion([string]$javaHomePath) {
    if (-not $javaHomePath) { return $null }
    $release = Join-Path $javaHomePath 'release'
    if (Test-Path $release) {
        $match = Select-String -Path $release -Pattern '^JAVA_VERSION="?([^"]+)"?' | Select-Object -First 1
        if ($match) { return $match.Matches[0].Groups[1].Value }
    }
    return $null
}

function Get-CommandPath([string]$name) {
    $cmd = Get-Command $name -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    return $null
}

function Get-ToolVersion([string]$exe, [string[]]$arguments) {
    if (-not $exe) { return $null }
    try {
        $output = & $exe @arguments 2>&1 | Select-Object -First 1
        return ($output -as [string]).Trim()
    } catch {
        return $null
    }
}

# --- Java ---------------------------------------------------------------
$machineJavaHome = [Environment]::GetEnvironmentVariable('JAVA_HOME', 'Machine')
$processJavaHome = $env:JAVA_HOME
$labJavaHome = $env:GPP_JAVA_HOME
if (-not $labJavaHome) {
    $jbr = 'C:\devbin\android-studio\jbr'
    if (Test-Path (Join-Path $jbr 'bin\java.exe')) { $labJavaHome = $jbr }
}

# --- Gradle -------------------------------------------------------------
$wrapperProps = Join-Path $repoRoot 'gradle\wrapper\gradle-wrapper.properties'
$gradleVersion = $null
if (Test-Path $wrapperProps) {
    $urlLine = Select-String -Path $wrapperProps -Pattern '^distributionUrl=' | Select-Object -First 1
    if ($urlLine -and $urlLine.Line -match 'gradle-([0-9][0-9.]*)-') { $gradleVersion = $Matches[1] }
}

$gradleHome = $env:GRADLE_USER_HOME
$gradleHomeSource = 'process'
if (-not $gradleHome) {
    $gradleHome = [Environment]::GetEnvironmentVariable('GRADLE_USER_HOME', 'Machine')
    $gradleHomeSource = 'machine'
}
if (-not $gradleHome) {
    $gradleHome = Join-Path $env:USERPROFILE '.gradle'
    $gradleHomeSource = 'default (~/.gradle)'
}

# dexlib2 version comes from the version catalog, never from a cache scan.
$catalog = Join-Path $repoRoot 'gradle\libs.versions.toml'
$dexlibVersion = $null
if (Test-Path $catalog) {
    $match = Select-String -Path $catalog -Pattern '^\s*smaliDexlib2\s*=\s*"([^"]+)"' | Select-Object -First 1
    if ($match) { $dexlibVersion = $match.Matches[0].Groups[1].Value }
}

$dexlibJar = $null
if ($dexlibVersion) {
    $versionDir = Join-Path $gradleHome "caches\modules-2\files-2.1\com.android.tools.smali\smali-dexlib2\$dexlibVersion"
    if (Test-Path $versionDir) {
        $dexlibJar = Get-ChildItem $versionDir -Recurse -Filter "smali-dexlib2-$dexlibVersion.jar" |
            Select-Object -First 1 -ExpandProperty FullName
    }
}
if (-not $dexlibJar) {
    $anyDir = Join-Path $gradleHome 'caches\modules-2\files-2.1\com.android.tools.smali\smali-dexlib2'
    if (Test-Path $anyDir) {
        $dexlibJar = Get-ChildItem $anyDir -Recurse -Filter 'smali-dexlib2-*.jar' -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending | Select-Object -First 1 -ExpandProperty FullName
    }
}

if ($Dexlib2Jar) {
    if (-not $dexlibJar) {
        Write-Error "smali-dexlib2 jar not found under $gradleHome. Run a Gradle build once (scripts/gw.ps1) so Gradle resolves it."
        exit 1
    }
    Write-Output $dexlibJar
    exit 0
}

# --- Android SDK / devices ---------------------------------------------
$sdk = $null
$localProps = Join-Path $repoRoot 'local.properties'
if (Test-Path $localProps) {
    $sdkLine = Select-String -Path $localProps -Pattern '^\s*sdk\.dir\s*=' | Select-Object -First 1
    if ($sdkLine) {
        $raw = ($sdkLine.Line -split '=', 2)[1].Trim()
        $sdk = $raw.Replace('\:', ':').Replace('\\', '\')
    }
}
if (-not $sdk) { $sdk = 'C:\devbin\android-sdk' }

$adb = Join-Path $sdk 'platform-tools\adb.exe'
$emulator = Join-Path $sdk 'emulator\emulator.exe'
$devices = @()
$avds = @()
if (-not $NoDevices) {
    if (Test-Path $adb) {
        $devices = & $adb devices 2>$null |
            Select-Object -Skip 1 |
            Where-Object { $_ -match '\s+device\s*$' } |
            ForEach-Object { ($_ -split '\s+')[0] }
    }
    if (Test-Path $emulator) {
        $avds = & $emulator -list-avds 2>$null
    }
}

# --- Toolchains ---------------------------------------------------------
$uv = Get-CommandPath 'uv'
$volta = Get-CommandPath 'volta'
$node = Get-CommandPath 'node'
$npm = Get-CommandPath 'npm'
$rustup = Get-CommandPath 'rustup'
$cargo = Get-CommandPath 'cargo'
$rustc = Get-CommandPath 'rustc'
$sccache = Get-CommandPath 'sccache'
$gmsaas = Get-CommandPath 'gmsaas'
$git = Get-CommandPath 'git'
$jadx = 'C:\devbin\jadx-gui\bin\jadx.bat'
$pythonOnPath = Get-CommandPath 'python'

$wslDistros = @()
try {
    # wsl.exe writes UTF-16LE when redirected; strip the NUL bytes.
    $wslDistros = @(
        & wsl.exe -l -q 2>$null |
            ForEach-Object { ($_ -replace "`0", '').Trim() } |
            Where-Object { $_ }
    )
} catch {
    $wslDistros = @()
}

$localServices = @()
foreach ($serviceName in 'StrixEmbed', 'StrixServer') {
    $svc = Get-Service -Name $serviceName -ErrorAction SilentlyContinue
    if ($svc) {
        $localServices += [pscustomobject]@{
            name = $svc.Name
            status = $svc.Status.ToString()
            startType = $svc.StartType.ToString()
        }
    }
}

$mcpPython = 'C:\devbin\python\tools\numpy\Scripts\python.exe'
$mcpScript = 'C:\Users\fabio\.config\opencode\mcp\strix-embed-mcp.py'

$report = [ordered]@{
    repo = $repoRoot
    shell = [ordered]@{
        pwsh = $PSVersionTable.PSVersion.ToString()
        pwshHome = $PSHOME
    }
    java = [ordered]@{
        machineJavaHome = $machineJavaHome
        machineJavaVersion = Get-JavaVersion $machineJavaHome
        processJavaHome = $processJavaHome
        processJavaVersion = Get-JavaVersion $processJavaHome
        labJavaHome = $labJavaHome
        labJavaVersion = Get-JavaVersion $labJavaHome
        warning = if ($processJavaHome -and (Get-JavaVersion $processJavaHome) -match '^2[5-9]') {
            'JAVA_HOME is JDK 25+; Robolectric fails. Use scripts/gw.ps1 (pins the lab JDK 21).'
        } else { $null }
    }
    gradle = [ordered]@{
        wrapperVersion = $gradleVersion
        gradleUserHome = $gradleHome
        gradleUserHomeSource = $gradleHomeSource
        gradleUserHomeExists = Test-Path $gradleHome
        dexlib2Version = $dexlibVersion
        dexlib2Jar = $dexlibJar
    }
    android = [ordered]@{
        sdk = $sdk
        sdkExists = Test-Path $sdk
        adb = $adb
        adbExists = Test-Path $adb
        devices = @($devices)
        avds = @($avds)
    }
    linux = [ordered]@{
        wslDistros = @($wslDistros)
        note = 'Use wsl -d Debian --cd /home/fabio -- ...; /mnt/c/devsrc is unreadable (junction to a volume mount point).'
    }
    services = @($localServices)
    mcp = [ordered]@{
        strixEmbedPython = $mcpPython
        strixEmbedPythonExists = Test-Path $mcpPython
        strixEmbedNumpy = Get-ToolVersion $mcpPython @('-c', 'import numpy; print(numpy.__version__)')
        strixEmbedScript = $mcpScript
        strixEmbedScriptExists = Test-Path $mcpScript
    }
    toolchains = [ordered]@{
        uv = [ordered]@{
            path = $uv
            version = Get-ToolVersion $uv @('--version')
            pythonInstallDir = [Environment]::GetEnvironmentVariable('UV_PYTHON_INSTALL_DIR', 'Machine')
            toolDir = [Environment]::GetEnvironmentVariable('UV_TOOL_DIR', 'Machine')
            toolBinDir = [Environment]::GetEnvironmentVariable('UV_TOOL_BIN_DIR', 'Machine')
            note = 'Use uv/uvx/uv run. The python.exe on PATH is the Windows Store stub.'
        }
        volta = [ordered]@{
            path = $volta
            version = Get-ToolVersion $volta @('--version')
            home = [Environment]::GetEnvironmentVariable('VOLTA_HOME', 'Machine')
            node = Get-ToolVersion $node @('--version')
            npm = Get-ToolVersion $npm @('--version')
        }
        rust = [ordered]@{
            rustup = $rustup
            rustupVersion = Get-ToolVersion $rustup @('--version')
            cargo = $cargo
            cargoVersion = Get-ToolVersion $cargo @('--version')
            rustc = $rustc
            rustcVersion = Get-ToolVersion $rustc @('--version')
            rustupHome = [Environment]::GetEnvironmentVariable('RUSTUP_HOME', 'Machine')
            cargoHome = [Environment]::GetEnvironmentVariable('CARGO_HOME', 'Machine')
            sccache = $sccache
            sccacheVersion = Get-ToolVersion $sccache @('--version')
            rustcWrapper = [Environment]::GetEnvironmentVariable('RUSTC_WRAPPER', 'Machine')
        }
        gmsaas = [ordered]@{
            path = $gmsaas
            version = Get-ToolVersion $gmsaas @('--version')
        }
        git = [ordered]@{
            path = $git
            version = Get-ToolVersion $git @('--version')
        }
        jadx = [ordered]@{
            path = $jadx
            exists = Test-Path $jadx
        }
        pythonOnPath = [ordered]@{
            path = $pythonOnPath
            note = 'Not a usable Python. Use uv.'
        }
    }
    commands = [ordered]@{
        report = 'pwsh -NoProfile -File scripts/lab-env.ps1'
        json = 'pwsh -NoProfile -File scripts/lab-env.ps1 -Json'
        dexlib2Jar = 'pwsh -NoProfile -File scripts/lab-env.ps1 -Dexlib2Jar'
        buildMorphe = 'pwsh -NoProfile -File scripts/gw.ps1 :app:assembleMorpheDebug'
        buildAlloy = 'pwsh -NoProfile -File scripts/gw.ps1 :app:assembleAlloyDebug'
        testMorphe = 'pwsh -NoProfile -File scripts/gw.ps1 :app:testMorpheDebugUnitTest'
        labPairIpBuild = 'pwsh -NoProfile -File scripts/gw.ps1 :app:assembleMorpheDebug "-Pgpp.pairipLabStubStartupLauncher=true"'
        wsl = 'wsl -d Debian --cd /home/fabio -- bash -lc ''uname -a'''
    }
}

if ($Json) {
    $report | ConvertTo-Json -Depth 8
    exit 0
}

function Get-Status([bool]$ok) {
    if ($ok) { '[ok]' } else { '[MISSING]' }
}

Write-Output "Grindr++ lab environment (live)"
Write-Output "Repo: $repoRoot"
Write-Output "Shell: PowerShell $($PSVersionTable.PSVersion) ($PSHOME)"
Write-Output ''
Write-Output 'Java'
Write-Output "  Machine JAVA_HOME : $machineJavaHome ($(Get-JavaVersion $machineJavaHome))"
Write-Output "  Current JAVA_HOME : $processJavaHome ($(Get-JavaVersion $processJavaHome))"
Write-Output "  Lab JDK (gw.ps1)  : $labJavaHome ($(Get-JavaVersion $labJavaHome))"
if ($report.java.warning) { Write-Output "  WARNING: $($report.java.warning)" }
Write-Output ''
Write-Output 'Gradle'
Write-Output "  Wrapper           : $gradleVersion"
Write-Output "  GRADLE_USER_HOME  : $gradleHome (source: $gradleHomeSource) $(Get-Status (Test-Path $gradleHome))"
Write-Output "  dexlib2 (catalog) : $dexlibVersion"
Write-Output "  dexlib2 jar       : $(if ($dexlibJar) { $dexlibJar } else { '(not resolved yet; run a Gradle build)' })"
Write-Output ''
Write-Output 'Android'
Write-Output "  SDK               : $sdk $(Get-Status (Test-Path $sdk))"
Write-Output "  adb               : $adb $(Get-Status (Test-Path $adb))"
Write-Output "  Devices           : $(if ($devices.Count) { $devices -join ', ' } else { '(none)' })"
Write-Output "  AVDs              : $(if ($avds.Count) { $avds -join ', ' } else { '(none)' })"
Write-Output ''
Write-Output 'Linux'
Write-Output "  WSL distros       : $(if ($wslDistros.Count) { $wslDistros -join ', ' } else { '(none)' })"
Write-Output "  Rule              : wsl -d Debian --cd /home/fabio -- ... (/mnt/c/devsrc is unreadable)"
Write-Output ''
Write-Output 'Local services'
if ($localServices.Count) {
    foreach ($svc in $localServices) {
        Write-Output ("  {0,-16} {1} ({2})" -f $svc.name, $svc.status, $svc.startType)
    }
} else {
    Write-Output '  (StrixEmbed / StrixServer not installed)'
}
Write-Output ''
Write-Output 'MCP bridge'
Write-Output "  strix-embed python : $mcpPython $(Get-Status (Test-Path $mcpPython)) numpy $(Get-ToolVersion $mcpPython @('-c', 'import numpy; print(numpy.__version__)'))"
Write-Output "  strix-embed script : $mcpScript $(Get-Status (Test-Path $mcpScript))"
Write-Output ''
Write-Output 'Toolchains (prefer C:\devbin)'
Write-Output "  uv                : $uv ($(Get-ToolVersion $uv @('--version')))"
Write-Output "  volta             : $volta ($(Get-ToolVersion $volta @('--version')))"
Write-Output "  node / npm        : $node / $npm ($(Get-ToolVersion $node @('--version')) / $(Get-ToolVersion $npm @('--version')))"
Write-Output "  rustup            : $rustup ($(Get-ToolVersion $rustup @('--version')))"
Write-Output "  cargo / rustc     : $(Get-ToolVersion $cargo @('--version')) / $(Get-ToolVersion $rustc @('--version'))"
Write-Output "  sccache           : $sccache ($(Get-ToolVersion $sccache @('--version')))"
Write-Output "  gmsaas            : $gmsaas ($(Get-ToolVersion $gmsaas @('--version')))"
Write-Output "  git               : $git ($(Get-ToolVersion $git @('--version')))"
Write-Output "  jadx              : $jadx $(Get-Status (Test-Path $jadx))"
Write-Output "  python on PATH    : $pythonOnPath (Store stub; use uv)"
Write-Output ''
Write-Output 'Canonical commands'
foreach ($entry in $report.commands.GetEnumerator()) {
    Write-Output ("  {0,-16} {1}" -f $entry.Key, $entry.Value)
}

