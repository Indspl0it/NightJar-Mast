package dev.nightjar.mast.app.wiring.roottoggle

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.enforcement.actions.root_toggle.RootToggleAction
import dev.nightjar.mast.enforcement.actions.root_toggle.RootToggleFeatures

/**
 * The mechanism encodings of the root binder toggle actions: `off` is `00`, the feature value of a
 * configuration is its number. A feature value without a configuration is not encoded.
 */
@Module
@InstallIn(SingletonComponent::class)
object RootToggleEncodingModule {
    @Provides
    @IntoMap
    @StringKey(RootToggleFeatures.REQUIRE_ENCRYPTION_ID)
    fun requireEncryptionEncoding(): MechanismEncoding =
        MechanismEncoding { RootToggleAction.encode(RootToggleFeatures.REQUIRE_ENCRYPTION, it) }

    @Provides
    @IntoMap
    @StringKey(RootToggleFeatures.VOLTE_VOWIFI_ID)
    fun volteVowifiEncoding(): MechanismEncoding =
        MechanismEncoding { RootToggleAction.encode(RootToggleFeatures.VOLTE_VOWIFI, it) }

    @Provides
    @IntoMap
    @StringKey(RootToggleFeatures.TRANSPARENCY_ID)
    fun transparencyEncoding(): MechanismEncoding =
        MechanismEncoding { RootToggleAction.encode(RootToggleFeatures.TRANSPARENCY, it) }
}
