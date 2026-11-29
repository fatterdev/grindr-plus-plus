package dev.fatter.gpp.lab

import android.content.Context
import android.os.Bundle
import android.util.Log
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.compat.XposedHelpers
import dev.fatter.gpp.utils.hook
import java.lang.reflect.Method
import java.security.PublicKey

private const val TAG = "GppPairIpFix"

/**
 * LAB ONLY (197500 Morphe B E2E): runtime port of the four `pairipfix` hook groups.
 *
 * Source: https://github.com/ahmedmani/pairipfix (LSPosed) — hooks are applied only
 * when `com.pairip.VMRunner` exists. Unlike the DEX stubs in
 * [dev.fatter.gpp.morphe.b.PairIpStaticDecrypt] these hooks leave the clone DEX
 * byte-identical to stock, so they can be tested as the *only* PairIP change.
 *
 * 1. SignatureCheck  — `verifyIntegrity(Context)` no-op, `verifySignatureMatches(String)` → true
 * 2. LicenseClient   — `initializeLicenseCheck()` no-op, `performLocalInstallerCheck()` → true,
 *                      `licenseCheckState = FULL_CHECK_OK`
 * 3. LicenseActivity — closeApp / exitApp / showErrorDialog / showPaywallAndCloseApp /
 *                      logAndShowErrorDialog(String[, Exception]) no-op
 * 4. LicenseResponse — `LicenseResponseHelper.validateResponse(Bundle, String)` no-op,
 *                      `getRepeatedCheckMetadata(Bundle)` → null,
 *                      `verifySignature(String, String, String, PublicKey)` no-op
 *
 * 197500 has no `com.pairip.licensecheck3` package and no `ResponseValidator` class;
 * those prior-art branches are logged as absent instead of failing.
 *
 * No native patch, no DEX patch, no string seeds: this is the clean A/B against the
 * native `libpairipcore` VM loop. Soft-fail per group; returns the applied group count.
 */
fun installPairIpFixHooks(classLoader: ClassLoader, packageName: String): Int {
    val vmRunner = XposedHelpers.findClassIfExists("com.pairip.VMRunner", classLoader)
    if (vmRunner == null) {
        Log.i(TAG, "com.pairip.VMRunner absent, skip pkg=$packageName")
        return 0
    }
    Log.i(TAG, "install pkg=$packageName")

    val groups = listOf(
        "SignatureCheck" to ::installSignatureBypass,
        "LicenseClient" to ::installLicenseClientBypass,
        "LicenseActivity" to ::installLicenseActivityBypass,
        "LicenseResponse" to ::installLicenseResponseBypass,
    )
    var applied = 0
    for ((name, group) in groups) {
        val ok = runCatching { group(classLoader) }.getOrElse { error ->
            Log.w(TAG, "$name failed: ${error.message ?: error.javaClass.simpleName}")
            false
        }
        if (ok) applied++
        Log.i(TAG, "$name ${if (ok) "applied" else "not applied"}")
    }
    Log.i(TAG, "pairipfix groups applied=$applied/${groups.size}")
    return applied
}

// 1. pairipfix SignatureBypass.
private fun installSignatureBypass(classLoader: ClassLoader): Boolean {
    val owner = "com.pairip.SignatureCheck"
    var applied = false
    applied = hookVoid(classLoader, owner, "verifyIntegrity", Context::class.java) || applied
    applied = hookConstant(
        classLoader,
        owner,
        "verifySignatureMatches",
        true,
        String::class.java,
    ) || applied
    return applied
}

// 2. pairipfix LicenseClientBypass.
private fun installLicenseClientBypass(classLoader: ClassLoader): Boolean {
    val owner = "com.pairip.licensecheck.LicenseClient"
    var applied = false
    applied = hookVoid(classLoader, owner, "initializeLicenseCheck") || applied
    applied = hookConstant(
        classLoader,
        owner,
        "performLocalInstallerCheck",
        true,
    ) || applied
    applied = setFullCheckOk(classLoader, owner) || applied
    // 197500 has no licensecheck3 package; keep the prior-art probe for other builds.
    applied = hookVoid(
        classLoader,
        "com.pairip.licensecheck3.LicenseClientV3",
        "processResponse",
        Int::class.javaPrimitiveType!!,
        Bundle::class.java,
    ) || applied
    return applied
}

