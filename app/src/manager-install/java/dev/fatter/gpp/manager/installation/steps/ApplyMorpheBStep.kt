package dev.fatter.gpp.manager.installation.steps

import android.content.Context
import dev.fatter.gpp.BuildConfig
import dev.fatter.gpp.morphe.b.MorpheBPatchEngine
import java.io.File

/**
 * Applies the Morphe B static DEX marker before the clone is signed.
 *
 * LSPatch reads the input APK signature; mutating a signed APK first makes it fail with
 * `get original signature failed`. Running B here keeps the signed inputs valid for Morphe A.
 */
class ApplyMorpheBStep(
    private val unzipFolder: File,
) : BaseStep() {

    override val name = "Applying Morphe B static patch"

    override suspend fun doExecute(context: Context, print: Print) {
        val apks = unzipFolder.listFiles()
            ?.filter { it.name.endsWith(".apk") && it.exists() && it.length() > 0 }
            .orEmpty()
        if (apks.isEmpty()) {
            print("Morphe B: no APK files, skipping")
            return
        }

        try {
            val labStubStartupLauncher = BuildConfig.PAIRIP_LAB_STUB_STARTUP_LAUNCHER
            val labSkipIntegrityStubs = BuildConfig.PAIRIP_LAB_SKIP_INTEGRITY_STUBS
            val labDeVirtualize = BuildConfig.PAIRIP_LAB_DE_VIRTUALIZE
            if (labStubStartupLauncher) {
                print("Morphe B PairIP LAB: StartupLauncher.launch stub enabled")
            }
            if (labSkipIntegrityStubs) {
                print("Morphe B PairIP LAB: DEX integrity stubs disabled")
            }
            if (labDeVirtualize) {
                print("Morphe B PairIP LAB: onCreate super de-virtualize enabled")
            }
            MorpheBPatchEngine(
                labStubStartupLauncher = labStubStartupLauncher,
                labSkipIntegrityStubs = labSkipIntegrityStubs,
                labDeVirtualizeLifecycle = labDeVirtualize,
            ).apply(apks, print)
        } catch (t: Throwable) {
            print("Morphe B failed (continuing with Morphe A only): ${t.message}")
        }
    }
}
