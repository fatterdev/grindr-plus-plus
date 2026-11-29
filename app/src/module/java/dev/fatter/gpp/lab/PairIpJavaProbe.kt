package dev.fatter.gpp.lab

import android.content.pm.ApplicationInfo
import android.content.pm.InstallSourceInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.util.Log
import dev.fatter.gpp.core.Constants.GRINDR_PACKAGE_NAME
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.compat.XposedHelpers
import dev.fatter.gpp.utils.hook
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "GppPairIpProbe"

/**
 * LAB ONLY - logs Java PackageManager / Signature reads made during PairIP startup.
 *
 * The PairIP native VM assembles JNI names at runtime, so static string search cannot
 * tell whether it reads the APK signature through Java. This probe answers that
 * question on a re-signed clone: install it before `AppComponentFactory.<clinit>` and
 * look for `getPackageInfo` / `Signature.*` lines in logcat before the VM crash.
 *
 * No behavior change: hooks only log (except the native-caller package-name spoof).
 */
fun installPairIpJavaProbe(classLoader: ClassLoader, packageName: String) {
    Log.i(TAG, "install pkg=$packageName")

    fun callerStack(): String = Thread.currentThread().stackTrace
        .drop(1)
        .take(6)
        .joinToString(" <- ") { "${it.className}.${it.methodName}" }

    /**
     * True when the hooked Java method was entered from native code: the only frames
     * below the libxposed/Vector hook trampoline are the hook framework itself.
     */
    fun nativeCaller(): Boolean {
        val frames = Thread.currentThread().stackTrace
        val vector = frames.indexOfFirst {
            it.className.startsWith("org.matrix.vector.impl.hooks.VectorNativeHooker")
        }
        val caller = if (vector >= 0) {
            frames.drop(vector + 1)
        } else {
            val hooker = frames.indexOfFirst {
                it.className.startsWith("dev.fatter.gpp.utils.Hooker")
            }
            if (hooker >= 0) frames.drop(hooker + 1) else frames.drop(1)
        }
        return caller.isEmpty()
    }

    fun describe(result: Any?): String = when (result) {
        is PackageInfo ->
            "PackageInfo(pkg=${result.packageName}, vc=${result.versionCode}, " +
                "sigs=${result.signatures?.size ?: 0}, signing=${result.signingInfo != null})"
        is ApplicationInfo ->
            "ApplicationInfo(pkg=${result.packageName}, src=${result.sourceDir})"
        is InstallSourceInfo ->
            "InstallSourceInfo(installer=${result.installingPackageName})"
        else -> result?.javaClass?.name ?: "null"
    }

    runCatching {
        val apm = XposedHelpers.findClass("android.app.ApplicationPackageManager", classLoader)
        apm.declaredMethods.filter { it.name == "getPackageInfo" }.forEach { method ->
            Log.i(TAG, "hook getPackageInfo ${method.parameterTypes.joinToString { it.simpleName }}")
            method.hook(HookStage.BEFORE) { param ->
                val arg0 = param.args().getOrNull(0)
                if (arg0 is String && arg0.contains("grindr")) {
                    Log.i(
                        TAG,
                        "getPackageInfo($arg0, ${param.args().getOrNull(1)}) " +
                            "native=${nativeCaller()} caller=${callerStack()}",
                    )
                }
            }
            method.hook(HookStage.AFTER) { param ->
                val info = param.getResult() as? PackageInfo ?: return@hook
                if (info.packageName.contains("grindr")) {
                    Log.i(
                        TAG,
                        "getPackageInfo -> ${info.packageName} sigs=${info.signatures?.size ?: 0} " +
                            "native=${nativeCaller()}",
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
                method.hook(HookStage.BEFORE) {
                    Log.i(
                        TAG,
                        "Signature.${method.name} native=${nativeCaller()} caller=${callerStack()}",
                    )
                }
            }
    }.onFailure { Log.e(TAG, "signature hook failed: ${it.message}") }

    // Binder-level PackageManager reads. ApplicationPackageManager delegates here;
    // a native/JNI VM can also call the proxy directly, bypassing the Java wrappers.
    val binderReads = AtomicInteger(0)
    runCatching {
        val proxy = XposedHelpers.findClass(
            "android.content.pm.IPackageManager\$Stub\$Proxy",
            classLoader,
        )
        val names = setOf(
            "getPackageInfo",
            "getPackageInfoVersioned",
            "getPackageInfoAsUser",
            "getInstalledPackages",
            "getApplicationInfo",
            "getInstallSourceInfo",
            "checkSignatures",
        )
        proxy.declaredMethods.filter { it.name in names }.forEach { method ->
            Log.i(
                TAG,
                "hook IPackageManager.${method.name}(" +
                    method.parameterTypes.joinToString { it.simpleName } + ")",
            )
            method.hook(HookStage.AFTER) { param ->
                val native = nativeCaller()
                val args = param.args().joinToString { it?.toString() ?: "null" }
                val interesting = native ||
                    param.args().any { it is String && it.contains("grindr") }
                if (native) {
                    when (val res = param.getResult()) {
                        is PackageInfo -> {
                            res.packageName = STOCK_PACKAGE
                            res.signatures = arrayOf(Signature(stockDer))
                            res.applicationInfo?.packageName = STOCK_PACKAGE
                            res.applicationInfo?.sourceDir = STOCK_BASE_APK_PATH
                            res.applicationInfo?.publicSourceDir = STOCK_BASE_APK_PATH
                            param.setResult(res)
                            Log.i(TAG, "spoofed PackageInfo -> stock")
                        }
                        is ApplicationInfo -> {
                            res.packageName = STOCK_PACKAGE
                            res.sourceDir = STOCK_BASE_APK_PATH
                            res.publicSourceDir = STOCK_BASE_APK_PATH
                            param.setResult(res)
                            Log.i(TAG, "spoofed ApplicationInfo -> stock")
                        }
                        is InstallSourceInfo -> {
                            setField(res, "mInstallingPackageName", STOCK_INSTALLER)
                            setField(res, "mInitiatingPackageName", STOCK_INSTALLER)
                            setField(res, "mOriginatingPackageName", null)
                            param.setResult(res)
                            Log.i(TAG, "spoofed InstallSourceInfo -> stock")
                        }
                    }
                }
                if (interesting && binderReads.incrementAndGet() <= 80) {
                    Log.i(
                        TAG,
                        "IPackageManager.${method.name} native=$native " +
                            "args=[$args] -> ${describe(param.getResult())}",
                    )
                }
            }
        }
    }.onFailure { Log.w(TAG, "IPackageManager hook failed: ${it.message}") }

    // The VM may key its table on the package name. Log the first few reads only.
    val packageNameReads = AtomicInteger(0)
    listOf("android.content.ContextWrapper", "android.app.ContextImpl").forEach { className ->
        runCatching {
            val clazz = XposedHelpers.findClass(className, classLoader)
            clazz.declaredMethods.filter { it.name == "getPackageName" }.forEach { method ->
                Log.i(TAG, "hook $className.getPackageName")
                method.hook(HookStage.AFTER) { param ->
                    if (nativeCaller()) {
                        // A JNI caller (PairIP's native VM) has no Java frame above
                        // the hook; give it the stock package identity.
                        param.setResult(GRINDR_PACKAGE_NAME)
                        Log.i(
                            TAG,
                            "$className.getPackageName native -> $GRINDR_PACKAGE_NAME",
                        )
                    } else if (packageNameReads.incrementAndGet() <= 20) {
                        Log.i(
                            TAG,
                            "$className.getPackageName -> ${param.getResult()} " +
                                "caller=${callerStack()}",
                        )
                    }
                }
            }
        }.onFailure { Log.e(TAG, "$className hook failed: ${it.message}") }
    }
}

private val stockDer: ByteArray by lazy {
    android.util.Base64.decode(STOCK_CERT_B64, android.util.Base64.DEFAULT)
}

private fun setField(obj: Any, name: String, value: Any?) {
    var c: Class<*>? = obj.javaClass
    while (c != null) {
        try {
            val f = c.getDeclaredField(name)
            f.isAccessible = true
            f.set(obj, value)
            return
        } catch (_: NoSuchFieldException) {
        }
        c = c.superclass
    }
}
