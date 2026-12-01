package dev.nightjar.mast.oem.oplus.keylog

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.FakeBsBlocked
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PagingObserved
import nightjar.contract.v1.Source
import org.junit.Test

class KeyLogEventTranslatorTest {
    private val profileTypes = KeyLogTypes.fromProfile(mapOf("fake_bs_blocked" to 70L, "frequent_paging" to 141L))

    @Test
    fun `recorded type 70 payload publishes a blocked fake base station with its arfcn`() {
        val translator = KeyLogEventTranslator(profileTypes)

        val out = translator.translate(RecordedPayloads.fakeBsBlocked)

        assertThat(out).hasSize(1)
        val event = out.single()
        assertThat(event.fake_bs_blocked)
            .isEqualTo(FakeBsBlocked(net_type = NetType.NET_TYPE_UNSPECIFIED, arfcn = 1850))
        assertThat(event.source).isEqualTo(Source.SOURCE_OKL)
        assertThat(event.confidence).isEqualTo(Confidence.CONFIDENCE_HIGH)
        assertThat(event.backend).isEqualTo("oplus")
        assertThat(event.sim).isEqualTo(0)
        assertThat(event.seq).isEqualTo(RecordedPayloads.fakeBsBlocked.seq)
        assertThat(event.ts_elapsed_ns).isEqualTo(RecordedPayloads.fakeBsBlocked.ts_elapsed_ns)
        assertThat(event.ts_wall_ms).isEqualTo(RecordedPayloads.fakeBsBlocked.ts_wall_ms)
    }

    @Test
    fun `recorded type 141 payload publishes frequent paging on the non-data sim`() {
        val translator = KeyLogEventTranslator(profileTypes)

        val event = translator.translate(RecordedPayloads.frequentPaging).single()

        val paging = event.paging_observed
        assertThat(paging).isNotNull()
        assertThat(paging?.no_dds).isTrue()
        assertThat(paging?.matched_self).isTrue()
        assertThat(paging?.followed_by).isEqualTo(PagingObserved.FollowedBy.FOLLOWED_BY_NONE)
        assertThat(event.source).isEqualTo(Source.SOURCE_OKL)
        assertThat(event.confidence).isEqualTo(Confidence.CONFIDENCE_HIGH)
        assertThat(event.backend).isEqualTo("oplus")
        assertThat(event.sim).isEqualTo(1)
    }

    @Test
    fun `type numbers come from the profile, not from the app`() {
        val swappedTypes = KeyLogTypes.fromProfile(mapOf("fake_bs_blocked" to 141L, "frequent_paging" to 70L))
        val swapped = KeyLogEventTranslator(swappedTypes)

        assertThat(swapped.translate(RecordedPayloads.fakeBsBlocked).single().paging_observed).isNotNull()
        val fromPagingType = swapped.translate(RecordedPayloads.frequentPaging).single()
        assertThat(fromPagingType.fake_bs_blocked?.arfcn).isEqualTo(4)

        val other = KeyLogEventTranslator(KeyLogTypes.fromProfile(mapOf("fake_bs_blocked" to 12L)))
        assertThat(other.translate(RecordedPayloads.fakeBsBlocked)).isEmpty()
        val fromType12 = other.translate(RecordedPayloads.withType(12, errcode = 99)).single()
        assertThat(fromType12.fake_bs_blocked?.arfcn).isEqualTo(99)
    }

    @Test
    fun `a type the profile does not name gives no event and is counted`() {
        val translator = KeyLogEventTranslator(profileTypes)

        assertThat(translator.translate(RecordedPayloads.withType(5, errcode = 1))).isEmpty()
        assertThat(translator.translate(RecordedPayloads.withType(Int.MAX_VALUE, errcode = 1))).isEmpty()

        assertThat(translator.unknownTypeCount).isEqualTo(2)
    }

    @Test
    fun `a profile without key-log types publishes nothing`() {
        val translator = KeyLogEventTranslator(KeyLogTypes.fromProfile(null))

        assertThat(translator.translate(RecordedPayloads.fakeBsBlocked)).isEmpty()
        assertThat(translator.translate(RecordedPayloads.frequentPaging)).isEmpty()
        assertThat(translator.unknownTypeCount).isEqualTo(2)
    }

    @Test
    fun `events the hook already normalized pass only when the profile names their kind`() {
        val all = KeyLogEventTranslator(profileTypes)
        val onlyFake = KeyLogEventTranslator(KeyLogTypes.fromProfile(mapOf("fake_bs_blocked" to 70L)))

        assertThat(all.translate(RecordedPayloads.hookFakeBsBlocked).single().fake_bs_blocked?.arfcn).isEqualTo(62)
        assertThat(all.translate(RecordedPayloads.hookFrequentPaging).single().paging_observed?.no_dds).isTrue()

        assertThat(onlyFake.translate(RecordedPayloads.hookFakeBsBlocked)).hasSize(1)
        assertThat(onlyFake.translate(RecordedPayloads.hookFrequentPaging)).isEmpty()
        assertThat(onlyFake.notNamedCount).isEqualTo(1)
    }

    @Test
    fun `normalized hook events are stamped with key-log source values`() {
        val translator = KeyLogEventTranslator(profileTypes)
        val lowered = RecordedPayloads.hookFakeBsBlocked
            .copy(confidence = Confidence.CONFIDENCE_LOW, backend = "", sim = 42)

        val event = translator.translate(lowered).single()

        assertThat(event.confidence).isEqualTo(Confidence.CONFIDENCE_HIGH)
        assertThat(event.backend).isEqualTo("oplus")
        assertThat(event.sim).isEqualTo(-1)
    }

