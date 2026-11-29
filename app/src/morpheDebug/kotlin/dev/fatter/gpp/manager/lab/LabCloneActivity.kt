package dev.fatter.gpp.manager.lab

import android.app.Activity
import android.os.Bundle
import android.util.Log
import dev.fatter.gpp.manager.installation.Installation
import dev.fatter.gpp.manager.installation.steps.Print
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * LAB ONLY — debug (`morpheDebug`) builds, never shipped.
 *
 * Builds `com.grindrapp.android.plus` from a Play bundle that was already downloaded by
 * [GplayProbeActivity], without exporting or replacing the installed stock Grindr.
 * Uses the product clone pipeline (extract → clone → icon → Morphe B → sign → LSPatch
 * embed → session install). Not referenced by any product flow.
 *
 * Usage (bundle/mod must be readable by this app; push under its files dir):
 *   adb shell am start -n dev.fatter.gpp.morphe/dev.fatter.gpp.manager.lab.LabCloneActivity \
 *     --es bundle /data/data/dev.fatter.gpp.morphe/files/lab-gplay/gplay-187695.zip \
 *     --es mod /data/data/dev.fatter.gpp.morphe/files/lab-gplay/embed-debug.apk \
 *     --es label gplay-187695 [--ez inject_dex true] [--ez debuggable true]
 *
 * `inject_dex` adds LSPatch `--injectdex` (original DEX kept in the wrapper APK);
 * `debuggable` marks the cloned manifest debuggable before LSPatch, which rewrites
 * the final value. Both are lab-only; product installs leave them false.
 */
class LabCloneActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val bundlePath = intent.getStringExtra(EXTRA_BUNDLE)
        val modPath = intent.getStringExtra(EXTRA_MOD)
        if (bundlePath.isNullOrBlank() || modPath.isNullOrBlank()) {
            Log.e(TAG, "CLONE_RESULT=FAILURE missing bundle/mod extra")
            finish()
            return
        }

        val label = intent.getStringExtra(EXTRA_LABEL) ?: "lab-clone"
        val injectDex = intent.getBooleanExtra(EXTRA_INJECT_DEX, false)
        val debuggable = intent.getBooleanExtra(EXTRA_DEBUGGABLE, false)
        val embedLspatch = intent.getBooleanExtra(EXTRA_EMBED_LSPATCH, true)
        // LAB ONLY: PairIP 197500 clone test; product clones keep `true`.
        val extractNativeLibs = intent.getBooleanExtra(EXTRA_EXTRACT_NATIVE_LIBS, true)
        // LAB ONLY: keep the stock package name (`com.grindrapp.android`) to test
        // whether PairIP's native VM keys on the clone package/path. Defaults to
        // the product clone package.
        val packageName = intent.getStringExtra(EXTRA_PACKAGE)
            ?: Installation.PRODUCT_CLONE_PACKAGE
        val appName = intent.getStringExtra(EXTRA_APP_NAME)
            ?: Installation.PRODUCT_CLONE_LABEL
        // LAB ONLY: skip the on-device session install (user confirmation) and
        // pull the signed APKs from LSPatchOutput instead.
        val skipInstall = intent.getBooleanExtra(EXTRA_SKIP_INSTALL, false)
        val packSource = intent.getStringExtra(EXTRA_PACK_SOURCE)
        val outDir = (getExternalFilesDir(null) ?: filesDir).let { File(it, "lab-gplay") }
        outDir.mkdirs()
        val logFile = File(outDir, "$label-clone.log")
        logFile.writeText("")

        val print: Print = { line ->
            Log.i(TAG, line)
            logFile.appendText(line + "\n")
        }

        // LAB ONLY: adb-created dirs under /sdcard/Android/data are shell-owned and
        // unreadable to the app. Copy the PairIP decrypt pack from a world-readable
        // staging dir (e.g. /data/local/tmp/gpp-pack) as the app itself.
        if (!packSource.isNullOrBlank()) {
            runCatching {
                val dest = File(
                    getExternalFilesDir(null) ?: filesDir,
                    "pairip-decrypt/197500",
                )
                dest.mkdirs()
                val copied = File(packSource).listFiles().orEmpty().mapNotNull { src ->
                    if (!src.isFile) return@mapNotNull null
                    src.copyTo(File(dest, src.name), overwrite = true)
                    src.name
                }
                print("CLONE_PACK copied=${copied.joinToString(",")} dest=${dest.absolutePath}")
            }.onFailure {
                print("CLONE_PACK failed: ${it.javaClass.name}: ${it.message}")
            }
        }

        val bundle = File(bundlePath)
        val mod = File(modPath)
        print(
            "CLONE_START bundle=${bundle.absolutePath} (${bundle.length()}B) " +
                "mod=${mod.absolutePath} (${mod.length()}B) " +
                "package=$packageName injectDex=$injectDex " +
                "debuggable=$debuggable extractNativeLibs=$extractNativeLibs"
        )

        scope.launch {
            val success = try {
                Installation(
                    context = this@LabCloneActivity,
                    version = label,
                    modUrl = "",
                    mapsApiKey = null,
                ).installLabBundleAsClone(
                    bundle,
                    mod,
                    injectDex = injectDex,
                    debuggable = debuggable,
                    embedLSPatch = embedLspatch,
                    packageName = packageName,
                    appName = appName,
                    extractNativeLibs = extractNativeLibs,
                    skipInstall = skipInstall,
                    print = print,
                )
                true
            } catch (t: Throwable) {
                print("CLONE_EXCEPTION ${t.javaClass.name}: ${t.message}")
                false
            }
            print(if (success) "CLONE_RESULT=SUCCESS" else "CLONE_RESULT=FAILURE")
            runOnUiThread { finish() }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GppLabClone"
        const val EXTRA_BUNDLE = "bundle"
        const val EXTRA_MOD = "mod"
        const val EXTRA_LABEL = "label"
        const val EXTRA_INJECT_DEX = "inject_dex"
        const val EXTRA_DEBUGGABLE = "debuggable"
        const val EXTRA_EMBED_LSPATCH = "embed_lspatch"
        /** LAB ONLY: PairIP 197500 clone test (`false` = map libs from the split APK). */
        const val EXTRA_EXTRACT_NATIVE_LIBS = "extract_native_libs"
        /** LAB ONLY: override the clone package (e.g. `com.grindrapp.android`). */
        const val EXTRA_PACKAGE = "package"
        /** LAB ONLY: override the clone app label. */
        const val EXTRA_APP_NAME = "app_name"
        /** LAB ONLY: build + sign but skip the on-device session install. */
        const val EXTRA_SKIP_INSTALL = "skip_install"
        /** LAB ONLY: dir copied to `<external files>/pairip-decrypt/197500` as the app. */
        const val EXTRA_PACK_SOURCE = "pack"
    }
}
