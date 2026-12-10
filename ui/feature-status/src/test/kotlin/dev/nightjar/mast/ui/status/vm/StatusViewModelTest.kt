package dev.nightjar.mast.ui.status.vm

import app.cash.turbine.test
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class StatusViewModelTest {
    private val fx = StatusFixtures

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun vm(
        feed: VerdictFeed?,
        ticks: Flow<Long>? = null,
        radio: TestRadioFeed? = null,
        modemLogs: StatusModemLogsSource? = null,
    ) = StatusViewModel(
        modemLogs = modemLogs,
        verdicts = feed,
        timeline = TestTimelineReader(fx.day(), fx.marks()),
        healthFeed = TestHealthFeed(fx.health()),
        radio = radio ?: TestRadioFeed(
            mapOf(fx.SIM_1 to fx.live(fx.SIM_1), fx.SIM_2 to fx.live(fx.SIM_2)),
            fx.samples(fx.SIM_1) + fx.samples(fx.SIM_2),
        ),
        slotProviders = emptyList(),
        contributions = emptyList(),
        clock = { fx.NOW_MS },
        zone = { fx.ZONE },
        ticks = ticks ?: kotlinx.coroutines.flow.flowOf(fx.NOW_MS),
    )

    @Test
    fun attackFixtureLeadsWithTheFlaggedChecks() {
        val state = assertIs<StatusUiState.Attack>(fx.state(fx.attack()))
        val body = state.body
        assertEquals(StatusRules.CHECK_ORDER, body.checks.map { it.kind })
        val encryption = body.checks.first { it.kind == CheckKind.ENCRYPTION }
        assertEquals(CheckLineState.FLAGGED, encryption.state)
        assertNotNull(encryption.incidentId)
        val sentence = assertIs<HeroSentence.Flagged>(body.sentence)
        assertEquals(1, sentence.sim)
        assertTrue(sentence.protected)
        assertEquals(listOf(1, 2), body.sims.map { it.number })
        assertEquals(7, body.week.rows.size)
    }

    @Test
    fun allClearFixtureIsCalm() {
        val state = assertIs<StatusUiState.Clear>(fx.state(fx.allClear()))
        assertTrue(state.body.checks.all { it.state == CheckLineState.CLEAR })
        val sentence = assertIs<HeroSentence.Quiet>(state.body.sentence)
        assertEquals(2, sentence.simCount)
        assertEquals(true, sentence.allEncrypted)
    }

    @Test
    fun worthALookIsTheWatchState() {
        val state = assertIs<StatusUiState.Watch>(fx.state(fx.watch()))
        assertEquals(CheckLineState.FLAGGED, state.body.checks.single { it.kind == CheckKind.IDENTITY_REQUESTS }.state)
    }

    @Test
    fun unknownCapabilityIsNeverClear() {
        val state = assertIs<StatusUiState.Clear>(fx.state(fx.partlyBlind()))
        assertEquals(CheckLineState.UNKNOWN, state.body.checks.first { it.kind == CheckKind.ENCRYPTION }.state)
    }

    @Test
    fun missingCheckKindIsUnknown() {
        val clear = fx.allClear()
        val summary = clear.copy(checks = clear.checks.filter { it.kind != CheckKind.NETWORK_TYPE })
        val state = assertIs<StatusUiState.Clear>(fx.state(summary))
        assertEquals(CheckLineState.UNKNOWN, state.body.checks.single { it.kind == CheckKind.NETWORK_TYPE }.state)
    }

    @Test
    fun aFamilyWithAllDetectorsOffReadsOffNotClear() {
        val state = assertIs<StatusUiState.Clear>(fx.state(fx.allClear(), off = setOf(CheckKind.LOCATION_REQUESTS)))
        assertEquals(CheckLineState.OFF, state.body.checks.single { it.kind == CheckKind.LOCATION_REQUESTS }.state)
        assertEquals(CheckLineState.CLEAR, state.body.checks.single { it.kind == CheckKind.ENCRYPTION }.state)
    }

    @Test
    fun aFlaggedFamilyStaysFlaggedEvenWhenListedOff() {
        val state = assertIs<StatusUiState.Attack>(fx.state(fx.attack(), off = setOf(CheckKind.ENCRYPTION)))
        assertEquals(CheckLineState.FLAGGED, state.body.checks.single { it.kind == CheckKind.ENCRYPTION }.state)
    }

    @Test
    fun aStockPhoneReadsAndroidOnlyAndCalm() {
        val state = assertIs<StatusUiState.Clear>(
            fx.state(fx.allClear(), health = fx.healthWith(modem = SourceState.NOT_AVAILABLE, bridge = SourceState.NOT_AVAILABLE)),
        )
        assertIs<HeroSentence.AndroidOnly>(state.body.sentence)
    }

    @Test
    fun startingIsNeitherClearNorAFault() {
        val state = assertIs<StatusUiState.Clear>(
            fx.state(fx.starting(), health = fx.healthWith(monitoring = MonitoringState.STARTING)),
        )
        assertEquals(HeroSentence.Starting, state.body.sentence)
        assertTrue(state.body.sims.all { it.stale })
    }

    @Test
    fun noRootIsAPartialCauseWithAGrantAction() {
        val state = fx.state(
            fx.allClear().copy(monitoring = MonitoringState.BLIND),
            health = fx.healthWith(
                monitoring = MonitoringState.BLIND,
                problems = listOf(fx.problem(ProblemCause.NOT_GRANTED, ProblemAction.GRANT_ROOT, MonitoringPart.ROOT)),
            ),
        )
        val body = (state as WithBody).body
        val sentence = assertIs<HeroSentence.Partial>(body.sentence)
        assertEquals(BlindCauseKind.ROOT_NOT_GRANTED, sentence.cause?.kind)
        assertEquals(ProblemAction.GRANT_ROOT, sentence.cause?.action)
    }

    @Test
    fun thePartialCauseNamesTheFirstFailingPartAndEveryFailingPart() {
        val state = fx.state(
            fx.partlyBlind(),
            health = fx.healthWith(
                monitoring = MonitoringState.DEGRADED,
                problems = listOf(
                    fx.problem(ProblemCause.PARTLY_FAILING, ProblemAction.RESTART_MONITORING, MonitoringPart.CHECKS),
                    fx.problem(ProblemCause.NO_DATA, ProblemAction.RESTART_MONITORING, MonitoringPart.MODEM_LOGS),
                ),
            ),
        )
        val cause = assertIs<HeroSentence.Partial>((state as WithBody).body.sentence).cause
        // The hero title is the first part in the order of the Monitoring screen.
        assertEquals(MonitoringPart.MODEM_LOGS, cause?.part)
        assertEquals(BlindCauseKind.NO_DATA, cause?.kind)
        // The meter marks both failing parts.
        assertEquals(setOf(MonitoringPart.CHECKS, MonitoringPart.MODEM_LOGS), cause?.failing)
    }

    @Test
    fun noSimReadsNoSimNotClear() {
        val state = fx.state(fx.noSim(), radio = emptyMap(), guard = null)
        val body = (state as WithBody).body
        assertEquals(HeroSentence.NoSim, body.sentence)
        assertTrue(body.sims.isEmpty())
    }

    @Test
    fun oneSimShowsOneRow() {
        val body = (fx.state(fx.oneSim(), radio = fx.radio(fx.SIM_1)) as WithBody).body
        assertEquals(listOf(1), body.sims.map { it.number })
    }

    @Test
    fun theSimRowCarriesSignalBarsAndNoInventedTrust() {
        val body = (fx.state(fx.allClear()) as WithBody).body
        val sim = body.sims.first()
        assertTrue(sim.bars.isNotEmpty())
        assertNull(sim.state, "no state source: the row never invents one")
    }

    @Test
    fun guardRowIsNullWithoutAJournal() {
        val body = (fx.state(fx.allClear(), guard = null) as WithBody).body
        assertNull(body.guard)
    }

    @Test
    fun networkTypesMapToTheChartRamp() {
        assertEquals(ChartNetworkType.FiveG, StatusRules.chartType(nightjar.contract.v1.NetType.NET_TYPE_NR_NSA))
        assertEquals(ChartNetworkType.TwoG, StatusRules.chartType(nightjar.contract.v1.NetType.NET_TYPE_GSM))
        assertEquals(null, StatusRules.chartType(nightjar.contract.v1.NetType.NET_TYPE_IWLAN))
    }

    @Test
    fun weekHasSevenDaysOldestFirstEndingToday() {
        val week = fx.week()
        assertEquals(7, week.rows.size)
        assertEquals(fx.TODAY, week.rows.last().date)
        assertEquals(fx.TODAY.minusDays(6), week.rows.first().date)
    }

    @Test
    fun weekCountsSuspiciousAndThreatIncidentsAndLeavesOutInfo() {
        val day = fx.day()
        val info = day.events.first().copy(verdict = dev.nightjar.mast.core.api.model.detection.Verdict.INFO)
        val week = StatusRules.week(listOf(fx.TODAY to day.copy(events = listOf(info) + day.events)), fx.NOW_MS, fx.TODAY)
        assertEquals(2, week.facts.incidents)
        assertEquals(2, week.rows.single().marks.size)
    }

    @Test
    fun noVerdictSourceIsUnavailableNotClear() = runTest {
        vm(null).uiState.test {
            var item = awaitItem()
            while (item is StatusUiState.Loading) item = awaitItem()
            assertIs<StatusUiState.Unavailable>(item)
        }
    }

    @Test
    fun viewModelFollowsTheVerdictFeed() = runTest {
        val feed = TestVerdictFeed(fx.attack())
        vm(feed).uiState.test {
            var item = awaitItem()
            while (item !is StatusUiState.Attack) item = awaitItem()
            assertTrue(item.body.sims.first().bars.isNotEmpty())
            feed.state.value = fx.allClear()
            while (item !is StatusUiState.Clear) item = awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theModemLogStateReachesTheBodyAndAFailedSourceReadsAsNotEncrypted() = runTest {
        vm(TestVerdictFeed(fx.allClear()), modemLogs = StatusModemLogsSource { kotlinx.coroutines.flow.flowOf(true) }).uiState.test {
            var item = awaitItem()
            while (item !is StatusUiState.Clear || !item.body.modemLogsEncrypted) item = awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
        val failing = StatusModemLogsSource { flow { throw IllegalStateException("profile") } }
        vm(TestVerdictFeed(fx.allClear()), modemLogs = failing).uiState.test {
            var item = awaitItem()
            while (item !is StatusUiState.Clear) item = awaitItem()
            assertEquals(false, item.body.modemLogsEncrypted)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aNewClockTimeDoesNotAskForTheSignalHistoryAgain() = runTest {
        val ticks = MutableStateFlow(fx.NOW_MS)
        val radio = TestRadioFeed(mapOf(fx.SIM_1 to fx.live(fx.SIM_1)), fx.samples(fx.SIM_1))
        val model = vm(TestVerdictFeed(fx.allClear()), ticks = ticks, radio = radio)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        val reads = radio.historyReads
        assertTrue(reads > 0, "the screen reads the history once for its SIMs")

        ticks.value = fx.NOW_MS + 60_000L
        ticks.value = fx.NOW_MS + 120_000L

        assertEquals(reads, radio.historyReads)
    }

    @Test
    fun theClockHasNoTimerAndFollowsOnlyItsChanges() = runTest {
        val changes = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        var now = 1_000L
        val seen = mutableListOf<Long>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            StatusViewModel.clockTicks({ now }, changes).collect { seen += it }
        }
        assertEquals(listOf(1_000L), seen)

        testScheduler.advanceTimeBy(24L * 60 * 60 * 1000)
        testScheduler.runCurrent()
        assertEquals(listOf(1_000L), seen)

        now = 5_000L
        changes.emit(Unit)
        assertEquals(listOf(1_000L, 5_000L), seen)
    }

    @Test
    fun brokenVerdictSourceIsUnavailable() = runTest {
        val broken = object : VerdictFeed {
            override fun status(): Flow<StatusSummary> = flow { throw IllegalStateException("down") }
        }
        vm(broken).uiState.test {
            var item = awaitItem()
            while (item is StatusUiState.Loading) item = awaitItem()
            assertIs<StatusUiState.Unavailable>(item)
        }
    }
}
