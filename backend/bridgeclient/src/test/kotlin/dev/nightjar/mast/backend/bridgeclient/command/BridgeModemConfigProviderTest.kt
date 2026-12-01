package dev.nightjar.mast.backend.bridgeclient.command

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.command.BridgeModemConfigProvider.Companion.tlv
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.DeviceReadResult
import dev.nightjar.mast.dal.api.provider.extra.ModemConfig
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigId
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.QmiRequestPayload
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Test
import java.io.IOException

class BridgeModemConfigProviderTest {

    /** A fake bridge with one active software configuration and a list of configurations. */
    private class FakeModem : BridgeRequests {
        var active: ByteArray? = "cfg-a".toByteArray()
        var configs: List<ByteArray> = listOf("cfg-a".toByteArray(), "cfg-b".toByteArray())
        var failRead: Boolean = false
        var writeStatus: WriteResult.Status = WriteResult.Status.STATUS_WRITTEN
        var writeReply: ((WriteRequest) -> BridgeReply<WriteResult>)? = null
        val writes = mutableListOf<WriteRequest>()
        val reads = mutableListOf<QmiRequestPayload>()

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> {
            assertThat(readOnly).isTrue()
            assertThat(kind).isEqualTo(Command.Kind.KIND_QMI_REQUEST)
            val request = QmiRequestPayload.ADAPTER.decode(payload)
            reads += request
            assertThat(request.service).isEqualTo(BridgeModemConfigProvider.SERVICE)
            val answer = when {
                failRead -> tlv(0x02, byteArrayOf(1, 0, 0x31, 0))
                request.msg_id == BridgeModemConfigProvider.MSG_GET_SELECTED_CONFIG -> {
                    val id = active
                    indicationOk() + (if (id == null) ByteArray(0) else tlv(0x11, byteArrayOf(id.size.toByte()) + id))
                }
                request.msg_id == BridgeModemConfigProvider.MSG_LIST_CONFIGS -> {
                    val list = configs.fold(byteArrayOf(configs.size.toByte())) { acc, id ->
                        acc + byteArrayOf(1, 0, 0, 0, id.size.toByte()) + id
                    }
                    indicationOk() + tlv(0x11, list)
                }
                request.msg_id == BridgeModemConfigProvider.MSG_GET_CONFIG_INFO -> {
                    val description = "Test carrier".toByteArray()
                    indicationOk() + tlv(0x12, byteArrayOf(description.size.toByte()) + description) +
                        tlv(0x13, byteArrayOf(7, 0, 0, 0))
                }
                else -> tlv(0x02, byteArrayOf(1, 0, 0x47, 0))
            }
            return BridgeReply.Answered(
                CommandResult(id = 1L, status = CommandResult.Status.STATUS_OK, payload = answer.toByteString()),
            )
        }

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> {
            writes += request
            writeReply?.let { return it(request) }
            if (writeStatus == WriteResult.Status.STATUS_WRITTEN) {
                active = request.nightjar_contract_v1_bytes.toByteArray().copyOfRange(8, request.nightjar_contract_v1_bytes.size)
            }
            return BridgeReply.Answered(
                WriteResult(
                    txn_id = request.txn_id,
                    status = writeStatus,
                    readback = (active ?: ByteArray(0)).toByteString(),
                ),
            )
        }

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> =
            BridgeReply.Answered(RestoreReport(request_id = 1L))

        private fun indicationOk(): ByteArray = tlv(0x01, byteArrayOf(0, 0))
    }

    private val modem = FakeModem()
    private val provider = BridgeModemConfigProvider(BridgeCommands(modem))
    private val cfgA = requireNotNull(ModemConfigId.ofBytes("cfg-a".toByteArray()))
    private val cfgB = requireNotNull(ModemConfigId.ofBytes("cfg-b".toByteArray()))

    @Test
    fun theActiveConfigurationIsReadFromTheIndication() = runTest {
        assertThat(provider.activeConfig()).isEqualTo(DeviceReadResult.Known(cfgA))
        // The configuration type goes as four bytes in TLV 0x01: software (1).
        assertThat(modem.reads.single().tlvs.toByteArray()).isEqualTo(byteArrayOf(0x01, 4, 0, 1, 0, 0, 0))

        modem.active = null
        assertThat(provider.activeConfig()).isEqualTo(DeviceReadResult.Known(null))
    }

