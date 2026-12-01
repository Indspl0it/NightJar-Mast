package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.recorder.health.GapRecord
import dev.nightjar.mast.recorder.health.ModemHealthWriter
import dev.nightjar.mast.recorder.health.ModemRate
import dev.nightjar.mast.recorder.health.ModemRestart
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.ModemRateRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import javax.inject.Inject

/**
 * Writes the modem health recorder's rows to the store: `modem_rates`, `modem_restarts` and
 * `monitoring_gaps`. A write that fails throws, as the port says.
 *
 * `modem_rates.sim_id` and `monitoring_gaps.sim_id` have no foreign key: they hold the SIM slot,
 * and -1 for the whole modem. The gap records of the recorder are about the whole recorder, so
 * their SIM is null.
 */
class StoreModemHealthWriter @Inject constructor(
    private val dao: ModemHealthDao,
) : ModemHealthWriter {

    override suspend fun writeRates(rows: List<ModemRate>) {
        if (rows.isEmpty()) return
        dao.upsertRates(rows.map(::toRow))
    }

    override suspend fun writeRestart(restart: ModemRestart) {
        dao.insertRestart(toRow(restart))
    }

    override suspend fun writeGap(gap: GapRecord) {
        dao.insertGap(toRow(gap))
    }

    internal companion object {
        fun toRow(rate: ModemRate): ModemRateRow = ModemRateRow(
            tsMs = rate.tsMs,
            simId = if (rate.sim < 0) ModemRateRow.MODEM_WIDE else rate.sim.toLong(),
            msgClass = rate.msgClass,
            count = rate.count,
            bytes = rate.bytes,
        )

        fun toRow(restart: ModemRestart): ModemRestartRow = ModemRestartRow(
            tsMs = restart.tsMs,
            reason = restart.reason,
            ssrCount = null,
            cellKey = restart.cellKey,
            crashMarkerRef = restart.crashMarkerRef,
            eventId = null,
        )

        fun toRow(gap: GapRecord): MonitoringGapRow = MonitoringGapRow(
            startMs = minOf(gap.startMs, gap.endMs),
            endMs = maxOf(gap.startMs, gap.endMs),
            cause = gap.cause.key,
            simId = null,
        )
    }
}
