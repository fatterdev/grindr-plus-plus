package dev.fatter.gpp.lab

import android.util.Log
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.compat.XposedHelpers
import dev.fatter.gpp.utils.hook

private const val TAG = "GppImgLyBypass"

/**
 * LAB ONLY - skip the IMG.LY PhotoEditor SDK auto-init on the package-renamed clone.
 *
 * `ly.img.android.IMGLYAutoInit.onCreate` validates the PESDK license against the
 * app's bundle identifier and throws `AuthorizationException` for
 * `com.grindrapp.android.plus`. The provider is not needed for the Grindr core flow;
 * returning `true` lets the app boot. Photo editing may be unavailable in the lab.
 */
fun installImgLyBypass(classLoader: ClassLoader) {
    runCatching {
        val clazz = XposedHelpers.findClass("ly.img.android.IMGLYAutoInit", classLoader)
        clazz.hook("onCreate", HookStage.BEFORE) { param -> param.setResult(true) }
        Log.i(TAG, "IMGLYAutoInit.onCreate stubbed")
    }.onFailure { Log.w(TAG, "IMGLY hook failed: ${it.message}") }
}
