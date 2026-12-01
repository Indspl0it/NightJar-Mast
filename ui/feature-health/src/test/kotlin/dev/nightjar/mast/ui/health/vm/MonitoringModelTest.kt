package dev.nightjar.mast.ui.health.vm

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.MonitoringPart
import dev.nightjar.mast.core.api.read.MonitoringProblem
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ProblemAction
import dev.nightjar.mast.core.api.read.ProblemCause
import dev.nightjar.mast.core.api.read.SourceHealth
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.ui.health.state.lsposed.LsposedRowState
import org.junit.Test

class MonitoringModelTest {

    private fun status(
        bridge: SourceState = SourceState.LIVE,
        modem: SourceState = SourceState.LIVE,
        sources: List<SourceHealth> = emptyList(),
        problems: List<MonitoringProblem> = emptyList(),
    ) = HealthStatus(
        monitoring = MonitoringState.LIVE,
        bridge = bridge,
        modemData = modem,
        sources = sources,
        problems = problems,
        updatedMs = 1L,
    )

    @Test
    fun `no status gives no problem`() {
        assertThat(problemsOf(null)).isEmpty()
    }

    @Test
    fun `problems keep their cause, time and action and read in part order`() {
        val list = problemsOf(
            status(
                problems = listOf(
                    MonitoringProblem(MonitoringPart.CHECKS, ProblemCause.PARTLY_FAILING, 5L, ProblemAction.RESTART_MONITORING),
                    MonitoringProblem(MonitoringPart.BRIDGE, ProblemCause.STOPPED, 9L, ProblemAction.RESTART_MONITORING),
                ),
            ),
        )
        assertThat(list.map { it.part }).containsExactly(MonitoringPart.BRIDGE, MonitoringPart.CHECKS).inOrder()
        assertThat(list.first()).isEqualTo(
            ProblemUi(MonitoringPart.BRIDGE, ProblemCause.STOPPED, 9L, ProblemAction.RESTART_MONITORING),
        )
    }

    @Test
    fun `a running bridge means root is granted`() {
        assertThat(accessOf(status(bridge = SourceState.LIVE), rootMissing = false, hook = null).root)
            .isEqualTo(RootAccess.GRANTED)
        assertThat(accessOf(status(bridge = SourceState.DEGRADED), rootMissing = false, hook = null).root)
            .isEqualTo(RootAccess.GRANTED)
    }

    @Test
    fun `a bridge that is off or unknown says nothing about root`() {
        assertThat(accessOf(status(bridge = SourceState.OFF), rootMissing = false, hook = null).root)
            .isEqualTo(RootAccess.NOT_KNOWN)
        assertThat(accessOf(null, rootMissing = false, hook = null).root).isEqualTo(RootAccess.NOT_KNOWN)
    }

    @Test
    fun `a missing root source or a root problem means root is not granted`() {
        assertThat(accessOf(status(), rootMissing = true, hook = null).root).isEqualTo(RootAccess.NOT_GRANTED)
        val problem = MonitoringProblem(MonitoringPart.ROOT, ProblemCause.NOT_GRANTED, 1L, ProblemAction.GRANT_ROOT)
        assertThat(accessOf(status(bridge = SourceState.NOT_AVAILABLE, problems = listOf(problem)), false, null).root)
            .isEqualTo(RootAccess.NOT_GRANTED)
    }

    @Test
    fun `the boot module is installed or not installed only when the feed has its source`() {
        fun boot(state: SourceState?) = accessOf(
            status(sources = listOfNotNull(state?.let { SourceHealth(SOURCE_BOOT_MODULE, it) })),
            rootMissing = false,
            hook = null,
        ).bootModule
        assertThat(boot(SourceState.LIVE)).isEqualTo(BootModuleAccess.INSTALLED)
        assertThat(boot(SourceState.OFF)).isEqualTo(BootModuleAccess.NOT_INSTALLED)
        assertThat(boot(null)).isEqualTo(BootModuleAccess.NOT_KNOWN)
        assertThat(boot(SourceState.UNKNOWN)).isEqualTo(BootModuleAccess.NOT_KNOWN)
    }

