package dev.fatter.gpp.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * LAB ONLY: host-JVM test for the in-memory PairIP VM patch pipeline
 * (design §6.2). Synthetic 452,278-byte buffer; no device and no real asset.
 */
@RunWith(RobolectricTestRunner::class)
class PairIpVmPatchTest {

    @Test
    fun matchAndApply_replacesBytesAndLogsApplied() {
        val before = synthetic()
        val after = before.copyOf().also { it[OFFSET] = REPL }
        val logs = mutableListOf<String>()
        val pack = parsePairIpVmPack(packJson(before, fnv1a64(after)), VERSION_CODE)
        val engine = PairIpVmPatchEngine(pack) { logs += it }

        val result = engine.apply(before)

        assertTrue(result is PairIpVmApplyResult.Applied)
        assertEquals(1, (result as PairIpVmApplyResult.Applied).count)
        assertEquals(REPL, before[OFFSET])
        assertTrue(logs.any { it.startsWith("program name=t0egBZtxar30wj6o len=$SIZE") })
        assertTrue(logs.any { it.startsWith("applied=1 offset=$OFFSET orig=7d repl=7c") })
        assertEquals(1, logs.count { it.startsWith("applied=") })
    }

    @Test
    fun wrongMagic_doesNotWrite() {
        val before = synthetic().also { it[0] = 0x01 }
        val pack = parsePairIpVmPack(packJson(synthetic(), 0L), VERSION_CODE)
        val engine = PairIpVmPatchEngine(pack) { }

        val result = engine.apply(before)

        assertEquals("no-pack", (result as PairIpVmApplyResult.Skipped).reason)
        assertEquals(ORIG, before[OFFSET])
    }

    @Test
    fun wrongLength_doesNotWrite() {
        val before = synthetic().copyOf(SIZE - 1)
        val pack = parsePairIpVmPack(packJson(synthetic(), 0L), VERSION_CODE)
        val engine = PairIpVmPatchEngine(pack) { }

        val result = engine.apply(before)

        assertEquals("no-pack", (result as PairIpVmApplyResult.Skipped).reason)
        assertEquals(ORIG, before[OFFSET])
    }

    @Test
    fun outOfRange_doesNotWrite() {
        val before = synthetic()
        val program = PairIpVmProgram(
            name = "t0egBZtxar30wj6o",
            length = SIZE,
            magic = MAGIC,
            sha256 = null,
            sha256After = null,
            fnv1a64Before = fnv1a64(before),
            fnv1a64After = null,
            patches = listOf(
                PairIpVmBytePatch(
                    offset = SIZE - 1,
                    original = byteArrayOf(0x41, 0x41),
                    replacement = byteArrayOf(0x42, 0x42),
                    why = "range test",
                ),
            ),
        )
        val engine = PairIpVmPatchEngine(
            PairIpVmPack(1, VERSION_CODE, listOf(program)),
        ) { }

        val result = engine.apply(before)

        assertEquals("range", (result as PairIpVmApplyResult.Skipped).reason)
        assertEquals(0x41, before[SIZE - 1].toInt() and 0xff)
        assertEquals(ORIG, before[OFFSET])
    }

    @Test
    fun originalMismatch_doesNotWrite() {
        val before = synthetic().also { it[OFFSET] = 0x42 }
        val pack = parsePairIpVmPack(
            packJson(before, 0L),
            VERSION_CODE,
        )
        val engine = PairIpVmPatchEngine(pack) { }

        val result = engine.apply(before)

        assertEquals("original-mismatch", (result as PairIpVmApplyResult.Skipped).reason)
        assertEquals(0x42, before[OFFSET].toInt() and 0xff)
    }

    @Test
    fun secondApplication_isAlreadyPatched() {
        val before = synthetic()
        val after = before.copyOf().also { it[OFFSET] = REPL }
        val pack = parsePairIpVmPack(packJson(before, fnv1a64(after)), VERSION_CODE)
        val logs = mutableListOf<String>()
        val engine = PairIpVmPatchEngine(pack) { logs += it }

        engine.apply(before)
        val second = engine.apply(before)

        assertEquals(
            "already-patched",
            (second as PairIpVmApplyResult.Skipped).reason,
        )
        assertEquals(REPL, before[OFFSET])
        assertEquals(1, logs.count { it.startsWith("applied=") })
    }

    @Test
    fun wrongAfterFingerprint_restoresOriginalBytes() {
        val before = synthetic()
        val pack = parsePairIpVmPack(
            packJson(before, 0L),
            VERSION_CODE,
        )
        val engine = PairIpVmPatchEngine(pack) { }

        val result = engine.apply(before)

        assertEquals("fnv-after", (result as PairIpVmApplyResult.Skipped).reason)
        assertEquals(ORIG, before[OFFSET])
    }

    @Test
    fun missingPack_doesNotThrowAndDoesNotWrite() {
        val before = synthetic()
        val engine = PairIpVmPatchEngine(null) { }

        val result = engine.apply(before)

        assertEquals("no-pack", (result as PairIpVmApplyResult.Skipped).reason)
        assertEquals(ORIG, before[OFFSET])
    }

    private fun synthetic(): ByteArray {
        val bytes = ByteArray(SIZE) { 0x41 }
        MAGIC.copyInto(bytes, 0)
        bytes[OFFSET] = ORIG
        return bytes
    }

    private fun packJson(before: ByteArray, fnvAfter: Long): String {
        return """
            {
              "schemaVersion": 1,
              "versionCode": $VERSION_CODE,
              "programs": [
                {
                  "name": "t0egBZtxar30wj6o",
                  "length": $SIZE,
                  "magic": "0049415002000000",
                  "fnv1a64Before": "${hex16(fnv1a64(before))}",
                  "fnv1a64After": "${hex16(fnvAfter)}",
                  "patches": [
                    { "offset": $OFFSET, "original": "7d", "replacement": "7c" }
                  ]
                }
              ]
            }
        """.trimIndent()
    }

    private companion object {
        const val VERSION_CODE = 197500
        const val SIZE = 452_278
        const val OFFSET = 377_229
        const val ORIG: Byte = 0x7D
        const val REPL: Byte = 0x7C
        val MAGIC = byteArrayOf(0x00, 0x49, 0x41, 0x50, 0x02, 0x00, 0x00, 0x00)
    }
}
