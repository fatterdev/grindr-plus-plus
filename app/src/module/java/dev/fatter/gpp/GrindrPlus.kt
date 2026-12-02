package dev.fatter.gpp

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import dev.fatter.gpp.alloy.AlloyDexKit
import dev.fatter.gpp.bridge.BridgeAccess
import dev.fatter.gpp.bridge.BridgeClient
import dev.fatter.gpp.core.AnonymousTelemetry
import dev.fatter.gpp.core.Config
import dev.fatter.gpp.core.Constants
import dev.fatter.gpp.core.DeliveryChannel
import dev.fatter.gpp.core.EventManager
import dev.fatter.gpp.core.InstanceManager
import dev.fatter.gpp.core.Logger
import dev.fatter.gpp.core.LogSource
import dev.fatter.gpp.core.NetworkRepository
import dev.fatter.gpp.core.TaskScheduler
import dev.fatter.gpp.core.Utils
import dev.fatter.gpp.core.Utils.handleImports
import dev.fatter.gpp.core.http.Client
import dev.fatter.gpp.core.http.Interceptor
import dev.fatter.gpp.core.mapping.MappingDictionary
import dev.fatter.gpp.debug.AgentDebugLog
import dev.fatter.gpp.lab.GridLab
import dev.fatter.gpp.hooks.MapTeleport
import dev.fatter.gpp.persistence.GPDatabase
import dev.fatter.gpp.ui.DialogManager
import dev.fatter.gpp.utils.HookManager
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.PCHIP
import dev.fatter.gpp.utils.TaskManager
import dev.fatter.gpp.utils.hookConstructor
import dalvik.system.DexClassLoader
import dev.fatter.gpp.utils.compat.XposedHelpers.callMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.lang.ref.WeakReference

@SuppressLint("StaticFieldLeak")
object GrindrPlus {
    lateinit var context: Context
        private set
    lateinit var classLoader: ClassLoader
        private set
    lateinit var database: GPDatabase
        private set
    lateinit var bridgeClient: BridgeClient
        internal set
    lateinit var instanceManager: InstanceManager
        private set
    lateinit var httpClient: Client
        private set
    lateinit var packageName: String
        private set

    lateinit var hookManager: HookManager

    var shouldTriggerAntiblock = true
    var blockCaller: String = ""
    var isImportingSomething = false
    var myProfileId: String = ""

    private var isInitialized = false
    private var isMainInitialized = false
    private var isInstanceManagerInitialized = false

    var spline = PCHIP(Constants.DEFAULT_SPLINE_POINTS)

    val currentActivity: Activity?
        get() = currentActivityRef?.get()

    // Core class names: prefer active mapping pack; fallback literals = Grindr 26.16.1 (179451).
    // JADX puts default-package R8 classes under "defpackage" in sources; runtime names are short DEX names.
    internal val userAgent: String
        get() = MappingDictionary.resolve("core.userAgent", "lrc") // search for 'grindr3/'
    internal val userSession: String
        get() = MappingDictionary.resolve("core.userSession", "atc") // implements UserSession
    private val deviceInfo: String
        get() = MappingDictionary.resolve("core.deviceInfo", "wh3")
    internal val grindrLocationProvider: String
        get() = MappingDictionary.resolve("core.grindrLocationProvider", "sw5")
    // Was ServerDrivenCascadeRepo. On 26.16.1 cascade data layer is default-package us1.
    internal val serverDrivenCascadeRepo: String
        get() = MappingDictionary.resolve("core.serverDrivenCascadeRepo", "us1")
    internal val ageVerificationActivity: String
        get() = MappingDictionary.resolve(
            "core.ageVerificationActivity",
            "com.grindrapp.android.ageverification.presentation.ui.AgeVerificationActivity"
        )
    internal val browseExploreActivity: String
        get() = MappingDictionary.resolve(
            "core.browseExploreActivity",
            "com.grindrapp.android.ui.browse.BrowseExploreMapActivity"
        )
    internal val serverNotification: String
        get() = MappingDictionary.resolve(
            "core.serverNotification",
            "com.grindrapp.android.network.websocket.model.WebSocketNotification\$ServerNotification"
        )

