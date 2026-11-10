package dev.fatter.gpp.manager.lab

import android.content.Context
import dev.fatter.gpp.manager.installation.steps.Print
import dev.fatter.gpp.manager.utils.DownloadResult
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * LAB ONLY — sequential OkHttp downloader for Play CDN files.
 *
 * The product fetch2 downloader uses `FileDownloaderType.PARALLEL`; on the emulator it
 * reproducibly ends a 111 MB Play base.apk with
 * `SSLProtocolException ... BAD_DECRYPT / DECRYPTION_FAILED_OR_BAD_RECORD_MAC`
 * and surfaces `UNKNOWN_IO_ERROR`. A single streaming GET avoids the range-request path.
 * Product default is unchanged; only [GplayProbeActivity] injects this.
 */
object LabSequentialDownload {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun download(
        context: Context,
        out: File,
        url: String,
        print: Print,
    ): DownloadResult = withContext(Dispatchers.IO) {
        try {
            out.parentFile?.mkdirs()
            val request = Request.Builder().url(url).get().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext DownloadResult.failure(
                        "HTTP ${response.code} ${response.message}"
                    )
                }
                val body = response.body
                    ?: return@withContext DownloadResult.failure("empty response body")
                val total = body.contentLength()
                print(
                    "Sequential download start: ${out.name} " +
                        "(${if (total > 0) total / 1024 else -1}KB)"
                )
                body.byteStream().use { input ->
                    out.outputStream().use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var downloaded = 0L
                        var nextReport = 16L * 1024 * 1024
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (downloaded >= nextReport) {
                                val pct = if (total > 0) downloaded * 100 / total else 0
                                print(
                                    "Sequential download ${out.name}: $pct% " +
                                        "($downloaded/$total B)"
                                )
                                nextReport += 16L * 1024 * 1024
                            }
                        }
                    }
                }
                val length = out.length()
                if (length <= 0) {
                    return@withContext DownloadResult.failure("empty file")
                }
                if (total > 0 && length != total) {
                    return@withContext DownloadResult.failure(
                        "size mismatch $length/$total"
                    )
                }
                print("Sequential download complete: ${out.name} ($length B)")
                DownloadResult.success()
            }
        } catch (e: Exception) {
            DownloadResult.failure("${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
