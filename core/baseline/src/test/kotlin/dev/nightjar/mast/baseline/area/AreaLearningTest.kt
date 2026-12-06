package dev.nightjar.mast.baseline.area

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.stats.TestTimes.DAY
import dev.nightjar.mast.baseline.stats.TestTimes.HOUR
import dev.nightjar.mast.baseline.stats.TestTimes.MINUTE
import dev.nightjar.mast.baseline.stats.TestTimes.T0
import dev.nightjar.mast.core.api.model.AreaKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.time.ZoneId
import java.time.ZoneOffset

/** An in-memory `area_learning` table. Each call can be set to fail. */
internal class FakeAreaPersistence : AreaLearningPersistence {
    val rows = LinkedHashSet<AreaDay>()
    var failLoads = 0
    var failApplies = 0
    var failDeleteSims = 0
    var failPurges = 0
    var applyCalls = 0
    var loadCalls = 0
    var lastPurge: Pair<Set<String>, Long>? = null

    override suspend fun loadSim(iccidHash: String): List<AreaDay> {
        loadCalls++
        if (failLoads > 0) {
            failLoads--
            throw IOException("load")
        }
        return synchronized(rows) { rows.filter { it.iccidHash == iccidHash } }
    }

    override suspend fun apply(deletes: Collection<AreaRef>, inserts: Collection<AreaDay>) {
        applyCalls++
        if (failApplies > 0) {
            failApplies--
            throw IOException("apply")
        }
        synchronized(rows) {
            val refs = deletes.toSet()
            rows.removeAll { AreaRef(it.iccidHash, it.areaKey) in refs }
            rows.addAll(inserts)
        }
    }

    override suspend fun deleteSim(iccidHash: String): Int {
        if (failDeleteSims > 0) {
            failDeleteSims--
            throw IOException("deleteSim")
        }
        return synchronized(rows) {
            val before = rows.size
            rows.removeAll { it.iccidHash == iccidHash }
            before - rows.size
        }
    }

    override suspend fun purge(keepSims: Collection<String>, beforeDay: Long): Int {
        lastPurge = keepSims.toSet() to beforeDay
        if (failPurges > 0) {
            failPurges--
            throw IOException("purge")
        }
        return synchronized(rows) {
            val latest = rows.groupBy { it.iccidHash }.mapValues { (_, list) -> list.maxOf { it.day } }
            val doomed = latest.filter { (hash, day) -> hash !in keepSims && day < beforeDay }.keys
            val before = rows.size
            rows.removeAll { it.iccidHash in doomed }
            before - rows.size
        }
    }
}

class AreaLearningTest {
    private val db = FakeAreaPersistence()
    private var zone: ZoneId = ZoneOffset.UTC
    private val gpsA = checkNotNull(AreaKey.gps(42.605, -5.603))
    private val gpsB = checkNotNull(AreaKey.gps(57.64911, 10.40744))
    private val towerA = checkNotNull(AreaKey.tower("001-01", 100L))
    private val towerB = checkNotNull(AreaKey.tower("001-01", 200L))

    private fun learning(config: AreaLearningConfig = AreaLearningConfig(), store: FakeAreaPersistence = db) =
        AreaLearning(store, zone = { zone }, config = config)

    private fun day(n: Int, hour: Long = 12L): Long = T0 + n * DAY + hour * HOUR

    @Test
    fun anAreaIsLearnedAfterThreeDistinctCalendarDays() = runTest {
        val l = learning()

        val first = l.observe(SIM, day(0), listOf(gpsA))
        val second = l.observe(SIM, day(1), listOf(gpsA))
        val third = l.observe(SIM, day(2), listOf(gpsA))

        assertThat(first).isEqualTo(AreaProgress(gpsA, daysSeen = 1, learned = false, daysNeeded = 3))
        assertThat(second).isEqualTo(AreaProgress(gpsA, daysSeen = 2, learned = false, daysNeeded = 3))
        assertThat(third).isEqualTo(AreaProgress(gpsA, daysSeen = 3, learned = true, daysNeeded = 3))
    }

    @Test
    fun manyVisitsOnOneDayCountAsOneDay() = runTest {
        val l = learning()

        var last: AreaProgress? = null
        for (hour in 0L..23L) last = l.observe(SIM, day(0, hour), listOf(gpsA))

        assertThat(last?.daysSeen).isEqualTo(1)
        assertThat(last?.learned).isFalse()
    }

