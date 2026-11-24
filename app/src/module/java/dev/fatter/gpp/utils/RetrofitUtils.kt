package dev.fatter.gpp.utils

import dev.fatter.gpp.GrindrPlus
import dev.fatter.gpp.core.Logger
import dev.fatter.gpp.core.mapping.MappingDictionary
import dev.fatter.gpp.utils.compat.XposedHelpers.callMethod
import dev.fatter.gpp.utils.compat.XposedHelpers.getObjectField
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One intercepted HTTP service call.
 *
 * [args] are the service-method arguments (including the Kotlin continuation for
 * suspend methods), not the proxy-handler arguments.
 */
class ServiceCall(
    val proxy: Any,
    val method: Method,
    val args: Array<Any?>?,
    private val original: () -> Any?,
) {
    fun originalResult(): Any? = original()
}

fun interface ServiceInterceptor {
    fun intercept(call: ServiceCall): Any?
}

/**
 * HTTP service plumbing for the Grindr host.
 *
 * 26.16.1 and older ship Retrofit 2 (`retrofit2.Retrofit#create`,
 * `retrofit2.http.POST`, ...). 26.25.0 (197500) ships an R8-renamed
 * Retrofit fork: `o2q#a(Class)` with `jyl`/`lrd`/`lyl`/`qx8` annotations
 * and `ngb`/`mgb` as the Either result wrappers.
 *
 * The optional `http.*` pack keys select the new stack; when they are absent
 * (older packs) the legacy Retrofit names are used unchanged.
 *
 * Service creation on 197500 is eager (the DI graph builds proxies before the
 * module's hook list runs), so factory interception alone is not enough.
 * [registerServiceInterceptor] therefore hooks the proxy `InvocationHandler`
 * (`m2q#invoke`) on the new stack and wraps `Retrofit#create` on the old one.
 */
object RetrofitUtils {
    /** Sentinel returned by an interceptor that wants the original call. */
    val UNHANDLED: Any = Any()

    private val interceptors = CopyOnWriteArrayList<Pair<Class<*>, ServiceInterceptor>>()
    private val legacyWrapped = ConcurrentHashMap.newKeySet<Class<*>>()

    @Volatile
    private var invocationHookInstalled = false

    private fun optionalName(key: String): String? =
        MappingDictionary.symbol(key)?.name?.takeIf { it.isNotEmpty() }

    // Prefer mapping pack; fallbacks = 26.16.1 (179451)
    val FAIL_CLASS_NAME: String
        get() = MappingDictionary.resolve("retrofit.fail", "q84") // Fail(failValue=
    val SUCCESS_CLASS_NAME: String
        get() = MappingDictionary.resolve("retrofit.success", "r84") // Success(successValue=
    val SUCCESS_VALUE_NAME: String
        get() = MappingDictionary.resolve("retrofit.successValue", "a")
    val FAIL_VALUE_NAME: String
        get() = MappingDictionary.resolve("retrofit.failValue", "a")

    /** Legacy Retrofit 2 class on <=26.16.1. */
    const val RETROFIT_NAME = "retrofit2.Retrofit"

    /** Retrofit-like client class; 197500 maps this to `o2q`. */
    val CLIENT_CLASS_NAME: String
        get() = optionalName("http.client") ?: RETROFIT_NAME

    /** `create(Class)` on Retrofit 2; `a(Class)` on the 197500 fork. */
    val CLIENT_CREATE_METHOD: String
        get() = optionalName("http.client.createMethod") ?: "create"

    private val POST_ANNOTATIONS: Set<String>
        get() = annotationNames("http.annotation.post", "retrofit2.http.POST")
    private val GET_ANNOTATIONS: Set<String>
        get() = annotationNames("http.annotation.get", "retrofit2.http.GET")
    private val PUT_ANNOTATIONS: Set<String>
        get() = annotationNames("http.annotation.put", "retrofit2.http.PUT")
    private val DELETE_ANNOTATIONS: Set<String>
        get() = annotationNames("http.annotation.delete", "retrofit2.http.DELETE")

    private fun annotationNames(key: String, legacy: String): Set<String> =
        buildSet {
            add(legacy)
            optionalName(key)?.let(::add)
        }

    private fun annotationValue(method: Method, names: Set<String>): String? =
        method.annotations.firstNotNullOfOrNull { annotation ->
            if (annotation.annotationClass.java.name in names) {
                callMethod(annotation, "value") as? String
            } else {
                null
            }
        }

    fun findPOSTMethod(clazz: Class<*>, value: String): Method? {
        return clazz.declaredMethods.find { method ->
            annotationValue(method, POST_ANNOTATIONS) == value
        }
    }

    fun Method.isPOST(value: String): Boolean =
        annotationValue(this, POST_ANNOTATIONS) == value

    fun Method.isDELETE(value: String): Boolean =
        annotationValue(this, DELETE_ANNOTATIONS) == value

    fun Method.isGET(value: String): Boolean =
        annotationValue(this, GET_ANNOTATIONS) == value

    fun Method.isPUT(value: String): Boolean =
        annotationValue(this, PUT_ANNOTATIONS) == value

    fun Any.isFail(): Boolean {
        return javaClass.name == FAIL_CLASS_NAME
    }

    fun Any.isSuccess(): Boolean {
        return javaClass.name == SUCCESS_CLASS_NAME
    }

    fun Any.isResult(): Boolean {
        return isSuccess() || isFail()
    }

    fun Any.getSuccessValue(): Any {
        return getObjectField(this, SUCCESS_VALUE_NAME)
    }

