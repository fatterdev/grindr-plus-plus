package dev.fatter.gpp.lab

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import dev.fatter.gpp.BuildConfig
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.compat.XposedHelpers
import dev.fatter.gpp.utils.hook
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import org.json.JSONObject

private const val TAG = "GppVmPatch"
private const val PACK_ASSET_DIR = "pairip-vm-patches"
private const val PACK_SCHEMA_VERSION = 1
private const val FNV_OFFSET_BASIS = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
private const val FNV_PRIME = 0x100000001b3L

/**
 * LAB ONLY (197500): generic in-memory PairIP VM program patch.
 *
 * Hooks [com.pairip.VmDecryptor.decrypt] AFTER (primary, pure Java) and
 * [com.pairip.VMRunner.executeVM] BEFORE (secondary, native-method hook). The
 * returned `byte[]` is the exact array the native `executeVM` copies at
 * `libpairipcore+0x698FC` before the interpreter starts. The on-disk asset and
 * the library `.text` are never modified.
 *
 * The pack is versionCode-keyed and lives in
 * `assets/pairip-vm-patches/<versionCode>.json` in the module APK. The first
 * iteration ships an inert 197500 entry (offset 377229, `0x7D -> 0x7C`) to prove
 * the hook fires; the functional branch offset is supplied later as a one-line
 * pack change.
 *
 * Fail-safe: length + magic + fingerprint + original bytes + range are checked
 * before any write; a failed post-fingerprint restores the original bytes.
 */
object PairIpVmPatch {
    private val installed = AtomicBoolean(false)

    /**
     * Install the two hooks for [packageName]. Returns true when at least one
     * hook was installed. Safe to call repeatedly; only the first call installs.
     */
    fun install(
        classLoader: ClassLoader,
        packageName: String,
        modulePath: String,
        versionCode: Int,
    ): Boolean {
        if (!installed.compareAndSet(false, true)) return true

        val pack = loadPack(modulePath, versionCode)
        if (pack == null) {
            Log.i(TAG, "skip reason=no-pack pkg=$packageName versionCode=$versionCode")
            return false
        }
        val engine = PairIpVmPatchEngine(pack) { line -> Log.i(TAG, line) }

        if (BuildConfig.PAIRIP_LAB_STOCK_APK_FD) {
            runCatching { installStockApkBaseHook(classLoader) }
                .onFailure { Log.w(TAG, "lab stock-apk base hook failed: ${describe(it)}") }
        }

        var primary = false
        runCatching {
            val clazz = XposedHelpers.findClassIfExists("com.pairip.VmDecryptor", classLoader)
                ?: error("com.pairip.VmDecryptor absent")
            val method = XposedHelpers.findMethodExact(
                clazz,
                "decrypt",
                ByteArray::class.java,
                Int::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
            )
            method.hook(HookStage.AFTER) { param ->
                runCatching {
                    val bytes = param.getResult() as? ByteArray ?: return@runCatching
                    engine.apply(bytes)
                }.onFailure { error ->
                    Log.w(TAG, "decrypt hook body failed: ${describe(error)}")
                }
            }
            primary = true
            Log.i(TAG, "hook decrypt installed pkg=$packageName")
        }.onFailure { error ->
            Log.w(TAG, "decrypt hook unavailable: ${describe(error)}")
        }

        var secondary = false
        runCatching {
            val clazz = XposedHelpers.findClassIfExists("com.pairip.VMRunner", classLoader)
                ?: error("com.pairip.VMRunner absent")
            val method = XposedHelpers.findMethodExact(
                clazz,
                "executeVM",
                ByteArray::class.java,
                Array<Any>::class.java,
            )
            method.hook(HookStage.BEFORE) { param ->
                runCatching {
                    val bytes = param.args().getOrNull(0) as? ByteArray ?: return@runCatching
                    engine.apply(bytes)
                }.onFailure { error ->
                    Log.w(TAG, "executeVM hook body failed: ${describe(error)}")
                }
            }
            secondary = true
            Log.i(TAG, "hook executeVM installed pkg=$packageName")
        }.onFailure { error ->
            Log.w(TAG, "executeVM hook unavailable: ${describe(error)}")
        }

        return primary || secondary
    }

