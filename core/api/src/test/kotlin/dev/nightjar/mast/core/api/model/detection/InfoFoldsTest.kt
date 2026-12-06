package dev.nightjar.mast.core.api.model.detection

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertThrows
import org.junit.Test

class InfoFoldsTest {

    private val utc: ZoneId = ZoneOffset.UTC
    private val sim0 = setOf(SimSlot(0))
    private val sim1 = setOf(SimSlot(1))
    private val device = setOf(SimSlot.DEVICE)

    private fun incident(
        id: Long,
        type: IncidentType = IncidentType.SIM_COMMAND,
        verdict: Verdict = Verdict.INFO,
        sims: Set<SimSlot> = sim0,
        startMs: Long = TEST_EPOCH_MS,
        endMs: Long = startMs,
        foldCount: Int = 1,
    ): Incident = Incident(
        id = IncidentId(id),
        type = type,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = sims,
        cells = emptyList(),
        startNs = 0L,
        endNs = 0L,
        startEpochMs = startMs,
        endEpochMs = endMs,
        open = false,
        foldCount = foldCount,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    @Test
    fun anEmptyInputGivesNoFold() {
        assertThat(InfoFolds.fold(emptyList(), utc)).isEmpty()
    }

    @Test
    fun onlyIncidentsWithTheVerdictInfoFold() {
        val folds = InfoFolds.fold(
            listOf(
                incident(1),
                incident(2, verdict = Verdict.WORTH_A_LOOK),
                incident(3, verdict = Verdict.LIKELY_ATTACK),
            ),
            utc,
        )

        assertThat(folds).hasSize(1)
        assertThat(folds.single().incidentIds).containsExactly(IncidentId(1))
    }

    @Test
    fun repeatsOfOneTypeOnOneDayFoldIntoOneRowWithCountAndSpan() {
        val folds = InfoFolds.fold(
            listOf(
                incident(7, startMs = TEST_EPOCH_MS + 3_600_000L, endMs = TEST_EPOCH_MS + 7_200_000L, foldCount = 4),
                incident(5, startMs = TEST_EPOCH_MS, endMs = TEST_EPOCH_MS + 60_000L, foldCount = 2),
            ),
            utc,
        )

        val fold = folds.single()
        assertThat(fold.day).isEqualTo(LocalDate.of(2026, 1, 1))
        assertThat(fold.type).isEqualTo(IncidentType.SIM_COMMAND)
        assertThat(fold.count).isEqualTo(6)
        assertThat(fold.firstMs).isEqualTo(TEST_EPOCH_MS)
        assertThat(fold.lastMs).isEqualTo(TEST_EPOCH_MS + 7_200_000L)
        assertThat(fold.incidentIds).containsExactly(IncidentId(5), IncidentId(7)).inOrder()
        assertThat(fold.hasDetail).isTrue()
        assertThat(fold.category).isEqualTo(IncidentCategory.SIM_AND_CALLS)
    }

    @Test
    fun theLocalDayOfTheZoneDecidesTheDay() {
        val lateEvening = TEST_EPOCH_MS + (23L * 60 + 30) * 60_000L // 23:30 UTC on 1 January
        val inUtc = InfoFolds.fold(listOf(incident(1, startMs = lateEvening)), utc)
        val inPlusTwo = InfoFolds.fold(listOf(incident(1, startMs = lateEvening)), ZoneOffset.ofHours(2))

        assertThat(inUtc.single().day).isEqualTo(LocalDate.of(2026, 1, 1))
        assertThat(inPlusTwo.single().day).isEqualTo(LocalDate.of(2026, 1, 2))
    }

    @Test
    fun differentDaysTypesAndSimSetsStayApart() {
        val nextDay = TEST_EPOCH_MS + 24L * 3_600_000L
        val folds = InfoFolds.fold(
            listOf(
                incident(1),
                incident(2, startMs = nextDay),
                incident(3, type = IncidentType.FORWARDING_CHANGED),
                incident(4, sims = sim1),
                incident(5, sims = device),
            ),
            utc,
        )

        assertThat(folds).hasSize(5)
    }

    @Test
    fun theResultIsNewestDayFirstAndDoesNotDependOnTheInputOrder() {
        val nextDay = TEST_EPOCH_MS + 24L * 3_600_000L
        val input = listOf(incident(1), incident(2, startMs = nextDay), incident(3, type = IncidentType.FORWARDING_CHANGED))

        val forward = InfoFolds.fold(input, utc)
        val backward = InfoFolds.fold(input.reversed(), utc)

        assertThat(forward).isEqualTo(backward)
        assertThat(forward.map { it.day }).isInOrder(Comparator.reverseOrder<LocalDate>())
        assertThat(forward.first().day).isEqualTo(LocalDate.of(2026, 1, 2))
    }

    @Test
    fun anIncidentWhoseEndIsBeforeItsStartKeepsAValidSpan() {
        val fold = InfoFolds.fold(listOf(incident(1, startMs = TEST_EPOCH_MS + 5_000L, endMs = TEST_EPOCH_MS)), utc).single()

        assertThat(fold.firstMs).isEqualTo(TEST_EPOCH_MS + 5_000L)
        assertThat(fold.lastMs).isEqualTo(TEST_EPOCH_MS + 5_000L)
    }

    @Test
    fun dailyCountsOfAgedOutIncidentsJoinTheFoldOfTheSameDay() {
        val rolled = InfoFold(
            day = LocalDate.of(2026, 1, 1),
            type = IncidentType.SIM_COMMAND,
            sims = sim0,
            count = 10,
            firstMs = TEST_EPOCH_MS - 1_000L,
            lastMs = TEST_EPOCH_MS - 500L,
        )
        val alone = InfoFold(
            day = LocalDate.of(2025, 12, 30),
            type = IncidentType.SIM_COMMAND,
            sims = sim0,
            count = 3,
            firstMs = TEST_EPOCH_MS - 2 * 86_400_000L,
            lastMs = TEST_EPOCH_MS - 2 * 86_400_000L,
        )

        val folds = InfoFolds.fold(listOf(incident(1, foldCount = 2)), utc, rolled = listOf(rolled, alone))

        assertThat(folds).hasSize(2)
        val joined = folds.first()
        assertThat(joined.count).isEqualTo(12)
        assertThat(joined.firstMs).isEqualTo(TEST_EPOCH_MS - 1_000L)
        assertThat(joined.lastMs).isEqualTo(TEST_EPOCH_MS)
        assertThat(joined.incidentIds).containsExactly(IncidentId(1))
        val old = folds.last()
        assertThat(old.count).isEqualTo(3)
        assertThat(old.hasDetail).isFalse()
    }

    @Test
    fun theCountSaturatesAndNeverOverflows() {
        val big = InfoFold(LocalDate.of(2026, 1, 1), IncidentType.SIM_COMMAND, sim0, Int.MAX_VALUE, TEST_EPOCH_MS, TEST_EPOCH_MS)

        val fold = InfoFolds.fold(listOf(incident(1, foldCount = 5)), utc, rolled = listOf(big)).single()

        assertThat(fold.count).isEqualTo(Int.MAX_VALUE)
    }

    @Test
    fun aFoldChecksItsOwnShape() {
        val day = LocalDate.of(2026, 1, 1)
        assertThrows(IllegalArgumentException::class.java) {
            InfoFold(day, IncidentType.SIM_COMMAND, sim0, 0, TEST_EPOCH_MS, TEST_EPOCH_MS)
        }
        assertThrows(IllegalArgumentException::class.java) {
            InfoFold(day, IncidentType.SIM_COMMAND, sim0, 1, TEST_EPOCH_MS + 1, TEST_EPOCH_MS)
        }
        assertThrows(IllegalArgumentException::class.java) {
            InfoFold(day, IncidentType.SIM_COMMAND, sim0 + SimSlot.DEVICE, 1, TEST_EPOCH_MS, TEST_EPOCH_MS)
        }
    }

    @Test
    fun simSetsRoundTripThroughTheStoredText() {
        assertThat(InfoFolds.encodeSims(device)).isEmpty()
        assertThat(InfoFolds.encodeSims(emptySet())).isEmpty()
        assertThat(InfoFolds.encodeSims(setOf(SimSlot(1), SimSlot(0)))).isEqualTo("0,1")
        assertThat(InfoFolds.decodeSims("")).isEqualTo(device)
        assertThat(InfoFolds.decodeSims("0,1")).containsExactly(SimSlot(0), SimSlot(1))
        assertThat(InfoFolds.decodeSims("1")).isEqualTo(sim1)
    }

    @Test
    fun aDamagedSimTextGivesNullAndNeverThrows() {
        assertThat(InfoFolds.decodeSims("a")).isNull()
        assertThat(InfoFolds.decodeSims("0,")).isNull()
        assertThat(InfoFolds.decodeSims("-1")).isNull()
        assertThat(InfoFolds.decodeSims("0;1")).isNull()
    }

    @Test
    fun categoryCountsListEveryCategoryAndCountRowsNotFindings() {
        val incidents = listOf(
            incident(1, type = IncidentType.ENCRYPTION_OFF, verdict = Verdict.LIKELY_ATTACK),
            incident(2, type = IncidentType.FORCED_2G, verdict = Verdict.WORTH_A_LOOK),
            incident(3, type = IncidentType.SERVICE_DROPPED, verdict = Verdict.WORTH_A_LOOK),
            incident(4, type = IncidentType.SIM_COMMAND, foldCount = 50),
            incident(5, type = IncidentType.SIM_COMMAND, foldCount = 50),
        )
        val folds = InfoFolds.fold(incidents, utc)

        val counts = CategoryCounts.of(incidents, folds)

        assertThat(counts.alertRows.keys).containsExactlyElementsIn(IncidentCategory.entries)
        assertThat(counts.infoRows.keys).containsExactlyElementsIn(IncidentCategory.entries)
        assertThat(counts.alerts).isEqualTo(3)
        assertThat(counts.rows(IncidentCategory.ENCRYPTION)).isEqualTo(1)
        assertThat(counts.rows(IncidentCategory.NETWORK)).isEqualTo(2)
        assertThat(counts.rows(IncidentCategory.SIM_AND_CALLS)).isEqualTo(1)
        assertThat(counts.rows(IncidentCategory.LOCATION)).isEqualTo(0)
        assertThat(counts.total).isEqualTo(4)
    }

    @Test
    fun theEmptyCountsHaveNoRows() {
        assertThat(CategoryCounts.EMPTY.total).isEqualTo(0)
        assertThat(CategoryCounts.EMPTY.alerts).isEqualTo(0)
        IncidentCategory.entries.forEach { assertThat(CategoryCounts.EMPTY.rows(it)).isEqualTo(0) }
    }

    @Test
    fun `refs fold like incidents and an empty SIM set counts as the device`() {
        val refs = listOf(
            InfoIncidentRef(IncidentId(1), IncidentType.SIM_COMMAND, emptySet(), TEST_EPOCH_MS, TEST_EPOCH_MS + 10, 2),
            InfoIncidentRef(IncidentId(2), IncidentType.SIM_COMMAND, device, TEST_EPOCH_MS + 5, TEST_EPOCH_MS + 1, 0),
            InfoIncidentRef(IncidentId(3), IncidentType.SIM_COMMAND, sim0, TEST_EPOCH_MS, TEST_EPOCH_MS, 1),
        )

        val folds = InfoFolds.foldRefs(refs, utc)

        assertThat(folds).hasSize(2)
        val deviceFold = folds.single { it.sims == device }
        // A fold count below 1 counts as 1, and an end before the start counts as the start.
        assertThat(deviceFold.count).isEqualTo(3)
        assertThat(deviceFold.firstMs).isEqualTo(TEST_EPOCH_MS)
        assertThat(deviceFold.lastMs).isEqualTo(TEST_EPOCH_MS + 10)
        assertThat(deviceFold.incidentIds).containsExactly(IncidentId(1), IncidentId(2)).inOrder()
        assertThat(folds.single { it.sims == sim0 }.count).isEqualTo(1)
    }

    @Test
    fun `a ref with a mixed device and SIM set is refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            InfoIncidentRef(IncidentId(1), IncidentType.SIM_COMMAND, device + sim0, TEST_EPOCH_MS, TEST_EPOCH_MS, 1)
        }
    }
}
