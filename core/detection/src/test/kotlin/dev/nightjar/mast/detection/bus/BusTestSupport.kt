package dev.nightjar.mast.detection.bus

import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source

internal const val MS: Long = 1_000_000L
internal const val WINDOW_MS: Long = 250L
internal const val WINDOW_NS: Long = WINDOW_MS * MS

/** A cell event with synthetic values only. */
internal fun event(
    tsNs: Long,
    seq: Long,
    source: Source = Source.SOURCE_QMI,
    sim: Int = 0,
): NormalizedEvent = NormalizedEvent(
    seq = seq,
    ts_elapsed_ns = tsNs,
    sim = sim,
    source = source,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    cell_observed = CellObserved(),
)

/** A key that names one event in assertions: time in ms, source number and sequence. */
internal fun NormalizedEvent.key(): String = "${ts_elapsed_ns / MS}/${source.value}/$seq"

internal class RecordingLog : BusLog {
    val messages: MutableList<Pair<String, Throwable?>> = mutableListOf()

    @Synchronized
    override fun warn(message: String, error: Throwable?) {
        messages += message to error
    }
}