    fun Any.getFailValue(): Any {
        return getObjectField(this, FAIL_VALUE_NAME)
    }

    fun createSuccess(value: Any): Any {
        val successClass = GrindrPlus.loadClass(SUCCESS_CLASS_NAME)
        return successClass.constructors.first().newInstance(value)
    }

    /**
     * Register a call-level interceptor for [serviceClass]. Works for proxies
     * created before module init on the 197500 stack, and via create() wrapping
     * on legacy Retrofit.
     */
    fun registerServiceInterceptor(
        serviceClass: Class<*>,
        interceptor: ServiceInterceptor,
    ) {
        interceptors.add(serviceClass to interceptor)
        Logger.i("HTTP: interceptor registered for ${serviceClass.name}")
        val invocationHandler = optionalName("http.client.invocationHandler")
        if (invocationHandler != null) {
            installInvocationHook(invocationHandler)
        } else if (legacyWrapped.add(serviceClass)) {
            hookCreate { service ->
                if (!serviceClass.isAssignableFrom(service.javaClass)) {
                    service
                } else {
                    wrapLegacyService(service, serviceClass)
                }
            }
        }
    }

    private fun wrapLegacyService(service: Any, serviceClass: Class<*>): Any {
        val originalHandler = Proxy.getInvocationHandler(service)
        return Proxy.newProxyInstance(
            service.javaClass.classLoader,
            arrayOf(serviceClass)
        ) { proxy, method, args ->
            val call = ServiceCall(proxy, method, args) {
                originalHandler.invoke(proxy, method, args)
            }
            val result = dispatch(serviceClass, call)
            if (result !== UNHANDLED) result else call.originalResult()
        }
    }

    private fun dispatch(serviceClass: Class<*>, call: ServiceCall): Any? {
        for ((registered, interceptor) in interceptors) {
            if (registered.isAssignableFrom(serviceClass)) {
                val result = interceptor.intercept(call)
                if (result !== UNHANDLED) return result
            }
        }
        return UNHANDLED
    }

    @Suppress("UNCHECKED_CAST")
    private fun installInvocationHook(handlerClass: String) {
        if (invocationHookInstalled) return
        val invokeMethod = optionalName("http.client.invokeMethod") ?: "invoke"
        val serviceClassField = optionalName("http.client.serviceClassField") ?: "b"
        GrindrPlus.loadClass(handlerClass)
            .hook(invokeMethod, HookStage.BEFORE) { param ->
                val handler = param.nullableThisObject() ?: return@hook
                val serviceClass =
                    getObjectField(handler, serviceClassField) as? Class<*> ?: return@hook
                val proxy = param.args().getOrNull(0) ?: return@hook
                val method = param.args().getOrNull(1) as? Method ?: return@hook
                if (method.declaringClass == Any::class.java) return@hook
                val args = param.args().getOrNull(2) as? Array<Any?>
                val call = ServiceCall(proxy, method, args) { param.invokeOriginal() }
                if (interceptors.any { it.first.isAssignableFrom(serviceClass) }) {
                    Logger.d("HTTP: ${serviceClass.name}#${method.name}")
                }
                val result = dispatch(serviceClass, call)
                if (result !== UNHANDLED) param.setResult(result)
            }
        invocationHookInstalled = true
        Logger.i("HTTP: invocation hook installed on $handlerClass#$invokeMethod")
    }

    /**
     * Intercept every service created by the host HTTP client.
     * [transform] returns a replacement service, or the original service.
     */
    fun hookCreate(transform: (Any) -> Any?) {
        GrindrPlus.loadClass(CLIENT_CLASS_NAME)
            .hook(CLIENT_CREATE_METHOD, HookStage.AFTER) { param ->
                val service = param.getResult()
                if (service != null) {
                    transform(service)?.let { param.setResult(it) }
                }
            }
    }

    fun createServiceProxy(
        originalService: Any,
        serviceClass: Class<*>,
        blacklist: Array<String> = emptyArray()
    ): Any {
        val invocationHandler = Proxy.getInvocationHandler(originalService)
        val successConstructor =
            GrindrPlus.loadClass(SUCCESS_CLASS_NAME).constructors.firstOrNull()
        return Proxy.newProxyInstance(
            originalService.javaClass.classLoader,
            arrayOf(serviceClass)
        ) { proxy, method, args ->
            if (successConstructor != null && (blacklist.isEmpty() || method.name in blacklist)) {
                successConstructor.newInstance(Unit)
            } else {
                invocationHandler.invoke(proxy, method, args)
            }
        }
    }

    /**
     * The HTTP methods are suspend funs (use continuations) and therefore will sometimes
     * return COROUTINE_SUSPENDED constant instead of the actual result. Be sure to check
     * if the returned value actually is a result and if not, just return it early.
     * Hint: if (!result.isResult()) return result
     */
    fun hookService(
        serviceClass: Class<*>,
        invoke: (originalHandler: InvocationHandler, proxy: Any, method: Method, args: Array<Any?>) -> Any?
    ) {
        hookCreate { service ->
            if (!serviceClass.isAssignableFrom(service.javaClass)) {
                service
            } else {
                val invocationHandler = Proxy.getInvocationHandler(service)
                Proxy.newProxyInstance(
                    service.javaClass.classLoader,
                    arrayOf(serviceClass)
                ) { proxy, method, args ->
                    invoke(invocationHandler, proxy, method, args)
                }
            }
        }
    }
}
