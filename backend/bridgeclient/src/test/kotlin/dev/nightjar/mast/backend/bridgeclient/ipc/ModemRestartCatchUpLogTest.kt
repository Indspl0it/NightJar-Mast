package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.security.NjLog
import nightjar.contract.v1.ModemRestartEntry
import nightjar.contract.v1.ModemRestartRecord
import org.junit.After
import org.junit.Before
import org.junit.Test

class ModemRestartCatchUpLogTest {
    private val lines = mutableListOf<Pair<NjLog.Level, String>>()
    private val previous = NjLog.sink

    @Before
    fun capture() {
        NjLog.sink = NjLog.Sink { level, _, message -> lines += level to message }
    }

    @After
    fun restore() {
        NjLog.sink = previous
    }

    private fun entry(wallMs: Long, afterCrash: Boolean) = ModemRestartEntry(
        elapsed_ns = wallMs * 1_000_000L,
        wall_ms = wallMs,
        after_crash = afterCrash,
        subsystem = "modem-secret-name",
    )

    @Test
    fun aLedgerCatchUpWritesOneInfoLineForEachMissedRestart() {
        val ledger = ModemRestartLedger()
        ledger.baseline(ModemRestartRecord(generation = 7L, count = 2L, recent = listOf(entry(2_000L, afterCrash = false))))
        val record = ModemRestartRecord(
            generation = 7L,
            count = 4L,
            recent = listOf(entry(3_000L, afterCrash = false), entry(4_000L, afterCrash = true)),
        )

        ModemRestartCatchUpLog.write(ledger.catchUp(record))

        assertThat(lines.map { it.first }).containsExactly(NjLog.Level.INFO, NjLog.Level.INFO)
        assertThat(lines.map { it.second }).containsExactly(
            "Caught up a missed modem restart: count 3, kind clean.",
            "Caught up a missed modem restart: count 4, kind after a crash.",
        ).inOrder()
    }

    @Test
    fun aRecordWithNothingNewWritesTheNothingMissedLine() {
        val ledger = ModemRestartLedger()
        val record = ModemRestartRecord(generation = 7L, count = 2L, recent = listOf(entry(2_000L, afterCrash = false)))
        ledger.baseline(record)

        ModemRestartCatchUpLog.write(ledger.catchUp(record))

        assertThat(lines.map { it.second }).containsExactly(ModemRestartCatchUpLog.NOTHING_MISSED)
    }

    @Test
    fun missedRestartsWriteOneLineEachAndNoName() {
        val missed = listOf(
            MissedRestart(entry(1_000L, afterCrash = false), generation = 7L, countAfter = 3L),
            MissedRestart(entry(2_000L, afterCrash = true), generation = 7L, countAfter = 4L, unseenBefore = 2),
        )

        ModemRestartCatchUpLog.write(missed)

        assertThat(lines.map { it.first }).containsExactly(NjLog.Level.INFO, NjLog.Level.INFO)
        assertThat(lines.map { it.second }).containsExactly(
            "Caught up a missed modem restart: count 3, kind clean.",
            "Caught up a missed modem restart: count 4, kind after a crash, 2 older without entry.",
        ).inOrder()
        assertThat(lines.none { it.second.contains("secret") }).isTrue()
    }

    @Test
    fun anEmptyCatchUpWritesTheNothingMissedLine() {
        ModemRestartCatchUpLog.write(emptyList())

        assertThat(lines.map { it.second }).containsExactly(ModemRestartCatchUpLog.NOTHING_MISSED)
    }
}
