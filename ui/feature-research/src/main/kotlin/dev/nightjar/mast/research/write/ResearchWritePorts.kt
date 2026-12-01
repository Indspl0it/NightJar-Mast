package dev.nightjar.mast.research.write

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Sends a research write as one journal transaction with the trigger
 * [ResearchWriteRequest.TRIGGER], through the research raw-write action of the action runtime and
 * the guarded writer of the bridge. The app binds it.
 *
 * The bridge checks the allow-list and the IMEI ban. A refusal comes back as
 * [ResearchWriteOutcome.Refused]; this interface has no way to override it. A read-back mismatch
 * comes back as [ResearchWriteOutcome.Failed]. Nothing is written back.
 */
interface ResearchWriteSubmitter {
    /** Runs [request]. Throws only when the caller is cancelled before the transaction begins. */
    suspend fun submit(request: ResearchWriteRequest): ResearchWriteOutcome

    /**
     * The newest research writes in the journal, newest first, at most [limit]. A transaction that
     * the app left open shows as [ResearchWriteOutcome.Pending] until the start-up resolution
     * settles it.
     */
    suspend fun recent(limit: Int): List<ResearchWriteRecord>
}

/** Writes `research_audit` rows. The store module binds it. */
fun interface ResearchWriteAudit {
    suspend fun record(entry: ResearchWriteAuditEntry)
}

/** The research write ports. Until the app binds them, a write shows "Not available yet". */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ResearchWriteModule {
    @BindsOptionalOf
    abstract fun submitter(): ResearchWriteSubmitter

    @BindsOptionalOf
    abstract fun audit(): ResearchWriteAudit
}
