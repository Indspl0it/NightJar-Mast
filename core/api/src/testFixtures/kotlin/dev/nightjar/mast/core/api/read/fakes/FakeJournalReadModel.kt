package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeLog
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [JournalReadModel]. It only reads: nothing here changes the radio.
 *
 * Applied rows come newest first by start time. The change log comes newest first. A bad limit or
 * a blank feature ID throws at the call, before a flow exists. The restorable count of the log is
 * the number of applied rows that are not failed.
 */
public class FakeJournalReadModel(
    applied: List<AppliedRow> = emptyList(),
    allowed: AllowedNow = AllowedNow(rows = emptyList()),
    log: List<ChangeEntry> = emptyList(),
) : JournalReadModel {
    private val state = MutableStateFlow(Model(applied.also { checkRows(it) }, allowed, log))

    override fun appliedNow(): Flow<List<AppliedRow>> =
        state.map { model -> model.applied.sortedByDescending { it.sinceMs }.take(ReadLimits.MAX_ITEMS) }
            .distinctUntilChanged()

    override fun allowedNow(): Flow<AllowedNow> = state.map { it.allowed }.distinctUntilChanged()

    override fun changeLog(limit: Int): Flow<ChangeLog> {
        val count = ReadLimits.items(limit)
        return state.map { model ->
            ChangeLog(
                entries = newestFirst(model.log).take(count),
                revertibleCount = model.applied.count { it.state != AppliedState.FAILED },
            )
        }.distinctUntilChanged()
    }

    override fun changesIn(span: TimeSpan): Flow<List<ChangeEntry>> =
        state.map { model ->
            model.log.filter { it.atMs in span }.sortedBy { it.atMs }.take(ReadLimits.MAX_ITEMS)
        }.distinctUntilChanged()

    override fun lastChangesOf(featureId: String, limit: Int): Flow<List<ChangeEntry>> {
        require(featureId.isNotBlank()) { "A feature needs an ID." }
        val count = ReadLimits.items(limit)
        return state.map { model -> newestFirst(model.log.filter { it.featureId == featureId }).take(count) }
            .distinctUntilChanged()
    }

    /** Replaces the live changes. Each feature and SIM pair may appear once. */
    public fun setApplied(rows: List<AppliedRow>) {
        checkRows(rows)
        state.update { it.copy(applied = rows) }
    }

    /** Replaces the allowed-radio matrix. */
    public fun setAllowed(allowed: AllowedNow) {
        state.update { it.copy(allowed = allowed) }
    }

    /** Adds [entry] to the change log. */
    public fun addChange(entry: ChangeEntry) {
        state.update { it.copy(log = it.log + entry) }
    }

    private data class Model(
        val applied: List<AppliedRow>,
        val allowed: AllowedNow,
        val log: List<ChangeEntry>,
    )

    public companion object {
        /** A model seeded with the Protect screen of the redesign: applied, held and paused rows. */
        public fun seeded(): FakeJournalReadModel = FakeJournalReadModel(
            applied = RedesignSeed.appliedRows(),
            allowed = RedesignSeed.allowedNow(),
            log = RedesignSeed.changeLog(),
        )

        private fun checkRows(rows: List<AppliedRow>) {
            require(rows.map { it.featureId to it.sim }.toSet().size == rows.size) {
                "Each feature appears once for each SIM."
            }
        }

        private fun newestFirst(entries: List<ChangeEntry>): List<ChangeEntry> =
            entries.sortedByDescending { it.atMs }
    }
}
