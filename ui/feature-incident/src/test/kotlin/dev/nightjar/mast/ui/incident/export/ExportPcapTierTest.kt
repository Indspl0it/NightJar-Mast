package dev.nightjar.mast.ui.incident.export

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability
import dev.nightjar.mast.core.api.service.detection.RefusedPlugin
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.core.api.service.platform.ExportResult
import dev.nightjar.mast.core.api.service.platform.Exporter
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.ui.design.component.sheet.ExportFormat
import dev.nightjar.mast.ui.incident.detail.IncidentFixtures
import dev.nightjar.mast.ui.incident.detail.vm.IncidentSources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class ExportPcapTierTest {

    private class TierRegistry(initial: Tier?) : CapabilityRegistry {
        override val tier = MutableStateFlow(initial)
        override val availability: StateFlow<Map<CapabilityId, Availability>> = MutableStateFlow(emptyMap())
        override val installLevels: StateFlow<Set<InstallLevel>> = MutableStateFlow(emptySet())
        override val refusedPlugins: StateFlow<List<RefusedPlugin>> = MutableStateFlow(emptyList())
        override val profile: StateFlow<DeviceProfileView?> = MutableStateFlow(null)

        override fun availabilityOf(id: CapabilityId): Availability? = null

        override fun resolve(requirement: CapabilityRequirement): FeatureAvailability = FeatureAvailability.Unknown
    }

    private val reader = object : IncidentReader {
        override fun incident(id: IncidentId): Flow<Incident?> = flowOf(null)

        override fun incidents(span: TimeSpan): Flow<List<Incident>> = flowOf(emptyList())

        override fun recent(limit: Int): Flow<List<Incident>> = flowOf(emptyList())
    }

    private val sources = IncidentSources(
        Optional.of(reader),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
    )

    private val requests = mutableListOf<ExportRequest>()
    private val exporter = object : Exporter {
        override suspend fun export(request: ExportRequest): ExportResult {
            requests += request
            return ExportResult.Empty
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun vmWith(registry: CapabilityRegistry?, recent: RecentExports? = null) = ExportViewModel(
        sources,
        Optional.of(exporter),
        IncidentFixtures.clock,
        Optional.empty(),
        Optional.ofNullable(registry),
        Optional.ofNullable(recent),
    )

    @Test
    fun `the recent exports load at open and again after a share`() = runTest {
        var calls = 0
        val removed = RecentExport(1, 1_000L, 4, null, null)
        val kept = RecentExport(2, 2_000L, 9, "pdf", "content://x/2.pdf")
        val source = RecentExports { _ ->
            calls++
            if (calls == 1) listOf(kept) else listOf(kept, removed)
        }
        val vm = vmWith(TierRegistry(Tier.T2), source)
        vm.open(null)
        vm.uiState.test {
            var state = awaitItem()
            while (state == null) state = awaitItem()
            assertThat(vm.uiState.value?.recent).containsExactly(kept)
            vm.share()
            assertThat(vm.uiState.value?.recent).containsExactly(kept, removed).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the tier gives the reason why the pcap is off`() {
        assertThat(PcapBlock.of(Tier.T2)).isNull()
        assertThat(PcapBlock.of(Tier.T1)).isEqualTo(PcapBlock.ENCRYPTED_LOGS)
        assertThat(PcapBlock.of(Tier.T3)).isEqualTo(PcapBlock.ENCRYPTED_LOGS)
        assertThat(PcapBlock.of(Tier.T4)).isEqualTo(PcapBlock.NO_MODEM_LOG)
        assertThat(PcapBlock.of(Tier.T5)).isEqualTo(PcapBlock.NO_MODEM_LOG)
        assertThat(PcapBlock.of(null)).isEqualTo(PcapBlock.TIER_UNKNOWN)
    }

    @Test
    fun `an encrypted-log tier ignores the evidence pack and shares the summary`() = runTest {
        val vm = vmWith(TierRegistry(Tier.T1))
        vm.open(null)
        vm.uiState.test {
            var state = awaitItem()
            while (state == null) state = awaitItem()
            assertThat(state.pcapBlock).isEqualTo(PcapBlock.ENCRYPTED_LOGS)
            vm.selectFormat(ExportFormat.EvidencePack)
            vm.share()
            assertThat(vm.uiState.value?.format).isEqualTo(ExportFormat.Summary)
            assertThat(requests.single().formatId).isEqualTo(ExportFormatIds.SUMMARY_PDF)
            assertThat(requests.single().includeRaw).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a tier change that ends the pcap falls back to the summary`() = runTest {
        val registry = TierRegistry(Tier.T2)
        val vm = vmWith(registry)
        vm.open(null)
        vm.uiState.test {
            var state = awaitItem()
            while (state == null) state = awaitItem()
            assertThat(state.pcapBlock).isNull()
            vm.selectFormat(ExportFormat.EvidencePack)
            assertThat(vm.uiState.value?.format).isEqualTo(ExportFormat.EvidencePack)
            registry.tier.value = Tier.T5
            assertThat(vm.uiState.value?.pcapBlock).isEqualTo(PcapBlock.NO_MODEM_LOG)
            assertThat(vm.uiState.value?.format).isEqualTo(ExportFormat.Summary)
            registry.tier.value = Tier.T2
            assertThat(vm.uiState.value?.format).isEqualTo(ExportFormat.EvidencePack)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `without a registry every format is offered`() = runTest {
        val vm = vmWith(null)
        vm.open(null)
        vm.uiState.test {
            var state = awaitItem()
            while (state == null) state = awaitItem()
            assertThat(state.pcapBlock).isNull()
            vm.selectFormat(ExportFormat.EvidencePack)
            assertThat(vm.uiState.value?.format).isEqualTo(ExportFormat.EvidencePack)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
