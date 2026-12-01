package dev.nightjar.mast.app.wiring.capability

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.DegradedCapabilities
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.ProbeOutcome
import dev.nightjar.mast.dal.registry.capability.RuntimeProbe
import org.junit.Test

class BridgeHealthOverridesTest {
    private val registry = CapabilityRegistry()
    private val overrides = BridgeHealthOverrides(registry)

    private val logMeta = CapabilityId("obs.meta.rrc_nas")
    private val efsRead = CapabilityId("obs.efs.read")
    private val root = CapabilityId("sys.root")
    private val serving = CapabilityId("obs.cell.serving")

    private fun state(value: BridgeAvailabilityState) = BridgeAvailability(value)

    private fun ours(): Map<CapabilityId, RuntimeProbe> =
        registry.inputs.runtime.filterValues { it.probeId == BridgeHealthOverrides.PROBE_ID }

    @Test
    fun `no root marks root and every bridge-only capability, and nothing else`() {
        overrides.apply(state(BridgeAvailabilityState.NO_ROOT))

        val expected = CapabilityCatalog.entries
            .filter { it.id == root || DegradedCapabilities.bridgeOnly(it) }
            .map { it.id }
        assertThat(ours().keys).containsExactlyElementsIn(expected)
        assertThat(overrides.overridden).containsExactlyElementsIn(expected)
        assertThat(ours().values.map { it.outcome }.distinct())
            .containsExactly(ProbeOutcome.Failed(BridgeHealthOverrides.NO_ROOT_REASON))
        assertThat(registry[logMeta]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(registry[logMeta]?.availability?.reasonKey).isEqualTo(BridgeHealthOverrides.NO_ROOT_REASON)
        assertThat(serving in ours()).isFalse()
        assertThat(overrides.skipped).isEqualTo(0)
    }

    @Test
    fun `no DIAG marks the DIAG capabilities only`() {
        overrides.apply(state(BridgeAvailabilityState.NO_DIAG))

        assertThat(ours().keys).contains(logMeta)
        assertThat(ours().keys).containsNoneOf(efsRead, root, serving)
        assertThat(registry[logMeta]?.availability?.reasonKey).isEqualTo(BridgeHealthOverrides.NO_DIAG_REASON)
    }

    @Test
    fun `states other than no root and no DIAG mark nothing`() {
        for (value in BridgeAvailabilityState.entries) {
            if (value == BridgeAvailabilityState.NO_ROOT || value == BridgeAvailabilityState.NO_DIAG) continue
            overrides.apply(state(value))
            assertThat(ours()).isEmpty()
            assertThat(BridgeHealthOverrides.reasonFor(value)).isNull()
        }
    }

    @Test
    fun `recovery removes every mark`() {
        overrides.apply(state(BridgeAvailabilityState.NO_ROOT))
        overrides.apply(state(BridgeAvailabilityState.UP))

        assertThat(ours()).isEmpty()
        assertThat(overrides.overridden).isEmpty()
        assertThat(registry.inputs.runtime).isEmpty()
    }

    @Test
    fun `a probe of another part is put back when the mark ends`() {
        val other = RuntimeProbe("capability_probe_root", ProbeOutcome.Passed)
        registry.setRuntimeProbe(root, other)

        overrides.apply(state(BridgeAvailabilityState.NO_ROOT))
        assertThat(registry.inputs.runtime[root]?.probeId).isEqualTo(BridgeHealthOverrides.PROBE_ID)

        overrides.apply(state(BridgeAvailabilityState.UP))
        assertThat(registry.inputs.runtime[root]).isEqualTo(other)
    }

    @Test
    fun `a probe that another part sets over the mark is never removed`() {
        overrides.apply(state(BridgeAvailabilityState.NO_ROOT))
        val newer = RuntimeProbe("capability_probe_root", ProbeOutcome.Passed)
        registry.setRuntimeProbe(root, newer)

        // The no-root state stays: the mark goes back over the newer probe and remembers it.
        overrides.apply(state(BridgeAvailabilityState.NO_ROOT).copy(reason = "no_root"))
        assertThat(registry.inputs.runtime[root]?.probeId).isEqualTo(BridgeHealthOverrides.PROBE_ID)

        overrides.apply(state(BridgeAvailabilityState.UP))
        assertThat(registry.inputs.runtime[root]).isEqualTo(newer)
    }

    @Test
    fun `a probe set over the mark while it ends is kept`() {
        overrides.apply(state(BridgeAvailabilityState.NO_ROOT))
        val newer = RuntimeProbe("capability_probe_root", ProbeOutcome.Passed)
        registry.setRuntimeProbe(root, newer)

        overrides.apply(state(BridgeAvailabilityState.DOWN))
        assertThat(registry.inputs.runtime[root]).isEqualTo(newer)
        assertThat(ours()).isEmpty()
    }

    @Test
    fun `changing from no DIAG to no root moves the marks and the reason`() {
        overrides.apply(state(BridgeAvailabilityState.NO_DIAG))
        overrides.apply(state(BridgeAvailabilityState.NO_ROOT))

        assertThat(ours().keys).contains(root)
        assertThat(registry[logMeta]?.availability?.reasonKey).isEqualTo(BridgeHealthOverrides.NO_ROOT_REASON)

        overrides.apply(state(BridgeAvailabilityState.NO_DIAG))
        assertThat(ours().keys).doesNotContain(root)
        assertThat(registry[logMeta]?.availability?.reasonKey).isEqualTo(BridgeHealthOverrides.NO_DIAG_REASON)
    }

    @Test
    fun `applying the same state again changes nothing`() {
        overrides.apply(state(BridgeAvailabilityState.NO_ROOT))
        val first = registry.inputs
        overrides.apply(state(BridgeAvailabilityState.NO_ROOT))
        assertThat(registry.inputs).isEqualTo(first)
    }
}