    @Test
    fun theListHasEachConfigurationWithItsInfo() = runTest {
        val result = provider.configs()
        assertThat(result).isEqualTo(
            DeviceReadResult.Known(
                listOf(ModemConfig(cfgA, "Test carrier", 7L), ModemConfig(cfgB, "Test carrier", 7L)),
            ),
        )
        // The list request carries the type in TLV 0x11.
        assertThat(modem.reads.first().tlvs.toByteArray()).isEqualTo(byteArrayOf(0x11, 4, 0, 1, 0, 0, 0))
    }

    @Test
    fun aModemFailureIsAFailedRead() = runTest {
        modem.failRead = true
        assertThat(provider.activeConfig()).isInstanceOf(DeviceReadResult.Failed::class.java)
        assertThat(provider.configs()).isInstanceOf(DeviceReadResult.Failed::class.java)
    }

    @Test
    fun aSelectionGoesToTheGuardedWriterWithTheExpectedPreviousId() = runTest {
        val result = provider.select(cfgB, cfgA, TxnId(9L))
        assertThat(result).isEqualTo(ControlResult.Done(cfgB.bytes()))
        val request = modem.writes.single()
        assertThat(request.qmi_msg?.service).isEqualTo(36)
        assertThat(request.qmi_msg?.msg_id).isEqualTo(0x23)
        assertThat(request.prev_bytes?.toByteArray()).isEqualTo(cfgA.bytes())
        // TLV 0x01: software type (four bytes), ID length, ID.
        assertThat(request.nightjar_contract_v1_bytes.toByteArray())
            .isEqualTo(byteArrayOf(0x01, 10, 0, 1, 0, 0, 0, 5) + "cfg-b".toByteArray())
    }

    @Test
    fun aSelectionWithoutTransactionIsNotSent() = runTest {
        assertThat(provider.select(cfgB, cfgA, TxnId(0L)))
            .isEqualTo(ControlResult.Refused(RefuseReason.NO_TXN, "the change has no journal transaction"))
        assertThat(modem.writes).isEmpty()
    }

    @Test
    fun writerRefusalsMapToTheSharedReasons() = runTest {
        modem.writeStatus = WriteResult.Status.STATUS_REFUSED_PREV_MISMATCH
        assertThat((provider.select(cfgB, cfgA, TxnId(9L)) as ControlResult.Refused).reason)
            .isEqualTo(RefuseReason.PREV_MISMATCH)
    }

    @Test(expected = IOException::class)
    fun aLostAnswerIsUncertain() = runTest {
        modem.writeReply = { BridgeReply.Unknown("timeout") }
        provider.select(cfgB, cfgA, TxnId(9L))
    }

    @Test
    fun aRevertSelectsThePreviousIdOnlyWhenItIsNotActive() = runTest {
        modem.active = "cfg-b".toByteArray()
        assertThat(provider.revertSelection(cfgA, TxnId(10L))).isEqualTo(ControlResult.Done(cfgA.bytes()))
        assertThat(modem.writes.single().prev_bytes?.toByteArray()).isEqualTo(cfgB.bytes())

        assertThat(provider.revertSelection(cfgA, TxnId(11L))).isEqualTo(ControlResult.Done(cfgA.bytes()))
        assertThat(modem.writes).hasSize(1)
    }

    @Test
    fun tlvParsingRefusesBrokenAreas() {
        assertThat(BridgeModemConfigProvider.parseTlvs(byteArrayOf(0x01, 2, 0, 0))).isNull()
        assertThat(BridgeModemConfigProvider.parseTlvs(byteArrayOf(0x01, 1, 0, 0, 0x01, 1, 0, 0))).isNull()
        assertThat(BridgeModemConfigProvider.parseTlvs(ByteArray(0))).isEmpty()
        // Count 2, one entry.
        val oneOfTwo = mapOf(0x11 to byteArrayOf(2, 1, 0, 0, 0, 1, 0x41))
        assertThat(BridgeModemConfigProvider.parseConfigs(oneOfTwo)).isNull()
        // A platform entry is left out.
        val platform = mapOf(0x11 to byteArrayOf(1, 0, 0, 0, 0, 1, 0x41))
        assertThat(BridgeModemConfigProvider.parseConfigs(platform)).isEmpty()
    }
}
