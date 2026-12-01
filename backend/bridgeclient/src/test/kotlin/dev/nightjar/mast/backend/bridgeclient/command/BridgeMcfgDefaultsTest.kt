package dev.nightjar.mast.backend.bridgeclient.command

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.model.CommandOutcome
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.McfgDefault
import nightjar.contract.v1.McfgDefaultsPayload
import nightjar.contract.v1.McfgDefaultsResult
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Test

class BridgeMcfgDefaultsTest {
    private class Sent(val kind: Command.Kind, val payload: ByteString, val readOnly: Boolean)

    private class Requests(private val result: CommandResult) : BridgeRequests {
        val sent = mutableListOf<Sent>()

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> {
            sent += Sent(kind, payload, readOnly)
            return BridgeReply.Answered(result)
        }

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> =
            error("not used")

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> = error("not used")
    }

    private val path = "/nv/item_files/modem/nas/mm5g_rej27_eplmns"

    @Test
    fun theLookupCarriesTheIdAndThePathsAndAnswersTheValues() = runTest {
        val reply = McfgDefaultsResult(
            image_name = "Carrier_volte",
            defaults = listOf(
                McfgDefault(path = path, present = true, value_ = byteArrayOf(7, 1).toByteString()),
                McfgDefault(path = "/nv/item_files/none", present = false),
            ),
        )
        val requests = Requests(
            CommandResult(
                id = 1L,
                status = CommandResult.Status.STATUS_OK,
                payload = McfgDefaultsResult.ADAPTER.encodeByteString(reply),
            ),
        )

        val outcome = BridgeCommands(requests).mcfgDefaults(byteArrayOf(1, 2, 3), listOf(path, "/nv/item_files/none"))

        val sent = requests.sent.single()
        assertThat(sent.kind).isEqualTo(Command.Kind.KIND_MCFG_DEFAULTS)
        assertThat(sent.readOnly).isTrue()
        val payload = McfgDefaultsPayload.ADAPTER.decode(sent.payload)
        assertThat(payload.config_id.toByteArray()).isEqualTo(byteArrayOf(1, 2, 3))
        assertThat(payload.paths).containsExactly(path, "/nv/item_files/none").inOrder()
        val defaults = BridgeMcfgDefaults.of(outcome)!!
        assertThat(defaults.imageName).isEqualTo("Carrier_volte")
        assertThat(defaults.values[path]).isEqualTo(byteArrayOf(7, 1))
        assertThat(defaults.values.containsKey("/nv/item_files/none")).isTrue()
        assertThat(defaults.values["/nv/item_files/none"]).isNull()
    }

    @Test
    fun aBadArgumentSendsNothing() = runTest {
        val requests = Requests(CommandResult(id = 1L, status = CommandResult.Status.STATUS_OK))
        val commands = BridgeCommands(requests)

        assertThat(commands.mcfgDefaults(ByteArray(0), listOf(path))).isInstanceOf(CommandOutcome.Failed::class.java)
        assertThat(commands.mcfgDefaults(byteArrayOf(1), emptyList())).isInstanceOf(CommandOutcome.Failed::class.java)
        assertThat(commands.mcfgDefaults(byteArrayOf(1), listOf("relative")))
            .isInstanceOf(CommandOutcome.Failed::class.java)
        assertThat(commands.mcfgDefaults(byteArrayOf(1), List(BridgeCommands.MAX_MCFG_PATHS + 1) { "/p$it" }))
            .isInstanceOf(CommandOutcome.Failed::class.java)
        assertThat(requests.sent).isEmpty()
    }

    @Test
    fun anOutcomeThatIsNotASuccessOrAnEmptyResultGivesNothingAndAReason() {
        assertThat(BridgeMcfgDefaults.of(CommandOutcome.Timeout)).isNull()
        assertThat(BridgeMcfgDefaults.of(CommandOutcome.Success(ByteArray(0)))).isNull()
        assertThat(BridgeMcfgDefaults.reasonOf(CommandOutcome.Unsupported)).isEqualTo("no_image_folder")
        assertThat(BridgeMcfgDefaults.reasonOf(CommandOutcome.Timeout)).isEqualTo("lookup_timeout")
        assertThat(BridgeMcfgDefaults.reasonOf(CommandOutcome.Failed("image_not_found"))).isEqualTo("image_not_found")
    }
}
