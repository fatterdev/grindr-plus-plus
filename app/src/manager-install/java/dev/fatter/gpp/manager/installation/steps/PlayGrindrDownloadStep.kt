package dev.fatter.gpp.manager.installation.steps

import android.content.Context
import com.aurora.gplayapi.PlayClient
import com.aurora.gplayapi.model.AppFile
import dev.fatter.gpp.manager.play.PlayStoreSession
import dev.fatter.gpp.manager.utils.DownloadResult
import dev.fatter.gpp.manager.utils.download
import dev.fatter.gpp.manager.utils.validateFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Downloads Grindr split APKs from Google Play using Aurora OSS gplayapi 4
 * (dispenser-authenticated session with anonymous checkin fallback), then zips them
 * for [ExtractBundleStep].
 *
 * Replaces CDN URL downloads when [grindrUrl] is blank — no Aurora Store app, no APK host.
 *
 * Pack-aware: prefer the highest versionCode listed in assets `mappings/index.json` when
 * Play delivery allows it (see ADR 0003). Soft-fail back to Play tip on delivery errors.
 * No BuildConfig / hardcoded Grindr tip destiny.
 *
 * [requestedVersionCode] is an explicit, opt-in override used by lab probes; `0` keeps the
 * production pack-aware behavior. It never becomes the product default.
 */
