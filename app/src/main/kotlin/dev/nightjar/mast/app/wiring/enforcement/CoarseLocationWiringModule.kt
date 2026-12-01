package dev.nightjar.mast.app.wiring.enforcement

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.enforcement.actions.coarse_location.CoarseLocationAction

/** Adds the value encoding of coarse location mode, so the reconciler can plan its switch. */
@Module
@InstallIn(SingletonComponent::class)
object CoarseLocationWiringModule {
    @Provides
    @IntoMap
    @StringKey(CoarseLocationAction.ID)
    fun coarseLocationEncoding(): MechanismEncoding = MechanismEncoding { CoarseLocationAction.encode(it) }
}