    @Test
    fun `lsposed reads the hook channel first, then the hook source, then nothing`() {
        val hookLive = status(sources = listOf(SourceHealth(SOURCE_HOOK, SourceState.LIVE)))
        val hookOff = status(sources = listOf(SourceHealth(SOURCE_HOOK, SourceState.OFF)))
        assertThat(accessOf(hookLive, false, HookState.LOADING).lsposed).isEqualTo(LsposedRowState.STARTING)
        assertThat(accessOf(hookLive, false, null).lsposed).isEqualTo(LsposedRowState.ACTIVE)
        assertThat(accessOf(hookOff, false, null).lsposed).isEqualTo(LsposedRowState.NOT_ACTIVE)
        assertThat(accessOf(status(), false, null).lsposed).isNull()
        assertThat(accessOf(null, false, null).lsposed).isNull()
    }

    @Test
    fun `the done count counts only the steps that are done`() {
        assertThat(AccessUi().doneCount).isEqualTo(0)
        assertThat(AccessUi(RootAccess.GRANTED, BootModuleAccess.INSTALLED, LsposedRowState.NOT_ACTIVE).doneCount)
            .isEqualTo(2)
        assertThat(AccessUi(RootAccess.GRANTED, BootModuleAccess.INSTALLED, LsposedRowState.ACTIVE).doneCount)
            .isEqualTo(3)
        assertThat(AccessUi(RootAccess.NOT_GRANTED, BootModuleAccess.NOT_KNOWN, LsposedRowState.STARTING).doneCount)
            .isEqualTo(0)
    }

    @Test
    fun `components map to the same parts as the health feed`() {
        assertThat(partOfSource("correlator")).isEqualTo(MonitoringPart.CORRELATOR)
        assertThat(partOfSource("diag_stream@0")).isEqualTo(MonitoringPart.MODEM_LOGS)
        assertThat(partOfSource("qdb")).isEqualTo(MonitoringPart.MODEM_LOGS)
        assertThat(partOfSource("qmi:1")).isEqualTo(MonitoringPart.MODEM_LINK)
        assertThat(partOfSource("recorder")).isEqualTo(MonitoringPart.STORE)
        assertThat(partOfSource("detector_scheduler")).isEqualTo(MonitoringPart.CHECKS)
        assertThat(partOfSource("analyzer:downgrade")).isEqualTo(MonitoringPart.CHECKS)
        assertThat(partOfSource("policy.reconcile")).isEqualTo(MonitoringPart.PROTECTION)
        assertThat(partOfSource("monitoring_service")).isEqualTo(MonitoringPart.SERVICE)
        // The saved data warning, the hook and the boot module have no source row.
        assertThat(partOfSource("recorder_pinned_data")).isNull()
        assertThat(partOfSource(SOURCE_HOOK)).isNull()
        assertThat(partOfSource(SOURCE_BOOT_MODULE)).isNull()
    }

    @Test
    fun `a part with several components reads its worst state`() {
        val parts = partsOf(
            status(
                sources = listOf(
                    SourceHealth("analyzer:a", SourceState.LIVE),
                    SourceHealth("analyzer:b", SourceState.OFF),
                    SourceHealth("analyzer:c", SourceState.DEGRADED),
                    SourceHealth("recorder", SourceState.LIVE),
                    SourceHealth("ring_buffer", SourceState.LIVE),
                    SourceHealth("qmi", SourceState.NOT_AVAILABLE),
                ),
            ),
        )
        assertThat(parts.first { it.part == MonitoringPart.CHECKS }.state).isEqualTo(SourceState.DEGRADED)
        assertThat(parts.first { it.part == MonitoringPart.STORE }.state).isEqualTo(SourceState.LIVE)
        assertThat(parts.first { it.part == MonitoringPart.MODEM_LINK }.state).isEqualTo(SourceState.NOT_AVAILABLE)
    }

    @Test
    fun `the bridge row reads the bridge state and the modem logs fall back to the modem data state`() {
        val parts = partsOf(status(bridge = SourceState.OFF, modem = SourceState.NOT_AVAILABLE))
        assertThat(parts.first { it.part == MonitoringPart.BRIDGE }.state).isEqualTo(SourceState.OFF)
        assertThat(parts.first { it.part == MonitoringPart.MODEM_LOGS }.state).isEqualTo(SourceState.NOT_AVAILABLE)
        assertThat(parts.map { it.part }).isInOrder()
    }

    @Test
    fun `an unknown status gives no part row`() {
        assertThat(partsOf(null)).isEmpty()
    }
}
