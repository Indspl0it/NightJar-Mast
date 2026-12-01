package dev.nightjar.mast.core.api.event

import com.google.common.truth.Truth.assertThat
import com.squareup.wire.WireField
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

class EventTypeTest {

    /** The cases of the `body` field of the contract, in tag order: field name to tag. */
    private val bodyCases: List<Pair<String, Int>> = NormalizedEvent::class.java.declaredFields
        .mapNotNull { field ->
            val wire = field.getAnnotation(WireField::class.java) ?: return@mapNotNull null
            if (wire.oneofName != "body") return@mapNotNull null
            wire.declaredName.ifEmpty { field.name } to wire.tag
        }
        .sortedBy { it.second }

    private fun expectedConstantName(fieldName: String): String =
        if (fieldName == "generic_event") "GENERIC" else fieldName.uppercase()

    @Test
    fun theContractHasBodyCases() {
        // Guards the other tests: without this, a missing annotation would make them pass with no cases.
        assertThat(bodyCases).isNotEmpty()
        assertThat(bodyCases.map { it.first }).contains("generic_event")
    }

    @Test
    fun thereIsExactlyOneConstantPerBodyCaseInContractOrder() {
        val expected = bodyCases.map { expectedConstantName(it.first) }

        assertThat(EventType.entries.map { it.name }).containsExactlyElementsIn(expected).inOrder()
    }

    @Test
    fun ofReturnsTheConstantOfEachBodyCase() {
        for ((fieldName, tag) in bodyCases) {
            val event = NormalizedEvent.ADAPTER.decode(eventWithEmptyBody(tag))

            assertThat(EventType.of(event)?.name).isEqualTo(expectedConstantName(fieldName))
        }
    }

    @Test
    fun ofReturnsNullForAnEventWithoutBody() {
        assertThat(EventType.of(NormalizedEvent(seq = 1L, sim = 0))).isNull()
    }

    /** Encodes an event whose only field is an empty body message with the field number [tag]. */
    private fun eventWithEmptyBody(tag: Int): ByteArray {
        val lengthDelimited = 2
        return varint((tag shl 3) or lengthDelimited) + byteArrayOf(0)
    }

    private fun varint(value: Int): ByteArray {
        val out = ArrayList<Byte>()
        var rest = value
        while (rest >= 0x80) {
            out.add(((rest and 0x7F) or 0x80).toByte())
            rest = rest ushr 7
        }
        out.add(rest.toByte())
        return out.toByteArray()
    }
}
