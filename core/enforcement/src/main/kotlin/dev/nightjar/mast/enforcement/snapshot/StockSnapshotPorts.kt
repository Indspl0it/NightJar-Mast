package dev.nightjar.mast.enforcement.snapshot

/** The answer of the bridge to a snapshot request. */
sealed interface SnapshotAnswer {
    /** The bridge answered with its snapshot state. */
    data class Reported(val report: SnapshotReport) : SnapshotAnswer

    /** The request did not reach the bridge, or the bridge refused it. [reason] holds no identifier. */
    data class Failed(val reason: String) : SnapshotAnswer
}

/**
 * The bridge side of the stock snapshot. The bridge owns the record. The app binds this port to the
 * bridge commands.
 */
interface StockSnapshotPort {
    /**
     * Starts or completes the snapshot of [scope]. [slot] is the SIM slot for [SnapshotScope.SIM]
     * and -1 for the global scope. [items] are the values that only the app can read.
     * [serialDigits] is the SIM serial number as digits, only for a chipset where the bridge cannot
     * read it. The bridge makes the SIM key from it at once and keeps only the key.
     */
    suspend fun begin(
        scope: SnapshotScope,
        slot: Int,
        items: List<StockItem>,
        serialDigits: ByteArray?,
    ): SnapshotAnswer

    /** Asks for the state of the snapshot. It never starts a snapshot. */
    suspend fun status(): SnapshotAnswer

    /**
     * Records the value of one setting before NightJar changes it. [slot] is -1 for a setting that
     * is not tied to a SIM. True only when the bridge kept the value.
     */
    suspend fun record(item: StockItem, slot: Int): Boolean
}

/**
 * Reads values that only the app can read, for the snapshot. Each source covers one family of
 * settings, so a feature adds its own source and no shared list changes.
 */
interface FrameworkStockSource {
    /**
     * The items of [scope] that this source knows. [slot] is the SIM slot for [SnapshotScope.SIM]
     * and -1 for the global scope. When [only] is not null, the source returns only items whose
     * key is in [only]: the live-read rule allows a later read only for an item that is unknown.
     * A source returns an unknown item when a read fails, and nothing when it does not apply.
     */
    suspend fun read(scope: SnapshotScope, slot: Int, only: Set<String>?): List<StockItem>
}

/** The SIM serial numbers and the slots that hold a SIM. A serial number never goes to a log. */
interface SimSerialSource {
    /** The slots that hold a SIM now. */
    suspend fun presentSlots(): List<Int>

    /** The serial number of the SIM in [slot] as digits, or null when it cannot be read. */
    suspend fun serialDigits(slot: Int): ByteArray?
}

/**
 * Starts the snapshot of the scope of a change. It never makes a change wait: the change runs at
 * once, and the caller reports a change that ran before its snapshot was finished.
 */
fun interface StockCaptureGate {
    /**
     * Starts the snapshot of the global scope and of [slot] when it is not answered yet, and returns
     * at once. True when both snapshots are already answered.
     */
    fun beforeChange(slot: Int?): Boolean

    companion object {
        /** Starts nothing and says the snapshot is ready, for tests and builds without a bridge. */
        val NONE: StockCaptureGate = StockCaptureGate { true }
    }
}

/**
 * Records, outside the app, the value of a setting before NightJar changes it. A change whose
 * value cannot be recorded still runs, and NightJar reports that the old value was not saved.
 */
fun interface StockPriorRecorder {
    /** True only when the prior of [item] is kept. [slot] is -1 for a setting that is not tied to a SIM. */
    suspend fun record(item: StockItem, slot: Int): Boolean

    companion object {
        /** Keeps nothing and says yes, for tests and builds without a bridge. */
        val NONE: StockPriorRecorder = object : StockPriorRecorder {
            override suspend fun record(item: StockItem, slot: Int): Boolean = true
        }
    }
}
