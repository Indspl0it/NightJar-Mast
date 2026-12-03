package dev.nightjar.mast.app.wiring.readers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.core.api.store.NeighbourEvidence
import nightjar.contract.v1.NetType
import org.junit.Test

class CellChecksTest {
    // About 1 km north of the fix: 0.009 degrees of latitude is 1 001 m.
    private val fixLat = 18.5000
    private val fixLon = 73.8000
    private val dbLat = 18.5090
    private val dbLon = 73.8000

    private fun input(
        netType: NetType? = NetType.NET_TYPE_LTE,
        ta: Int? = 13,
        dbLat: Double? = this.dbLat,
        dbLon: Double? = this.dbLon,
        range: Int? = 500,
        fixLat: Double? = this.fixLat,
        fixLon: Double? = this.fixLon,
        acc: Double? = 20.0,
    ) = CellChecks.DistanceInput(netType, ta, dbLat, dbLon, range, fixLat, fixLon, acc)

    @Test
    fun lteTimingThatMatchesTheCellDataPositionPasses() {
        // 13 steps are 1 016 m, the position gives 1 001 m.
        val out = CellChecks.distance(input())

        assertThat(out.measuredM).isEqualTo(1016)
        assertThat(out.claimedM).isIn(990..1010)
        assertThat(out.result).isEqualTo(CheckResult.PASS)
    }

    @Test
    fun lteTimingFarFromTheCellDataPositionFails() {
        // 200 steps are 15.6 km. The allowed gap is 500 + 500 + 20 + 156 m.
        val out = CellChecks.distance(input(ta = 200))

        assertThat(out.measuredM).isEqualTo(15_624)
        assertThat(out.result).isEqualTo(CheckResult.FAIL)
    }

    @Test
    fun theGapOfExactlyTheToleranceStillPasses() {
        val tolerance = CellChecks.toleranceM(NetType.NET_TYPE_LTE, 500, 20.0)
        val claimed = CellChecks.claimedDistanceM(input())!!
        // The timing value whose distance is just inside the allowed gap passes; three steps further fails.
        val atEdge = ((claimed + tolerance) / 78.12).toInt()
        assertThat(CellChecks.distance(input(ta = atEdge)).result).isEqualTo(CheckResult.PASS)
        assertThat(CellChecks.distance(input(ta = atEdge + 3)).result).isEqualTo(CheckResult.FAIL)
    }

    @Test
    fun fiveGTimingUsesMicrosecondsNotSteps() {
        // 7 us are 1 049 m: matches 1 001 m. The same number read as LTE steps would be 547 m.
        val nr = CellChecks.distance(input(netType = NetType.NET_TYPE_NR_SA, ta = 7))

        assertThat(nr.measuredM).isEqualTo(1049)
        assertThat(nr.result).isEqualTo(CheckResult.PASS)
        // 100 us are 15 km.
        assertThat(CellChecks.distance(input(netType = NetType.NET_TYPE_NR_NSA, ta = 100)).result)
            .isEqualTo(CheckResult.FAIL)
    }

    @Test
    fun gsmTimingStepsAreLongAndSoIsTheTolerance() {
        // 2 steps are 1 107 m.
        val ok = CellChecks.distance(input(netType = NetType.NET_TYPE_GSM, ta = 2))
        assertThat(ok.measuredM).isEqualTo(1107)
        assertThat(ok.result).isEqualTo(CheckResult.PASS)
        assertThat(CellChecks.toleranceM(NetType.NET_TYPE_GSM, 500, 0.0)).isEqualTo(2_107)
    }

    @Test
    fun missingTimingGivesNotCheckedAndNeverFails() {
        for (ta in listOf(null, -1, 1282, Int.MAX_VALUE)) {
            val out = CellChecks.distance(input(ta = ta))
            assertThat(out.measuredM).isNull()
            assertThat(out.result).isEqualTo(CheckResult.NOT_CHECKED)
        }
    }

    @Test
    fun anUnknownNetworkTypeGivesNotChecked() {
        assertThat(CellChecks.distance(input(netType = null)).result).isEqualTo(CheckResult.NOT_CHECKED)
        assertThat(CellChecks.distance(input(netType = NetType.NET_TYPE_UMTS)).result).isEqualTo(CheckResult.NOT_CHECKED)
        assertThat(CellChecks.distance(input(netType = NetType.NET_TYPE_UNSPECIFIED)).result)
            .isEqualTo(CheckResult.NOT_CHECKED)
    }

    @Test
    fun withoutACellDataPositionOrAFixTheClaimedDistanceIsNullAndTheResultNotChecked() {
        for (case in listOf(input(dbLat = null, dbLon = null), input(fixLat = null, fixLon = null), input(dbLat = null))) {
            val out = CellChecks.distance(case)
            assertThat(out.claimedM).isNull()
            assertThat(out.measuredM).isEqualTo(1016)
            assertThat(out.result).isEqualTo(CheckResult.NOT_CHECKED)
        }
    }

    @Test
    fun aPositionThatIsNotAPositionGivesNoClaimedDistance() {
        assertThat(CellChecks.claimedDistanceM(input(dbLat = 91.0))).isNull()
        assertThat(CellChecks.claimedDistanceM(input(fixLon = Double.NaN))).isNull()
        assertThat(CellChecks.claimedDistanceM(input(dbLon = 181.0))).isNull()
    }

