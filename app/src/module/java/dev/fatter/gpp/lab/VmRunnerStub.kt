package dev.fatter.gpp.lab

import android.util.Log
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.compat.XposedHelpers
import dev.fatter.gpp.utils.hook

private const val TAG = "GppVmRunnerStub"

/**
 * LAB ONLY - make every `VMRunner.invoke` return null.
 *
 * The startup stub only covers `StartupLauncher.launch`. Other app paths call
 * `VMRunner.invoke` for PairIP-virtualized code; on a re-signed clone the VM's
 * APK-identity check faults at `libpairipcore+0x6ef60`/`+0x44964`. With the string
 * seeds in place, stubbing the remaining VM calls tests whether the core flow can
 * boot without VM-decrypted feature code.
 */
fun installPairIpVmRunnerStub(classLoader: ClassLoader) {
    runCatching {
        val clazz = XposedHelpers.findClass("com.pairip.VMRunner", classLoader)
        clazz.declaredMethods
            .filter { it.name == "invoke" }
            .forEach { method ->
                method.hook(HookStage.BEFORE) { param -> param.setResult(null) }
                Log.i(TAG, "VMRunner.invoke stubbed")
            }
    }.onFailure { Log.w(TAG, "VMRunner stub failed: ${it.message}") }
}