    /**
     * Host `versionCode` for [packageName]. `onPackageLoaded` runs before the
     * `Application` exists, so use the `ActivityThread` system context's
     * package manager (the static `getPackageManager()` returns the hidden
     * `IPackageManager`, not a public `PackageManager`).
     */
    fun hostVersionCode(packageName: String): Int {
        val threadClass = Class.forName("android.app.ActivityThread")
        val thread = threadClass.getDeclaredMethod("currentActivityThread").invoke(null)
        val getSystemContext = threadClass.getDeclaredMethod("getSystemContext")
            .apply { isAccessible = true }
        val context = getSystemContext.invoke(thread) as Context
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, 0)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION")
            info.versionCode
        }
    }

    private fun loadPack(modulePath: String, versionCode: Int): PairIpVmPack? {
        if (modulePath.isBlank()) {
            Log.w(TAG, "module APK path empty, skip reason=no-pack")
            return null
        }
        val json = runCatching {
            ZipFile(modulePath).use { zip ->
                val asset = "assets/$PACK_ASSET_DIR/$versionCode.json"
                val entry = zip.getEntry(asset) ?: zip.getEntry("$PACK_ASSET_DIR/$versionCode.json")
                    ?: error("$asset missing")
                zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
        }.getOrElse { error ->
            Log.w(TAG, "pack read failed: ${describe(error)}")
            return null
        }
        val pack = runCatching { parsePairIpVmPack(json, versionCode) }
            .onFailure { error -> Log.w(TAG, "pack parse failed: ${describe(error)}") }
            .getOrNull()
        if (pack != null) {
            Log.i(TAG, "pack loaded versionCode=$versionCode programs=${pack.programs.size}")
        }
        return pack
    }

    /**
     * LAB ONLY (197500): the VM's native APK check reads the clone's own APK
     * through `/proc/self/fd/<n>`; the clone is Manager-signed, so the check
     * fails. Make `VMRunner.openBaseApk()` return a `ZipFile` of the stock
     * Play APK: the startup asset is identical, and the VM's native check then
     * reads the Play-signed APK's fd/signing block.
     */
    private fun installStockApkBaseHook(classLoader: ClassLoader) {
        val path = stockApkPath()
        val clazz = XposedHelpers.findClassIfExists("com.pairip.VMRunner", classLoader)
            ?: error("com.pairip.VMRunner absent")
        val method = clazz.declaredMethods.firstOrNull {
            it.name == "openBaseApk" && it.parameterCount == 0
        } ?: error("VMRunner.openBaseApk absent")
        method.hook(HookStage.BEFORE) { param ->
            runCatching { ZipFile(path) }
                .onSuccess { param.setResult(it) }
                .onFailure { Log.w(TAG, "stock apk open failed: ${describe(it)}") }
        }
        Log.i(TAG, "lab stock-apk base hook: $path")
    }

    private fun stockApkPath(): String {
        val threadClass = Class.forName("android.app.ActivityThread")
        val thread = threadClass.getDeclaredMethod("currentActivityThread").invoke(null)
        val getSystemContext = threadClass.getDeclaredMethod("getSystemContext")
            .apply { isAccessible = true }
        val context = getSystemContext.invoke(thread) as Context
        return context.packageManager.getApplicationInfo("com.grindrapp.android", 0).sourceDir
    }

    private fun describe(error: Throwable): String =
        error.message ?: error.javaClass.simpleName
}

internal class PairIpVmPack(
    val schemaVersion: Int,
    val versionCode: Int,
    val programs: List<PairIpVmProgram>,
)

internal class PairIpVmProgram(
    val name: String,
    val length: Int,
    val magic: ByteArray,
    val sha256: String?,
    val sha256After: String?,
    val fnv1a64Before: Long?,
    val fnv1a64After: Long?,
    val patches: List<PairIpVmBytePatch>,
) {
    fun hasMagic(bytes: ByteArray): Boolean =
        bytes.size >= magic.size && magic.indices.all { bytes[it] == magic[it] }

    fun matchesBefore(fnv: Long, sha: String): Boolean {
        if (fnv1a64Before != null && fnv != fnv1a64Before) return false
        if (sha256 != null && !sha256.equals(sha, ignoreCase = true)) return false
        return fnv1a64Before != null || sha256 != null
    }

    fun matchesAfter(fnv: Long, sha: String): Boolean {
        var checked = false
        if (fnv1a64After != null) {
            if (fnv != fnv1a64After) return false
            checked = true
        }
        if (sha256After != null) {
            if (!sha256After.equals(sha, ignoreCase = true)) return false
            checked = true
        }
        return checked || (fnv1a64After == null && sha256After == null)
    }
}

internal class PairIpVmBytePatch(
    val offset: Int,
    val original: ByteArray,
    val replacement: ByteArray,
    val why: String?,
)

internal sealed class PairIpVmApplyResult {
    class Applied(
        val program: PairIpVmProgram,
        val count: Int,
    ) : PairIpVmApplyResult()

