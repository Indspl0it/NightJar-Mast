package dev.nightjar.mast.app.wiring.oem

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.bridge.runningDevice
import dev.nightjar.mast.app.wiring.power.BackgroundExemptionStep
import dev.nightjar.mast.app.wiring.power.ReplacedValue
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.profile.AndroidAssetProfileSource
import dev.nightjar.mast.dal.registry.profile.DeviceProfileLoader
import dev.nightjar.mast.dal.registry.profile.OemValue
import dev.nightjar.mast.dal.registry.profile.ProfileMatcher
import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.oem.oplus.power.OplusBackgroundExemption

/**
 * Contributes the OPLUS freezer exemption ([OplusBackgroundExemption]) to the background
 * exemption. It acts only when the matched device profile uses the OPLUS extension and names the
 * values (`oem.oplus.background_exemption`). Any other phone gets no script.
 */
@Module
@InstallIn(SingletonComponent::class)
object OplusPowerModule {
    @Provides
    @IntoSet
    fun oplusFreezerStep(@ApplicationContext context: Context): BackgroundExemptionStep =
        ProfileBackgroundExemptionStep {
            val loader = DeviceProfileLoader(AndroidAssetProfileSource(context.assets), ProfileLinter())
            val profile = ProfileMatcher.match(runningDevice(), loader.load().accepted)?.profile
            exemptionOf(profile?.oemExtension, profile?.oem)
        }

    /** The OPLUS exemption of a profile with [oemExtension] and [oem] data, or null. */
    fun exemptionOf(oemExtension: String?, oem: Map<String, Map<String, OemValue>>?): OplusBackgroundExemption? {
        if (oemExtension != OplusExtension.VENDOR) return null
        return OplusBackgroundExemption.from(oplusItemsOf(oem))
    }
}

/**
 * A [BackgroundExemptionStep] on the exemption that [exemption] reads from the device profile.
 * The profile is read at the first [script] call, off the main thread.
 *
 * A row that already holds the wanted values is re-asserted (see [OplusBackgroundExemption]): the
 * script writes a stock pair first. That pair is the value that a run of this process replaced
 * (the saved prior), else the stock pair of the profile. The re-assert prints no prior, so the
 * value that an uninstall puts back stays the first one.
 */
class ProfileBackgroundExemptionStep(
    private val exemption: () -> OplusBackgroundExemption?,
) : BackgroundExemptionStep {
    override val name: String = "oplus_freezer"

    /** The values that a run of this process replaced, or null. */
    @Volatile
    private var savedPrior: Pair<Int, Int>? = null

    override fun script(packageName: String): String? {
        val found = exemption() ?: return null
        return found.script(packageName, savedPrior ?: found.profileStock())
    }

    override fun replacedValue(packageName: String, results: Map<String, String>): ReplacedValue? {
        val prior = OplusBackgroundExemption.priorOf(results) ?: return null
        if (savedPrior == null) savedPrior = prior
        return ReplacedValue(OPLUS_TARGET_KIND, "${prior.first}_${prior.second}")
    }

    companion object {
        /** The kind of the bridge mirror target of the OPLUS freezer row. */
        const val OPLUS_TARGET_KIND: String = "oplus_freezer"
    }
}
