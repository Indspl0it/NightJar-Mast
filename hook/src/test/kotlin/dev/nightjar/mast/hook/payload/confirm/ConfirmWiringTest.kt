package dev.nightjar.mast.hook.payload.confirm

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.payload.ipc.FakeSinkBinder
import dev.nightjar.mast.hook.payload.ipc.FakeSinkEndpoint
import dev.nightjar.mast.hook.payload.ipc.HookChannel
import dev.nightjar.mast.hook.payload.ipc.HookIpc
import dev.nightjar.mast.hook.payload.ipc.ImmediateCalls
import dev.nightjar.mast.hook.payload.ipc.ManualScheduler
import dev.nightjar.mast.hook.payload.ipc.RecordingReporter
import dev.nightjar.mast.hook.payload.ipc.hookEvent
import org.junit.Test

/**
 * The hook channel opens the confirm session on register() and ends it on every lost connection,
 * with the same callbacks as the Android wiring. Held operations are then refused.
 */
class ConfirmWiringTest {
    /** A timer that runs nothing unless the test asks. */
    private class IdleTimer : ConfirmTimer {
        val tasks = mutableListOf<() -> Unit>()

        override fun schedule(delayMs: Long, task: () -> Unit): ConfirmCancel {
            tasks += task
            return ConfirmCancel { tasks.remove(task) }
        }
    }

    private val scheduler = ManualScheduler()
    private val binder = FakeSinkBinder()
    private val link = ConfirmLink()
    private val outcomes = mutableListOf<ConfirmOutcome>()
    private val broker = ConfirmBroker(
        transport = link::transport,
        timer = IdleTimer(),
        log = {},
    )
    private val channel = HookChannel(
        processName = "com.android.phone",
        binder = binder,
        isPeerTrusted = { true },
        scheduler = scheduler,
        calls = ImmediateCalls(),
        reporter = RecordingReporter(),
        onDisconnected = {
            link.close()
            broker.onAppLost()
        },
        onConnected = { endpoint -> link.open(ConfirmTransport(endpoint::onConfirmRequest)) },
    )

    private fun request(): ConfirmResult =
        broker.request(KIND, byteArrayOf(7), TimeoutDefault.DROP) { outcomes += it }

    private fun connect(endpoint: FakeSinkEndpoint = FakeSinkEndpoint()): FakeSinkEndpoint {
        channel.attach("esim_confirm")
        scheduler.runPending()
        binder.connect(endpoint)
        scheduler.runPending()
        assertThat(channel.state).isEqualTo(HookChannel.State.CONNECTED)
        return endpoint
    }

    @Test
    fun beforeRegisterEveryRequestIsRefused() {
        channel.attach("esim_confirm")
        scheduler.runPending()

        assertThat(request()).isEqualTo(ConfirmResult.Refused(ConfirmOutcome.REFUSED_UNREACHABLE))
        assertThat(link.isOpen).isFalse()
    }

    @Test
    fun registerOpensTheSessionAndRequestsReachTheApp() {
        val endpoint = connect()

        val result = request()

        assertThat(result).isInstanceOf(ConfirmResult.Held::class.java)
        val sent = endpoint.confirmRequests.single()
        assertThat(sent.first).isEqualTo((result as ConfirmResult.Held).confirmId)
        assertThat(sent.second).isEqualTo(KIND)
        assertThat(channel.connections).isEqualTo(1)
    }

    @Test
    fun binderDeathRefusesEveryHeldOperation() {
        val endpoint = connect()
        request()
        request()

        endpoint.die()
        scheduler.runPending()

        assertThat(outcomes).containsExactly(ConfirmOutcome.REFUSED_UNREACHABLE, ConfirmOutcome.REFUSED_UNREACHABLE)
        assertThat(broker.pendingCount).isEqualTo(0)
        assertThat(request()).isEqualTo(ConfirmResult.Refused(ConfirmOutcome.REFUSED_UNREACHABLE))
    }

    @Test
    fun serviceDisconnectRefusesEveryHeldOperation() {
        connect()
        request()

        binder.disconnect()
        scheduler.runPending()

        assertThat(outcomes).containsExactly(ConfirmOutcome.REFUSED_UNREACHABLE)
        assertThat(link.isOpen).isFalse()
    }

    @Test
    fun aFailedEventCallEndsTheSessionToo() {
        val endpoint = connect()
        request()
        endpoint.successfulEventsBeforeFailure = 0

        channel.send(hookEvent())
        scheduler.runPending()

        assertThat(outcomes).containsExactly(ConfirmOutcome.REFUSED_UNREACHABLE)
        assertThat(link.isOpen).isFalse()
    }

    @Test
    fun aReconnectOpensANewSessionAndOldAnswersAreIgnored() {
        val first = connect()
        val old = request() as ConfirmResult.Held
        first.die()
        scheduler.runPending()

        binder.announce()
        scheduler.runPending()
        val second = FakeSinkEndpoint()
        binder.connect(second)
        scheduler.runPending()
        broker.release(old.confirmId, allow = false)

        assertThat(channel.connections).isEqualTo(2)
        assertThat(outcomes).containsExactly(ConfirmOutcome.REFUSED_UNREACHABLE)
        assertThat(broker.ignoredReleaseCount).isEqualTo(1)
        assertThat(request()).isInstanceOf(ConfirmResult.Held::class.java)
        assertThat(second.confirmRequests).hasSize(1)
    }

    @Test
    fun aRefusedConfirmCallRefusesTheOperation() {
        val endpoint = connect()
        endpoint.confirmResult = false

        assertThat(request()).isEqualTo(ConfirmResult.Refused(ConfirmOutcome.REFUSED_UNREACHABLE))
        assertThat(outcomes).isEmpty()
    }

    private companion object {
        const val KIND = 3
    }
}
