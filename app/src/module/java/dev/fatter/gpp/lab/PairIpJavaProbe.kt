package dev.fatter.gpp.lab

import android.content.pm.PackageInfo
import android.util.Log
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.compat.XposedHelpers
import dev.fatter.gpp.utils.hook

private const val TAG = "GppPairIpProbe"

/**
 * LAB ONLY - logs Java PackageManager / Signature reads made during PairIP startup.
 *
 * The PairIP native VM assembles JNI names at runtime, so static string search cannot
 * tell whether it reads the APK signature through Java. This probe answers that
 * question on a re-signed clone: install it before `AppComponentFactory.<clinit>` and
 * look for `getPackageInfo` / `Signature.*` lines in logcat before the VM crash.
 *
 * No behavior change: hooks only log.
 */
fun installPairIpJavaProbe(classLoader: ClassLoader, packageName: String) {
    Log.i(TAG, "install pkg=$packageName")

    runCatching {
        val apm = XposedHelpers.findClass("android.app.ApplicationPackageManager", classLoader)
        apm.declaredMethods.filter { it.name == "getPackageInfo" }.forEach { method ->
            Log.i(TAG, "hook getPackageInfo ${method.parameterTypes.joinToString { it.simpleName }}")
            method.hook(HookStage.BEFORE) { param ->
                val arg0 = param.args().getOrNull(0)
                if (arg0 is String && arg0.contains("grindr")) {
                    Log.i(TAG, "getPackageInfo($arg0, ${param.args().getOrNull(1)})")
                }
            }
            method.hook(HookStage.AFTER) { param ->
                val info = param.getResult() as? PackageInfo ?: return@hook
                if (info.packageName.contains("grindr")) {
                    Log.i(
                        TAG,
                        "getPackageInfo -> ${info.packageName} sigs=${info.signatures?.size ?: 0}",
                    )
                }
            }
        }
    }.onFailure { Log.e(TAG, "apm hook failed: ${it.message}") }

    runCatching {
        val signature = XposedHelpers.findClass("android.content.pm.Signature", classLoader)
        signature.declaredMethods
            .filter { it.name == "toByteArray" || it.name == "toCharsString" }
            .forEach { method ->
                Log.i(TAG, "hook Signature.${method.name}")
                method.hook(HookStage.BEFORE) { Log.i(TAG, "Signature.${method.name}") }
            }
    }.onFailure { Log.e(TAG, "signature hook failed: ${it.message}") }

    // The VM may key its table on the package name. Log the first few reads only.
    val packageNameReads = java.util.concurrent.atomic.AtomicInteger(0)
    listOf("android.content.ContextWrapper", "android.app.ContextImpl").forEach { className ->
        runCatching {
            val clazz = XposedHelpers.findClass(className, classLoader)
            clazz.declaredMethods.filter { it.name == "getPackageName" }.forEach { method ->
                Log.i(TAG, "hook $className.getPackageName")
                method.hook(HookStage.AFTER) { param ->
                    if (packageNameReads.incrementAndGet() <= 20) {
                        Log.i(TAG, "$className.getPackageName -> ${param.getResult()}")
                    }
                }
            }
        }.onFailure { Log.e(TAG, "$className hook failed: ${it.message}") }
    }
}
