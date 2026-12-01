package dev.nightjar.mast.hook.plugins.oplus.subsys

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.payload.ipc.HookCommandRegistry
import dev.nightjar.mast.hook.payload.ipc.HookCommandStatus
import org.junit.Assert.assertThrows
import org.junit.Test
import java.lang.reflect.Constructor
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.nio.ByteBuffer

private fun bar(slot: Int = 0, txn: Long = 7L) =
    SubsysRadioCommand(SubsysMethod.SET_BAR_CELL_OPT, slot, txn, listOf(1L, 300L, 1850L, 180_000L))

private fun reset() = SubsysRadioCommand(SubsysMethod.RESET_BAR_CELL, 1, 7L, listOf(1L, 1850L, 300L))

/** Builds a payload field by field, so a test can break one field. */
private fun raw(
    version: Int = 1,
    name: String = "setBarCellOpt",
    slot: Int = 0,
    txn: Long = 7L,
    args: List<Long> = listOf(1L, 300L, 1850L, 180_000L),
    count: Int = args.size,
    extra: Int = 0,
): ByteArray {
    val nameBytes = name.toByteArray(Charsets.ISO_8859_1)
    val buffer = ByteBuffer.allocate(1 + 1 + nameBytes.size + 1 + 8 + 1 + 8 * args.size + extra)
    buffer.put(version.toByte()).put(nameBytes.size.toByte()).put(nameBytes).put(slot.toByte()).putLong(txn).put(count.toByte())
    args.forEach { buffer.putLong(it) }
    return buffer.array()
}

class SubsysRadioWireTest {
    @Test
    fun everyMethodRoundTrips() {
        val commands = listOf(
            bar(),
            reset(),
            SubsysRadioCommand(SubsysMethod.LOCK_CELL_AND_BAND, 0, -3L, listOf(2L, 627_264L, 1007L, 1L, 78L, 0L, 0L, 1L)),
            SubsysRadioCommand(SubsysMethod.UNLOCK_CELL_AND_BAND, 1, Long.MAX_VALUE, listOf(2L)),
        )
        for (command in commands) {
            assertThat(SubsysRadioWire.decode(SubsysRadioWire.encode(command))).isEqualTo(SubsysDecode.Valid(command))
        }
    }

    @Test
    fun theArgumentOrderIsTheServiceOrder() {
        assertThat(SubsysMethod.SET_BAR_CELL_OPT.args)
            .containsExactly(SubsysArg.INT, SubsysArg.INT, SubsysArg.INT, SubsysArg.DURATION_MS).inOrder()
        assertThat(SubsysMethod.LOCK_CELL_AND_BAND.args).hasSize(8)
        assertThat(SubsysMethod.LOCK_CELL_AND_BAND.args.last()).isEqualTo(SubsysArg.BOOL)
        assertThat(SubsysMethod.entries.filter { it.isRevert })
            .containsExactly(SubsysMethod.RESET_BAR_CELL, SubsysMethod.UNLOCK_CELL_AND_BAND)
    }

    @Test
    fun aNameOffTheAllowListOrANearNameIsRefused() {
        val neverCalled = listOf(
            "writeNvItem", "writeNv", "triggerModemCrash", "requireModemReboot", "resetModemConfig", "restoreNvBackup",
            "setImeiSvn", "setFactoryModeGPIO", "updateSimlockBlob", "setCarrierLockBlob", "setRegionLockBlob",
            "satelliteFirmwareDownLoad",
        )
        for (name in neverCalled) {
            assertThat(SubsysRadioWire.decode(raw(name = name, args = emptyList()))).isEqualTo(SubsysDecode.Invalid("not_allowed"))
        }
        for (name in listOf("getSceneMode", "sendSceneMode", "setbarcellopt", "setBarCellOpt ", "SetBarCellOpt", "setBarCell")) {
            assertThat(SubsysRadioWire.decode(raw(name = name))).isInstanceOf(SubsysDecode.Invalid::class.java)
        }
    }

    @Test
    fun eachBrokenFieldIsInvalid() {
        val cases = listOf(
            "version" to raw(version = 2),
            "name" to raw(name = ""),
            "name" to raw(name = "setéBarCellOpt"),
            "slot" to raw(slot = 2),
            "txn" to raw(txn = 0L),
            "argument_count" to raw(args = listOf(1L, 2L, 3L)),
            "trailing_bytes" to raw(extra = 1),
            "argument_range" to raw(args = listOf(1L, 300L, 1850L, -1L)),
        )
        for ((reason, payload) in cases) {
            assertThat(SubsysRadioWire.decode(payload)).isEqualTo(SubsysDecode.Invalid(reason))
        }
        assertThat(SubsysRadioWire.decode(raw(args = listOf(Int.MAX_VALUE + 1L, 0L, 0L, 0L))))
            .isEqualTo(SubsysDecode.Invalid("argument_range"))
        val lockWithBadFlag = raw(name = "lockCellAndBand", args = List(7) { 0L } + 2L)
        assertThat(SubsysRadioWire.decode(lockWithBadFlag)).isEqualTo(SubsysDecode.Invalid("argument_range"))
    }

