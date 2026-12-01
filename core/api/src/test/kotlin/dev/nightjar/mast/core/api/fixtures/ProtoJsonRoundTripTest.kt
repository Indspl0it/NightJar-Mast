package dev.nightjar.mast.core.api.fixtures

import com.google.common.truth.Truth.assertThat
import com.squareup.wire.Message
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NetworkTimeObserved
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.UrspUpdated
import okio.ByteString.Companion.toByteString
import org.junit.Test
import kotlin.test.assertFailsWith

class ProtoJsonRoundTripTest {

    /** Encodes [message] to one JSON line, parses the line and decodes it again. */
    private fun <M : Message<M, *>> roundTrip(type: Class<M>, message: M): Pair<String, M> {
        val line = FixtureJson.write(ProtoJson.encode(message))
        return line to ProtoJson.decode(type, FixtureJson.parse(line))
    }

    private fun <M : Message<M, *>> decodeLine(type: Class<M>, line: String): M =
        ProtoJson.decode(type, FixtureJson.parse(line))

    private fun nested(levels: Int): ProbeMessage {
        var message = ProbeMessage(signed = 1L)
        repeat(levels - 1) { message = ProbeMessage(child = message) }
        return message
    }

    @Test
    fun oneofMemberRoundTrips() {
        val event = NormalizedEvent(
            seq = 7L,
            sim = 1,
            network_time_observed = NetworkTimeObserved(tz_offset_quarter_hours = 22, delta_to_local_ms = -1_500L),
        )
        val (line, back) = roundTrip(NormalizedEvent::class.java, event)
        assertThat(line).contains("\"networkTimeObserved\":{")
        assertThat(back).isEqualTo(event)
    }

    @Test
    fun twoMembersOfOneOneofAreRefused() {
        val line = """{"seq":"1","networkTimeObserved":{},"genericEvent":{"type":"probe"}}"""
        assertFailsWith<ValueProblem> { decodeLine(NormalizedEvent::class.java, line) }
    }

    @Test
    fun emptyOneofMemberIsKept() {
        // A set member with only default fields is still set: the writer must not drop it.
        val event = NormalizedEvent(seq = 2L, network_time_observed = NetworkTimeObserved())
        val (line, back) = roundTrip(NormalizedEvent::class.java, event)
        assertThat(line).contains("\"networkTimeObserved\":{}")
        assertThat(back.network_time_observed).isEqualTo(NetworkTimeObserved())
    }

    @Test
    fun stringMapRoundTrips() {
        val event = NormalizedEvent(
            seq = 3L,
            generic_event = GenericEvent(type = "probe", fields = mapOf("b" to "2", "a" to "1", "empty" to "")),
        )
        val (line, back) = roundTrip(NormalizedEvent::class.java, event)
        val fields = (FixtureJson.parse(line) as FixtureValue.Obj).fields["genericEvent"]
            .let { (it as FixtureValue.Obj).fields["fields"] as FixtureValue.Obj }
        assertThat(fields.fields).containsExactly(
            "b", FixtureValue.Str("2"),
            "a", FixtureValue.Str("1"),
            "empty", FixtureValue.Str(""),
        )
        assertThat(back).isEqualTo(event)
    }

    @Test
    fun unsignedMapKeyIsWrittenUnsigned() {
        val probe = ProbeMessage(labels = mapOf(-1L to "top", 0L to "zero", 5L to "five"))
        val (line, back) = roundTrip(ProbeMessage::class.java, probe)
        assertThat(line).contains("\"18446744073709551615\":\"top\"")
        assertThat(line).doesNotContain("\"-1\"")
        assertThat(back).isEqualTo(probe)
    }

    @Test
    fun twoJsonKeysForOneMapKeyAreRefused() {
        assertFailsWith<ValueProblem> { decodeLine(ProbeMessage::class.java, """{"labels":{"1":"a","01":"b"}}""") }
    }

    @Test
    fun repeatedFieldsRoundTrip() {
        val event = NormalizedEvent(
            seq = 4L,
            ursp_updated = UrspUpdated(
                rule_count = 2,
                descriptors = listOf("first", "", "third"),
                source = UrspUpdated.UrspSource.URSP_SOURCE_NETWORK,
            ),
            raw_refs = listOf(1L, -1L, 0L),
        )
        val (line, back) = roundTrip(NormalizedEvent::class.java, event)
        assertThat(line).contains("\"rawRefs\":[\"1\",\"18446744073709551615\",\"0\"]")
        assertThat(line).contains("\"descriptors\":[\"first\",\"\",\"third\"]")
        assertThat(line).contains("\"source\":\"URSP_SOURCE_NETWORK\"")
        assertThat(back).isEqualTo(event)
    }

    @Test
    fun sixtyFourBitIntegersAreStrings() {
        val event = NormalizedEvent(seq = -1L, ts_elapsed_ns = Long.MIN_VALUE, ts_wall_ms = Long.MAX_VALUE)
        val (line, back) = roundTrip(NormalizedEvent::class.java, event)
        assertThat(line).contains("\"seq\":\"18446744073709551615\"")
        assertThat(line).contains("\"tsElapsedNs\":\"-9223372036854775808\"")
        assertThat(line).contains("\"tsWallMs\":\"9223372036854775807\"")
        assertThat(back).isEqualTo(event)
    }

