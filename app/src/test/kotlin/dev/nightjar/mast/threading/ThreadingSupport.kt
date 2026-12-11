package dev.nightjar.mast.threading

import dev.nightjar.mast.detection.bus.BusClock
import dev.nightjar.mast.detection.bus.BusConfig
import dev.nightjar.mast.detection.bus.ReorderingEventBus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source

// Synthetic test data only: test network 001-01, made-up cell IDs, no identities.

internal const val NS_PER_MS: Long = 1_000_000L

/** The reorder window of the bus under test, in milliseconds. The app runs the bus with no window. */
internal const val WINDOW_MS: Long = 250L

/**
 * The production event bus on the virtual clock of [TestScope]: the bus clock is the test
 * scheduler time, and each lane runs on its own test dispatcher of that scheduler. The scope of
 * the bus is the background scope, so the bus stops when the test ends.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.virtualBus(config: BusConfig = BusConfig(reorderWindowMs = WINDOW_MS)): ReorderingEventBus = ReorderingEventBus(
    scope = backgroundScope,
    config = config,
    clock = BusClock { testScheduler.currentTime * NS_PER_MS },
    laneDispatcher = { _ -> StandardTestDispatcher(testScheduler) },
    log = { _, _ -> },
)

/** A serving cell event of SIM [sim] with time [tsMs] and sequence [seq]. One source for all. */
internal fun cellEvent(sim: Int, tsMs: Long, seq: Long): NormalizedEvent = NormalizedEvent(
    seq = seq,
    ts_elapsed_ns = tsMs * NS_PER_MS,
    sim = sim,
    source = Source.SOURCE_F3,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    backend = "threading-test",
    ts_wall_ms = BASE_WALL_MS + tsMs,
    cell_observed = CellObserved(
        cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256L + sim),
        serving = true,
    ),
)

/** The order the bus promises inside one SIM for events of one source: time, then sequence. */
internal val TIME_THEN_SEQ: Comparator<NormalizedEvent> =
    compareBy<NormalizedEvent> { it.ts_elapsed_ns }.thenBy { it.seq }

/** An event as the subscriber got it, with the virtual time of the delivery. */
internal data class Delivered(val event: NormalizedEvent, val atMs: Long, val late: Boolean) {
    /** Milliseconds from the event time to the delivery. */
    val waitMs: Long get() = atMs - event.ts_elapsed_ns / NS_PER_MS
}

private const val BASE_WALL_MS: Long = 1_700_000_000_000L
