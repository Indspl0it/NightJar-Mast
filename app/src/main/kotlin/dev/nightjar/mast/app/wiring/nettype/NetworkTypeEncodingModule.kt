package dev.nightjar.mast.app.wiring.nettype

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.enforcement.actions.network_type.NetworkTypeBlockAction
import dev.nightjar.mast.enforcement.actions.network_type.NetworkTypeBlocks

/**
 * The mechanism encodings of the block 2G and block 3G actions: `on` blocks all bits of the group,
 * `off` blocks none, as the network-type controller writes them in the journal.
 */
@Module
@InstallIn(SingletonComponent::class)
object NetworkTypeEncodingModule {
    @Provides
    @IntoMap
    @StringKey(NetworkTypeBlocks.BLOCK_2G_ID)
    fun block2gEncoding(): MechanismEncoding =
        MechanismEncoding { NetworkTypeBlockAction.encode(NetworkTypeBlocks.BLOCK_2G, it) }

    @Provides
    @IntoMap
    @StringKey(NetworkTypeBlocks.BLOCK_3G_ID)
    fun block3gEncoding(): MechanismEncoding =
        MechanismEncoding { NetworkTypeBlockAction.encode(NetworkTypeBlocks.BLOCK_3G, it) }
}
