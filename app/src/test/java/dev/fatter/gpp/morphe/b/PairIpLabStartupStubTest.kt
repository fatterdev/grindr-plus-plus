package dev.fatter.gpp.morphe.b

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.DexFile
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

/**
 * LAB ONLY: verifies the Kareem/Picarica `StartupLauncher.launch()` stub. Product
 * behavior must remain untouched unless the lab flag is explicitly enabled.
 */
class PairIpLabStartupStubTest {

    @Test
    fun labStub_rewritesStartupLaunchToReturnVoid_andKeepsVmRunner() {
        val apk = writeFixtureApk()
        val logs = mutableListOf<String>()

        val report = PairIpLabStartupStub.apply(listOf(apk)) { logs += it }

        assertTrue(report.present)
        assertEquals(1, report.startupStubs)

        val dex = loadDex(apk)
        val launch = dex.method(STARTUP_LAUNCHER, "launch")
        assertEquals("V", launch.returnType)
        assertEquals(
            listOf(Opcode.RETURN_VOID),
            launch.implementation!!.instructions.map { it.opcode },
        )

        // Keep the real VMRunner entrypoint: only StartupLauncher is neutralized.
        val invoke = dex.method("Lcom/pairip/VMRunner;", "invoke")
        assertEquals("Ljava/lang/Object;", invoke.returnType)
        assertEquals(2, invoke.parameterTypes.size)
        assertEquals(
            listOf(Opcode.CONST_STRING, Opcode.RETURN_OBJECT),
            invoke.implementation!!.instructions.map { it.opcode },
        )

        assertTrue(logs.any { it.contains("LAB") && it.contains("StartupLauncher") })
    }

    @Test
    fun productApply_keepsStartupLaunchUntouched() {
        val apk = writeFixtureApk()

        val report = PairIpStaticDecrypt.apply(listOf(apk)) { }

        assertEquals(0, report.startupStubs)
        val dex = loadDex(apk)
        val launch = dex.method(STARTUP_LAUNCHER, "launch")
        assertEquals(
            listOf(Opcode.CONST_STRING, Opcode.RETURN_VOID),
            launch.implementation!!.instructions.map { it.opcode },
        )

        // Existing integrity stubbing still runs in product mode.
        val verify = dex.method("Lcom/pairip/SignatureCheck;", "verifyIntegrity")
        assertEquals(
            listOf(Opcode.RETURN_VOID),
            verify.implementation!!.instructions.map { it.opcode },
        )
    }

    private fun writeFixtureApk(): File {
        val dir = createTempDirectory(prefix = "pairip-lab-startup-").toFile()
        val apk = File(dir, "base.apk")
        ZipOutputStream(apk.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(fixtureDex())
            zos.closeEntry()
        }
        return apk
    }

    private fun fixtureDex(): ByteArray {
        val startupLaunch = ImmutableMethod(
            STARTUP_LAUNCHER,
            "launch",
            emptyList(),
            "V",
            AccessFlags.PUBLIC.value or
                AccessFlags.STATIC.value or
                AccessFlags.DECLARED_SYNCHRONIZED.value,
            emptySet(),
            emptySet(),
            ImmutableMethodImplementation(
                1,
                listOf(
                    ImmutableInstruction21c(
                        Opcode.CONST_STRING,
                        0,
                        ImmutableStringReference("8aIgK4uyDE1ZHC20"),
                    ),
                    ImmutableInstruction10x(Opcode.RETURN_VOID),
                ),
                emptyList(),
                emptyList(),
            ),
        )
        val vmInvoke = ImmutableMethod(
            "Lcom/pairip/VMRunner;",
            "invoke",
            listOf(
                ImmutableMethodParameter("Ljava/lang/String;", emptySet(), "program"),
                ImmutableMethodParameter("[Ljava/lang/Object;", emptySet(), "args"),
            ),
            "Ljava/lang/Object;",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            emptySet(),
            emptySet(),
            ImmutableMethodImplementation(
                3,
                listOf(
                    ImmutableInstruction21c(
                        Opcode.CONST_STRING,
                        0,
                        ImmutableStringReference("vm-untouched"),
                    ),
                    ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0),
                ),
                emptyList(),
                emptyList(),
            ),
        )
        val signatureVerify = ImmutableMethod(
            "Lcom/pairip/SignatureCheck;",
            "verifyIntegrity",
            emptyList(),
            "V",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            emptySet(),
            emptySet(),
            ImmutableMethodImplementation(
                1,
                listOf(
                    ImmutableInstruction21c(
                        Opcode.CONST_STRING,
                        0,
                        ImmutableStringReference("integrity"),
                    ),
                    ImmutableInstruction10x(Opcode.RETURN_VOID),
                ),
                emptyList(),
                emptyList(),
            ),
        )
        val classes = listOf(
            classDef(STARTUP_LAUNCHER, startupLaunch),
            classDef("Lcom/pairip/VMRunner;", vmInvoke),
            classDef("Lcom/pairip/SignatureCheck;", signatureVerify),
        )
        val dexFile = object : DexFile {
            override fun getClasses() = classes.toSet()
            override fun getOpcodes() = Opcodes.getDefault()
        }
        val store = MemoryDataStore()
        DexPool.writeTo(store, dexFile)
        return store.data
    }

    private fun classDef(type: String, vararg methods: Method): ImmutableClassDef =
        ImmutableClassDef(
            type,
            AccessFlags.PUBLIC.value,
            "Ljava/lang/Object;",
            emptyList(),
            null,
            emptySet(),
            emptyList(),
            emptyList(),
            methods.toList(),
            emptyList(),
        )

    private fun loadDex(apk: File): DexFile = ZipFile(apk).use { zip ->
        val bytes = zip.getInputStream(zip.getEntry("classes.dex")).readBytes()
        DexBackedDexFile.fromInputStream(Opcodes.getDefault(), ByteArrayInputStream(bytes))
    }

    private fun DexFile.method(owner: String, name: String): Method =
        classes.first { it.type == owner }.methods.first { it.name == name }

    private companion object {
        const val STARTUP_LAUNCHER = "Lcom/pairip/StartupLauncher;"
    }
}