    private val ioScope = CoroutineScope(Dispatchers.IO)
    private val taskScheduer = TaskScheduler(ioScope)
    internal val taskManager = TaskManager(taskScheduer)
    private var currentActivityRef: WeakReference<Activity>? = null

    private val splineDataEndpoint = Constants.SPLINE_DATA_ENDPOINT

    val serverNotifications = EventManager.serverNotifications

    fun init(modulePath: String, application: Application) {

        if (isInitialized) {
            Logger.d("Grindr++ already initialized, skipping", LogSource.MODULE)
            return
        }

        setupCrashLogging()

        this.context = application
        this.bridgeClient = BridgeClient(context)
        BridgeAccess.client = this.bridgeClient

        Logger.initialize(context, bridgeClient, true)
        Logger.i("Initializing Grindr++...", LogSource.MODULE)

        val versionCode = installedVersionCode(application)
        val hasPack = loadMappingPack(modulePath, application, versionCode)

        // Pack presence only — never abort init for an unknown / new Grindr versionCode.
        DialogManager.checkPackPresence(hasPack, versionCode.toLong())

        // #region agent log
        AgentDebugLog.log(
            hypothesisId = "H2",
            location = "GrindrPlus.init",
            message = "pack_check",
            data = mapOf(
                "versionCode" to versionCode,
                "hasPack" to hasPack,
                "noPackWarning" to DialogManager.shouldShowNoPackWarning,
                "packageName" to application.packageName,
                "modulePathLen" to modulePath.length,
            ),
        )
        // #endregion

        if (DialogManager.shouldShowNoPackWarning) {
            Logger.w(
                "No mapping pack soft warning — continuing initialization",
                LogSource.MODULE
            )
        }

        runBlocking {
            val connected = try {
                withTimeout(10000) {
                    bridgeClient.connectWithRetry(5, 1000)
                }
            } catch (e: Exception) {
                Logger.e("Connection timeout: ${e.message}", LogSource.MODULE)
                false
            }

            // #region agent log
            AgentDebugLog.log(
                hypothesisId = "H5",
                location = "GrindrPlus.init",
                message = "bridge_connect",
                data = mapOf("connected" to connected),
            )
            // #endregion

            if (!connected) {
                Logger.e("Failed to connect to the bridge service", LogSource.MODULE)
                DialogManager.shouldShowBridgeConnectionError = true
            }

            Config.initialize(application.packageName)
            Config.setRuntimeHostVersionCode(versionCode)
        }

        val newModule = File(context.filesDir, "grindrplus.dex")
        File(modulePath).copyTo(newModule, true)
        newModule.setReadOnly()

        this.classLoader =
            DexClassLoader(newModule.absolutePath, null, null, context.classLoader)
        this.database = GPDatabase.create(context)
        this.hookManager = HookManager()
        this.instanceManager = InstanceManager(classLoader)
        this.packageName = context.packageName

        runBlocking {
            if (bridgeClient.shouldRegenAndroidId(packageName)) {
                Logger.i("Generating new Android device ID", LogSource.MODULE)
                val androidId = java.util.UUID.randomUUID()
                    .toString().replace("-", "").lowercase().take(16)
                Config.put("android_device_id", androidId)
            }

            val forcedCoordinates = bridgeClient.getForcedLocation(packageName)

            if (forcedCoordinates.isNotEmpty()) {
                val parts = forcedCoordinates.split(",").map { it.trim() }
                if (parts.size != 2 || parts.any { it.toDoubleOrNull() == null }) {
                    Logger.w("Invalid forced coordinates format: $forcedCoordinates", LogSource.MODULE)
                } else {
                    if (parts[0] == "0.0" && parts[1] == "0.0") {
                        Logger.w("Ignoring forced coordinates: $forcedCoordinates", LogSource.MODULE)
                    } else {
                        Logger.i("Using forced coordinates: $forcedCoordinates", LogSource.MODULE)
                        Config.put("forced_coordinates", forcedCoordinates)
                    }
                }
            } else if (Config.get("forced_coordinates", "") != "") {
                Logger.i("Clearing previously set forced coordinates", LogSource.MODULE)
                Config.put("forced_coordinates", "")
            }
        }

        registerActivityLifecycleCallbacks(application)

        try {
            setupInstanceManager()
            setupServerNotificationHook()
        } catch (t: Throwable) {
            // Soft-fail: InstanceManager already skips missing classes per-name. Do not abort
            // before HookManager — MVP hooks must still initialize.
            Logger.e("Failed to hook critical classes (continuing to HookManager): ${t.message}", LogSource.MODULE)
            Logger.writeThrowable(t)
            showToast(Toast.LENGTH_LONG, "Failed to hook critical classes: ${t.message}")
        }

        NetworkRepository.fetchRemoteData(splineDataEndpoint) { points ->
            spline = PCHIP(points)
            Logger.i("Updated spline with remote data", LogSource.MODULE)
        }

        try {
            runBlocking {
                val startTime = System.currentTimeMillis()
                initializeCore()
                val initTime = System.currentTimeMillis() - startTime
                Logger.i("Initialization completed in $initTime ms", LogSource.MODULE)
                // #region agent log
                AgentDebugLog.log(
                    hypothesisId = "H3",
                    location = "GrindrPlus.init",
                    message = "init_ok",
                    data = mapOf("initTimeMs" to initTime),
                )
                // #endregion
            }
            isInitialized = true
        } catch (t: Throwable) {
            Logger.e("Failed to initialize: ${t.message}", LogSource.MODULE)
            Logger.writeThrowable(t)
            // #region agent log
            AgentDebugLog.log(
                hypothesisId = "H3",
                location = "GrindrPlus.init",
                message = "init_failed",
                data = mapOf("error" to (t.message ?: t.javaClass.simpleName)),
            )
            // #endregion
            showToast(Toast.LENGTH_LONG, "Failed to initialize: ${t.message}")
            return
        }
    }

