package dev.nightjar.mast.app.wiring.baseline

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.baseline.area.AreaDay
import dev.nightjar.mast.baseline.area.AreaLearning
import dev.nightjar.mast.baseline.area.AreaLearningPersistence
import dev.nightjar.mast.baseline.area.AreaRef
import dev.nightjar.mast.core.api.model.AreaKey
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import java.time.ZoneOffset

private class MemoryAreaPersistence : AreaLearningPersistence {
    val rows = LinkedHashSet<AreaDay>()
    var failLoads = 0
    var applyCalls = 0

    override suspend fun loadSim(iccidHash: String): List<AreaDay> {
        if (failLoads > 0) {
            failLoads--
            throw IOException("load")
        }
        return rows.filter { it.iccidHash == iccidHash }
    }

    override suspend fun apply(deletes: Collection<AreaRef>, inserts: Collection<AreaDay>) {
        applyCalls++
        val refs = deletes.toSet()
        rows.removeAll { AreaRef(it.iccidHash, it.areaKey) in refs }
        rows.addAll(inserts)
    }

    override suspend fun deleteSim(iccidHash: String): Int {
        val before = rows.size
        rows.removeAll { it.iccidHash == iccidHash }
        return before - rows.size
    }

    override suspend fun purge(keepSims: Collection<String>, beforeDay: Long): Int = 0
}

class AreaLearningTrackerTest {
    private val db = MemoryAreaPersistence()
    private var nowMs = T0 + 12 * HOUR
    private var slots: Map<Int, String>? = mapOf(0 to SIM_A)
    private val towers = mutableMapOf<Int, ServingTower?>(0 to ServingTower("001-01", 100L))
    private var fix: AreaPosition? = null

    private fun learning() = AreaLearning(db, zone = { ZoneOffset.UTC })

    private fun tracker(learning: AreaLearning = learning()) = AreaLearningTracker(
        learning = learning,
        hashes = { slots },
        serving = { slot -> towers[slot.index] },
        position = { fix },
        nowMs = { nowMs },
    )

    private fun fixNow(lat: Double = 42.605, lon: Double = -5.603, ageMs: Long = 1_000L) =
        AreaPosition(tsMs = nowMs - ageMs, lat = lat, lon = lon)

    private fun nextDay() {
        nowMs += DAY
    }

    @Test
    fun theGpsAreaIsPrimaryAndTheVisitIsNotedUnderTheTowerAreaToo() = runTest {
        val t = tracker()
        fix = fixNow()

        t.onSignal()

        val progress = t.progress.value.getValue(SIM_A)
        assertThat(progress.area).isEqualTo(AreaKey.gps(42.605, -5.603))
        assertThat(progress.daysSeen).isEqualTo(1)
        assertThat(db.rows.map { it.areaKey }).containsExactly("gps:ezs42", "tower:001-01:100")
    }

    @Test
    fun theTowerAreaIsTheFallbackWhenThereIsNoPosition() = runTest {
        val t = tracker()

        t.onSignal()

        assertThat(t.progress.value.getValue(SIM_A).area).isEqualTo(AreaKey.tower("001-01", 100L))
    }

    @Test
    fun aStaleFixIsNotUsed() = runTest {
        val t = tracker()
        fix = fixNow(ageMs = AreaLearningTracker.MAX_FIX_AGE_MS + 1)

        t.onSignal()

        assertThat(t.progress.value.getValue(SIM_A).area.kind).isEqualTo(AreaKey.Kind.TOWER)
    }

    @Test
    fun aFixThatIsNotTooOldIsUsed() = runTest {
        val t = tracker()
        fix = fixNow(ageMs = AreaLearningTracker.MAX_FIX_AGE_MS)

        t.onSignal()

        assertThat(t.progress.value.getValue(SIM_A).area.kind).isEqualTo(AreaKey.Kind.GPS)
    }

    @Test
    fun aFixFromTheFutureIsNotUsed() = runTest {
        val t = tracker()
        fix = fixNow(ageMs = -(AreaLearningTracker.MAX_FUTURE_SKEW_MS + 1))

        t.onSignal()

        assertThat(t.progress.value.getValue(SIM_A).area.kind).isEqualTo(AreaKey.Kind.TOWER)
    }

