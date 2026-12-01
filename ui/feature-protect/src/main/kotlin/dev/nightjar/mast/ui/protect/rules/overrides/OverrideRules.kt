package dev.nightjar.mast.ui.protect.rules.overrides

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The user's own values for the whole phone (the overrides), as the rules screens read them. The
 * app binds it to the shield override store. A write goes through the policy engine.
 */
interface RuleOverridesPort {
    /** The overrides for the whole phone, by feature ID, in their wire text: now, then each change. */
    val overrides: Flow<Map<String, String>>
}

/**
 * One rule that a rules screen edits: a feature and the values the user can choose.
 *
 * @property featureId The feature ID.
 * @property choices The values in screen order, as wire text. Null means "use the level value".
 * @property whenUnset The choice that shows as selected while no override is stored. Null for a
 *   rule whose level value applies then.
 */
data class OverrideRuleSpec(val featureId: String, val choices: List<String?>, val whenUnset: String? = null)

/**
 * One rule row.
 *
 * @property selected The override now, or null when the level value applies.
 * @property known False when NightJar cannot read the overrides: no choice is shown as selected.
 */
data class OverrideRuleRow(
    val featureId: String,
    val choices: List<String?>,
    val selected: String?,
    val known: Boolean,
)

/** A one-line notice after a rule change. */
enum class OverrideNotice {
    /** No policy engine is bound. Nothing changed. */
    NOT_AVAILABLE_YET,

    /** The policy engine stored the change. */
    SAVED,

    /** The policy engine refused the change or could not store it. Nothing changed. */
    FAILED,
}

/**
 * The rows and the write state of some override rules.
 *
 * @property saving The feature IDs whose change is written now.
 */
data class OverrideRulesState(
    val rows: List<OverrideRuleRow>,
    val saving: Set<String> = emptySet(),
    val notice: OverrideNotice? = null,
)

/** The state of [specs] before any read: no choice is shown as selected. */
fun overrideRulesStart(specs: List<OverrideRuleSpec>): OverrideRulesState = OverrideRulesState(
    rows = specs.map { OverrideRuleRow(it.featureId, it.choices, selected = null, known = false) },
)

/**
 * Reads and writes the overrides of [specs] for the whole phone. A tap writes straight to the
 * policy engine; the row shows the value that is written until the write ends, then the stored
 * override. The rules screens use one of these each.
 *
 * @param scope Where the writes run: the scope of the view model.
 */
class OverrideRules(
    private val specs: List<OverrideRuleSpec>,
    private val engine: PolicyEngineApi?,
    port: RuleOverridesPort?,
    private val scope: CoroutineScope,
) {
    private val local = MutableStateFlow(Local())

    private val stored: Flow<Map<String, String>?> = port?.overrides
        ?.map<Map<String, String>, Map<String, String>?> { it }
        ?.onStart { emit(null) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(null)
        }
        ?: flowOf(null)

    /** The rows and the write state. */
    val state: Flow<OverrideRulesState> = combine(stored, local) { stored, local ->
        OverrideRulesState(
            rows = specs.map { spec ->
                val pending = local.pending[spec.featureId]
                OverrideRuleRow(
                    featureId = spec.featureId,
                    choices = spec.choices,
                    selected = if (pending != null) {
                        pending.value
                    } else {
                        stored?.get(spec.featureId) ?: spec.whenUnset
                    },
                    known = pending != null || stored != null,
                )
            },
            saving = local.pending.keys,
            notice = local.notice,
        )
    }

    /** The first state, before any read. */
    val initial: OverrideRulesState = overrideRulesStart(specs)

    /** The user chose [value] for [featureId]. A value that is not a choice of the rule is ignored. */
    fun onChoice(featureId: String, value: String?) {
        val spec = specs.firstOrNull { it.featureId == featureId } ?: return
        if (value !in spec.choices || featureId in local.value.pending) return
        val policy = engine
        if (policy == null) {
            local.update { it.copy(notice = OverrideNotice.NOT_AVAILABLE_YET) }
            return
        }
        local.update { it.copy(pending = it.pending + (featureId to Pending(value)), notice = null) }
        scope.launch {
            val notice = try {
                policy.setOverride(SimSlot.DEVICE, featureId, value)
                OverrideNotice.SAVED
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                OverrideNotice.FAILED
            }
            local.update { it.copy(pending = it.pending - featureId, notice = notice) }
        }
    }

    /** The screen showed the notice. */
    fun onNoticeShown() {
        local.update { it.copy(notice = null) }
    }

    /** A value that is written now. [value] null removes the override. */
    private data class Pending(val value: String?)

    private data class Local(
        val pending: Map<String, Pending> = emptyMap(),
        val notice: OverrideNotice? = null,
    )
}

/** Declares the override reader, so that the rules screens work while none is bound. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class RuleOverridesModule {
    @BindsOptionalOf
    abstract fun ruleOverridesPort(): RuleOverridesPort
}
