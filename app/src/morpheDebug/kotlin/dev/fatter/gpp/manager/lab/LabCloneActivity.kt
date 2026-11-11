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
        val outDir = (getExternalFilesDir(null) ?: filesDir).let { File(it, "lab-gplay") }
        outDir.mkdirs()
        val logFile = File(outDir, "$label-clone.log")
        logFile.writeText("")

        val print: Print = { line ->
            Log.i(TAG, line)
            logFile.appendText(line + "\n")
        }

        val bundle = File(bundlePath)
        val mod = File(modPath)
        print(
            "CLONE_START bundle=${bundle.absolutePath} (${bundle.length()}B) " +
                "mod=${mod.absolutePath} (${mod.length()}B) " +
                "package=${Installation.PRODUCT_CLONE_PACKAGE} injectDex=$injectDex " +
                "debuggable=$debuggable"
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
    }
}
