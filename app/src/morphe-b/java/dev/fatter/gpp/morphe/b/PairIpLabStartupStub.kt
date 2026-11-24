package dev.fatter.gpp.morphe.b

import java.io.File

/**
 * LAB ONLY — Kareem/Picarica PairIP startup diagnostic.
 *
 * Rewrites `com.pairip.StartupLauncher.launch()` to `return-void` so the startup VM
 * program is not executed. Everything else stays real: `VMRunner`, `libpairipcore.so`,
 * and the existing `SignatureCheck` / `LicenseClient` integrity stubs.
 *
 * This is a diagnostic, not a product bypass. It is **off by default**; product
 * callers must use [PairIpStaticDecrypt.apply] without the lab flag.
 *
 * Enable it in a lab Manager build with:
 * ```
 * .\gradlew.bat :app:assembleMorpheDebug "-Pgpp.pairipLabStubStartupLauncher=true"
 * ```
 * (JDK 21 / `C:\devbin\android-studio\jbr`). See
 * `docs/lab/pairip/LAB_STARTUP_STUB.md`.
 */
object PairIpLabStartupStub {
    const val GRADLE_PROPERTY = "gpp.pairipLabStubStartupLauncher"

    /**
     * Runs the normal Morphe B PairIP pipeline plus the lab-only `StartupLauncher`
     * stub. Use only from a lab harness or a build with [GRADLE_PROPERTY] enabled.
     */
    fun apply(inputApks: List<File>, print: Print): PairIpDecryptReport =
        PairIpStaticDecrypt.apply(inputApks, print, stubStartupLauncher = true)
}
