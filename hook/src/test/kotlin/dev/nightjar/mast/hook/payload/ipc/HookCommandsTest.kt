package dev.nightjar.mast.hook.payload.ipc

import dev.nightjar.mast.hook.core.HookSwitches
import dev.nightjar.mast.hook.ipc.IHookSink
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HookCommandsTest {
    private class Answer(val requestId: Long, val status: Int, val result: ByteArray)

    private class RecordingSink : CommandResultSink {
        val answers = mutableListOf<Answer>()

        override fun send(requestId: Long, status: Int, result: ByteArray): Boolean {
            answers += Answer(requestId, status, result)
            return true
        }

        fun statuses(): List<Int> = answers.map { it.status }
    }

    private val registry = HookCommandRegistry()
    private val scheduler = ManualScheduler()
    private val sink = RecordingSink()
    private val router = HookCommandRouter(registry, scheduler, maxQueued = 2).also {
        it.onAppConnected(sink)
    }

    // An object expression, not a lambda: a lambda that captures nothing compiles to one shared
    // instance, and the registry tells handlers apart by identity.
    private fun echo(): HookCommandHandler = object : HookCommandHandler {
        override fun run(payload: ByteArray): HookCommandReply = HookCommandReply.ok(payload.reversedArray())
    }

    @Test
    fun statusValuesMatchTheAidlConstants() {
        assertEquals(IHookSink.COMMAND_OK, HookCommandStatus.OK)
        assertEquals(IHookSink.COMMAND_UNSUPPORTED, HookCommandStatus.UNSUPPORTED)
        assertEquals(IHookSink.COMMAND_FAILED, HookCommandStatus.FAILED)
        assertEquals(IHookSink.COMMAND_INVALID, HookCommandStatus.INVALID)
        assertEquals(IHookSink.COMMAND_BUSY, HookCommandStatus.BUSY)
    }

    @Test
    fun aCommandRunsOnTheCommandThreadAndAnswersWithItsRequestId() {
        registry.register(101, handler = echo())

        router.onCommand(7L, 101, byteArrayOf(1, 2, 3))
        assertTrue(sink.answers.isEmpty(), "nothing runs on the binder thread")
        scheduler.runPending()

        val answer = sink.answers.single()
        assertEquals(7L, answer.requestId)
        assertEquals(HookCommandStatus.OK, answer.status)
        assertContentEquals(byteArrayOf(3, 2, 1), answer.result)
    }

    @Test
    fun anUnknownKindIsAnsweredUnsupported() {
        router.onCommand(8L, 999, byteArrayOf())
        assertEquals(listOf(HookCommandStatus.UNSUPPORTED), sink.statuses())
        assertEquals(8L, sink.answers.single().requestId)
    }

    @Test
    fun aRevertRunsItsRevertHandler() {
        val ran = mutableListOf<String>()
        registry.register(
            201,
            revert = HookCommandHandler { ran += "revert"; HookCommandReply.ok() },
        ) { ran += "change"; HookCommandReply.ok() }
        router.onCommand(1L, HookCommandKinds.revertOf(201), byteArrayOf())
        scheduler.runPending()
        assertEquals(listOf(HookCommandStatus.OK), sink.statuses())
        assertEquals(listOf("revert"), ran)
    }

    @Test
    fun aRevertOfAKindWithoutARevertHandlerIsUnsupported() {
        registry.register(201) { HookCommandReply.ok() }
        router.onCommand(1L, HookCommandKinds.revertOf(201), byteArrayOf())
        router.onCommand(2L, HookCommandKinds.revertOf(999), byteArrayOf())
        assertEquals(listOf(HookCommandStatus.UNSUPPORTED, HookCommandStatus.UNSUPPORTED), sink.statuses())
    }

    @Test
    fun aKindWithTheRevertFlagCannotBeRegistered() {
        assertFalse(registry.register(HookCommandKinds.revertOf(201)) { HookCommandReply.ok() })
        assertTrue(registry.kinds().isEmpty())
    }

    @Test
    fun aMissingOrTooLargePayloadIsInvalid() {
        registry.register(101, handler = echo())
        router.onCommand(1L, 101, null)
        router.onCommand(2L, 101, ByteArray(HookIpc.MAX_COMMAND_PAYLOAD_BYTES + 1))
        assertEquals(listOf(HookCommandStatus.INVALID, HookCommandStatus.INVALID), sink.statuses())
    }

    @Test
    fun tooManyWaitingCommandsAreAnsweredBusy() {
        registry.register(101, handler = echo())
        repeat(3) { router.onCommand(it + 1L, 101, byteArrayOf()) }
        assertEquals(listOf(HookCommandStatus.BUSY), sink.statuses())
        scheduler.runPending()
        router.onCommand(4L, 101, byteArrayOf())
        scheduler.runPending()
        assertEquals(4, sink.answers.size)
    }

    @Test
    fun aFailingHandlerABadStatusAndATooLargeResultAreFailed() {
        registry.register(1) { error("broken") }
        registry.register(2) { HookCommandReply(42) }
        registry.register(3) { HookCommandReply.ok(ByteArray(HookIpc.MAX_COMMAND_RESULT_BYTES + 1)) }
        router.onCommand(1L, 1, byteArrayOf())
        router.onCommand(2L, 2, byteArrayOf())
        scheduler.runPending()
        router.onCommand(3L, 3, byteArrayOf())
        scheduler.runPending()
        assertEquals(List(3) { HookCommandStatus.FAILED }, sink.statuses())
    }

    @Test
    fun anAnswerFromAnEarlierAppSessionIsDropped() {
        registry.register(101, handler = echo())
        router.onCommand(1L, 101, byteArrayOf())
        router.onAppLost()
        scheduler.runPending()
        assertTrue(sink.answers.isEmpty())

        val next = RecordingSink()
        router.onCommand(2L, 101, byteArrayOf())
        router.onAppConnected(next)
        scheduler.runPending()
        assertTrue(next.answers.isEmpty(), "the command came before this session")
        router.onCommand(3L, 101, byteArrayOf())
        scheduler.runPending()
        assertEquals(listOf(3L), next.answers.map { it.requestId })
    }

    @Test
    fun theRegistryKeepsOneHandlerPerKind() {
        val first = echo()
        assertTrue(registry.register(101, handler = first))
        assertFalse(registry.register(101, handler = echo()))
        assertFalse(registry.register(0, handler = echo()))
        assertFalse(registry.register(-1, handler = echo()))
        assertEquals(listOf(101), registry.kinds())
        assertFalse(registry.unregister(101, echo()))
        assertTrue(registry.unregister(101, first))
        assertEquals(emptyList(), registry.kinds())
    }

    @Test
    fun theDispatcherChecksTheCallerAndTheRequestIdFirst() {
        registry.register(101, handler = echo())
        val handler = ProcessControlHandler(HookSwitches(), commands = { router })
        val dispatcher = ControlDispatcher(isAllowedCaller = { it == APP_UID }, handler = handler)

        assertEquals(ControlOutcome.REJECTED_CALLER, dispatcher.runCommand(OTHER_UID, 1L, 101, byteArrayOf()))
        assertEquals(ControlOutcome.REJECTED_INPUT, dispatcher.runCommand(APP_UID, 0L, 101, byteArrayOf()))
        assertEquals(ControlOutcome.APPLIED, dispatcher.runCommand(APP_UID, 9L, 101, byteArrayOf(1)))
        scheduler.runPending()

        assertEquals(listOf(9L), sink.answers.map { it.requestId })
        assertEquals(1L, dispatcher.rejectedCallerCount)
    }

    private companion object {
        const val APP_UID = 10_123
        const val OTHER_UID = 10_456
    }
}
