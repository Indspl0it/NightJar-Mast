package dev.nightjar.mast.detection.analyzers.support

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.detection.dsl.GuardType
import dev.nightjar.mast.detection.dsl.GuardValue
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.SecurityModeObserved
import org.junit.Test

class ContractFieldsTest {
    private val cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256)

    @Test
    fun `an enum field reads as its short constant name`() {
        val event = NormalizedEvent(
            rrc_event_observed = RrcEventObserved(
                kind = RrcEventObserved.Kind.KIND_CONNECTION_SETUP,
                net_type = NetType.NET_TYPE_LTE,
            ),
        )

        assertThat(ContractFields.read(event, listOf("kind"))).isEqualTo(GuardValue.Constant("CONNECTION_SETUP"))
        assertThat(ContractFields.read(event, listOf("net_type"))).isEqualTo(GuardValue.Constant("LTE"))
    }

    @Test
    fun `an unset optional field and an unspecified enum read as unknown`() {
        val event = NormalizedEvent(security_mode_observed = SecurityModeObserved())

        assertThat(ContractFields.read(event, listOf("aka_completed"))).isEqualTo(GuardValue.Unknown)
        assertThat(ContractFields.read(event, listOf("layer"))).isEqualTo(GuardValue.Unknown)
        // A plain proto3 bool has no unset value: it reads as false.
        assertThat(ContractFields.read(event, listOf("accepted"))).isEqualTo(GuardValue.Bool(false))
    }

    @Test
    fun `a nested field is read through its message, and a message itself is unknown`() {
        val event = NormalizedEvent(cell_observed = CellObserved(cell = cell, serving = true))

        assertThat(ContractFields.read(event, listOf("cell", "mcc"))).isEqualTo(GuardValue.Text("001"))
        assertThat(ContractFields.read(event, listOf("cell"))).isEqualTo(GuardValue.Unknown)
        assertThat(ContractFields.read(event, listOf("serving"))).isEqualTo(GuardValue.Bool(true))
    }

    @Test
    fun `a field of another event type, an unknown name and a too long path read as unknown`() {
        val event = NormalizedEvent(cell_observed = CellObserved(cell = cell, serving = true))

        assertThat(ContractFields.read(event, listOf("kind"))).isEqualTo(GuardValue.Unknown)
        assertThat(ContractFields.read(event, listOf("no_such_field"))).isEqualTo(GuardValue.Unknown)
        assertThat(ContractFields.read(event, listOf("cell", "mcc", "a", "b", "c"))).isEqualTo(GuardValue.Unknown)
        assertThat(ContractFields.read(NormalizedEvent(), listOf("serving"))).isEqualTo(GuardValue.Unknown)
    }

    @Test
    fun `the schema gives each field path its type`() {
        val rrc = ContractFields.schema.eventFieldType("RrcEventObserved", listOf("kind"))

        assertThat(rrc).isInstanceOf(GuardType.Enum::class.java)
        assertThat((rrc as GuardType.Enum).values).contains("UE_CAPABILITY_ENQUIRY")
        assertThat(rrc.values).doesNotContain("UNSPECIFIED")
        assertThat(ContractFields.schema.eventFieldType("CellObserved", listOf("cell"))).isEqualTo(GuardType.Tower)
        assertThat(ContractFields.schema.eventFieldType("CellObserved", listOf("cell", "pci")))
            .isEqualTo(GuardType.Number)
        assertThat(ContractFields.schema.eventFieldType("NetworkTimeObserved", listOf("delta_to_local_ms")))
            .isEqualTo(GuardType.Number)
        assertThat(ContractFields.schema.isEventType("SystemInfoObserved")).isTrue()
    }

    @Test
    fun `upper snake case splits words as the contract names enum constants`() {
        assertThat(ContractFields.upperSnake("Kind")).isEqualTo("KIND")
        assertThat(ContractFields.upperSnake("NetType")).isEqualTo("NET_TYPE")
        assertThat(ContractFields.upperSnake("CipherAlg")).isEqualTo("CIPHER_ALG")
    }
}