    @Test
    fun sixtyFourBitIntegersAlsoReadFromNumbers() {
        val back = decodeLine(NormalizedEvent::class.java, """{"seq":18446744073709551615,"tsElapsedNs":-5}""")
        assertThat(back.seq).isEqualTo(-1L)
        assertThat(back.ts_elapsed_ns).isEqualTo(-5L)
    }

    @Test
    fun sixtyFourBitIntegersOutOfRangeAreRefused() {
        assertFailsWith<ValueProblem> { decodeLine(NormalizedEvent::class.java, """{"seq":"18446744073709551616"}""") }
        assertFailsWith<ValueProblem> { decodeLine(NormalizedEvent::class.java, """{"seq":"-1"}""") }
        assertFailsWith<ValueProblem> {
            decodeLine(NormalizedEvent::class.java, """{"tsElapsedNs":"9223372036854775808"}""")
        }
    }

    @Test
    fun nanAndInfinityRoundTripAsStrings() {
        val nan = ProbeMessage(ratio = Double.NaN, level = Float.NaN)
        val (nanLine, nanBack) = roundTrip(ProbeMessage::class.java, nan)
        assertThat(nanLine).isEqualTo("""{"ratio":"NaN","level":"NaN"}""")
        assertThat(nanBack.ratio.isNaN()).isTrue()
        assertThat(nanBack.level.isNaN()).isTrue()

        val infinite = ProbeMessage(ratio = Double.POSITIVE_INFINITY, level = Float.NEGATIVE_INFINITY)
        val (infLine, infBack) = roundTrip(ProbeMessage::class.java, infinite)
        assertThat(infLine).isEqualTo("""{"ratio":"Infinity","level":"-Infinity"}""")
        assertThat(infBack).isEqualTo(infinite)
    }

    @Test
    fun negativeZeroAndFractionsRoundTrip() {
        val probe = ProbeMessage(ratio = -0.0, level = 0.25f)
        val (_, back) = roundTrip(ProbeMessage::class.java, probe)
        assertThat(back).isEqualTo(probe)
        val small = ProbeMessage(ratio = 1.0E-300, level = 3.4E38f)
        assertThat(roundTrip(ProbeMessage::class.java, small).second).isEqualTo(small)
    }

    @Test
    fun floatOutOfRangeIsRefused() {
        assertFailsWith<ValueProblem> { decodeLine(ProbeMessage::class.java, """{"level":3.5e39}""") }
        assertFailsWith<ValueProblem> { decodeLine(ProbeMessage::class.java, """{"ratio":"nan"}""") }
    }

    @Test
    fun bytesRoundTripAsStandardBase64() {
        val probe = ProbeMessage(data = byteArrayOf(0xFB.toByte(), 0xFF.toByte()).toByteString())
        val (line, back) = roundTrip(ProbeMessage::class.java, probe)
        assertThat(line).isEqualTo("""{"data":"+/8="}""")
        assertThat(back).isEqualTo(probe)
    }

    @Test
    fun bytesAlsoReadFromUrlSafeBase64() {
        val back = decodeLine(ProbeMessage::class.java, """{"data":"-_8="}""")
        assertThat(back.data).isEqualTo(byteArrayOf(0xFB.toByte(), 0xFF.toByte()).toByteString())
    }

    @Test
    fun badBase64IsRefused() {
        assertFailsWith<ValueProblem> { decodeLine(ProbeMessage::class.java, """{"data":"not base64!"}""") }
    }

    @Test
    fun allBytesRoundTrip() {
        val probe = ProbeMessage(data = ByteArray(256) { it.toByte() }.toByteString(), big = 1L, signed = -1L)
        assertThat(roundTrip(ProbeMessage::class.java, probe).second).isEqualTo(probe)
    }

    @Test
    fun nestingUpToTheLimitRoundTrips() {
        val probe = nested(ProtoJson.MAX_DEPTH)
        assertThat(roundTrip(ProbeMessage::class.java, probe).second).isEqualTo(probe)
    }

    @Test
    fun nestingPastTheLimitIsRefused() {
        val tooDeep = nested(ProtoJson.MAX_DEPTH + 1)
        assertFailsWith<IllegalArgumentException> { ProtoJson.encode(tooDeep) }

        val line = "{\"child\":".repeat(ProtoJson.MAX_DEPTH) + "{}" + "}".repeat(ProtoJson.MAX_DEPTH)
        assertFailsWith<ValueProblem> { decodeLine(ProbeMessage::class.java, line) }
    }

    @Test
    fun unknownFieldAndFieldGivenTwiceAreRefused() {
        assertFailsWith<ValueProblem> { decodeLine(NormalizedEvent::class.java, """{"noSuchField":1}""") }
        assertFailsWith<ValueProblem> { decodeLine(NormalizedEvent::class.java, """{"seq":"1","seq_x":2}""") }
        assertFailsWith<ValueProblem> {
            decodeLine(NormalizedEvent::class.java, """{"tsWallMs":"1","ts_wall_ms":"2"}""")
        }
    }
}
