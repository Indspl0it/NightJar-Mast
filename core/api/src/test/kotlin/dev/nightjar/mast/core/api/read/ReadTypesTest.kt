package dev.nightjar.mast.core.api.read

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NetType
import org.junit.Test
import java.time.LocalDate
import kotlin.test.assertFailsWith

class ReadTypesTest {

    @Test
    fun timeSpanIncludesTheStartAndNotTheEnd() {
        val span = TimeSpan(startMs = 100, endMs = 200)
        assertThat(span.durationMs).isEqualTo(100)
        assertThat(100L in span).isTrue()
        assertThat(199L in span).isTrue()
        assertThat(200L in span).isFalse()
        assertThat(99L in span).isFalse()
    }

    @Test
    fun anEmptyTimeSpanContainsNoTime() {
        val span = TimeSpan(startMs = 100, endMs = 100)
        assertThat(span.durationMs).isEqualTo(0)
        assertThat(100L in span).isFalse()
    }

    @Test
    fun timeSpansOverlapOnlyWhenTheyShareTime() {
        val span = TimeSpan(10, 20)
        assertThat(span.overlaps(TimeSpan(15, 25))).isTrue()
        assertThat(span.overlaps(TimeSpan(0, 30))).isTrue()
        assertThat(span.overlaps(TimeSpan(20, 30))).isFalse()
        assertThat(span.overlaps(TimeSpan(0, 10))).isFalse()
        assertThat(span.overlaps(TimeSpan(15, 15))).isFalse()
        assertThat(TimeSpan(15, 15).overlaps(span)).isFalse()
    }

    @Test
    fun timeSpanRejectsBadEnds() {
        assertFailsWith<IllegalArgumentException> { TimeSpan(startMs = -1, endMs = 10) }
        assertFailsWith<IllegalArgumentException> { TimeSpan(startMs = 10, endMs = 9) }
    }

    @Test
    fun timeSpanAtTheLargestEndDoesNotOverflow() {
        val span = TimeSpan(startMs = 0, endMs = Long.MAX_VALUE)
        assertThat(span.durationMs).isEqualTo(Long.MAX_VALUE)
    }

    @Test
    fun towerRefNeedsACanonicalKeyAndNoBlankNames() {
        assertThat(testTower().cellKey).isEqualTo(TEST_CELL_KEY)
        assertFailsWith<IllegalArgumentException> { testTower(cellKey = "NET_TYPE_LTE:001-01:1:256") }
        assertFailsWith<IllegalArgumentException> { testTower(placeName = " ") }
        assertFailsWith<IllegalArgumentException> {
            TowerRef(TEST_CELL_KEY, NetType.NET_TYPE_GSM, state = TowerState.NEW)
        }
        assertFailsWith<IllegalArgumentException> {
            TowerRef(TEST_CELL_KEY, NetType.NET_TYPE_NONE, state = TowerState.NEW)
        }
        val nr = "nr:001-01:1:256"
        assertThat(TowerRef(nr, NetType.NET_TYPE_NR_SA, state = TowerState.NEW).cellKey).isEqualTo(nr)
        assertThat(TowerRef(nr, NetType.NET_TYPE_NR_NSA, state = TowerState.NEW).cellKey).isEqualTo(nr)
        assertThat(TowerRef("lte:local:1650:412", NetType.NET_TYPE_LTE).state).isNull()
        assertThat(TowerRef(nr, NetType.NET_TYPE_NR_SA, state = TowerState.SUSPECT).state)
            .isEqualTo(TowerState.SUSPECT)
        assertFailsWith<IllegalArgumentException> {
            TowerRef(TEST_CELL_KEY, NetType.NET_TYPE_LTE, localityName = "", state = TowerState.NEW)
        }
    }

