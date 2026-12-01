package dev.nightjar.mast.research.nv

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.write.ResearchWriteRequest
import org.junit.Test

class NvWriteInputTest {

    @Test
    fun hexPairsParseWithSpaces() {
        assertThat(NvWriteInput.parseHex("01 00 ff")).isEqualTo(byteArrayOf(1, 0, -1))
        assertThat(NvWriteInput.parseHex("0A0b")).isEqualTo(byteArrayOf(10, 11))
        assertThat(NvWriteInput.parseHex("")).isEqualTo(ByteArray(0))
    }

    @Test
    fun badHexIsRefused() {
        assertThat(NvWriteInput.parseHex("0")).isNull()
        assertThat(NvWriteInput.parseHex("zz")).isNull()
        assertThat(NvWriteInput.parseHex("0x01")).isNull()
        assertThat(NvWriteInput.parseHex("00".repeat(ResearchWriteRequest.MAX_VALUE_BYTES + 1))).isNull()
    }

    @Test
    fun hexRoundTrips() {
        val bytes = byteArrayOf(0, 1, 127, -128, -1)
        assertThat(NvWriteInput.toHex(bytes)).isEqualTo("00 01 7f 80 ff")
        assertThat(NvWriteInput.parseHex(NvWriteInput.toHex(bytes))).isEqualTo(bytes)
    }

    private fun read(policy: NvPolicy?, size: Int = 4, truncated: Boolean = false) =
        FileState.Read(ByteArray(size), truncated, policy, null)

    @Test
    fun anyFullyReadItemThatFitsCanBeWritten() {
        val allowed = NvPolicy(allowListed = true, encoding = null, label = null)
        assertThat(NvExplorerViewModel.canWrite(read(allowed))).isTrue()
        assertThat(NvExplorerViewModel.canWrite(read(null))).isTrue()
        assertThat(NvExplorerViewModel.canWrite(read(allowed.copy(allowListed = false)))).isTrue()
        assertThat(NvExplorerViewModel.canWrite(read(allowed, truncated = true))).isFalse()
        assertThat(NvExplorerViewModel.canWrite(read(allowed, size = ResearchWriteRequest.MAX_VALUE_BYTES + 1))).isFalse()
    }
}
