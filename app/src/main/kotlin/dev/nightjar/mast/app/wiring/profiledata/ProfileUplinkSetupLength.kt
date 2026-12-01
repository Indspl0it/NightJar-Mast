package dev.nightjar.mast.app.wiring.profiledata

import android.os.Build
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.chipset.UplinkSetupLogData
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio.UplinkSetupLength
import dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio.UplinkSetupLogCode
import javax.inject.Singleton

/**
 * The uplink setup log header of this phone (its log code and inner length), from the device data.
 *
 * - The chipset family: the family that the matched device profile names (`chipset`), or, with no
 *   matched profile, the family whose maker values match `ro.soc.manufacturer`.
 * - The log code: the family's `uplink_setup_log.log_code`.
 * - The length: the matched profile's `uplink_setup_length`, else the family's
 *   `uplink_setup_log.length` (the family default, checked only on the phones it names).
 *
 * A family without the log, an unknown chipset or data that cannot be read gives null. The identity
 * exposure analyzer then counts no log header as a connection setup. No value is written in code.
 * The values are read once, at the first use, and kept.
 *
 * @param matched The profile that matched this phone, or null when none did.
 * @param socManufacturer The `ro.soc.manufacturer` value, or null when not known.
 * @param chipsets The chipset families of the chipset data.
 * @param warn Receives a read failure.
 */
class ProfileUplinkSetupLength(
    matched: () -> DeviceProfile?,
    socManufacturer: () -> String?,
    chipsets: ChipsetCatalog,
    warn: (String, Throwable) -> Unit,
) : UplinkSetupLength, UplinkSetupLogCode {
    private val resolved: Resolved by lazy {
        try {
            resolve(matched(), socManufacturer(), chipsets)
        } catch (e: Exception) {
            warn("The uplink setup log header could not be read from the device data.", e)
            Resolved(null, null)
        }
    }

    override fun length(): Int? = resolved.length

    override fun logCode(): Int? = resolved.logCode

    /** The resolved values: [logCode] and [length], each null when the data does not know it. */
    internal data class Resolved(val logCode: Int?, val length: Int?)

    companion object {
        /** The values for a phone with [matched] profile and [socManufacturer]. */
        internal fun resolve(matched: DeviceProfile?, socManufacturer: String?, chipsets: ChipsetCatalog): Resolved {
            val family = if (matched != null) chipsets.get(matched.chipset) else chipsets.byMaker(socManufacturer)
            val log: UplinkSetupLogData? = family?.uplinkSetupLog
            return Resolved(logCode = log?.logCode, length = matched?.uplinkSetupLength ?: log?.length)
        }
    }
}

/** Binds the uplink setup log header of the identity exposure analyzer to the device data. */
@Module
@InstallIn(SingletonComponent::class)
object ProfileUplinkSetupLengthModule {
    @Provides
    @Singleton
    fun profileUplinkSetup(matched: MatchedDeviceProfile, chipsets: ChipsetCatalog): ProfileUplinkSetupLength =
        ProfileUplinkSetupLength(
            matched = { matched.profile },
            socManufacturer = { Build.SOC_MANUFACTURER },
            chipsets = chipsets,
            warn = { message, error -> NjLog.w(TAG, message, error) },
        )

    @Provides
    fun uplinkSetupLength(source: ProfileUplinkSetupLength): UplinkSetupLength = source

    @Provides
    fun uplinkSetupLogCode(source: ProfileUplinkSetupLength): UplinkSetupLogCode = source

    private const val TAG = "NightJarProfile"
}
