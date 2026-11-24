package dev.fatter.gpp.hooks

import dev.fatter.gpp.GrindrPlus
import dev.fatter.gpp.core.Logger
import dev.fatter.gpp.core.logd
import dev.fatter.gpp.core.loge
import dev.fatter.gpp.core.logi
import dev.fatter.gpp.core.mapping.MappingDictionary
import dev.fatter.gpp.utils.Hook
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.hook
import dev.fatter.gpp.utils.hookConstructor
import dev.fatter.gpp.utils.compat.XposedHelpers.setObjectField
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

class DisableUpdates : Hook(
    "Disable updates",
    "Disable forced updates"
) {
    // Play scrape (latest_play.json) — used to spoof "already latest"
    private val versionInfoEndpoint =
        "https://raw.githubusercontent.com/fatterdev/grindr-plus-plus/master/latest_play.json"

    /**
     * Play Core AppUpdateInfo. 26.16.1 and older use the real
     * `com.google.android.play.core.appupdate.AppUpdateInfo`
     * (`updateAvailability()` / `isUpdateTypeAllowed(int)`); 26.25.0 (197500)
     * R8-renames it to `tz1` with field `a` = updateAvailability and
     * `a(int)` = isUpdateTypeAllowed.
     */
    private val appUpdateInfo: String
        get() = MappingDictionary.resolveOptional(
            "DisableUpdates.AppUpdateInfo",
            "com.google.android.play.core.appupdate.AppUpdateInfo"
        )
    private val updateAvailabilityField: String
        get() = MappingDictionary.resolveOptional(
            "DisableUpdates.AppUpdateInfo.updateAvailabilityField",
            "updateAvailability"
        )
    private val isUpdateTypeAllowedMethod: String
        get() = MappingDictionary.resolveOptional(
            "DisableUpdates.AppUpdateInfo.isUpdateTypeAllowedMethod",
            "isUpdateTypeAllowed"
        )
    // requestUpdateInfo() on <=26.16.1; absent on 197500 (pack sets the key empty).
    private val appUpdateZzm: String
        get() = MappingDictionary.resolveOptional(
            "DisableUpdates.playCoreRequestUpdateZzm",
            "com.google.android.play.core.appupdate.zzm"
        )
    private val appConfiguration: String
        get() = MappingDictionary.resolveOptional(
            "DisableUpdates.appConfiguration",
            "com.grindrapp.android.platform.config.AppConfiguration"
        )
    private var versionCode: Int = 0
    private var versionName: String = ""

    override fun init() {
        hookAppUpdateInfo()
        hookForcedUpgradeDialog()
        hookPlayCoreUpdateRequest()

        Thread {
            fetchLatestVersionInfo()
        }.start()
    }

    /**
     * 197500 exposes `updateAvailability` only as a field, so the value has to be
     * forced from the constructor (1 = UPDATE_NOT_AVAILABLE). Older hosts expose
     * it as a method and keep the original BEFORE hook.
     */
    private fun hookAppUpdateInfo() {
        val className = appUpdateInfo
        if (className.isEmpty()) {
            logi("DisableUpdates: AppUpdateInfo soft-skip (empty remap)")
            return
        }

        val clazz = runCatching { findClass(className) }.getOrElse { err ->
            logi("DisableUpdates: AppUpdateInfo soft-skip (${err.message})")
            return
        }

        val updateTypeAllowedMethod = isUpdateTypeAllowedMethod
        if (updateTypeAllowedMethod.isEmpty()) {
            logi("DisableUpdates: isUpdateTypeAllowed soft-skip (empty remap)")
        } else {
            runCatching {
                clazz.hook(updateTypeAllowedMethod, HookStage.BEFORE) { param ->
                    param.setResult(false)
                }
            }.onFailure { err ->
                logi("DisableUpdates: isUpdateTypeAllowed hook failed (${err.message})")
            }
        }

        val hasUpdateAvailabilityMethod = clazz.declaredMethods.any {
            it.name == "updateAvailability" && it.parameterTypes.isEmpty()
        }
        if (hasUpdateAvailabilityMethod) {
            runCatching {
                clazz.hook("updateAvailability", HookStage.BEFORE) { param ->
                    param.setResult(1)
                }
            }.onFailure { err ->
                logi("DisableUpdates: updateAvailability hook failed (${err.message})")
            }
            return
        }

        val availabilityField = updateAvailabilityField
        if (availabilityField.isEmpty()) {
            logi("DisableUpdates: updateAvailabilityField soft-skip (empty remap)")
            return
        }

        runCatching {
            clazz.hookConstructor(HookStage.AFTER) { param ->
                runCatching {
                    setObjectField(param.thisObject(), availabilityField, 1)
                }.onFailure { err ->
                    logd("DisableUpdates: could not force $availabilityField (${err.message})")
                }
            }
        }.onFailure { err ->
            logi("DisableUpdates: AppUpdateInfo constructor hook failed (${err.message})")
        }
    }

    private fun hookForcedUpgradeDialog() {
        val appUpgradeManager =
            MappingDictionary.resolveOptional("DisableUpdates.appUpgradeManager", "xa0")
        val showDeprecatedDialogMethod = MappingDictionary.resolveOptional(
            "DisableUpdates.appUpgradeManager.showDeprecatedDialogMethod",
            "b"
        )
        if (appUpgradeManager.isEmpty() || showDeprecatedDialogMethod.isEmpty()) {
            logi("DisableUpdates: appUpgradeManager soft-skip (empty remap)")
            return
        }

        // 197500: e02#a(AppCompatActivity) owns the forced-upgrade dialog
        // (R.string.deprecation_title / deprecation_message).
        runCatching {
            findClass(appUpgradeManager) // showDeprecatedVersionDialog()
                // search for '.setMessage(R.string.deprecation_message);'
                .hook(showDeprecatedDialogMethod, HookStage.BEFORE) { param ->
                    param.setResult(null)
                }
            logi(
                "DisableUpdates: forced-upgrade dialog hook installed on " +
                    "$appUpgradeManager#$showDeprecatedDialogMethod"
            )
        }.onFailure {
            logi("DisableUpdates: appUpgradeManager hook failed (${it.message})")
        }
    }

    private fun hookPlayCoreUpdateRequest() {
        val className = appUpdateZzm
        if (className.isEmpty()) {
            logi("DisableUpdates: playCoreRequestUpdateZzm soft-skip (empty remap)")
            return
        }

        runCatching {
            findClass(className) // requestUpdateInfo()
                .hook("zza", HookStage.BEFORE) { param ->
                    param.setResult(null)
                }
        }.onFailure { err ->
            logi("DisableUpdates: playCoreRequestUpdateZzm hook failed (${err.message})")
        }
    }

    private fun fetchLatestVersionInfo() {
        val client = OkHttpClient()
        val request = Request.Builder()
            .url(versionInfoEndpoint).build()

        try {
            val response = client.newCall(request).execute()
            if (response.isSuccessful) {
                val jsonData = response.body?.string()
                if (jsonData != null) {
                    val json = JSONObject(jsonData)
                    versionCode = json.getInt("versionCode")
                    versionName = json.getString("versionName")
                    logd("Successfully fetched version info: $versionName ($versionCode)")
                    updateVersionInfo()
                }
            } else {
                loge("Failed to fetch version info: ${response.message}")
            }
        } catch (e: Exception) {
            loge("Error fetching version info: ${e.message}")
            Logger.writeThrowable(e)
        }
    }

    private fun compareVersions(v1: String, v2: String): Int {
        val parts1 = v1.split(".").map { it.toInt() }
        val parts2 = v2.split(".").map { it.toInt() }
        val maxLength = maxOf(parts1.size, parts2.size)

        for (i in 0 until maxLength) {
            val part1 = if (i < parts1.size) parts1[i] else 0
            val part2 = if (i < parts2.size) parts2[i] else 0
            if (part1 != part2) return part1.compareTo(part2)
        }
        return 0
    }

    private fun updateVersionInfo() {
        val currentVersion = GrindrPlus.context.packageManager.getPackageInfo(
            GrindrPlus.context.packageName,
            0
        ).versionName.toString()

        if (compareVersions(versionName, currentVersion) > 0) {
            val configurationClass = appConfiguration
            val versionField =
                MappingDictionary.resolveOptional("DisableUpdates.appConfiguration.versionField", "f")
            if (configurationClass.isEmpty() || versionField.isEmpty()) {
                logi("DisableUpdates: appConfiguration soft-skip (empty remap)")
            } else {
                // AppConfiguration version field is `f` on 26.16.1/26.25.0
                // (was `d` on 25.20.0, `appVersion` on 26.17.x).
                runCatching {
                    findClass(configurationClass).hookConstructor(HookStage.AFTER) { param ->
                        setObjectField(param.thisObject(), versionField, "$versionName.$versionCode")
                    }
                }.onFailure { err ->
                    logi("DisableUpdates: appConfiguration hook failed (${err.message})")
                }
            }

            runCatching {
                findClass(GrindrPlus.userAgent).hookConstructor(HookStage.AFTER) { param ->
                    param.thisObject().javaClass.declaredFields.forEach { field ->
                        field.isAccessible = true
                        val value = field.get(param.thisObject())
                        if (value is String && value.startsWith("grindr3/")) {
                            field.set(param.thisObject(), "grindr3/$versionName.$versionCode;$versionCode;")
                            return@forEach
                        }
                    }
                }
            }.onFailure { err ->
                logi("DisableUpdates: userAgent hook failed (${err.message})")
            }
        } else {
            logd("Current version is up-to-date: $versionName ($versionCode)")
        }
    }
}