    @Test
    fun theDaysDoNotNeedToFollowEachOther() = runTest {
        val l = learning()

        l.observe(SIM, day(0), listOf(gpsA))
        l.observe(SIM, day(9), listOf(gpsA))
        val third = l.observe(SIM, day(40), listOf(gpsA))

        assertThat(third?.learned).isTrue()
    }

    @Test
    fun aVisitBeforeAndAfterMidnightIsTwoDays() = runTest {
        val l = learning()

        l.observe(SIM, day(0, hour = 23) + 59 * MINUTE, listOf(gpsA))
        val after = l.observe(SIM, day(1, hour = 0) + MINUTE, listOf(gpsA))

        assertThat(after?.daysSeen).isEqualTo(2)
    }

    @Test
    fun midnightIsTheLocalMidnightNotTheUtcMidnight() = runTest {
        // Asia/Kolkata is UTC+05:30. Local midnight is 18:30 UTC.
        zone = ZoneId.of("Asia/Kolkata")
        val l = learning()

        l.observe(SIM, day(0, hour = 18) + 29 * MINUTE, listOf(gpsA))
        val sameLocalDay = l.observe(SIM, day(0, hour = 18) + 29 * MINUTE + 30_000L, listOf(gpsA))
        val nextLocalDay = l.observe(SIM, day(0, hour = 18) + 31 * MINUTE, listOf(gpsA))

        assertThat(sameLocalDay?.daysSeen).isEqualTo(1)
        assertThat(nextLocalDay?.daysSeen).isEqualTo(2)
    }

    @Test
    fun aVisitIsSavedAtOnce() = runTest {
        val l = learning()

        l.observe(SIM, day(0), listOf(gpsA, towerA))

        assertThat(db.rows).containsExactly(
            AreaDay(SIM, gpsA.text, DAY_NUMBER_0),
            AreaDay(SIM, towerA.text, DAY_NUMBER_0),
        )
    }

    @Test
    fun anAreaKeepsNoMoreRowsThanTheLearningPeriod() = runTest {
        val l = learning()

        for (n in 0..9) l.observe(SIM, day(n), listOf(gpsA))

        assertThat(db.rows.filter { it.areaKey == gpsA.text }).hasSize(3)
    }

    @Test
    fun movingToANewAreaStartsThatAreaAtDayOneAndKeepsTheOldAreaLearned() = runTest {
        val l = learning()
        for (n in 0..2) l.observe(SIM, day(n), listOf(gpsA))

        val inNewArea = l.observe(SIM, day(3), listOf(gpsB))
        val backHome = l.observe(SIM, day(4), listOf(gpsA))

        assertThat(inNewArea).isEqualTo(AreaProgress(gpsB, 1, learned = false, daysNeeded = 3))
        assertThat(backHome?.learned).isTrue()
        assertThat(l.progress(SIM, gpsB)?.daysSeen).isEqualTo(1)
    }

    @Test
    fun travelBetweenAreasOnTheSameDayCountsEachAreaOnce() = runTest {
        val l = learning()

        l.observe(SIM, day(0, 8), listOf(gpsA))
        l.observe(SIM, day(0, 12), listOf(gpsB))
        l.observe(SIM, day(0, 18), listOf(gpsA))

        assertThat(l.progress(SIM, gpsA)?.daysSeen).isEqualTo(1)
        assertThat(l.progress(SIM, gpsB)?.daysSeen).isEqualTo(1)
    }

    @Test
    fun anAreaStaysLearnedWhenGpsIsLostBecauseTheVisitWasNotedUnderTheTowerAreaToo() = runTest {
        val l = learning()
        for (n in 0..2) l.observe(SIM, day(n), listOf(gpsA, towerA))

        // GPS is lost: only the tower area is known now.
        val noGps = l.observe(SIM, day(3), listOf(towerA))

        assertThat(noGps).isEqualTo(AreaProgress(towerA, 3, learned = true, daysNeeded = 3))
    }

    @Test
    fun aGpsLostMidDayKeepsTheDayCountOfBothAreasConsistent() = runTest {
        val l = learning()

        l.observe(SIM, day(0, 8), listOf(gpsA, towerA))
        l.observe(SIM, day(0, 14), listOf(towerA))

        assertThat(l.progress(SIM, gpsA)?.daysSeen).isEqualTo(1)
        assertThat(l.progress(SIM, towerA)?.daysSeen).isEqualTo(1)
    }

    @Test
    fun theFirstKeyIsTheOneThatIsReported() = runTest {
        val l = learning()

        val result = l.observe(SIM, day(0), listOf(towerA, gpsA))

        assertThat(result?.area).isEqualTo(towerA)
    }

