package dev.fatter.gpp.morphe.b

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction10x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21c
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.DexFile
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.reflect.Modifier
import java.util.zip.ZipFile

/**
 * Morphe B PairIP static decrypt (ADR 0009).
 *
 * 1. Detect PairIP markers in base APK.
 * 2. If a versioned decrypt pack is present, splice decrypted native `.so` RX into
 *    the arm64 split (stock in-memory dump — see `scripts/pairip_dump_natives.py`).
 * 3. DEX-neutralize integrity entrypoints so LSPatch re-sign does not trip PairIP;
 *    leave [StartupLauncher] / [VMRunner] so string/VM init can still run with the
 *    real `libpairipcore` on the rootless clone (no Vector).
 *
 * Product default keeps `StartupLauncher` intact. The Kareem/Picarica lab diagnostic
 * can opt in to stubbing `StartupLauncher.launch()` via [PairIpLabStartupStub] /
 * `-Pgpp.pairipLabStubStartupLauncher=true`; `VMRunner` and `libpairipcore` stay real.
 *
 * Fail-soft: missing pack → report only, no crash.
 */
object PairIpStaticDecrypt {
    /** LAB ONLY: target used by [PairIpLabStartupStub], never enabled by default. */
    internal const val LAB_STARTUP_LAUNCHER_TYPE = "Lcom/pairip/StartupLauncher;"
    internal const val LAB_STARTUP_LAUNCHER_METHOD = "launch"

    private val integrityTargets = listOf(
        "Lcom/pairip/SignatureCheck;" to "verifyIntegrity",
        "Lcom/pairip/SignatureCheck;" to "verifySignatureMatches",
        "Lcom/pairip/licensecheck/LicenseClient;" to "checkLicense",
    )

    private val labStartupTargets = listOf(
        LAB_STARTUP_LAUNCHER_TYPE to LAB_STARTUP_LAUNCHER_METHOD,
    )

    /**
     * LAB ONLY: stub `VMRunner.<clinit>` so `System.loadLibrary("pairipcore")` is not
     * called. With the startup program stubbed and `VMRunner.invoke` neutralized at
     * runtime, the native VM is never entered; the clone uses the stock string-bag
     * seed instead. Paired with [labStartupTargets].
     */
    private val labVmInitTargets = listOf(
        "Lcom/pairip/VMRunner;" to "<clinit>",
    )

    /** Product entrypoint: never stubs `StartupLauncher.launch()`. */
    fun apply(inputApks: List<File>, print: Print): PairIpDecryptReport =
        apply(inputApks, print, stubStartupLauncher = false)

