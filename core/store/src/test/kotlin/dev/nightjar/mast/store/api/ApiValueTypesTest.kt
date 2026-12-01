package dev.nightjar.mast.store.api

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

class ApiValueTypesTest {
    @Test
    fun blobComparesByContentAndCopies() {
        val bytes = byteArrayOf(1, 2, 3)
        val blob = Blob.of(bytes)
        bytes[0] = 9
        assertThat(blob).isEqualTo(Blob.of(byteArrayOf(1, 2, 3)))
        assertThat(blob.hashCode()).isEqualTo(Blob.of(byteArrayOf(1, 2, 3)).hashCode())
        blob.toByteArray()[1] = 9
        assertThat(blob.toByteArray()).isEqualTo(byteArrayOf(1, 2, 3))
        assertThat(Blob.EMPTY.size).isEqualTo(0)
    }

    @Test
    fun cellKeyBuildsBothFrozenForms() {
        assertThat(CellKey.global("lte", "001", "01", 4660, 123456)).isEqualTo("lte:001-01:4660:123456")
        assertThat(CellKey.local("nr", 632628, 501)).isEqualTo("nr:local:632628:501")
        assertThat(CellKey.isValid("gsm:001-01:10:20")).isTrue()
        assertThat(CellKey.isValid("lte:local:100:7")).isTrue()
        assertThat(CellKey.isValid("wifi:001-01:10:20")).isFalse()
        assertThat(CellKey.isValid("lte:001-01:10")).isFalse()
        assertThat(CellKey.netTypeOf("umts:001-01:10:20")).isEqualTo("umts")
        assertFailsWith<IllegalArgumentException> { CellKey.global("5g", "001", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.local("lte", -1, 1) }
    }

    @Test
    fun cellKeyKeepsTheMncDigitCount() {
        val twoDigit = CellKey.global("lte", "001", "01", 1, 256)
        val threeDigit = CellKey.global("lte", "001", "001", 1, 256)
        assertThat(twoDigit).isEqualTo("lte:001-01:1:256")
        assertThat(threeDigit).isEqualTo("lte:001-001:1:256")
        assertThat(twoDigit).isNotEqualTo(threeDigit)
        assertThat(CellKey.isValid(twoDigit)).isTrue()
        assertThat(CellKey.isValid(threeDigit)).isTrue()
        assertThat(CellKey.isValid("lte:1-1:1:256")).isFalse()
    }

    @Test
    fun cellKeyRejectsBadMccAndMnc() {
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "1", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "0001", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "00a", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "001", "1", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "001", "0001", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "001", "0a", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "001", "01\n", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "001", "01", -1, 1) }
    }

    @Test
    fun cellKeyKeepsLeadingZerosAndLargeIds() {
        assertThat(CellKey.global("gsm", "000", "00", 0, 0)).isEqualTo("gsm:000-00:0:0")
        assertThat(CellKey.global("nr", "001", "260", 16777215, 68719476735)).isEqualTo("nr:001-260:16777215:68719476735")
        assertThat(CellKey.global("lte", "001", "010", 7, 1)).isEqualTo("lte:001-010:7:1")
    }

    @Test
    fun cellKeyRejectsEmptyWhitespaceAndNonAsciiDigits() {
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "001", "", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", " 01", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "001", "0 ", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "001", "-1", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "١٢٣", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("LTE", "001", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.global("lte", "001", "01", 1, -1) }
    }

    @Test
    fun cellKeyLocalFormIsUnchanged() {
        assertThat(CellKey.local("lte", 100, 7)).isEqualTo("lte:local:100:7")
        assertThat(CellKey.local("gsm", 0, 0)).isEqualTo("gsm:local:0:0")
        assertThat(CellKey.isValid("lte:local:100:7")).isTrue()
        assertThat(CellKey.isValid("lte:local:100")).isFalse()
        assertThat(CellKey.isValid("lte:001-01:1:256\n")).isFalse()
        assertThat(CellKey.netTypeOf("lte:1-1:1:256")).isNull()
        assertFailsWith<IllegalArgumentException> { CellKey.local("6g", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKey.local("lte", 1, -1) }
    }

    @Test
    fun retentionRuleAcceptsOnlyPlainIdentifiers() {
        val rule = RetentionRule("events", "ts_ms", 7.days, pinAware = true)
        assertThat(rule.cutoffMs(10.days.inWholeMilliseconds)).isEqualTo(3.days.inWholeMilliseconds)
        assertFailsWith<IllegalArgumentException> { RetentionRule("events; DROP TABLE x", "ts_ms", 7.days, true) }
        assertFailsWith<IllegalArgumentException> { RetentionRule("events", "ts ms", 7.days, true) }
        assertFailsWith<IllegalArgumentException> { RetentionRule("Events", "ts_ms", 7.days, true) }
        assertFailsWith<IllegalArgumentException> { RetentionRule("events", "ts_ms", Duration.ZERO, true) }
    }

    @Test
    fun retentionRuleAllowsACapOnlyRule() {
        val rule = RetentionRule("raw_slices", "created_ms", Duration.INFINITE, pinAware = true, capBytes = 500_000_000)
        assertThat(rule.cutoffMs(1_000)).isEqualTo(Long.MIN_VALUE)
        assertFailsWith<IllegalArgumentException> { RetentionRule("raw_slices", "created_ms", Duration.INFINITE, true) }
        assertFailsWith<IllegalArgumentException> { RetentionRule("raw_slices", "created_ms", 1.days, true, capBytes = 0) }
    }

    @Test
    fun pinCoversItsRangeAndSim() {
        val allSims = PinRow(fromMs = 10, toMs = 20, reason = PinReason.USER, createdMs = 0)
        assertThat(allSims.covers(10, 1)).isTrue()
        assertThat(allSims.covers(20, null)).isTrue()
        assertThat(allSims.covers(21, 1)).isFalse()
        val oneSim = allSims.copy(simId = 2)
        assertThat(oneSim.covers(15, 2)).isTrue()
        assertThat(oneSim.covers(15, 1)).isFalse()
    }

    @Test
    fun muteIsActiveUntilItEndsOrIsUnmuted() {
        val mute = MuteRow(signalId = "forced_2g", mutedMs = 100, untilMs = 200, source = "settings")
        assertThat(mute.activeAt(99)).isFalse()
        assertThat(mute.activeAt(100)).isTrue()
        assertThat(mute.activeAt(200)).isFalse()
        assertThat(mute.copy(untilMs = null).activeAt(10_000)).isTrue()
        assertThat(mute.copy(unmutedMs = 150).activeAt(120)).isFalse()
    }

    @Test
    fun wifiIsFamiliarAfterThreeDays() {
        val row = WifiFamiliarRow(bssidHash = "b", ssidHash = "s", daysSeen = 2, firstDay = 1, lastDay = 2)
        assertThat(row.familiar).isFalse()
        assertThat(row.copy(daysSeen = 3).familiar).isTrue()
    }

    @Test
    fun iccidNormalizationAndTail() {
        assertThat(IdentifierHasher.normalizeIccid("8901 0000-0000 0000 001f")).isEqualTo("8901000000000000001F")
        assertThat(IdentifierHasher.iccidTail("8901 0000 0000 0000 0012")).isEqualTo("0012")
    }

    @Test
    fun writerPrioritiesAreOrderedLowestFirst() {
        val order = BatchingWriter.Priority.entries
        assertThat(order).containsExactly(
            BatchingWriter.Priority.SAMPLE,
            BatchingWriter.Priority.NEIGHBOUR,
            BatchingWriter.Priority.LOCATION,
            BatchingWriter.Priority.EVENT,
        ).inOrder()
        assertThat(BatchingWriter.MAX_BATCH_ROWS).isEqualTo(500)
        assertThat(BatchingWriter.QUEUE_CAPACITY).isEqualTo(10_000)
    }
}
