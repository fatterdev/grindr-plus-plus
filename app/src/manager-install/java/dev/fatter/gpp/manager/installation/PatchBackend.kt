package dev.fatter.gpp.manager.installation

import dev.fatter.gpp.manager.installation.steps.Print

import android.content.Context
import java.io.File

/**
 * Morphe A seam: turn input Grindr APKs + module into patched artifacts ready for session install.
 *
 * Default implementation is [LSPatchIntegratedBackend] (`-l 2` integrated embed).
 */
interface PatchBackend {
    suspend fun patch(
        context: Context,
        inputApks: List<File>,
        outputDir: File,
        modFile: File,
        keyStore: File,
        keyStorePassword: String,
        keyAlias: String,
        keyPassword: String,
        customMapsApiKey: String?,
        embedModule: Boolean,
        /** LSPatch `--injectdex`: keep the original DEX in the wrapper APK (lab-only). */
        injectDex: Boolean = false,
        print: Print,
    )
}