    @Test
    fun emptyTooLargeAndTruncatedPayloadsAreInvalid() {
        assertThat(SubsysRadioWire.decode(ByteArray(0))).isEqualTo(SubsysDecode.Invalid("size"))
        assertThat(SubsysRadioWire.decode(ByteArray(SubsysRadioWire.MAX_PAYLOAD_BYTES + 1))).isEqualTo(SubsysDecode.Invalid("size"))
        val full = SubsysRadioWire.encode(bar())
        for (length in 1 until full.size) {
            assertThat(SubsysRadioWire.decode(full.copyOf(length))).isInstanceOf(SubsysDecode.Invalid::class.java)
        }
    }

    @Test
    fun aCommandOutOfRangeCannotBeBuilt() {
        assertThrows(IllegalArgumentException::class.java) { bar(slot = 2) }
        assertThrows(IllegalArgumentException::class.java) { bar(txn = 0L) }
        assertThrows(IllegalArgumentException::class.java) {
            SubsysRadioCommand(SubsysMethod.UNLOCK_CELL_AND_BAND, 0, 1L, listOf(1L, 2L))
        }
    }
}

class SubsysCommandHandlerTest {
    private val calls = ArrayList<SubsysRadioCommand>()

    private fun caller(result: SubsysCallResult) = SubsysRadioCaller { command ->
        calls += command
        result
    }

    private val answered = caller(SubsysCallResult.Answered(0))

    @Test
    fun anAnswerGivesOkWithTheResultCode() {
        val reply = SubsysCommandHandler.run(SubsysRadioWire.encode(bar()), caller(SubsysCallResult.Answered(5)), revert = false)

        assertThat(reply.status).isEqualTo(HookCommandStatus.OK)
        assertThat(ByteBuffer.wrap(reply.result).int).isEqualTo(5)
        assertThat(calls).containsExactly(bar())
    }

    @Test
    fun notSentGivesUnsupportedWithTheReason() {
        val reply = SubsysCommandHandler.run(SubsysRadioWire.encode(bar()), caller(SubsysCallResult.NotSent("no_radio")), revert = false)

        assertThat(reply.status).isEqualTo(HookCommandStatus.UNSUPPORTED)
        assertThat(String(reply.result, Charsets.UTF_8)).isEqualTo("no_radio")
    }

    @Test
    fun failedAndAThrowingCallerGiveFailed() {
        val failed = SubsysCommandHandler.run(SubsysRadioWire.encode(bar()), caller(SubsysCallResult.Failed("timeout")), revert = false)
        val thrown = SubsysCommandHandler.run(
            SubsysRadioWire.encode(bar()),
            SubsysRadioCaller { throw IllegalStateException("x".repeat(500)) },
            revert = false,
        )

        assertThat(failed.status).isEqualTo(HookCommandStatus.FAILED)
        assertThat(thrown.status).isEqualTo(HookCommandStatus.FAILED)
        assertThat(String(thrown.result, Charsets.UTF_8)).isEqualTo("caller_error")
    }

    @Test
    fun aForwardMethodNeverRunsOnTheRevertPath() {
        val reply = SubsysCommandHandler.run(SubsysRadioWire.encode(bar()), answered, revert = true)

        assertThat(reply.status).isEqualTo(HookCommandStatus.INVALID)
        assertThat(String(reply.result, Charsets.UTF_8)).isEqualTo(SubsysCommandHandler.REASON_WRONG_PATH)
        assertThat(calls).isEmpty()
    }

    @Test
    fun aRevertMethodRunsOnlyOnTheRevertPath() {
        assertThat(SubsysCommandHandler.run(SubsysRadioWire.encode(reset()), answered, revert = false).status)
            .isEqualTo(HookCommandStatus.INVALID)
        assertThat(calls).isEmpty()

        assertThat(SubsysCommandHandler.run(SubsysRadioWire.encode(reset()), answered, revert = true).status)
            .isEqualTo(HookCommandStatus.OK)
        assertThat(calls).containsExactly(reset())
    }

    @Test
    fun aMethodThatIsNotOnTheAllowListIsRefusedOnBothPathsAndNothingRuns() {
        for (revert in listOf(false, true)) {
            val reply = SubsysCommandHandler.run(raw(name = "writeNvItem", args = emptyList()), answered, revert)
            assertThat(reply.status).isEqualTo(HookCommandStatus.INVALID)
            assertThat(String(reply.result, Charsets.UTF_8)).isEqualTo("not_allowed")
        }
        assertThat(calls).isEmpty()
    }

