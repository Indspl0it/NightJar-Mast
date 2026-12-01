package dev.nightjar.mast.enforcement.restore

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.enforcement.runtime.FakeAction
import kotlinx.coroutines.delay

/**
 * [inner] with plans made through [mechanism], a revert that waits [revertDelayMs] first, and each
 * revert noted in [order] by action ID.
 */
internal class TestAction(
    val inner: FakeAction,
    private val mechanism: String = FakeAction.MECHANISM,
    private val order: MutableList<String> = mutableListOf(),
    var revertDelayMs: Long = 0L,
) : ActionPlugin by inner {
    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(mechanism)

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome =
        PlanOutcome.of(desired, actual, mechanism)

    override suspend fun revert(record: JournalRecord): RevertResult {
        if (revertDelayMs > 0) delay(revertDelayMs)
        order += inner.meta.id
        return inner.revert(record)
    }
}
