package dev.fatter.gpp.lab

import org.json.JSONObject
import java.util.zip.ZipFile

/**
 * Pack-driven PairIP runtime-engine config (2026-11-28 consolidation).
 *
 * One pack per host `versionCode`, resolved remote -> module assets:
 * - remote: the `pairip_engine_pack` string in the manager -> module remote
 *   preferences (`grindmod_alloy`);
 * - assets: `assets/pairip-engine/<versionCode>.json` in the module APK.
 *
 * The pack declares whether the engine is enabled for that host version
 * (`enabled`); a missing/invalid pack is a soft skip (`not_requested`), never
 * an abort. The `gpp.mapsan.*` system properties remain lab overrides.
 */
internal data class PairIpEnginePack(
    val versionCode: Int,
    val enabled: Boolean,
    val mode: String,
    val rules: Int,
    val dump: Boolean,
    val prctlSeccomp: Boolean,
    val rewriteMapFiles: Boolean,
    val notes: String,
)

internal object PairIpEnginePackLoader {
    const val ASSET_DIR = "pairip-engine"
    const val REMOTE_KEY = "pairip_engine_pack"
    private const val SCHEMA_VERSION = 1
    private const val MODE_SANITIZE = "sanitize"

    /**
     * Resolve the pack for [versionCode]. [remoteJson] is the manager-pushed
     * pack (may be null); the module asset is the fallback.
     */
    fun load(modulePath: String, versionCode: Int, remoteJson: String?): PairIpEnginePack? {
        if (versionCode <= 0) return null
        parse(remoteJson, versionCode)?.let { return it }
        val asset = "assets/$ASSET_DIR/$versionCode.json"
        // Module classloader: reads the actually-loaded APK, robust to a stale
        // moduleApplicationInfo after an APK update (Vector cache).
        val classLoaderJson = runCatching {
            PairIpEnginePackLoader::class.java.classLoader
                ?.getResourceAsStream(asset)
                ?.bufferedReader()
                ?.use { it.readText() }
        }.getOrNull()
        android.util.Log.i(
            "GppEngine",
            "pack asset=$asset clJson=${classLoaderJson != null} modulePath=$modulePath",
        )
        parse(classLoaderJson, versionCode)?.let { return it }
        if (modulePath.isBlank()) return null
        return runCatching {
            ZipFile(modulePath).use { zip ->
                val entry = zip.getEntry(asset) ?: return null
                val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                parse(text, versionCode)
            }
        }.getOrNull()
    }

    fun parse(text: String?, versionCode: Int): PairIpEnginePack? {
        if (text.isNullOrBlank()) return null
        return runCatching {
            val o = JSONObject(text)
            if (o.optInt("schemaVersion", 0) != SCHEMA_VERSION) return null
            if (o.optInt("versionCode", -1) != versionCode) return null
            val mode = o.optString("mode", MODE_SANITIZE)
            if (mode != MODE_SANITIZE) return null
            PairIpEnginePack(
                versionCode = versionCode,
                enabled = o.optBoolean("enabled", false),
                mode = mode,
                rules = o.optInt("rules", 0),
                dump = o.optBoolean("dump", false),
                prctlSeccomp = o.optBoolean("prctlSeccomp", true),
                rewriteMapFiles = o.optBoolean("rewriteMapFiles", false),
                notes = o.optString("notes", ""),
            )
        }.getOrNull()
    }
}
