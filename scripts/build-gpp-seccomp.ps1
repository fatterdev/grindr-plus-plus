# Build the lab-only PairIP seccomp supervisor (arm64-v8a).
#
# The module ships a prebuilt app/src/main/jniLibs/arm64-v8a/libgpp_pairip_seccomp.so
# and copies it out of the module APK at runtime (GppXposedModule). Rebuild it
# with the newest installed NDK:
#
#   pwsh -NoProfile -File scripts/build-gpp-seccomp.ps1
#   pwsh -NoProfile -File scripts/build-gpp-seccomp.ps1 -Ndk C:\path\to\ndk
param(
    [string]$Ndk = "",
    [string]$Api = "26",
    # LAB ONLY: include the pre-5.0 SIGSYS trap backend (kernel 4.4/4.9).
    # Product builds keep it off (kernel >= 5 only, ADR 0011).
    [switch]$Pre5Trap
)

$ErrorActionPreference = "Stop"

$repo = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($Ndk)) {
    $sdk = $env:ANDROID_SDK_ROOT
    if ([string]::IsNullOrWhiteSpace($sdk)) { $sdk = $env:ANDROID_HOME }
    if ([string]::IsNullOrWhiteSpace($sdk)) { $sdk = "C:\devbin\android-sdk" }
    $ndkRoot = Join-Path $sdk "ndk"
    if (-not (Test-Path $ndkRoot)) { throw "NDK root not found: $ndkRoot" }
    $Ndk = Get-ChildItem $ndkRoot -Directory |
        Sort-Object { [version]$_.Name } |
        Select-Object -Last 1 -ExpandProperty FullName
}

$clang = Join-Path $Ndk "toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android$Api-clang.cmd"
if (-not (Test-Path $clang)) { throw "clang wrapper not found: $clang" }

$src = Join-Path $repo "app\src\main\cpp\gpp_pairip_seccomp.c"
$outDir = Join-Path $repo "app\src\main\jniLibs\arm64-v8a"
$out = Join-Path $outDir "libgpp_pairip_seccomp.so"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

& $clang -O2 -fPIC -shared -Wall -Wextra -Wno-unused-parameter `
    -Wno-unused-function `
    -ffunction-sections -fdata-sections '-Wl,--gc-sections' `
    "-DGPP_ENABLE_PRE_5_TRAP=$(if ($Pre5Trap) { 1 } else { 0 })" `
    -o $out $src -llog
if ($LASTEXITCODE -ne 0) {
    throw "clang failed with exit code $LASTEXITCODE"
}

Get-Item $out | Select-Object FullName, Length, LastWriteTime
