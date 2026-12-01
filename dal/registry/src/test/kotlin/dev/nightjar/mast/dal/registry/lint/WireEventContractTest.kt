package dev.nightjar.mast.dal.registry.lint

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class WireEventContractTest {

    @Test
    fun readsTheBodyTypesOfTheNormalizedEvent() {
        // Guards the other checks: lost annotations would give an empty contract and reject every map.
        assertThat(WireEventContract.bodyTypes).containsAtLeast("CellObserved", "RegistrationState", "GenericEvent")
    }

    @Test
    fun readsTheProtoFieldNamesOfABodyType() {
        assertThat(WireEventContract.fieldsOf("RegistrationState")).containsExactly(
            "state",
            "net_type",
            "plmn_mcc",
            "plmn_mnc",
            "roaming",
            "sim_present",
            "data_registered",
            "duration_in_prev_ms",
            "detach_cause",
        )
        assertThat(WireEventContract.fieldsOf("GenericEvent")).containsExactly("type", "fields")
    }

    @Test
    fun readsTheValueNamesOfEnumFields() {
        assertThat(WireEventContract.enumValuesOf("RegistrationState", "net_type"))
            .containsAtLeast("NET_TYPE_UNSPECIFIED", "NET_TYPE_NR_SA")
        assertThat(WireEventContract.enumValuesOf("RegistrationState", "state"))
            .containsAtLeast("STATE_UNSPECIFIED", "STATE_REGISTERED_HOME", "STATE_DISCONNECTED")
    }

    @Test
    fun fieldsThatAreNotEnumsHaveNoValueNames() {
        assertThat(WireEventContract.enumValuesOf("RegistrationState", "roaming")).isNull()
        assertThat(WireEventContract.enumValuesOf("RegistrationState", "plmn_mcc")).isNull()
        assertThat(WireEventContract.enumValuesOf("RegistrationState", "no_such_field")).isNull()
        assertThat(WireEventContract.enumValuesOf("NoSuchBody", "state")).isNull()
    }

    @Test
    fun namesThatAreNotBodyTypesAreUnknown() {
        assertThat(WireEventContract.fieldsOf("NormalizedEvent")).isNull()
        assertThat(WireEventContract.fieldsOf("CellKey")).isNull()
        assertThat(WireEventContract.fieldsOf("registrationstate")).isNull()
        assertThat(WireEventContract.fieldsOf("")).isNull()
    }

    @Test
    fun fixedContractCopiesItsInput() {
        val fields = mutableSetOf("a")
        val enumValues = mutableSetOf("V_A")
        val contract = EventContract.of(mapOf("Body" to fields), mapOf("Body.a" to enumValues))
        fields += "b"
        enumValues += "V_B"

        assertThat(contract.fieldsOf("Body")).containsExactly("a")
        assertThat(contract.fieldsOf("Other")).isNull()
        assertThat(contract.enumValuesOf("Body", "a")).containsExactly("V_A")
        assertThat(contract.enumValuesOf("Body", "b")).isNull()
    }
}
