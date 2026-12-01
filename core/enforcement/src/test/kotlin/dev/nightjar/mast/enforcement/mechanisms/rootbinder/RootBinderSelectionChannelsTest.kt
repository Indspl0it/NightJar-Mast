package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionReading
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionWriting
import dev.nightjar.mast.enforcement.runtime.FakeLog
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test

class RootBinderSelectionChannelsTest {
    private val launcher = LoopbackLauncher()
    private val log = FakeLog()
    private val lte = SelectionSpec(SelectionSpec.EUTRAN, bands = setOf(1, 3, 40))
    private val nr = SelectionSpec(SelectionSpec.NGRAN, channels = listOf(632628, 640000))

    private fun TestScope.invoker(recorder: RootBinderRevertRecorder? = null): RootBinderInvoker =
        if (recorder == null) {
            RootBinderInvoker(launcher, StandardTestDispatcher(testScheduler), RootBinderInvoker.CALL_TIMEOUT, log)
        } else {
            RootBinderInvoker(
                launcher,
                StandardTestDispatcher(testScheduler),
                RootBinderInvoker.CALL_TIMEOUT,
                log,
                recorder,
            )
        }

    @Test
    fun `a spec list survives the request and the response frames`() {
        val request = RootBinderRequest.SetSelectionChannels(0, listOf(lte, nr))

        val wire = RootBinderCodec.wireOf(7L, request)
        val decoded = RootBinderWire.decodeRequest(RootBinderWire.encodeRequest(wire))

        assertThat(decoded).isEqualTo(wire)
        assertThat(RootBinderCodec.requestOf(decoded!!)).isEqualTo(request)
    }

    @Test
    fun `a request with a payload on an operation that takes none is rejected`() {
        val wire = RootBinderCodec.wireOf(1L, RootBinderRequest.GetSelectionChannels(0))
            .copy(payload = byteArrayOf(0))

        assertThat(RootBinderCodec.requestOf(wire)).isNull()
    }

    @Test
    fun `a damaged payload is rejected and never throws`() {
        val wire = RootBinderCodec.wireOf(1L, RootBinderRequest.SetSelectionChannels(0, listOf(lte)))
        val cut = wire.copy(payload = wire.payload!!.copyOf(wire.payload!!.size - 1))

        assertThat(RootBinderCodec.requestOf(cut)).isNull()
    }

    @Test
    fun `the read returns the list of the subscription of the slot`() = runTest {
        launcher.calls.selections[11] = listOf(lte, nr)

        val result = invoker().call(RootBinderRequest.GetSelectionChannels(0))

        assertThat(result).isEqualTo(RootBinderResult.Specs(listOf(lte, nr)))
    }

    @Test
    fun `an empty list is a read with no limit`() = runTest {
        val result = invoker().call(RootBinderRequest.GetSelectionChannels(0))

        assertThat(result).isEqualTo(RootBinderResult.Specs(emptyList()))
    }

    @Test
    fun `the set changes only the subscription of the slot`() = runTest {
        val result = invoker().call(RootBinderRequest.SetSelectionChannels(1, listOf(lte)))

        assertThat(result).isEqualTo(RootBinderResult.BoolValue(true))
        assertThat(launcher.calls.selections).containsExactly(12, listOf(lte))
    }

    @Test
    fun `an empty slot changes nothing`() = runTest {
        launcher.calls.subscriptions.remove(1)

        val result = invoker().call(RootBinderRequest.SetSelectionChannels(1, listOf(lte)))

        assertThat(result).isInstanceOf(RootBinderResult.Unavailable::class.java)
        assertThat(launcher.calls.selections).isEmpty()
    }

    @Test
    fun `a change records the request that puts the old list back`() = runTest {
        val recorded = mutableListOf<Pair<String, ByteArray>>()
        val invoker = invoker(RootBinderRevertRecorder { setting, revert, _ -> recorded += setting to revert })
        launcher.calls.selections[11] = listOf(nr)

        invoker.call(RootBinderRequest.SetSelectionChannels(0, listOf(lte)))

        val (_, revert) = recorded.single()
        val back = RootBinderCodec.requestOf(RootBinderWire.decodeRequest(revert)!!)
        assertThat(back).isEqualTo(RootBinderRequest.SetSelectionChannels(0, listOf(nr)))
    }

    @Test
    fun `a change to the list that is already set records nothing`() = runTest {
        val recorded = mutableListOf<Pair<String, ByteArray>>()
        val invoker = invoker(RootBinderRevertRecorder { setting, revert, _ -> recorded += setting to revert })
        launcher.calls.selections[11] = listOf(lte)

        invoker.call(RootBinderRequest.SetSelectionChannels(0, listOf(lte)))

        assertThat(recorded).isEmpty()
    }

    @Test
    fun `a missing method makes the read unavailable`() = runTest {
        launcher.calls.missing = true

        val result = invoker().call(RootBinderRequest.GetSelectionChannels(0))

        assertThat(result).isEqualTo(RootBinderResult.Unavailable(RootBinderReasons.API_MISSING, mayHaveRun = false))
    }

    @Test
    fun `the port reads, writes, and reports a refusal of the phone service`() = runTest {
        val port = RootBinderSelectionChannelsPort(invoker())

        assertThat(port.write(0, listOf(lte))).isEqualTo(SelectionWriting.Done)
        assertThat(port.read(0)).isEqualTo(SelectionReading.Specs(listOf(lte)))

        launcher.calls.acceptSelection = false
        assertThat(port.write(0, listOf(nr))).isInstanceOf(SelectionWriting.NotWritten::class.java)
        assertThat(port.read(0)).isEqualTo(SelectionReading.Specs(listOf(lte)))
    }

    @Test
    fun `the port refuses a slot that does not exist`() = runTest {
        val port = RootBinderSelectionChannelsPort(invoker())

        assertThat(port.read(RootBinderRequest.MAX_SLOT + 1)).isInstanceOf(SelectionReading.Unavailable::class.java)
        assertThat(port.write(-1, emptyList())).isInstanceOf(SelectionWriting.NotWritten::class.java)
    }
}
