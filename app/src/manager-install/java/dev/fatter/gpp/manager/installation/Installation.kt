package dev.fatter.gpp.manager.installation

import android.content.Context
import android.widget.Toast
import dev.fatter.gpp.manager.ManagerBridge
import dev.fatter.gpp.manager.installation.steps.ApplyMorpheBStep
import dev.fatter.gpp.manager.installation.steps.CheckStorageSpaceStep
import dev.fatter.gpp.manager.installation.steps.CleanupIntermediatesStep
import dev.fatter.gpp.manager.installation.steps.CloneGrindrStep
import dev.fatter.gpp.manager.installation.steps.DownloadBundleStep
import dev.fatter.gpp.manager.installation.steps.DownloadStep
import dev.fatter.gpp.manager.installation.steps.ExportInstalledGrindrStep
import dev.fatter.gpp.manager.installation.steps.ExtractBundleStep
import dev.fatter.gpp.manager.installation.steps.InjectCloneIconStep
import dev.fatter.gpp.manager.installation.steps.InstallApkStep
import dev.fatter.gpp.manager.installation.steps.PatchApkStep
import dev.fatter.gpp.manager.installation.steps.PlayGrindrDownloadStep
import dev.fatter.gpp.manager.installation.steps.Print
import dev.fatter.gpp.manager.installation.steps.SignClonedGrindrApk
import dev.fatter.gpp.manager.installation.steps.Step
import dev.fatter.gpp.manager.utils.KeyStoreUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.system.measureTimeMillis

/**
 * Morphe install orchestrator.
 *
 * Primary product path [createOrUpdateGrindrPlus]: export Play-installed Grindr →
 * clone as [PRODUCT_CLONE_PACKAGE] / [PRODUCT_CLONE_LABEL] → inject brand icon →
 * LSPatch embed → session install.
 */