    @Test
    fun aFixWithASmallClockSkewIsUsed() = runTest {
        val t = tracker()
        fix = fixNow(ageMs = -AreaLearningTracker.MAX_FUTURE_SKEW_MS)

        t.onSignal()

        assertThat(t.progress.value.getValue(SIM_A).area.kind).isEqualTo(AreaKey.Kind.GPS)
    }

    @Test
    fun anUnknownPlaceGivesNoProgressNeitherLearnedNorLearning() = runTest {
        towers[0] = null
        val t = tracker()

        t.onSignal()

        assertThat(t.progress.value).isEmpty()
        assertThat(t.isLearned(SIM_A)).isNull()
        assertThat(db.rows).isEmpty()
    }

    @Test
    fun aTowerWithAReservedTrackingAreaIsNotAPlace() = runTest {
        towers[0] = ServingTower("001-01", 0L)
        val t = tracker()

        t.onSignal()

        assertThat(t.progress.value).isEmpty()
    }

    @Test
    fun anAreaIsLearnedAfterThreeDaysAndTheFlagReadsTrue() = runTest {
        val t = tracker()

        t.onSignal()
        assertThat(t.isLearned(SIM_A)).isFalse()
        nextDay()
        t.onSignal()
        assertThat(t.isLearned(SIM_A)).isFalse()
        nextDay()
        t.onSignal()

        assertThat(t.isLearned(SIM_A)).isTrue()
        assertThat(t.progress.value.getValue(SIM_A).daysSeen).isEqualTo(3)
    }

    @Test
    fun theSameSignalAgainDoesNoWork() = runTest {
        val t = tracker()
        t.onSignal()
        val writes = db.applyCalls

        repeat(20) { t.onSignal() }

        assertThat(db.applyCalls).isEqualTo(writes)
        assertThat(t.progress.value.getValue(SIM_A).daysSeen).isEqualTo(1)
    }

    @Test
    fun aSignalAfterMidnightCountsTheNewDay() = runTest {
        nowMs = T0 + 23 * HOUR + 59 * MINUTE
        val t = tracker()
        t.onSignal()

        nowMs += 2 * MINUTE
        t.onSignal()

        assertThat(t.progress.value.getValue(SIM_A).daysSeen).isEqualTo(2)
    }

    @Test
    fun travelBetweenAreasStartsTheNewAreaAndKeepsTheOldOneLearned() = runTest {
        val t = tracker()
        for (n in 0..2) {
            t.onSignal()
            nextDay()
        }
        assertThat(t.isLearned(SIM_A)).isTrue()

        towers[0] = ServingTower("001-01", 200L)
        t.onSignal()
        val inNewArea = t.progress.value.getValue(SIM_A)
        assertThat(inNewArea.area).isEqualTo(AreaKey.tower("001-01", 200L))
        assertThat(inNewArea.learned).isFalse()
        assertThat(inNewArea.daysSeen).isEqualTo(1)

        towers[0] = ServingTower("001-01", 100L)
        t.onSignal()
        assertThat(t.isLearned(SIM_A)).isTrue()
    }

    @Test
    fun anAreaStaysLearnedWhenGpsIsLostMidDay() = runTest {
        val t = tracker()
        for (n in 0..2) {
            fix = fixNow()
            t.onSignal()
            nextDay()
        }

        // GPS is lost: the fix gets old. The tower area was noted on each visit.
        fix = fixNow(ageMs = AreaLearningTracker.MAX_FIX_AGE_MS + 5_000L)
        t.onSignal()

        val progress = t.progress.value.getValue(SIM_A)
        assertThat(progress.area.kind).isEqualTo(AreaKey.Kind.TOWER)
        assertThat(progress.learned).isTrue()
    }

    @Test
    fun aGpsAreaThatIsNotLearnedShowsLearningEvenWhenTheTowerAreaIsLearned() = runTest {
        val t = tracker()
        for (n in 0..2) {
            t.onSignal()
            nextDay()
        }

        // First day with GPS: the GPS area is new, so it is the one that counts.
        fix = fixNow()
        t.onSignal()

        val progress = t.progress.value.getValue(SIM_A)
        assertThat(progress.area.kind).isEqualTo(AreaKey.Kind.GPS)
        assertThat(progress.learned).isFalse()
    }

