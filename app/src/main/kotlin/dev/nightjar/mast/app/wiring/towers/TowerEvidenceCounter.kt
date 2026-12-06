package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerEvidence
import dev.nightjar.mast.core.api.model.tower.TowerStateMark
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter

/**
 * Counts, for each tower, the signals of the incidents that name it. The state of a tower comes from
 * these counts (see `TowerStateRules.stateOfEvidence`). Pure, for tests.
 *
 * Rules:
 * - Only incidents with a Suspicious or Threat verdict take part. An Info incident, and an incident
 *   that a harmless-cause gate lowered to Info, name a tower but never raise its state.
 * - A signal counts for the tower of its own cell key. A signal key counts once for a tower, with its
 *   strongest class, whatever the number of incidents that hold it. Corroboration signals do not count.
 * - An incident whose signals carry no cell key cannot say which tower they are about. It counts for
 *   each cell that it lists as its verdict says: Threat as 2 strong signals, Suspicious as 1 strong
 *   signal. A signal with another cell key than a listed cell never counts for the listed cell.
 * - A tower with a user decision (the user took the app's mark off, or trusted the tower) counts only
 *   the evidence that is newer than the decision: a signal with a time after it, and an incident
 *   without cell keys that ended after it. The evidence that the user saw when deciding never marks
 *   the tower again. See [decisionTimes].
 *
 * Every screen and the recorder use this one counter on the same list of alert incidents (see
 * `IncidentStore.listAlerts`), so the list, the detail and the stored mark agree.
 */
internal object TowerEvidenceCounter {

    /**
     * The evidence of each tower that an alert incident names, by canonical cell key.
     *
     * @param decidedAtMs the time of the user decision of each tower that has one, by canonical cell key
     *   (see [decisionTimes]). Evidence at or before that time does not count for the tower.
     */
    fun count(incidents: List<Incident>, decidedAtMs: Map<String, Long> = emptyMap()): Map<String, TowerEvidence> {
        val classes = HashMap<String, HashMap<String, SignalClass>>()
        val floors = HashMap<String, Int>()
        for (incident in incidents) {
            if (incident.verdict == Verdict.INFO) continue
            var attributed = false
            for (finding in incident.signals) {
                val cell = finding.cellKey?.let(CellKeys::fromProto) ?: continue
                attributed = true
                if (finding.signalClass == SignalClass.CORROBORATION) continue
                val decided = decidedAtMs[cell]
                if (decided != null && finding.tsEpochMs <= decided) continue
                val perKey = classes.getOrPut(cell) { HashMap() }
                val prior = perKey[finding.signalKey]
                if (prior == null || rank(finding.signalClass) > rank(prior)) perKey[finding.signalKey] = finding.signalClass
            }
            if (attributed) continue
            val strong = if (incident.verdict == Verdict.LIKELY_ATTACK) STRONG_FOR_THREAT else STRONG_FOR_SUSPICIOUS
            for (cell in incident.cells.mapNotNull(CellKeys::fromProto)) {
                val decided = decidedAtMs[cell]
                if (decided != null && incident.endEpochMs <= decided) continue
                floors[cell] = maxOf(floors[cell] ?: 0, strong)
            }
        }
        val out = HashMap<String, TowerEvidence>()
        for (cell in classes.keys + floors.keys) {
            val counted = TowerEvidence.of(classes[cell]?.values.orEmpty())
            val floor = floors[cell] ?: 0
            // A floor never lowers a count that the signals made: it only adds the strong signals that are missing.
            out[cell] = counted.copy(strong = maxOf(counted.strong, floor))
        }
        return out
    }

    /**
     * The time of the user decision of each tower in [marks], by canonical cell key. Only a row that
     * the user set counts: an app mark is not a decision.
     */
    fun decisionTimes(marks: Collection<TowerStateMark>): Map<String, Long> =
        marks.filter { it.setBy == TowerStateSetter.USER }.associate { it.cellKey to it.setAtMs }

    private fun rank(signalClass: SignalClass): Int = when (signalClass) {
        SignalClass.STRONG -> 3
        SignalClass.MEDIUM -> 2
        SignalClass.WEAK -> 1
        SignalClass.CORROBORATION -> 0
    }

    private const val STRONG_FOR_THREAT = 2
    private const val STRONG_FOR_SUSPICIOUS = 1
}