    class Skipped(
        val reason: String,
        val program: PairIpVmProgram? = null,
    ) : PairIpVmApplyResult()
}

/**
 * Two-phase, idempotent patch pipeline from the runtime-patch design (§4.2).
 * Pure Kotlin/JVM so it can be unit-tested without a device.
 */
internal class PairIpVmPatchEngine(
    private val pack: PairIpVmPack?,
    private val log: (String) -> Unit,
) {
    private val appliedOnce = AtomicBoolean(false)
    private val loggedProgram = AtomicBoolean(false)

    fun apply(bytes: ByteArray?): PairIpVmApplyResult {
        if (bytes == null) return PairIpVmApplyResult.Skipped("null")
        val activePack = pack ?: return PairIpVmApplyResult.Skipped("no-pack")
        val program = activePack.programs.firstOrNull {
            it.length == bytes.size && it.hasMagic(bytes)
        } ?: return PairIpVmApplyResult.Skipped("no-pack")

        val fnv = fnv1a64(bytes)
        val sha = sha256Hex(bytes)
        if (loggedProgram.compareAndSet(false, true)) {
            log(
                "program name=${program.name} len=${bytes.size} " +
                    "fnv=${hex16(fnv)} sha=$sha",
            )
        }

        // Idempotency first: the secondary hook sees the same array after the
        // primary hook already wrote the replacement bytes.
        val allReplacement = program.patches.all { patch ->
            patch.inRange(bytes.size) &&
                bytes.copyOfRange(patch.offset, patch.offset + patch.replacement.size)
                    .contentEquals(patch.replacement)
        }
        if (allReplacement) return skip("already-patched", program)

        if (!program.matchesBefore(fnv, sha)) return skip("fnv-before", program)
        if (appliedOnce.get()) return skip("already-patched", program)

        // Phase 1: verify every patch before writing anything.
        for (patch in program.patches) {
            if (!patch.inRange(bytes.size)) return skip("range", program)
            val actual = bytes.copyOfRange(
                patch.offset,
                patch.offset + patch.original.size,
            )
            if (!actual.contentEquals(patch.original)) {
                return skip("original-mismatch", program)
            }
        }

        // Phase 2: write, then verify the optional after fingerprint.
        val saved = program.patches.map { patch ->
            bytes.copyOfRange(patch.offset, patch.offset + patch.original.size)
        }
        program.patches.forEach { patch ->
            patch.replacement.copyInto(bytes, patch.offset)
        }
        val afterFnv = fnv1a64(bytes)
        val afterSha = sha256Hex(bytes)
        if (!program.matchesAfter(afterFnv, afterSha)) {
            program.patches.forEachIndexed { index, patch ->
                saved[index].copyInto(bytes, patch.offset)
            }
            return skip("fnv-after", program)
        }

        appliedOnce.set(true)
        val patch = program.patches.first()
        log(
            "applied=${program.patches.size} offset=${patch.offset} " +
                "orig=${hex(patch.original)} repl=${hex(patch.replacement)} " +
                "fnv_after=${hex16(afterFnv)}",
        )
        return PairIpVmApplyResult.Applied(program, program.patches.size)
    }

    private fun skip(reason: String, program: PairIpVmProgram?): PairIpVmApplyResult {
        log("skip reason=$reason")
        return PairIpVmApplyResult.Skipped(reason, program)
    }
}

private fun PairIpVmBytePatch.inRange(bufferSize: Int): Boolean =
    offset >= 0 && offset + original.size <= bufferSize &&
        original.size == replacement.size && original.isNotEmpty()

/**
 * Parse one versionCode pack. Throws on any malformed field so the caller can
 * soft-fail to "no pack"; a partially valid pack is never applied.
 */
