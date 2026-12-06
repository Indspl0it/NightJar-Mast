package dev.nightjar.mast.core.api.model.detection

import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The layer of a row. The verdict decides it.
 *
 * - [ALERT]: the verdict is Suspicious or Threat. It notifies. It is always shown.
 * - [INFO]: the verdict is Info. It never notifies. Repeats fold into one row, see [InfoFold].
 *
 * A third layer, the record (cell change, network type, NightJar change), has no rows. It shows
 * only in lanes and charts.
 *
 * @since apiLevel 2
 */
public enum class AlertLayer {
    ALERT,
    INFO,
}

/** The layer of an incident with this verdict. */
public val Verdict.layer: AlertLayer
    get() = if (this == Verdict.INFO) AlertLayer.INFO else AlertLayer.ALERT

/**
 * One folded Info row: every Info incident of one type, for the same SIM set, that started on one
 * local calendar day.
 *
 * The full detail of an Info incident stays for 7 days. After that the store keeps only the daily
 * count of the fold, for 1 year. A fold that comes from a daily count has no [incidentIds].
 *
 * @property day the local calendar day on which the folded incidents started.
 * @property type the incident type. It gives the category.
 * @property sims the SIM slots that the row is about. The device alone, or real SIM slots only.
 * @property count the number of findings that the fold holds. At least 1.
 * @property firstMs the start of the first incident, in wall-clock milliseconds since the Unix epoch.
 * @property lastMs the time of the last finding, on the same clock. Not before [firstMs].
 * @property incidentIds the incidents that are still stored in full, oldest first. Empty when only
 *   the daily count is left.
 *
 * @since apiLevel 2
 */
public data class InfoFold(
    public val day: LocalDate,
    public val type: IncidentType,
    public val sims: Set<SimSlot>,
    public val count: Int,
    public val firstMs: Long,
    public val lastMs: Long,
    public val incidentIds: List<IncidentId> = emptyList(),
) {
    init {
        require(count >= 1) { "A fold holds at least one finding: $count" }
        require(firstMs >= 0) { "A fold cannot start before the epoch: $firstMs" }
        require(lastMs >= firstMs) { "A fold cannot end ($lastMs) before it starts ($firstMs)." }
        require(sims == setOf(SimSlot.DEVICE) || sims.none { it.isDevice }) {
            "A fold is about the device alone or about real SIM slots only: $sims"
        }
    }

    /** The category of the row. */
    public val category: IncidentCategory get() = type.category

    /** True when at least one incident of the fold is still stored in full. */
    public val hasDetail: Boolean get() = incidentIds.isNotEmpty()
}

/**
 * The few fields of an Info incident that a fold needs.
 *
 * @property sims the SIM slots of the incident: the device alone, or real SIM slots only. Empty
 *   counts as the device.
 * @property startMs the wall-clock start of the incident.
 * @property endMs the wall-clock time of its last finding. A value before [startMs] counts as
 *   [startMs].
 * @property foldCount the findings that the incident folded. A value below 1 counts as 1.
 *
 * @since apiLevel 2
 */
public data class InfoIncidentRef(
    public val id: IncidentId,
    public val type: IncidentType,
    public val sims: Set<SimSlot>,
    public val startMs: Long,
    public val endMs: Long,
    public val foldCount: Int,
) {
    init {
        require(startMs >= 0) { "An incident cannot start before the epoch: $startMs" }
        require(sims.none { it.isDevice } || sims == setOf(SimSlot.DEVICE)) {
            "A ref is about the device alone or about real SIM slots only: $sims"
        }
    }
}

/**
 * Folds Info incidents into [InfoFold] rows. A function of its input only: no state, safe from any
 * thread.
 *
 * @since apiLevel 2
 */
public object InfoFolds {

    /**
     * The folds of the Info incidents in [incidents] (other verdicts are ignored) joined with the
     * [rolled] daily counts of incidents that aged out.
     *
     * An incident counts on the local day of its start in [zone]. Its [Incident.foldCount] is its
     * share of the count. Folds with the same day, type and SIM set join into one row: the counts
     * add (saturating at [Int.MAX_VALUE]), the span grows to cover both, and the incident IDs join.
     * An incident without a real SIM slot counts as device-wide.
     *
     * The result is newest day first, then newest last time first, then by type key and SIM set, so
     * the order does not depend on the input order.
     */
    public fun fold(
        incidents: Collection<Incident>,
        zone: ZoneId,
        rolled: Collection<InfoFold> = emptyList(),
    ): List<InfoFold> = foldRefs(
        incidents.filter { it.verdict == Verdict.INFO }.map {
            InfoIncidentRef(it.id, it.type, it.sims, it.startEpochMs, it.endEpochMs, it.foldCount)
        },
        zone,
        rolled,
    )

