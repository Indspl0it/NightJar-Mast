package dev.nightjar.mast.store.export.collect

/**
 * What the user chose on the export sheet.
 *
 * Every selection exports the incidents it names or overlaps, their findings, the evidence events of
 * those findings, the events pinned to them, the events inside their pinned windows, the journal
 * transactions of their actions, and the monitoring gaps and modem restarts inside those windows.
 * Download log rows are added only when [includeDownloadLog] is true.
 */
sealed interface ExportSelection {
    /** True when the user chose "Include download log". */
    val includeDownloadLog: Boolean

    /** One or more incidents, by id. */
    data class Incidents(
        val incidentIds: Set<Long>,
        override val includeDownloadLog: Boolean = false,
    ) : ExportSelection {
        init {
            require(incidentIds.isNotEmpty()) { "An incident selection needs at least one incident id" }
            require(incidentIds.size <= MAX_SELECTED_INCIDENTS) {
                "An incident selection holds at most $MAX_SELECTED_INCIDENTS incident ids"
            }
            require(incidentIds.all { it > 0 }) { "Incident ids are positive" }
        }
    }

    /** A time range. [fromMs] is inclusive and [toMs] is exclusive, in UTC epoch milliseconds. */
    data class Range(
        val fromMs: Long,
        val toMs: Long,
        override val includeDownloadLog: Boolean = false,
    ) : ExportSelection {
        init {
            require(fromMs < toMs) { "A range selection needs fromMs before toMs" }
        }
    }

    companion object {
        /** Largest number of incident ids one selection may name. */
        const val MAX_SELECTED_INCIDENTS: Int = 1_000
    }
}
