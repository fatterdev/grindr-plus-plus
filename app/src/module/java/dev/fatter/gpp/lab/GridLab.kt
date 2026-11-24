package dev.fatter.gpp.lab

import android.content.Context
import android.os.Build
import dev.fatter.gpp.BuildConfig
import dev.fatter.gpp.GrindrPlus
import dev.fatter.gpp.core.Config
import dev.fatter.gpp.core.LogSource
import dev.fatter.gpp.core.Logger
import dev.fatter.gpp.core.Obfuscation
import dev.fatter.gpp.core.Utils
import dev.fatter.gpp.core.mapping.MappingDictionary
import kotlinx.coroutines.delay
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.Unhook
import dev.fatter.gpp.utils.hookConstructor
import dev.fatter.gpp.utils.compat.XposedHelpers.getObjectField
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Lab-only grid observer.
 *
 * Activated by a marker file in the Grindr clone's external files dir:
 *
 *   Android/data/<grindr-package>/files/grid-lab/enabled
 *
 * When present, [installIfEnabled] hooks the cascade data/UI constructors and
 * appends observations to `grid-lab/session-<runId>.jsonl`. There is no
 * Settings toggle and no behavior change when the marker is absent.
 *
 * This is intentionally a lab facility: it records profile IDs, display names
 * and distances to the app-private external directory. The host tool pulls and
 * sanitizes them; raw files must never be committed.
 */
object GridLab {
    private const val TAG = "GridLab"
    private const val DIR_NAME = "grid-lab"
    private const val MARKER = "enabled"
    private const val REQUEST = "request.json"
    private const val UI_DATA_CLASS =
        "com.grindrapp.android.persistence.model.serverdrivencascade.CascadeProfileUiData"
    private const val GRID_ITEM_CLASS =
        "com.grindrapp.android.cascade.presentation.model.CascadeProfileItemUiModel"
    private const val PROFILE_LOCATION_CLASS =
        "com.grindrapp.android.cascade.domain.model.CascadeProfileLocation"
    private const val PROFILE_ITEM_DATA_CLASS =
        "com.grindrapp.android.cascade.data.model.ProfileItemData"