    @Test
    fun registerAddsTheForwardAndRevertHandlersOnce() {
        val registry = HookCommandRegistry()

        assertThat(SubsysCommandHandler.register(registry) { answered }).isTrue()
        assertThat(SubsysCommandHandler.register(registry) { answered }).isFalse()
        assertThat(registry.kinds()).containsExactly(SubsysCommandHandler.KIND_SUBSYS_RADIO)
    }
}

class ReflectiveSubsysRadioCallerTest {
    /** Stands in for the platform AsyncResult: a public `exception` field. */
    class FakeAsyncResult(@JvmField val exception: Throwable?, @JvmField val result: Any? = null)

    class CodedException(private val code: Int) : RuntimeException("service error") {
        fun getErrorCode(): Int = code
    }

    @Test
    fun theParameterTypesMatchTheServiceSignatures() {
        val int = Int::class.javaPrimitiveType
        val long = Long::class.javaPrimitiveType
        val bool = Boolean::class.javaPrimitiveType
        assertThat(ReflectiveSubsysRadioCaller.parameterKinds(SubsysMethod.SET_BAR_CELL_OPT.args).toList())
            .containsExactly(int, int, int, long).inOrder()
        assertThat(ReflectiveSubsysRadioCaller.parameterKinds(SubsysMethod.RESET_BAR_CELL.args).toList())
            .containsExactly(int, int, int).inOrder()
        assertThat(ReflectiveSubsysRadioCaller.parameterKinds(SubsysMethod.LOCK_CELL_AND_BAND.args).toList())
            .containsExactly(int, int, int, int, int, int, int, bool).inOrder()
        assertThat(ReflectiveSubsysRadioCaller.parameterKinds(SubsysMethod.UNLOCK_CELL_AND_BAND.args).toList())
            .containsExactly(int)
    }

    @Test
    fun theArgumentValuesAreBoxedToTheParameterTypes() {
        val lock = SubsysRadioCommand(SubsysMethod.LOCK_CELL_AND_BAND, 0, 1L, listOf(2L, 3L, 4L, 5L, 6L, 1L, 7L, 1L))

        assertThat(ReflectiveSubsysRadioCaller.argumentValues(bar()).toList()).containsExactly(1, 300, 1850, 180_000L).inOrder()
        assertThat(ReflectiveSubsysRadioCaller.argumentValues(lock).toList()).containsExactly(2, 3, 4, 5, 6, 1, 7, true).inOrder()
    }

    @Test
    fun anAnswerWithoutAnExceptionIsSuccess() {
        assertThat(ReflectiveSubsysRadioCaller.resultOf(FakeAsyncResult(null))).isEqualTo(SubsysCallResult.Answered(0))
    }

    @Test
    fun anAnswerWithAnExceptionIsNeverSuccess() {
        assertThat(ReflectiveSubsysRadioCaller.resultOf(FakeAsyncResult(CodedException(28)))).isEqualTo(SubsysCallResult.Answered(28))
        assertThat(ReflectiveSubsysRadioCaller.resultOf(FakeAsyncResult(CodedException(0))))
            .isEqualTo(SubsysCallResult.Answered(ReflectiveSubsysRadioCaller.SERVICE_ERROR))
        assertThat(ReflectiveSubsysRadioCaller.resultOf(FakeAsyncResult(IllegalStateException())))
            .isEqualTo(SubsysCallResult.Answered(ReflectiveSubsysRadioCaller.SERVICE_ERROR))
    }

    @Test
    fun aMissingOrUnknownResultIsUncertain() {
        assertThat(ReflectiveSubsysRadioCaller.resultOf(null)).isInstanceOf(SubsysCallResult.Failed::class.java)
        assertThat(ReflectiveSubsysRadioCaller.resultOf("not an AsyncResult")).isInstanceOf(SubsysCallResult.Failed::class.java)
    }

    /** Stands in for the platform scene entry: a scene ID and state with getters. */
    class FakeScene(private val id: Int, private val state: Int) {
        fun getSceneId(): Int = id
        fun getSceneState(): Int = state
    }

    /** A scene entry with fields only. */
    class FieldScene(@JvmField val sceneId: Int, @JvmField val sceneState: Int)

    @Test
    fun theSceneMethodsTakeTheServiceTypes() {
        val int = Int::class.javaPrimitiveType
        assertThat(ReflectiveSubsysRadioCaller.parameterKinds(SubsysMethod.SEND_SCENE_MODE.args).toList())
            .containsExactly(int, int).inOrder()
        assertThat(ReflectiveSubsysRadioCaller.parameterKinds(SubsysMethod.GET_SCENE_MODE.args).toList())
            .containsExactly(IntArray::class.java)
        val read = SubsysRadioCommand(SubsysMethod.GET_SCENE_MODE, 0, -1L, listOf(102L))
        val values = ReflectiveSubsysRadioCaller.argumentValues(read)
        assertThat((values.single() as IntArray).toList()).containsExactly(102)
    }

