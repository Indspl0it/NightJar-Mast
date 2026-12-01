package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.runtime.TxnIdSource
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.research.write.ResearchWriteRecord
import dev.nightjar.mast.research.write.ResearchWriteRequest
import dev.nightjar.mast.research.write.ResearchWriteSubmitter
import dev.nightjar.mast.research.write.WriteKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Research writes take their transaction IDs from the process source. After a restart with the
 * clock set back, the source is seeded from the journal first, so a research write gets an ID
 * above every ID in the journal.
 */
class SeededResearchWritesTest {
    private val log = object : EnforcementLog {
        override fun warn(message: String, error: Throwable?) = Unit
    }

    @Test
    fun `a research write after a restart with the clock set back gets an ID above the journal maximum`() = runTest {
        val journal = OneRecordJournal(record(HIGH))
        val ids = TxnIdSource()
        val inner = IdTakingSubmitter(ids)

        ResearchToolsWiringModule.seededResearchWrites(inner, journal, log, ids).submit(request())

        assertThat(inner.taken.single().value).isGreaterThan(HIGH)
    }

    @Test
    fun `the journal is read once and the history read does not seed`() = runTest {
        val journal = OneRecordJournal(record(HIGH))
        val ids = TxnIdSource()
        val submitter = ResearchToolsWiringModule.seededResearchWrites(IdTakingSubmitter(ids), journal, log, ids)

        submitter.recent(5)
        assertThat(journal.reads).isEqualTo(0)
        submitter.submit(request())
        val afterFirst = journal.reads
        submitter.submit(request())

        assertThat(afterFirst).isGreaterThan(0)
        assertThat(journal.reads).isEqualTo(afterFirst)
    }

    private fun request(): ResearchWriteRequest =
        ResearchWriteRequest(WriteKind.NV_ITEM, "/nv/item_files/modem/test", byteArrayOf(0), byteArrayOf(1))

    private fun record(txn: Long): JournalRecord = JournalRecord(
        txnId = TxnId(txn),
        featureId = "research",
        actionId = "research_raw_write",
        mechanism = "efs2",
        target = "/nv/item_files/modem/test",
        prevValue = "00",
        prevAbsent = false,
        newValue = "01",
        state = JournalState.COMMITTED,
        trigger = "research",
        begunMs = 1L,
        committedMs = 2L,
    )

    /** A submitter that only takes the next ID, as the guarded submitter does first. */
    private class IdTakingSubmitter(private val ids: TxnIdSource) : ResearchWriteSubmitter {
        val taken = mutableListOf<TxnId>()

        override suspend fun submit(request: ResearchWriteRequest): ResearchWriteOutcome {
            taken += ids.next(WALL_MS)
            return ResearchWriteOutcome.NotAvailable
        }

        override suspend fun recent(limit: Int): List<ResearchWriteRecord> = emptyList()
    }

    /** A journal with one record that counts its page reads. */
    private class OneRecordJournal(private val only: JournalRecord) : JournalStore {
        var reads = 0

        override suspend fun begin(record: JournalRecord): Boolean = false

        override suspend fun transition(
            txn: TxnId,
            state: JournalState,
            atMs: Long,
            readback: String?,
            abortReason: String?,
        ): Boolean = false

        override suspend fun get(txn: TxnId): JournalRecord? = only.takeIf { it.txnId == txn }

        override suspend fun unresolved(): List<JournalRecord> = emptyList()

        override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> {
            reads += 1
            return if (before == null) listOf(only) else emptyList()
        }

        override fun observe(limit: Int): Flow<List<JournalRecord>> = flowOf(listOf(only))
    }

    private companion object {
        const val HIGH: Long = 9_000_000_000_000L
        const val WALL_MS: Long = 1_000L
    }
}