    @Test
    fun aDuplicateKeyInOneCallCountsOnce() = runTest {
        val l = learning()

        l.observe(SIM, day(0), listOf(gpsA, gpsA))

        assertThat(db.rows).hasSize(1)
    }

    @Test
    fun aProcessKillLosesNoDay() = runTest {
        val first = learning()
        first.observe(SIM, day(0), listOf(gpsA))
        first.observe(SIM, day(1), listOf(gpsA))

        // A new process on the same table: memory starts empty.
        val second = learning()
        assertThat(second.progress(SIM, gpsA)).isNull()
        val third = second.observe(SIM, day(2), listOf(gpsA))

        assertThat(third).isEqualTo(AreaProgress(gpsA, 3, learned = true, daysNeeded = 3))
    }

    @Test
    fun aRestartOnTheSameDayDoesNotCountTheDayTwice() = runTest {
        val first = learning()
        first.observe(SIM, day(0), listOf(gpsA))

        val second = learning()
        val again = second.observe(SIM, day(0, hour = 20), listOf(gpsA))

        assertThat(again?.daysSeen).isEqualTo(1)
        assertThat(db.rows).hasSize(1)
    }

    @Test
    fun progressIsNullUntilTheSavedDaysAreRead() = runTest {
        val l = learning()

        assertThat(l.progress(SIM, gpsA)).isNull()
        assertThat(l.progress(SIM, null)).isNull()
        l.observe(SIM, day(0), listOf(gpsA))
        assertThat(l.progress(SIM, gpsA)).isNotNull()
        assertThat(l.progress(SIM, null)).isNull()
        assertThat(l.progress("other", gpsA)).isNull()
    }

    @Test
    fun aFailedReadGivesNoAnswerAndTheNextCallReadsAgain() = runTest {
        val l = learning()
        db.rows += AreaDay(SIM, gpsA.text, DAY_NUMBER_0 - 2)
        db.rows += AreaDay(SIM, gpsA.text, DAY_NUMBER_0 - 1)
        db.failLoads = 1

        val failed = l.observe(SIM, day(0), listOf(gpsA))
        val retried = l.observe(SIM, day(0, hour = 13), listOf(gpsA))

        assertThat(failed).isNull()
        assertThat(l.loadFailureCount).isEqualTo(1)
        // The saved days and the day that was noted while the read failed make three.
        assertThat(retried).isEqualTo(AreaProgress(gpsA, 3, learned = true, daysNeeded = 3))
        assertThat(db.rows.filter { it.areaKey == gpsA.text }).hasSize(3)
    }

    @Test
    fun aFailedWriteKeepsMemoryRightAndTheNextCallWritesItAgain() = runTest {
        val l = learning()
        db.failApplies = 1

        val first = l.observe(SIM, day(0), listOf(gpsA))

        assertThat(first?.daysSeen).isEqualTo(1)
        assertThat(db.rows).isEmpty()
        assertThat(l.saveFailureCount).isEqualTo(1)

        // The next call, even for another area, writes the waiting day too.
        l.observe(SIM, day(0, 15), listOf(gpsB))

        assertThat(db.rows).containsExactly(
            AreaDay(SIM, gpsA.text, DAY_NUMBER_0),
            AreaDay(SIM, gpsB.text, DAY_NUMBER_0),
        )
    }

    @Test
    fun aFailedWriteThatRepeatsNeverDuplicatesOrLosesADay() = runTest {
        val l = learning()
        db.failApplies = 3

        repeat(3) { l.observe(SIM, day(it), listOf(gpsA)) }
        val last = l.observe(SIM, day(2, 20), listOf(gpsA))

        assertThat(last?.learned).isTrue()
        assertThat(db.rows).hasSize(3)
    }

    @Test
    fun aClockBeforeTheYear2020GivesNothingAndWritesNothing() = runTest {
        val l = learning()

        assertThat(l.observe(SIM, 0L, listOf(gpsA))).isNull()
        assertThat(l.observe(SIM, 1_000_000_000L, listOf(gpsA))).isNull()
        assertThat(l.observe(SIM, Long.MAX_VALUE, listOf(gpsA))).isNull()
        assertThat(db.rows).isEmpty()
        assertThat(db.loadCalls).isEqualTo(0)
        assertThat(l.dayOf(0L)).isNull()
        assertThat(l.dayOf(T0)).isEqualTo(DAY_NUMBER_0)
    }

    @Test
    fun noAreaGivesNothing() = runTest {
        val l = learning()

        assertThat(l.observe(SIM, day(0), emptyList())).isNull()
        assertThat(db.loadCalls).isEqualTo(0)
    }