    @Test
    fun `other generic key-log events pass unchanged apart from the stamp`() {
        val translator = KeyLogEventTranslator(profileTypes)

        val event = translator.translate(RecordedPayloads.hookRaw141Fields).single()

        assertThat(event.generic_event).isEqualTo(RecordedPayloads.hookRaw141Fields.generic_event)
        assertThat(event.backend).isEqualTo("oplus")
    }

    @Test
    fun `events from other sources or with other bodies are dropped and counted`() {
        val translator = KeyLogEventTranslator(profileTypes)
        val otherSource = RecordedPayloads.hookFakeBsBlocked.copy(source = Source.SOURCE_HAL3)
        val otherBody = NormalizedEvent(source = Source.SOURCE_OKL, net_type_changed = NetTypeChanged())
        val noBody = NormalizedEvent(source = Source.SOURCE_OKL)
        val pagingWithoutNoDds = NormalizedEvent(source = Source.SOURCE_OKL, paging_observed = PagingObserved())

        assertThat(translator.translate(otherSource)).isEmpty()
        assertThat(translator.translate(otherBody)).isEmpty()
        assertThat(translator.translate(noBody)).isEmpty()
        assertThat(translator.translate(pagingWithoutNoDds)).isEmpty()

        assertThat(translator.foreignCount).isEqualTo(4)
    }

    @Test
    fun `negative and boundary errcodes are kept as the reported arfcn`() {
        val translator = KeyLogEventTranslator(profileTypes)

        val negative = translator.translate(RecordedPayloads.withType(70, errcode = -1)).single()
        val highest = translator.translate(RecordedPayloads.withType(70, errcode = Int.MAX_VALUE)).single()

        assertThat(negative.fake_bs_blocked?.arfcn).isEqualTo(-1)
        assertThat(highest.fake_bs_blocked?.arfcn).isEqualTo(Int.MAX_VALUE)
    }

    @Test
    fun `the stream keeps input order and skips dropped events`() = runTest {
        val translator = KeyLogEventTranslator(profileTypes)
        val input = flowOf(
            RecordedPayloads.fakeBsBlocked,
            RecordedPayloads.withType(5, errcode = 1),
            RecordedPayloads.frequentPaging,
        )

        translator.translate(input).test {
            assertThat(awaitItem().fake_bs_blocked).isNotNull()
            assertThat(awaitItem().paging_observed).isNotNull()
            awaitComplete()
        }
    }
}

/**
 * Key-log payloads in the shape the LSPosed hook records them. The values are synthetic: no real
 * cell, SIM or device identifier.
 */
internal object RecordedPayloads {
    private const val ELAPSED = 81_234_567_890L
    private const val WALL = 1_700_000_000_000L

    val fakeBsBlocked: NormalizedEvent = raw(type = 70, errcode = 1850, packed = 3, sim = 0, seq = ELAPSED)

    val frequentPaging: NormalizedEvent = raw(type = 141, errcode = 4, packed = 13, sim = 1, seq = ELAPSED + 10)

    val hookFakeBsBlocked: NormalizedEvent = NormalizedEvent(
        seq = ELAPSED + 20,
        ts_elapsed_ns = ELAPSED + 20,
        sim = 0,
        source = Source.SOURCE_OKL,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "oplus",
        ts_wall_ms = WALL,
        fake_bs_blocked = FakeBsBlocked(net_type = NetType.NET_TYPE_UNSPECIFIED, arfcn = 62),
    )

    val hookFrequentPaging: NormalizedEvent = NormalizedEvent(
        seq = ELAPSED + 30,
        ts_elapsed_ns = ELAPSED + 30,
        sim = 1,
        source = Source.SOURCE_OKL,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "oplus",
        ts_wall_ms = WALL,
        paging_observed = PagingObserved(
            net_type = NetType.NET_TYPE_UNSPECIFIED,
            matched_self = true,
            followed_by = PagingObserved.FollowedBy.FOLLOWED_BY_NONE,
            no_dds = true,
        ),
    )

    val hookRaw141Fields: NormalizedEvent = NormalizedEvent(
        seq = ELAPSED + 31,
        ts_elapsed_ns = ELAPSED + 30,
        sim = 1,
        source = Source.SOURCE_OKL,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "oplus",
        ts_wall_ms = WALL,
        generic_event = GenericEvent(
            type = "oplus_keylog",
            fields = mapOf("oplus.keylog.141" to "4", "packed_slot_and_network_type" to "13", "is_message" to "0"),
        ),
    )

    fun withType(type: Int, errcode: Int): NormalizedEvent =
        raw(type = type, errcode = errcode, packed = 3, sim = 0, seq = ELAPSED + 40)

    private fun raw(type: Int, errcode: Int, packed: Int, sim: Int, seq: Long): NormalizedEvent = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = seq,
        sim = sim,
        source = Source.SOURCE_OKL,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "oplus",
        ts_wall_ms = WALL,
        generic_event = GenericEvent(
            type = "oplus_keylog",
            fields = mapOf(
                "type" to type.toString(),
                "errcode" to errcode.toString(),
                "packed_slot_and_network_type" to packed.toString(),
                "is_message" to "0",
            ),
        ),
    )
}