    /**
     * Drain module-owned work before API 102 code hot-reload. Does not enable/disable scope
     * (that is VectorModToggle / CLI).
     */
    fun cleanupForHotReload() {
        runCatching { MapTeleport.cleanup() }
        runCatching {
            if (::hookManager.isInitialized) {
                hookManager.cleanupAll()
            }
        }
        runCatching { GridLab.cleanup() }
        isInitialized = false
        isMainInitialized = false
        Logger.i("cleanupForHotReload: ready for new module generation", LogSource.MODULE)
    }

    private fun setupServerNotificationHook() {
        try {
            classLoader.loadClass(serverNotification).hookConstructor(HookStage.AFTER) { param ->
                try {
                    val serverNotification = param.thisObject()
                    val typeValue = callMethod(serverNotification, "getTypeValue") as String
                    val notificationId = callMethod(serverNotification, "getNotificationId") as String?
                    val payload = callMethod(serverNotification, "getPayload") as JSONObject?
                    val status = callMethod(serverNotification, "getStatus") as Int?
                    val refValue = callMethod(serverNotification, "getRefValue") as String?

                    EventManager.emitServerNotification(typeValue, notificationId, payload, status, refValue)
                    Logger.d("ServerNotification hooked and event emitted: $typeValue", LogSource.MODULE)
                } catch (e: Exception) {
                    Logger.e("Failed to emit server notification event: ${e.message}", LogSource.MODULE)
                }
            }
        } catch (e: Exception) {
            Logger.e("Failed to setup server notification hook: ${e.message}", LogSource.MODULE)
        }
    }

