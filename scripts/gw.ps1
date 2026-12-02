# Gradle wrapper pinned to the lab toolchain.
#
# Why this exists:
#   The machine-wide JAVA_HOME points at JBR 25, which breaks Robolectric
#   (ClassReader / NoClassDefFoundError). This wrapper forces the lab JDK 21
#   and the lab GRADLE_USER_HOME, then forwards every argument untouched.
#
# Usage:
#   pwsh -NoProfile -File scripts/gw.ps1 :app:assembleMorpheDebug
#   pwsh -NoProfile -File scripts/gw.ps1 :app:testMorpheDebugUnitTest
#   pwsh -NoProfile -File scripts/gw.ps1 :app:assembleMorpheDebug "-Pgpp.pairipLabStubStartupLauncher=true"
#
# Override the JDK with GPP_JAVA_HOME (path to a JDK home).
# Note: quote -P... arguments; unquoted, PowerShell splits them.

$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot
$gradlew = Join-Path $repoRoot 'gradlew.bat'
if (-not (Test-Path $gradlew)) {
    throw "gradlew.bat not found at $gradlew"
}

$javaHome = $env:GPP_JAVA_HOME
if (-not $javaHome) {
    $jbr = 'C:\devbin\android-studio\jbr'
    if (Test-Path (Join-Path $jbr 'bin\java.exe')) {
        $javaHome = $jbr
    }
}

if ($javaHome) {
    if (-not (Test-Path (Join-Path $javaHome 'bin\java.exe'))) {
        throw "JAVA_HOME candidate has no bin\java.exe: $javaHome"
    }
    $env:JAVA_HOME = (Resolve-Path $javaHome).Path
} else {
    Write-Warning "Lab JDK 21 not found (C:\devbin\android-studio\jbr); using current JAVA_HOME='$env:JAVA_HOME'. JDK 25 breaks Robolectric."
}

if (-not $env:GRADLE_USER_HOME) {
    $labGradleHome = 'C:\devsrc\_cache\gradle'
    if (Test-Path $labGradleHome) {
        $env:GRADLE_USER_HOME = $labGradleHome
    }
}

& $gradlew @args
exit $LASTEXITCODE