internal fun parsePairIpVmPack(json: String, expectedVersionCode: Int): PairIpVmPack {
    val root = JSONObject(json)
    val schemaVersion = root.optInt("schemaVersion", PACK_SCHEMA_VERSION)
    require(schemaVersion in 1..PACK_SCHEMA_VERSION) { "unsupported schema $schemaVersion" }
    val versionCode = root.optInt("versionCode", -1)
    require(versionCode == expectedVersionCode) {
        "versionCode $versionCode != $expectedVersionCode"
    }
    val programsJson = root.optJSONArray("programs")
    requireNotNull(programsJson) { "programs missing" }
    require(programsJson.length() > 0) { "programs empty" }

    val programs = ArrayList<PairIpVmProgram>(programsJson.length())
    for (i in 0 until programsJson.length()) {
        val obj = programsJson.optJSONObject(i) ?: error("program[$i] not an object")
        val name = obj.optString("name", "")
        val length = obj.optInt("length", -1)
        require(length > 0) { "program[$i].length invalid" }
        val magic = parseHex(obj.optString("magic"))
        require(magic != null && magic.isNotEmpty() && magic.size <= 32) {
            "program[$i].magic invalid"
        }
        val sha256 = obj.optString("sha256", "").takeIf { it.isNotBlank() }?.also {
            require(it.length == 64 && it.all { c -> c.isDigit() || c in 'a'..'f' || c in 'A'..'F' }) {
                "program[$i].sha256 invalid"
            }
        }
        val sha256After = obj.optString("sha256After", "").takeIf { it.isNotBlank() }?.also {
            require(it.length == 64 && it.all { c -> c.isDigit() || c in 'a'..'f' || c in 'A'..'F' }) {
                "program[$i].sha256After invalid"
            }
        }
        val fnvBefore = parseFnv(obj.opt("fnv1a64Before"))
        val fnvAfter = parseFnv(obj.opt("fnv1a64After"))
        require(fnvBefore != null || sha256 != null) {
            "program[$i] has no before fingerprint"
        }

        val patchesJson = obj.optJSONArray("patches")
        requireNotNull(patchesJson) { "program[$i].patches missing" }
        require(patchesJson.length() > 0) { "program[$i].patches empty" }
        val patches = ArrayList<PairIpVmBytePatch>(patchesJson.length())
        for (j in 0 until patchesJson.length()) {
            val patchObj = patchesJson.optJSONObject(j)
                ?: error("program[$i].patches[$j] not an object")
            val offset = parseOffset(patchObj.opt("offset"))
            require(offset != null && offset >= 0) {
                "program[$i].patches[$j].offset invalid"
            }
            val original = parseHex(patchObj.optString("original"))
            val replacement = parseHex(patchObj.optString("replacement"))
            require(original != null && original.isNotEmpty() && original.size <= 16) {
                "program[$i].patches[$j].original invalid"
            }
            require(replacement != null && replacement.size == original.size) {
                "program[$i].patches[$j].replacement invalid"
            }
            require(offset + original.size <= length) {
                "program[$i].patches[$j] out of range"
            }
            patches.add(
                PairIpVmBytePatch(
                    offset = offset,
                    original = original,
                    replacement = replacement,
                    why = patchObj.optString("why", "").takeIf { it.isNotBlank() },
                ),
            )
        }
        programs.add(
            PairIpVmProgram(
                name = name,
                length = length,
                magic = magic,
                sha256 = sha256,
                sha256After = sha256After,
                fnv1a64Before = fnvBefore,
                fnv1a64After = fnvAfter,
                patches = patches,
            ),
        )
    }
    return PairIpVmPack(schemaVersion, versionCode, programs)
}

internal fun fnv1a64(bytes: ByteArray): Long {
    var hash = FNV_OFFSET_BASIS
    for (b in bytes) {
        hash = hash xor (b.toLong() and 0xffL)
        hash *= FNV_PRIME
    }
    return hash
}

internal fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return buildString(digest.size * 2) {
        for (b in digest) {
            val v = b.toInt() and 0xff
            append(HEX[v ushr 4])
            append(HEX[v and 0x0f])
        }
    }
}

internal fun hex16(value: Long): String {
    val text = value.toULong().toString(16)
    return text.padStart(16, '0')
}

internal fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
    for (b in bytes) {
        val v = b.toInt() and 0xff
        append(HEX[v ushr 4])
        append(HEX[v and 0x0f])
    }
}

private fun parseHex(value: String?): ByteArray? {
    if (value == null) return null
    val text = value.trim()
    if (text.isEmpty() || text.length % 2 != 0) return null
    if (!text.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) return null
    return ByteArray(text.length / 2) { index ->
        text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
}

private fun parseFnv(value: Any?): Long? = when (value) {
    is Number -> value.toLong()
    is String -> {
        val text = value.trim().removePrefix("0x").removePrefix("0X")
        if (text.length != 16) null else text.toULongOrNull(16)?.toLong()
    }
    else -> null
}

private fun parseOffset(value: Any?): Int? = when (value) {
    is Number -> value.toInt()
    is String -> {
        val text = value.trim()
        if (text.startsWith("0x", ignoreCase = true)) {
            text.substring(2).toIntOrNull(16)
        } else {
            text.toIntOrNull()
        }
    }
    else -> null
}

private const val HEX = "0123456789abcdef"
