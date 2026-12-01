package dev.nightjar.mast.enforcement.actions.network_type

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.enforcement.actions.block_2g.Block2gAction
import dev.nightjar.mast.enforcement.actions.block_2g.RootBinderEnable2gPort
import dev.nightjar.mast.enforcement.actions.block_2g.VoiceGuard
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookAllow2gPort
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookFirstEnable2gPort
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeController
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeFeature
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeMechanism
import java.util.Optional
import javax.inject.Singleton

/** The network-type block features and the control capability that each one needs. */
object NetworkTypeBlocks {
    /** The feature and action ID of block 2G. */
    const val BLOCK_2G_ID: String = "block_2g"

    /** The feature and action ID of block 3G. */
    const val BLOCK_3G_ID: String = "block_3g"

    /** Block 2G: GSM, GPRS, EDGE, CDMA, 1xRTT and iDEN. */
    val BLOCK_2G: NetworkTypeFeature = NetworkTypeFeature(BLOCK_2G_ID, NetworkTypeBits.TWO_G)

    /** Block 3G: UMTS, HSPA, EV-DO, eHRPD and TD-SCDMA. */
    val BLOCK_3G: NetworkTypeFeature = NetworkTypeFeature(BLOCK_3G_ID, NetworkTypeBits.THREE_G)

    val DISABLE_2G: CapabilityId = CapabilityId("ctl.net_type.disable_2g")
    val DISABLE_3G: CapabilityId = CapabilityId("ctl.net_type.disable_3g")
}

/**
 * Adds the block 2G and block 3G actions to the action plug-ins. Both are contributions to the one
 * network-type controller, so their blocked bits combine in one mask per SIM.
 */
@Module
@InstallIn(SingletonComponent::class)
object NetworkTypeBlockModule {
    @Provides
    @IntoSet
    @Singleton
    fun block2g(
        controller: NetworkTypeController,
        reason: RootBinderEnable2gPort,
        hook: Optional<HookAllow2gPort>,
        voiceGuard: VoiceGuard,
    ): ActionPlugin = Block2gAction(
        // First the "enable 2G" reason, which keeps 2G for emergency calls (through the hook of the
        // phone process, then the root binder); the controller when the phone has no such reason.
        reason = HookFirstEnable2gPort(hook.orElse(null), reason),
        fallback = NetworkTypeBlockAction(
            mechanism = NetworkTypeMechanism(controller, NetworkTypeBlocks.BLOCK_2G),
            capability = NetworkTypeBlocks.DISABLE_2G,
        ),
        guard = voiceGuard,
    )

    @Provides
    @IntoSet
    @Singleton
    fun block3g(controller: NetworkTypeController): ActionPlugin = NetworkTypeBlockAction(
        mechanism = NetworkTypeMechanism(controller, NetworkTypeBlocks.BLOCK_3G),
        capability = NetworkTypeBlocks.DISABLE_3G,
    )
}
