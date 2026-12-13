package dev.nightjar.mast.ui.health.vm

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.ModemRestart
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.MonitoringProblem
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceHealth
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.control.BridgeControl
import dev.nightjar.mast.core.api.service.control.BridgeState
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.ui.health.state.lsposed.LsposedRowState
import dev.nightjar.mast.ui.health.state.modemdown.ModemDownActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallOutcome
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallPhase
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallUi
import dev.nightjar.mast.ui.health.state.bootgap.BootModuleInstallPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class HealthViewModelTest {
    private val zone = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 11, 20)
    private val dayMs = 24L * 60 * 60 * 1000
    private val todayStart = today.atStartOfDay(zone).toInstant().toEpochMilli()
    private val nowMs = todayStart + 12 * 60 * 60 * 1000
    private val clock = Clock.fixed(Instant.ofEpochMilli(nowMs), zone)
    private val weekStartMs = todayStart - 6 * dayMs
    private val elapsed = nowMs - weekStartMs

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeFeed(private val status: Flow<HealthStatus>, private val cover: Coverage?) : HealthFeed {
        var requested: Pair<LocalDate, LocalDate>? = null

        override fun health(): Flow<HealthStatus> = status

        override fun coverage(from: LocalDate, to: LocalDate): Flow<Coverage> {
            requested = from to to
            return if (cover == null) flow { throw IllegalStateException("no coverage") } else flowOf(cover)
        }
    }

    private fun status(
        monitoring: MonitoringState,
        modem: SourceState = SourceState.LIVE,
        restarts: List<ModemRestart> = emptyList(),
    ) = HealthStatus(
        monitoring = monitoring,
        bridge = SourceState.LIVE,
        modemData = modem,
        restarts = restarts,
        batteryPercentPerDay = 1.2,
        updatedMs = nowMs,
    )

    private fun TestScope.model(feed: HealthFeed?) =
        HealthViewModel(feed, clock).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }

    @Test
    fun `healthy fixture shows healthy and the rows`() = runTest {
        val restartAt = todayStart - dayMs + 22 * 60 * 60 * 1000
        val feed = FakeFeed(
            flowOf(status(MonitoringState.LIVE, restarts = listOf(ModemRestart(restartAt, 60_000, "Office")))),
            null,
        )
        val state = model(feed).uiState.first { it.headline == HealthHeadline.HEALTHY }
        assertThat(state.modemData).isEqualTo(SourceState.LIVE)
        assertThat(state.restartsThisWeek).containsExactly(RestartUi(restartAt, 60_000, "Office"))
        assertThat(state.batteryPercentPerDay).isEqualTo(1.2)
    }

    @Test
    fun `the battery use is read once per opening by the screen itself`() = runTest {
        var reads = 0
        val source = BatteryUseSource {
            reads++
            2.5
        }
        val feed = FakeFeed(flowOf(status(MonitoringState.LIVE).copy(batteryPercentPerDay = null)), null)
        val vm = HealthViewModel(feed, clock, batteryUse = source)
        val job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }

        assertThat(vm.uiState.first { it.batteryPercentPerDay != null }.batteryPercentPerDay).isEqualTo(2.5)
        assertThat(reads).isEqualTo(1)

        // While the screen stays open, a change of the health does not read the battery again.
        runCurrent()
        assertThat(reads).isEqualTo(1)
        job.cancel()
    }

    @Test
    fun `a failed battery read stays not known`() = runTest {
        val source = BatteryUseSource { error("The root shell failed.") }
        val feed = FakeFeed(flowOf(status(MonitoringState.LIVE).copy(batteryPercentPerDay = null)), null)
        val vm = HealthViewModel(feed, clock, batteryUse = source)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        runCurrent()

        assertThat(vm.uiState.value.batteryPercentPerDay).isNull()
    }

    @Test
    fun `degraded fixture shows degraded`() = runTest {
        val feed = FakeFeed(flowOf(status(MonitoringState.DEGRADED, modem = SourceState.DEGRADED)), null)
        val state = model(feed).uiState.first { it.headline == HealthHeadline.DEGRADED }
        assertThat(state.modemData).isEqualTo(SourceState.DEGRADED)
    }

    @Test
    fun `a blind monitoring state reads as degraded, never as a separate word`() = runTest {
        val feed = FakeFeed(flowOf(status(MonitoringState.BLIND, modem = SourceState.OFF)), cover = null)
        val state = model(feed).uiState.first { it.headline == HealthHeadline.DEGRADED }
        assertThat(state.modemData).isEqualTo(SourceState.OFF)
    }

    @Test
    fun `no feed shows not available and never a verdict`() = runTest {
        val state = model(null).uiState.value
        assertThat(state.headline).isEqualTo(HealthHeadline.NOT_AVAILABLE)
        assertThat(state.restartsThisWeek).isNull()
        assertThat(state.modemData).isNull()
    }

    @Test
    fun `health flow error keeps the headline unknown`() = runTest {
        val feed = FakeFeed(flow { throw IllegalStateException("broken") }, cover = null)
        assertThat(model(feed).uiState.value.headline).isEqualTo(HealthHeadline.UNKNOWN)
    }

    private val hour = 3_600_000L

    @Test
    fun `restarts older than a week are not this week`() {
        val restarts = listOf(ModemRestart(nowMs - 8 * dayMs, 1_000), ModemRestart(nowMs - dayMs, 1_000, "  "))
        assertThat(restartsThisWeek(restarts, nowMs)).containsExactly(RestartUi(nowMs - dayMs, 1_000, null))
    }

    @Test
    fun `a restart cause reaches the card and a blank cause does not`() {
        val list = restartsThisWeek(
            listOf(
                ModemRestart(nowMs - dayMs, 0, cause = " mss crashed "),
                ModemRestart(nowMs - 2 * hour, 0, cause = "  "),
            ),
            nowMs,
        )
        assertThat(list.map { it.cause }).containsExactly(null, "mss crashed").inOrder()
    }

    @Test
    fun `each refused request shows once in plain words`() = runTest {
        val vm = HealthViewModel(
            null,
            clock,
            null,
            flowOf(listOf("nas_subscription_bind", "nas_subscription_bind", " ", "efs_sync")),
        ).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }

        assertThat(vm.uiState.value.modemRefusals).containsExactly("nas_subscription_bind", "efs_sync").inOrder()
    }

    @Test
    fun `the refusal codes keep their codes and never reach the screen as text`() {
        assertThat(modemRefusalNames(listOf(" NAS_Subscription_Bind ", "nas_subscription_bind", ""))).containsExactly("nas_subscription_bind")
    }

    @Test
    fun `the logs limit shows only when the profile says the logs are encrypted`() = runTest {
        fun withLimit(encrypted: Boolean) = HealthViewModel(
            null,
            clock,
            null,
            flowOf(emptyList()),
            flowOf(encrypted),
        ).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }

        assertThat(withLimit(true).uiState.value.modemLogsEncrypted).isTrue()
        assertThat(withLimit(false).uiState.value.modemLogsEncrypted).isFalse()
        assertThat(model(null).uiState.value.modemLogsEncrypted).isFalse()
    }

    @Test
    fun `the key limit shows only when the keystore says the database key is in software`() = runTest {
        fun withKey(inSoftware: Boolean) = HealthViewModel(
            null,
            clock,
            null,
            flowOf(emptyList()),
            flowOf(false),
            flowOf(inSoftware),
        ).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }

        assertThat(withKey(true).uiState.value.databaseKeyInSoftware).isTrue()
        assertThat(withKey(false).uiState.value.databaseKeyInSoftware).isFalse()
        assertThat(model(null).uiState.value.databaseKeyInSoftware).isFalse()
    }

    @Test
    fun `the OEM app freezer limit follows its source and is neutral`() = runTest {
        val limit = MutableStateFlow(true)
        val model = HealthViewModel(null, clock, oemFreezerLimit = limit).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }

        // A phone with the freezer and no installed hook.
        assertThat(model.uiState.value.oemFreezerLimit).isTrue()
        assertThat(model.uiState.value.problems).isEmpty()
        // The hook is installed.
        limit.value = false
        assertThat(model.uiState.value.oemFreezerLimit).isFalse()
        // A phone whose profile names no freezer has no source: no line.
        assertThat(model(null).uiState.value.oemFreezerLimit).isFalse()
    }

    @Test
    fun `the freezer pauses are 0 without pauses and follow the count after one`() = runTest {
        val pauses = MutableStateFlow(0L)
        val model = HealthViewModel(null, clock, oemFreezerLimit = flowOf(true), oemFreezerPauses = pauses).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }

        // No pause yet: the limit line has no count line.
        assertThat(model.uiState.value.oemFreezerPauses).isEqualTo(0L)
        pauses.value = 2L
        assertThat(model.uiState.value.oemFreezerPauses).isEqualTo(2L)
        assertThat(model.uiState.value.problems).isEmpty()
        // No source: 0.
        assertThat(model(null).uiState.value.oemFreezerPauses).isEqualTo(0L)
    }

    @Test
    fun `a model with no refusal source shows none`() = runTest {
        assertThat(model(null).uiState.value.modemRefusals).isEmpty()
    }

    private fun TestScope.installModel(install: (suspend () -> BootInstallOutcome)?): HealthViewModel {
        val port = install?.let { run -> BootModuleInstallPort { run() } }
        return HealthViewModel(null, clock, port).also { vm ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        }
    }

    @Test
    fun `without an installer the row cannot install and starts nothing`() = runTest {
        val vm = installModel(null)

        vm.onInstallBootModule()

        assertThat(vm.uiState.value.bootInstall).isEqualTo(BootInstallUi(available = false))
    }

    @Test
    fun `a good install shows installed with the restart note`() = runTest {
        val vm = installModel { BootInstallOutcome.Installed(restartNeeded = true) }

        vm.onInstallBootModule()

        assertThat(vm.uiState.value.bootInstall)
            .isEqualTo(BootInstallUi(available = true, phase = BootInstallPhase.Installed(restartNeeded = true)))
    }

    @Test
    fun `a failed install shows the reason and allows another try`() = runTest {
        var calls = 0
        val vm = installModel {
            calls++
            if (calls == 1) BootInstallOutcome.Failed("No root manager") else BootInstallOutcome.Installed(false)
        }

        vm.onInstallBootModule()
        assertThat(vm.uiState.value.bootInstall.phase).isEqualTo(BootInstallPhase.Failed("No root manager"))
        vm.onInstallBootModule()

        assertThat(calls).isEqualTo(2)
        assertThat(vm.uiState.value.bootInstall.phase).isEqualTo(BootInstallPhase.Installed(restartNeeded = false))
    }

    @Test
    fun `a second tap while the install runs starts no second install`() = runTest {
        val gate = CompletableDeferred<BootInstallOutcome>()
        var calls = 0
        val vm = installModel {
            calls++
            gate.await()
        }

        vm.onInstallBootModule()
        vm.onInstallBootModule()
        assertThat(vm.uiState.value.bootInstall.phase).isEqualTo(BootInstallPhase.Running)
        gate.complete(BootInstallOutcome.Installed(restartNeeded = false))

        assertThat(calls).isEqualTo(1)
        assertThat(vm.uiState.value.bootInstall.phase).isEqualTo(BootInstallPhase.Installed(restartNeeded = false))
    }

    @Test
    fun `an installer that throws shows a failure and never crashes the screen`() = runTest {
        val vm = installModel { error("synthetic installer fault") }

        vm.onInstallBootModule()

        assertThat(vm.uiState.value.bootInstall.phase).isEqualTo(BootInstallPhase.Failed(""))
    }

    @Test
    fun `the screen opens the restart list and the guide and goes back to the screen`() = runTest {
        val vm = model(null)
        assertThat(vm.uiState.value.page).isEqualTo(MonitoringPage.MAIN)
        vm.onOpenRestarts()
        assertThat(vm.uiState.value.page).isEqualTo(MonitoringPage.RESTARTS)
        vm.onClosePage()
        assertThat(vm.uiState.value.page).isEqualTo(MonitoringPage.MAIN)
        vm.onOpenLsposedGuide()
        assertThat(vm.uiState.value.page).isEqualTo(MonitoringPage.LSPOSED_GUIDE)
        vm.onClosePage()
        assertThat(vm.uiState.value.page).isEqualTo(MonitoringPage.MAIN)
    }

    @Test
    fun `problems, since time, access and parts reach the state`() = runTest {
        val problem = MonitoringProblem(MonitoringPart.CORRELATOR, ProblemCause.STOPPED, nowMs - 1_000, ProblemAction.RESTART_MONITORING)
        val health = status(MonitoringState.DEGRADED).copy(
            problems = listOf(problem),
            monitoringSinceMs = nowMs - 5_000,
            sources = listOf(
                SourceHealth("correlator", SourceState.OFF),
                SourceHealth(SOURCE_BOOT_MODULE, SourceState.LIVE),
                SourceHealth(SOURCE_HOOK, SourceState.OFF),
            ),
        )
        val state = model(FakeFeed(flowOf(health), null)).uiState.first { it.problems.isNotEmpty() }

        assertThat(state.problems).containsExactly(
            ProblemUi(MonitoringPart.CORRELATOR, ProblemCause.STOPPED, nowMs - 1_000, ProblemAction.RESTART_MONITORING),
        )
        assertThat(state.monitoringSinceMs).isEqualTo(nowMs - 5_000)
        assertThat(state.access).isEqualTo(AccessUi(RootAccess.GRANTED, BootModuleAccess.INSTALLED, LsposedRowState.NOT_ACTIVE))
        assertThat(state.access.doneCount).isEqualTo(2)
        assertThat(state.parts.first { it.part == MonitoringPart.CORRELATOR }.state).isEqualTo(SourceState.OFF)
        assertThat(state.zone).isEqualTo(zone)
        assertThat(state.nowMs).isEqualTo(nowMs)
    }

    @Test
    fun `a user-stopped bridge reads degraded with no problem row`() = runTest {
        val health = status(MonitoringState.BLIND, modem = SourceState.OFF).copy(bridge = SourceState.OFF)
        val state = model(FakeFeed(flowOf(health), null)).uiState.first { it.headline == HealthHeadline.DEGRADED }

        assertThat(state.problems).isEmpty()
        assertThat(state.access.root).isEqualTo(RootAccess.NOT_KNOWN)
    }

    @Test
    fun `the root source marks root as not granted`() = runTest {
        val vm = HealthViewModel(null, clock, rootMissing = flowOf(true)).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }
        assertThat(vm.uiState.value.access.root).isEqualTo(RootAccess.NOT_GRANTED)
        val failing = HealthViewModel(null, clock, rootMissing = flow { throw IllegalStateException("broken") }).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }
        assertThat(failing.uiState.value.access.root).isEqualTo(RootAccess.NOT_KNOWN)
    }

    @Test
    fun `the hook channel state wins over the hook source and a failed channel reads neutral`() = runTest {
        val health = status(MonitoringState.LIVE).copy(sources = listOf(SourceHealth(SOURCE_HOOK, SourceState.OFF)))
        val loading = HealthViewModel(FakeFeed(flowOf(health), null), clock, hookStates = flowOf(HookState.LOADING)).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }
        assertThat(loading.uiState.first { it.access.lsposed == LsposedRowState.STARTING }.access.lsposed)
            .isEqualTo(LsposedRowState.STARTING)
        val broken = HealthViewModel(FakeFeed(flowOf(health), null), clock, hookStates = flow { throw IllegalStateException("broken") }).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }
        assertThat(broken.uiState.first { it.headline == HealthHeadline.HEALTHY }.access.lsposed).isEqualTo(LsposedRowState.NOT_ACTIVE)
    }

    @Test
    fun `the capability states read live when one needed capability works, partly when one is degraded and not available otherwise`() {
        val serving = CapabilityId("obs.cell.serving")
        fun avail(vararg pairs: Pair<CapabilityId, AvailabilityStatus>) =
            pairs.associate { (id, status) -> id to Availability(status, "test", null, AvailabilityConfidence.PROBED) }
        assertThat(HealthViewModel.stateOf(avail(serving to AvailabilityStatus.AVAILABLE), HealthViewModel.ANDROID_RADIO_CAPABILITIES))
            .isEqualTo(SourceState.LIVE)
        assertThat(HealthViewModel.stateOf(avail(serving to AvailabilityStatus.DEGRADED), HealthViewModel.ANDROID_RADIO_CAPABILITIES))
            .isEqualTo(SourceState.DEGRADED)
        assertThat(HealthViewModel.stateOf(avail(serving to AvailabilityStatus.UNAVAILABLE), HealthViewModel.ANDROID_RADIO_CAPABILITIES))
            .isEqualTo(SourceState.NOT_AVAILABLE)
        assertThat(HealthViewModel.stateOf(emptyMap(), HealthViewModel.SECURITY_EVENT_CAPABILITIES))
            .isEqualTo(SourceState.NOT_AVAILABLE)
        val one = CapabilityId("obs.nas.identity_request")
        assertThat(HealthViewModel.stateOf(avail(one to AvailabilityStatus.AVAILABLE), HealthViewModel.SECURITY_EVENT_CAPABILITIES))
            .isEqualTo(SourceState.LIVE)
    }

    @Test
    fun `the fake base station reports are read once and a failed read stays not known`() = runTest {
        val good = HealthViewModel(null, clock, fakeBaseStationSource = FakeBaseStationSource { FakeBaseStationUse(4, nowMs - 1_000) }).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }
        assertThat(good.uiState.first { it.fakeBaseStations != null }.fakeBaseStations).isEqualTo(FakeBaseStationUse(4, nowMs - 1_000))
        val bad = HealthViewModel(null, clock, fakeBaseStationSource = FakeBaseStationSource { error("db") }).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }
        runCurrent()
        assertThat(bad.uiState.value.fakeBaseStations).isNull()
    }

    @Test
    fun `the storage use is read once, and a failed read stays not known`() = runTest {
        var reads = 0
        val good = HealthViewModel(null, clock, storageUse = StorageUseSource { reads++; 38_000_000L }).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }
        assertThat(good.uiState.first { it.storageBytes != null }.storageBytes).isEqualTo(38_000_000L)
        assertThat(reads).isEqualTo(1)
        val bad = HealthViewModel(null, clock, storageUse = StorageUseSource { error("The folder is gone.") }).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }
        runCurrent()
        assertThat(bad.uiState.value.storageBytes).isNull()
        val negative = HealthViewModel(null, clock, storageUse = StorageUseSource { -1L }).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }
        runCurrent()
        assertThat(negative.uiState.value.storageBytes).isNull()
    }

    private class StubBridge : BridgeControl {
        var restarts = 0
        override val state: StateFlow<BridgeState> = MutableStateFlow(BridgeState.FAILED)
        override suspend fun start() = Unit
        override suspend fun stop() = Unit
        override suspend fun restart() {
            restarts++
        }
    }

    @Test
    fun `a restart tap goes to the process actions and without actions it does nothing`() = runTest {
        val bridge = StubBridge()
        val actions = ModemDownActions(bridge, null, CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler)))
        val vm = HealthViewModel(null, clock, actions = actions).also { model ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.uiState.collect {} }
        }
        assertThat(vm.uiState.value.canRestartMonitoring).isTrue()
        assertThat(vm.uiState.value.canRestartModem).isFalse()

        vm.onRestartMonitoring()
        vm.onRestartModem()

        assertThat(bridge.restarts).isEqualTo(1)
        val bare = model(null)
        assertThat(bare.uiState.value.canRestartMonitoring).isFalse()
        bare.onRestartMonitoring()
        bare.onRestartModem()
    }
}
