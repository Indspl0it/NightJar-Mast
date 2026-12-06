package dev.nightjar.mast.ui.incident.detail

import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.HourBand
import dev.nightjar.mast.core.api.read.HourCount
import dev.nightjar.mast.core.api.read.IdentityRateBaseline
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.NormalBand
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.incident.detail.vm.IncidentInputs
import dev.nightjar.mast.ui.incident.detail.vm.EventSnapshot
import dev.nightjar.mast.ui.incident.detail.vm.IncidentSources
import dev.nightjar.mast.ui.incident.detail.vm.IncidentUiState
import dev.nightjar.mast.ui.incident.detail.vm.IncidentViewModel
import dev.nightjar.mast.ui.incident.detail.vm.ReasonStrength
import dev.nightjar.mast.ui.incident.detail.vm.SaveState
import dev.nightjar.mast.ui.incident.detail.vm.StepKind
import dev.nightjar.mast.ui.incident.detail.vm.toDetail
import dev.nightjar.mast.ui.incident.port.IncidentCellTrust
import dev.nightjar.mast.ui.incident.port.IncidentPrimaryAction
import dev.nightjar.mast.ui.incident.port.IncidentTexts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import nightjar.contract.v1.Confidence
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.ZoneOffset
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class IncidentViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val incidents = MutableStateFlow(mapOf(1L to IncidentFixtures.incident()))

    private val reader = object : IncidentReader {
        override fun incident(id: IncidentId): Flow<Incident?> = incidents.map { it[id.value] }

        override fun incidents(span: TimeSpan): Flow<List<Incident>> = incidents.map { it.values.toList() }

        override fun recent(limit: Int): Flow<List<Incident>> = incidents.map { it.values.toList() }
    }

    /** An in-memory incident store that writes into [incidents]. */
    private inner class FakeStore(private val fail: Boolean = false) : IncidentStore {
        val reviewed = mutableListOf<Long>()

        override suspend fun upsert(incident: Incident): IncidentId = incident.id

        override suspend fun addFindings(id: IncidentId, findings: List<Finding>) = Unit

        override suspend fun get(id: IncidentId): Incident? = incidents.value[id.value]

        override fun observeOpen(): Flow<List<Incident>> = flowOf(emptyList())

        override suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident> = emptyList()

        override suspend fun markReviewed(id: IncidentId) {
            reviewed += id.value
            update(id) { it.copy(reviewed = true) }
        }

        override suspend fun setUserVerdict(id: IncidentId, verdict: UserVerdict) {
            if (fail) error("disk full")
            update(id) { it.copy(userVerdict = verdict) }
        }

        private fun update(id: IncidentId, change: (Incident) -> Incident) {
            val current = incidents.value[id.value] ?: return
            incidents.value = incidents.value + (id.value to change(current))
        }
    }

    /** Fixed texts, so the tests do not depend on app string resources. */
    private class FakeTexts : IncidentTexts {
        override fun reasonText(finding: Finding): String = "reason:" + finding.reason

        override fun primaryAction(type: IncidentType, verdict: Verdict, sim: SimSlot?): IncidentPrimaryAction =
            when (verdict) {
                Verdict.LIKELY_ATTACK -> IncidentPrimaryAction(IncidentPrimaryAction.LOCKDOWN_FEATURE, "Turn on Lockdown")
                Verdict.WORTH_A_LOOK ->
                    IncidentPrimaryAction(IncidentPrimaryAction.MARK_UNTRUSTED_FEATURE, "Mark untrusted")
                else -> IncidentPrimaryAction(IncidentPrimaryAction.REVIEW_FEATURE, "Review")
            }

        override fun checkOf(incident: Incident): CheckKind? = null

        override fun featureName(featureId: String): String? = "feature:$featureId"
    }

    /** Texts whose primary action is always [featureId] with [label]. */
    private class LabelTexts(private val featureId: String, private val label: String?) : IncidentTexts {
        private val base = FakeTexts()

        override fun reasonText(finding: Finding): String = base.reasonText(finding)

        override fun primaryAction(type: IncidentType, verdict: Verdict, sim: SimSlot?): IncidentPrimaryAction =
            IncidentPrimaryAction(featureId, label)

        override fun checkOf(incident: Incident): CheckKind? = null

        override fun featureName(featureId: String): String? = base.featureName(featureId)
    }

    /** A trust port that records the calls. [gate] holds the first call until it is completed. */
    private class FakeTrust(private val fail: Boolean = false, val gate: CompletableDeferred<Unit>? = null) :
        IncidentCellTrust {
        val marked = mutableListOf<String>()
        val cleared = mutableListOf<String>()

        override suspend fun markUntrusted(cellKey: String) {
            gate?.await()
            if (fail) error("store closed")
            marked += cellKey
        }

        override suspend fun clearUntrusted(cellKey: String) {
            if (fail) error("store closed")
            cleared += cellKey
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun vm(
        store: IncidentStore? = null,
        source: IncidentReader? = reader,
        id: Long? = 1L,
        texts: IncidentTexts? = null,
        trust: IncidentCellTrust? = null,
    ) = IncidentViewModel(
        SavedStateHandle(if (id != null) mapOf(IncidentViewModel.INCIDENT_ID_KEY to id) else emptyMap()),
        IncidentSources(
            incidents = Optional.ofNullable(source),
            journal = Optional.empty(),
            towers = Optional.empty(),
            timeline = Optional.empty(),
            store = Optional.ofNullable(store),
            texts = Optional.ofNullable(texts),
            trust = Optional.ofNullable(trust),
        ),
        IncidentFixtures.clock,
        dispatcher,
    )

    private suspend fun ReceiveTurbine<IncidentUiState>.awaitSettled(): IncidentUiState {
        var state = awaitItem()
        while (state is IncidentUiState.Loading) state = awaitItem()
        return state
    }

    private suspend fun ReceiveTurbine<IncidentUiState>.awaitReady(
        until: (IncidentUiState.Ready) -> Boolean,
    ): IncidentUiState.Ready {
        var ready = awaitSettled() as IncidentUiState.Ready
        while (!until(ready)) ready = awaitItem() as IncidentUiState.Ready
        return ready
    }

    @Test
    fun `restores from the saved incident ID, orders reasons by strength, and keeps signal steps in time order`() =
        runTest {
            vm().uiState.test {
                val detail = (awaitSettled() as IncidentUiState.Ready).detail
                assertThat(detail.reasons.map { it.strength }).isInOrder(compareBy<ReasonStrength> { it.ordinal })
                assertThat(detail.reasons.first().text).isEqualTo("Forced to 2G")
                assertThat(detail.steps.map { it.atMs }).isInOrder()
                assertThat(detail.cell?.cellId).isEqualTo(5678L)
                assertThat(detail.change).isNull()
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `the primary action comes from the texts port, and falls back to Lockdown without it`() = runTest {
        vm(texts = FakeTexts()).uiState.test {
            val primary = (awaitSettled() as IncidentUiState.Ready).detail.primary
            assertThat(primary?.featureId).isEqualTo(IncidentPrimaryAction.LOCKDOWN_FEATURE)
            assertThat(primary?.label).isEqualTo("Turn on Lockdown")
            cancelAndIgnoreRemainingEvents()
        }
        vm().uiState.test {
            val primary = (awaitSettled() as IncidentUiState.Ready).detail.primary
            assertThat(primary?.featureId).isEqualTo(IncidentPrimaryAction.LOCKDOWN_FEATURE)
            assertThat(primary?.label).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `an action without a label uses the screen label for Lockdown and the feature name for a feature`() = runTest {
        vm(texts = LabelTexts(IncidentPrimaryAction.LOCKDOWN_FEATURE, label = null)).uiState.test {
            val primary = (awaitSettled() as IncidentUiState.Ready).detail.primary
            assertThat(primary?.featureId).isEqualTo(IncidentPrimaryAction.LOCKDOWN_FEATURE)
            assertThat(primary?.label).isNull()
            cancelAndIgnoreRemainingEvents()
        }
        vm(texts = LabelTexts("block_2g", label = " ")).uiState.test {
            val primary = (awaitSettled() as IncidentUiState.Ready).detail.primary
            assertThat(primary?.featureId).isEqualTo("block_2g")
            assertThat(primary?.label).isEqualTo("feature:block_2g")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a note has no primary action`() = runTest {
        incidents.value = mapOf(1L to IncidentFixtures.incident(verdict = Verdict.INFO))
        vm(texts = FakeTexts()).uiState.test {
            assertThat((awaitSettled() as IncidentUiState.Ready).detail.primary).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `opening the incident marks it read once`() = runTest {
        val store = FakeStore()
        vm(store = store).uiState.test {
            awaitSettled()
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(store.reviewed).containsExactly(1L)
    }

    @Test
    fun `mark as false alarm stores the verdict`() = runTest {
        val model = vm(store = FakeStore())
        model.uiState.test {
            val first = awaitSettled() as IncidentUiState.Ready
            assertThat(first.markSafe).isEqualTo(SaveState.IDLE)
            assertThat(first.markedFalseAlarm).isFalse()
            model.markFalseAlarm()
            val ready = awaitReady { it.markSafe == SaveState.SAVED && it.detail.userVerdict == UserVerdict.FALSE_ALARM }
            assertThat(ready.markedFalseAlarm).isTrue()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a store failure says so, and without a store the false alarm mark is not available`() = runTest {
        val failing = vm(store = FakeStore(fail = true))
        failing.uiState.test {
            awaitSettled()
            failing.markFalseAlarm()
            val ready = awaitReady { it.markSafe == SaveState.FAILED }
            assertThat(ready.markedFalseAlarm).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
        vm().uiState.test {
            assertThat((awaitSettled() as IncidentUiState.Ready).markSafe).isEqualTo(SaveState.UNAVAILABLE)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `mark untrusted marks the cell of the incident, and clear removes the mark`() = runTest {
        val trust = FakeTrust()
        val model = vm(trust = trust)
        model.uiState.test {
            val first = awaitSettled() as IncidentUiState.Ready
            assertThat(first.trust).isEqualTo(SaveState.IDLE)
            model.markUntrusted()
            val marked = awaitReady { it.trust == SaveState.SAVED }
            assertThat(marked.cellUntrusted).isTrue()
            assertThat(trust.marked).containsExactly("gsm:001-01:1234:5678")
            model.clearUntrusted()
            val cleared = awaitReady { it.trust == SaveState.SAVED && it.trustChoice == false }
            assertThat(cleared.cellUntrusted).isFalse()
            assertThat(trust.cleared).containsExactly("gsm:001-01:1234:5678")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a second tap during a save does not start a second write`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val trust = FakeTrust(gate = gate)
        val model = vm(trust = trust)
        model.uiState.test {
            awaitSettled()
            model.markUntrusted()
            awaitReady { it.trust == SaveState.SAVING }
            model.markUntrusted()
            gate.complete(Unit)
            awaitReady { it.trust == SaveState.SAVED }
            assertThat(trust.marked).hasSize(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a trust failure says so, and without a port the mark is not available`() = runTest {
        val model = vm(trust = FakeTrust(fail = true))
        model.uiState.test {
            awaitSettled()
            model.markUntrusted()
            val ready = awaitReady { it.trust == SaveState.FAILED }
            assertThat(ready.cellUntrusted).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
        vm().uiState.test {
            assertThat((awaitSettled() as IncidentUiState.Ready).trust).isEqualTo(SaveState.UNAVAILABLE)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `an incident without a cell ID has no cell, so there is nothing to mark`() = runTest {
        val noCell = IncidentFixtures.incident().copy(cells = emptyList())
        incidents.value = mapOf(1L to noCell)
        val trust = FakeTrust()
        val model = vm(trust = trust)
        model.uiState.test {
            val ready = awaitSettled() as IncidentUiState.Ready
            assertThat(ready.detail.cell).isNull()
            model.markUntrusted()
            expectNoEvents()
            assertThat(trust.marked).isEmpty()
        }
    }

    @Test
    fun `an unknown ID is not found, and no source or a failing source is not available`() = runTest {
        vm(id = 9).uiState.test {
            assertThat(awaitSettled()).isEqualTo(IncidentUiState.NotFound)
            cancelAndIgnoreRemainingEvents()
        }
        vm(source = null).uiState.test {
            assertThat(awaitSettled()).isEqualTo(IncidentUiState.Unavailable)
            cancelAndIgnoreRemainingEvents()
        }
        val broken = object : IncidentReader {
            override fun incident(id: IncidentId): Flow<Incident?> = flow { error("closed") }

            override fun incidents(span: TimeSpan): Flow<List<Incident>> = flowOf(emptyList())

            override fun recent(limit: Int): Flow<List<Incident>> = flowOf(emptyList())
        }
        vm(source = broken).uiState.test {
            assertThat(awaitSettled()).isEqualTo(IncidentUiState.Unavailable)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `an incident of the whole device has no SIM, and an incident of one SIM names it`() {
        val window = TimeSpan(0L, IncidentFixtures.START_MS + 3_600_000L)
        val inputs = IncidentInputs(null, emptyList(), null, window, null, EventSnapshot.UNAVAILABLE, null, ZoneOffset.UTC)
        val device = IncidentFixtures.incident().copy(sims = setOf(SimSlot.DEVICE)).toDetail(inputs)
        assertThat(device.simIndex).isNull()
        assertThat(device.actionSimIndex).isNull()

        // An incident is about the device alone or about real SIM slots only, never both.
        val second = IncidentFixtures.incident().copy(sims = setOf(SimSlot(1))).toDetail(inputs)
        assertThat(second.simIndex).isEqualTo(1)
        assertThat(second.actionSimIndex).isEqualTo(1)
    }

    @Test
    fun `the strength label of a reason is the signal class and never the confidence`() {
        val window = TimeSpan(0L, IncidentFixtures.START_MS + 3_600_000L)
        val inputs = IncidentInputs(null, emptyList(), null, window, null, EventSnapshot.UNAVAILABLE, null, ZoneOffset.UTC)
        val detail = IncidentFixtures.incident().toDetail(inputs)
        val byText = detail.reasons.associate { it.text to it.strength }
        // The strong signal has the lowest confidence of the fixture and must still read Strong.
        assertThat(byText).containsExactly(
            "Forced to 2G", ReasonStrength.STRONG,
            "Cipher off", ReasonStrength.MEDIUM,
            "New tower", ReasonStrength.WEAK,
            "No neighbours", ReasonStrength.WEAK,
        )
        val lowConfidenceStrong = IncidentFixtures.incident(
            signals = listOf(
                IncidentFixtures.finding(
                    "cipher_off",
                    Confidence.CONFIDENCE_LOW,
                    IncidentFixtures.START_MS,
                    signalClass = SignalClass.STRONG,
                ),
                IncidentFixtures.finding(
                    "new_tower",
                    Confidence.CONFIDENCE_HIGH,
                    IncidentFixtures.START_MS + 1_000L,
                    seq = 2,
                    signalClass = SignalClass.WEAK,
                ),
            ),
        ).toDetail(inputs)
        assertThat(lowConfidenceStrong.reasons.map { it.strength })
            .containsExactly(ReasonStrength.STRONG, ReasonStrength.WEAK).inOrder()
        // The strong signal is the flagged step, whatever its confidence.
        assertThat(lowConfidenceStrong.steps.filter { it.kind == StepKind.FLAGGED }.map { it.reason })
            .containsExactly("cipher_off")
    }

    private fun suciFinding(reason: String = "suci_null_scheme", atMs: Long = IncidentFixtures.START_MS) =
        IncidentFixtures.finding(
            reason,
            Confidence.CONFIDENCE_MEDIUM,
            atMs,
            type = IncidentType.SIM_ID_REQUESTED,
            signalClass = SignalClass.WEAK,
        )

    private fun rateBaseline(): IdentityRateBaseline {
        val band = (0 until 24).map { HourBand(it, NormalBand(0.0, 1.0)) }
        val midnight = IncidentFixtures.START_MS - IncidentFixtures.START_MS % 86_400_000L
        val first = midnight - 6 * 86_400_000L
        val hours = (0 until 168).map { HourCount(first + it * 3_600_000L, 1) }
        return IdentityRateBaseline(SimSlot(0), band, hours, learningDays = 3, learning = false)
    }

    @Test
    fun `an identity sent in clear is a SIM setting with no request rate, no cell and no mark untrusted`() {
        val window = TimeSpan(0L, IncidentFixtures.START_MS + 3_600_000L)
        val inputs = IncidentInputs(
            null, emptyList(), null, window, rateBaseline(), EventSnapshot.UNAVAILABLE, FakeTexts(), ZoneOffset.UTC,
        )
        val incident = IncidentFixtures.incident(
            type = IncidentType.SIM_ID_REQUESTED,
            verdict = Verdict.WORTH_A_LOOK,
            signals = listOf(suciFinding()),
        )

        val detail = incident.toDetail(inputs)

        assertThat(detail.simSetting).isTrue()
        assertThat(detail.rate).isNull()
        assertThat(detail.cell).isNull()
        // The port gives Mark untrusted for Suspicious. A SIM setting has no cell to mark.
        assertThat(detail.primary).isNull()
        assertThat(detail.reasons.map { it.reason }).containsExactly("suci_null_scheme")
    }

    @Test
    fun `an identity request incident keeps its request rate, its cell and mark untrusted`() {
        val window = TimeSpan(0L, IncidentFixtures.START_MS + 3_600_000L)
        val inputs = IncidentInputs(
            null, emptyList(), null, window, rateBaseline(), EventSnapshot.UNAVAILABLE, FakeTexts(), ZoneOffset.UTC,
        )
        val real = IncidentFixtures.incident(
            type = IncidentType.SIM_ID_REQUESTED,
            verdict = Verdict.WORTH_A_LOOK,
            signals = listOf(suciFinding("identity_requested")),
        ).toDetail(inputs)
        val mixed = IncidentFixtures.incident(
            type = IncidentType.SIM_ID_REQUESTED,
            verdict = Verdict.WORTH_A_LOOK,
            signals = listOf(suciFinding(), suciFinding("identity_requested", IncidentFixtures.START_MS + 1_000L)),
        ).toDetail(inputs)
        val otherType = IncidentFixtures.incident(
            type = IncidentType.FORCED_2G,
            verdict = Verdict.WORTH_A_LOOK,
            signals = listOf(suciFinding()),
        ).toDetail(inputs)

        for (detail in listOf(real, mixed)) {
            assertThat(detail.simSetting).isFalse()
            assertThat(detail.rate).isNotNull()
            assertThat(detail.cell).isNotNull()
            assertThat(detail.primary?.featureId).isEqualTo(IncidentPrimaryAction.MARK_UNTRUSTED_FEATURE)
        }
        assertThat(otherType.simSetting).isFalse()
    }

    @Test
    fun `an incident with no finding is not a SIM setting`() {
        val window = TimeSpan(0L, IncidentFixtures.START_MS + 3_600_000L)
        val inputs = IncidentInputs(null, emptyList(), null, window, null, EventSnapshot.UNAVAILABLE, null, ZoneOffset.UTC)

        val detail = IncidentFixtures.incident(type = IncidentType.SIM_ID_REQUESTED, signals = emptyList()).toDetail(inputs)

        assertThat(detail.simSetting).isFalse()
    }

    @Test
    fun `the not-encrypted span is only set for an encryption incident`() {
        val window = TimeSpan(0L, IncidentFixtures.START_MS + 3_600_000L)
        val inputs = IncidentInputs(null, emptyList(), null, window, null, EventSnapshot.UNAVAILABLE, null, ZoneOffset.UTC)
        assertThat(IncidentFixtures.incident().toDetail(inputs).notEncrypted).isEmpty()
        val off = IncidentFixtures.incident(type = IncidentType.ENCRYPTION_OFF).toDetail(inputs)
        assertThat(off.notEncrypted).hasSize(1)
        assertThat(off.rate).isNull()
    }
}
