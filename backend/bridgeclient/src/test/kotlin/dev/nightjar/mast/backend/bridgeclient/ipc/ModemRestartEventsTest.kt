package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.ModemCrash.ModemState
import nightjar.contract.v1.ModemRestartEntry
import org.junit.Test

class ModemRestartEventsTest {
    private fun entry(wallMs: Long, afterCrash: Boolean) = ModemRestartEntry(
        elapsed_ns = 50_000_000_000L,
        wall_ms = wallMs,
        crash_ts_elapsed_ns = if (afterCrash) 48_000_000_000L else 0L,
        after_crash = afterCrash,
        devcoredump = afterCrash,
        crash_marker_seq = if (afterCrash) 33L else 0L,
        subsystem = "modem",
    )

    private fun build(missed: List<MissedRestart>) = ModemRestartEvents.build(
        missed = missed,
        backend = "app",
        schemaMinor = 0,
        nowElapsedNs = 100_000_000_000L,
        nowWallMs = 100_000L,
        firstSeq = 500L,
    )

    @Test
    fun theNewestRestartEventCarriesTheNumberOfRestartsWithoutAnEvent() {
        val events = build(
            listOf(
                MissedRestart(entry(60_000L, afterCrash = true), 9L, 11L, unseenBefore = 0),
                MissedRestart(entry(70_000L, afterCrash = false), 9L, 12L, unseenBefore = 9),
            ),
        )

        // Crash and restart of the first, restart of the second.
        assertThat(events.map { it.modem_crash!!.to_state }).containsExactly(
            ModemState.MODEM_STATE_CRASHED,
            ModemState.MODEM_STATE_RUNNING,
            ModemState.MODEM_STATE_RUNNING,
        ).inOrder()
        assertThat(events.map { it.modem_crash!!.unseen_restarts }).containsExactly(0, 0, 9).inOrder()
        assertThat(events.map { it.seq }).containsExactly(500L, 501L, 502L).inOrder()
    }

    @Test
    fun theEventsHaveTheRealWallTimeAndTheCrashMarkerData() {
        val events = build(listOf(MissedRestart(entry(60_000L, afterCrash = true), 9L, 11L)))
        val crash = events[0]
        val restart = events[1]

        // The crash came 2 s before the restart in the same boot.
        assertThat(crash.ts_wall_ms).isEqualTo(58_000L)
        assertThat(restart.ts_wall_ms).isEqualTo(60_000L)
        assertThat(crash.modem_crash!!.devcoredump).isTrue()
        assertThat(crash.modem_crash!!.restart_count).isEqualTo(10L)
        assertThat(restart.modem_crash!!.restart_count).isEqualTo(11L)
        assertThat(restart.modem_crash!!.restart_generation).isEqualTo(9L)
        // 40 s before now on both clocks.
        assertThat(restart.ts_elapsed_ns).isEqualTo(60_000_000_000L)
        assertThat(restart.modem_crash!!.from_state).isEqualTo(ModemState.MODEM_STATE_CRASHED)
    }

    @Test
    fun theEventsHaveTheRealSubsystemAndTheCrashMarkerOfTheRecord() {
        val events = build(listOf(MissedRestart(entry(60_000L, afterCrash = true), 9L, 1L)))

        assertThat(events.map { it.modem_crash!!.subsystem }).containsExactly("modem", "modem")
        // The crash and the restart both link to the snapshot of the crash.
        assertThat(events.map { it.modem_crash!!.crash_marker_seq }).containsExactly(33L, 33L)
    }

    @Test
    fun aRestartWithoutACrashHasNoMarkerAndAnOlderRecordEntryKeepsABlankSubsystem() {
        val planned = build(listOf(MissedRestart(entry(60_000L, afterCrash = false), 9L, 1L))).single()
        assertThat(planned.modem_crash!!.crash_marker_seq).isEqualTo(0L)
        assertThat(planned.modem_crash!!.from_state).isEqualTo(ModemState.MODEM_STATE_OFFLINE)

        val noName = entry(60_000L, afterCrash = false).copy(subsystem = "")
        val events = build(listOf(MissedRestart(noName, 9L, 1L)))
        assertThat(events.single().modem_crash!!.subsystem).isEmpty()
    }

    @Test
    fun aRestartBeforeThisBootHasANonNegativeElapsedTimeAndAnOrderedPair() {
        val old = entry(wallMs = 1_000L, afterCrash = true)
        val events = build(listOf(MissedRestart(old, 9L, 1L)))

        assertThat(events.all { it.ts_elapsed_ns >= 0L }).isTrue()
        assertThat(events[0].ts_elapsed_ns).isAtMost(events[1].ts_elapsed_ns)
    }
}
