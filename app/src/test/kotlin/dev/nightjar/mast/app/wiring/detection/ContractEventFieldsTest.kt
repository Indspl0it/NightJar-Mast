package dev.nightjar.mast.app.wiring.detection

import com.google.common.truth.Truth.assertThat
import com.squareup.wire.WireEnum
import dev.nightjar.mast.core.api.analyzer.descriptor.EventTypeNames
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.detection.dsl.GuardType
import dev.nightjar.mast.detection.dsl.GuardValue
import dev.nightjar.mast.replay.pipeline.detection.ActivationInputsAssembler
import dev.nightjar.mast.replay.pipeline.detection.BaselineMetricNames
import dev.nightjar.mast.replay.pipeline.detection.ContractEventFields
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.ImsStatus
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SecurityState
import nightjar.contract.v1.Source
import org.junit.Test

/** A contract-style enum whose class name matches no value prefix, as a release build can give. */
private enum class Zq(override val value: Int) : WireEnum {
    PROCEDURE_UNSPECIFIED(0),
    PROCEDURE_ATTACH_REQUEST(1),
    PROCEDURE_AUTH_REJECT(2),
}

/** The contract field reader, the metric reader and the activation inputs. Synthetic values only. */
class ContractEventFieldsTest {

    private val fields = ContractEventFields()

    @Test
    fun `the schema knows every event type name`() {
        val schema = fields.schema(emptySet())
        EventTypeNames.ALL.forEach { assertThat(schema.isEventType(it)).isTrue() }
        assertThat(schema.isEventType("NoSuchEvent")).isFalse()
    }

    @Test
    fun `the schema types fields by their contract names`() {
        val schema = fields.schema(setOf("rejects_per_hour"))
        val tech = schema.eventFieldType("ImsStatus", listOf("tech")) as GuardType.Enum
        assertThat(tech.values).containsAtLeast("IWLAN", "LTE")
        assertThat(tech.values).doesNotContain("UNSPECIFIED")
        assertThat(schema.eventFieldType("ImsStatus", listOf("registered"))).isEqualTo(GuardType.Bool)
        assertThat(schema.eventFieldType("CellObserved", listOf("neighbour_count"))).isEqualTo(GuardType.Number)
        assertThat(schema.eventFieldType("CellObserved", listOf("operator_long"))).isEqualTo(GuardType.Text)
        // A repeated field is not readable.
        assertThat(schema.eventFieldType("UrspUpdated", listOf("descriptors"))).isNull()
        // A keyword field keeps its contract name.
        assertThat(schema.eventFieldType("IdentityRequested", listOf("protected"))).isEqualTo(GuardType.Bool)
        // The security state enum is the same type the guard functions use.
        assertThat(schema.eventFieldType("IdentityRequested", listOf("security_state"))).isEqualTo(GuardType.SECURITY_STATE)
        // Nested message fields have a dotted path.
        assertThat(schema.eventFieldType("CellObserved", listOf("cell", "mcc"))).isEqualTo(GuardType.Text)
        // A cell key message is a tower, the argument of homePlmn.
        assertThat(schema.eventFieldType("CellObserved", listOf("cell"))).isEqualTo(GuardType.Tower)
        assertThat(schema.isMetric("rejects_per_hour")).isTrue()
    }

    @Test
    fun `reading gives the value or unknown, never a guess`() {
        val identity = event().copy(
            identity_requested = IdentityRequested(
                identity_type = IdentityType.IDENTITY_TYPE_IMSI,
                protected_ = true,
                security_state = SecurityState.SECURITY_STATE_UNSPECIFIED,
            ),
        )
        assertThat(fields.read(identity, listOf("identity_type"))).isEqualTo(GuardValue.Constant("IMSI"))
        assertThat(fields.read(identity, listOf("protected"))).isEqualTo(GuardValue.of(true))
        assertThat(fields.read(identity, listOf("security_state"))).isEqualTo(GuardValue.Unknown)
        // An optional number that is not set.
        assertThat(fields.read(identity, listOf("suci_len"))).isEqualTo(GuardValue.Unknown)
        assertThat(fields.read(identity, listOf("no_such_field"))).isEqualTo(GuardValue.Unknown)
        assertThat(fields.read(identity, emptyList())).isEqualTo(GuardValue.Unknown)

        val cell = event().copy(
            cell_observed = CellObserved(
                cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256),
                serving = true,
                operator_long = "",
            ),
        )
        assertThat(fields.read(cell, listOf("cell", "mcc"))).isEqualTo(GuardValue.Text("001"))
        assertThat(fields.read(cell, listOf("cell", "cell_id"))).isEqualTo(GuardValue.Num(256.0))
        assertThat(fields.read(cell, listOf("serving"))).isEqualTo(GuardValue.of(true))
        // An empty text is not known; a message is not a value.
        assertThat(fields.read(cell, listOf("operator_long"))).isEqualTo(GuardValue.Unknown)
        assertThat(fields.read(cell, listOf("cell"))).isEqualTo(GuardValue.Unknown)

        val noCell = event().copy(cell_observed = CellObserved(serving = true))
        assertThat(fields.read(noCell, listOf("cell", "mcc"))).isEqualTo(GuardValue.Unknown)

        // An event with no body this app knows.
        assertThat(fields.read(event(), listOf("serving"))).isEqualTo(GuardValue.Unknown)