    /**
     * @param stubStartupLauncher LAB ONLY (Kareem/Picarica diagnostic): rewrite
     *   `StartupLauncher.launch()` to `return-void` so the startup VM program is not
     *   executed. Product callers must leave this `false`; `VMRunner` is untouched.
     * @param stubIntegrity LAB ONLY: when `false`, leave `SignatureCheck` /
     *   `LicenseClient` untouched so the DEX stays byte-identical to stock. Used to
     *   test whether the native VM crash is a DEX-integrity reaction.
     */
    fun apply(
        inputApks: List<File>,
        print: Print,
        stubStartupLauncher: Boolean,
        stubIntegrity: Boolean = true,
        deVirtualizeLifecycle: Boolean = false,
    ): PairIpDecryptReport {
        val base = MorpheBPatchEngine.selectBaseApk(inputApks)
        val present = detectPairIp(base)
        if (!present) {
            print("Morphe B PairIP: not present, skip")
            return PairIpDecryptReport(present = false, packApplied = false, natives = emptyList(), dexStubs = 0)
        }
        print("Morphe B PairIP: detected")
        if (stubStartupLauncher) {
            print("Morphe B PairIP LAB: StartupLauncher.launch → return-void (VMRunner kept)")
        }

        val hostVersionCode = readVersionCode(base)
        if (hostVersionCode != null) {
            print("Morphe B PairIP: host versionCode=$hostVersionCode")
        } else {
            print("Morphe B PairIP: host versionCode unknown (manifest parse failed)")
        }
        val packDir = resolvePackDir(inputApks, base, hostVersionCode, print)
        var natives = emptyList<String>()
        var packApplied = false
        if (packDir != null) {
            val arm64 = inputApks.find {
                it.name.contains("arm64", ignoreCase = true) ||
                    it.name.contains("split_config.arm64", ignoreCase = true)
            }
            if (arm64 == null) {
                print("Morphe B PairIP: pack found but no arm64 split in inputs")
            } else {
                natives = spliceNatives(arm64, packDir, print)
                packApplied = natives.isNotEmpty()
            }
        } else {
            print("Morphe B PairIP: no decrypt pack (looked beside APKs / pairip-decrypt/<vc>)")
        }

        val targets = when {
            !stubIntegrity -> emptyList()
            stubStartupLauncher -> integrityTargets + labStartupTargets + labVmInitTargets
            else -> integrityTargets
        }
        val stubCounts = try {
            if (targets.isEmpty()) {
                print("Morphe B PairIP LAB: integrity stubs disabled (DEX left untouched)")
                DexStubCounts(total = 0, startup = 0)
            } else {
                neutralizeIntegrity(base, print, targets)
            }
        } catch (t: Throwable) {
            print("Morphe B PairIP: DEX neutralize soft-fail: ${t.message}")
            DexStubCounts(total = 0, startup = 0)
        }

        if (deVirtualizeLifecycle) {
            try {
                deVirtualizeLifecycle(base, print)
            } catch (t: Throwable) {
                print("Morphe B PairIP LAB: de-virtualize soft-fail: ${t.message}")
            }
        }

        return PairIpDecryptReport(
            present = true,
            packApplied = packApplied,
            natives = natives,
            dexStubs = stubCounts.total,
            packDir = packDir?.absolutePath,
            hostVersionCode = hostVersionCode,
            startupStubs = stubCounts.startup,
        )
    }

