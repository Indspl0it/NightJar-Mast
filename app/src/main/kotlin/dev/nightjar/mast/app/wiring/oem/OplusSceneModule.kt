package dev.nightjar.mast.app.wiring.oem

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.oem.oplus.ril.OplusRilPrimitives
import dev.nightjar.mast.oem.oplus.ril.OplusScenes
import dev.nightjar.mast.oem.oplus.scene.IgnoreLegacyRedirectAction
import dev.nightjar.mast.oem.oplus.scene.OplusSceneSource
import javax.inject.Singleton

/**
 * The app side of the redirect skip on OPLUS phones ([IgnoreLegacyRedirectAction]): the scene
 * number from the matched device profile (`oem.oplus.subsys_scenes`) and the encoding of the
 * action's journal data. The action and its port are bound in the OEM module
 * ([OplusRilPrimitives] makes the calls through the subsys hook). A phone without the scene data
 * or the scene methods in its profile has no `oem.redirect.ignore_23g` capability, so the action is
 * never available there.
 */
@Module
@InstallIn(SingletonComponent::class)
object OplusSceneModule {
    @Provides
    @Singleton
    fun oplusSceneSource(matched: MatchedDeviceProfile): OplusSceneSource {
        val scene by lazy {
            matched.profile?.let { profile -> OplusScenes.ignoreRedirectScene(oplusFactsOf(profile, profile.profile)) }
        }
        return OplusSceneSource { scene }
    }

    @Provides
    @IntoMap
    @StringKey(IgnoreLegacyRedirectAction.FEATURE_ID)
    fun ignoreLegacyRedirectEncoding(): MechanismEncoding = MechanismEncoding { IgnoreLegacyRedirectAction.encode(it) }
}
