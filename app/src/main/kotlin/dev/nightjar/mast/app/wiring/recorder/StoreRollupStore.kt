package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.health.ModemRate
import dev.nightjar.mast.recorder.rollup.CellMinuteRollup
import dev.nightjar.mast.recorder.rollup.RateMinuteRollup
import dev.nightjar.mast.recorder.rollup.RollupSample
import dev.nightjar.mast.recorder.rollup.RollupStore
import dev.nightjar.mast.store.api.CellSampleRollupRow
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.ModemRateRollupRow
import dev.nightjar.mast.store.api.ModemRateRow
import dev.nightjar.mast.store.api.SampleDao
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * The rollup's view of the store: `cell_samples`, `modem_rates`, both rollup tables, and the
 * rollup cursor in `schema_meta`.
 *
 * The rollup works with SIM slot indexes. `cell_samples` and `cell_sample_rollups` hold `sims` row
 * ids, so this store reads the samples of the SIM in each slot now and writes each rollup to the
 * SIM in its slot now. Samples of a SIM that is no longer in a slot are not rolled up. A rollup of
 * a slot without a `sims` row is not written and is counted in [withoutSimRow].
 *
 * `modem_rates` and `modem_rate_rollups` hold the slot itself (-1 for the whole modem).
 */
class StoreRollupStore @Inject constructor(
    private val samples: SampleDao,
    private val health: ModemHealthDao,
    private val meta: EventDao,
    private val sims: SimIdTable,
    private val clock: Clock,
) : RollupStore {

    private val noSimRow = AtomicLong()

    /** Cell rollups not written because their slot had no `sims` row. */
    val withoutSimRow: Long get() = noSimRow.get()

    override suspend fun samples(fromMs: Long, toMs: Long): List<RollupSample> {
        if (toMs <= fromMs) return emptyList()
        ensureSims()
        val out = ArrayList<RollupSample>()
        for ((slot, simId) in sims.slots()) {
            samples.lastSampleBefore(simId, fromMs)?.let { out += toSample(it, slot) }
            samples.samples(simId, fromMs, toMs).mapTo(out) { toSample(it, slot) }
        }
        return out
    }

    override suspend fun rates(fromMs: Long, toMs: Long): List<ModemRate> {
        if (toMs <= fromMs) return emptyList()
        return health.rates(fromMs, toMs).map(::toRate)
    }

    override suspend fun upsertCellRollups(rows: List<CellMinuteRollup>) {
        if (rows.isEmpty()) return
        ensureSims()
        val mapped = rows.mapNotNull { rollup ->
            val simId = sims.simId(rollup.sim)
            if (simId == null) noSimRow.incrementAndGet()
            simId?.let { toRow(rollup, it) }
        }
        if (mapped.isNotEmpty()) samples.upsertRollups(mapped)
    }

    override suspend fun upsertRateRollups(rows: List<RateMinuteRollup>) {
        if (rows.isEmpty()) return
        health.upsertRateRollups(rows.map(::toRow))
    }

    /**
     * The rollup can run in a worker before the app follows the `sims` table. Then it reads the
     * rows once itself.
     */
    private suspend fun ensureSims() {
        if (!sims.awaitLoaded(SIMS_WAIT_MS)) sims.update(meta.observeSims().first(), clock.wallMs())
    }

    override suspend fun cursor(): Long? = meta.meta(CURSOR_KEY)?.toLongOrNull()

    override suspend fun saveCursor(endMs: Long) {
        meta.putMeta(CURSOR_KEY, endMs.toString())
    }

    internal companion object {
        /** The `schema_meta` key of the rollup cursor. */
        const val CURSOR_KEY: String = "recorder_rollup_cursor_ms"

        private const val SIMS_WAIT_MS: Long = 1_000L

        fun toSample(row: CellSampleRow, slot: Int): RollupSample = RollupSample(
            tsMs = row.tsMs,
            sim = slot,
            netType = row.netType,
            cellKey = row.cellKey,
            rsrp = row.rsrp,
            rsrq = row.rsrq,
            sinr = row.sinr,
            ta = row.ta,
        )

        fun toRate(row: ModemRateRow): ModemRate = ModemRate(
            tsMs = row.tsMs,
            sim = row.simId.coerceIn(ModemRateRow.MODEM_WIDE, Int.MAX_VALUE.toLong()).toInt(),
            msgClass = row.msgClass,
            count = row.count,
            bytes = row.bytes,
        )

        fun toRow(rollup: CellMinuteRollup, simId: Long): CellSampleRollupRow = CellSampleRollupRow(
            simId = simId,
            minuteMs = rollup.minuteMs,
            cellKey = rollup.cellKey,
            netType = rollup.netType,
            netTypeSeconds = rollup.netTypeSecondsJson,
            rsrpMin = rollup.rsrp?.min,
            rsrpMean = rollup.rsrp?.mean,
            rsrpMax = rollup.rsrp?.max,
            rsrqMin = rollup.rsrq?.min,
            rsrqMean = rollup.rsrq?.mean,
            rsrqMax = rollup.rsrq?.max,
            sinrMin = rollup.sinr?.min,
            sinrMean = rollup.sinr?.mean,
            sinrMax = rollup.sinr?.max,
            taMin = rollup.taMin,
            taMax = rollup.taMax,
            sampleCount = rollup.sampleCount,
        )

        fun toRow(rollup: RateMinuteRollup): ModemRateRollupRow = ModemRateRollupRow(
            minuteMs = rollup.minuteMs,
            simId = if (rollup.sim < 0) ModemRateRow.MODEM_WIDE else rollup.sim.toLong(),
            msgClass = rollup.msgClass,
            count = rollup.count,
            bytes = rollup.bytes,
        )
    }
}