    @Test
    fun theToleranceGrowsWithTheDatabaseRangeAndTheFixAccuracyAndIsCapped() {
        val base = CellChecks.toleranceM(NetType.NET_TYPE_LTE, 0, 0.0)
        assertThat(base).isEqualTo(500 + 156)
        assertThat(CellChecks.toleranceM(NetType.NET_TYPE_LTE, 2_000, 0.0)).isEqualTo(base + 2_000)
        assertThat(CellChecks.toleranceM(NetType.NET_TYPE_LTE, 0, 300.0)).isEqualTo(base + 300)
        // A fix that is worse than the cap counts as the cap.
        assertThat(CellChecks.toleranceM(NetType.NET_TYPE_LTE, 0, 50_000.0)).isEqualTo(base + 1_000)
        // No range uses the default. A missing, negative or NaN accuracy adds nothing.
        assertThat(CellChecks.toleranceM(NetType.NET_TYPE_LTE, null, null)).isEqualTo(base + 1_000)
        assertThat(CellChecks.toleranceM(NetType.NET_TYPE_LTE, -5, Double.NaN)).isEqualTo(base + 1_000)
        assertThat(CellChecks.toleranceM(NetType.NET_TYPE_LTE, 0, -3.0)).isEqualTo(base)
    }

    @Test
    fun aBadFixCannotHideAMismatch() {
        // The tolerance never exceeds the base, the range and the capped accuracy, so 15 km still fails.
        assertThat(CellChecks.distance(input(ta = 200, acc = 1.0e9)).result).isEqualTo(CheckResult.FAIL)
    }

    @Test
    fun seenBeforePassesWhenTheFirstSightingIsBeforeToday() {
        val today = 1_000_000L
        assertThat(CellChecks.seenBefore(today - 1, today)).isEqualTo(CheckResult.PASS)
        assertThat(CellChecks.seenBefore(today, today)).isEqualTo(CheckResult.FIRST_SEEN_TODAY)
        assertThat(CellChecks.seenBefore(today + 5, today)).isEqualTo(CheckResult.FIRST_SEEN_TODAY)
        assertThat(CellChecks.seenBefore(null, today)).isEqualTo(CheckResult.NOT_CHECKED)
    }

    @Test
    fun anAdvertisedListDecidesTheNeighboursCheck() {
        assertThat(CellChecks.neighbours(NeighbourEvidence(advertisedCount = 4))).isEqualTo(CheckResult.PASS)
        assertThat(CellChecks.neighbours(NeighbourEvidence(advertisedCount = 0))).isEqualTo(CheckResult.FAIL)
        // The advertised list wins over a report.
        assertThat(CellChecks.neighbours(NeighbourEvidence(advertisedCount = 0, reportedCount = 3)))
            .isEqualTo(CheckResult.FAIL)
    }

    @Test
    fun theNeighbourCountComesFromReportsAndIsZeroOnlyForASampledCell() {
        assertThat(CellChecks.neighbourCount(NeighbourEvidence(reportedCount = 3), servingSampled = true)).isEqualTo(3)
        assertThat(CellChecks.neighbourCount(NeighbourEvidence(reportedCount = 3), servingSampled = false)).isEqualTo(3)
        assertThat(CellChecks.neighbourCount(NeighbourEvidence.UNKNOWN, servingSampled = true)).isEqualTo(0)
        assertThat(CellChecks.neighbourCount(NeighbourEvidence.UNKNOWN, servingSampled = false)).isNull()
        assertThat(CellChecks.neighbourCount(NeighbourEvidence(advertisedCount = 5), servingSampled = false)).isNull()
    }

    @Test
    fun aMeasurementReportPassesButNeverFailsTheNeighboursCheck() {
        assertThat(CellChecks.neighbours(NeighbourEvidence(reportedCount = 2))).isEqualTo(CheckResult.PASS)
        assertThat(CellChecks.neighbours(NeighbourEvidence(reportedCount = 0))).isEqualTo(CheckResult.NOT_CHECKED)
        assertThat(CellChecks.neighbours(NeighbourEvidence.UNKNOWN)).isEqualTo(CheckResult.NOT_CHECKED)
    }

    @Test
    fun encryptionFailsOnAnIncidentAndIsALimitOnFiveG() {
        assertThat(CellChecks.encryption(NetType.NET_TYPE_LTE, failedByIncident = true)).isEqualTo(CheckResult.FAIL)
        assertThat(CellChecks.encryption(NetType.NET_TYPE_NR_SA, failedByIncident = true)).isEqualTo(CheckResult.FAIL)
        assertThat(CellChecks.encryption(NetType.NET_TYPE_NR_SA, failedByIncident = false)).isEqualTo(CheckResult.UNAVAILABLE)
        assertThat(CellChecks.encryption(NetType.NET_TYPE_NR_NSA, failedByIncident = false)).isEqualTo(CheckResult.UNAVAILABLE)
        assertThat(CellChecks.encryption(NetType.NET_TYPE_LTE, failedByIncident = false)).isEqualTo(CheckResult.NOT_CHECKED)
        assertThat(CellChecks.encryption(null, failedByIncident = false)).isEqualTo(CheckResult.NOT_CHECKED)
    }
}
