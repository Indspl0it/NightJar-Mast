package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.runtime.FakeLog
import dev.nightjar.mast.enforcement.snapshot.PutBack
import dev.nightjar.mast.enforcement.snapshot.StockCaptureGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootBinderInvokerTest {
    private val launcher = LoopbackLauncher()
    private val log = FakeLog()

    /** An invoker whose reads run on the test scheduler: the loopback answers at once. */
    private fun TestScope.invoker(): RootBinderInvoker =
        RootBinderInvoker(launcher, StandardTestDispatcher(testScheduler), RootBinderInvoker.CALL_TIMEOUT, log)

    private val readUser = RootBinderRequest.GetAllowedNetworkTypes(0, NetworkTypeReason.USER)

    @Test
    fun `a call starts the helper once and returns the value`() = runTest {
        val invoker = invoker()
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b101L

        val first = invoker.call(readUser)
        val second = invoker.call(RootBinderRequest.GetToggle(RootToggle.NULL_CIPHER_AND_INTEGRITY))

        assertThat(first).isEqualTo(RootBinderResult.LongValue(0b101L))
        assertThat(second).isEqualTo(RootBinderResult.BoolValue(true))
        assertThat(launcher.starts).isEqualTo(1)
        assertThat(launcher.processes.single().requestsSeen.map { it.id }).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `a void setting write is done, a boolean one returns its value`() = runTest {
        val invoker = invoker()

        assertThat(invoker.call(RootBinderRequest.SetToggle(RootToggle.N1_MODE, enabled = false, slot = 0)))
            .isEqualTo(RootBinderResult.Done)
        launcher.calls.voidSetters = false
        assertThat(invoker.call(RootBinderRequest.SetToggle(RootToggle.N1_MODE, enabled = true, slot = 0)))
            .isEqualTo(RootBinderResult.BoolValue(true))
    }

    @Test
    fun `a setting change records the request that puts the old value back`() = runTest {
        val recorded = mutableListOf<Pair<String, ByteArray>>()
        val invoker = RootBinderInvoker(
            launcher,
            StandardTestDispatcher(testScheduler),
            RootBinderInvoker.CALL_TIMEOUT,
            log,
            RootBinderRevertRecorder { setting, revert, _ -> recorded += setting to revert },
        )
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b101L

        invoker.call(RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 0b100L))
        // The same value again changes nothing, so nothing is recorded.
        invoker.call(RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 0b100L))

        val (setting, revert) = recorded.single()
        assertThat(setting).isEqualTo("rootbinder:nettype:${NetworkTypeReason.USER.code}:0")
        val back = RootBinderCodec.requestOf(RootBinderWire.decodeRequest(revert)!!)
        assertThat(back).isEqualTo(RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 0b101L))
    }

    @Test
    fun `the old value is recorded before the change is made`() = runTest {
        val maskWhenRecorded = mutableListOf<Long?>()
        val invoker = RootBinderInvoker(
            launcher,
            StandardTestDispatcher(testScheduler),
            RootBinderInvoker.CALL_TIMEOUT,
            log,
            RootBinderRevertRecorder { _, _, _ -> maskWhenRecorded += launcher.calls.masks[11 to NetworkTypeReason.USER] },
        )
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b101L

        invoker.call(RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 0b100L))

        assertThat(maskWhenRecorded).containsExactly(0b101L)
        assertThat(launcher.calls.masks[11 to NetworkTypeReason.USER]).isEqualTo(0b100L)
    }

    @Test
    fun `a record that is not kept does not stop the change and the log says the old value was not saved`() = runTest {
        val invoker = RootBinderInvoker(
            launcher,
            StandardTestDispatcher(testScheduler),
            RootBinderInvoker.CALL_TIMEOUT,
            log,
            RootBinderRevertRecorder { _, _, _ -> error("the bridge did not keep the record") },
        )
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b101L

        val result = invoker.call(RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 0b100L))

        assertThat(result).isNotInstanceOf(RootBinderResult.Unavailable::class.java)
        assertThat(launcher.calls.masks[11 to NetworkTypeReason.USER]).isEqualTo(0b100L)
        assertThat(log.messages.any { it.contains("not saved") }).isTrue()
    }

    @Test
    fun `a change whose old value cannot be read still applies and the log says the old value was not saved`() = runTest {
        val recorded = mutableListOf<String>()
        val invoker = RootBinderInvoker(
            launcher,
            StandardTestDispatcher(testScheduler),
            RootBinderInvoker.CALL_TIMEOUT,
            log,
            RootBinderRevertRecorder { setting, _, _ -> recorded += setting },
        )
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b101L
        launcher.calls.throwingCalls += "getAllowedNetworkTypesForReason"

        val result = invoker.call(RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 0b100L))

        assertThat(result).isNotInstanceOf(RootBinderResult.Unavailable::class.java)
        assertThat(recorded).isEmpty()
        assertThat(launcher.calls.masks[11 to NetworkTypeReason.USER]).isEqualTo(0b100L)
        assertThat(log.messages.any { it.contains("not saved") }).isTrue()
    }

    @Test
    fun `a put-back goes on when the current value cannot be read`() = runTest {
        val invoker = RootBinderInvoker(
            launcher,
            StandardTestDispatcher(testScheduler),
            RootBinderInvoker.CALL_TIMEOUT,
            log,
            RootBinderRevertRecorder { _, _, _ -> },
        )
        launcher.calls.throwingCalls += "getAllowedNetworkTypesForReason"

        val result = withContext(PutBack) {
            invoker.call(RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 0b100L))
        }

        assertThat(result).isNotInstanceOf(RootBinderResult.Unavailable::class.java)
        assertThat(launcher.calls.masks[11 to NetworkTypeReason.USER]).isEqualTo(0b100L)
    }

    @Test
    fun `a change starts the snapshot gate first and a read never does`() = runTest {
        val order = mutableListOf<String>()
        val invoker = RootBinderInvoker(
            launcher,
            StandardTestDispatcher(testScheduler),
            RootBinderInvoker.CALL_TIMEOUT,
            log,
            RootBinderRevertRecorder { _, _, _ -> order += "record" },
            captureGate = StockCaptureGate { slot ->
                order += "gate:$slot"
                true
            },
        )

        invoker.call(readUser)
        invoker.call(RootBinderRequest.SetToggle(RootToggle.N1_MODE, enabled = false, slot = 1))
        invoker.call(RootBinderRequest.SetToggle(RootToggle.NULL_CIPHER_AND_INTEGRITY, enabled = false))

        assertThat(order).containsExactly("gate:1", "record", "gate:null", "record").inOrder()
    }

    @Test
    fun `a change before its snapshot is finished runs at once and the log says so`() = runTest {
        val invoker = RootBinderInvoker(
            launcher,
            StandardTestDispatcher(testScheduler),
            RootBinderInvoker.CALL_TIMEOUT,
            log,
            RootBinderRevertRecorder { _, _, _ -> },
            captureGate = StockCaptureGate { false },
        )
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b101L

        val result = invoker.call(RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 0b100L))

        assertThat(result).isNotInstanceOf(RootBinderResult.Unavailable::class.java)
        assertThat(launcher.calls.masks[11 to NetworkTypeReason.USER]).isEqualTo(0b100L)
        assertThat(log.messages.single()).contains("before the stock snapshot finished")
    }

    @Test
    fun `a put-back skips the gate and goes on when the record is not kept`() = runTest {
        val gateCalls = mutableListOf<Int?>()
        val invoker = RootBinderInvoker(
            launcher,
            StandardTestDispatcher(testScheduler),
            RootBinderInvoker.CALL_TIMEOUT,
            log,
            RootBinderRevertRecorder { _, _, _ -> error("the bridge is down") },
            captureGate = StockCaptureGate { slot ->
                gateCalls += slot
                true
            },
        )
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b100L

        val result = withContext(PutBack) {
            invoker.call(RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 0b101L))
        }

        assertThat(result).isNotInstanceOf(RootBinderResult.Unavailable::class.java)
        assertThat(launcher.calls.masks[11 to NetworkTypeReason.USER]).isEqualTo(0b101L)
        assertThat(gateCalls).isEmpty()
    }

    @Test
    fun `a GNSS lock change records the lock that comes back and an absent lock comes back as 0`() = runTest {
        val recorded = mutableListOf<Pair<String, ByteArray>>()
        val invoker = RootBinderInvoker(
            launcher,
            StandardTestDispatcher(testScheduler),
            RootBinderInvoker.CALL_TIMEOUT,
            log,
            RootBinderRevertRecorder { setting, revert, _ -> recorded += setting to revert },
        )
        launcher.calls.gpsLocks[11] = 1

        invoker.call(RootBinderRequest.SetGpsLock(0, 3))
        launcher.calls.gpsLocks.remove(11)
        invoker.call(RootBinderRequest.SetGpsLock(0, 2))
        // The same value again, and 0 over an absent key, change nothing.
        launcher.calls.gpsLocks.remove(11)
        invoker.call(RootBinderRequest.SetGpsLock(0, 0))

        assertThat(recorded.map { it.first }).containsExactly("rootbinder:gpslock:0", "rootbinder:gpslock:0")
        val backs = recorded.map { RootBinderCodec.requestOf(RootBinderWire.decodeRequest(it.second)!!) }
        assertThat(backs).containsExactly(
            RootBinderRequest.SetGpsLock(0, 1),
            RootBinderRequest.SetGpsLock(0, 0),
        ).inOrder()
    }

    @Test
    fun `an unsupported operation is modem_unsupported and the method is listed with that reason`() = runTest {
        val invoker = invoker()
        launcher.calls.throwType = "java.lang.UnsupportedOperationException"

        val failed = invoker.call(readUser)

        assertThat(failed).isEqualTo(
            RootBinderResult.Unavailable(
                RootBinderReasons.MODEM_UNSUPPORTED,
                mayHaveRun = true,
                detail = "java.lang.UnsupportedOperationException",
            ),
        )
        assertThat(invoker.unavailable.value)
            .containsExactly("getAllowedNetworkTypesForReason", RootBinderReasons.MODEM_UNSUPPORTED)
    }

    @Test
    fun `an unsupported method is asked once and later calls get the kept answer`() = runTest {
        val invoker = invoker()
        launcher.calls.throwType = "java.lang.UnsupportedOperationException"
        val request = RootBinderRequest.GetToggle(RootToggle.NULL_CIPHER_AND_INTEGRITY)

        val first = invoker.call(request)
        val second = invoker.call(request)
        val third = invoker.call(request)

        assertThat(first).isInstanceOf(RootBinderResult.Unavailable::class.java)
        assertThat((second as RootBinderResult.Unavailable).reason).isEqualTo(RootBinderReasons.MODEM_UNSUPPORTED)
        assertThat((third as RootBinderResult.Unavailable).mayHaveRun).isFalse()
        assertThat(launcher.processes.single().requestsSeen).hasSize(1)
        assertThat(log.messages.count { it.contains("threw") }).isEqualTo(1)
    }

    @Test
    fun `a phone service that is not running is not ready and the method is never listed as broken`() = runTest {
        val invoker = invoker()
        // The phone process restarts: first no service is registered, then the old binder is dead.
        launcher.calls.throwType = RootBinderWire.DETAIL_SERVICE_NOT_READY

        assertThat(invoker.call(readUser)).isEqualTo(
            RootBinderResult.Unavailable(
                RootBinderReasons.SERVICE_NOT_READY,
                mayHaveRun = false,
                detail = RootBinderWire.DETAIL_SERVICE_NOT_READY,
            ),
        )
        launcher.calls.throwType = RootBinderWire.DEAD_OBJECT
        assertThat(invoker.call(readUser)).isEqualTo(
            RootBinderResult.Unavailable(
                RootBinderReasons.SERVICE_NOT_READY,
                mayHaveRun = true,
                detail = RootBinderWire.DEAD_OBJECT,
            ),
        )
        // A mask that is not the saved mask of the SIM: the phone has not loaded it yet.
        launcher.calls.throwType = null
        launcher.calls.saved[11 to NetworkTypeReason.USER] = 1L
        launcher.calls.saved[12 to NetworkTypeReason.USER] = 1L
        val early = invoker.call(readUser)
        assertThat(early).isInstanceOf(RootBinderResult.Unavailable::class.java)
        assertThat((early as RootBinderResult.Unavailable).reason).isEqualTo(RootBinderReasons.SERVICE_NOT_READY)
        assertThat(early.detail).isEqualTo(RootBinderWire.DETAIL_NOT_LOADED)
        launcher.calls.saved.clear()
        // The old code listed the method as api_throws, so the action took the path of a phone
        // without the method.
        assertThat(invoker.unavailable.value).isEmpty()

        launcher.calls.throwType = null
        assertThat(invoker.call(readUser)).isInstanceOf(RootBinderResult.LongValue::class.java)
    }

    @Test
    fun `a throw is api_throws and the method is listed as unavailable until it works`() = runTest {
        val invoker = invoker()
        launcher.calls.throwType = "java.lang.SecurityException"

        val failed = invoker.call(readUser)

        assertThat(failed).isEqualTo(
            RootBinderResult.Unavailable(
                RootBinderReasons.API_THROWS,
                mayHaveRun = true,
                detail = "java.lang.SecurityException",
            ),
        )
        assertThat(invoker.unavailable.value)
            .containsExactly("getAllowedNetworkTypesForReason", RootBinderReasons.API_THROWS)

        launcher.calls.throwType = null
        invoker.call(readUser)

        assertThat(invoker.unavailable.value).isEmpty()
    }

    @Test
    fun `a missing method is listed as api_missing and nothing ran`() = runTest {
        val invoker = invoker()
        launcher.calls.missing = true

        val result = invoker.call(RootBinderRequest.GetToggle(RootToggle.CELLULAR_IDENTIFIER_DISCLOSURE))

        assertThat(result).isEqualTo(RootBinderResult.Unavailable(RootBinderReasons.API_MISSING, mayHaveRun = false))
        assertThat(invoker.unavailable.value).containsEntry(
            "isCellularIdentifierTransparencyEnabled",
            RootBinderReasons.API_MISSING,
        )
    }

    @Test
    fun `a refused root start is helper_unavailable and nothing ran`() = runTest {
        launcher.refuse = true

        val result = invoker().call(readUser)

        assertThat(result)
            .isEqualTo(RootBinderResult.Unavailable(RootBinderReasons.HELPER_UNAVAILABLE, mayHaveRun = false))
    }

    @Test
    fun `a failed start is tried once and again only after a real event, never by time`() = runTest {
        launcher.refuse = true
        var nowMs = 0L
        val invoker = RootBinderInvoker(
            launcher,
            StandardTestDispatcher(testScheduler),
            RootBinderInvoker.CALL_TIMEOUT,
            log,
            clockMs = { nowMs },
        )
        repeat(100) { invoker.call(readUser) }
        assertThat(launcher.starts).isEqualTo(1)

        // A day passes: time alone starts nothing.
        nowMs += 24L * 60 * 60 * 1000
        repeat(10) { invoker.call(readUser) }
        assertThat(launcher.starts).isEqualTo(1)

        // An event that can change the answer: one more try, which fails again and waits again.
        invoker.startPossible()
        repeat(10) { invoker.call(readUser) }
        assertThat(launcher.starts).isEqualTo(2)

        launcher.refuse = false
        invoker.startPossible()
        assertThat(invoker.call(readUser)).isNotInstanceOf(RootBinderResult.Unavailable::class.java)
        assertThat(launcher.starts).isEqualTo(3)
    }

    @Test
    fun `a helper without root is stopped and reports needs_root`() = runTest {
        launcher.root = false
        val invoker = invoker()

        val result = invoker.call(readUser)

        assertThat(result).isEqualTo(RootBinderResult.Unavailable(RootBinderReasons.NEEDS_ROOT, mayHaveRun = false))
        assertThat(launcher.processes.single().destroyed).isTrue()
    }

    @Test
    fun `an answer with a wrong ID is a protocol error and the helper is replaced`() = runTest {
        val invoker = invoker()
        launcher.configure = { it.wrongId = true }

        val result = invoker.call(readUser)
        launcher.configure = {}
        val next = invoker.call(readUser)

        assertThat(result).isEqualTo(RootBinderResult.Unavailable(RootBinderReasons.PROTOCOL_ERROR, mayHaveRun = true))
        assertThat(next).isInstanceOf(RootBinderResult.LongValue::class.java)
        assertThat(launcher.starts).isEqualTo(2)
        assertThat(launcher.processes.first().destroyed).isTrue()
    }

    @Test
    fun `an answer without the value is a protocol error`() = runTest {
        val invoker = invoker()
        val noValue = RootBinderWire.encodeResponse(WireResponse(1L, RootBinderWire.STATUS_OK))
        launcher.configure = { it.rawAnswer = noValue }

        val result = invoker.call(readUser)

        assertThat(result).isEqualTo(RootBinderResult.Unavailable(RootBinderReasons.PROTOCOL_ERROR, mayHaveRun = true))
    }

    @Test
    fun `a silent helper times out, is stopped, and the next call starts a new one`() = runTest {
        // Real threads for the blocking read: the timer on virtual time stops the helper.
        val invoker = RootBinderInvoker(launcher, Dispatchers.IO, RootBinderInvoker.CALL_TIMEOUT, log)
        launcher.configure = { it.silent = true }

        val result = invoker.call(readUser)

        assertThat(result).isEqualTo(RootBinderResult.Unavailable(RootBinderReasons.TIMEOUT, mayHaveRun = true))
        assertThat(launcher.processes.single().destroyed).isTrue()

        launcher.configure = {}
        assertThat(invoker.call(readUser)).isInstanceOf(RootBinderResult.LongValue::class.java)
        assertThat(launcher.starts).isAtLeast(2)
    }

    @Test
    fun `close stops the helper`() = runTest {
        val invoker = invoker()
        invoker.call(readUser)

        invoker.close()

        assertThat(launcher.processes.single().destroyed).isTrue()
    }

    // ---------------------------------------------------------------------------------------------
    // The mask port of the network-type controller

    @Test
    fun `the port reads and writes the user-reason mask of the slot`() = runTest {
        val port = RootBinderAllowedTypesPort(invoker())
        val mask = 0b11011111101111111111L and 0b1000010001001011L.inv()

        assertThat(port.writeUserMask(1, mask)).isEqualTo(MaskWriting.Done)
        assertThat(launcher.calls.masks[12 to NetworkTypeReason.USER]).isEqualTo(mask)
        assertThat(port.readUserMask(1)).isEqualTo(MaskReading.Mask(mask))
    }

    @Test
    fun `the port refuses bad input before any call`() = runTest {
        val port = RootBinderAllowedTypesPort(invoker())

        assertThat(port.writeUserMask(0, 0L)).isInstanceOf(MaskWriting.NotWritten::class.java)
        assertThat(port.writeUserMask(0, 1L shl 30)).isInstanceOf(MaskWriting.NotWritten::class.java)
        assertThat(port.writeUserMask(7, 1L)).isInstanceOf(MaskWriting.NotWritten::class.java)
        assertThat(port.readUserMask(-1)).isInstanceOf(MaskReading.Unavailable::class.java)
        assertThat(launcher.starts).isEqualTo(0)
    }

    @Test
    fun `the port maps a write whose call throws to a write that may have happened`() = runTest {
        launcher.calls.throwType = "android.os.RemoteException"
        val port = RootBinderAllowedTypesPort(invoker())

        assertThat(port.writeUserMask(0, 1L))
            .isEqualTo(MaskWriting.Uncertain(RootBinderReasons.API_THROWS))
        assertThat(port.readUserMask(0)).isEqualTo(MaskReading.Unavailable(RootBinderReasons.API_THROWS))
    }

    @Test
    fun `the port maps an empty slot to a write that did not happen`() = runTest {
        launcher.calls.subscriptions.clear()
        val port = RootBinderAllowedTypesPort(invoker())

        assertThat(port.writeUserMask(0, 1L)).isEqualTo(MaskWriting.NotWritten(RootBinderReasons.NO_SUBSCRIPTION))
    }

    // ---------------------------------------------------------------------------------------------
    // One long-lived helper: it lives with the pipe, and the short read cache

    /** An invoker on virtual time, so the cache age follows the test scheduler. */
    private fun TestScope.timed(cacheMs: Long = 2_000L): RootBinderInvoker =
        RootBinderInvoker(
            launcher,
            StandardTestDispatcher(testScheduler),
            RootBinderInvoker.CALL_TIMEOUT,
            log,
            clockMs = { testScheduler.currentTime },
            readCacheMs = cacheMs,
        )

    @Test
    fun `the helper has no idle exit and one process serves calls hours apart`() = runTest {
        val invoker = timed()
        invoker.call(readUser)
        assertThat(launcher.starts).isEqualTo(1)

        advanceTimeBy(6 * 60 * 60_000L)
        runCurrent()
        assertThat(launcher.processes.single().destroyed).isFalse()

        invoker.call(RootBinderRequest.GetRadioPower(0))
        assertThat(launcher.starts).isEqualTo(1)
    }

    @Test
    fun `closing the pipe ends the helper and the next call starts a new one`() = runTest {
        val invoker = timed()
        invoker.call(readUser)

        invoker.close()
        assertThat(launcher.processes.single().destroyed).isTrue()

        invoker.call(readUser)
        assertThat(launcher.starts).isEqualTo(2)
    }

    @Test
    fun `a repeated read inside the cache time makes one binder call`() = runTest {
        val invoker = timed()
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b101L

        val first = invoker.call(readUser)
        val second = invoker.call(readUser)

        assertThat(second).isEqualTo(first)
        assertThat(launcher.processes.single().requestsSeen).hasSize(1)
    }

    @Test
    fun `a read after the cache time asks the phone again`() = runTest {
        val invoker = timed()
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b101L
        invoker.call(readUser)
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b111L

        advanceTimeBy(2_000)
        runCurrent()

        assertThat(invoker.call(readUser)).isEqualTo(RootBinderResult.LongValue(0b111L))
    }

    @Test
    fun `a write drops the cache so the read back is never stale`() = runTest {
        val invoker = timed()
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b101L
        invoker.call(readUser)

        invoker.call(RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 0b100L))

        assertThat(invoker.call(readUser)).isEqualTo(RootBinderResult.LongValue(0b100L))
    }

    @Test
    fun `the radio power read is never kept`() = runTest {
        val invoker = timed()

        invoker.call(RootBinderRequest.GetRadioPower(0))
        invoker.call(RootBinderRequest.GetRadioPower(0))

        assertThat(launcher.processes.single().requestsSeen).hasSize(2)
    }

    @Test
    fun `the GNSS lock read is never kept, so an override that lands after the first read back is seen`() = runTest {
        val invoker = timed()
        launcher.calls.gpsLocks[11] = 0

        // The override call is done, and the carrier configuration does not hold the value yet.
        assertThat(invoker.call(RootBinderRequest.GetGpsLock(0))).isEqualTo(RootBinderResult.LongValue(0L))

        // The value lands inside the cache time, and the change signal makes the caller read again.
        launcher.calls.gpsLocks[11] = 2
        assertThat(invoker.call(RootBinderRequest.GetGpsLock(0))).isEqualTo(RootBinderResult.LongValue(2L))
    }

    @Test
    fun `a stopped helper drops the cache`() = runTest {
        val invoker = timed()
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b101L
        invoker.call(readUser)

        invoker.close()
        launcher.calls.masks[11 to NetworkTypeReason.USER] = 0b001L

        assertThat(invoker.call(readUser)).isEqualTo(RootBinderResult.LongValue(0b001L))
    }
}
