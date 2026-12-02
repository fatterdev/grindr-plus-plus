package dev.fatter.gpp

import android.app.Application
import android.os.Bundle
import dev.fatter.gpp.core.Constants.GRINDR_PACKAGE_NAME
import dev.fatter.gpp.core.Constants.REMOTE_PREFS_GROUP
import dev.fatter.gpp.core.DeliveryChannel
import dev.fatter.gpp.core.DeviceFlags
import dev.fatter.gpp.core.LogSource
import dev.fatter.gpp.core.Logger
import dev.fatter.gpp.debug.AgentDebugLog
import dev.fatter.gpp.hooks.installPairIpEarlyBypass
import dev.fatter.gpp.hooks.spoofSignatures
import dev.fatter.gpp.hooks.sslUnpinning
import dev.fatter.gpp.lab.installPairIpJavaProbe
import dev.fatter.gpp.lab.installPairIpFixHooks
import dev.fatter.gpp.lab.PairIpVmPatch
import dev.fatter.gpp.lab.schedulePairIpSeedDump
import dev.fatter.gpp.lab.installPairIpStringSeeds
import dev.fatter.gpp.lab.installImgLyBypass
import dev.fatter.gpp.lab.installPairIpVmRunnerStub
import dev.fatter.gpp.lab.PairIpSeccompHook
import dev.fatter.gpp.lab.PairIpEnginePackLoader
import dev.fatter.gpp.lab.STOCK_CERT_B64
import dev.fatter.gpp.lab.STOCK_INSTALLER
import dev.fatter.gpp.lab.STOCK_PACKAGE
import dev.fatter.gpp.utils.HookHandleRegistry
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.compat.XposedHelpers
import dev.fatter.gpp.utils.hook
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/** Lab-only PairIP early bypass. Off for Alloy: the stock Play signature already passes. */
private const val ENABLE_PAIRIP_EARLY_BYPASS = false

/** LAB ONLY (195444 E2E): log Java PackageManager/Signature reads before PairIP startup. */
private val ENABLE_PAIRIP_JAVA_PROBE = BuildConfig.PAIRIP_LAB_FD_SHIFT

/** LAB ONLY (195444 E2E): seed the PairIP string bags from the stock dump. */
private const val ENABLE_PAIRIP_STRING_SEEDS = false

/** LAB ONL: keep the fd-shim descriptor open for the 197500 selector test. */
private var labFdShim: android.os.ParcelFileDescriptor? = null
private var labFdShimUrandom: android.os.ParcelFileDescriptor? = null

/** LAB ONLY: stock Play 197500 arm64 split path (stock libpairipcore map target). */
private const val STOCK_PAIRIP_SPLIT_PATH =
    "/data/app/~~dUnLXfoLRn31M-IowYtjUg==/com.grindrapp.android-VMVyAMAVWGCXPr-z4Lw5Ag==/split_config.arm64_v8a.apk"

/** LAB ONLY: stock Play 197500 base APK path (installed-package identity). */
private const val STOCK_BASE_APK_PATH =
    "/data/app/~~dUnLXfoLRn31M-IowYtjUg==/com.grindrapp.android-VMVyAMAVWGCXPr-z4Lw5Ag==/base.apk"

/**
 * libxposed API 102 entry (ADR 0008). Sole Java entry for Alloy + embed.
 */
class GppXposedModule : XposedModule() {
    private var modulePath: String = ""
    private var grindrReady: Boolean = false

