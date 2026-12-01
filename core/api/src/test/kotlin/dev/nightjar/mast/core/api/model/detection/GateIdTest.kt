package dev.nightjar.mast.core.api.model.detection

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class GateIdTest {

    private val expectedIds = mapOf(
        GateId.ATTACH_WINDOW to "attach_window",
        GateId.ROAMING_FOREIGN_PLMN to "roaming_foreign_plmn",
        GateId.TWO_G_NORMAL_HERE to "two_g_normal_here",
        GateId.COVERAGE_HOLE to "coverage_hole",
        GateId.SECOND_SIM_WITNESS to "second_sim_witness",
        GateId.ARRIVAL to "arrival",
        GateId.INFLIGHT_MARITIME to "inflight_maritime",
        GateId.HOME_NETWORK to "home_network",
        GateId.NOT_RECENT_LONG_DISCONNECT to "not_recent_long_disconnect",
        GateId.FAMILIAR_AREA to "familiar_area",
    )

    @Test
    fun gateListHoldsExactlyTheExpectedGates() {
        assertThat(GateId.entries).containsExactlyElementsIn(expectedIds.keys)
    }

    @Test
    fun eachGateHasItsLowerSnakeCaseId() {
        GateId.entries.forEach { gate ->
            assertThat(gate.id).isEqualTo(expectedIds.getValue(gate))
            assertThat(gate.id).matches("[a-z0-9]+(_[a-z0-9]+)*")
            assertThat(gate.id).isEqualTo(gate.name.lowercase())
        }
    }

    @Test
    fun eachGateSerialisesAsItsId() {
        val descriptor = GateId.serializer().descriptor
        GateId.entries.forEach { gate ->
            assertThat(descriptor.getElementName(gate.ordinal)).isEqualTo(gate.id)
        }
    }

    @Test
    fun fromIdFindsEachGateAndRejectsUnknownIds() {
        GateId.entries.forEach { gate -> assertThat(GateId.fromId(gate.id)).isEqualTo(gate) }
        assertThat(GateId.fromId("ATTACH_WINDOW")).isNull()
        assertThat(GateId.fromId("attachWindow")).isNull()
        assertThat(GateId.fromId("user_note")).isNull()
    }
}
