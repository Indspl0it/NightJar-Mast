package dev.nightjar.mast.app.wiring.enforcement

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.coarse_location.CoarseLocationAction
import dev.nightjar.mast.enforcement.actions.coarse_location.MemberOverrideCheck
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.shields.ShieldService
import dev.nightjar.mast.policy.sim.SimPolicyBinder
import dev.nightjar.mast.ui.protect.shield.ShieldPartGap
import dev.nightjar.mast.ui.protect.shield.ShieldPartsNotAtValue
import javax.inject.Provider
import javax.inject.Singleton

/** Adds the value encoding of coarse location mode, so the reconciler can plan its switch. */
@Module
@InstallIn(SingletonComponent::class)
object CoarseLocationWiringModule {
    @Provides
    @IntoMap
    @StringKey(CoarseLocationAction.ID)
    fun coarseLocationEncoding(): MechanismEncoding = MechanismEncoding { CoarseLocationAction.encode(it) }

    /**
     * The policy check of a member override: the shield service's own availability rule, so the mode asks
     * before it sets a member and a refused member costs no write and no journal row.
     */
    @Provides
    @Singleton
    fun memberOverrideCheck(shields: Provider<ShieldService>): MemberOverrideCheck = object : MemberOverrideCheck {
        override suspend fun refusal(sim: SimSlot, featureId: String, value: String): String? {
            val parsed = FeatureValue.parse(value) ?: return ShieldReasonKeys.NOT_A_VALUE
            return shields.get().refusalOf(featureId, parsed)
        }

        override suspend fun absent(sim: SimSlot, featureId: String): Boolean = shields.get().isAbsentOnThisPhone(featureId)
    }

    /** The members of coarse location mode that do not have their mode value, for its shield sheet. */
    @Provides
    @Singleton
    fun coarseLocationParts(
        actions: Provider<Set<@JvmSuppressWildcards ActionPlugin>>,
        binder: Provider<SimPolicyBinder>,
    ): ShieldPartsNotAtValue = CoarseLocationParts(
        mode = { actions.get().filterIsInstance<CoarseLocationAction>().firstOrNull() },
        slots = { binder.get().sims() },
    )
}

/**
 * [ShieldPartsNotAtValue] for coarse location mode. The mode is on for each bound SIM slot that the
 * reconciler runs, so a member counts when it does not have its value on any of them. Other features have
 * no parts.
 *
 * @param mode The installed mode action, or null when the app has none.
 * @param slots The SIM slots that the reconciler runs passes for; the device slot is skipped.
 */
class CoarseLocationParts(
    private val mode: () -> CoarseLocationAction?,
    private val slots: () -> List<SimSlot>,
) : ShieldPartsNotAtValue {
    // The mode sets only NightJar's own policy overrides: with the mode off nothing of it is in force.
    override fun stockKeyOf(featureId: String): String? = if (featureId == CoarseLocationAction.ID) STOCK_OFF else null

    override suspend fun of(featureId: String): List<ShieldPartGap> {
        if (featureId != CoarseLocationAction.ID) return emptyList()
        val action = mode() ?: return emptyList()
        val sims = slots().filter { !it.isDevice }.distinct().ifEmpty { listOf(SimSlot.DEVICE) }
        val missing = sims.flatMap { sim -> action.membersNotAtValue(sim) }.toSet()
        val reasons = HashMap<String, String>()
        for (sim in sims) for ((member, reason) in action.memberReasons(sim)) reasons.putIfAbsent(member, reason)
        // A member whose override is not set does not have its value either.
        return CoarseLocationAction.MEMBER_IDS
            .filter { it in missing || it in reasons }
            .map { ShieldPartGap(it, reasons[it]) }
    }
}

/** The stock word of coarse location mode: with the mode off, none of its overrides is in force. */
private const val STOCK_OFF = "off"

/** Reason keys of the member check that the shield service does not give. */
internal object ShieldReasonKeys {
    /** The mode value is no feature value. This is a programming error; the member is not set. */
    const val NOT_A_VALUE: String = "policy_shields_reason_unknown_feature"
}
