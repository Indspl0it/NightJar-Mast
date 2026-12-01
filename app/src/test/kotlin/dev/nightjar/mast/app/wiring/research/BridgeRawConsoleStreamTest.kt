package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.livelog.data.ConsoleSource
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.RawBatch
import nightjar.contract.v1.StreamKind
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.Test

class BridgeRawConsoleStreamTest {

    private fun batch(stream: StreamKind, vararg records: okio.ByteString) = RawBatch(
        stream = stream,
        records = records.mapIndexed { index, bytes -> RawBatch.Record(seq = index.toLong(), ts_elapsed_ns = 0L, nightjar_contract_v1_bytes = bytes) },
    )

    @Test
    fun researchStreamsBecomeConsoleLinesWhileResearchModeIsOn() = runTest {
        val stream = BridgeRawConsoleStream(
            batches = flowOf(
                batch(StreamKind.STREAM_KIND_RAW_F3, "LTE RRC: connection setup\u0000".encodeUtf8()),
                batch(StreamKind.STREAM_KIND_RAW_META, byteArrayOf(0x9E.toByte(), 0x01, 0x02).toByteString()),
                batch(StreamKind.STREAM_KIND_QMI_INDICATIONS, byteArrayOf(0x01, 0x10).toByteString()),
            ),
            researchOn = { true },
            wallMs = { 42L },
        )

        val lines = stream.lines().toList()

        assertThat(lines.map { it.source }).containsExactly(ConsoleSource.F3, ConsoleSource.META, ConsoleSource.QMI).inOrder()
        assertThat(lines[0].text).isEqualTo("LTE RRC: connection setup")
        assertThat(lines[1].text).isEqualTo("3 B · 9e0102")
        assertThat(lines.all { it.atMs == 42L && it.sim == BridgeRawConsoleStream.DEVICE_SIM }).isTrue()
    }

    @Test
    fun nothingFlowsWhileResearchModeIsOff() = runTest {
        val stream = BridgeRawConsoleStream(
            batches = flowOf(batch(StreamKind.STREAM_KIND_RAW_F3, "text".encodeUtf8())),
            researchOn = { false },
            wallMs = { 0L },
        )

        assertThat(stream.lines().toList()).isEmpty()
    }

    @Test
    fun aBinaryDebugRecordShowsAsHexAndALongRecordIsCut() {
        val binary = BridgeRawConsoleStream.textOf(ConsoleSource.F3, byteArrayOf(0x00, 0x01, 0x7F).toByteString())
        assertThat(binary).isEqualTo("3 B · 00017f")

        val long = ByteArray(BridgeRawConsoleStream.MAX_HEX_BYTES + 10) { 0x11 }.toByteString()
        val text = BridgeRawConsoleStream.textOf(ConsoleSource.QMI, long)
        assertThat(text).startsWith("${long.size} B · ")
        assertThat(text).endsWith(" …")
    }

    @Test
    fun rawFramesAreNotAConsoleStream() {
        assertThat(BridgeRawConsoleStream.sourceOf(StreamKind.STREAM_KIND_RAW_FRAMES)).isNull()
        assertThat(BridgeRawConsoleStream.sourceOf(StreamKind.STREAM_KIND_EVENTS)).isNull()
    }
}