    /**
     * Like [fold], for a store that reads only the few columns of the Info incidents and does not
     * build an [Incident] for each. Every ref is an Info incident.
     */
    public fun foldRefs(
        refs: Collection<InfoIncidentRef>,
        zone: ZoneId,
        rolled: Collection<InfoFold> = emptyList(),
    ): List<InfoFold> {
        val groups = LinkedHashMap<Key, Builder>()
        for (ref in refs) {
            val key = Key(dayOf(ref.startMs, zone), ref.type, ref.sims.ifEmpty { setOf(SimSlot.DEVICE) })
            groups.getOrPut(key) { Builder(key) }.add(
                count = ref.foldCount,
                firstMs = ref.startMs,
                lastMs = maxOf(ref.startMs, ref.endMs),
                id = ref.id,
            )
        }
        for (fold in rolled) {
            val key = Key(fold.day, fold.type, fold.sims)
            groups.getOrPut(key) { Builder(key) }.add(fold.count, fold.firstMs, fold.lastMs, null, fold.incidentIds)
        }
        return groups.values.map { it.build() }.sortedWith(ORDER)
    }

    /** The local calendar day of [epochMs] in [zone]. */
    public fun dayOf(epochMs: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()

    /**
     * The stored text of a SIM set: the slot numbers in ascending order, joined by commas. The
     * device-wide set and a set of no slot give the empty text.
     */
    public fun encodeSims(sims: Set<SimSlot>): String =
        sims.filterNot { it.isDevice }.map { it.index }.distinct().sorted().joinToString(",")

    /**
     * The SIM set of a stored text. The empty text gives the device-wide set. Returns null for a
     * text with a part that is not a slot number, so a damaged row is skipped and never guessed.
     */
    public fun decodeSims(text: String): Set<SimSlot>? {
        if (text.isEmpty()) return setOf(SimSlot.DEVICE)
        val slots = LinkedHashSet<SimSlot>()
        for (part in text.split(',')) {
            val index = part.toIntOrNull() ?: return null
            if (index < 0) return null
            slots += SimSlot(index)
        }
        return slots
    }

    private data class Key(val day: LocalDate, val type: IncidentType, val sims: Set<SimSlot>)

    private class Builder(private val key: Key) {
        private var count = 0L
        private var firstMs = Long.MAX_VALUE
        private var lastMs = Long.MIN_VALUE
        private val ids = ArrayList<IncidentId>()

        fun add(count: Int, firstMs: Long, lastMs: Long, id: IncidentId?, more: List<IncidentId> = emptyList()) {
            this.count += count.coerceAtLeast(1)
            this.firstMs = minOf(this.firstMs, firstMs)
            this.lastMs = maxOf(this.lastMs, lastMs)
            if (id != null) ids += id
            ids += more
        }

        fun build(): InfoFold = InfoFold(
            day = key.day,
            type = key.type,
            sims = key.sims,
            count = count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            firstMs = firstMs,
            lastMs = lastMs,
            incidentIds = ids.distinct().sortedBy { it.value },
        )
    }

    private val ORDER: Comparator<InfoFold> = compareByDescending<InfoFold> { it.day }
        .thenByDescending { it.lastMs }
        .thenBy { it.type.key }
        .thenBy { encodeSims(it.sims) }
}

/**
 * How many rows each category holds, for the category chips of the timeline.
 *
 * A row is an alert incident, or one [InfoFold]. An Info fold counts as one row however many
 * findings it holds. Every category has an entry, also with 0.
 *
 * @property alertRows the alert rows (Suspicious or Threat) of each category.
 * @property infoRows the Info rows of each category.
 *
 * @since apiLevel 2
 */
public data class CategoryCounts(
    public val alertRows: Map<IncidentCategory, Int>,
    public val infoRows: Map<IncidentCategory, Int>,
) {
    /** The number of alert rows, all categories. */
    public val alerts: Int get() = alertRows.values.sum()

    /** The number of rows in all layers and categories. */
    public val total: Int get() = alerts + infoRows.values.sum()

    /** The number of rows, both layers, of [category]. */
    public fun rows(category: IncidentCategory): Int = (alertRows[category] ?: 0) + (infoRows[category] ?: 0)

    public companion object {
        /** No row in any category. */
        public val EMPTY: CategoryCounts = of(emptyList(), emptyList())

        /**
         * The counts of [incidents] and [folds]. An incident of the verdict Info is left out: the
         * caller gives its fold in [folds].
         */
        public fun of(incidents: Collection<Incident>, folds: Collection<InfoFold>): CategoryCounts {
            val alerts = IncidentCategory.entries.associateWith { 0 }.toMutableMap()
            val info = IncidentCategory.entries.associateWith { 0 }.toMutableMap()
            for (incident in incidents) {
                if (incident.verdict == Verdict.INFO) continue
                alerts[incident.type.category] = alerts.getValue(incident.type.category) + 1
            }
            for (fold in folds) info[fold.category] = info.getValue(fold.category) + 1
            return CategoryCounts(alerts, info)
        }
    }
}
