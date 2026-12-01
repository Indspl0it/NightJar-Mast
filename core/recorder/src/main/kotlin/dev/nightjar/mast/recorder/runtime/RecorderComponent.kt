package dev.nightjar.mast.recorder.runtime

import dev.nightjar.mast.core.api.service.platform.PrefCodec
import dev.nightjar.mast.core.api.service.platform.PrefKey
import nightjar.contract.v1.MonitoringGap

/**
 * One part of the recorder, for example the event sink or a sampler. The [RecorderController]
 * runs every component while monitoring is on and cancels it when monitoring goes off.
 *
 * Recorded data stays on the phone. A component writes only to the local store.
 */
interface RecorderComponent {
    /** A short stable name for counters, in lower snake case. Never an identifier of the user. */
    val name: String

    /**
     * Records until the coroutine is cancelled. A component that throws is started again after a
     * back-off. A component that returns is done and is not started again in this session.
     */
    suspend fun run()
}

/**
 * A time without recording that the recorder found at start: the app process died, or the phone
 * started again, while monitoring was on.
 *
 * @property startWallMs the last time the recorder is known to have run (its last heartbeat), or
 *   null when the heartbeat file could not be read. Null never means "no gap".
 * @property endWallMs when the recorder started again.
 * @property startElapsedNs the start on the elapsed clock, or null when the gap spans a reboot or
 *   its start is not known. The elapsed clock starts again at each boot.
 * @property endElapsedNs the end on the elapsed clock of the current boot.
 * @property reason why the recorder did not record.
 */
data class RecorderGap(
    val startWallMs: Long?,
    val endWallMs: Long,
    val startElapsedNs: Long?,
    val endElapsedNs: Long,
    val reason: MonitoringGap.Reason,
)

/** Receives the gaps that the recorder finds at start. The health recorder writes them. */
fun interface MonitoringGapSink {
    suspend fun report(gap: RecorderGap)
}

/** The preferences of the recorder. */
object RecorderPrefs {
    /** True while monitoring is on. Monitoring is on by default. */
    val MONITORING_ON: PrefKey<Boolean> = PrefKey("recorder.monitoring_on", true, PrefCodec.BOOLEAN)
}