    @Test
    fun aDayBeforeALaterDayStillCountsWhenTheClockWentBack() = runTest {
        val l = learning()

        l.observe(SIM, day(5), listOf(gpsA))
        val back = l.observe(SIM, day(3), listOf(gpsA))

        assertThat(back?.daysSeen).isEqualTo(2)
    }

    @Test
    fun twoSimsLearnApartInTheSameArea() = runTest {
        val l = learning()
        for (n in 0..2) l.observe(SIM, day(n), listOf(gpsA))

        val other = l.observe(OTHER_SIM, day(3), listOf(gpsA))

        assertThat(other?.daysSeen).isEqualTo(1)
        assertThat(l.progress(SIM, gpsA)?.learned).isTrue()
    }

    @Test
    fun aNewAreaOverTheLimitRemovesTheAreaSeenLeastRecently() = runTest {
        val l = learning(AreaLearningConfig(maxAreasPerSim = 2))
        l.observe(SIM, day(0), listOf(gpsA))
        l.observe(SIM, day(1), listOf(gpsB))

        l.observe(SIM, day(2), listOf(towerA))

        assertThat(l.progress(SIM, gpsA)?.daysSeen).isEqualTo(0)
        assertThat(l.progress(SIM, gpsB)?.daysSeen).isEqualTo(1)
        assertThat(l.progress(SIM, towerA)?.daysSeen).isEqualTo(1)
        assertThat(db.rows.map { it.areaKey }).containsExactly(gpsB.text, towerA.text)
    }

    @Test
    fun theAreasOfTheCurrentCallNeverLeaveWhenTheLimitIsFull() = runTest {
        val l = learning(AreaLearningConfig(maxAreasPerSim = 2))
        l.observe(SIM, day(0), listOf(gpsA))

        // Two new areas in one call over a limit of 2: the old area leaves, both new areas stay.
        l.observe(SIM, day(1), listOf(towerA, towerB))

        assertThat(l.progress(SIM, towerA)?.daysSeen).isEqualTo(1)
        assertThat(l.progress(SIM, towerB)?.daysSeen).isEqualTo(1)
        assertThat(l.progress(SIM, gpsA)?.daysSeen).isEqualTo(0)
    }

    @Test
    fun resetForgetsMemoryAndTheStoreForThatSimOnly() = runTest {
        val l = learning()
        l.observe(SIM, day(0), listOf(gpsA))
        l.observe(OTHER_SIM, day(0), listOf(gpsA))

        l.reset(SIM)

        assertThat(l.progress(SIM, gpsA)).isNull()
        assertThat(db.rows.map { it.iccidHash }).containsExactly(OTHER_SIM)
        val again = l.observe(SIM, day(1), listOf(gpsA))
        assertThat(again?.daysSeen).isEqualTo(1)
    }

    @Test
    fun aFailedResetDeleteIsWrittenAgainAndNeverDeletesTheNewDays() = runTest {
        val l = learning()
        l.observe(SIM, day(0), listOf(gpsA))
        db.failDeleteSims = 1

        l.reset(SIM)
        assertThat(db.rows).hasSize(1)

        // The next call finishes the delete first, then writes the new day.
        l.observe(SIM, day(5), listOf(gpsB))

        assertThat(db.rows).containsExactly(AreaDay(SIM, gpsB.text, DAY_NUMBER_0 + 5))
    }

    @Test
    fun whileAResetDeleteKeepsFailingNothingIsReadAndTheOldDaysNeverComeBack() = runTest {
        val l = learning()
        l.observe(SIM, day(0), listOf(gpsA))
        db.failDeleteSims = 3
        l.reset(SIM)

        val blocked = l.observe(SIM, day(1), listOf(gpsB))

        assertThat(blocked).isNull()
        assertThat(l.progress(SIM, gpsA)).isNull()

        // The delete works now: the old area is gone. The day that was noted while the delete
        // failed and the new day are the two days of the new area.
        val after = l.observe(SIM, day(2), listOf(gpsB))
        assertThat(after?.daysSeen).isEqualTo(2)
        assertThat(l.progress(SIM, gpsA)?.daysSeen).isEqualTo(0)
        assertThat(db.rows.map { it.areaKey }.toSet()).containsExactly(gpsB.text)
    }

