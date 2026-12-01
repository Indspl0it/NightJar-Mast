package dev.nightjar.mast.backend.qualcomm.uim

import dev.nightjar.mast.backend.qualcomm.uim.UimFileReader.FileRead
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class UimFileReaderTest {
    private val usim = listOf(0x3F00, 0x7FFF)

    private fun ok(data: ByteArray): ByteArray =
        byteArrayOf(0x02, 4, 0, 0, 0, 0, 0, 0x11, (data.size + 2).toByte(), 0, data.size.toByte(), 0) + data

    @Test
    fun requestNamesTheSessionTheFileAndTheWholeFile() {
        val tlvs = UimFileReader.requestTlvs(2, 0x6F7B, usim, record = false)

        val expected = byteArrayOf(
            0x01, 2, 0, 2, 0,
            0x02, 7, 0, 0x7B, 0x6F, 4, 0x00, 0x3F, 0xFF.toByte(), 0x7F,
            0x03, 4, 0, 0, 0, 0, 0,
        )
        assertContentEquals(expected, tlvs)
    }

    @Test
    fun aRecordFileReadsTheFirstRecord() {
        val tlvs = UimFileReader.requestTlvs(0, 0x6F42, usim, record = true)

        assertContentEquals(byteArrayOf(1, 0, 0, 0), tlvs.takeLast(4).toByteArray())
    }

    @Test
    fun readDataTakesTheBytesOfAnOkReply() {
        assertContentEquals(byteArrayOf(1, 2, 3), UimFileReader.readData(ok(byteArrayOf(1, 2, 3))))
        assertNull(UimFileReader.readData(ok(byteArrayOf(1)).also { it[3] = 1 }))
        assertNull(UimFileReader.readData(byteArrayOf(0x02, 4, 0, 0, 0, 0, 0)))
    }

    @Test
    fun theSessionOfASlot() {
        assertEquals(0, UimFileReader.sessionType(0))
        assertEquals(2, UimFileReader.sessionType(1))
        assertNull(UimFileReader.sessionType(2))
        assertNull(UimFileReader.sessionType(-1))
    }

    @Test
    fun readSendsTheUimMessageForTheFileKind() = runTest {
        val sent = ArrayList<Pair<Int, Int>>()
        val reader = UimFileReader { service, message, _ ->
            sent += service to message
            CommandOutcome.Success(ok(byteArrayOf(7)))
        }

        val whole = reader.read(0, 0x6F7B, usim, record = false)
        val record = reader.read(1, 0x6F42, usim, record = true)

        assertContentEquals(byteArrayOf(7), assertIs<FileRead.Data>(whole).bytes)
        assertIs<FileRead.Data>(record)
        assertEquals(listOf(11 to 0x0020, 11 to 0x0021), sent)
    }

    @Test
    fun readMapsEveryOutcomeAndSendsNothingForAnUnknownSlot() = runTest {
        var calls = 0
        fun reader(outcome: CommandOutcome) = UimFileReader { _, _, _ ->
            calls++
            outcome
        }

        assertEquals(FileRead.Refused, reader(CommandOutcome.Refused(RefuseReason.entries.first(), "x")).read(0, 1, usim, false))
        assertEquals(FileRead.Refused, reader(CommandOutcome.Failed("modem: not_allowed")).read(0, 1, usim, false))
        assertEquals(FileRead.Unavailable, reader(CommandOutcome.Failed("modem: no card")).read(0, 1, usim, false))
        assertEquals(FileRead.Unavailable, reader(CommandOutcome.Timeout).read(0, 1, usim, false))
        assertEquals(FileRead.Unavailable, reader(CommandOutcome.Unsupported).read(0, 1, usim, false))
        assertEquals(FileRead.Unavailable, reader(CommandOutcome.Success(byteArrayOf(1))).read(0, 1, usim, false))
        val before = calls
        assertEquals(FileRead.Unavailable, reader(CommandOutcome.Timeout).read(5, 1, usim, false))
        assertEquals(before, calls)
    }
}