    @Test
    fun simStatusBelongsToOneSim() {
        assertThat(testSimStatus().sim).isEqualTo(SIM0)
        assertFailsWith<IllegalArgumentException> { testSimStatus(sim = SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> {
            SimStatus(SIM0, carrierName = "", netType = NetType.NET_TYPE_LTE, encrypted = true, inService = true)
        }
    }

    @Test
    fun simStatusAllowsUnknownEncryption() {
        val status = SimStatus(SIM0, netType = NetType.NET_TYPE_NONE, encrypted = null, inService = false)
        assertThat(status.encrypted).isNull()
        val unknownType = SimStatus(SIM0, netType = null, encrypted = null, inService = false)
        assertThat(unknownType.netType).isNull()
    }

    @Test
    fun anUnknownNetworkTypeIsNullNotUnspecified() {
        val unspecified = NetType.NET_TYPE_UNSPECIFIED
        assertFailsWith<IllegalArgumentException> {
            SimStatus(SIM0, netType = unspecified, encrypted = null, inService = false)
        }
        assertFailsWith<IllegalArgumentException> { NetSegment(TimeSpan(0, 1), unspecified) }
        assertFailsWith<IllegalArgumentException> { NetTypeTime(unspecified, 0) }
        assertFailsWith<IllegalArgumentException> { ComponentCarrier(unspecified) }
        assertFailsWith<IllegalArgumentException> { NeighbourCell(unspecified) }
        assertFailsWith<IllegalArgumentException> { TowerUse(SIM0, TimeSpan(0, 1), unspecified) }
        assertFailsWith<IllegalArgumentException> {
            CheckSummary(
                CheckKind.NETWORK_TYPE,
                CheckState.CLEAR,
                fromNetType = unspecified,
                toNetType = NetType.NET_TYPE_GSM,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            TimelineEvent(
                1, TimelineEventKind.NETWORK_CHANGE, SIM0,
                fromNetType = NetType.NET_TYPE_LTE, toNetType = unspecified,
            )
        }
    }

    @Test
    fun itemLimitIsCappedAndMustBePositive() {
        assertThat(ReadLimits.items(1)).isEqualTo(1)
        assertThat(ReadLimits.items(ReadLimits.MAX_ITEMS)).isEqualTo(ReadLimits.MAX_ITEMS)
        assertThat(ReadLimits.items(Int.MAX_VALUE)).isEqualTo(ReadLimits.MAX_ITEMS)
        assertFailsWith<IllegalArgumentException> { ReadLimits.items(0) }
        assertFailsWith<IllegalArgumentException> { ReadLimits.items(-5) }
    }

    @Test
    fun dayRangeMustBeInOrderAndNotTooLong() {
        val day = LocalDate.of(2026, 11, 21)
        ReadLimits.days(day, day)
        ReadLimits.days(day, day.plusDays(ReadLimits.MAX_DAYS - 1))
        assertFailsWith<IllegalArgumentException> { ReadLimits.days(day, day.minusDays(1)) }
        assertFailsWith<IllegalArgumentException> { ReadLimits.days(day, day.plusDays(ReadLimits.MAX_DAYS)) }
        assertFailsWith<IllegalArgumentException> { ReadLimits.days(LocalDate.MIN, LocalDate.MAX) }
    }

    @Test
    fun oneSimRejectsTheDevice() {
        ReadLimits.oneSim(SIM0)
        assertFailsWith<IllegalArgumentException> { ReadLimits.oneSim(SimSlot.DEVICE) }
    }

    @Test
    fun orderedSpansMayTouchButNotOverlap() {
        requireOrdered(listOf(TimeSpan(0, 10), TimeSpan(10, 20)), "Spans")
        requireOrdered(emptyList(), "Spans")
        assertFailsWith<IllegalArgumentException> {
            requireOrdered(listOf(TimeSpan(0, 10), TimeSpan(9, 20)), "Spans")
        }
        assertFailsWith<IllegalArgumentException> {
            requireOrdered(listOf(TimeSpan(10, 20), TimeSpan(0, 5)), "Spans")
        }
    }
}
