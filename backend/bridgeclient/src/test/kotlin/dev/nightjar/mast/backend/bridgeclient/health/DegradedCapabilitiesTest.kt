package dev.nightjar.mast.backend.bridgeclient.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import nightjar.contract.v1.ProbeReport
import org.junit.Test

class DegradedCapabilitiesTest {

    private val catalog = CapabilityCatalog.entries

    private fun state(s: BridgeAvailabilityState) = BridgeAvailability(s)

    @Test
    fun noRootBlocksRootAndEveryBridgeOnlyCapability() {
        val overrides = DegradedCapabilities.overrides(state(BridgeAvailabilityState.NO_ROOT), catalog)

        assertThat(overrides.keys).contains(CapabilityId("sys.root"))
        assertThat(overrides.keys).containsAtLeast(
            CapabilityId("obs.raw.diag"),
            CapabilityId("obs.efs.read"),
            CapabilityId("obs.qmi.console"),
            CapabilityId("ctl.diag.mask"),
        )
        // Framework capabilities stay as they are.
        assertThat(overrides.keys).doesNotContain(CapabilityId("sys.notifications"))
        assertThat(overrides.values.map { it.status }.toSet()).containsExactly(AvailabilityStatus.UNAVAILABLE)
        assertThat(overrides.values.map { it.reasonKey }.toSet()).containsExactly(BridgeAvailabilityReasons.NO_ROOT)
        assertThat(overrides.values.map { it.requiredLevel }.toSet()).containsExactly(null)
    }

    @Test
    fun noDiagBlocksTheDiagCapabilitiesAndKeepsQmiAndEfs() {
        val overrides = DegradedCapabilities.overrides(state(BridgeAvailabilityState.NO_DIAG), catalog)

        assertThat(overrides.keys).containsAtLeast(
            CapabilityId("obs.raw.diag"),
            CapabilityId("ctl.diag.mask"),
            CapabilityId("data.f3_map"),
            CapabilityId("obs.nas.reject"),
            CapabilityId("obs.rrc.redirect"),
        )
        assertThat(overrides.keys).containsNoneOf(
            CapabilityId("obs.efs.read"),
            CapabilityId("obs.qmi.console"),
            CapabilityId("ctl.nv.write"),
            CapabilityId("ctl.qmi.write"),
            CapabilityId("sys.root"),
        )
        assertThat(overrides.values.map { it.reasonKey }.toSet()).containsExactly(BridgeAvailabilityReasons.NO_DIAG)
    }

    @Test
    fun everyDiagIdIsInTheCatalog() {
        val ids = catalog.map { it.id }.toSet()

        assertThat(ids).containsAtLeastElementsIn(DegradedCapabilities.DIAG_IDS)
        assertThat(ids).contains(DegradedCapabilities.ROOT)
    }

    @Test
    fun otherStatesChangeNothing() {
        val others = BridgeAvailabilityState.entries - setOf(BridgeAvailabilityState.NO_ROOT, BridgeAvailabilityState.NO_DIAG)
        for (s in others) {
            assertThat(DegradedCapabilities.overrides(state(s), catalog)).isEmpty()
        }
    }

    @Test
    fun anEmptyCatalogGivesNoOverrides() {
        assertThat(DegradedCapabilities.overrides(state(BridgeAvailabilityState.NO_ROOT), emptyList())).isEmpty()
    }

    @Test
    fun diagDetectionReadsTheProbeReport() {
        assertThat(DiagDetection.presenceOf(null)).isEqualTo(DiagPresence.UNKNOWN)
        assertThat(DiagDetection.presenceOf(ProbeReport())).isEqualTo(DiagPresence.ABSENT)
        assertThat(DiagDetection.presenceOf(ProbeReport(diag_reachable = true))).isEqualTo(DiagPresence.PRESENT)
        assertThat(
            DiagDetection.presenceOf(
                ProbeReport(qrtr_services = listOf(ProbeReport.QrtrService(service = DiagDetection.DIAG_QRTR_SERVICE))),
            ),
        ).isEqualTo(DiagPresence.PRESENT)
        assertThat(
            DiagDetection.presenceOf(ProbeReport(qrtr_services = listOf(ProbeReport.QrtrService(service = 3)))),
        ).isEqualTo(DiagPresence.ABSENT)
    }

    @Test
    fun fromConnectionMapsEveryClientState() {
        val expected = mapOf(
            BridgeState.UNKNOWN to BridgeAvailabilityState.CONNECTING,
            BridgeState.CONNECTING to BridgeAvailabilityState.CONNECTING,
            BridgeState.UP to BridgeAvailabilityState.UP,
            BridgeState.DOWN to BridgeAvailabilityState.DOWN,
            BridgeState.REFUSED to BridgeAvailabilityState.REFUSED,
            BridgeState.STOPPED to BridgeAvailabilityState.STOPPED,
        )
        for ((client, mapped) in expected) {
            val a = BridgeAvailability.fromConnection(BridgeHealth(client, reason = "r"), DiagPresence.UNKNOWN)
            assertThat(a.state).isEqualTo(mapped)
            assertThat(a.rootCheck).isEqualTo(RootCheck.GRANTED)
        }
        val noDiag = BridgeAvailability.fromConnection(BridgeHealth(BridgeState.UP, sessionId = 1L), DiagPresence.ABSENT)
        assertThat(noDiag.state).isEqualTo(BridgeAvailabilityState.NO_DIAG)
        assertThat(noDiag.reason).isEqualTo(BridgeAvailabilityReasons.NO_DIAG)
        // DIAG absence matters only while the bridge is up.
        val down = BridgeAvailability.fromConnection(BridgeHealth(BridgeState.DOWN, reason = "socket_closed"), DiagPresence.ABSENT)
        assertThat(down.state).isEqualTo(BridgeAvailabilityState.DOWN)
        assertThat(down.reason).isEqualTo("socket_closed")
    }
}
