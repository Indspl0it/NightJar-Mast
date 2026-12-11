package dev.nightjar.mast.enforcement.watchdog

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.control.DriftReport
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.enforcement.journal.ResolutionReport
import dev.nightjar.mast.enforcement.runtime.FakeLog
import dev.nightjar.mast.enforcement.runtime.Rig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * When the bridge returns, the journal is resolved before the state turns connected. A reconcile
 * that waits for the connected state must never start while a crash leftover is still open.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BridgeWatchdogResolveOrderTest {
    private val rig = Rig()
    private val events = Channel<BridgeLinkEvent>(Channel.UNLIMITED)
    private val triggers = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    private var restarts = 0
    private val link = object : BridgeLink {
        override val events: Flow<BridgeLinkEvent> = this@BridgeWatchdogResolveOrderTest.events.receiveAsFlow()
        override val restartTriggers: Flow<Unit> = triggers

        override suspend fun requestRestart() {
            restarts += 1
        }
    }
    private val reasons = mutableListOf<ReconcileReason>()
    private val reconciler = object : ReconcilerApi {
        override fun requestRun(reason: ReconcileReason) {
            reasons += reason
        }

        override fun drift(): Flow<DriftReport> = emptyFlow()
    }

    @Test
    fun `the journal is resolved before the bridge state turns connected`() = runTest {
        val resolving = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var resolved = false
        val watchdog = BridgeWatchdog(
            link,
            {
                resolving.complete(Unit)
                release.await()
                resolved = true
                ResolutionReport(1, 0, 0, 0, emptyList(), readFailed = false, skipped = 0)
            },
            reconciler,
            rig.clock,
            FakeLog(),
        )
        watchdog.start(backgroundScope)
        runCurrent()
        val restartsBefore = restarts
        // Thread two: a reconcile source that waits for the connected state, as the app wires it.
        val reconcileSawResolved = async {
            watchdog.state.first { it is BridgeLinkState.Connected }
            resolved
        }

        events.trySend(BridgeLinkEvent.Connected)
        resolving.await()
        runCurrent()

        // Thread one resolves the journal: enforcement stays frozen and no reconcile is asked.
        assertThat(watchdog.frozen).isTrue()
        assertThat(reconcileSawResolved.isCompleted).isFalse()
        assertThat(reasons).isEmpty()
        // The bridge is up: a restart trigger during the resolution asks for no restart.
        triggers.tryEmit(Unit)
        runCurrent()
        assertThat(restarts).isEqualTo(restartsBefore)

        release.complete(Unit)
        runCurrent()

        assertThat(reconcileSawResolved.await()).isTrue()
        assertThat(watchdog.state.value).isInstanceOf(BridgeLinkState.Connected::class.java)
        assertThat(reasons).containsExactly(ReconcileReason.CAPABILITY_CHANGED)
    }

    @Test
    fun `a loss after the resolution freezes again and asks for a restart`() = runTest {
        val watchdog = BridgeWatchdog(
            link,
            { ResolutionReport(0, 0, 0, 0, emptyList(), readFailed = false, skipped = 0) },
            reconciler,
            rig.clock,
            FakeLog(),
        )
        watchdog.start(backgroundScope)
        events.trySend(BridgeLinkEvent.Connected)
        runCurrent()
        val restartsBefore = restarts

        events.trySend(BridgeLinkEvent.Lost(BridgeWatchdog.SOCKET_CLOSED))
        runCurrent()

        assertThat(watchdog.frozen).isTrue()
        assertThat(restarts).isEqualTo(restartsBefore + 1)
    }
}