    /** True once the early PairIP engine path ran in this process (status published). */
    private var engineAttempted: Boolean = false

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        GppXposed.attach(this)
        modulePath = resolveModuleApkPath()
        GppXposed.logFrameworkCaps()
        Logger.i(
            "GppXposedModule loaded process=${param.processName} system=${param.isSystemServer}",
            LogSource.MODULE,
        )
        // #region agent log
        AgentDebugLog.log(
            hypothesisId = "H1",
            location = "GppXposedModule.onModuleLoaded",
            message = "module_loaded",
            data = mapOf(
                "processName" to param.processName,
                "isSystemServer" to param.isSystemServer,
                "modulePathEmpty" to modulePath.isEmpty(),
            ),
        )
        // #endregion
        // PairIP runtime engine: pack-driven (2026-11-28). Installed as early
        // as possible: the VM loads libpairipcore in
        // `Application.attachBaseContext`, only ~16 ms after `onPackageLoaded`;
        // installing here gives ~500 ms of headroom. The pack for the host
        // versionCode declares `enabled`; missing/disabled = soft skip.
        val hostPkg = param.processName.substringBefore(':')
        if (!param.isSystemServer && isGrindrHost(hostPkg)) {
            installPairIpEngine(hostPkg)
        }
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        val pkg = param.packageName
        // Product status: if the engine was not attempted in this process
        // (e.g. the early path did not match), publish the truthful
        // capability/state so the Manager never shows a cosmetic ON.
        if (isGrindrHost(pkg) && !engineAttempted) {
            publishEngineStatus(pkg, "not_requested", backendForKernel())
        }
        // LAB ONLY (197500): in-memory PairIP VM program patch. Installed before
        // the ALLOY_LAB_MINIMAL early return so the hook can be validated with no
        // other module hooks. The pack is versionCode-keyed; no pack = soft skip.
        if (BuildConfig.PAIRIP_LAB_VM_PATCH && isGrindrHost(pkg)) {
            android.util.Log.i("GppVmPatch", "install requested pkg=$pkg")
            runCatching {
                PairIpVmPatch.install(
                    classLoader = param.defaultClassLoader,
                    packageName = pkg,
                    modulePath = modulePath.ifEmpty { moduleApplicationInfo.sourceDir ?: "" },
                    versionCode = PairIpVmPatch.hostVersionCode(pkg),
                )
            }.onFailure {
                android.util.Log.w(
                    "GppVmPatch",
                    "install failed: ${it.message ?: it.javaClass.simpleName}",
                )
            }
        }
        // LAB ONLY (197500): donor lib — resolve the app's own
        // System.loadLibrary("pairipcore") to the Play-signed stock split. The
        // lib then maps from the stock APK and the map_files link resolves to it
        // (the real version of the maps STOCKVMA/SELFAPK rewrites).
        if (BuildConfig.PAIRIP_LAB_DONOR_LIB && isGrindrHost(pkg) && pkg != GRINDR_PACKAGE_NAME) {
            installLabDonorLib(pkg)
        }
        // LAB ONLY: prove whether PairIP trips on the module's *code* being mapped
        // (this early return) or on its hooks (normal path).
        if (BuildConfig.ALLOY_LAB_MINIMAL) {
            Logger.i("GppXposedModule LAB minimal: no hooks pkg=$pkg", LogSource.MODULE)
            return
        }
        if (pkg.startsWith("dev.fatter.gpp")) {
            hookSelfFlags(param)
            return
        }
        if (!isGrindrHost(pkg)) return
        // LAB ONLY (197500 E2E): dump PairIP static String bags from the stock app
        // (Vector/Alloy path) so the StartupLauncher-stub clone can be seeded.
        if (BuildConfig.PAIRIP_LAB_DUMP_SEEDS) {
            runCatching { schedulePairIpSeedDump(pkg) }
                .onFailure {
                    Logger.w("PairIP seed dump schedule failed: ${it.message}", LogSource.MODULE)
                }
        }
        // LAB ONLY (197500 E2E): pairipfix runtime Java hook groups. Installed here,
        // before `com.pairip.application.Application.attachBaseContext` runs, and with
        // no DEX stubs when paired with `-Pgpp.pairipLabSkipIntegrityStubs=true`.
        // LAB ONLY (stock + Vector): `-Pgpp.pairipLabPairipfixStock=true` lets the
        // same hooks run on the stock Play package, where the missing Play
        // license (not PairIP's native VM) is the blocker. The clone path is
        // unchanged when the flag is off.
        val pairIpFixOnStock =
            pkg == GRINDR_PACKAGE_NAME && BuildConfig.PAIRIP_LAB_PAIRIPFIX_STOCK
        if (BuildConfig.PAIRIP_LAB_PAIRIPFIX && (pkg != GRINDR_PACKAGE_NAME || pairIpFixOnStock)) {
            runCatching {
                installPairIpFixHooks(param.defaultClassLoader, pkg)
            }.onFailure {
                Logger.w("PairIP pairipfix hooks failed: ${it.message}", LogSource.MODULE)
            }
        }
        val cloneOnly = pkg != GRINDR_PACKAGE_NAME
        // LAB ONLY (197500 fd-shift test): hold one fd before PairIP's VMRunner
        // opens the base-APK ZipFile, shifting the VM's /proc/self/fd/N by one.
        // Clone-only: the stock host's fd set is already stock.
        if (BuildConfig.PAIRIP_LAB_FD_SHIFT && cloneOnly) {
            // PairIP's VM hashes the runtime fd path string /proc/self/fd/N.
            // Stock's N is 66; the clone's LSPatch ashmem fds occupy 66/67,
            // so the VM's own open lands on 68/72 and the hash differs.
            // Free 66/67 (only if they are ashmem) so the VM's next open
            // returns the stock number.
            for (fd in intArrayOf(66, 67)) {
                val target = runCatching {
                    android.system.Os.readlink("/proc/self/fd/$fd")
                }.getOrNull()
                if (target != null && target.startsWith("/dev/ashmem")) {
                    runCatching {
                        android.os.ParcelFileDescriptor.adoptFd(fd).close()
                    }.onSuccess {
                        android.util.Log.i(
                            "GppFdShim",
                            "closed ashmem fd=$fd target=$target",
                        )
                    }.onFailure {
                        android.util.Log.w(
                            "GppFdShim",
                            "close ashmem fd=$fd failed: ${it.message}",
                        )
                    }
                } else {
                    android.util.Log.i("GppFdShim", "fd=$fd target=$target kept")
                }
            }
        }
        // LAB ONLY: the maps log/sanitizer is installed in `onModuleLoaded` (earlier);
        // the legacy fd-shift hook stays clone-only and independent.
        if (BuildConfig.PAIRIP_LAB_FD_SHIFT && cloneOnly) {
            installLegacySeccomp(pkg)
        }
        if (BuildConfig.PAIRIP_LAB_FD_SHIFT && cloneOnly) {
            // LAB ONLY: the VM readlines /proc/self/status and checks the
            // comm Name; make it the stock 15-char name before the VM runs.
            runCatching {
                PairIpSeccompHook.setComm("indrapp.android")
                android.util.Log.i("GppComm", "set indrapp.android")
            }.onFailure {
                android.util.Log.w("GppComm", "set failed: ${it.message}")
            }
            // LAB ONLY: the module loads after Application.attach and after the
            // ActivityThread created the LoadedApk, so constructor/attach hooks are
            // too late. Rewrite the live mBoundApplication.info now, before PairIP's
            // Application.onCreate runs the native VM. Android 14 LoadedApk keeps
            // an ApplicationInfo (mApplicationInfo), not a PackageInfo.
            runCatching {
                val at = Class.forName("android.app.ActivityThread")
                    .getDeclaredMethod("currentActivityThread")
                    .invoke(null) ?: error("no ActivityThread")
                val ba = getField(at, "mBoundApplication")
                    ?: error("no mBoundApplication")
                val la = getField(ba, "info") ?: error("no AppBindData.info")
                val ai = (getField(la, "mApplicationInfo")
                    ?: getField(ba, "appInfo"))
                    as? android.content.pm.ApplicationInfo
                    ?: error("no ApplicationInfo")
                ai.packageName = STOCK_PACKAGE
                ai.sourceDir = STOCK_BASE_APK_PATH
                ai.publicSourceDir = STOCK_BASE_APK_PATH
                runCatching { setField(la, "mPackageName", STOCK_PACKAGE) }
                setField(la, "mAppDir", STOCK_BASE_APK_PATH)
                setField(la, "mResDir", STOCK_BASE_APK_PATH)
                android.util.Log.i(
                    "GppSigSpoof",
                    "direct LoadedApk -> pkg=$STOCK_PACKAGE " +
                        "src=${ai.sourceDir} appInfo=${ai.packageName}",
                )
            }.onFailure {
                android.util.Log.w(
                    "GppSigSpoof",
                    "direct spoof failed: ${it.message}",
                )
            }
        }
        // #region agent log
        AgentDebugLog.log(
            hypothesisId = "H1",
            location = "GppXposedModule.onPackageLoaded",
            message = "grindr_package_loaded",
            data = mapOf("packageName" to pkg),
        )
        // #endregion
        // PairIP runtime neutralization is lab-only. Alloy runs the Play-signed
        // stock APK, so native PairIP already passes; the early bypass redirects
        // libpairipcore to a stub and no-ops Firebase Perf (`co20.d`), which
        // breaks FirebaseInitProvider on 26.23.0 (`ExceptionInInitializerError`).
        // Keep it off for product; enable only for a lab re-signed host.
        if (ENABLE_PAIRIP_EARLY_BYPASS &&
            DeliveryChannel.current.isRootedModule &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
        ) {
            runCatching {
                installPairIpEarlyBypass(param.defaultClassLoader)
            }.onFailure {
                Logger.w("PairIP early bypass failed: ${it.message}", LogSource.MODULE)
                // #region agent log
                AgentDebugLog.log(
                    hypothesisId = "H16",
                    location = "GppXposedModule.onPackageLoaded",
                    message = "pairip_bypass_failed",
                    data = mapOf("error" to (it.message ?: it.javaClass.simpleName)),
                )
                // #endregion
            }
        }
        // Early hooks that need default classloader (API 29+)
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                if (ENABLE_PAIRIP_STRING_SEEDS && pkg != GRINDR_PACKAGE_NAME) {
                    val apk = modulePath.ifEmpty { moduleApplicationInfo.sourceDir ?: "" }
                    installPairIpStringSeeds(param.defaultClassLoader, apk, pkg)
                    installPairIpVmRunnerStub(param.defaultClassLoader)
                    installImgLyBypass(param.defaultClassLoader)
                }
                if (BuildConfig.PAIRIP_LAB_STRING_SEEDS_197500 && pkg != GRINDR_PACKAGE_NAME) {
                    // LAB ONLY: fill the 197500 string bags from the stock dump when
                    // StartupLauncher.launch is stubbed (startup VM skipped).
                    val apk = modulePath.ifEmpty { moduleApplicationInfo.sourceDir ?: "" }
                    installPairIpStringSeeds(
                        param.defaultClassLoader,
                        apk,
                        pkg,
                        "assets/pairip-seeds-197500.json",
                    )
                    // The package-renamed clone fails IMG.LY's bundle-id license check.
                    installImgLyBypass(param.defaultClassLoader)
                    // Feature code calls VMRunner.invoke directly (billing/activity);
                    // with the stock string bags seeded, return null instead of running
                    // the clone-invalid native VM.
                    installPairIpVmRunnerStub(param.defaultClassLoader)
                }
                if (ENABLE_PAIRIP_JAVA_PROBE && pkg != GRINDR_PACKAGE_NAME) {
                    installPairIpJavaProbe(param.defaultClassLoader, pkg)
                }
                spoofSignatures(param.defaultClassLoader, pkg)
                if (BuildConfig.PAIRIP_LAB_FD_SHIFT && pkg != GRINDR_PACKAGE_NAME) {
                    // LAB ONLY: the LoadedApk is created inside handleBindApplication
                    // before the Application attach/attachBaseContext. Spoof its
                    // PackageInfo (package/signatures/sourceDir) here so PairIP's
                    // native VM sees the stock Play identity.
                    runCatching {
                        val loadedApk = XposedHelpers.findClass(
                            "android.app.LoadedApk",
                            param.defaultClassLoader,
                        )
                        loadedApk.declaredConstructors.forEach { ctor ->
                            ctor.hook(HookStage.AFTER) { h ->
                                val la = h.nullableThisObject() ?: return@hook
                                val ai = getField(la, "mApplicationInfo")
                                    as? android.content.pm.ApplicationInfo ?: return@hook
                                if (ai.packageName != pkg) return@hook
                                ai.packageName = STOCK_PACKAGE
                                ai.sourceDir = STOCK_BASE_APK_PATH
                                ai.publicSourceDir = STOCK_BASE_APK_PATH
                                runCatching { setField(la, "mPackageName", STOCK_PACKAGE) }
                                setField(la, "mAppDir", STOCK_BASE_APK_PATH)
                                setField(la, "mResDir", STOCK_BASE_APK_PATH)
                                android.util.Log.i(
                                    "GppSigSpoof",
                                    "LoadedApk.<init> -> stock pkg/appInfo " +
                                        "src=${ai.sourceDir}",
                                )
                            }
                        }
                        Unit
                    }.onFailure {
                        android.util.Log.w(
                            "GppSigSpoof",
                            "LoadedApk hook failed: ${it.message}",
                        )
                    }
                }
                // DEBUG ssl unpinning deferred until PairIP is proven stable on device.
            }
        }.onFailure {
            Logger.w("onPackageLoaded early hooks: ${it.message}", LogSource.MODULE)
            // #region agent log
            AgentDebugLog.log(
                hypothesisId = "H7",
                location = "GppXposedModule.onPackageLoaded",
                message = "early_hooks_failed",
                data = mapOf("error" to (it.message ?: it.javaClass.simpleName)),
            )
            // #endregion
        }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (BuildConfig.ALLOY_LAB_MINIMAL) return
        if (!isGrindrHost(param.packageName)) return
        if (grindrReady) return
        grindrReady = true
        // #region agent log
        AgentDebugLog.log(
            hypothesisId = "H9",
            location = "GppXposedModule.onPackageReady",
            message = "install_attach_hook",
            data = mapOf("packageName" to param.packageName),
        )
        // #endregion
        installApplicationAttachHook()
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        return try {
            param.setSavedInstanceState(
                Bundle().apply {
                    putString("modulePath", modulePath)
                    putBoolean("grindrReady", grindrReady)
                },
            )
            runCatching { GrindrPlus.cleanupForHotReload() }
            true
        } catch (t: Throwable) {
            Logger.w("onHotReloading rejected: ${t.message}", LogSource.MODULE)
            false
        }
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        GppXposed.attach(this)
        HookHandleRegistry.replaceAll(param.oldHookHandles)
        val saved = param.savedInstanceState as? Bundle
        modulePath = saved?.getString("modulePath")
            ?: moduleApplicationInfo.sourceDir
            ?: ""
        grindrReady = false
        GppXposed.logFrameworkCaps()
        Logger.i("GppXposedModule hot-reloaded — re-init on next Application.attach", LogSource.MODULE)
        installApplicationAttachHook()
    }

    private fun installApplicationAttachHook() {
        Application::class.java.hook("attach", HookStage.BEFORE) {
            val application = it.thisObject()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                // #region agent log
                AgentDebugLog.log(
                    hypothesisId = "H9",
                    location = "GppXposedModule.attach",
                    message = "attach_after_enter",
                    data = mapOf("thisClass" to application.javaClass.name),
                )
                // #endregion
                GrindrPlus.init(
                    modulePath.ifEmpty { moduleApplicationInfo.sourceDir ?: "" },
                    application,
                )
                grindrReady = true
            }
        }
    }

    /**
     * LAB ONLY: copy libgpp_pairip_seccomp.so out of the module APK and load
     * it into the host process.
     */
    private fun loadSeccompLib(pkg: String): Boolean = runCatching {
        val cache = java.io.File("/data/user/0/$pkg/cache")
        cache.mkdirs()
        val lib = java.io.File(cache, "libgpp_pairip_seccomp.so")
        val entryName = "lib/arm64-v8a/libgpp_pairip_seccomp.so"
        // The module classloader reads the actually-loaded APK; the path-based
        // ZipFile is the fallback (e.g. embed payload with a valid path).
        val classLoaderStream = GppXposedModule::class.java.classLoader
            ?.getResourceAsStream(entryName)
        if (classLoaderStream != null) {
            classLoaderStream.use { input ->
                lib.outputStream().use { output -> input.copyTo(output) }
            }
        } else {
            java.util.zip.ZipFile(modulePath).use { zip ->
                val entry = zip.getEntry(entryName)
                    ?: error("seccomp lib missing in $modulePath")
                zip.getInputStream(entry).use { input ->
                    lib.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
        System.load(lib.absolutePath)
        true
    }.onFailure {
        android.util.Log.w("GppSeccomp", "load failed: ${it.message}")
    }.getOrDefault(false)

    /**
     * Resolve the module APK path. Vector can cache the module ApplicationInfo
     * from before an APK update (stale `sourceDir`), which breaks the pack
     * assets and the embedded native lib; prefer the package-manager path for
     * the installed module package and fall back to the framework value
     * (embed payload APKs are not installed packages).
     */
    private fun resolveModuleApkPath(): String {
        val fallback = moduleApplicationInfo.sourceDir ?: ""
        // 1) /proc/self/maps: the module classloader maps the module APK even
        // when Vector's cached ApplicationInfo is stale after an APK update.
        val mapsPath = runCatching {
            val pkg = Regex.escape(BuildConfig.APPLICATION_ID)
            val re = Regex("/data/app/[^\\s\\]]+/$pkg-[^/\\s\\]]+/base\\.apk")
            java.io.File("/proc/self/maps").useLines { lines ->
                lines.mapNotNull { line -> re.find(line)?.value }.firstOrNull()
            }
        }.getOrNull()
        // 2) Package manager (host package visibility may block the module package).
        val pmPath = runCatching {
            val threadClass = Class.forName("android.app.ActivityThread")
            val thread = threadClass.getDeclaredMethod("currentActivityThread").invoke(null)
            val getSystemContext = threadClass.getDeclaredMethod("getSystemContext")
                .apply { isAccessible = true }
            val context = getSystemContext.invoke(thread) as android.content.Context
            context.packageManager.getApplicationInfo(BuildConfig.APPLICATION_ID, 0).sourceDir
        }.getOrNull()
        android.util.Log.i(
            "GppEngine",
            "modulePath maps=${mapsPath ?: "-"} " +
                "mapsFile=${mapsPath?.let { java.io.File(it).isFile }} " +
                "pm=${pmPath ?: "-"} fallback=$fallback",
        )
        if (!mapsPath.isNullOrBlank() && java.io.File(mapsPath).isFile) return mapsPath
        if (!pmPath.isNullOrBlank() && java.io.File(pmPath).isFile) return pmPath
        return fallback
    }

    /**
     * LAB ONLY: resolve the stock Play split path for the libpairipcore
     * map_files rewrite. Android properties cap at 92 bytes and the phone
     * path is ~110, so the installer writes the path into the host cache and
     * the module passes it to JNI as a normal string. PackageManager is the
     * fallback (the stock host resolves itself; the clone may be filtered by
     * Android 11 package visibility).
     */
    private fun resolveStockSplitPath(pkg: String): String {
        runCatching {
            val f = java.io.File("/data/user/0/$pkg/cache/gpp-stock-split.txt")
            if (f.isFile) {
                val v = f.readText().trim()
                if (v.startsWith("/") && v.endsWith(".apk")) return v
            }
        }
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentActivityThread")
                .invoke(null) ?: error("no ActivityThread")
            val ctx = at.javaClass.getDeclaredMethod("getSystemContext").invoke(at)
                as android.content.Context
            val ai = ctx.packageManager.getApplicationInfo(GRINDR_PACKAGE_NAME, 0)
            val split = ai.splitSourceDirs?.firstOrNull { it.contains("arm64") }
                ?: ai.splitSourceDirs?.firstOrNull()
            if (!split.isNullOrBlank()) return split
        }
        return STOCK_PAIRIP_SPLIT_PATH
    }

    /**
     * LAB ONLY (197500): donor lib. The stock Play app is always installed next
     * to the clone; its arm64 split is Play-signed and stores a byte-identical
     * `libpairipcore.so` (STORE, 16K-aligned). The clone's origin classloader
     * (`clns-8`, the one that loads `com.pairip.VMRunner`) permits `/data`, so
     * the stock split path is loadable from the clone process.
     *
     * Hook `Runtime.loadLibrary0(Class, String)` (the entry point used by
     * `System.loadLibrary`): for `pairipcore`, load the stock split lib with the
     * caller's own classloader via the private `nativeLoad(String, ClassLoader,
     * Class)` and skip the original, so the clone's split is never mapped. The
     * lib then maps from the stock APK and the `map_files` link resolves to it:
     * the real version of the maps `STOCKVMA`/`SELFAPK` fakes.
     *
     * A `BaseDexClassLoader.findLibrary` hook is kept as a diagnostic/fallback
     * (ART may inline it, which is why the first run did not intercept).
     */
    private fun installLabDonorLib(pkg: String) {
        val stockSplit = resolveStockSplitPath(pkg)
        if (!stockSplit.endsWith(".apk")) {
            android.util.Log.w("GppDonorLib", "no stock split path pkg=$pkg")
            return
        }
        val donor = "$stockSplit!/lib/arm64-v8a/libpairipcore.so"
        android.util.Log.i("GppDonorLib", "install pkg=$pkg donor=$donor")

        runCatching {
            val runtimeClass = Class.forName("java.lang.Runtime")
            val method = runtimeClass.getDeclaredMethod(
                "loadLibrary0",
                Class::class.java,
                String::class.java,
            )
            method.isAccessible = true
            method.hook(HookStage.BEFORE) { param ->
                val name = param.arg<String>(1)
                android.util.Log.i("GppDonorLib", "loadLibrary0($name)")
                if (name == "pairipcore") {
                    val fromClass = param.arg<Class<*>>(0)
                    val classLoader = fromClass.classLoader
                    val error = runCatching {
                        nativeLoad(donor, classLoader, fromClass)
                    }.onFailure {
                        android.util.Log.w(
                            "GppDonorLib",
                            "nativeLoad failed: ${it.javaClass.name}: ${it.message}",
                        )
                    }.getOrNull()
                    android.util.Log.i(
                        "GppDonorLib",
                        "donor load cl=${classLoader?.javaClass?.name} error=$error",
                    )
                    if (error == null) param.setResult(null)
                }
            }
            android.util.Log.i("GppDonorLib", "loadLibrary0 hook installed")
        }.onFailure {
            android.util.Log.w("GppDonorLib", "loadLibrary0 hook failed: ${it.message}")
        }

        runCatching {
            val base = Class.forName("dalvik.system.BaseDexClassLoader")
            val method = base.getDeclaredMethod("findLibrary", String::class.java)
            method.hook(HookStage.BEFORE) { param ->
                val name = param.arg<String>(0)
                android.util.Log.i("GppDonorLib", "findLibrary($name)")
                if (name == "libpairipcore.so") {
                    param.setResult(donor)
                }
            }
            android.util.Log.i("GppDonorLib", "findLibrary hook installed")
        }.onFailure {
            android.util.Log.w("GppDonorLib", "findLibrary hook failed: ${it.message}")
        }
    }

    /** LAB ONLY: call the private `Runtime.nativeLoad` with the caller's classloader. */
    private fun nativeLoad(
        path: String,
        classLoader: ClassLoader?,
        caller: Class<*>,
    ): String? {
        val methods = java.lang.Runtime::class.java.declaredMethods
            .filter { it.name == "nativeLoad" }
        android.util.Log.i(
            "GppDonorLib",
            "nativeLoad candidates=" + methods.joinToString(";") { m ->
                m.parameterTypes.joinToString(",") { it.simpleName }
            },
        )
        val method = methods.firstOrNull { it.parameterCount == 3 }
            ?: methods.firstOrNull { it.parameterCount == 2 }
            ?: error("no Runtime.nativeLoad")
        method.isAccessible = true
        val args: Array<Any?> = if (method.parameterCount == 3) {
            arrayOf(path, classLoader, caller)
        } else {
            arrayOf(path, classLoader)
        }
        val target = if (java.lang.reflect.Modifier.isStatic(method.modifiers)) {
            null
        } else {
            java.lang.Runtime.getRuntime()
        }
        return method.invoke(target, *args) as String?
    }

    /**
     * Pack-driven PairIP runtime engine (2026-11-28). One pack per host
     * `versionCode` (remote -> module assets) declares `enabled`; a missing or
     * disabled pack is a soft skip (`not_requested`), never an abort. The lab
     * flags force the sanitizer/log for on-device experiments; the
     * `gpp.mapsan.*` properties remain native lab overrides.
     */
    private fun installPairIpEngine(pkg: String) {
        engineAttempted = true
        val labLog = BuildConfig.PAIRIP_LAB_MAPS_LOG
        if (labLog) {
            if (!loadSeccompLib(pkg)) {
                publishEngineStatus(pkg, "failed", "failed")
                return
            }
            runCatching {
                PairIpSeccompHook.installMapsLog()
                publishEngineStatus(pkg, "not_requested", backendForKernel())
                android.util.Log.i("GppSeccomp", "maps log installed")
            }.onFailure {
                publishEngineStatus(pkg, "failed", "failed")
                android.util.Log.w("GppSeccomp", "maps log failed: ${it.message}")
            }
            return
        }

        val versionCode = runCatching { PairIpVmPatch.hostVersionCode(pkg) }.getOrDefault(0)
        val remote = runCatching {
            GppXposed.remotePreferences(REMOTE_PREFS_GROUP)
                ?.getString(PairIpEnginePackLoader.REMOTE_KEY, null)
        }.getOrNull()
        val pack = PairIpEnginePackLoader.load(
            modulePath.ifEmpty { moduleApplicationInfo.sourceDir ?: "" },
            versionCode,
            remote,
        )
        val labSanitizer = BuildConfig.PAIRIP_LAB_MAPS_SANITIZER
        if (pack == null && !labSanitizer) {
            publishEngineStatus(pkg, "not_requested", backendForKernel())
            android.util.Log.i("GppEngine", "no pack versionCode=$versionCode")
            return
        }
        if (pack != null && !pack.enabled && !labSanitizer) {
            publishEngineStatus(pkg, "not_requested", backendForKernel())
            android.util.Log.i(
                "GppEngine",
                "pack disabled versionCode=$versionCode notes=${pack.notes}",
            )
            return
        }
        if (!loadSeccompLib(pkg)) {
            publishEngineStatus(pkg, "failed", "failed")
            return
        }
        runCatching {
            val apk = modulePath.ifEmpty { moduleApplicationInfo.sourceDir ?: "" }
            // The stock host's real map_files path is already stock; the
            // resolved stock split path is only used by the clone rewrite.
            val stockSplit = resolveStockSplitPath(pkg)
            val rc = PairIpSeccompHook.installMapsSanitizer(
                stockSplit,
                apk,
                pkg != GRINDR_PACKAGE_NAME || (pack?.rewriteMapFiles == true),
                pack?.rules ?: 0,
                pack?.dump ?: false,
                pack?.prctlSeccomp ?: true,
            )
            val status = when (rc) {
                0 -> "installed"
                -1 -> "unsupported"
                else -> "failed"
            }
            val backend = when (rc) {
                0 -> "usernotif"
                -1 -> "unsupported"
                else -> "failed"
            }
            publishEngineStatus(pkg, status, backend)
            android.util.Log.i(
                "GppSeccomp",
                "pack rc=$rc status=$status versionCode=$versionCode " +
                    "rules=${pack?.rules ?: 0} dump=${pack?.dump ?: false} " +
                    "prctl=${pack?.prctlSeccomp ?: true} lab=$labSanitizer",
            )
        }.onFailure {
            publishEngineStatus(pkg, "failed", "failed")
            android.util.Log.w("GppSeccomp", "pack install failed: ${it.message}")
        }
    }

    private fun backendForKernel(): String {
        val kernel = System.getProperty("os.version") ?: ""
        val major = kernel.substringBefore('.').toIntOrNull() ?: -1
        return if (major >= 5) "usernotif" else "unsupported"
    }

    /**
     * Publish the PairIP runtime-engine status to the host cache
     * (`/data/user/0/<pkg>/cache/gpp-engine-status.json`). The rooted Manager
     * reads it via `su` and displays it; the module-side remote prefs are
     * read-only (manager -> module), so a file is the honest channel.
     *
     * status: `installed` | `unsupported` | `failed` | `not_requested`
     * backend: `usernotif` | `unsupported` | `failed`
     */
    private fun publishEngineStatus(pkg: String, status: String, backend: String) {
        val kernel = System.getProperty("os.version") ?: "unknown"
        runCatching {
            val json = org.json.JSONObject()
                .put("pkg", pkg)
                .put("kernel", kernel)
                .put("status", status)
                .put("backend", backend)
                .put("pid", android.os.Process.myPid())
                .put("updated", System.currentTimeMillis())
                .toString()
            val file = java.io.File("/data/user/0/$pkg/cache/gpp-engine-status.json")
            file.parentFile?.mkdirs()
            file.writeText(json)
            android.util.Log.i(
                "GppEngine",
                "status=$status backend=$backend kernel=$kernel file=${file.absolutePath}",
            )
        }.onFailure {
            android.util.Log.w("GppEngine", "publish failed: ${it.message}")
        }
    }

    /**
     * LAB ONLY: legacy fd-shift seccomp hook (map_files/status rewrite). The
     * clone-only path is preserved unchanged.
     */
    private fun installLegacySeccomp(pkg: String) {
        if (!loadSeccompLib(pkg)) return
        runCatching {
            val stockSplit = resolveStockSplitPath(pkg)
            PairIpSeccompHook.install(stockSplit)
            android.util.Log.i(
                "GppSeccomp",
                "installed stockPath=$stockSplit (${stockSplit.length}B)",
            )
        }.onFailure {
            android.util.Log.w("GppSeccomp", "failed: ${it.message}")
        }
    }

    private fun isGrindrHost(packageName: String): Boolean =
        packageName.contains(GRINDR_PACKAGE_NAME)

    private fun hookSelfFlags(param: XposedModuleInterface.PackageLoadedParam) {
        runCatching {
            val cl = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                param.defaultClassLoader
            } else {
                return
            }
            val flags = cl.loadClass(DeviceFlags::class.java.name)
            val method = flags.getDeclaredMethod("isLsPosed")
            hook(method).setId("gpp:DeviceFlags.isLsPosed").intercept { _ -> true }
        }.onFailure {
            Logger.w("self-hook isLsPosed failed: ${it.message}", LogSource.MODULE)
        }
    }
}

private fun getField(obj: Any, name: String): Any? {
    var c: Class<*>? = obj.javaClass
    while (c != null) {
        try {
            val f = c.getDeclaredField(name)
            f.isAccessible = true
            return f.get(obj)
        } catch (_: NoSuchFieldException) {
        }
        c = c.superclass
    }
    return null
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
