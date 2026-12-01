package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.ModemCrash.ModemState
import nightjar.contract.v1.ModemRestartEntry
import nightjar.contract.v1.ModemRestartRecord
import nightjar.contract.v1.NormalizedEvent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModemRestartLedgerTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun entry(wallMs: Long, afterCrash: Boolean = false) = ModemRestartEntry(
        elapsed_ns = wallMs * 1_000_000L,
        wall_ms = wallMs,
        crash_ts_elapsed_ns = if (afterCrash) wallMs * 1_000_000L - 2_000_000_000L else 0L,
        after_crash = afterCrash,
    )

    /** A record of [count] restarts in [generation], with the newest entries at 1000, 2000 ... */
    private fun record(generation: Long, count: Long, entries: Int = count.coerceAtMost(8L).toInt()) =
        ModemRestartRecord(
            generation = generation,
            count = count,
            recent = (count - entries + 1..count).map { entry(it * 1_000L) },
        )

    private fun event(from: ModemState, to: ModemState, generation: Long, count: Long) = NormalizedEvent(
        modem_crash = ModemCrash(
            from_state = from,
            to_state = to,
            restart_generation = generation,
            restart_count = count,
        ),
    )

    private fun restartEvent(generation: Long, count: Long) =
        event(ModemState.MODEM_STATE_CRASHED, ModemState.MODEM_STATE_RUNNING, generation, count)

    @Test
    fun theFirstRecordIsABaselineAndMakesNoMissedRestart() {
        val ledger = ModemRestartLedger()

        assertThat(ledger.catchUp(record(5L, 4L))).isEmpty()
        assertThat(ledger.total()).isEqualTo(0L)
    }

    @Test
    fun restartsAfterTheMarkAreMissedOldestFirstWithTheirOwnNumber() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 4L, 4L)))

        val missed = ledger.catchUp(record(5L, 6L))

        assertThat(missed.map { it.countAfter }).containsExactly(5L, 6L).inOrder()
        assertThat(missed.map { it.entry.wall_ms }).containsExactly(5_000L, 6_000L).inOrder()
        assertThat(missed.map { it.generation }).containsExactly(5L, 5L)
        assertThat(ledger.total()).isEqualTo(6L)
    }

    @Test
    fun theSameRecordTwiceMakesNothingTheSecondTime() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 4L, 4L)))
        val record = record(5L, 6L)

        assertThat(ledger.catchUp(record)).hasSize(2)
        assertThat(ledger.catchUp(record)).isEmpty()
        assertThat(ledger.total()).isEqualTo(6L)
    }

    @Test
    fun aRestartSeenLiveIsNotMissedAtTheNextConnection() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 4L, 4L)))

        assertThat(ledger.process(restartEvent(5L, 5L))).isTrue()
        assertThat(ledger.total()).isEqualTo(5L)
        assertThat(ledger.catchUp(record(5L, 5L))).isEmpty()
        assertThat(ledger.total()).isEqualTo(5L)
    }

    @Test
    fun aLiveRestartAndAMissedOneAreCountedOnceEach() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 4L, 10L)))

        ledger.process(restartEvent(5L, 5L))
        val missed = ledger.catchUp(record(5L, 7L))

        assertThat(missed.map { it.countAfter }).containsExactly(6L, 7L).inOrder()
        assertThat(ledger.total()).isEqualTo(13L)
    }

    @Test
    fun aReplayedEventOfAnAlreadyCountedRestartDoesNotCountAgain() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 4L, 4L)))

        ledger.process(restartEvent(5L, 5L))
        // The same event again, as a replay after a reconnect would bring it.
        assertThat(ledger.process(restartEvent(5L, 5L))).isTrue()

        assertThat(ledger.total()).isEqualTo(5L)
    }

    @Test
    fun aCrashEventDoesNotCountButCarriesTheGeneration() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 4L, 4L)))

        ledger.process(event(ModemState.MODEM_STATE_RUNNING, ModemState.MODEM_STATE_CRASHED, 5L, 4L))

        assertThat(ledger.total()).isEqualTo(4L)
    }

    @Test
    fun aNewGenerationCountsAllItsRestartsAsMissed() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(1L, 10L, 10L)))

        val missed = ledger.catchUp(record(2L, 3L))

        assertThat(missed.map { it.countAfter }).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(missed.map { it.generation }.toSet()).containsExactly(2L)
        assertThat(ledger.total()).isEqualTo(13L)
    }

    @Test
    fun moreMissedRestartsThanEntriesCountInTheTotalButHaveNoEntry() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 3L, 3L)))

        val missed = ledger.catchUp(record(5L, 20L))

        assertThat(missed).hasSize(8)
        assertThat(missed.first().countAfter).isEqualTo(13L)
        assertThat(missed.last().countAfter).isEqualTo(20L)
        assertThat(ledger.total()).isEqualTo(20L)
        // 17 restarts came, 8 have an entry: the newest carries the 9 that have none.
        assertThat(missed.map { it.unseenBefore }).containsExactly(0, 0, 0, 0, 0, 0, 0, 9).inOrder()
    }

    @Test
    fun noRestartIsUnseenWhenEveryOneHasAnEntry() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 4L, 4L)))

        assertThat(ledger.catchUp(record(5L, 6L)).map { it.unseenBefore }).containsExactly(0, 0)
    }

    @Test
    fun theUnseenNumberStopsAtTheLargestInt() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 1L, 1L)))

        val missed = ledger.catchUp(ModemRestartRecord(generation = 5L, count = -1L, recent = listOf(entry(1_000L))))

        assertThat(missed.single().unseenBefore).isEqualTo(Int.MAX_VALUE)
    }

    @Test
    fun aCountThatFellInOneGenerationMakesNothingAndTheMarkFollowsTheRecord() {
        val store = MemoryMarkStore(ModemRestartMark(5L, 9L, 9L))
        val ledger = ModemRestartLedger(store)

        assertThat(ledger.catchUp(record(5L, 2L))).isEmpty()
        assertThat(ledger.total()).isEqualTo(9L)
        assertThat(store.value).isEqualTo(ModemRestartMark(5L, 2L, 9L))
        // The next restart is then counted.
        assertThat(ledger.catchUp(record(5L, 3L))).hasSize(1)
        assertThat(ledger.total()).isEqualTo(10L)
    }

    @Test
    fun aRecordWithGenerationZeroIsIgnored() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 1L, 1L)))

        assertThat(ledger.catchUp(ModemRestartRecord(generation = 0L, count = 9L))).isEmpty()
        assertThat(ledger.total()).isEqualTo(1L)
    }

    @Test
    fun theLargestCountsAreUnsignedAndTheTotalStops() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 1L, Long.MAX_VALUE - 1)))

        // The count -1 is the largest unsigned number.
        val missed = ledger.catchUp(ModemRestartRecord(generation = 5L, count = -1L, recent = listOf(entry(1_000L))))

        assertThat(missed).hasSize(1)
        assertThat(ledger.total()).isEqualTo(Long.MAX_VALUE)
    }

    @Test
    fun eventsOfAnOlderBridgeWithoutANumberCountOncePerRestart() {
        val ledger = ModemRestartLedger()

        ledger.process(restartEvent(0L, 0L))
        ledger.process(event(ModemState.MODEM_STATE_RUNNING, ModemState.MODEM_STATE_CRASHED, 0L, 0L))
        ledger.process(event(ModemState.MODEM_STATE_OFFLINE, ModemState.MODEM_STATE_RUNNING, 0L, 0L))
        ledger.process(event(ModemState.MODEM_STATE_RUNNING, ModemState.MODEM_STATE_RUNNING, 0L, 0L))

        assertThat(ledger.total()).isEqualTo(2L)
    }

    @Test
    fun eventsThatAreNotModemEventsPassUntouched() {
        val ledger = ModemRestartLedger()

        assertThat(ledger.process(NormalizedEvent())).isTrue()
        assertThat(ledger.total()).isEqualTo(0L)
    }

    @Test
    fun realEventsOfARestartThatWasMadeUpAreDropped() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 4L, 4L)))
        ledger.catchUp(record(5L, 6L))

        // The crash that came before restart 5 carries 4, the restart carries 5.
        val crashBefore5 = event(ModemState.MODEM_STATE_RUNNING, ModemState.MODEM_STATE_CRASHED, 5L, 4L)
        assertThat(ledger.process(crashBefore5)).isFalse()
        assertThat(ledger.process(restartEvent(5L, 5L))).isFalse()
        assertThat(ledger.process(restartEvent(5L, 6L))).isFalse()
        // A restart after the made-up range, and one of another generation, pass.
        assertThat(ledger.process(restartEvent(5L, 7L))).isTrue()
        assertThat(ledger.process(restartEvent(6L, 1L))).isTrue()
        assertThat(ledger.total()).isEqualTo(6L + 1L + 1L)
    }

    @Test
    fun theMarkSurvivesANewLedgerAndTheTotalNeverFalls() {
        val file = File(folder.root, "mark")
        val first = ModemRestartLedger(FileModemRestartMarkStore(file))
        first.baseline(record(5L, 2L))
        first.process(restartEvent(5L, 3L))
        first.process(restartEvent(5L, 4L))

        val second = ModemRestartLedger(FileModemRestartMarkStore(file))

        assertThat(second.total()).isEqualTo(2L)
        assertThat(second.catchUp(record(5L, 5L)).map { it.countAfter }).containsExactly(5L)
        assertThat(second.total()).isEqualTo(3L)
    }

    @Test
    fun aFailedSaveIsCountedAndTheCountInMemoryStaysRight() {
        val ledger = ModemRestartLedger(
            object : ModemRestartMarkStore {
                override fun load(): ModemRestartMark? = ModemRestartMark(5L, 1L, 1L)

                override fun save(mark: ModemRestartMark): Boolean = false
            },
        )

        ledger.process(restartEvent(5L, 2L))

        assertThat(ledger.total()).isEqualTo(2L)
        assertThat(ledger.saveFailures).isEqualTo(1L)
    }

    @Test
    fun baselineChangesNothingWhenAMarkExists() {
        val ledger = ModemRestartLedger(MemoryMarkStore(ModemRestartMark(5L, 4L, 4L)))

        ledger.baseline(record(9L, 50L))

        assertThat(ledger.catchUp(record(5L, 5L))).hasSize(1)
    }

    @Test
    fun theFileStoreRefusesDamagedText() {
        val file = File(folder.root, "mark")
        val store = FileModemRestartMarkStore(file)
        assertThat(store.load()).isNull()

        for (bad in listOf("", "1 2", "a b c", "1 2 -3", "1 2 3 4")) {
            file.writeText(bad)
            assertThat(store.load()).isNull()
        }
        file.writeText("x".repeat(500))
        assertThat(store.load()).isNull()
    }

    @Test
    fun theFileStoreRoundTripsAndKeepsTheOldMarkWhenTheDirectoryIsGone() {
        val file = File(folder.root, "mark")
        val store = FileModemRestartMarkStore(file)

        assertThat(store.save(ModemRestartMark(-7L, -1L, 12L))).isTrue()
        assertThat(store.load()).isEqualTo(ModemRestartMark(-7L, -1L, 12L))

        val lost = FileModemRestartMarkStore(File(folder.root, "no/such/dir/mark"))
        assertThat(lost.save(ModemRestartMark(1L, 1L, 1L))).isFalse()
    }
}

/** A mark in memory, as a file that survives a ledger. */
internal class MemoryMarkStore(@Volatile var value: ModemRestartMark? = null) : ModemRestartMarkStore {
    override fun load(): ModemRestartMark? = value

    override fun save(mark: ModemRestartMark): Boolean {
        value = mark
        return true
    }
}