    private val seq = AtomicLong(0)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GridLabWriter").apply { isDaemon = true }
    }
    private val writerLock = Any()

    @Volatile
    private var installed = false

    @Volatile
    private var writer: OutputStreamWriter? = null

    @Volatile
    private var runId: String = ""

    @Volatile
    private var deviceId: String = ""

    @Volatile
    private var windowId: String = ""

    private val unhooks = mutableListOf<Unhook>()

    /** Call once from [GrindrPlus.initializeCore] after the module classloader exists. */
    fun installIfEnabled(context: Context) {
        if (installed) return
        val dir = labDir(context) ?: return
        if (!File(dir, MARKER).isFile) return

        val request = runCatching {
            File(dir, REQUEST).takeIf { it.isFile }?.readText()?.let(GridLabRequest::fromJson)
        }.getOrNull()
        runId = request?.runId ?: "adhoc-${System.currentTimeMillis()}"
        deviceId = request?.deviceId.orEmpty()
        windowId = request?.windowId.orEmpty()
        val output = File(dir, "session-$runId.jsonl")

        runCatching {
            writer = OutputStreamWriter(FileOutputStream(output, true), Charsets.UTF_8)
            // Host-side lab pulls run as the adb shell user; make the capture
            // readable without root. The file stays in the app's external dir.
            runCatching {
                output.setReadable(true, false)
                output.setWritable(true, false)
            }
            writeLine(
                JSONObject().apply {
                    put("type", "session")
                    put("runId", runId)
                    put("ts", System.currentTimeMillis())
                    put("package", context.packageName)
                    put("versionCode", versionCode(context))
                    put("versionName", BuildConfig.VERSION_NAME)
                    put("lat", request?.lat)
                    put("lon", request?.lon)
                    put("label", request?.label)
                    put("deviceId", deviceId)
                    put("windowId", windowId)
                    put("hostStartedAtMs", request?.hostStartedAtMs)
                }.toString()
            )
        }.onFailure {
            Logger.w("GridLab: cannot open $output: ${it.message}", LogSource.MODULE, TAG)
            return
        }

        val uiDataClass = runCatching {
            findClass(Obfuscation.G.ProfileDetails.CASCADE_PROFILE_UI_DATA.ifEmpty { UI_DATA_CLASS })
        }.getOrNull()
        if (uiDataClass == null) {
            Logger.w("GridLab: $UI_DATA_CLASS not found", LogSource.MODULE, TAG)
        } else {
            // 197500 CascadeProfileUiData is a data class with public fields and no getters.
            // Empty keys keep the legacy getter path for older packs; a non-empty key reads
            // the field instead. distanceText/refreshTimestamp have no 197500 field at all.
            val profileIdField = resolveCascadeField("profileIdField")
            val displayNameField = resolveCascadeField("displayNameField")
            val distanceField = resolveCascadeField("distanceField")
            val distanceTextField = resolveCascadeField("distanceDisplayTextField")
            val isRoamingField = resolveCascadeField("isRoamingField")
            val refreshTimestampField = resolveCascadeField("refreshTimestampField")
            runCatching {
                unhooks += uiDataClass.hookConstructor(HookStage.AFTER) { param ->
                    runCatching {
                        val item: Any = param.thisObject() as Any
                        emit(
                            GridLabEvent(
                                type = "cascade_ui_data",
                                profileId =
                                    readFieldOrCall(item, profileIdField, "getProfileId") as? String,
                                displayName =
                                    readFieldOrCall(item, displayNameField, "getDisplayName") as? String,
                                distance =
                                    (readFieldOrCall(item, distanceField, "getDistance") as? Number)
                                        ?.toDouble(),
                                distanceText =
                                    readFieldOrCall(item, distanceTextField, "getDistanceDisplayText")
                                        as? String,
                                isRoaming =
                                    readFieldOrCall(item, isRoamingField, "getIsRoaming") as? Boolean,
                                refreshTimestamp =
                                    (readFieldOrCall(
                                        item,
                                        refreshTimestampField,
                                        "getRefreshTimestamp"
                                    ) as? Number)?.toLong(),
                            )
                        )
                    }.onFailure {
                        Logger.w("GridLab uiData: ${it.message}", LogSource.MODULE, TAG)
                    }
                }
            }.onFailure {
                Logger.w("GridLab uiData hook failed: ${it.message}", LogSource.MODULE, TAG)
            }
        }

        val gridItemClass = runCatching {
            findClass(resolveLabClass("GridLab.PROFILE_ITEM_UI_MODEL", GRID_ITEM_CLASS))
        }.getOrNull()
        if (gridItemClass == null) {
            Logger.w("GridLab: $GRID_ITEM_CLASS not found (order fallback)", LogSource.MODULE, TAG)
        } else {
            runCatching {
                unhooks += gridItemClass.hookConstructor(HookStage.AFTER) { param ->
                    runCatching {
                        val item: Any = param.thisObject() as Any
                        val bottom = callOrNull(item, "getBottomText")
                        emit(
                            GridLabEvent(
                                type = "cascade_grid_item",
                                uiId = (callOrNull(item, "getId") as? Number)?.toLong(),
                                key = callOrNull(item, "getKey") as? String,
                                pageIndex = (callOrNull(item, "getPageIndex") as? Number)?.toInt(),
                                name = resolveUiText(callOrNull(item, "getName")),
                                nameRaw = callOrNull(item, "getName")?.toString(),
                                bottomText = resolveUiText(callOrNull(bottom, "getText")),
                                bottomTextRaw = bottom?.toString(),
                                captionText = resolveUiText(callOrNull(item, "getCaptionText")),
                                contentType = callOrNull(item, "getContentType") as? String,
                                isRoaming = callOrNull(item, "getIsRoaming") as? Boolean,
                                isOnline = callOrNull(item, "getIsOnline") as? Boolean,
                                isVisiting = callOrNull(item, "getIsVisiting") as? Boolean,
                            )
                        )
                    }.onFailure {
                        Logger.w("GridLab gridItem: ${it.message}", LogSource.MODULE, TAG)
                    }
                }
            }.onFailure {
                Logger.w("GridLab gridItem hook failed: ${it.message}", LogSource.MODULE, TAG)
            }
        }

        val profileLocationClass = runCatching {
            findClass(resolveLabClass("GridLab.CASCADE_PROFILE_LOCATION", PROFILE_LOCATION_CLASS))
        }.getOrNull()
        if (profileLocationClass == null) {
            Logger.w("GridLab: $PROFILE_LOCATION_CLASS not found (no distance source)", LogSource.MODULE, TAG)
        } else {
            runCatching {
                unhooks += profileLocationClass.hookConstructor(HookStage.AFTER) { param ->
                    runCatching {
                        val item: Any = param.thisObject() as Any
                        emit(
                            GridLabEvent(
                                type = "cascade_profile_location",
                                profileId =
                                    (callOrNull(item, "getProfileId") as? Number)?.toLong()?.toString(),
                                displayName = callOrNull(item, "getDisplayName") as? String,
                                fuzzedLat = (callOrNull(item, "getFuzzedLat") as? Number)?.toDouble(),
                                fuzzedLon = (callOrNull(item, "getFuzzedLon") as? Number)?.toDouble(),
                                isRightNow = callOrNull(item, "getIsRightNow") as? Boolean,
                                isFavorite = callOrNull(item, "getIsFavorite") as? Boolean,
                                isPopular = callOrNull(item, "getIsPopular") as? Boolean,
                                unreadCount = (callOrNull(item, "getUnreadCount") as? Number)?.toInt(),
                                onlineUntil = (callOrNull(item, "getOnlineUntil") as? Number)?.toLong(),
                            )
                        )
                    }.onFailure {
                        Logger.w("GridLab profileLocation: ${it.message}", LogSource.MODULE, TAG)
                    }
                }
            }.onFailure {
                Logger.w("GridLab profileLocation hook failed: ${it.message}", LogSource.MODULE, TAG)
            }
        }

        val profileItemDataClass = runCatching {
            findClass(resolveLabClass("GridLab.PROFILE_ITEM_DATA", PROFILE_ITEM_DATA_CLASS))
        }.getOrNull()
        if (profileItemDataClass == null) {
            Logger.w("GridLab: $PROFILE_ITEM_DATA_CLASS not found (no exact distance source)", LogSource.MODULE, TAG)
        } else {
            runCatching {
                unhooks += profileItemDataClass.hookConstructor(HookStage.AFTER) { param ->
                    runCatching {
                        val item: Any = param.thisObject() as Any
                        emit(
                            GridLabEvent(
                                type = "cascade_profile_data",
                                profileId =
                                    (callOrNull(item, "getProfileId") as? Number)?.toLong()?.toString(),
                                displayName = callOrNull(item, "getDisplayName") as? String,
                                distance = (callOrNull(item, "getDistanceMeters") as? Number)?.toDouble(),
                                fuzzedLat = (callOrNull(item, "getFuzzedLat") as? Number)?.toDouble(),
                                fuzzedLon = (callOrNull(item, "getFuzzedLon") as? Number)?.toDouble(),
                                isRoaming = callOrNull(item, "getRoaming") as? Boolean,
                                isFavorite = callOrNull(item, "getFavorite") as? Boolean,
                                isPopular = callOrNull(item, "getIsPopular") as? Boolean,
                                isVisiting = callOrNull(item, "getIsVisiting") as? Boolean,
                                isOnline = (callOrNull(item, "getOnlineUntil") as? Number)
                                    ?.toLong()
                                    ?.let { it > System.currentTimeMillis() },
                                unreadCount = (callOrNull(item, "getUnreadCount") as? Number)?.toInt(),
                                onlineUntil = (callOrNull(item, "getOnlineUntil") as? Number)?.toLong(),
                            )
                        )
                    }.onFailure {
                        Logger.w("GridLab profileData: ${it.message}", LogSource.MODULE, TAG)
                    }
                }
            }.onFailure {
                Logger.w("GridLab profileData hook failed: ${it.message}", LogSource.MODULE, TAG)
            }
        }

        installed = true
        request?.let { applyLocation(it) }
        Logger.i(
            "GridLab active (runId=$runId, hooks=${unhooks.size})",
            LogSource.MODULE,
            TAG,
        )
    }

    /**
     * Workaround for the unreachable location picker: push the spoofed geohash to
     * the same v4 endpoint used by the in-app teleport command. Retries until the
     * HTTP client exists (it is created after the user-session hooks fire).
     */
    private fun applyLocation(request: GridLabRequest) {
        GrindrPlus.executeAsync {
            Config.put("current_location", "${request.lat},${request.lon}")
            val geohash = Utils.coordsToGeoHash(request.lat, request.lon)
            repeat(15) {
                val scheduled = runCatching {
                    GrindrPlus.httpClient.updateLocation(geohash, silent = true)
                    true
                }.getOrDefault(false)
                if (scheduled) return@executeAsync
                delay(2_000)
            }
            Logger.w("GridLab: HTTP client not ready for location update", LogSource.MODULE, TAG)
        }
    }

    /** Called by the hot-reload drain; safe when never installed. */
    fun cleanup() {
        unhooks.forEach { runCatching { it.unhook() } }
        unhooks.clear()
        installed = false
        executor.execute {
            synchronized(writerLock) {
                runCatching { writer?.flush() }
                runCatching { writer?.close() }
                writer = null
            }
        }
        Logger.i("GridLab cleaned up", LogSource.MODULE, TAG)
    }

    private fun emit(partial: GridLabEvent) {
        val event = partial.copy(
            runId = runId,
            seq = seq.incrementAndGet(),
            ts = System.currentTimeMillis(),
            activity = GrindrPlus.currentActivity?.javaClass?.name,
            forced = Config.get("forced_coordinates", "") as? String,
            deviceId = deviceId.ifEmpty { null },
            windowId = windowId.ifEmpty { null },
        )
        writeLine(event.toJson().toString())
    }

    private fun writeLine(line: String) {
        executor.execute {
            synchronized(writerLock) {
                runCatching {
                    val out = writer ?: return@runCatching
                    out.write(line)
                    out.write("\n")
                    out.flush()
                }.onFailure {
                    Logger.w("GridLab write: ${it.message}", LogSource.MODULE, TAG)
                }
            }
        }
    }

    private fun resolveUiText(value: Any?): String? {
        if (value == null) return null
        val method = value.javaClass.methods.firstOrNull {
            it.name == "b" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Context::class.java
        }
        if (method != null) {
            runCatching {
                method.isAccessible = true
                return method.invoke(value, GrindrPlus.context) as? String
            }
        }
        return value.toString().takeIf { it != "Empty" }
    }

    private fun callOrNull(obj: Any?, method: String): Any? {
        if (obj == null) return null
        return runCatching {
            obj.javaClass.getMethod(method).apply { isAccessible = true }.invoke(obj)
        }.getOrNull()
    }

    /** Field name from the active pack for a `ProfileDetails.CASCADE_PROFILE_UI_DATA.*` key. */
    private fun resolveCascadeField(suffix: String): String =
        MappingDictionary.resolveOptional("ProfileDetails.CASCADE_PROFILE_UI_DATA.$suffix", "")

    /**
     * Read [fieldName] when the pack provides one, else fall back to the legacy getter
     * (older packs still expose getters on the non-obfuscated data class).
     */
    private fun readFieldOrCall(item: Any, fieldName: String, legacyMethod: String): Any? {
        if (fieldName.isEmpty()) return callOrNull(item, legacyMethod)
        return runCatching { getObjectField(item, fieldName) }.getOrNull()
    }

    /**
     * Lab classes are resolved from the active mapping pack when present, with a
     * literal fallback for the 26.x cascade models. Missing pack keys must not
     * disable the lab observer.
     */
    private fun resolveLabClass(key: String, fallback: String): String {
        val packed = MappingDictionary.current?.symbols?.get(key)?.name
        return if (packed.isNullOrBlank()) fallback else packed
    }

    private fun findClass(name: String): Class<*> = GrindrPlus.loadClass(name)

    private fun labDir(context: Context): File? =
        context.getExternalFilesDir(null)?.resolve(DIR_NAME)?.also { it.mkdirs() }

    @Suppress("DEPRECATION")
    private fun versionCode(context: Context): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
    }
}
