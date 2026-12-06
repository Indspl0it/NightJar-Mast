package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.baseline.store.BaselineStore
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.baseline.stats.BaselineKey as StatsKey

/** Puts the producer samples into the baseline store, which holds them during open incidents. */
class BaselineStoreSink(private val store: BaselineStore) : BaselineSink {
    override fun addCount(key: StatsKey, atMs: Long, amount: Long) {
        store.addCount(key, atMs, amount)
    }

    override fun addTrials(key: StatsKey, atMs: Long, successes: Long, trials: Long) {
        store.addTrials(key, atMs, successes, trials)
    }

    override fun addExposure(key: StatsKey, fromMs: Long, toMs: Long) {
        store.addExposure(key, fromMs, toMs)
    }

    override fun incidentOpened(iccidHash: String, id: IncidentId) {
        store.incidentOpened(iccidHash, id)
    }

    override fun incidentClosed(iccidHash: String, id: IncidentId, verdict: Verdict?) {
        store.incidentClosed(iccidHash, id, verdict)
    }

    override fun incidentsReconciled() {
        store.incidentsReconciled()
    }
}