    private fun registerActivityLifecycleCallbacks(application: Application) {
        application.registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                when {
                    activity.javaClass.name == ageVerificationActivity -> {
                        DialogManager.showAgeVerificationComplianceDialog(activity)
                    }
                    activity.javaClass.name == browseExploreActivity -> {
                        if ((Config.get("maps_api_key", "") as String).isEmpty()) {
                            executeAsync {
                                if (!bridgeClient.isLSPosed()) {
                                    withContext(Dispatchers.Main) {
                                        DialogManager.showMapsApiKeyDialog(activity)
                                    }
                                }
                            }
                        }
                    }
                    DialogManager.shouldShowBridgeConnectionError -> {
                        DialogManager.showBridgeConnectionError(activity)
                        DialogManager.shouldShowBridgeConnectionError = false
                    }
                    DialogManager.shouldShowNoPackWarning -> {
                        DialogManager.showNoPackWarningDialog(activity)
                        DialogManager.shouldShowNoPackWarning = false
                    }
                }

                if (isImportingSomething) {
                    handleImports(activity)
                }
            }

            override fun onActivityStarted(activity: Activity) {}

            override fun onActivityResumed(activity: Activity) {
                Logger.d("Resuming activity: ${activity.javaClass.name}", LogSource.MODULE)
                currentActivityRef = WeakReference(activity)
            }

            override fun onActivityPaused(activity: Activity) {
                Logger.d("Pausing activity: ${activity.javaClass.name}", LogSource.MODULE)
                if (currentActivity == activity) {
                    currentActivityRef = null
                }
            }

            override fun onActivityStopped(activity: Activity) {}

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** @return true when a mapping pack was activated for [versionCode]. */
    private fun loadMappingPack(
        modulePath: String,
        application: Application,
        versionCode: Int,
    ): Boolean {
        // Remote → disk cache → bundled assets → literals (all soft-fail).
        val pack = MappingDictionary.loadForVersion(
            modulePath = modulePath,
            versionCode = versionCode,
            cacheDir = application.filesDir,
        )
        if (pack != null) {
            Logger.i(
                "Mapping pack loaded: ${pack.versionName} (code ${pack.versionCode}), " +
                    "${pack.symbols.size} symbols, confidence=${pack.confidence}",
                LogSource.MODULE
            )
            // Soft-check JADX / structural fingerprints against loaded classes.
            MappingDictionary.validateActiveFingerprints(application.classLoader)
            if (BuildConfig.DEBUG) {
                MappingDictionary.logStructuralHashes(
                    application.classLoader,
                    listOf(
                        "ProfileDetails.CASCADE_PROFILE_UI_DATA",
                        "FeatureGranting.settingDistanceVisibilityViewModel",
                    ),
                )
            }
            AnonymousTelemetry.recordPackLoad(versionCode, "loaded", true)
            return true
        }
        Logger.w(
            "No mapping pack for versionCode=$versionCode — using compile-time literals",
            LogSource.MODULE
        )
        AnonymousTelemetry.recordPackLoad(versionCode, "missing", false)
        return false
    }

    private fun installedVersionCode(application: Application): Int {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                application.packageManager.getPackageInfo(
                    application.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                application.packageManager.getPackageInfo(application.packageName, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode
            }
        } catch (t: Throwable) {
            Logger.e("Failed to read installed versionCode: ${t.message}", LogSource.MODULE)
            0
        }
    }

    private fun setupInstanceManager() {
        if (isInstanceManagerInitialized) {
            Logger.d("InstanceManager already initialized, skipping", LogSource.MODULE)
            return
        }

        val hooked = instanceManager.hookClassConstructors(
            userAgent,
            userSession,
            deviceInfo,
            grindrLocationProvider,
            serverDrivenCascadeRepo
        )
        Logger.i(
            "InstanceManager hooked ${hooked.size}/5 classes: ${hooked.joinToString()}",
            LogSource.MODULE
        )

        instanceManager.setCallback(userSession) { uSession ->
            instanceManager.setCallback(userAgent) { uAgent ->
                instanceManager.setCallback(deviceInfo) { dInfo ->
                    httpClient = Client(Interceptor(uSession, uAgent, dInfo))
                    executeAsync {
                        kotlinx.coroutines.delay(1500)
                        NetworkRepository.fetchOwnUserId()
                    }
                    taskManager.registerTasks()
                }
            }
        }

        isInstanceManagerInitialized = true
    }