class Installation(
    private val context: Context,
    val version: String,
    private val modUrl: String,
    private val mapsApiKey: String?,
    /** Host version selected in the Install screen; null means "installed host". */
    private val grindrVersionCode: Long? = null,
) {
    private val keyStoreUtils = KeyStoreUtils(context)
    private val folder = context.getExternalFilesDir(null)
        ?: throw IOException("External files directory not available")
    private val unzipFolder = File(folder, "splitApks/").also { it.mkdirs() }
    private val outputDir = File(folder, "LSPatchOutput/").also { it.mkdirs() }
    private val modFile = File(folder, "mod-$version.zip")
    private val bundleFile = File(folder, "grindr-${grindrVersionCode ?: version}.zip")

    private val installStep = InstallApkStep(outputDir)

    companion object {
        /** Stable product clone package (coexists with stock Play Grindr). */
        const val PRODUCT_CLONE_PACKAGE = "com.grindrapp.android.plus"

        /** Launcher label for the patched clone. */
        const val PRODUCT_CLONE_LABEL = "Grindr++"
    }

    /**
     * Create or update the Grindr++ clone from the device's Play-installed Grindr.
     */
    suspend fun createOrUpdateGrindrPlus(print: Print) = performOperation(
        steps = listOf(
            CheckStorageSpaceStep(folder),
            ExportInstalledGrindrStep(bundleFile),
            DownloadStep(modFile, modUrl, "mod"),
            ExtractBundleStep(bundleFile, unzipFolder),
            CloneGrindrStep(
                folder = unzipFolder,
                packageName = PRODUCT_CLONE_PACKAGE,
                appName = PRODUCT_CLONE_LABEL,
                debuggable = false,
            ),
            InjectCloneIconStep(unzipFolder),
            ApplyMorpheBStep(unzipFolder),
            SignClonedGrindrApk(keyStoreUtils, unzipFolder),
            PatchApkStep(
                unzipFolder,
                outputDir,
                modFile,
                keyStoreUtils.keyStore,
                mapsApiKey,
                embedLSPatch = true,
            ),
            CleanupIntermediatesStep(unzipFolder, bundleFile),
            installStep,
        ),
        operationName = "grindr_plus_from_installed",
        print = print,
    )

    /**
     * Create/update Grindr++ from a specific host version.
     *
     * The APK comes from Aurora/Play or from a server-provided URL; the patch
     * is the same slim embed used by the installed-host path. This is the
     * fallback for devices whose installed Grindr has no working patch.
     */
    suspend fun createFromVersion(
        versionCode: Long,
        source: DownloadSource,
        apkUrl: String?,
        print: Print,
    ) = performOperation(
        steps = listOf(
            CheckStorageSpaceStep(folder),
            when (source) {
                DownloadSource.AURORA -> PlayGrindrDownloadStep(
                    bundleFile = bundleFile,
                    targetVersionCode = versionCode,
                )
                DownloadSource.URL -> DownloadBundleStep(
                    bundleFile = bundleFile,
                    url = apkUrl ?: throw IOException("Missing APK URL for Grindr $versionCode"),
                )
                DownloadSource.UNAVAILABLE -> throw IOException(
                    "Grindr $versionCode has no download source",
                )
            },
            DownloadStep(modFile, modUrl, "mod"),
            ExtractBundleStep(bundleFile, unzipFolder),
            CloneGrindrStep(
                folder = unzipFolder,
                packageName = PRODUCT_CLONE_PACKAGE,
                appName = PRODUCT_CLONE_LABEL,
                debuggable = false,
            ),
            InjectCloneIconStep(unzipFolder),
            ApplyMorpheBStep(unzipFolder),
            SignClonedGrindrApk(keyStoreUtils, unzipFolder),
            PatchApkStep(
                unzipFolder,
                outputDir,
                modFile,
                keyStoreUtils.keyStore,
                mapsApiKey,
                embedLSPatch = true,
            ),
            CleanupIntermediatesStep(unzipFolder, bundleFile),
            installStep,
        ),
        operationName = "grindr_plus_from_version_$versionCode",
        print = print,
    )

    /**
     * LAB ONLY — build the Grindr++ clone from an already downloaded Play bundle
     * (base + splits) and a local mod APK, instead of exporting the installed host
     * or downloading the mod. Not referenced by any product flow.
     *
     * Mirrors [createOrUpdateGrindrPlus] after the bundle/mod are available:
     * extract → clone → icon → Morphe B → sign → LSPatch embed → session install.
     */
    suspend fun installLabBundleAsClone(
        sourceBundle: File,
        sourceMod: File,
        injectDex: Boolean = false,
        debuggable: Boolean = false,
        embedLSPatch: Boolean = true,
        packageName: String = PRODUCT_CLONE_PACKAGE,
        appName: String = PRODUCT_CLONE_LABEL,
        // LAB ONLY: PairIP 197500 clone test; product clones keep `true`.
        extractNativeLibs: Boolean = true,
        skipInstall: Boolean = false,
        print: Print,
    ) = performOperation(
        steps = buildList {
            add(CheckStorageSpaceStep(folder))
            add(ExtractBundleStep(sourceBundle, unzipFolder))
            add(
                CloneGrindrStep(
                    folder = unzipFolder,
                    packageName = packageName,
                    appName = appName,
                    debuggable = debuggable,
                    extractNativeLibs = extractNativeLibs,
                ),
            )
            add(InjectCloneIconStep(unzipFolder))
            add(ApplyMorpheBStep(unzipFolder))
            add(SignClonedGrindrApk(keyStoreUtils, unzipFolder))
            add(
                PatchApkStep(
                    unzipFolder,
                    outputDir,
                    sourceMod,
                    keyStoreUtils.keyStore,
                    mapsApiKey,
                    embedLSPatch = embedLSPatch,
                    injectDex = injectDex,
                ),
            )
            // LAB ONLY: keep the signed output in LSPatchOutput for `adb install-multiple`
            // (the on-device session installer needs user confirmation).
            if (!skipInstall) add(installStep)
        },
        operationName = "lab_clone_from_bundle",
        print = print,
    )

    /** Offline fallback: local Grindr bundle zip + local mod zip (same-package patch). */
    suspend fun installCustom(
        bundleFile: File,
        modFile: File,
        print: Print,
    ) = performOperation(
        steps = listOf(
            CheckStorageSpaceStep(folder),
            ExtractBundleStep(bundleFile, unzipFolder),
            PatchApkStep(unzipFolder, outputDir, modFile, keyStoreUtils.keyStore, mapsApiKey),
            InstallApkStep(outputDir),
        ),
        operationName = "custom_install",
        print = print,
    )

    suspend fun performOperation(
        steps: List<Step>,
        operationName: String,
        onSuccess: suspend () -> Unit = {},
        print: Print,
    ) = try {
        withContext(Dispatchers.IO) {
            ManagerBridge.plausible?.pageView("app://grindrmod/$operationName")

            val time = measureTimeMillis {
                for (step in steps) {
                    print("Executing step: ${step.name}")

                    val time = measureTimeMillis {
                        step.execute(context, print)
                    }

                    print("Step ${step.name} completed in ${time / 1000} seconds")
                }
            }

            ManagerBridge.plausible?.event(
                "${operationName}_success",
                "app://grindrmod/${operationName}_success",
                props = mapOf("time" to time),
            )

            onSuccess()
        }
    } catch (e: CancellationException) {
        print("$operationName was cancelled")
        showToast("$operationName was cancelled")
        ManagerBridge.plausible?.event(
            "${operationName}_cancelled",
            "app://grindrmod/${operationName}_cancelled",
        )
        throw e
    } catch (e: Exception) {
        val errorMsg = "$operationName failed: ${e.localizedMessage}"
        ManagerBridge.plausible?.event(
            "${operationName}_failed",
            "app://grindrmod/${operationName}_failure",
            props = mapOf("error" to e.message),
        )
        print(errorMsg)
        showToast(errorMsg)
        cleanupOnFailure()
        throw e
    }

    private fun cleanupOnFailure() {
        try {
            unzipFolder.listFiles()?.forEach { it.delete() }
            outputDir.listFiles()?.forEach { it.delete() }

            if (bundleFile.exists() && bundleFile.length() <= 100) bundleFile.delete()
            if (modFile.exists() && modFile.length() <= 100) modFile.delete()
        } catch (_: Exception) {
        }
    }

    fun showToast(message: String) {
        CoroutineScope(Dispatchers.Main).launch {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
}
