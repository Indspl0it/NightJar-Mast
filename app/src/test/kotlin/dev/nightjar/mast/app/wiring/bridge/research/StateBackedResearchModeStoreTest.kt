package dev.nightjar.mast.app.wiring.bridge.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.store.prefs.ResearchModeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ResearchModePayload
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Robolectric: DataStore needs the real SDK level to replace its file on Windows.
@RunWith(RobolectricTestRunner::class)
class StateBackedResearchModeStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()

    /** A scope on a real thread, as the store has in the app. It ends with the test (see [closeScopes]). */
    private fun scope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    /**
     * Ends every scope before the temporary folder goes. A data store that still runs would write into
     * a deleted folder on its own thread, and its failure would show in a later test.
     */
    @After
    fun closeScopes() {
        scopes.forEach { it.cancel() }
        scopes.clear()
    }

    private fun store(scope: CoroutineScope): StateBackedResearchModeStore {
        val state = ResearchModeState.create(scope, { 1_700_000_000_000L }, folder.root)
        return StateBackedResearchModeStore(state)
    }

    private suspend fun StateBackedResearchModeStore.awaitEnabled(value: Boolean) =
        withTimeout(5_000) { enabled.first { it == value } }

    /** Keeps every push that the app sends to the bridge. */
    private class Requests : BridgeRequests {
        val pushes = mutableListOf<Boolean>()

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> {
            synchronized(pushes) { pushes += ResearchModePayload.ADAPTER.decode(payload).on }
            return BridgeReply.Answered(CommandResult(id = 1L, status = CommandResult.Status.STATUS_OK))
        }

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        fun all(): List<Boolean> = synchronized(pushes) { pushes.toList() }
    }

    /** Connects the bridge at once and returns what the app pushed in its first session. */
    private suspend fun firstSessionPushes(scope: CoroutineScope, store: StateBackedResearchModeStore): List<Boolean> {
        val requests = Requests()
        val health = MutableStateFlow(BridgeHealth(BridgeState.UP, sessionId = 1L))
        val pusher = ResearchModePusher(health, store.enabled, requests, ResumeSignal()) { 5_000_000_000L }
        val job = scope.launch { pusher.run() }
        withTimeout(5_000) {
            while (requests.all().isEmpty()) kotlinx.coroutines.yield()
        }
        // Give a late "on" the time to arrive: the store reads its file on a real thread.
        kotlinx.coroutines.delay(300)
        job.cancelAndJoin()
        return requests.all()
    }

    @Test
    fun `on after enable, off after disable`() = runBlocking {
        val scope = scope()
        val store = store(scope)
        store.awaitEnabled(false)
        store.setEnabled(true)
        store.awaitEnabled(true)
        store.setEnabled(false)
        store.awaitEnabled(false)
        scope.coroutineContext[Job]!!.cancelAndJoin()
    }

    @Test
    fun `a fresh install pushes off in its first session`() = runBlocking {
        val scope = scope()
        val pushes = firstSessionPushes(scope, store(scope))
        assertThat(pushes).containsExactly(false)
        scope.coroutineContext[Job]!!.cancelAndJoin()
    }

    @Test
    fun `an on that an earlier run left in the file is never pushed`() = runBlocking {
        val first = scope()
        val earlier = store(first)
        earlier.awaitEnabled(false)
        earlier.setEnabled(true)
        earlier.awaitEnabled(true)
        first.coroutineContext[Job]!!.cancelAndJoin()

        val second = scope()
        val pushes = firstSessionPushes(second, store(second))
        assertThat(pushes).doesNotContain(true)
        second.coroutineContext[Job]!!.cancelAndJoin()
    }
}