    @Test
    fun aSceneReadGivesTheStateOfTheAskedScene() {
        val scenes = arrayOf<Any?>(null, FakeScene(101, 0), FakeScene(102, 1))
        assertThat(ReflectiveSubsysRadioCaller.readResultOf(FakeAsyncResult(null, scenes), 102))
            .isEqualTo(SubsysCallResult.Answered(0, 1))
        assertThat(ReflectiveSubsysRadioCaller.readResultOf(FakeAsyncResult(null, arrayOf<Any?>(FieldScene(102, 0))), 102))
            .isEqualTo(SubsysCallResult.Answered(0, 0))
    }

    @Test
    fun aSceneReadWithoutTheSceneOrWithAnErrorHasNoValue() {
        assertThat(ReflectiveSubsysRadioCaller.readResultOf(FakeAsyncResult(null, arrayOf<Any?>(FakeScene(101, 1))), 102))
            .isEqualTo(SubsysCallResult.Answered(0))
        assertThat(ReflectiveSubsysRadioCaller.readResultOf(FakeAsyncResult(null, "not a list"), 102))
            .isEqualTo(SubsysCallResult.Answered(0))
        assertThat(ReflectiveSubsysRadioCaller.readResultOf(FakeAsyncResult(CodedException(28), null), 102))
            .isEqualTo(SubsysCallResult.Answered(28))
        assertThat(ReflectiveSubsysRadioCaller.readResultOf(null, 102)).isInstanceOf(SubsysCallResult.Failed::class.java)
    }
}

class SubsysScenePathTest {
    private val calls = ArrayList<SubsysRadioCommand>()
    private val answered = SubsysRadioCaller { command ->
        calls += command
        SubsysCallResult.Answered(0)
    }

    private fun scene(mode: Long) = SubsysRadioCommand(SubsysMethod.SEND_SCENE_MODE, 0, 9L, listOf(102L, mode))

    private val read = SubsysRadioCommand(SubsysMethod.GET_SCENE_MODE, 0, -1L, listOf(102L))

    @Test
    fun theSceneCommandsRoundTrip() {
        for (command in listOf(scene(1L), scene(0L), read)) {
            assertThat(SubsysRadioWire.decode(SubsysRadioWire.encode(command))).isEqualTo(SubsysDecode.Valid(command))
        }
    }

    @Test
    fun aSceneEnterRunsOnlyOnTheForwardPath() {
        assertThat(SubsysCommandHandler.run(SubsysRadioWire.encode(scene(1L)), answered, revert = true).status)
            .isEqualTo(HookCommandStatus.INVALID)
        assertThat(calls).isEmpty()
        assertThat(SubsysCommandHandler.run(SubsysRadioWire.encode(scene(1L)), answered, revert = false).status)
            .isEqualTo(HookCommandStatus.OK)
        assertThat(calls).containsExactly(scene(1L))
    }

    @Test
    fun aSceneExitRunsOnBothPaths() {
        for (revert in listOf(false, true)) {
            assertThat(SubsysCommandHandler.run(SubsysRadioWire.encode(scene(0L)), answered, revert).status)
                .isEqualTo(HookCommandStatus.OK)
        }
        assertThat(calls).containsExactly(scene(0L), scene(0L))
    }

    @Test
    fun aReadRunsOnBothPathsAndItsValueTravelsAsASecondInteger() {
        val withValue = SubsysRadioCaller { SubsysCallResult.Answered(0, 1) }
        for (revert in listOf(false, true)) {
            val reply = SubsysCommandHandler.run(SubsysRadioWire.encode(read), withValue, revert)
            assertThat(reply.status).isEqualTo(HookCommandStatus.OK)
            val bytes = ByteBuffer.wrap(reply.result)
            assertThat(reply.result.size).isEqualTo(8)
            assertThat(bytes.int).isEqualTo(0)
            assertThat(bytes.int).isEqualTo(1)
        }
    }

    @Test
    fun onlyTheSceneMethodsAreReadsOrExits() {
        assertThat(SubsysMethod.entries.filter { it.isRead }).containsExactly(SubsysMethod.GET_SCENE_MODE)
        assertThat(SubsysMethod.entries.filter { it.exitArg != null }).containsExactly(SubsysMethod.SEND_SCENE_MODE)
        assertThat(SubsysMethod.SET_BAR_CELL_OPT.runsOnRevertPath(listOf(1L, 300L, 1850L, 0L))).isFalse()
    }
}