    private suspend fun initializeCore() {
        if (isMainInitialized) {
            Logger.d("Core already initialized, skipping", LogSource.MODULE)
            return
        }

        Logger.i("Initializing Grindr++ core...", LogSource.MODULE)

        if ((Config.get("reset_database", false) as Boolean)) {
            Logger.i("Resetting database...", LogSource.MODULE)
            withContext(Dispatchers.IO) {
                database.clearAllTables()
            }
            Config.put("reset_database", false)
        }
        if (DeliveryChannel.current.isRootedModule) {
            AlloyDexKit.ensureInitialized(context)
        }
        hookManager.init()
        GridLab.installIfEnabled(context)
        // Always-on, no Settings toggle. Soft-skips when the mapping pack lacks keys.
        MapTeleport.install()
        isMainInitialized = true
        AnonymousTelemetry.flush()
    }

    fun runOnMainThread(appContext: Context? = null, block: (Context) -> Unit) {
        Utils.runOnMainThread(appContext, block)
    }

    fun runOnMainThreadWithCurrentActivity(block: (Activity) -> Unit) {
        runOnMainThread {
            currentActivity?.let { activity ->
                block(activity)
            } ?: Logger.e("Cannot execute action - no active activity", LogSource.MODULE)
        }
    }

    fun executeAsync(block: suspend () -> Unit) {
        ioScope.launch {
            try {
                block()
            } catch (e: Exception) {
                Logger.e("Async operation failed: ${e.message}", LogSource.MODULE)
                Logger.writeThrowable(e)
            }
        }
    }

    fun showToast(duration: Int, message: String, appContext: Context? = null) {
        Utils.showToast(duration, message, appContext)
    }

    fun loadClass(name: String): Class<*> {
        return classLoader.loadClass(name)
    }

    fun restartGrindr(timeout: Long = 0, toast: String? = null) {
        toast?.let { showToast(Toast.LENGTH_LONG, it) }

        if (timeout > 0) {
            Handler(Looper.getMainLooper()).postDelayed({
                val intent = context.packageManager
                    .getLaunchIntentForPackage(context.packageName)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                context.startActivity(intent)
                android.os.Process.killProcess(android.os.Process.myPid())
            }, timeout)
        } else {
            val intent = context.packageManager
                .getLaunchIntentForPackage(context.packageName)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            context.startActivity(intent)
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private fun setupCrashLogging() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                @Suppress("DEPRECATION")
                val threadId = thread.id
                Logger.e("Uncaught exception in thread: ${thread.name}", LogSource.MODULE)
                Logger.e("Exception: ${throwable.javaClass.simpleName}: ${throwable.message}", LogSource.MODULE)
                Logger.writeRaw("Thread: ${thread.name} (id=$threadId)")
                Logger.writeRaw("Exception: ${throwable.javaClass.name}")
                Logger.writeRaw("Message: ${throwable.message}")
                Logger.writeRaw("Stack trace:")
                Logger.writeThrowable(throwable)

                throwable.cause?.let { cause ->
                    Logger.writeRaw("Caused by: ${cause.javaClass.name}: ${cause.message}")
                    Logger.writeThrowable(cause)
                }
            } catch (e: Exception) {
                Timber.tag("GrindrPlus").e("Failed to log crash: ${e.message}")
                Timber.tag("GrindrPlus").e("Original crash: ${throwable.message}")
            } finally {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }
    }
}
