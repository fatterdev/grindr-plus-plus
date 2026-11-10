package dev.fatter.gpp.manager.lab

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.aurora.gplayapi.device.DeviceProfile
import com.aurora.gplayapi.device.DeviceRegistry
import dev.fatter.gpp.manager.installation.steps.PlayGrindrDownloadStep
import dev.fatter.gpp.manager.installation.steps.Print
import dev.fatter.gpp.manager.play.PlayStoreSession
import java.io.File
import java.security.MessageDigest
import java.util.Properties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * LAB ONLY — debug (`morpheDebug`) builds, never shipped.
 *
 * Exercises [PlayGrindrDownloadStep] with an explicit Grindr versionCode so a Play
 * delivery refusal/success can be reproduced from adb without touching the product
 * Install flow. Writes a bundle + line log under the app's external files dir:
 *
 *   /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/
 *
 * Usage:
 *   adb shell am start -n dev.fatter.gpp.morphe/dev.fatter.gpp.manager.lab.GplayProbeActivity \
 *     --ei version_code 187695 --ez fallback_to_tip false --es label gplay-187695
 *
 * Read logs with `adb logcat -s GppGplayProbe` or pull the `.log` file.
 */
class GplayProbeActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val requested = intent.getLongExtra(EXTRA_VERSION_CODE, DEFAULT_VERSION_CODE)
        val fallback = intent.getBooleanExtra(EXTRA_FALLBACK_TO_TIP, false)
        val label = intent.getStringExtra(EXTRA_LABEL) ?: "probe-$requested"

        val outDir = (getExternalFilesDir(null) ?: filesDir).let { File(it, "lab-gplay") }
        outDir.mkdirs()
        val bundle = File(outDir, "$label.zip")
        val logFile = File(outDir, "$label.log")
        logFile.writeText("")

        val print: Print = { line ->
            Log.i(TAG, line)
            logFile.appendText(line + "\n")
        }

        print("PROBE_START requested=$requested fallbackToTip=$fallback bundle=${bundle.absolutePath}")

        if (intent.getBooleanExtra(EXTRA_DUMP_ONLY, false)) {
            scope.launch {
                try {
                    val profile = labDeviceProfile()
                    print("DUMP deviceProfile=${profile?.id ?: "product-default"}")
                    val play = PlayStoreSession.createClient(
                        context = this@GplayProbeActivity,
                        deviceProfileOverride = profile,
                    )
                    val app = play.apps.details(PlayStoreSession.GRINDR_PACKAGE)
                    print("DUMP app versionCode=${app.versionCode} versionName=${app.versionName}")
                    val offerType = if (app.offerType > 0) app.offerType else 1
                    val files = play.delivery.resolve(
                        packageName = PlayStoreSession.GRINDR_PACKAGE,
                        versionCode = requested,
                        offerType = offerType,
                    )
                    val json = JSONObject().apply {
                        put("requestedVersionCode", requested)
                        put("tipVersionCode", app.versionCode)
                        put("tipVersionName", app.versionName)
                        put("resolvedAtEpochMs", System.currentTimeMillis())
                        put("files", JSONArray().apply {
                            files.forEach { file ->
                                put(JSONObject().apply {
                                    put("name", file.name)
                                    put("type", file.type.toString())
                                    put("size", file.size)
                                    put("versionCode", file.versionCode)
                                    put("sha256", file.sha256)
                                    put("url", file.url)
                                })
                            }
                        })
                    }
                    val dumpFile = File(outDir, "$label-urls.json")
                    dumpFile.writeText(json.toString(2))
                    print("DUMP_RESULT=SUCCESS file=${dumpFile.absolutePath} files=${files.size}")
                } catch (t: Throwable) {
                    print("DUMP_RESULT=FAILURE ${t.javaClass.name}: ${t.message}")
                }
                runOnUiThread { finish() }
            }
            return
        }

        scope.launch {
            val success = try {
                PlayGrindrDownloadStep(
                    bundleFile = bundle,
                    requestedVersionCode = requested,
                    fallbackToTipOnFailure = fallback,
                    downloadFile = { context, out, url, print ->
                        LabSequentialDownload.download(context, out, url, print)
                    },
                ).execute(this@GplayProbeActivity, print)
                true
            } catch (t: Throwable) {
                print("PROBE_EXCEPTION ${t.javaClass.name}: ${t.message}")
                false
            }

            if (success) {
                print(
                    "PROBE_RESULT=SUCCESS bundle=${bundle.absolutePath} " +
                        "size=${bundle.length()} sha256=${sha256(bundle)}"
                )
            } else {
                print("PROBE_RESULT=FAILURE requested=$requested")
            }
            runOnUiThread { finish() }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun labDeviceProfile(): DeviceProfile? {
        val path = intent.getStringExtra(EXTRA_DEVICE_PROPERTIES) ?: return null
        val file = File(path)
        if (!file.isFile) {
            Log.w(TAG, "device properties not found: $path")
            return null
        }
        val props = Properties()
        file.inputStream().use { props.load(it) }
        return DeviceRegistry.parse(file.nameWithoutExtension, props)
    }

    private fun sha256(file: File): String {
        if (!file.isFile) return "missing"
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            "error:${e.message}"
        }
    }

    companion object {
        private const val TAG = "GppGplayProbe"
        private const val DEFAULT_VERSION_CODE = 187695L
        const val EXTRA_VERSION_CODE = "version_code"
        const val EXTRA_FALLBACK_TO_TIP = "fallback_to_tip"
        const val EXTRA_LABEL = "label"
        const val EXTRA_DUMP_ONLY = "dump_only"
        const val EXTRA_DEVICE_PROPERTIES = "device_properties"
    }
}
