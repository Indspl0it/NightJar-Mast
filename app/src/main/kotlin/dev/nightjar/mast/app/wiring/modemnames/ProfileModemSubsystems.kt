package dev.nightjar.mast.app.wiring.modemnames

import android.content.Context
import android.os.Build
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.profile.AndroidAssetProfileSource
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.DeviceProfileLoader
import dev.nightjar.mast.detection.analyzers.common.ModemSubsystems
import javax.inject.Singleton

/**
 * The modem subsystem names of this phone, from its device profile.
 *
 * - A real match (a device profile that is not generic): the names of that profile.
 * - No real match on a chipset family that has a modem backend: the names of the bundled generic
 *   profile that the chipset data names for the family.
 * - Any other chipset, an unknown chipset, or a profile that cannot be read: no names, so no
 *   restart is taken as a modem restart.
 *
 * The names are read once, at the first use, and kept.
 *
 * @param matched The profile that matched this phone, or null when none did.
 * @param generic Reads a bundled generic profile by its ID, or null when it is missing.
 * @param socManufacturer The `ro.soc.manufacturer` value, or null when not known.
 * @param chipsets The chipset families of the chipset data.
 * @param warn Receives a read failure.
 */
class ProfileModemSubsystems(
    matched: () -> DeviceProfile?,
    generic: (String) -> DeviceProfile?,
    socManufacturer: () -> String?,
    chipsets: ChipsetCatalog,
    warn: (String, Throwable) -> Unit,
) : ModemSubsystems {
    private val names: Set<String> by lazy {
        try {
            namesFor(matched(), generic, socManufacturer(), chipsets)
        } catch (e: Exception) {
            warn("The modem subsystem names could not be read from the device profile.", e)
            emptySet()
        }
    }

    override fun names(): Set<String> = names

    companion object {
        /** The names for a phone with [matched] profile and [socManufacturer]. */
        internal fun namesFor(
            matched: DeviceProfile?,
            generic: (String) -> DeviceProfile?,
            socManufacturer: String?,
            chipsets: ChipsetCatalog,
        ): Set<String> {
            val profile = when {
                matched != null && !ProfileIds.isGeneric(matched.profile) -> matched
                else -> chipsets.byMaker(socManufacturer)
                    ?.takeIf { it.hasModemBackend }
                    ?.let { generic(it.fallbackProfile) }
            }
            return profile?.modemSubsystems.orEmpty().map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        }
    }
}

/** Binds the modem subsystem names of the crash analyzers to the device profile of this phone. */
@Module
@InstallIn(SingletonComponent::class)
object ProfileModemSubsystemsModule {
    @Provides
    @Singleton
    fun modemSubsystems(
        @ApplicationContext context: Context,
        matched: MatchedDeviceProfile,
        chipsets: ChipsetCatalog,
    ): ModemSubsystems = ProfileModemSubsystems(
        matched = { matched.profile },
        generic = { id ->
            // Read only when no device profile matched, which is rare, so the signed profiles
            // are scanned a second time only then.
            val loader = DeviceProfileLoader.withBundledKey(AndroidAssetProfileSource(context.assets), ProfileLinter())
            loader.load().accepted.firstOrNull { it.profile.profile == id }?.profile
        },
        socManufacturer = { Build.SOC_MANUFACTURER },
        chipsets = chipsets,
        warn = { message, error -> NjLog.w(TAG, message, error) },
    )

    private const val TAG = "NightJarProfile"
}
