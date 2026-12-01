package dev.nightjar.mast.oem.oplus.pseudocell

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.TxnId
import javax.inject.Singleton

/**
 * The OEM pseudo cell controls: the pseudo cell mode and the fake base station weight of the OEM
 * radio layer.
 *
 * Not implemented. The OEM requests for these controls are MediaTek radio requests. On Qualcomm
 * phones of this OEM the OEM radio HAL has no method that carries them, the generic raw OEM request
 * path works only on MediaTek, and Android 15 and later have no raw request path in the phone
 * process. So no request can reach the radio, and there is no read-back. The action never changes
 * anything: every step answers unsupported, and the capability claim of the app gives the reason.
 *
 * The modem of these phones blocks fake cells itself and reports each blocked cell in the OEM
 * key log, which the detection reads. That is an observation, not a control.
 *
 * A phone with a working path (a MediaTek backend) gets its own action with the same feature ID.
 */
class OplusPseudoCellAction : ActionPlugin {
    override val featureId: String = FEATURE_ID

    override val meta: PluginMeta = PluginMeta(
        id = FEATURE_ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CAPABILITY),
        provides = emptySet(),
    )

    override val signallingCost: Boolean = false

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(meta.id, risky = true)

    override suspend fun observe(target: Target): ActualState = ActualState.unknown(target)

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome = PlanOutcome.Unknown

    override suspend fun preflight(plan: Plan): PreflightResult = PreflightResult.Unsupported

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = ApplyResult.Unsupported

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    override suspend fun revert(record: JournalRecord): RevertResult =
        RevertResult.NothingToRevert("The pseudo cell controls never change anything on this phone.")

    companion object {
        /** The feature and action ID. */
        const val FEATURE_ID: String = "oplus_pseudo_cell"

        /** The control capability of the pseudo cell mode. */
        val CAPABILITY: CapabilityId = CapabilityId("oem.pseudocell.mode")
    }
}

/** Adds the pseudo cell action to the action plug-ins. */
@Module
@InstallIn(SingletonComponent::class)
object OplusPseudoCellModule {
    @Provides
    @IntoSet
    @Singleton
    fun oplusPseudoCell(): ActionPlugin = OplusPseudoCellAction()
}
