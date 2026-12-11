package dev.nightjar.mast.app.shell

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class ShellModelTest {

    private class FakeIncidents : IncidentReader {
        val list = MutableStateFlow<List<Incident>>(emptyList())
        var fail = false

        override fun incident(id: IncidentId): Flow<Incident?> = list.map { all -> all.firstOrNull { it.id == id } }

        override fun incidents(span: TimeSpan): Flow<List<Incident>> = list

        override fun recent(limit: Int): Flow<List<Incident>> =
            if (fail) flow { throw IOException("store closed") } else list.map { it.take(limit) }
    }

    private class FakeHealth : HealthFeed {
        val state = MutableStateFlow(MonitoringState.STARTING)
        var fail = false

        override fun health(): Flow<HealthStatus> =
            if (fail) {
                flow { throw IOException("registry closed") }
            } else {
                state.map {
                    HealthStatus(monitoring = it, bridge = SourceState.LIVE, modemData = SourceState.LIVE, updatedMs = 1L)
                }
            }

        override fun coverage(from: LocalDate, to: LocalDate): Flow<Coverage> = emptyFlow()
    }

    private val incidents = FakeIncidents()
    private val health = FakeHealth()

    private fun TestScope.model(
        incidentReader: IncidentReader? = incidents,
        firstRunDone: Flow<Boolean> = emptyFlow(),
        healthFeed: HealthFeed? = health,
    ) = ShellModel(
        incidentReader,
        CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
        firstRunDone,
        healthFeed,
    )

    private fun incident(id: Long, reviewed: Boolean, verdict: Verdict = Verdict.WORTH_A_LOOK) = Incident(
        id = IncidentId(id),
        type = IncidentType.FORCED_2G,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = setOf(SimSlot(0)),
        cells = emptyList(),
        startNs = 0L,
        endNs = 0L,
        startEpochMs = 1_000L,
        endEpochMs = 1_000L,
        open = false,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = reviewed,
    )

    @Test
    fun `the badge counts the incidents that are not reviewed`() = runTest {
        incidents.list.value = listOf(
            incident(1, reviewed = false),
            incident(2, reviewed = true),
            incident(3, reviewed = false),
        )

        model().uiState.test {
            assertThat(expectMostRecentItem().unread).isEqualTo(2)

            incidents.list.value = listOf(incident(1, reviewed = true))

            assertThat(awaitItem().unread).isEqualTo(0)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the badge does not count an Info incident that is not reviewed`() = runTest {
        incidents.list.value = listOf(
            incident(1, reviewed = false, verdict = Verdict.INFO),
            incident(2, reviewed = false, verdict = Verdict.LIKELY_ATTACK),
        )

        model().uiState.test {
            assertThat(expectMostRecentItem().unread).isEqualTo(1)

            incidents.list.value = listOf(incident(1, reviewed = false, verdict = Verdict.INFO))

            assertThat(awaitItem().unread).isEqualTo(0)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the count is not known without an incident reader or when the reader fails`() = runTest {
        model(incidentReader = null).uiState.test {
            assertThat(expectMostRecentItem().unread).isNull()
            cancelAndIgnoreRemainingEvents()
        }
        incidents.fail = true
        model().uiState.test {
            assertThat(expectMostRecentItem().unread).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the first run flag is not known until it is read and then follows the store`() = runTest {
        val flag = MutableSharedFlow<Boolean>()
        model(firstRunDone = flag).uiState.test {
            assertThat(expectMostRecentItem().firstRunDone).isNull()

            flag.emit(false)
            assertThat(awaitItem().firstRunDone).isFalse()

            flag.emit(true)
            assertThat(awaitItem().firstRunDone).isTrue()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a first run flag that fails to read stays not known and the badge still works`() = runTest {
        incidents.list.value = listOf(incident(1, reviewed = false))
        val failing = flow<Boolean> { throw IOException("store closed") }
        model(firstRunDone = failing).uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.firstRunDone).isNull()
            assertThat(state.unread).isEqualTo(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the monitoring state follows the health feed`() = runTest {
        model().uiState.test {
            assertThat(expectMostRecentItem().monitoring).isEqualTo(MonitoringState.STARTING)

            health.state.value = MonitoringState.LIVE
            assertThat(awaitItem().monitoring).isEqualTo(MonitoringState.LIVE)

            health.state.value = MonitoringState.DEGRADED
            assertThat(awaitItem().monitoring).isEqualTo(MonitoringState.DEGRADED)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the monitoring state is not known without a health feed or when the feed fails`() = runTest {
        model(healthFeed = null).uiState.test {
            assertThat(expectMostRecentItem().monitoring).isNull()
            cancelAndIgnoreRemainingEvents()
        }
        health.fail = true
        model().uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.monitoring).isNull()
            // A failing health feed leaves the other parts of the shell state working.
            assertThat(state.unread).isEqualTo(0)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
