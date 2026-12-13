package dev.nightjar.mast.app.wiring.modemrules

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.runtime.PartialStateAction
import dev.nightjar.mast.policy.reconcile.diff.DesiredEncoder
import dev.nightjar.mast.policy.sim.SimPolicyBinder
import dev.nightjar.mast.ui.protect.rules.modem.ModemRuleValue
import dev.nightjar.mast.ui.protect.rules.modem.ModemRuleValues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Provider
import javax.inject.Singleton

/**
 * [ModemRuleValues] on the actions of each feature. It only reads: observe() and plan() change
 * nothing.
 *
 * For each action of the feature it reads the actual value, then asks the action to plan the
 * feature values "on" and "off" (encoded the same way as the reconciler encodes them). The value
 * is "on" when the "on" plan needs no change, "off" when the "off" plan needs no change, and custom
 * when neither does. A value that cannot be read, or a plan that is unknown, is unknown. When a
 * feature has more actions, all must agree, or the value is custom (unknown wins over custom).
 *
 * It reads the targets that the reconciler writes: the reconciler runs one pass per bound SIM slot with
 * a target of that slot, also for a feature that is the same for the whole phone. So a feature with a
 * value per SIM reads the first bound slot, and a feature for the whole phone reads every bound slot,
 * which must agree (a feature that differs between SIMs is custom). With no bound slot, a per-SIM
 * feature reads slot 0 and a feature for the whole phone reads the device target.
 *
 * @param actions The action plugins of the app.
 * @param encoder The encoder of the reconciler.
 * @param slots The bound SIM slots that the reconciler runs passes for, in index order.
 * @param timeoutMs The longest read of one action.
 */
class ActionModemRuleValues(
    private val actions: () -> Collection<ActionPlugin>,
    private val encoder: DesiredEncoder,
    private val slots: () -> List<SimSlot> = { emptyList() },
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : ModemRuleValues {

    override suspend fun current(featureId: String, perSim: Boolean): ModemRuleValue {
        val own = actions().filter { it.featureId == featureId }
        if (own.isEmpty()) return ModemRuleValue.UNKNOWN
        val bound = slots().filter { !it.isDevice }.distinct()
        val sims = when {
            perSim -> listOf(bound.firstOrNull() ?: FIRST_SLOT)
            else -> bound.ifEmpty { listOf(SimSlot.DEVICE) }
        }
        val values = own.flatMap { action -> sims.map { sim -> valueOf(action, Target(featureId, sim)) } }
        return when {
            values.any { it == ModemRuleValue.UNKNOWN } -> ModemRuleValue.UNKNOWN
            values.all { it == ModemRuleValue.ON } -> ModemRuleValue.ON
            values.all { it == ModemRuleValue.ON || it == ModemRuleValue.PARTIAL } -> ModemRuleValue.PARTIAL
            values.all { it == ModemRuleValue.OFF } -> ModemRuleValue.OFF
            else -> ModemRuleValue.CUSTOM
        }
    }

    private suspend fun valueOf(action: ActionPlugin, target: Target): ModemRuleValue = try {
        withTimeoutOrNull(timeoutMs) { read(action, target) } ?: ModemRuleValue.UNKNOWN
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        ModemRuleValue.UNKNOWN
    }

    private suspend fun read(action: ActionPlugin, target: Target): ModemRuleValue {
        val actual = action.observe(target)
        if (!actual.known || actual.target != target) return ModemRuleValue.UNKNOWN
        // Only an action that declares a partial value reads as partly on (a group setting with a part that does not
        // have its value). Another value that is neither the on nor the off value is custom, never partly on.
        if (action is PartialStateAction && actual.value == action.partialValue) return ModemRuleValue.PARTIAL
        val on = plan(action, target, VALUE_ON, actual)
        val off = plan(action, target, VALUE_OFF, actual)
        val onValue = encoded(action, target, VALUE_ON)
        val offValue = encoded(action, target, VALUE_OFF)
        return when {
            on == PlanOutcome.NoChange && actual.value == onValue -> ModemRuleValue.ON
            off == PlanOutcome.NoChange && actual.value == offValue -> ModemRuleValue.OFF
            on == PlanOutcome.NoChange && off == PlanOutcome.NoChange -> ModemRuleValue.CUSTOM
            on == PlanOutcome.NoChange -> ModemRuleValue.ON
            off == PlanOutcome.NoChange -> ModemRuleValue.OFF
            on is PlanOutcome.Change && off is PlanOutcome.Change -> ModemRuleValue.CUSTOM
            else -> ModemRuleValue.UNKNOWN
        }
    }

    private suspend fun plan(
        action: ActionPlugin,
        target: Target,
        featureValue: String,
        actual: ActualState,
    ): PlanOutcome? {
        val canonical = encoded(action, target, featureValue) ?: return null
        return action.plan(DesiredState(target, canonical, SOURCE), actual)
    }

    /** The canonical value of [featureValue] for [action], encoded as the reconciler encodes it, or null. */
    private fun encoded(action: ActionPlugin, target: Target, featureValue: String): String? =
        encoder.encode(action, DesiredStateEntry(target.sim, target.featureId, featureValue, SOURCE, computedMs = 0))

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 5_000L
        private const val VALUE_ON = "on"
        private const val VALUE_OFF = "off"
        private const val SOURCE = "read"
        private val FIRST_SLOT = SimSlot(0)
    }
}

/** Binds the current values of the modem rules screen to the actions. */
@Module
@InstallIn(SingletonComponent::class)
object ModemRuleValuesModule {
    @Provides
    @Singleton
    fun modemRuleValues(
        actions: Provider<Set<@JvmSuppressWildcards ActionPlugin>>,
        encoder: Provider<DesiredEncoder>,
        binder: Provider<SimPolicyBinder>,
    ): ModemRuleValues {
        val reader by lazy { ActionModemRuleValues({ actions.get() }, encoder.get(), { binder.get().sims() }) }
        return ModemRuleValues { featureId, perSim -> reader.current(featureId, perSim) }
    }
}