        val ims = event().copy(ims_status = ImsStatus(tech = ImsStatus.Tech.TECH_IWLAN))
        assertThat(fields.read(ims, listOf("tech"))).isEqualTo(GuardValue.Constant("IWLAN"))
        val unknownTech = event().copy(ims_status = ImsStatus(registered = true))
        assertThat(fields.read(unknownTech, listOf("tech"))).isEqualTo(GuardValue.Unknown)
    }

    @Test
    fun `enum prefixes follow the contract naming`() {
        assertThat(ContractEventFields.upperSnake("HandledBy")).isEqualTo("HANDLED_BY")
        assertThat(ContractEventFields.upperSnake("CipherAlg")).isEqualTo("CIPHER_ALG")
        assertThat(ContractEventFields.upperSnake("Command")).isEqualTo("COMMAND")
        assertThat(ContractEventFields.upperSnake("SmsCBMode")).isEqualTo("SMS_CB_MODE")
    }

    @Test
    fun `an enum prefix comes from the constant names, not from the class name that a release build changes`() {
        // The class name matches no value prefix, as after a release build that renames or drops the
        // inner class name. The short names of the descriptors must still be the values.
        val type = fields.enumTypeOf(Zq::class.java)

        assertThat(type?.values).containsExactly("ATTACH_REQUEST", "AUTH_REJECT").inOrder()
        assertThat(type?.name).isEqualTo("Zq")
        assertThat(fields.enumValueOf(Zq.PROCEDURE_AUTH_REJECT)).isEqualTo(GuardValue.Constant("AUTH_REJECT"))
        assertThat(fields.enumValueOf(Zq.PROCEDURE_UNSPECIFIED)).isEqualTo(GuardValue.Unknown)
    }

    @Test
    fun `the simple name of a nested enum in a release build gives the same prefix and name`() {
        // Without the inner class attribute, Class.simpleName of a nested enum is "Outer$Inner".
        val names = listOf("PROCEDURE_UNSPECIFIED", "PROCEDURE_ATTACH_REQUEST", "PROCEDURE_AUTH_REJECT")
        val releaseName = ContractEventFields.upperSnake("NasProcedureObserved\$Procedure") + "_"

        assertThat(ContractEventFields.prefixOfNames(names, zeroName = null, namePrefix = releaseName)).isEqualTo("PROCEDURE_")
        assertThat(ContractEventFields.prefixOfNames(names, zeroName = "PROCEDURE_UNSPECIFIED", namePrefix = releaseName))
            .isEqualTo("PROCEDURE_")
        assertThat(ContractEventFields.enumName(ImsStatus.Tech::class.java)).isEqualTo("Tech")
        assertThat(ContractEventFields.protoEnumPrefix(ImsStatus.Tech::class.java)).isEqualTo("TECH_")
    }

    @Test
    fun `an enum with no shared prefix keeps its names whole`() {
        assertThat(ContractEventFields.prefixOfNames(listOf("UNKNOWN", "ALPHA", "BETA"), zeroName = "UNKNOWN", namePrefix = "X_"))
            .isEmpty()
        assertThat(ContractEventFields.prefixOfNames(listOf("ONLY_ONE"), zeroName = null, namePrefix = null)).isEmpty()
        // The common start must end at an underscore and leave a name after it.
        assertThat(ContractEventFields.prefixOfNames(listOf("MODE_A", "MODE_AB"), zeroName = null, namePrefix = null))
            .isEqualTo("MODE_")
    }

    @Test
    fun `baseline metric names come from the metric lines only`() {
        val text = """
            id: baselines
            metrics:
              # A comment line - { id: not_this }
              - { id: rejects_per_hour, source: RejectReceived, unit: hour }
              - { id: crashes_per_week }
              - { id: Bad-Name, source: X }
        """.trimIndent()
        assertThat(BaselineMetricNames.parse(text)).containsExactly("rejects_per_hour", "crashes_per_week")
        assertThat(BaselineMetricNames.read { throw java.io.IOException("synthetic") }).isEmpty()
        val tooLarge = ByteArray(BaselineMetricNames.MAX_BYTES + 1) { 'a'.code.toByte() }
        assertThat(BaselineMetricNames.read { tooLarge.inputStream() }).isEmpty()
    }

    @Test
    fun `activation inputs take event types from descriptors and confidence from the registry`() {
        val assembler = ActivationInputsAssembler(emptyList())
        assertThat(assembler.providedEventTypes).isEmpty()
        val inputs = assembler.inputs(mapOf(CapabilityId("ctx.journal") to availability(AvailabilityStatus.AVAILABLE, AvailabilityConfidence.PROBED)))
        // A capability that no descriptor names gives no events, and no source is known.
        assertThat(inputs.providedEventTypes[CapabilityId("ctx.journal")]).isEmpty()
        assertThat(inputs.reachableConfidence).isEmpty()
    }

    private fun availability(status: AvailabilityStatus, confidence: AvailabilityConfidence) =
        Availability(status, MergeReasons.AVAILABLE, null, confidence)

    private fun event(): NormalizedEvent = NormalizedEvent(
        seq = 1,
        ts_elapsed_ns = 1_000_000,
        sim = 0,
        source = Source.SOURCE_QMI,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "qualcomm",
        ts_wall_ms = 1_700_000_000_000,
    )
}
