package dev.nightjar.mast.app.wiring.hook

import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import nightjar.contract.v1.PipelineHealth

/**
 * Asks for one reconcile pass of every SIM when a hook becomes ready for the changes that it
 * refused. The changes that a missing hook refused run now. Three events count:
 * - a hook id that was not there before reports itself;
 * - a hook that was linked and not healthy reports that its health is OK now;
 * - the link to the hooks turns active (the first hook process links).
 *
 * A hook that leaves, or a health that turns bad, does not start a pass: nothing new can work then.
 *
 * @param hooks The hook ids that are linked now, each with true when its health is OK. It emits
 *   again at each change.
 * @param linkActive True while at least one hook process is linked. It emits again at each change.
 */
class HookReadyTriggerSource(
    private val hooks: Flow<Map<String, Boolean>>,
    private val linkActive: Flow<Boolean>,
) : ReconcileTriggerSource {
    override val name: String = "hook_ready"

    override fun triggers(): Flow<ReconcileTrigger> = merge(hookTriggers(), linkTriggers())

    private fun hookTriggers(): Flow<ReconcileTrigger> = flow {
        var known: Map<String, Boolean> = emptyMap()
        hooks.distinctUntilChanged().collect { now ->
            val gained = now.any { (id, ok) -> id !in known || (ok && known[id] != true) }
            known = now
            if (gained) emit(ReconcileTrigger(TriggerCause.HOOK_READY))
        }
    }

    private fun linkTriggers(): Flow<ReconcileTrigger> = flow {
        var was = false
        linkActive.distinctUntilChanged().collect { active ->
            if (active && !was) emit(ReconcileTrigger(TriggerCause.HOOK_READY))
            was = active
        }
    }

    companion object {
        /** The source for the hooks of [link]. */
        fun of(link: HookHubLink): HookReadyTriggerSource = HookReadyTriggerSource(
            hooks = link.hookStatuses.map { statuses ->
                statuses.mapValues { it.value.state == PipelineHealth.State.STATE_OK }
            },
            linkActive = link.state.map { it == HookState.ACTIVE },
        )
    }
}
