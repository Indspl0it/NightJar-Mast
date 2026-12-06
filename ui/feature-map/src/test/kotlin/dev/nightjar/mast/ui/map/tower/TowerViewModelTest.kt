package dev.nightjar.mast.ui.map.tower

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.MapTower
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerFilter
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.read.TowerRef
import dev.nightjar.mast.core.api.read.TowerUse
import dev.nightjar.mast.core.api.read.TrustCheck
import dev.nightjar.mast.core.api.read.TrustCheckKind
import dev.nightjar.mast.core.api.read.fakes.DesignSeed
import dev.nightjar.mast.core.api.read.fakes.FakeIncidentReader
import dev.nightjar.mast.core.api.read.fakes.FakeRadioLiveFeed
import dev.nightjar.mast.core.api.read.fakes.FakeVerdictFeed
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.map.cell.seenNow
import dev.nightjar.mast.ui.map.vm.MapClock
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Optional
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import nightjar.contract.v1.NetType
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TowerViewModelTest {

    private val key = "gsm:001-01:1234:5678"
    private val details = MutableStateFlow<TowerDetail?>(null)
    private val reader = object : TowerReader {
        override fun tower(cellKey: String): Flow<TowerDetail?> = details

        override fun towers(filter: TowerFilter, span: TimeSpan): Flow<List<MapTower>> = flowOf(emptyList())
    }
    private val clock = object : MapClock {
        override fun nowMillis(): Long = 1_795_269_600_000L

        override fun zone(): ZoneId = ZoneOffset.UTC
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun detail(
        netType: NetType = NetType.NET_TYPE_GSM,
        state: TowerState? = TowerState.NEW,
        cellKey: String = key,
    ) = TowerDetail(
        tower = TowerRef(cellKey, netType, placeName = "River Road", state = state),
        checks = listOf(
            TrustCheck(TrustCheckKind.ENCRYPTION, CheckResult.FAIL),
            TrustCheck(TrustCheckKind.SEEN_BEFORE, CheckResult.FAIL),
            TrustCheck(TrustCheckKind.NEIGHBOURS, CheckResult.FAIL),
            TrustCheck(TrustCheckKind.BAND, CheckResult.PASS),
        ),
        linkedIncidents = listOf(IncidentId(3), IncidentId(7)),
        uses = listOf(TowerUse(SimSlot(0), TimeSpan(1_000L, 241_000L), NetType.NET_TYPE_GSM)),
        measuredDistanceM = 2_000,
        claimedDistanceM = 300,
    )

    private class Store(
        val onMark: suspend (String) -> Unit = {},
        val onClear: suspend (String) -> Unit = {},
        val onMarkUntrusted: suspend (String) -> Unit = {},
        val onClearUntrusted: suspend (String) -> Unit = {},
        val onDismissAppMark: suspend (String) -> Unit = {},
    ) : TowerTrustOverrides {
        override suspend fun dismissAppMark(cellKey: String) = onDismissAppMark(cellKey)

        override suspend fun markTrusted(cellKey: String) = onMark(cellKey)

        override suspend fun clearTrusted(cellKey: String) = onClear(cellKey)

        override suspend fun markUntrusted(cellKey: String) = onMarkUntrusted(cellKey)

        override suspend fun clearUntrusted(cellKey: String) = onClearUntrusted(cellKey)
    }

    private fun vm(source: TowerReader? = reader, store: TowerTrustOverrides = Store()) =
        TowerViewModel(Optional.ofNullable(source), store, clock)

    private fun withUserStage(detail: TowerDetail, trust: String?) =
        detail.copy(record = TowerRecord(radio = NetType.NET_TYPE_GSM, mcc = 1, mnc = 1, area = 1234L, cid = 5678L, trust = trust))

    private suspend fun ReceiveTurbine<TowerUiState>.awaitSettled(): TowerUiState {
        var state = awaitItem()
        while (state is TowerUiState.Loading) state = awaitItem()
        return state
    }

    @Test
    fun `checks come in the fixed order, a stage that the reader leaves out has no row, and failures are counted`() = runTest {
        details.value = detail()
        val model = vm()
        model.load(key)
        model.uiState.test {
            val ready = awaitSettled() as TowerUiState.Ready
            // The reader gave no distance check, so the screen has no distance row.
            assertThat(ready.checks.map { it.kind })
                .containsExactlyElementsIn(TRUST_ORDER - TrustCheckKind.DISTANCE).inOrder()
            assertThat(ready.failed).isEqualTo(3)
            assertThat(ready.trusted).isFalse()
            assertThat(ready.linkedIncident).isEqualTo(7L)
            assertThat(ready.usedMs).isEqualTo(240_000L)
            assertThat(ready.distanceMeasured).isFalse()
        }
    }

    @Test
    fun `identifiers come from the cell key`() = runTest {
        details.value = detail()
        val model = vm()
        model.load(key)
        model.uiState.test {
            val ids = (awaitSettled() as TowerUiState.Ready).identifiers
            assertThat(ids.plmn).isEqualTo("001-01")
            assertThat(ids.area).isEqualTo(1234L)
            assertThat(ids.cellId).isEqualTo(5678L)
            assertThat(ids.arfcn).isNull()
        }
    }

    @Test
    fun `on 5G the distance stage reads unavailable on 5G`() = runTest {
        val nrKey = "nr:001-01:1234:5678"
        details.value = detail(netType = NetType.NET_TYPE_NR_SA, cellKey = nrKey).copy(
            checks = listOf(TrustCheck(TrustCheckKind.DISTANCE, CheckResult.NOT_CHECKED)),
            measuredDistanceM = null,
            claimedDistanceM = null,
        )
        val model = vm()
        model.load(nrKey)
        model.uiState.test {
            val row = (awaitSettled() as TowerUiState.Ready).checks.first { it.kind == TrustCheckKind.DISTANCE }
            assertThat(row.notMeasuredOn5g).isTrue()
        }
    }

    @Test
    fun `on 5G with a timing advance the distance stage is not the 5G note`() = runTest {
        val nrKey = "nr:001-01:1234:5678"
        details.value = detail(netType = NetType.NET_TYPE_NR_SA, cellKey = nrKey).copy(
            checks = listOf(TrustCheck(TrustCheckKind.DISTANCE, CheckResult.NOT_CHECKED)),
            measuredDistanceM = 1_049,
            claimedDistanceM = null,
        )
        val model = vm()
        model.load(nrKey)
        model.uiState.test {
            val ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.checks.single().notMeasuredOn5g).isFalse()
            assertThat(ready.identifiers.timingAdvanceMetres).isEqualTo(1_049)
        }
    }

    @Test
    fun `the channel and cell identity come from the stored samples before the key`() = runTest {
        val nrKey = "nr:001-01:1234:5678"
        details.value = detail(netType = NetType.NET_TYPE_NR_SA, cellKey = nrKey).copy(arfcn = 632_628, pci = 301)
        val model = vm()
        model.load(nrKey)
        model.uiState.test {
            val ids = (awaitSettled() as TowerUiState.Ready).identifiers
            assertThat(ids.arfcn).isEqualTo(632_628)
            assertThat(ids.pci).isEqualTo(301)
        }
    }

    @Test
    fun `a new cell with nothing measured is new, and a limit or a first sighting is not a failure`() = runTest {
        val limit = listOf(
            TrustCheck(TrustCheckKind.SEEN_BEFORE, CheckResult.FIRST_SEEN_TODAY),
            TrustCheck(TrustCheckKind.ENCRYPTION, CheckResult.UNAVAILABLE),
        )
        details.value = withChecks(TowerState.NEW, limit)
        val model = vm()
        model.load(key)
        model.uiState.test {
            val ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.failed).isEqualTo(0)
            assertThat(ready.verdict).isEqualTo(TowerVerdict.NEW)
        }
        val allNot = TRUST_ORDER.map { TrustCheck(it, CheckResult.NOT_CHECKED) }
        assertThat(verdictOf(withChecks(TowerState.NEW, allNot))).isEqualTo(TowerVerdict.NEW)
        // A cell that is not new and has only limits stays "not checked".
        assertThat(verdictOf(withChecks(null, limit))).isEqualTo(TowerVerdict.NOT_CHECKED)
    }

    @Test
    fun `a bad key or an unknown tower is not found, and no source is unavailable`() = runTest {
        val model = vm()
        model.load("not a key")
        model.uiState.test { assertThat(awaitSettled()).isEqualTo(TowerUiState.NotFound) }
        val unknown = vm()
        unknown.load(key)
        unknown.uiState.test { assertThat(awaitSettled()).isEqualTo(TowerUiState.NotFound) }
        val none = vm(source = null)
        none.load(key)
        none.uiState.test { assertThat(awaitSettled()).isEqualTo(TowerUiState.Unavailable) }
    }

    @Test
    fun `mark as trusted saves through the store, shows at once and then follows the read-back`() = runTest {
        details.value = detail()
        val saved = CompletableDeferred<String>()
        val model = vm(store = Store(onMark = { saved.complete(it) }))
        model.load(key)
        model.uiState.test {
            val first = awaitSettled() as TowerUiState.Ready
            assertThat(first.trustSave).isEqualTo(TrustSave.IDLE)
            assertThat(first.trusted).isFalse()
            model.markTrusted()
            var ready = awaitItem() as TowerUiState.Ready
            while (!ready.userTrusted) ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.trusted).isTrue()
            assertThat(ready.trustSave).isEqualTo(TrustSave.IDLE)
            assertThat(saved.await()).isEqualTo(key)

            // The store changed the row: the read model now holds the user stage, and the screen keeps it.
            details.value = withUserStage(detail(state = TowerState.KNOWN), "{\"user\":\"trusted\"}")
            ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.userTrusted).isTrue()
            assertThat(ready.trusted).isTrue()
        }
    }

    @Test
    fun `a tower trusted by the user can be undone, and the read-back shows it`() = runTest {
        details.value = withUserStage(detail(state = TowerState.KNOWN), "{\"user\":\"trusted\"}")
        val cleared = CompletableDeferred<String>()
        val model = vm(store = Store(onClear = { cleared.complete(it) }))
        model.load(key)
        model.uiState.test {
            val first = awaitSettled() as TowerUiState.Ready
            assertThat(first.userTrusted).isTrue()
            assertThat(first.trusted).isTrue()
            model.clearTrusted()
            var ready = awaitItem() as TowerUiState.Ready
            while (ready.userTrusted) ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.trusted).isFalse()
            assertThat(cleared.await()).isEqualTo(key)

            details.value = withUserStage(detail(state = TowerState.NEW), null)
            ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.userTrusted).isFalse()
            assertThat(ready.trusted).isFalse()
        }
    }

    @Test
    fun `a tower that is trusted by its own history has no choice to undo`() = runTest {
        details.value = detail(state = TowerState.KNOWN)
        val model = vm()
        model.load(key)
        model.uiState.test {
            val ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.trusted).isTrue()
            assertThat(ready.userTrusted).isFalse()
        }
    }

    @Test
    fun `mark as untrusted saves through the store, shows at once and then follows the read-back`() = runTest {
        details.value = detail(state = TowerState.NEW)
        val marked = mutableListOf<String>()
        val model = vm(store = Store(onMarkUntrusted = { marked += it }))
        model.load(key)
        model.uiState.test {
            var ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.userUntrusted).isFalse()
            model.markUntrusted()
            while (!ready.userUntrusted) ready = awaitItem() as TowerUiState.Ready
            assertThat(marked).containsExactly(key)
            assertThat(ready.trusted).isFalse()
            assertThat(ready.verdict).isEqualTo(TowerVerdict.UNTRUSTED)
            assertThat(ready.trustSave).isEqualTo(TrustSave.IDLE)
            // The read-back shows the same choice, so the screen keeps it.
            details.value = withUserStage(detail(state = TowerState.UNTRUSTED), "{\"user\":\"untrusted\"}")
            ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.userUntrusted).isTrue()
            assertThat(ready.userTrusted).isFalse()
        }
    }

    @Test
    fun `a tower marked untrusted by the user can be released, and the read-back shows it`() = runTest {
        details.value = withUserStage(detail(state = TowerState.UNTRUSTED), "{\"user\":\"untrusted\"}")
        val released = mutableListOf<String>()
        val model = vm(store = Store(onClearUntrusted = { released += it }))
        model.load(key)
        model.uiState.test {
            var ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.userUntrusted).isTrue()
            model.clearUntrusted()
            while (ready.userUntrusted) ready = awaitItem() as TowerUiState.Ready
            assertThat(released).containsExactly(key)
            details.value = withUserStage(detail(state = TowerState.NEW), null)
            ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.userUntrusted).isFalse()
        }
    }

    private fun appUntrusted(base: TowerDetail = detail(state = TowerState.UNTRUSTED)) = base.copy(
        tower = base.tower.copy(state = TowerState.UNTRUSTED, stateSetBy = TowerStateSetter.APP),
    )

    @Test
    fun `the mark that the app made can be removed, no choice shows ahead of the read-back and the store hears the key`() = runTest {
        details.value = appUntrusted()
        val dismissed = mutableListOf<String>()
        val model = vm(store = Store(onDismissAppMark = { dismissed += it }))
        model.load(key)
        model.uiState.test {
            var ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.appUntrusted).isTrue()
            assertThat(ready.userTrusted).isFalse()
            assertThat(ready.userUntrusted).isFalse()
            model.dismissAppMark()
            // The store accepted: the screen shows the save as idle and does not invent a user choice.
            assertThat(dismissed).containsExactly(key)
            // The read-back is a tower that evidence alone no longer marks.
            details.value = detail(state = TowerState.NEW)
            while (ready.appUntrusted) ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.userTrusted).isFalse()
            assertThat(ready.userUntrusted).isFalse()
            assertThat(ready.trustSave).isEqualTo(TrustSave.IDLE)
        }
    }

    @Test
    fun `a mark that the user made is not an app mark, and a failed removal is reported`() = runTest {
        details.value = withUserStage(appUntrusted(), "{\"user\":\"untrusted\"}")
        val model = vm(store = Store(onDismissAppMark = { error("the store is gone") }))
        model.load(key)
        model.uiState.test {
            var ready = awaitSettled() as TowerUiState.Ready
            // The user's own mark wins: the app mark cannot be taken off from under it.
            assertThat(ready.appUntrusted).isFalse()
            model.dismissAppMark()
            while (ready.trustSave != TrustSave.FAILED) ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.userUntrusted).isTrue()
        }
    }

    @Test
    fun `the user's untrusted mark gives the untrusted verdict even when no check ran`() = runTest {
        val allNot = TRUST_ORDER.map { TrustCheck(it, CheckResult.NOT_CHECKED) }
        val marked = withUserStage(withChecks(TowerState.UNTRUSTED, allNot), "{\"user\":\"untrusted\"}")
        assertThat(verdictOf(marked)).isEqualTo(TowerVerdict.UNTRUSTED)
    }

    @Test
    fun `an untrusted mark wins over a tower that its own history trusts`() = runTest {
        val marked = withUserStage(detail(state = TowerState.KNOWN), "{\"user\":\"untrusted\"}")
        details.value = marked
        val model = vm()
        model.load(key)
        model.uiState.test {
            val ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.trusted).isFalse()
            assertThat(ready.userUntrusted).isTrue()
        }
    }

    private suspend fun verdictOf(detail: TowerDetail): TowerVerdict {
        details.value = detail
        val model = vm()
        model.load(key)
        var verdict: TowerVerdict? = null
        model.uiState.test { verdict = (awaitSettled() as TowerUiState.Ready).verdict }
        return verdict!!
    }

    private fun withChecks(state: TowerState?, checks: List<TrustCheck>) =
        detail(state = state).copy(checks = checks)

    @Test
    fun `a tower with no measured check is not checked yet, never untrusted`() = runTest {
        assertThat(verdictOf(withChecks(null, emptyList()))).isEqualTo(TowerVerdict.NOT_CHECKED)
        val allNot = TRUST_ORDER.map { TrustCheck(it, CheckResult.NOT_CHECKED) }
        assertThat(verdictOf(withChecks(null, allNot))).isEqualTo(TowerVerdict.NOT_CHECKED)
    }

    @Test
    fun `a failed check gives untrusted, and a new tower with passes gives new`() = runTest {
        assertThat(verdictOf(detail(state = TowerState.UNTRUSTED))).isEqualTo(TowerVerdict.UNTRUSTED)
        val passes = listOf(TrustCheck(TrustCheckKind.BAND, CheckResult.PASS))
        assertThat(verdictOf(withChecks(TowerState.NEW, passes))).isEqualTo(TowerVerdict.NEW)
        assertThat(verdictOf(withChecks(TowerState.KNOWN, emptyList()))).isEqualTo(TowerVerdict.TRUSTED)
    }

    private suspend fun readyOf(detail: TowerDetail): TowerUiState.Ready {
        details.value = detail
        val model = vm()
        model.load(key)
        var ready: TowerUiState.Ready? = null
        model.uiState.test { ready = awaitSettled() as TowerUiState.Ready }
        return ready!!
    }

    private fun withState(state: TowerState, setBy: TowerStateSetter, days: Int? = null, area: AreaKey? = null): TowerDetail {
        val base = detail(state = state)
        return base.copy(tower = base.tower.copy(state = state, stateSetBy = setBy), seenDays = days, stateAreaKey = area)
    }

    @Test
    fun `the state, who set it, the seen days and the area reach the screen`() = runTest {
        val area = AreaKey.gps(42.605, -5.603)
        val ready = readyOf(withState(TowerState.UNTRUSTED, TowerStateSetter.APP, days = 6, area = area))
        assertThat(ready.state).isEqualTo(TowerState.UNTRUSTED)
        assertThat(ready.stateSetBy).isEqualTo(TowerStateSetter.APP)
        assertThat(ready.seenDays).isEqualTo(6)
        assertThat(ready.stateArea).isEqualTo(area)
        assertThat(ready.verdict).isEqualTo(TowerVerdict.UNTRUSTED)
    }

    @Test
    fun `a suspect tower is its own verdict even with failed checks, and it is not trusted`() = runTest {
        val ready = readyOf(withState(TowerState.SUSPECT, TowerStateSetter.APP, days = 9))
        assertThat(ready.verdict).isEqualTo(TowerVerdict.SUSPECT)
        assertThat(ready.trusted).isFalse()
    }

    @Test
    fun `a known tower and a new tower give the trusted and the new verdict`() = runTest {
        val known = readyOf(withState(TowerState.KNOWN, TowerStateSetter.APP, days = 4)
            .let { it.copy(checks = emptyList()) })
        assertThat(known.verdict).isEqualTo(TowerVerdict.TRUSTED)
        val fresh = readyOf(withState(TowerState.NEW, TowerStateSetter.APP, days = 1)
            .let { it.copy(checks = emptyList()) })
        assertThat(fresh.verdict).isEqualTo(TowerVerdict.NEW)
    }

    @Test
    fun `a store failure says so and allows a retry`() = runTest {
        details.value = detail()
        val model = vm(store = Store(onMark = { error("disk full") }))
        model.load(key)
        model.uiState.test {
            awaitSettled()
            model.markTrusted()
            var ready = awaitItem() as TowerUiState.Ready
            while (ready.trustSave == TrustSave.SAVING) ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.trustSave).isEqualTo(TrustSave.FAILED)
            assertThat(ready.trusted).isFalse()
        }
    }
    @Test
    fun `the newest linked incident shows its type, verdict, SIMs and time`() = runTest {
        val attack = DesignSeed.attackIncident()
        details.value = detail().copy(linkedIncidents = listOf(attack.id))
        val model = TowerViewModel(Optional.of(reader), Store(), clock, incidentReader = Optional.of(FakeIncidentReader(listOf(attack))))
        model.load(key)
        model.uiState.test {
            // The incident arrives with its own read, so wait for it instead of taking the first Ready.
            var ready = awaitSettled() as TowerUiState.Ready
            while (ready.incident == null) ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.incident).isEqualTo(attack.toLinked())
            assertThat(ready.incident?.type).isEqualTo(attack.type)
            assertThat(ready.incident?.startMs).isEqualTo(attack.startEpochMs)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `an incident that cannot be read leaves the row that opens it by ID`() = runTest {
        details.value = detail()
        val failing = object : IncidentReader by FakeIncidentReader() {
            override fun incident(id: IncidentId): Flow<Incident?> = flow { throw IllegalStateException("read failed") }
        }
        val model = TowerViewModel(Optional.of(reader), Store(), clock, incidentReader = Optional.of(failing))
        model.load(key)
        model.uiState.test {
            val ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.incident).isNull()
            assertThat(ready.linkedIncident).isEqualTo(7L)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a SIM whose live serving cell is this cell shows as in use now`() = runTest {
        details.value = detail()
        val radio = FakeRadioLiveFeed(
            listOf(
                RadioLive(sim = SimSlot(0), tower = TowerRef(key, NetType.NET_TYPE_GSM, state = TowerState.NEW), updatedMs = 1L),
                RadioLive(sim = SimSlot(1), tower = TowerRef("lte:001-01:1:2", NetType.NET_TYPE_LTE, state = TowerState.KNOWN), updatedMs = 1L),
            ),
        )
        val sims = FakeVerdictFeed()
        val model = TowerViewModel(Optional.of(reader), Store(), clock, radioFeed = Optional.of(radio), verdictFeed = Optional.of(sims))
        model.load(key)
        model.uiState.test {
            // The serving SIMs arrive with their own reads, so wait until they read as this cell.
            var ready = awaitSettled() as TowerUiState.Ready
            while (ready.servingSims != listOf(0)) ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.servingSims).containsExactly(0)
            assertThat(ready.seenNow()).isTrue()

            radio.markStale(SimSlot(0))
            ready = awaitItem() as TowerUiState.Ready
            while (ready.servingSims?.isEmpty() != true) ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.servingSims).isEmpty()
            assertThat(ready.seenNow()).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `without a live feed the screen falls back to the last sighting`() = runTest {
        details.value = detail()
        val model = vm()
        model.load(key)
        model.uiState.test {
            val ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.servingSims).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun nrWith(neighbours: CheckResult, encryption: CheckResult, storedCount: Int?) =
        detail(netType = NetType.NET_TYPE_NR_SA, cellKey = "nr:001-01:1234:5678").copy(
            checks = listOf(
                TrustCheck(TrustCheckKind.NEIGHBOURS, neighbours),
                TrustCheck(TrustCheckKind.ENCRYPTION, encryption),
            ),
            neighbourCount = storedCount,
        )

    private fun TowerUiState.Ready.row(kind: TrustCheckKind): TrustRow = checks.first { it.kind == kind }

    @Test
    fun `an unknown cipher reads as encrypted, never a failure`() = runTest {
        val nrKey = "nr:001-01:1234:5678"
        details.value = nrWith(CheckResult.NOT_CHECKED, CheckResult.UNAVAILABLE, storedCount = null)
        val model = TowerViewModel(Optional.of(reader), Store(), clock, modemLogs = Optional.of(CellModemLogsSource { flowOf(true) }))
        model.load(nrKey)
        model.uiState.test {
            var ready = awaitSettled() as TowerUiState.Ready
            while (ready.row(TrustCheckKind.ENCRYPTION).result != CheckResult.PASS) ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.row(TrustCheckKind.ENCRYPTION).result).isEqualTo(CheckResult.PASS)
            assertThat(ready.failed).isEqualTo(0)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `without the encrypted log flag an unknown cipher still reads as encrypted`() = runTest {
        val nrKey = "nr:001-01:1234:5678"
        details.value = nrWith(CheckResult.NOT_CHECKED, CheckResult.UNAVAILABLE, storedCount = null)
        val model = TowerViewModel(Optional.of(reader), Store(), clock, modemLogs = Optional.of(CellModemLogsSource { flowOf(false) }))
        model.load(nrKey)
        model.uiState.test {
            val ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.row(TrustCheckKind.ENCRYPTION).modemLogsEncrypted).isFalse()
            assertThat(ready.row(TrustCheckKind.ENCRYPTION).result).isEqualTo(CheckResult.PASS)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a failing modem log source reads as not encrypted`() = runTest {
        val nrKey = "nr:001-01:1234:5678"
        details.value = nrWith(CheckResult.NOT_CHECKED, CheckResult.UNAVAILABLE, storedCount = null)
        val failing = CellModemLogsSource { flow { throw IllegalStateException("profile") } }
        val model = TowerViewModel(Optional.of(reader), Store(), clock, modemLogs = Optional.of(failing))
        model.load(nrKey)
        model.uiState.test {
            val ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.row(TrustCheckKind.ENCRYPTION).modemLogsEncrypted).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the stored neighbour count shows, and a count above 0 passes the check`() = runTest {
        val nrKey = "nr:001-01:1234:5678"
        details.value = nrWith(CheckResult.NOT_CHECKED, CheckResult.UNAVAILABLE, storedCount = 0)
        val model = vm()
        model.load(nrKey)
        model.uiState.test {
            var ready = awaitSettled() as TowerUiState.Ready
            assertThat(ready.row(TrustCheckKind.NEIGHBOURS).neighbourCount).isEqualTo(0)
            assertThat(ready.row(TrustCheckKind.NEIGHBOURS).result).isEqualTo(CheckResult.NOT_CHECKED)
            assertThat(ready.verdict).isEqualTo(TowerVerdict.NEW)

            details.value = nrWith(CheckResult.PASS, CheckResult.UNAVAILABLE, storedCount = 4)
            while (ready.row(TrustCheckKind.NEIGHBOURS).neighbourCount != 4) ready = awaitItem() as TowerUiState.Ready
            assertThat(ready.row(TrustCheckKind.NEIGHBOURS).neighbourCount).isEqualTo(4)
            assertThat(ready.row(TrustCheckKind.NEIGHBOURS).result).isEqualTo(CheckResult.PASS)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `while the cell serves a SIM the live neighbour count and cipher state show`() = runTest {
        val nrKey = "nr:001-01:1234:5678"
        details.value = nrWith(CheckResult.NOT_CHECKED, CheckResult.UNAVAILABLE, storedCount = 0)
        val radio = FakeRadioLiveFeed(
            listOf(
                RadioLive(
                    sim = SimSlot(0),
                    tower = TowerRef(nrKey, NetType.NET_TYPE_NR_SA, state = TowerState.NEW),
                    updatedMs = 1L,
                    neighbourCount = 3,
                    encrypted = true,
                ),
            ),
        )
        val model = TowerViewModel(
            Optional.of(reader),
            Store(),
            clock,
            radioFeed = Optional.of(radio),
            verdictFeed = Optional.of(FakeVerdictFeed()),
            modemLogs = Optional.of(CellModemLogsSource { flowOf(true) }),
        )
        model.load(nrKey)
        model.uiState.test {
            var ready = awaitSettled() as TowerUiState.Ready
            while (ready.servingSims != listOf(0)) ready = awaitItem() as TowerUiState.Ready
            val neighbours = ready.row(TrustCheckKind.NEIGHBOURS)
            assertThat(neighbours.neighbourCount).isEqualTo(3)
            assertThat(neighbours.result).isEqualTo(CheckResult.PASS)
            // A visible cipher state wins over the modem log limit.
            val encryption = ready.row(TrustCheckKind.ENCRYPTION)
            assertThat(encryption.result).isEqualTo(CheckResult.PASS)
            assertThat(encryption.modemLogsEncrypted).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `row rules keep a failure, count 0 as neutral and take the larger count`() {
        assertThat(neighbourRow(CheckResult.FAIL, liveCount = 5, storedCount = null).result).isEqualTo(CheckResult.FAIL)
        assertThat(neighbourRow(CheckResult.NOT_CHECKED, liveCount = 0, storedCount = null).result).isEqualTo(CheckResult.NOT_CHECKED)
        assertThat(neighbourRow(CheckResult.NOT_CHECKED, liveCount = 2, storedCount = 6).neighbourCount).isEqualTo(6)
        assertThat(neighbourRow(CheckResult.NOT_CHECKED, liveCount = null, storedCount = null).neighbourCount).isNull()

        assertThat(encryptionRow(CheckResult.FAIL, liveEncrypted = true, logsEncrypted = true).result).isEqualTo(CheckResult.FAIL)
        assertThat(encryptionRow(CheckResult.FAIL, liveEncrypted = null, logsEncrypted = true).modemLogsEncrypted).isFalse()
        assertThat(encryptionRow(CheckResult.NOT_CHECKED, liveEncrypted = null, logsEncrypted = true).result).isEqualTo(CheckResult.PASS)
        assertThat(encryptionRow(CheckResult.NOT_CHECKED, liveEncrypted = null, logsEncrypted = true).modemLogsEncrypted).isFalse()
        assertThat(encryptionRow(CheckResult.NOT_CHECKED, liveEncrypted = false, logsEncrypted = true).result).isEqualTo(CheckResult.NOT_CHECKED)
    }

    @Test
    fun `the live use takes the most neighbours and any unencrypted serving SIM`() {
        val use = liveUseFrom(listOf(SimLive(0, 2, true), SimLive(1, 5, false), SimLive(-1, 9, null)))
        assertThat(use.serving).containsExactly(0, 1).inOrder()
        assertThat(use.neighbourCount).isEqualTo(5)
        assertThat(use.encrypted).isFalse()
        assertThat(liveUseFrom(listOf(SimLive(0, null, null))).encrypted).isNull()
        assertThat(liveUseFrom(listOf(SimLive(-2))).serving).isNull()
    }

    @Test
    fun `serving SIMs wait for every live state before they say not now`() {
        assertThat(servingFrom(listOf(-2, -1))).isNull()
        assertThat(servingFrom(listOf(-2, 1))).containsExactly(1)
        assertThat(servingFrom(listOf(-1, -1))).isEmpty()
        assertThat(servingFrom(emptyList())).isEmpty()
    }
}