    @Test
    fun aProcessKillLosesNoDay() = runTest {
        val first = tracker()
        first.onSignal()
        nextDay()
        first.onSignal()

        // A new process on the same tables.
        nextDay()
        val second = tracker()
        assertThat(second.isLearned(SIM_A)).isNull()
        second.onSignal()

        assertThat(second.isLearned(SIM_A)).isTrue()
    }

    @Test
    fun noSimTableYetClearsTheProgress() = runTest {
        val t = tracker()
        t.onSignal()
        assertThat(t.progress.value).isNotEmpty()

        slots = null
        t.onSignal()

        assertThat(t.progress.value).isEmpty()
    }

    @Test
    fun aSimThatLeavesLosesItsProgress() = runTest {
        slots = mapOf(0 to SIM_A, 1 to SIM_B)
        towers[1] = ServingTower("001-02", 7L)
        val t = tracker()
        t.onSignal()
        assertThat(t.progress.value.keys).containsExactly(SIM_A, SIM_B)

        slots = mapOf(0 to SIM_A)
        t.onSignal()

        assertThat(t.progress.value.keys).containsExactly(SIM_A)
    }

    @Test
    fun twoSimsLearnApartAndTheDeviceSlotIsIgnored() = runTest {
        slots = mapOf(0 to SIM_A, 1 to SIM_B, -1 to "device")
        towers[1] = ServingTower("001-02", 7L)
        val t = tracker()

        t.onSignal()

        assertThat(t.progress.value.keys).containsExactly(SIM_A, SIM_B)
        assertThat(t.progress.value.getValue(SIM_B).area).isEqualTo(AreaKey.tower("001-02", 7L))
    }

    @Test
    fun aFailedReadGivesNoProgressAndTheNextSignalRecovers() = runTest {
        db.failLoads = 1
        val t = tracker()

        t.onSignal()
        assertThat(t.progress.value).isEmpty()
        assertThat(t.isLearned(SIM_A)).isNull()

        t.onSignal()

        assertThat(t.progress.value.getValue(SIM_A).daysSeen).isEqualTo(1)
    }

    @Test
    fun aClockThatIsNotSetKeepsWhatIsShownAndWritesNothing() = runTest {
        val t = tracker()
        t.onSignal()
        val shown = t.progress.value

        nowMs = 1_000L
        t.onSignal()

        assertThat(t.progress.value).isEqualTo(shown)
        assertThat(db.rows).hasSize(1)
    }

    @Test
    fun theHolderGivesThePositionOnlyWhenLocationIsAllowed() {
        val holder = AreaPositionHolder()
        val fix = AreaPosition(5L, 1.0, 2.0)

        holder.setFix(fix)
        assertThat(holder.current()).isNull()
        holder.setAllowed(true)
        assertThat(holder.current()).isEqualTo(fix)
        holder.setAllowed(false)
        assertThat(holder.current()).isNull()
    }

    @Test
    fun theHolderRefusesAFixThatIsNotValid() {
        val holder = AreaPositionHolder()
        holder.setAllowed(true)

        holder.setFix(AreaPosition(5L, 1.0, 2.0))
        holder.setFix(AreaPosition(5L, Double.NaN, 2.0))
        assertThat(holder.current()).isNull()
        holder.setFix(AreaPosition(5L, 91.0, 2.0))
        assertThat(holder.current()).isNull()
        holder.setFix(AreaPosition(5L, 1.0, 181.0))
        assertThat(holder.current()).isNull()
        holder.setFix(AreaPosition(-1L, 1.0, 2.0))
        assertThat(holder.current()).isNull()
        holder.setFix(null)
        assertThat(holder.current()).isNull()
    }

    @Test
    fun theHolderVersionGoesUpAtEachChange() {
        val holder = AreaPositionHolder()
        val before = holder.version.value

        holder.setAllowed(true)
        holder.setFix(AreaPosition(5L, 1.0, 2.0))

        assertThat(holder.version.value).isEqualTo(before + 2)
    }

    private companion object {
        const val T0 = 1_795_392_000_000L
        const val HOUR = 3_600_000L
        const val MINUTE = 60_000L
        const val DAY = 24 * HOUR
        const val SIM_A = "aaaa456789abcdef0123456789abcdef"
        const val SIM_B = "bbbb456789abcdef0123456789abcdef"
    }
}
