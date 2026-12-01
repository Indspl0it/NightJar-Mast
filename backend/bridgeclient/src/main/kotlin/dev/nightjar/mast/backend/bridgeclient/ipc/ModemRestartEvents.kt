package dev.nightjar.mast.backend.bridgeclient.ipc

import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source

/**
 * Makes the `ModemCrash` events of the modem restarts that came while the app did not see the
 * live stream (see [ModemRestartLedger.catchUp]). Each event has the time of the restart from
 * the record of the bridge, so the detectors, the restart counter, the reconcile trigger and the
 * health recorder handle it like a live one. A restart that followed a crash gets two events:
 * the crash and the restart.
 *
 * The events say that the client made them: source app and backend [backend]. The time of an
 * event is the wall-clock time from the record. The elapsed-realtime time is worked out from it
 * and is never later than now and never negative.
 */
object ModemRestartEvents {
    private const val NANOS_PER_MILLI = 1_000_000L
    // An entry from an older record has no name. A blank name is the modem of the device profile.
    private const val UNKNOWN_SUBSYSTEM = ""

    /**
     * @param missed The restarts, oldest first.
     * @param backend The backend name of the client.
     * @param schemaMinor Event schema minor version.
     * @param nowElapsedNs Elapsed-realtime clock now.
     * @param nowWallMs Wall clock now.
     * @param firstSeq Sequence number of the first event. Each event takes the next one.
     */
    fun build(
        missed: List<MissedRestart>,
        backend: String,
        schemaMinor: Int,
        nowElapsedNs: Long,
        nowWallMs: Long,
        firstSeq: Long,
    ): List<NormalizedEvent> {
        val events = ArrayList<NormalizedEvent>(missed.size * 2)
        var seq = firstSeq
        fun add(wallMs: Long, crash: ModemCrash) {
            val sinceMs = (nowWallMs - wallMs).coerceAtLeast(0L)
            val elapsed = (nowElapsedNs - sinceMs * NANOS_PER_MILLI).coerceIn(0L, maxOf(nowElapsedNs, 0L))
            events += NormalizedEvent(
                seq = seq,
                ts_elapsed_ns = elapsed,
                sim = -1,
                source = Source.SOURCE_APP,
                confidence = Confidence.CONFIDENCE_HIGH,
                backend = backend,
                ts_wall_ms = wallMs,
                schema_minor = schemaMinor,
                modem_crash = crash,
            )
            seq++
        }
        for (restart in missed) {
            val entry = restart.entry
            // The real remote processor name from the record, so the detectors match it to the
            // device profile as they do for a live event.
            val subsystem = entry.subsystem.ifEmpty { UNKNOWN_SUBSYSTEM }
            if (entry.after_crash) {
                // The time of the crash: before the restart by the gap that the record keeps, when
                // the crash came in the same boot. Otherwise the time of the restart.
                val gapNs = entry.elapsed_ns - entry.crash_ts_elapsed_ns
                val crashWallMs = if (entry.crash_ts_elapsed_ns != 0L && gapNs in 0..entry.elapsed_ns) {
                    entry.wall_ms - gapNs / NANOS_PER_MILLI
                } else {
                    entry.wall_ms
                }
                add(
                    crashWallMs,
                    ModemCrash(
                        subsystem = subsystem,
                        from_state = ModemCrash.ModemState.MODEM_STATE_RUNNING,
                        to_state = ModemCrash.ModemState.MODEM_STATE_CRASHED,
                        devcoredump = entry.devcoredump,
                        crash_marker_seq = entry.crash_marker_seq,
                        restart_generation = restart.generation,
                        restart_count = restart.countAfter - 1,
                    ),
                )
            }
            add(
                entry.wall_ms,
                ModemCrash(
                    subsystem = subsystem,
                    crash_marker_seq = entry.crash_marker_seq,
                    from_state = if (entry.after_crash) {
                        ModemCrash.ModemState.MODEM_STATE_CRASHED
                    } else {
                        ModemCrash.ModemState.MODEM_STATE_OFFLINE
                    },
                    to_state = ModemCrash.ModemState.MODEM_STATE_RUNNING,
                    devcoredump = entry.devcoredump,
                    restart_generation = restart.generation,
                    restart_count = restart.countAfter,
                    unseen_restarts = restart.unseenBefore,
                ),
            )
        }
        return events
    }
}
