package dev.fatter.gpp.manager.installation.steps

import android.content.Context
import com.aurora.gplayapi.model.AppFile
import dev.fatter.gpp.manager.play.PlayStoreSession
import dev.fatter.gpp.manager.utils.download
import dev.fatter.gpp.manager.utils.validateFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
 */
class PlayGrindrDownloadStep(
    private val bundleFile: File,
    /** Explicit host version selected in the Install screen; null keeps the pack/tip heuristic. */
    private val targetVersionCode: Long? = null,
) : BaseStep() {

    override val name = "Downloading Grindr (Play)"

    override suspend fun doExecute(context: Context, print: Print) {
        if (bundleFile.exists() && bundleFile.length() > 0 && validateFile(bundleFile)) {
            print("Existing Grindr bundle found, skipping Play download")
            return
        }

        val requestedVersionCode = targetVersionCode ?: 0L
        val preferredVersionCode = if (requestedVersionCode == 0L) {
            preferredPackVersionCode(context)
        } else {
            0L
        }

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
        var versionCode = deliveryTargetVersionCode(
            requested = requestedVersionCode,
            packPreferred = preferredVersionCode,
            tip = tipVersionCode,
        )
        val softPreferTarget = requestedVersionCode == 0L &&
            preferredVersionCode > 0L &&
            tipVersionCode > 0L &&
            preferredVersionCode != tipVersionCode

        when {
            requestedVersionCode > 0L -> {
                print("Requested host versionCode=$requestedVersionCode (Play tip=$tipVersionCode)")
            }
            preferredVersionCode > 0L && tipVersionCode == preferredVersionCode -> {
                print(
                    "Play tip matches preferred target versionCode=$versionCode " +
                        "(align tip with a mapping pack when possible)"
                )
            }
            preferredVersionCode > 0L -> {
                print(
                    "Play tip versionCode=$tipVersionCode differs from preferred " +
                        "mapping-pack versionCode=$preferredVersionCode — " +
                        "soft-preferring pack for delivery"
                )
            }
        }
        if (versionCode <= 0L) {
            throw IOException("Play returned invalid versionCode for Grindr")
        }

        val offerType = if (app.offerType > 0) app.offerType else 1
        print("Requesting delivery for ${app.displayName} vc=$versionCode ot=$offerType...")

        val files = try {
            play.delivery.resolve(
                packageName = PlayStoreSession.GRINDR_PACKAGE,
                versionCode = versionCode,
                offerType = offerType,
            )
        } catch (e: Exception) {
            if (targetVersionCode != null) {
                throw IOException(
                    "Requested Grindr version $targetVersionCode is not available from " +
                        "Play/Aurora: ${e.message}",
                    e,
                )
            }
            if (softPreferTarget) {
                print(
                    "Preferred versionCode=$preferredVersionCode delivery failed " +
                        "(${e.message}); falling back to Play tip=$tipVersionCode"
                )
                versionCode = tipVersionCode
                print("Requesting delivery for ${app.displayName} vc=$versionCode ot=$offerType...")
                try {
                    play.delivery.resolve(
                        packageName = PlayStoreSession.GRINDR_PACKAGE,
                        versionCode = versionCode,
                        offerType = offerType,
                    )
                } catch (fallback: Exception) {
                    throw IOException(
                        "Play purchase/delivery failed for tip vc=$tipVersionCode: ${fallback.message}",
                        fallback
                    )
                }
            } else {
                throw IOException("Play purchase/delivery failed: ${e.message}", e)
            }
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
                print("  (${index + 1}/${apkFiles.size}) ${out.name} (${playFile.size / 1024}KB)")
                var result = download(context, out, playFile.url, print)
                if (!result.success) {
                    print("Retrying ${out.name} after ${result.reason}")
                    out.delete()
                    result = download(context, out, playFile.url, print)
                }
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