// 3. pairipfix LicenseActivityBypass.
private fun installLicenseActivityBypass(classLoader: ClassLoader): Boolean {
    val owner = "com.pairip.licensecheck.LicenseActivity"
    var applied = false
    applied = hookVoid(classLoader, owner, "closeApp") || applied
    applied = hookVoid(classLoader, owner, "exitApp") || applied
    applied = hookVoid(classLoader, owner, "showErrorDialog") || applied
    applied = hookVoid(classLoader, owner, "showPaywallAndCloseApp") || applied
    applied = hookVoid(classLoader, owner, "logAndShowErrorDialog", String::class.java) || applied
    applied = hookVoid(
        classLoader,
        owner,
        "logAndShowErrorDialog",
        String::class.java,
        Exception::class.java,
    ) || applied
    return applied
}

// 4. pairipfix LicenseResponseBypass.
private fun installLicenseResponseBypass(classLoader: ClassLoader): Boolean {
    val helper = "com.pairip.licensecheck.LicenseResponseHelper"
    var applied = false
    applied = hookVoid(
        classLoader,
        helper,
        "validateResponse",
        Bundle::class.java,
        String::class.java,
    ) || applied
    applied = hookConstant(
        classLoader,
        helper,
        "getRepeatedCheckMetadata",
        null,
        Bundle::class.java,
    ) || applied
    applied = hookVoid(
        classLoader,
        helper,
        "verifySignature",
        String::class.java,
        String::class.java,
        String::class.java,
        PublicKey::class.java,
    ) || applied
    // Absent in 197500; prior-art guard for older PairIP builds.
    applied = hookVoid(
        classLoader,
        "com.pairip.licensecheck.ResponseValidator",
        "validateResponse",
        Bundle::class.java,
        String::class.java,
    ) || applied
    applied = hookVoid(
        classLoader,
        "com.pairip.licensecheck.ResponseValidator",
        "verifySignature",
        String::class.java,
        String::class.java,
        String::class.java,
        PublicKey::class.java,
    ) || applied
    applied = hookVoid(
        classLoader,
        "com.pairip.licensecheck3.ResponseValidator",
        "validateResponse",
        Bundle::class.java,
        String::class.java,
    ) || applied
    return applied
}

private fun findMethods(
    classLoader: ClassLoader,
    owner: String,
    methodName: String,
    vararg parameterTypes: Class<*>,
): List<Method> {
    val clazz = XposedHelpers.findClassIfExists(owner, classLoader) ?: run {
        Log.i(TAG, "$owner absent")
        return emptyList()
    }
    return XposedHelpers.findMethodsByExactName(clazz, methodName)
        .filter { it.parameterTypes.contentEquals(parameterTypes) }
        .also { methods ->
            if (methods.isEmpty()) {
                Log.i(
                    TAG,
                    "$owner#$methodName(${parameterTypes.joinToString { it.simpleName }}) absent",
                )
            }
        }
}

/** `XC_MethodReplacement.DO_NOTHING`: skip the original and return null. */
private fun hookVoid(
    classLoader: ClassLoader,
    owner: String,
    methodName: String,
    vararg parameterTypes: Class<*>,
): Boolean {
    val methods = findMethods(classLoader, owner, methodName, *parameterTypes)
    methods.forEach { method ->
        method.hook(HookStage.BEFORE) { param -> param.setResult(null) }
    }
    return methods.isNotEmpty()
}

/** `XC_MethodReplacement.returnConstant(value)`. */
private fun hookConstant(
    classLoader: ClassLoader,
    owner: String,
    methodName: String,
    value: Any?,
    vararg parameterTypes: Class<*>,
): Boolean {
    val methods = findMethods(classLoader, owner, methodName, *parameterTypes)
    methods.forEach { method ->
        method.hook(HookStage.BEFORE) { param -> param.setResult(value) }
    }
    return methods.isNotEmpty()
}

/**
 * Sets `LicenseClient.licenseCheckState = LicenseClient$LicenseCheckState.FULL_CHECK_OK`
 * (the stock Play-licensed state) before `attachBaseContext` runs.
 */
private fun setFullCheckOk(classLoader: ClassLoader, owner: String): Boolean = runCatching {
    val stateClass = XposedHelpers.findClass(
        "$owner\$LicenseCheckState",
        classLoader,
    )
    val fullCheckOk = XposedHelpers.getStaticObjectField(stateClass, "FULL_CHECK_OK")
    val licenseClient = XposedHelpers.findClass(owner, classLoader)
    XposedHelpers.setStaticObjectField(licenseClient, "licenseCheckState", fullCheckOk)
    Log.i(TAG, "licenseCheckState=FULL_CHECK_OK ($fullCheckOk)")
    true
}.getOrElse { error ->
    Log.w(TAG, "licenseCheckState set failed: ${error.message ?: error.javaClass.simpleName}")
    false
}