    @Test
    fun simsChangedDropsTheSimsThatLeftFromMemoryAndPurgesOldRows() = runTest {
        val l = learning()
        l.observe(SIM, day(0), listOf(gpsA))
        l.observe(OTHER_SIM, day(0), listOf(gpsA))

        val ok = l.simsChanged(setOf(SIM), day(40))

        assertThat(ok).isTrue()
        assertThat(l.progress(OTHER_SIM, gpsA)).isNull()
        assertThat(l.progress(SIM, gpsA)).isNotNull()
        assertThat(db.lastPurge).isEqualTo(setOf(SIM) to DAY_NUMBER_0 + 40 - 28)
        assertThat(db.rows.map { it.iccidHash }).containsExactly(SIM)
    }

    @Test
    fun simsChangedKeepsTheDaysOfARecentlyRemovedSim() = runTest {
        val l = learning()
        l.observe(OTHER_SIM, day(0), listOf(gpsA))

        l.simsChanged(setOf(SIM), day(10))

        assertThat(db.rows.map { it.iccidHash }).containsExactly(OTHER_SIM)
    }

    @Test
    fun aFailedPurgeIsReportedAndChangesNothing() = runTest {
        val l = learning()
        l.observe(OTHER_SIM, day(0), listOf(gpsA))
        db.failPurges = 1

        val ok = l.simsChanged(setOf(SIM), day(60))

        assertThat(ok).isFalse()
        assertThat(db.rows).hasSize(1)
    }

    @Test
    fun simsChangedWithAnImplausibleClockDoesNotPurge() = runTest {
        val l = learning()

        assertThat(l.simsChanged(setOf(SIM), 0L)).isTrue()

        assertThat(db.lastPurge).isNull()
    }

    @Test
    fun rowsThatAreNotValidAreLeftOutAndCounted() = runTest {
        db.rows += AreaDay(SIM, "not-an-area", DAY_NUMBER_0)
        db.rows += AreaDay(SIM, gpsA.text, DAY_NUMBER_0 - 1)
        val l = learning()

        val result = l.observe(SIM, day(0), listOf(gpsA))

        assertThat(result?.daysSeen).isEqualTo(2)
        assertThat(l.invalidRowCount).isEqualTo(1)
    }

    @Test
    fun manyCallersAtOnceNoteOneDayOnce() {
        val l = learning()

        runBlocking {
            coroutineScope {
                (1..64).map { async(Dispatchers.Default) { l.observe(SIM, day(0), listOf(gpsA, towerA)) } }.awaitAll()
            }
        }

        assertThat(l.progress(SIM, gpsA)?.daysSeen).isEqualTo(1)
        assertThat(db.rows).hasSize(2)
    }

    @Test
    fun manyCallersAtOnceAcrossDaysNeverLoseOrDuplicateADay() {
        val l = learning()

        runBlocking {
            coroutineScope {
                (0..29).map { n -> async(Dispatchers.Default) { l.observe(SIM, day(n % 5), listOf(gpsA)) } }.awaitAll()
            }
        }

        assertThat(l.progress(SIM, gpsA)).isEqualTo(AreaProgress(gpsA, 3, learned = true, daysNeeded = 3))
        // Only the first three distinct days that came in are kept; the rows never duplicate.
        assertThat(db.rows.filter { it.areaKey == gpsA.text }).hasSize(3)
    }

    @Test
    fun theConfigRefusesValuesThatAreOutOfRange() {
        assertThrows(IllegalArgumentException::class.java) { AreaLearningConfig(learnedDays = 0) }
        assertThrows(IllegalArgumentException::class.java) { AreaLearningConfig(learnedDays = 61) }
        assertThrows(IllegalArgumentException::class.java) { AreaLearningConfig(maxAreasPerSim = 1) }
        assertThrows(IllegalArgumentException::class.java) { AreaLearningConfig(retentionDays = 0) }
        assertThat(AreaLearningConfig().learnedDays).isEqualTo(3)
    }

    @Test
    fun aLongerLearningPeriodNeedsMoreDays() = runTest {
        val l = learning(AreaLearningConfig(learnedDays = 5))

        for (n in 0..3) l.observe(SIM, day(n), listOf(gpsA))
        val fifth = l.observe(SIM, day(4), listOf(gpsA))

        assertThat(fifth).isEqualTo(AreaProgress(gpsA, 5, learned = true, daysNeeded = 5))
    }

    @Test
    fun theLogLineOfADayNeverHoldsTheFullSimHash() {
        val text = AreaDay(SIM, gpsA.text, 5).toString()

        assertThat(text).doesNotContain(SIM)
    }

    private companion object {
        const val SIM = "0123456789abcdef0123456789abcdef"
        const val OTHER_SIM = "fedcba9876543210fedcba9876543210"

        /** The epoch day number of 2026-11-23, the day of T0. */
        const val DAY_NUMBER_0 = 20_780L
    }
}