    fun detectPairIp(apk: File): Boolean {
        if (!apk.isFile) return false
        ZipFile(apk).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (name.startsWith("lib/") && name.endsWith("libpairipcore.so")) return true
                if (name.startsWith("com/pairip/") || name.contains("/pairip/")) return true
            }
        }
        // DEX string scan (pairip often only in classes*.dex)
        ZipFile(apk).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!DexlibBytecodeBackend.isDexEntry(entry.name)) continue
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                if (bytes.toString(Charsets.ISO_8859_1).contains("Lcom/pairip/")) return true
                // cheaper: look for ASCII
                if (indexOf(bytes, "com/pairip/".toByteArray()) >= 0) return true
            }
        }
        return false
    }

    private fun resolvePackDir(
        inputApks: List<File>,
        base: File,
        hostVersionCode: Int?,
        print: Print,
    ): File? {
        val roots = linkedSetOf<File>()
        val parents = (inputApks.mapNotNull { it.parentFile } + base.parentFile).filterNotNull().distinct()
        for (parent in parents) {
            roots += File(parent, "pairip-decrypt")
            parent.parentFile?.let { roots += File(it, "pairip-decrypt") }
        }
        // Walk up a few levels for repo root pairip-decrypt/
        var walk: File? = base.parentFile
        repeat(6) {
            val cand = walk ?: return@repeat
            roots += File(cand, "pairip-decrypt")
            walk = cand.parentFile
        }
        val candidates = roots
            .filter { it.isDirectory }
            .flatMap { root -> packCandidates(root) }
            .distinctBy { it.absolutePath }
        if (candidates.isEmpty()) return null
        val chosen = selectPackDir(candidates, hostVersionCode)
        if (chosen == null) {
            val reason = if (hostVersionCode == null) "ambiguous" else "no pack for host version"
            print(
                "Morphe B PairIP: pack selection $reason " +
                    "(versionCode=$hostVersionCode, candidates=${candidates.joinToString { it.name }})",
            )
        }
        return chosen
    }

    /** A pack candidate is a dir holding `pack.json` or at least one `.so`. */
    private fun packCandidates(root: File): List<File> {
        val out = mutableListOf<File>()
        if (File(root, "pack.json").isFile || root.listFiles()?.any { it.isFile && it.name.endsWith(".so") } == true) {
            out += root
        }
        root.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedBy { it.name }
            ?.forEach { child ->
                if (File(child, "pack.json").isFile || child.listFiles()?.any { it.isFile && it.name.endsWith(".so") } == true) {
                    out += child
                }
            }
        return out
    }

    /**
     * Deterministic pack choice: exact `versionCode` directory, else a pack whose
     * `pack.json` declares the host version. Only an unknown host version may use
     * the sole candidate (back-compat); a known version with no matching pack
     * defers the patch instead of splicing a wrong-version native image.
     */
    internal fun selectPackDir(candidates: List<File>, hostVersionCode: Int?): File? {
        if (candidates.isEmpty()) return null
        if (hostVersionCode == null) return candidates.singleOrNull()
        candidates.firstOrNull { it.name == hostVersionCode.toString() }?.let { return it }
        candidates.firstOrNull { packVersionCode(it) == hostVersionCode }?.let { return it }
        return null
    }

    /** Minimal `pack.json` scan (no org.json so JVM unit tests stay dependency-free). */
    internal fun packVersionCode(packDir: File): Int? {
        val meta = File(packDir, "pack.json")
        if (!meta.isFile) return null
        val text = runCatching { meta.readText() }.getOrNull() ?: return null
        return Regex("\"versionCode\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull()
    }

    /** Reads `android:versionCode` from the base APK's binary `AndroidManifest.xml`. */
    internal fun readVersionCode(apk: File): Int? {
        if (!apk.isFile) return null
        return try {
            ZipFile(apk).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml") ?: return null
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                parseManifestVersionCode(bytes)
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Binary XML (AXML) scan for the `<manifest android:versionCode>` attribute. */
    internal fun parseManifestVersionCode(xml: ByteArray): Int? {
        if (xml.size < 8 || u16(xml, 0) != 0x0003) return null
        val end = minOf(xml.size, u32(xml, 4))
        var off = u16(xml, 2)
        var strings = emptyList<String>()
        while (off + 8 <= end) {
            val chunkType = u16(xml, off)
            val headerSize = u16(xml, off + 2)
            val chunkSize = u32(xml, off + 4)
            if (chunkSize < 8 || off + chunkSize > end) break
            when (chunkType) {
                0x0001 -> strings = parseStringPool(xml, off, chunkSize)
                0x0102 -> {
                    if (headerSize < 16) {
                        off += chunkSize
                        continue
                    }
                    val nameIdx = u32(xml, off + 20)
                    if (strings.getOrNull(nameIdx) == "manifest") {
                        val attrStart = u16(xml, off + 24)
                        val attrSize = u16(xml, off + 26)
                        val attrCount = u16(xml, off + 28)
                        var attr = off + 16 + attrStart
                        repeat(attrCount) {
                            if (attr + 20 > end) return null
                            val attrName = strings.getOrNull(u32(xml, attr + 4))
                            if (attrName == "versionCode") {
                                return u32(xml, attr + 16)
                            }
                            attr += if (attrSize >= 20) attrSize else 20
                        }
                    }
                }
            }
            off += chunkSize
        }
        return null
    }

    private fun parseStringPool(xml: ByteArray, chunkStart: Int, chunkSize: Int): List<String> {
        if (chunkSize < 28) return emptyList()
        val count = u32(xml, chunkStart + 8)
        val flags = u32(xml, chunkStart + 16)
        val stringsStart = u32(xml, chunkStart + 20)
        val dataStart = chunkStart + stringsStart
        val utf8 = (flags and 0x100) != 0
        val out = ArrayList<String>(count)
        for (i in 0 until count) {
            val offsetPos = chunkStart + 28 + i * 4
            if (offsetPos + 4 > chunkStart + chunkSize) break
            var p = dataStart + u32(xml, offsetPos)
            if (p >= xml.size) break
            if (utf8) {
                // AXML UTF-8 strings carry TWO length prefixes: the UTF-16 code
                // unit count, then the UTF-8 byte count. Each is 1 or 2 bytes
                // (high bit = continuation). Skipping only the first prefix
                // shifts every string and makes the manifest scan miss names.
                var utf16Len = xml[p].toInt() and 0xff
                p++
                if (utf16Len and 0x80 != 0) {
                    utf16Len = ((utf16Len and 0x7f) shl 8) or (xml[p].toInt() and 0xff)
                    p++
                }
                var len = xml[p].toInt() and 0xff
                p++
                if (len and 0x80 != 0) {
                    len = ((len and 0x7f) shl 8) or (xml[p].toInt() and 0xff)
                    p++
                }
                val bytes = if (p + len <= xml.size) xml.copyOfRange(p, p + len) else ByteArray(0)
                out += String(bytes, Charsets.UTF_8)
            } else {
                var len = u16(xml, p)
                p += 2
                if (len and 0x8000 != 0) {
                    len = ((len and 0x7fff) shl 16) or u16(xml, p)
                    p += 2
                }
                val n = minOf(len * 2, maxOf(0, xml.size - p))
                out += String(xml, p, n, Charsets.UTF_16LE)
            }
        }
        return out
    }

    private fun u16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

    private fun u32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or
            ((b[off + 1].toInt() and 0xff) shl 8) or
            ((b[off + 2].toInt() and 0xff) shl 16) or
            ((b[off + 3].toInt() and 0xff) shl 24)

    private fun spliceNatives(arm64Apk: File, packDir: File, print: Print): List<String> {
        val updates = linkedMapOf<String, ByteArray>()
        val applied = mutableListOf<String>()
        val libs = packDir.listFiles()?.filter { it.isFile && it.name.endsWith(".so") }.orEmpty()
        for (lib in libs) {
            val entry = "lib/arm64-v8a/${lib.name}"
            updates[entry] = lib.readBytes()
            applied += lib.name
            print("Morphe B PairIP: splice $entry (${lib.length()} bytes)")
        }
        if (updates.isEmpty()) {
            print("Morphe B PairIP: pack has no .so files")
            return emptyList()
        }
        // Confirm zip has the entry (soft-fail if not)
        ZipFile(arm64Apk).use { zip ->
            for (name in updates.keys.toList()) {
                if (zip.getEntry(name) == null) {
                    print("Morphe B PairIP: missing $name in ${arm64Apk.name}, skip lib")
                    updates.remove(name)
                    applied.remove(name.substringAfterLast('/'))
                }
            }
        }
        if (updates.isEmpty()) return emptyList()
        ApkAssetInjector.replaceEntries(arm64Apk, updates)
        // Optional marker asset on pack
        runCatching {
            val meta = File(packDir, "pack.json")
            if (meta.isFile) {
                print("Morphe B PairIP: pack ${meta.readText().trim().take(120)}…")
            }
        }
        return applied
    }

    private fun neutralizeIntegrity(
        base: File,
        print: Print,
        targets: List<Pair<String, String>>,
    ): DexStubCounts {
        val dexBytes = linkedMapOf<String, ByteArray>()
        ZipFile(base).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!DexlibBytecodeBackend.isDexEntry(entry.name)) continue
                dexBytes[entry.name] = zip.getInputStream(entry).use { it.readBytes() }
            }
        }
        if (dexBytes.isEmpty()) return DexStubCounts(total = 0, startup = 0)

        var stubs = 0
        var startupStubs = 0
        val updates = linkedMapOf<String, ByteArray>()
        for ((name, bytes) in dexBytes) {
            val dex = try {
                DexBackedDexFile.fromInputStream(Opcodes.getDefault(), ByteArrayInputStream(bytes))
            } catch (_: Throwable) {
                continue
            }
            var dexStubs = 0
            var dexStartupStubs = 0
            val classes = dex.classes.map { cls ->
                val rewritten = rewriteTargetClass(cls, targets) ?: return@map cls
                dexStubs += rewritten.second
                if (cls.type == LAB_STARTUP_LAUNCHER_TYPE) {
                    dexStartupStubs += rewritten.second
                }
                rewritten.first
            }
            if (dexStubs == 0) continue
            stubs += dexStubs
            startupStubs += dexStartupStubs
            val file = object : DexFile {
                override fun getClasses() = classes.toSet()
                override fun getOpcodes() = dex.opcodes
            }
            val store = MemoryDataStore()
            DexPool.writeTo(store, file)
            updates[name] = store.data
        }
        if (updates.isNotEmpty()) {
            ApkAssetInjector.replaceEntries(base, updates)
            print("Morphe B PairIP: DEX integrity stubs=$stubs")
            if (startupStubs > 0) {
                print("Morphe B PairIP LAB: StartupLauncher.launch stubs=$startupStubs")
            }
        } else {
            print("Morphe B PairIP: no integrity methods found to stub")
        }
        return DexStubCounts(total = stubs, startup = startupStubs)
    }

    /**
     * LAB ONLY (197500): `HomeActivity.onCreate` and `ProxyBillingActivity.onCreate`
     * are one-line `VMRunner.invoke` bridges in 197500. The pre-PairIP 179451 build
     * has the original bodies (`super.onCreate(bundle)` + init). This diagnostic
     * replaces the bridge with `super.onCreate(bundle)` only, restoring the lifecycle
     * super call.
     *
     * The full 179451 body **cannot** be transplanted: 179451 and 197500 re-obfuscate
     * the injected field types (`n9a R`/`xd8 k0`/`xi1 v0` vs `xc00 R`/`wya k0`/
     * `ex1 g0`) and every helper the body calls. The Home UI needs the real feature VM;
     * see `docs/lab/pairip/SESSION_2026-11-26_197500_PAIRIPFIX_STRIP.md` §10.
     */
    private fun deVirtualizeLifecycle(base: File, print: Print) {
        val targets = setOf(
            "Lcom/grindrapp/android/ui/home/HomeActivity;",
            "Lcom/android/billingclient/api/ProxyBillingActivity;",
        )
        val dexBytes = linkedMapOf<String, ByteArray>()
        ZipFile(base).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!DexlibBytecodeBackend.isDexEntry(entry.name)) continue
                dexBytes[entry.name] = zip.getInputStream(entry).use { it.readBytes() }
            }
        }
        var patched = 0
        val updates = linkedMapOf<String, ByteArray>()
        for ((name, bytes) in dexBytes) {
            val dex = try {
                DexBackedDexFile.fromInputStream(Opcodes.getDefault(), ByteArrayInputStream(bytes))
            } catch (_: Throwable) {
                continue
            }
            var dexPatched = 0
            val classes = dex.classes.map { cls ->
                if (cls.type !in targets) return@map cls
                val rewritten = addSuperOnCreate(cls) ?: return@map cls
                dexPatched++
                rewritten
            }
            if (dexPatched == 0) continue
            patched += dexPatched
            val file = object : DexFile {
                override fun getClasses() = classes.toSet()
                override fun getOpcodes() = dex.opcodes
            }
            val store = MemoryDataStore()
            DexPool.writeTo(store, file)
            updates[name] = store.data
        }
        if (updates.isNotEmpty()) {
            ApkAssetInjector.replaceEntries(base, updates)
            print("Morphe B PairIP LAB: onCreate super de-virtualized=$patched")
        } else {
            print("Morphe B PairIP LAB: no onCreate VM bridge found")
        }
    }

    private fun addSuperOnCreate(cls: ClassDef): ClassDef? {
        val superClass = cls.superclass ?: return null
        var patched = false
        val methods = cls.methods.map { method ->
            if (method.name != "onCreate" || method.returnType != "V" ||
                method.parameterTypes.size != 1 ||
                method.parameterTypes[0].toString() != "Landroid/os/Bundle;"
            ) {
                return@map method
            }
            val impl = method.implementation ?: return@map method
            val isStatic = Modifier.isStatic(method.accessFlags)
            val paramCount = 1 + if (isStatic) 0 else 1
            val p0 = impl.registerCount - paramCount
            if (p0 < 0) return@map method
            val mutable = MutableMethodImplementation(impl.registerCount)
            mutable.addInstruction(
                BuilderInstruction35c(
                    Opcode.INVOKE_SUPER,
                    2,
                    p0,
                    p0 + 1,
                    0,
                    0,
                    0,
                    ImmutableMethodReference(
                        superClass,
                        "onCreate",
                        listOf("Landroid/os/Bundle;"),
                        "V",
                    ),
                ),
            )
            mutable.addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
            patched = true
            ImmutableMethod(
                method.definingClass,
                method.name,
                method.parameters,
                method.returnType,
                method.accessFlags,
                method.annotations,
                method.hiddenApiRestrictions,
                mutable,
            )
        }
        if (!patched) return null
        return ImmutableClassDef(
            cls.type,
            cls.accessFlags,
            cls.superclass,
            cls.interfaces,
            cls.sourceFile,
            cls.annotations,
            cls.fields,
            methods,
        )
    }

    private fun rewriteTargetClass(
        cls: ClassDef,
        targets: List<Pair<String, String>>,
    ): Pair<ClassDef, Int>? {
        val classTargets = targets.filter { it.first == cls.type }
        if (classTargets.isEmpty()) return null
        val names = classTargets.map { it.second }.toSet()
        var count = 0
        val methods = cls.methods.map { method ->
            if (method.name !in names) return@map method
            count++
            stubMethod(method)
        }
        if (count == 0) return null
        return ImmutableClassDef(
            cls.type,
            cls.accessFlags,
            cls.superclass,
            cls.interfaces,
            cls.sourceFile,
            cls.annotations,
            cls.fields,
            methods,
        ) to count
    }

    private fun stubMethod(method: Method): Method {
        val ret = method.returnType
        val impl = when {
            method.definingClass == "Lcom/pairip/licensecheck/LicenseClient;" &&
                method.name == "checkLicense" -> MutableMethodImplementation(1).also {
                // Match the stock Play-licensed state: the native VM reads
                // licenseCheckState (FULL_CHECK_OK == 1); a bare return-void
                // leaves CHECK_REQUIRED (0) and flips the VM selector.
                it.addInstruction(
                    BuilderInstruction21c(
                        Opcode.SGET_OBJECT,
                        0,
                        ImmutableFieldReference(
                            "Lcom/pairip/licensecheck/LicenseClient\$LicenseCheckState;",
                            "FULL_CHECK_OK",
                            "Lcom/pairip/licensecheck/LicenseClient\$LicenseCheckState;",
                        ),
                    ),
                )
                it.addInstruction(
                    BuilderInstruction21c(
                        Opcode.SPUT_OBJECT,
                        0,
                        ImmutableFieldReference(
                            "Lcom/pairip/licensecheck/LicenseClient;",
                            "licenseCheckState",
                            "Lcom/pairip/licensecheck/LicenseClient\$LicenseCheckState;",
                        ),
                    ),
                )
                it.addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
            }
            ret == "V" -> MutableMethodImplementation(1).also {
                it.addInstruction(BuilderInstruction10x(Opcode.RETURN_VOID))
            }
            ret == "Z" || ret == "B" || ret == "S" || ret == "C" || ret == "I" ->
                MutableMethodImplementation(2).also {
                    it.addInstruction(BuilderInstruction11n(Opcode.CONST_4, 0, 1))
                    it.addInstruction(BuilderInstruction11x(Opcode.RETURN, 0))
                }
            else -> MutableMethodImplementation(2).also {
                it.addInstruction(BuilderInstruction11n(Opcode.CONST_4, 0, 0))
                it.addInstruction(BuilderInstruction11x(Opcode.RETURN_OBJECT, 0))
            }
        }
        return ImmutableMethod(
            method.definingClass,
            method.name,
            method.parameters,
            method.returnType,
            method.accessFlags or AccessFlags.PUBLIC.value,
            method.annotations,
            method.hiddenApiRestrictions,
            impl,
        )
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}

private data class DexStubCounts(
    val total: Int,
    val startup: Int,
)

data class PairIpDecryptReport(
    val present: Boolean,
    val packApplied: Boolean,
    val natives: List<String>,
    val dexStubs: Int,
    val packDir: String? = null,
    val hostVersionCode: Int? = null,
    /** LAB ONLY: number of `StartupLauncher.launch` methods stubbed (0 in product mode). */
    val startupStubs: Int = 0,
)
