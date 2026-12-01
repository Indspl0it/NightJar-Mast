package dev.nightjar.mast.enforcement.runtime

import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState

/**
 * The checks before a revert, like [RevertResult.precheck], except that a current value that
 * cannot be read does not stop the revert. The phone has no value to compare, so the revert goes
 * ahead and the writer sends the previous value without an expected current value.
 *
 * Returns null when the revert can run. A transaction that changed nothing or is already reverted
 * gives [RevertResult.NothingToRevert]. A current value that is known and is neither the new value
 * nor the previous value gives the same refusal as [RevertResult.precheck]: something else changed
 * the setting after NightJar did.
 */
internal fun revertPrecheck(record: JournalRecord, current: ActualState): RevertResult? =
    when {
        record.state == JournalState.ABORTED -> RevertResult.NothingToRevert("The transaction changed nothing.")
        record.state == JournalState.REVERTED -> RevertResult.NothingToRevert("The transaction is already reverted.")
        !current.known -> null
        else -> RevertResult.precheck(record, current)
    }
