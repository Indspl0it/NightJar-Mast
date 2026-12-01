package dev.nightjar.mast.alerts.mute

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

/** An in-memory mute log with fault injection. */
private class FakeMuteLog : MuteLog {
    val rows = MutableStateFlow<List<MuteRecord>>(emptyList())
    var failInsert = false
    var failUnmute = false
    var failReads = 0
    var reads = 0
    private var nextId = 1L

    override suspend fun insert(record: MuteRecord): Long {
        if (failInsert) throw IOException("insert fails")
        val id = nextId++
        rows.value = listOf(record.copy(id = id)) + rows.value
        return id
    }

    override suspend fun unmute(id: Long, unmutedMs: Long): Boolean {
        if (failUnmute) throw IOException("unmute fails")
        val row = rows.value.firstOrNull { it.id == id } ?: return false
        rows.value = rows.value.map { if (it.id == id) row.copy(unmutedMs = unmutedMs) else it }
        return true
    }

    override fun observeAll(): Flow<List<MuteRecord>> = flow {
        reads++
        if (failReads > 0) {
            failReads--
            throw IOException("read fails")
        }
        rows.collect { emit(it) }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MuteRepositoryTest {
    private val day = 24L * 60L * 60L * 1_000L
    private val base = 1_700_000_000_000L

    private fun TestScope.repo(log: FakeMuteLog, clock: () -> Long = { base + testScheduler.currentTime }): MuteRepository {
        val repo = MuteRepository(log, backgroundScope, clock)
        repo.start()
        runCurrent()
        return repo
    }

    @Test
    fun muteWritesARowForEachDuration() = runTest {
        val log = FakeMuteLog()
        val repo = repo(log)
        val oneDay = repo.mute("dropped_to_2g", SimSlot(0), MuteDuration.ONE_DAY, MuteSource.INCIDENT)
        val sevenDays = repo.mute("silent_call_pattern", null, MuteDuration.SEVEN_DAYS, MuteSource.SETTINGS)
        val forever = repo.mute("forced_2g", SimSlot(1), MuteDuration.UNTIL_UNMUTED, MuteSource.SUGGESTION)

        assertThat(oneDay).isEqualTo(MuteResult.Muted(1L, base + day))
        assertThat(sevenDays).isEqualTo(MuteResult.Muted(2L, base + 7 * day))
        assertThat(forever).isEqualTo(MuteResult.Muted(3L, null))
        val written = log.rows.value.associateBy { it.id }
        assertThat(written.getValue(1L).source).isEqualTo(MuteSource.INCIDENT)
        assertThat(written.getValue(1L).sim).isEqualTo(SimSlot(0))
        assertThat(written.getValue(2L).sim).isNull()
        assertThat(written.getValue(3L).source).isEqualTo(MuteSource.SUGGESTION)
        assertThat(written.values.all { it.mutedMs == base && it.unmutedMs == null }).isTrue()
    }

    @Test
    fun muteUntilWritesTheGivenEndAndRefusesAnEndThatIsNotInTheFuture() = runTest {
        val log = FakeMuteLog()
        val repo = repo(log)
        val hour = 60L * 60L * 1_000L

        val oneHour = repo.muteUntil("encryption_off", null, base + hour, MuteSource.SETTINGS)
        val forever = repo.muteUntil("forced_2g", null, null, MuteSource.SETTINGS)
        val past = repo.muteUntil("service_dropped", null, base, MuteSource.SETTINGS)
        runCurrent()

        assertThat(oneHour).isEqualTo(MuteResult.Muted(1L, base + hour))
        assertThat(forever).isEqualTo(MuteResult.Muted(2L, null))
        assertThat(past).isEqualTo(MuteResult.Failed(MuteRepository.END_NOT_AFTER_NOW))
        assertThat(log.rows.value.map { it.signalId }).containsExactly("forced_2g", "encryption_off")
        assertThat(repo.active.value.isMuted("encryption_off", SimSlot(0), base + hour - 1)).isTrue()
        assertThat(repo.active.value.isMuted("encryption_off", SimSlot(0), base + hour)).isFalse()
    }

    @Test
    fun unmuteSetsTheUnmuteTimeAndKeepsTheRow() = runTest {
        val log = FakeMuteLog()
        val repo = repo(log)
        repo.mute("dropped_to_2g", null, MuteDuration.UNTIL_UNMUTED, MuteSource.SETTINGS)
        runCurrent()
        advanceTimeBy(5_000L)

        assertThat(repo.unmute(1L)).isEqualTo(UnmuteResult.UNMUTED)
        runCurrent()
        assertThat(log.rows.value).hasSize(1)
        assertThat(log.rows.value.single().unmutedMs).isEqualTo(base + 5_000L)
        assertThat(repo.active.value.mutes).isEmpty()
        assertThat(repo.unmute(1L)).isEqualTo(UnmuteResult.ALREADY_UNMUTED)
        assertThat(repo.unmute(99L)).isEqualTo(UnmuteResult.NOT_FOUND)
        assertThat(repo.unmute(0L)).isEqualTo(UnmuteResult.NOT_FOUND)
    }

    @Test
    fun aMuteEndsAtItsEndTimeForTheReaderThatAsksWithTheTime() = runTest {
        val log = FakeMuteLog()
        val repo = repo(log)
        assertThat(repo.active.value.known).isTrue()
        repo.mute("dropped_to_2g", SimSlot(0), MuteDuration.ONE_DAY, MuteSource.INCIDENT)
        runCurrent()
        assertThat(repo.active.value.isMuted("dropped_to_2g", SimSlot(0), base)).isTrue()
        assertThat(repo.active.value.isMuted("dropped_to_2g", SimSlot(1), base)).isFalse()

        assertThat(repo.active.value.isMuted("dropped_to_2g", SimSlot(0), base + day - 1L)).isTrue()
        assertThat(repo.active.value.isMuted("dropped_to_2g", SimSlot(0), base + day)).isFalse()
        assertThat(repo.active.value.activeAt(base + day)).isEmpty()
        // No timer runs: the published rows stay as they were, and the row in the log is not changed.
        advanceTimeBy(2 * day)
        runCurrent()
        assertThat(repo.active.value.mutes).hasSize(1)
        assertThat(log.rows.value.single().unmutedMs).isNull()
    }

    @Test
    fun allSimMuteCoversEverySlot() = runTest {
        val repo = repo(FakeMuteLog())
        repo.mute("forced_2g", null, MuteDuration.SEVEN_DAYS, MuteSource.SETTINGS)
        runCurrent()
        assertThat(repo.active.value.isMuted("forced_2g", SimSlot(0), base)).isTrue()
        assertThat(repo.active.value.isMuted("forced_2g", SimSlot(1), base)).isTrue()
        assertThat(repo.active.value.isMuted("forced_2g", null, base)).isTrue()
    }

    @Test
    fun unknownBeforeTheFirstReadMutesNothing() = runTest {
        val log = FakeMuteLog()
        log.failReads = 1
        val repo = MuteRepository(log, backgroundScope, { base + testScheduler.currentTime })
        assertThat(repo.active.value).isEqualTo(ActiveMutes.UNKNOWN)
        repo.start()
        runCurrent()
        assertThat(repo.active.value.known).isFalse()
        assertThat(repo.active.value.readFailed).isTrue()

        // No timer reads again, however long the wait.
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(log.reads).isEqualTo(1)

        // An event that can make the store readable reads it again.
        repo.refresh()
        runCurrent()
        assertThat(log.reads).isEqualTo(2)
        assertThat(repo.active.value.known).isTrue()
        assertThat(repo.active.value.readFailed).isFalse()
    }

    @Test
    fun duplicateMuteIsNotWrittenTwice() = runTest {
        val log = FakeMuteLog()
        val repo = repo(log)
        repo.mute("forced_2g", SimSlot(0), MuteDuration.SEVEN_DAYS, MuteSource.SETTINGS)
        runCurrent()
        assertThat(repo.mute("forced_2g", SimSlot(0), MuteDuration.ONE_DAY, MuteSource.INCIDENT))
            .isEqualTo(MuteResult.AlreadyMuted(1L, base + 7 * day))
        // A longer mute is a new row.
        assertThat(repo.mute("forced_2g", SimSlot(0), MuteDuration.UNTIL_UNMUTED, MuteSource.INCIDENT))
            .isEqualTo(MuteResult.Muted(2L, null))
        runCurrent()
        // Another SIM is another mute.
        assertThat(repo.mute("forced_2g", SimSlot(1), MuteDuration.ONE_DAY, MuteSource.INCIDENT))
            .isInstanceOf(MuteResult.Muted::class.java)
    }

    @Test
    fun invalidInputsAndFailures() = runTest {
        val log = FakeMuteLog()
        val repo = repo(log)
        for (bad in listOf("", " ", "Forced", "a".repeat(65), "x y", "दो")) {
            assertThat(repo.mute(bad, null, MuteDuration.ONE_DAY, MuteSource.SETTINGS)).isEqualTo(MuteResult.InvalidSignal)
        }
        log.failInsert = true
        assertThat(repo.mute("forced_2g", null, MuteDuration.ONE_DAY, MuteSource.SETTINGS))
            .isEqualTo(MuteResult.Failed("IOException"))
        log.failInsert = false
        repo.mute("forced_2g", null, MuteDuration.ONE_DAY, MuteSource.SETTINGS)
        runCurrent()
        log.failUnmute = true
        assertThat(repo.unmute(1L)).isEqualTo(UnmuteResult.FAILED)
        assertThat(repo.active.value.mutes).hasSize(1)
    }

    @Test
    fun clockBeforeTheEpochIsRefused() = runTest {
        val log = FakeMuteLog()
        var now = base
        val repo = repo(log) { now }
        repo.mute("forced_2g", null, MuteDuration.UNTIL_UNMUTED, MuteSource.SETTINGS)
        runCurrent()
        now = -5L
        assertThat(repo.mute("dropped_to_2g", null, MuteDuration.ONE_DAY, MuteSource.SETTINGS))
            .isEqualTo(MuteResult.ClockNotValid)
        assertThat(repo.unmute(1L)).isEqualTo(UnmuteResult.CLOCK_NOT_VALID)
    }

    @Test
    fun badRowsMuteNothingAndAreCounted() = runTest {
        val log = FakeMuteLog()
        log.rows.value = listOf(
            MuteRecord(1L, " ", null, base, null, MuteSource.SETTINGS),
            MuteRecord(2L, "forced_2g", null, -1L, null, MuteSource.SETTINGS),
            MuteRecord(3L, "forced_2g", null, base, base - 1L, MuteSource.SETTINGS),
            MuteRecord(4L, "dropped_to_2g", null, base, null, MuteSource.SETTINGS),
        )
        val repo = repo(log)
        assertThat(repo.active.value.skippedRows).isEqualTo(3)
        assertThat(repo.active.value.mutes.map { it.id }).containsExactly(4L)
    }

    @Test
    fun futureMuteStartsAtItsStartTime() = runTest {
        val log = FakeMuteLog()
        log.rows.value = listOf(MuteRecord(1L, "forced_2g", null, base + 10_000L, null, MuteSource.SETTINGS))
        val repo = repo(log)
        assertThat(repo.active.value.activeAt(base)).isEmpty()
        assertThat(repo.active.value.activeAt(base + 10_000L).map { it.id }).containsExactly(1L)
    }

    @Test
    fun aWallClockJumpShowsAtOnceBecauseEachReaderAsksWithTheClock() = runTest {
        val log = FakeMuteLog()
        var jump = 0L
        val repo = repo(log) { base + testScheduler.currentTime + jump }
        repo.mute("forced_2g", null, MuteDuration.SEVEN_DAYS, MuteSource.SETTINGS)
        runCurrent()
        assertThat(repo.active.value.isMuted("forced_2g", null, base + jump)).isTrue()
        jump = 8 * day
        assertThat(repo.active.value.isMuted("forced_2g", null, base + jump)).isFalse()
    }

    @Test
    fun startTwiceIsRefused() = runTest {
        val repo = MuteRepository(FakeMuteLog(), backgroundScope, { base })
        assertThat(repo.start()).isTrue()
        assertThat(repo.start()).isFalse()
    }

    @Test
    fun sourceKeysMatchTheStoreColumn() {
        assertThat(MuteSource.entries.map { it.key }).containsExactly("incident", "settings", "suggestion")
        for (s in MuteSource.entries) assertThat(MuteSource.fromKey(s.key)).isEqualTo(s)
        assertThat(MuteSource.fromKey("other")).isNull()
    }
}
