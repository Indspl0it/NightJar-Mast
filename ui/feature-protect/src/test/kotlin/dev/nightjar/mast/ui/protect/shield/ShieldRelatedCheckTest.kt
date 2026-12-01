package dev.nightjar.mast.ui.protect.shield

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.CheckDetail
import dev.nightjar.mast.core.api.read.CheckDetailReader
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.CheckSummary
import dev.nightjar.mast.core.api.read.DetectorRow
import dev.nightjar.mast.core.api.read.DetectorSource
import dev.nightjar.mast.core.api.read.DetectorState
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** The related check row of the shield sheet: which family, and its state. */
@OptIn(ExperimentalCoroutinesApi::class)
class ShieldRelatedCheckTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun summary(vararg checks: CheckSummary) = StatusSummary(
        verdict = checks.mapNotNull { it.verdict }.maxByOrNull { it.code },
        checks = checks.toList(),
        sims = emptyList(),
        monitoring = MonitoringState.STARTING,
        updatedMs = 1,
    )

    @Test
    fun `a family that names the feature wins over a detector match`() {
        val families = mapOf(
            CheckKind.ENCRYPTION to FamilyLinks(detectorIds = setOf("downgrade")),
            CheckKind.NETWORK_TYPE to FamilyLinks(featureIds = setOf("block_2g")),
        )
        assertThat(relatedFamilyOf("block_2g", listOf("downgrade"), families)).isEqualTo(CheckKind.NETWORK_TYPE)
        assertThat(relatedFamilyOf("block_3g", listOf("downgrade"), families)).isEqualTo(CheckKind.ENCRYPTION)
        assertThat(relatedFamilyOf("block_3g", emptyList(), families)).isNull()
    }

    @Test
    fun `a flagged row of the family wins, the strongest verdict first`() {
        val state = relatedStateOf(
            CheckKind.NETWORK_TYPE,
            summary(
                CheckSummary(CheckKind.NETWORK_TYPE, CheckState.CLEAR, sim = SimSlot(0)),
                CheckSummary(CheckKind.NETWORK_TYPE, CheckState.FLAGGED, Verdict.WORTH_A_LOOK, sim = SimSlot(1)),
                CheckSummary(CheckKind.ENCRYPTION, CheckState.FLAGGED, Verdict.LIKELY_ATTACK),
            ),
        )
        assertThat(state).isEqualTo(RelatedCheckState(CheckKind.NETWORK_TYPE, CheckState.FLAGGED, Verdict.WORTH_A_LOOK))
    }

    @Test
    fun `no status or no row is not visible, never a fault`() {
        assertThat(relatedStateOf(CheckKind.MODEM, null)).isEqualTo(RelatedCheckState(CheckKind.MODEM, null))
        assertThat(relatedStateOf(CheckKind.MODEM, summary())).isEqualTo(RelatedCheckState(CheckKind.MODEM, null))
    }

    @Test
    fun `the sheet state carries the related check and follows the status`() = runTest {
        val checks = object : CheckDetailReader {
            override fun check(kind: CheckKind): Flow<CheckDetail> = when (kind) {
                CheckKind.NETWORK_TYPE -> flowOf(
                    CheckDetail(
                        kind = kind,
                        state = CheckState.CLEAR,
                        detectors = listOf(DetectorRow("downgrade", DetectorSource.MODEM_LOGS, DetectorState.RUNNING)),
                        relatedFeatureIds = listOf("block_2g"),
                    ),
                )
                // One family fails to read: the others still decide.
                CheckKind.SIM -> flow { throw IllegalStateException("read failed") }
                else -> flowOf(CheckDetail(kind = kind, state = CheckState.NOT_SEEN, detectors = emptyList()))
            }
        }
        val status = MutableStateFlow(summary(CheckSummary(CheckKind.NETWORK_TYPE, CheckState.CLEAR)))
        val verdicts = object : VerdictFeed {
            override fun status(): Flow<StatusSummary> = status
        }
        val vm = ShieldSheetViewModel(
            reader = null,
            descriptorSource = null,
            checkReader = checks,
            verdicts = verdicts,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        val ready = vm.uiState.value as ShieldSheetUiState.Ready
        assertThat(ready.related).isEqualTo(RelatedCheckState(CheckKind.NETWORK_TYPE, CheckState.CLEAR))

        status.value = summary(CheckSummary(CheckKind.NETWORK_TYPE, CheckState.FLAGGED, Verdict.LIKELY_ATTACK))
        val flagged = vm.uiState.value as ShieldSheetUiState.Ready
        assertThat(flagged.related?.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
    }

    @Test
    fun `no check reader gives no related row`() = runTest {
        val vm = ShieldSheetViewModel(reader = null, descriptorSource = null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        assertThat((vm.uiState.value as ShieldSheetUiState.Ready).related).isNull()
    }
}
