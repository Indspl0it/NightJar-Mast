package dev.nightjar.mast.research.masks.data

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Optional

class MaskDataTest {
    /** One HDLC frame, like the reference mask tool writes it. */
    private fun hdlc(payload: ByteArray, breakCrc: Boolean = false): ByteArray {
        val crc = DiagCfgParser.crc16(payload).let { if (breakCrc) it xor 1 else it }
        val raw = payload + byteArrayOf((crc and 0xFF).toByte(), (crc ushr 8).toByte())
        val out = ByteArrayOutputStream()
        raw.forEach { b ->
            val v = b.toInt() and 0xFF
            if (v == 0x7D || v == 0x7E) {
                out.write(0x7D)
                out.write(v xor 0x20)
            } else {
                out.write(v)
            }
        }
        out.write(0x7E)
        return out.toByteArray()
    }

    private fun le(size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

    private fun logMask(equipment: Int, setItems: List<Int>, bits: Int = 0x100): ByteArray {
        val mask = ByteArray((bits + 7) / 8)
        setItems.forEach { mask[it / 8] = (mask[it / 8].toInt() or (1 shl (it % 8))).toByte() }
        return le(16 + mask.size) {
            put(0x73.toByte()); put(0); put(0); put(0)
            putInt(3); putInt(equipment); putInt(bits); put(mask)
        }
    }

    private fun runtimeMask(first: Int, levels: List<Int>): ByteArray = le(8 + levels.size * 4) {
        put(0x7D.toByte()); put(4); putShort(first.toShort()); putShort((first + levels.size - 1).toShort()); putShort(0)
        levels.forEach { putInt(it) }
    }

    @Test
    fun aTemplateWithLogRuntimeAndEventFramesParses() {
        val file = hdlc(logMask(0xB, listOf(0xC0, 0xE0, 0xE1, 0xE2))) +
            hdlc(runtimeMask(3000, listOf(0x1F, 0x1F, 0))) +
            hdlc(le(6) { put(0x82.toByte()); put(0); putShort(16); put(0b0000_0110); put(0) })

        val result = DiagCfgParser.parse("t.cfg", file)

        assertThat(result.frames).isEqualTo(3)
        assertThat(result.skipped).isEqualTo(0)
        assertThat(result.mask.logCodes).containsExactly(LogCodeRange(0xB0C0, 0xB0C0), LogCodeRange(0xB0E0, 0xB0E2)).inOrder()
        assertThat(result.mask.ssids).containsExactly(SsidRange(3000, 3001, 0x1F))
        assertThat(result.mask.events).containsExactly(EventRange(1, 2))
    }

    @Test
    fun aFrameWithABadCrcOrABadLengthIsSkipped() {
        val truncated = logMask(0xB, listOf(1)).copyOfRange(0, 18)
        val file = hdlc(logMask(0xB, listOf(1)), breakCrc = true) + hdlc(truncated) + hdlc(byteArrayOf(0x4B, 1, 2)) +
            hdlc(logMask(0x1, listOf(5)))

        val result = DiagCfgParser.parse("t.cfg", file)

        assertThat(result.frames).isEqualTo(1)
        assertThat(result.skipped).isEqualTo(3)
        assertThat(result.mask.logCodes).containsExactly(LogCodeRange.single(0x1005))
    }

    @Test
    fun hostileLengthsNeverCrash() {
        val huge = le(16) { put(0x73.toByte()); put(0); put(0); put(0); putInt(3); putInt(0xB); putInt(Int.MAX_VALUE) }
        val badEquip = le(17) { put(0x73.toByte()); put(0); put(0); put(0); putInt(3); putInt(99); putInt(8); put(1) }
        val wideSsid = le(8) { put(0x7D.toByte()); put(4); putShort(0); putShort(-1); putShort(0) }
        val result = DiagCfgParser.parse("t.cfg", hdlc(huge) + hdlc(badEquip) + hdlc(wideSsid) + byteArrayOf(0x7D))
        assertThat(result.mask.isEmpty).isTrue()
        assertThat(result.skipped).isEqualTo(3)
        assertThat(DiagCfgParser.parse("big", ByteArray(DiagCfgParser.MAX_FILE_BYTES + 1)).tooLarge).isTrue()
    }

    @Test
    fun rangesMergeOnlyWhereTheyMayJoin() {
        val mask = DiagMask(
            "m",
            logCodes = listOf(LogCodeRange(0xB0C2, 0xB0C5), LogCodeRange(0xB0C0, 0xB0C1), LogCodeRange(0xBFFF, 0xBFFF), LogCodeRange(0xC000, 0xC000)),
            ssids = listOf(SsidRange(10, 11, 1), SsidRange(12, 12, 1), SsidRange(13, 13, 2)),
            events = listOf(EventRange(5, 9), EventRange(1, 6)),
        ).normalized()
        assertThat(mask.logCodes).containsExactly(LogCodeRange(0xB0C0, 0xB0C5), LogCodeRange(0xBFFF, 0xBFFF), LogCodeRange(0xC000, 0xC000)).inOrder()
        assertThat(mask.ssids).containsExactly(SsidRange(10, 12, 1), SsidRange(13, 13, 2)).inOrder()
        assertThat(mask.events).containsExactly(EventRange(1, 9))
    }

    @Test
    fun theEstimateSumsKnownRatesAndCountsUnknownCodes() {
        val mask = DiagMask("m", logCodes = listOf(LogCodeRange(0xB0C0, 0xB0C2)))
        val estimate = RateEstimate.of(mask, mapOf(0xB0C0 to 10.0, 0xB0C1 to 1_600.0, 0x1234 to 99.0))
        assertThat(estimate.framesPerSecond).isEqualTo(1_610.0)
        assertThat(estimate.unknownCodes).isEqualTo(1)
        assertThat(estimate.overFloodGuard).isTrue()
    }

    @Test
    fun builtInPresetsHoldTheirKnownCodes() {
        assertThat(MaskPresets.rrc().hasLogCode(0xB0C0)).isTrue()
        assertThat(MaskPresets.nas().hasLogCode(0xB0EC)).isTrue()
        assertThat(MaskPresets.security().logCodeCount).isEqualTo(MaskPresets.nas().logCodeCount + MaskPresets.rrc().logCodeCount)
    }

    @Test
    fun profilePresetsComeFirstInProfileOrder() = runTest {
        val profile = object : ProfileMaskSets {
            override suspend fun maskSets() = mapOf(
                "research" to DiagMask("x"),
                "minimal" to DiagMask("x"),
                "standard" to DiagMask("x"),
            )
        }
        val presets = MaskLibrary(Optional.of(profile), Optional.empty(), Optional.empty()).presets()
        assertThat(presets.map { it.id }).containsExactly(
            "profile:minimal", "profile:standard", "profile:research", "builtin:security", "builtin:nas", "builtin:rrc",
        ).inOrder()
    }

    @Test
    fun aTemplateImportsThroughTheReadOnlyFileSource() = runTest {
        val files = object : MaskTemplateFiles {
            override suspend fun list() = listOf("/odm/etc/b.cfg", "/odm/etc/readme.txt", "/odm/etc/a.cfg")
            override suspend fun read(path: String, maxBytes: Int) = hdlc(logMask(0xB, listOf(0xC0)))
        }
        val library = MaskLibrary(Optional.empty(), Optional.of(files), Optional.empty())
        assertThat(library.templatePaths()).containsExactly("/odm/etc/a.cfg", "/odm/etc/b.cfg").inOrder()
        val imported = library.import("/odm/etc/a.cfg") as ImportResult.Imported
        assertThat(imported.preset.origin).isEqualTo(PresetOrigin.TEMPLATE)
        assertThat(imported.preset.mask.hasLogCode(0xB0C0)).isTrue()
    }
}
