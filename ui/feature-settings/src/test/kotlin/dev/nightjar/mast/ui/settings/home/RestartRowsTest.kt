package dev.nightjar.mast.ui.settings.home

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.ui.settings.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RestartRowsTest {

    private class Actions : RestartActions {
        val calls = mutableListOf<RestartAction>()
        var modem: suspend () -> RestartOutcome = { RestartOutcome.DONE }
        var phone: suspend () -> RestartOutcome = { RestartOutcome.DONE }

        override suspend fun restartModem(): RestartOutcome {
            calls += RestartAction.MODEM
            return modem()
        }

        override suspend fun restartPhoneProcess(): RestartOutcome {
            calls += RestartAction.PHONE_SERVICE
            return phone()
        }
    }

    private suspend fun RestartRows.now(): RestartUiState = state.first()

    private fun TestScope.rows(actions: RestartActions?) = RestartRows(actions, backgroundScope)

    @Test
    fun `without restart actions the rows are hidden`() = runTest {
        assertThat(rows(null).now().available).isFalse()
    }

    @Test
    fun `a tap starts the restart at once with no wait for a call`() = runTest {
        val actions = Actions()
        val rows = rows(actions)

        val state = rows.now()
        assertThat(state.modem.block).isNull()
        assertThat(state.phoneService.block).isNull()

        rows.restart(RestartAction.PHONE_SERVICE)
        runCurrent()
        assertThat(actions.calls).containsExactly(RestartAction.PHONE_SERVICE)
    }

    @Test
    fun `a restart runs once, blocks the other row, then shows its result`() = runTest {
        val actions = Actions()
        val done = CompletableDeferred<RestartOutcome>()
        actions.modem = { done.await() }
        val rows = rows(actions)

        rows.restart(RestartAction.MODEM)
        rows.restart(RestartAction.MODEM)
        rows.restart(RestartAction.PHONE_SERVICE)
        runCurrent()
        assertThat(actions.calls).containsExactly(RestartAction.MODEM)
        val running = rows.now()
        assertThat(running.modem.running).isTrue()
        assertThat(running.phoneService.block).isEqualTo(RestartBlock.OTHER_RUNNING)

        done.complete(RestartOutcome.NO_ROOT)
        runCurrent()
        val after = rows.now()
        assertThat(after.modem.running).isFalse()
        assertThat(after.modem.last).isEqualTo(RestartOutcome.NO_ROOT)
        assertThat(after.phoneService.block).isNull()
    }

    @Test
    fun `a failing action shows as failed and frees the rows`() = runTest {
        val actions = Actions()
        actions.phone = { throw IllegalStateException("synthetic shell failure") }
        val rows = rows(actions)

        rows.restart(RestartAction.PHONE_SERVICE)
        runCurrent()

        val state = rows.now()
        assertThat(state.phoneService.last).isEqualTo(RestartOutcome.FAILED)
        assertThat(state.modem.block).isNull()
    }

    @Test
    fun `the second line puts the block reason before the last result`() {
        val blocked = RestartRowState(block = RestartBlock.OTHER_RUNNING, last = RestartOutcome.DONE)
        assertThat(restartSubOf(RestartAction.MODEM, blocked)).isEqualTo(R.string.settings_restart_other_running)

        val done = RestartRowState(last = RestartOutcome.NOT_FOUND)
        assertThat(restartSubOf(RestartAction.PHONE_SERVICE, done)).isEqualTo(R.string.settings_restart_phone_not_found)

        assertThat(restartSubOf(RestartAction.MODEM, RestartRowState())).isEqualTo(R.string.settings_restart_modem_sub)
        assertThat(restartSubOf(RestartAction.MODEM, RestartRowState(running = true)))
            .isEqualTo(R.string.settings_restart_running)
    }
}
