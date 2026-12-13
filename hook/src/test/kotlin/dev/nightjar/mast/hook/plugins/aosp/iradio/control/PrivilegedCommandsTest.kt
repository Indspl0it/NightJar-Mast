package dev.nightjar.mast.hook.plugins.aosp.iradio.control

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.payload.ipc.CommandResultSink
import dev.nightjar.mast.hook.payload.ipc.HookCommandKinds
import dev.nightjar.mast.hook.payload.ipc.HookCommandRegistry
import dev.nightjar.mast.hook.payload.ipc.HookCommandRouter
import dev.nightjar.mast.hook.payload.ipc.HookCommandStatus
import dev.nightjar.mast.hook.payload.ipc.ManualScheduler
import org.junit.Test

class PrivilegedCommandsTest {
    private class Port : PrivilegedTelephony {
        var mask = 0xFFFFFL
        var nullCipher = true
        val writes = mutableListOf<String>()
        var subIds: Map<Int, Int> = mapOf(0 to 1, 1 to 4)
        var loaded: Boolean? = null

        override fun subscriptionOf(slot: Int): Int =
            subIds[slot] ?: throw TelephonyCallException(unsupported = false, "no_subscription")

        override fun allowedTypesLoaded(slot: Int): Boolean? = loaded

        override fun allowedNetworkTypes(slot: Int, reason: Int): Long = mask
        override fun setAllowedNetworkTypes(slot: Int, reason: Int, bitmask: Long) {
            writes += "types:$slot"
            mask = bitmask
        }

        override fun nullCipherAllowed(): Boolean = nullCipher
        override fun setNullCipherAllowed(allowed: Boolean) {
            writes += "null_cipher"
            nullCipher = allowed
        }

        override fun identifierDisclosureNotifications(): Boolean = throw TelephonyCallException(true, "unsupported")
        override fun setIdentifierDisclosureNotifications(on: Boolean) = throw TelephonyCallException(true, "unsupported")
        override fun nullCipherNotifications(): Boolean = throw TelephonyCallException(false, "binder_died")
        override fun setNullCipherNotifications(on: Boolean) = throw TelephonyCallException(false, "binder_died")
    }

    private val port = Port()
    private val answers = mutableListOf<Pair<Int, ByteArray>>()
    private val registry = HookCommandRegistry()
    private val scheduler = ManualScheduler()

    private val router = HookCommandRouter(registry, scheduler).also { router ->
        router.onAppConnected(CommandResultSink { _, status, result -> answers += status to result; true })
    }

    private val kinds = PrivilegedCommands.registerAll(registry) { PrivilegedCalls { port } }

    private fun send(kind: Int, vararg payload: Int): Pair<Int, ByteArray> {
        router.onCommand(1L, kind, ByteArray(payload.size) { payload[it].toByte() })
        scheduler.runPending()
        return answers.removeAt(0)
    }

    private fun texts(bytes: ByteArray): List<String> {
        val out = mutableListOf<String>()
        var at = 0
        while (at + 2 <= bytes.size) {
            val size = (bytes[at].toInt() and 0xFF shl 8) or (bytes[at + 1].toInt() and 0xFF)
            out += String(bytes, at + 2, size, Charsets.UTF_8)
            at += 2 + size
        }
        return out
    }

    @Test
    fun everyKindIsRegisteredAsARadioCommand() {
        assertThat(kinds).containsExactly(
            PrivilegedCommands.KIND_SET_ALLOWED_2G,
            PrivilegedCommands.KIND_REQUIRE_CIPHER,
            PrivilegedCommands.KIND_IDENTIFIER_TRANSPARENCY,
            PrivilegedCommands.KIND_SECURITY_ALGORITHMS_UPDATED,
            PrivilegedCommands.KIND_N1_MODE,
            PrivilegedCommands.KIND_READ_ALLOWED_2G,
        )
    }

    @Test
    fun theMaskReadAnswersWithTheSubscriptionIdTheMaskAndTheLoadedState() {
        port.subIds = mapOf(0 to 1, 1 to 4)
        port.loaded = false
        val (status, result) = send(PrivilegedCommands.KIND_READ_ALLOWED_2G, 1)
        assertThat(status).isEqualTo(HookCommandStatus.OK)
        assertThat(texts(result)).containsExactly("4", 0xFFFFFL.toString(), "0").inOrder()
        assertThat(port.writes).isEmpty()

        port.subIds = emptyMap()
        val failed = send(PrivilegedCommands.KIND_READ_ALLOWED_2G, 1)
        assertThat(failed.first).isEqualTo(HookCommandStatus.FAILED)
        assertThat(texts(failed.second)).containsExactly("no_subscription", "").inOrder()
        assertThat(send(PrivilegedCommands.KIND_READ_ALLOWED_2G, 1, 0).first).isEqualTo(HookCommandStatus.INVALID)
    }

    @Test
    fun disallowing2GAnswersWithThePriorAndNewMasks() {
        val (status, result) = send(PrivilegedCommands.KIND_SET_ALLOWED_2G, 0, 0)

        assertThat(status).isEqualTo(HookCommandStatus.OK)
        val expected = 0xFFFFFL and PrivilegedCalls.BITMASK_2G.inv()
        assertThat(texts(result)).containsExactly(0xFFFFFL.toString(), expected.toString()).inOrder()
        assertThat(port.mask).isEqualTo(expected)
    }

    @Test
    fun unsupportedFailedAndN1AnswersCarryTheReason() {
        val unsupported = send(PrivilegedCommands.KIND_IDENTIFIER_TRANSPARENCY, 1)
        assertThat(unsupported.first).isEqualTo(HookCommandStatus.UNSUPPORTED)
        assertThat(texts(unsupported.second)).containsExactly("modem_unsupported")

        val failed = send(PrivilegedCommands.KIND_SECURITY_ALGORITHMS_UPDATED, 1)
        assertThat(failed.first).isEqualTo(HookCommandStatus.FAILED)
        assertThat(texts(failed.second)).containsExactly("binder_died", "").inOrder()

        val n1 = send(PrivilegedCommands.KIND_N1_MODE, 0)
        assertThat(n1.first).isEqualTo(HookCommandStatus.UNSUPPORTED)
        assertThat(texts(n1.second)).containsExactly("no_app_api")
    }

    @Test
    fun aRevertKindRunsTheSameChange() {
        port.mask = 0xFFFFFL and PrivilegedCalls.BITMASK_2G.inv()

        val revert = send(HookCommandKinds.revertOf(PrivilegedCommands.KIND_SET_ALLOWED_2G), 0, 1)

        assertThat(revert.first).isEqualTo(HookCommandStatus.OK)
        assertThat(port.mask).isEqualTo(0xFFFFFL)
    }

    @Test
    fun malformedPayloadsAndBadSlotsAreInvalid() {
        assertThat(send(PrivilegedCommands.KIND_SET_ALLOWED_2G, 0).first).isEqualTo(HookCommandStatus.INVALID)
        assertThat(send(PrivilegedCommands.KIND_SET_ALLOWED_2G, 0, 2).first).isEqualTo(HookCommandStatus.INVALID)
        assertThat(send(PrivilegedCommands.KIND_SET_ALLOWED_2G, 9, 1).first).isEqualTo(HookCommandStatus.INVALID)
        assertThat(send(PrivilegedCommands.KIND_REQUIRE_CIPHER).first).isEqualTo(HookCommandStatus.INVALID)
        assertThat(send(PrivilegedCommands.KIND_REQUIRE_CIPHER, 1, 1).first).isEqualTo(HookCommandStatus.INVALID)
        assertThat(port.writes).isEmpty()
    }
}
