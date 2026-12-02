package dev.fatter.gpp.manager.vector

import android.content.Context
import dev.fatter.gpp.core.DeliveryChannel
import dev.fatter.gpp.core.LogSource
import dev.fatter.gpp.core.Logger

/**
 * Reflection façade so Morphe Manager compiles without alloy-only libxposed/service.
 *
 * The alloy bridge is a Kotlin `object`, so its members are instance methods on
 * the `INSTANCE` singleton — not Java statics. Invoking them with a `null`
 * receiver fails with "null receiver"; read the `INSTANCE` field and invoke on
 * it instead.
 */
object VectorFrameworkFacade {
    private const val BRIDGE = "dev.fatter.gpp.manager.vector.VectorFrameworkBridge"

    private fun bridgeClass(): Class<*> = Class.forName(BRIDGE)

    private fun bridgeInstance(): Any {
        val clazz = bridgeClass()
        return clazz.getField("INSTANCE").get(null)
            ?: error("VectorFrameworkBridge.INSTANCE is null")
    }

    fun start(context: Context) {
        if (!DeliveryChannel.current.isRootedModule) return
        runCatching {
            val instance = bridgeInstance()
            instance.javaClass.getMethod("start", Context::class.java)
                .invoke(instance, context)
        }.onFailure {
            Logger.w("VectorFrameworkBridge.start: ${it.message}", LogSource.MANAGER)
        }
    }

    fun statusLine(): String {
        if (!DeliveryChannel.current.isRootedModule) return ""
        return runCatching {
            val instance = bridgeInstance()
            instance.javaClass.getMethod("getStatusLine").invoke(instance) as String
        }.getOrDefault("Vector: unavailable")
    }

    fun isConnected(): Boolean {
        if (!DeliveryChannel.current.isRootedModule) return false
        return runCatching {
            val instance = bridgeInstance()
            instance.javaClass.getMethod("isConnected").invoke(instance) as Boolean
        }.getOrDefault(false)
    }

    fun requestCodeHotReload(onResult: (Boolean, String) -> Unit) {
        if (!DeliveryChannel.current.isRootedModule) {
            onResult(false, "Alloy only")
            return
        }
        runCatching {
            val instance = bridgeInstance()
            val method = instance.javaClass.methods.first {
                it.name == "requestCodeHotReload"
            }
            method.invoke(instance, onResult)
        }.onFailure {
            onResult(false, it.message ?: "hot-reload unavailable")
        }
    }

    fun putRemoteBoolean(key: String, value: Boolean): Boolean {
        if (!DeliveryChannel.current.isRootedModule) return false
        return runCatching {
            val instance = bridgeInstance()
            instance.javaClass.getMethod(
                "putRemoteBoolean",
                String::class.java,
                Boolean::class.javaPrimitiveType,
            ).invoke(instance, key, value) as Boolean
        }.getOrDefault(false)
    }

    /** Read a string published by the Alloy module (e.g. PairIP engine status). */
    fun getRemoteString(key: String): String? {
        if (!DeliveryChannel.current.isRootedModule) return null
        return runCatching {
            val instance = bridgeInstance()
            instance.javaClass.getMethod("getRemoteString", String::class.java)
                .invoke(instance, key) as String?
        }.getOrNull()
    }
}