class PlayGrindrDownloadStep(
    private val bundleFile: File,
    private val requestedVersionCode: Long = 0L,
    private val fallbackToTipOnFailure: Boolean = true,
    /**
     * Transport injection for lab probes (default = product fetch2 downloader). A lab probe
     * can pass a sequential downloader when fetch2's parallel downloader hits TLS errors.
     */
    private val downloadFile: suspend (Context, File, String, Print) -> DownloadResult =
        { context, out, url, print -> download(context, out, url, print) },
) : BaseStep() {

    override val name = "Downloading Grindr (Play)"

    override suspend fun doExecute(context: Context, print: Print) {
        val explicitRequest = requestedVersionCode > 0L
        if (!explicitRequest &&
            bundleFile.exists() && bundleFile.length() > 0 && validateFile(bundleFile)
        ) {
            print("Existing Grindr bundle found, skipping Play download")
            return
        }

        val preferredVersionCode = if (explicitRequest) 0L else preferredPackVersionCode(context)

        print("Authenticating with Play (anonymous session)...")
        val play = try {
            PlayStoreSession.createClient(context)
        } catch (e: Exception) {
            throw IOException(
                "Play session failed (${e.message}). " +
                    "Check network / Cloudflare, or use Custom Files with a local Grindr APK.",
                e
            )
        }

        print("Fetching Grindr details from Play...")
        val app = try {
            play.apps.details(PlayStoreSession.GRINDR_PACKAGE)
        } catch (e: Exception) {
            throw IOException("Play app details failed: ${e.message}", e)
        }

        val tipVersionCode = app.versionCode
        print(
            "Play app details: ${app.displayName} versionCode=$tipVersionCode " +
                "versionName=${app.versionName}"
        )

        val versionCode = deliveryTargetVersionCode(
            requested = requestedVersionCode,
            packPreferred = preferredVersionCode,
            tip = tipVersionCode,
        )
        if (versionCode <= 0L) {
            throw IOException("Play returned invalid versionCode for Grindr")
        }

        if (explicitRequest) {
            print(
                "Explicit versionCode request=$requestedVersionCode " +
                    "(lab override; fallbackToTip=$fallbackToTipOnFailure)"
            )
        } else if (preferredVersionCode > 0L) {
            if (tipVersionCode == preferredVersionCode) {
                print(
                    "Play tip matches preferred target versionCode=$versionCode " +
                        "(align tip with a mapping pack when possible)"
                )
            } else {
                print(
                    "Play tip versionCode=$tipVersionCode differs from preferred " +
                        "mapping-pack versionCode=$preferredVersionCode — " +
                        "soft-preferring pack for delivery"
                )
            }
        }

        val softPreferTarget = versionCode != tipVersionCode && tipVersionCode > 0L
        val offerType = if (app.offerType > 0) app.offerType else 1
        print("Requesting delivery for ${app.displayName} vc=$versionCode ot=$offerType...")

        val files = try {
            resolveDelivery(play, versionCode, offerType)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            print("Play delivery FAILED for vc=$versionCode: ${describe(e)}")
            val mayFallBack = softPreferTarget && (!explicitRequest || fallbackToTipOnFailure)
            if (!mayFallBack) {
                throw IOException("Play purchase/delivery failed for vc=$versionCode: ${describe(e)}", e)
            }

            print("Falling back to Play tip=$tipVersionCode")
            print("Requesting delivery for ${app.displayName} vc=$tipVersionCode ot=$offerType...")
            try {
                resolveDelivery(play, tipVersionCode, offerType)
            } catch (fallback: CancellationException) {
                throw fallback
            } catch (fallback: Exception) {
                print("Play delivery FAILED for tip vc=$tipVersionCode: ${describe(fallback)}")
                throw IOException(
                    "Play purchase/delivery failed for tip vc=$tipVersionCode: ${describe(fallback)}",
                    fallback
                )
            }
        }

        print("Play delivery returned ${files.size} file(s):")
        files.forEachIndexed { index, file ->
            print(
                "  (${index + 1}) type=${file.type} name=${file.name} " +
                    "vc=${file.versionCode} size=${file.size}"
            )
        }

        val apkFiles = files.filter {
            it.url.isNotBlank() &&
                (it.type == AppFile.Type.BASE || it.type == AppFile.Type.SPLIT)
        }
        if (apkFiles.isEmpty()) {
            throw IOException("Play returned no APK splits (${files.size} file(s))")
        }

        print("Downloading ${apkFiles.size} split(s) from Play CDN...")
        val workDir = File(bundleFile.parentFile, "play-grindr-tmp").also {
            it.deleteRecursively()
            it.mkdirs()
        }

        try {
            for ((index, playFile) in apkFiles.withIndex()) {
                val fileName = playFile.name.ifBlank { "split-$index.apk" }
                    .let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
                val out = File(workDir, fileName)
                print(
                    "  (${index + 1}/${apkFiles.size}) ${out.name} " +
                        "vc=${playFile.versionCode} (${playFile.size / 1024}KB)"
                )
                val result = downloadFile(context, out, playFile.url, print)
                if (!result.success || !out.exists() || out.length() <= 0) {
                    throw IOException("Failed to download ${out.name}: ${result.reason}")
                }
            }

            print("Packaging splits into bundle archive...")
            if (bundleFile.exists()) bundleFile.delete()
            ZipOutputStream(FileOutputStream(bundleFile)).use { zip ->
                workDir.listFiles()?.filter { it.extension.equals("apk", true) }?.forEach { apk ->
                    zip.putNextEntry(ZipEntry(apk.name))
                    apk.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }

            if (!bundleFile.exists() || bundleFile.length() <= 0) {
                throw IOException("Failed to write Grindr bundle zip")
            }
            print("Grindr Play download complete (${bundleFile.length() / 1024 / 1024}MB)")
        } finally {
            workDir.deleteRecursively()
        }
    }

    private suspend fun resolveDelivery(
        play: PlayClient,
        versionCode: Long,
        offerType: Int,
    ): List<AppFile> = play.delivery.resolve(
        packageName = PlayStoreSession.GRINDR_PACKAGE,
        versionCode = versionCode,
        offerType = offerType,
    )

    /** Includes the exception class so Play refusals are reproducible from logs. */
    private fun describe(e: Exception): String =
        "${e.javaClass.simpleName}: ${e.message ?: "no message"}"

    companion object {
        /**
         * Delivery target selection, pure so it is unit-testable.
         *
         * Explicit lab request wins; otherwise the newest pack-known versionCode; otherwise
         * Play's tip. A result of `0` means no valid target was available.
         */
        fun deliveryTargetVersionCode(
            requested: Long,
            packPreferred: Long,
            tip: Long,
        ): Long = when {
            requested > 0L -> requested
            packPreferred > 0L -> packPreferred
            else -> tip
        }

        /** Highest versionCode from embedded mapping index; 0 if unavailable. */
        fun preferredPackVersionCode(context: Context): Long {
            return try {
                context.assets.open("mappings/index.json").bufferedReader().use { reader ->
                    val packs = JSONObject(reader.readText()).getJSONArray("packs")
                    var max = 0L
                    for (i in 0 until packs.length()) {
                        val code = packs.getJSONObject(i).optLong("versionCode", 0L)
                        if (code > max) max = code
                    }
                    max
                }
            } catch (_: Exception) {
                0L
            }
        }
    }
}
