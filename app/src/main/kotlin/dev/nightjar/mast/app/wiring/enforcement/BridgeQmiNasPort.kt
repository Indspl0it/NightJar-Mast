package dev.nightjar.mast.app.wiring.enforcement

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.command.BridgeNvStore
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.mechanisms.qminas.NasReply
import dev.nightjar.mast.enforcement.mechanisms.qminas.QmiNasPort
import nightjar.contract.v1.WriteRequest
import okio.ByteString.Companion.toByteString
import javax.inject.Singleton

/**
 * [QmiNasPort] on the bridge client. A read is the read-only QMI request of the bridge, which
 * sends only messages of its read allow-list. A write is a guarded write request of the bridge: it
 * needs a journal transaction and the exact previous value, and the bridge reads the value back.
 */
class BridgeQmiNasPort(
    private val commands: BridgeCommands,
    private val readTimeoutMs: Long = READ_TIMEOUT_MS,
    private val writeTimeoutMs: Long = WRITE_TIMEOUT_MS,
) : QmiNasPort {

    override suspend fun read(msgId: Int, tlvs: ByteArray): NasReply =
        when (val outcome = commands.qmiRequest(NAS_SERVICE, msgId, tlvs, readTimeoutMs)) {
            is CommandOutcome.Success -> NasReply.Tlvs(outcome.payload)
            is CommandOutcome.Refused -> NasReply.Unavailable("refused: ${outcome.reason}")
            is CommandOutcome.Failed -> NasReply.Unavailable("failed: ${outcome.error}")
            CommandOutcome.Timeout -> NasReply.Unavailable("timeout")
            CommandOutcome.Unsupported -> NasReply.Unavailable("unsupported")
        }

    override suspend fun write(
        msgId: Int,
        tlvs: ByteArray,
        expectPrev: ByteArray?,
        txn: TxnId,
    ): ControlResult {
        if (txn.value == 0L) return ControlResult.Refused(RefuseReason.NO_TXN, "the write has no journal transaction")
        val request = WriteRequest(
            txn_id = txn.value,
            action_id = ACTION_ID,
            qmi_msg = WriteRequest.QmiMessage(service = NAS_SERVICE, msg_id = msgId),
            nightjar_contract_v1_bytes = tlvs.toByteString(),
            // No known previous value: the bridge accepts any previous value.
            prev_bytes = expectPrev?.toByteString(),
            any = if (expectPrev == null) true else null,
        )
        return when (val reply = commands.write(request, writeTimeoutMs)) {
            is BridgeReply.Answered -> BridgeNvStore.resultOf(reply.value)
            is BridgeReply.NotSent -> BridgeNvStore.notSent(reply.reason)
            // The change may have happened. The caller reads the preference back.
            is BridgeReply.Unknown -> ControlResult.Failed("no answer to the mode preference write: ${reply.reason}")
        }
    }

    companion object {
        /** The QMI service id of the network access service. */
        const val NAS_SERVICE: Int = 3
        const val ACTION_ID: String = "qmi_nas_mode_preference"
        private const val READ_TIMEOUT_MS = 5_000L
        private const val WRITE_TIMEOUT_MS = 10_000L
    }
}

/** Binds the QMI NAS port of the mode preference adapter to the bridge client. */
@Module
@InstallIn(SingletonComponent::class)
object QmiNasWiringModule {
    @Provides
    @Singleton
    fun qmiNasPort(commands: BridgeCommands): QmiNasPort = BridgeQmiNasPort(commands)
}
