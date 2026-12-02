package dev.fatter.gpp.lab

import android.util.Log
import java.lang.reflect.Modifier
import java.util.zip.ZipFile
import org.json.JSONObject

private const val TAG = "GppPairIpSeed"
private const val SEED_ASSET_195444 = "assets/pairip-seeds-195444.json"

/**
 * LAB ONLY - provision the PairIP string-bag values without running the startup VM.
 *
 * The 195444 startup VM resolves its own APK identity (`/proc/self/map_files` inode
 * walk) and folds it into the constant-table hash; a re-signed clone cannot reproduce
 * that index, so the first VM run faults at `libpairipcore+0x6ef60`. Stubbing
 * `StartupLauncher.launch` avoids the crash but leaves ~1 500 static String fields
 * null (first NPE: `BAQMXggXVheeE.GnX` in Firebase init).
 *
 * This seed sets those fields from a JSON map extracted from the running **stock**
 * 195444 app (see `tmp-grid-lab/pairip-195444/pairip-seeds-195444.json`). It is a
 * lab workaround, not a product bypass: the VM is not run, and the values are
 * build-specific.
 */
fun installPairIpStringSeeds(
    classLoader: ClassLoader,
    moduleApk: String,
    packageName: String,
    assetName: String = SEED_ASSET_195444,
): Int {
    if (moduleApk.isEmpty()) {
        Log.w(TAG, "module APK path empty, skip")
        return 0
    }
    val json = try {
        ZipFile(moduleApk).use { zip ->
            val entry = zip.getEntry(assetName) ?: run {
                Log.w(TAG, "asset $assetName missing in $moduleApk")
                return 0
            }
            zip.getInputStream(entry).use { it.readBytes() }
        }
    } catch (t: Throwable) {
        Log.e(TAG, "read seed asset failed: ${t.message}")
        return 0
    }

    val root = try {
        JSONObject(String(json, Charsets.UTF_8))
    } catch (t: Throwable) {
        Log.e(TAG, "parse seed JSON failed: ${t.message}")
        return 0
    }

    var seeded = 0
    var classes = 0
    val classNames = root.keys()
    while (classNames.hasNext()) {
        val className = classNames.next()
        val fields = root.optJSONObject(className) ?: continue
        val clazz = try {
            Class.forName(className, false, classLoader)
        } catch (t: Throwable) {
            Log.w(TAG, "class load failed $className: ${t.message}")
            continue
        }
        var classSeeded = 0
        val fieldNames = fields.keys()
        while (fieldNames.hasNext()) {
            val fieldName = fieldNames.next()
            val value = fields.optString(fieldName, "")
            try {
                val field = clazz.getDeclaredField(fieldName)
                if (!Modifier.isStatic(field.modifiers) || field.type != String::class.java) {
                    continue
                }
                field.isAccessible = true
                field.set(null, value)
                seeded++
                classSeeded++
            } catch (t: Throwable) {
                Log.w(TAG, "field failed $className.$fieldName: ${t.message}")
            }
        }
        if (classSeeded > 0) {
            classes++
            Log.i(TAG, "seeded $className fields=$classSeeded")
        }
    }
    Log.i(TAG, "done pkg=$packageName classes=$classes fields=$seeded")
    return seeded
}
