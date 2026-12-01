package dev.nightjar.mast.app.wiring.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.DiagPresence
import dev.nightjar.mast.core.api.read.SourceState
import org.junit.Test

class BridgeHealthSourcesTest {

    @Test
    fun onlyAnUpOrNoDiagBridgeIsLive() {
        val live = BridgeAvailabilityState.entries.filter {
            BridgeHealthSources.bridge(BridgeAvailability(it)).state == SourceState.LIVE
        }

        assertThat(live).containsExactly(BridgeAvailabilityState.UP, BridgeAvailabilityState.NO_DIAG)
    }

    @Test
    fun modemDataIsLiveUnlessTheDiagServiceIsProvenAbsent() {
        val up = BridgeAvailabilityState.UP

        assertThat(BridgeHealthSources.modemData(BridgeAvailability(up, diag = DiagPresence.PRESENT)).state)
            .isEqualTo(SourceState.LIVE)
        assertThat(BridgeHealthSources.modemData(BridgeAvailability(up, diag = DiagPresence.UNKNOWN)).state)
            .isEqualTo(SourceState.UNKNOWN)
        assertThat(BridgeHealthSources.modemData(BridgeAvailability(up, diag = DiagPresence.ABSENT)).state)
            .isEqualTo(SourceState.NOT_AVAILABLE)
        // A probe with no answer is not a fault: the service is not proven absent, so the data stays live.
        val noAnswer = BridgeHealthSources.modemData(BridgeAvailability(up, diag = DiagPresence.NO_ANSWER))
        assertThat(noAnswer.state).isEqualTo(SourceState.LIVE)
        assertThat(noAnswer.reasonKey).isNull()
        for (state in BridgeAvailabilityState.entries.filter { it != up }) {
            val diag = DiagPresence.PRESENT
            assertThat(BridgeHealthSources.modemData(BridgeAvailability(state, diag = diag)).state)
                .isNotEqualTo(SourceState.LIVE)
        }
    }

    @Test
    fun anUnknownBridgeReadsUnknownWithAReason() {
        val health = BridgeHealthSources.bridge(BridgeAvailability.INITIAL)

        assertThat(health.state).isEqualTo(SourceState.UNKNOWN)
        assertThat(health.reasonKey).isEqualTo(BridgeHealthSources.REASON_BRIDGE_UNKNOWN)
    }
}
