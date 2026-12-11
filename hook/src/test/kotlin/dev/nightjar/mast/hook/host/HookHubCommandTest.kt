package dev.nightjar.mast.hook.host

import dev.nightjar.mast.hook.ipc.IHookSink
import dev.nightjar.mast.hook.payload.ipc.CommandResultSink
import dev.nightjar.mast.hook.payload.ipc.HookCommandHandler
import dev.nightjar.mast.hook.payload.ipc.HookCommandKinds
import dev.nightjar.mast.hook.payload.ipc.HookCommandRegistry
import dev.nightjar.mast.hook.payload.ipc.HookCommandReply
import dev.nightjar.mast.hook.payload.ipc.HookCommandRouter
import dev.nightjar.mast.hook.payload.ipc.ManualScheduler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HookHubCommandTest {
    private val identity = FakePeerIdentity.standard()
    private val clock = FakeNanos()
    private val hub = HookHub(SinkCallerPolicy(identity), clock, firstRequestId = 100L)

    private fun registerPhone(control: FakeControl = FakeControl()): FakeControl {
        assertEquals(HostLimits.PROTOCOL_VERSION, hub.register(PHONE_UID, control, "com.android.phone", null))
        return control
    }

    @Test
    fun hostStatusValuesMatchTheAidlConstants() {
        assertEquals(IHookSink.COMMAND_OK, HookCommandResult.OK)
        assertEquals(IHookSink.COMMAND_UNSUPPORTED, HookCommandResult.UNSUPPORTED)
        assertEquals(IHookSink.COMMAND_FAILED, HookCommandResult.FAILED)
        assertEquals(IHookSink.COMMAND_INVALID, HookCommandResult.INVALID)
        assertEquals(IHookSink.COMMAND_BUSY, HookCommandResult.BUSY)
    }

    @Test
    fun aCommandRoundTripsWithItsRequestId() = runTest {
        val control = registerPhone()
        control.onCommand = { id, _, payload ->
            hub.onCommandResult(PHONE_UID, id, HookCommandResult.OK, payload + 9.toByte())
        }

        val result = hub.runCommand(PHONE_UID, 101, byteArrayOf(1, 2))

        assertEquals(HookCommandResult.OK, result.status)
        assertContentEquals(byteArrayOf(1, 2, 9), result.result)
        assertEquals(100L, control.commands.single().first)
        assertEquals(101, control.commands.single().second)
    }

    @Test
    fun aRevertIsSentWithTheRevertFlagInTheKind() = runTest {
        val control = registerPhone()
        control.onCommand = { id, _, _ -> hub.onCommandResult(PHONE_UID, id, HookCommandResult.OK, byteArrayOf()) }

        assertEquals(HookCommandResult.OK, hub.runCommand(PHONE_UID, 101, byteArrayOf(), revert = true).status)

        assertEquals(HookCommandKinds.revertOf(101), control.commands.single().second)
        assertTrue(HookCommandKinds.isRevert(control.commands.single().second))
        assertEquals(101, HookCommandKinds.baseKind(control.commands.single().second))
    }

    @Test
    fun aKindThatAlreadyCarriesTheRevertFlagIsInvalidAndNotSent() = runTest {
        val control = registerPhone()

        val result = hub.runCommand(PHONE_UID, HookCommandKinds.revertOf(101), byteArrayOf())

        assertEquals(HookCommandResult.INVALID, result.status)
        assertTrue(control.commands.isEmpty())
    }

    @Test
    fun noAnswerInTheTimeLimitIsATimeout() = runTest {
        val control = registerPhone()
        val call = async { hub.runCommand(PHONE_UID, 101, byteArrayOf(), timeoutMs = 1_000L) }
        advanceTimeBy(1_001L)
        runCurrent()

        assertEquals(HookCommandResult.TIMEOUT, call.await().status)
        // A late answer finds no waiting call and changes nothing.
        hub.onCommandResult(PHONE_UID, control.commands.single().first, HookCommandResult.OK, byteArrayOf())
    }

    @Test
    fun answersAreMatchedByRequestIdAndProcess() = runTest {
        val control = registerPhone()
        val first = async { hub.runCommand(PHONE_UID, 101, byteArrayOf(), timeoutMs = 5_000L) }
        val second = async { hub.runCommand(PHONE_UID, 201, byteArrayOf(), timeoutMs = 5_000L) }
        runCurrent()
        val (firstId, secondId) = control.commands.map { it.first }

        // An unknown id and an answer from another UID are dropped.
        hub.onCommandResult(PHONE_UID, 999L, HookCommandResult.OK, byteArrayOf())
        hub.onCommandResult(OTHER_APP_UID, firstId, HookCommandResult.OK, byteArrayOf())
        hub.onCommandResult(PHONE_UID, secondId, HookCommandResult.FAILED, byteArrayOf())
        hub.onCommandResult(PHONE_UID, firstId, HookCommandResult.OK, byteArrayOf(4))

        assertEquals(HookCommandResult(HookCommandResult.OK, byteArrayOf(4)), first.await())
        assertEquals(HookCommandResult.FAILED, second.await().status)
    }

    @Test
    fun anUnknownStatusOrATooLargeResultIsFailed() = runTest {
        val control = registerPhone()
        val tooLarge = ByteArray(HostLimits.MAX_COMMAND_RESULT_BYTES + 1)
        control.onCommand = { id, kind, _ ->
            when (kind) {
                1 -> hub.onCommandResult(PHONE_UID, id, 77, byteArrayOf())
                else -> hub.onCommandResult(PHONE_UID, id, HookCommandResult.OK, tooLarge)
            }
        }
        assertEquals(HookCommandResult.FAILED, hub.runCommand(PHONE_UID, 1, byteArrayOf()).status)
        assertEquals(HookCommandResult.FAILED, hub.runCommand(PHONE_UID, 2, byteArrayOf()).status)
    }

    @Test
    fun aCommandWithoutAProcessOrAReachableProcessIsNotSent() = runTest {
        assertEquals(HookCommandResult.NOT_REGISTERED, hub.runCommand(PHONE_UID, 101, byteArrayOf()).status)
        val control = registerPhone()
        control.alive = false
        assertEquals(HookCommandResult.NOT_SENT, hub.runCommand(PHONE_UID, 101, byteArrayOf()).status)
        val big = ByteArray(HostLimits.MAX_COMMAND_PAYLOAD_BYTES + 1)
        assertEquals(HookCommandResult.INVALID, hub.runCommand(PHONE_UID, 101, big).status)
    }

    @Test
    fun theDeathOfTheProcessEndsItsWaitingCommands() = runTest {
        val control = registerPhone()
        val call = async { hub.runCommand(PHONE_UID, 101, byteArrayOf(), timeoutMs = 5_000L) }
        runCurrent()
        control.die()
        assertEquals(HookCommandResult.CONNECTION_LOST, call.await().status)
    }

    @Test
    fun anAnswerFromAReplacedProcessIsDropped() = runTest {
        val old = registerPhone()
        val call = async { hub.runCommand(PHONE_UID, 101, byteArrayOf(), timeoutMs = 5_000L) }
        runCurrent()
        val oldId = old.commands.single().first
        registerPhone(FakeControl())
        assertEquals(HookCommandResult.CONNECTION_LOST, call.await().status)
        // The new process cannot answer the old request either.
        hub.onCommandResult(PHONE_UID, oldId, HookCommandResult.OK, byteArrayOf())
    }

    @Test
    fun anUntrustedCallerCannotAnswer() = runTest {
        val control = registerPhone()
        val call = async { hub.runCommand(PHONE_UID, 101, byteArrayOf(), timeoutMs = 1_000L) }
        runCurrent()
        // The trust cache ends and the phone package is no longer signed with the platform key.
        clock.now += HostLimits.TRUST_CACHE_NANOS
        identity.digests["com.android.phone"] = setOf(OTHER_DIGEST)
        identity.digests["com.android.stk"] = setOf(OTHER_DIGEST)
        hub.onCommandResult(PHONE_UID, control.commands.single().first, HookCommandResult.OK, byteArrayOf())
        advanceTimeBy(1_001L)
        assertEquals(HookCommandResult.TIMEOUT, call.await().status)
    }

    /**
     * App host and hook dispatcher together: the app's call reaches the hook router through the
     * control endpoint, and the router's answer comes back through the sink.
     */
    @Test
    fun theWholeChannelRoundTrips() = runTest {
        val registry = HookCommandRegistry()
        registry.register(101, handler = HookCommandHandler { HookCommandReply.ok(byteArrayOf(42)) })
        val scheduler = ManualScheduler()
        val router = HookCommandRouter(registry, scheduler)
        router.onAppConnected(
            CommandResultSink { id, status, result ->
                hub.onCommandResult(PHONE_UID, id, status, result)
                true
            },
        )
        val control = registerPhone()
        control.onCommand = { id, kind, payload -> router.onCommand(id, kind, payload) }

        val ok = async { hub.runCommand(PHONE_UID, 101, byteArrayOf()) }
        runCurrent()
        scheduler.runPending()
        assertEquals(HookCommandResult(HookCommandResult.OK, byteArrayOf(42)), ok.await())

        val unknownKind = async { hub.runCommand(PHONE_UID, 555, byteArrayOf()) }
        runCurrent()
        assertEquals(HookCommandResult.UNSUPPORTED, unknownKind.await().status)
        assertFalse(control.commands.isEmpty())
        assertTrue(control.commands.all { it.first >= 100L })
    }
}
